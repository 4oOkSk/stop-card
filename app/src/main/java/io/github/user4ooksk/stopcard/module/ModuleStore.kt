package io.github.user4ooksk.stopcard.module

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/** Files are private to root/system. Control reads run on the worker; hooks never access storage. */
class ModuleStore internal constructor(
    private val fault: (String) -> Unit,
    private val directory: File,
    private val statusIo: Executor,
    private val eventIo: Executor,
    private val wall: () -> Long,
    private val writeStatus: ((File, String) -> Unit)? = null,
    private val rewriteEvents: ((File, String) -> Unit)? = null,
    private val appendEvent: ((File, String) -> Unit)? = null,
) {
    constructor(fault: (String) -> Unit) : this(fault, File(ModuleProtocol.DIR),
        storageExecutor("status"), storageExecutor("events"), System::currentTimeMillis)

    private val eventsFile = File(directory, "events.jsonl")
    private var sequence: Long? = null // Owned by eventIo.
    private var lastPrune = -60_000L
    private val latest = ConcurrentHashMap<String, String>()
    private val scheduled = ConcurrentHashMap.newKeySet<String>()
    private val activeTemps = ConcurrentHashMap.newKeySet<String>()

    private var loadedConfig: android.system.StructStat? = null

    /** Root publishes configuration exclusively by rename. Check the inode even if inotify lags. */
    internal fun configUnchanged(): Boolean {
        validateParent(directory)
        val stat = Os.lstat(ModuleProtocol.CONFIG)
        val previous = loadedConfig ?: return false
        return safeControl(stat) && stat.st_dev == previous.st_dev && stat.st_ino == previous.st_ino &&
            stat.st_size == previous.st_size && stat.st_mtim == previous.st_mtim && stat.st_ctim == previous.st_ctim
    }

    private fun safeControl(stat: android.system.StructStat) = OsConstants.S_ISREG(stat.st_mode) &&
        stat.st_uid == 0 && stat.st_gid == 1000 && stat.st_mode and 23 == 0

    fun control(path: String, maxBytes: Int = ModuleProtocol.MAX_CONFIG_BYTES): String? {
        if (path == ModuleProtocol.CONFIG) loadedConfig = null
        val fd = try {
            validateParent(File(path).parentFile ?: error("No parent"))
            Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        } catch (e: android.system.ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return null
            throw e
        }
        try {
            val stat = Os.fstat(fd)
            require(safeControl(stat)) { "Unsafe control file metadata" }
            require(stat.st_size in 1..maxBytes.toLong()) { "Control file size" }
            val bytes = java.io.FileInputStream(fd).use { it.readNBytes(maxBytes + 1) }
            require(bytes.size.toLong() == stat.st_size) { "Control file size changed" }
            if (path == ModuleProtocol.CONFIG) loadedConfig = stat
            return bytes.toString(Charsets.UTF_8)
        } finally {
            Os.close(fd)
        }
    }

    internal data class Pause(val paused: Boolean, val emergency: String?)

    internal fun pauseState(): Pause {
        fun present(path: String): Boolean = try {
            Os.lstat(path)
            true
        } catch (e: android.system.ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            false
        }
        if (!present(ModuleProtocol.EMERGENCY_DISABLED)) return Pause(present(ModuleProtocol.PAUSE), null)
        val reason = runCatching { control(ModuleProtocol.EMERGENCY_DISABLED, 1024)?.lineSequence()?.firstOrNull()?.trim()?.take(64) }
            .getOrNull().orEmpty().ifBlank { "locked" }
        return Pause(true, reason)
    }

    fun commands(): List<Pair<File, String>> {
        val dir = File(ModuleProtocol.COMMAND_DIR)
        if (!dir.exists()) return emptyList()
        validateParent(dir)
        val result = ArrayList<Pair<File, String>>()
        // DirectoryStream avoids allocating/sorting a hostile or stale directory in system_server.
        java.nio.file.Files.newDirectoryStream(dir.toPath(), "*.json").use { stream ->
            val iterator = stream.iterator()
            var count = 0
            while (iterator.hasNext() && count++ < 16) {
                val file = iterator.next().toFile()
                val text = runCatching { control(file.path, ModuleProtocol.MAX_COMMAND_BYTES) }.getOrNull()
                if (text == null) file.delete() else result += file to text
            }
        }
        return result
    }

    fun state(json: String) = replace("state.json", json)
    fun ready(json: String) = replace("ready.json", json)

    private fun replace(path: String, text: String) {
        latest[path] = text
        scheduleStatus(path)
    }

    private fun scheduleStatus(path: String) {
        if (!scheduled.add(path)) return
        submit(statusIo, rejected = { scheduled.remove(path) }) {
            // Heartbeat/status files are scoped to the current bootId; atomic rename suffices without fsync.
            try {
                latest.remove(path)?.let { text ->
                    val file = File(directory, path)
                    if (writeStatus != null) writeStatus.invoke(file, text) else atomic(file, text, sync = false)
                }
            }
            finally {
                scheduled.remove(path)
                if (latest.containsKey(path)) scheduleStatus(path)
            }
        }
    }

    fun maintenance(elapsed: Long) {
        if (elapsed - lastPrune < 60_000) return
        lastPrune = elapsed
        submit(eventIo) {
            initializeEventSequence()
            cleanTempFiles(directory, active = activeTemps::contains)
            cleanTempFiles(File(directory, "commands"), active = activeTemps::contains)
            prune(eventsFile)
        }
    }

    fun event(pkg: String, reason: String, detail: String = "") {
        val time = wall()
        val boundedDetail = detail.take(512)
        submit(eventIo) {
            val id = maxOf(Math.addExact(initializeEventSequence(), 1), wall())
            sequence = id
            // A process can die part-way through append. Keep the next complete event on its own line.
            val separator = if (eventsFile.isFile) RandomAccessFile(eventsFile, "r").use { file ->
                if (file.length() == 0L) "" else {
                    file.seek(file.length() - 1)
                    if (file.read() == '\n'.code) "" else "\n"
                }
            } else ""
            val text = separator + ModuleProtocol.Event(id, time, pkg, reason, boundedDetail).toJson().toString() + "\n"
            if (appendEvent != null) appendEvent.invoke(eventsFile, text)
            else {
                eventsFile.parentFile?.mkdirs()
                eventsFile.appendText(text)
                Os.chmod(eventsFile.path, 384) // 0600; the controller reads through root.
            }
            if (eventsFile.length() > 512 * 1024) prune(eventsFile)
        }
    }

    private fun initializeEventSequence(): Long = sequence ?: run {
        // Older agents could write out of order. Inspect all retained lines, including a torn tail.
        val previous = if (eventsFile.isFile) eventsFile.useLines { lines ->
            lines.mapNotNull { line -> runCatching { ModuleProtocol.Event.fromJson(org.json.JSONObject(line)).id }.getOrNull() }
                .maxOrNull() ?: 0L
        } else 0L
        maxOf(previous, wall()).also { sequence = it }
    }

    private fun prune(file: File) {
        if (!file.exists()) return
        val cutoff = wall() - TimeUnit.DAYS.toMillis(7)
        data class Line(val text: String, val size: Int)
        val retained = ArrayDeque<Line>()
        var bytes = 0
        var changed = false
        file.useLines { lines -> lines.forEach { line ->
            val time = runCatching { ModuleProtocol.Event.fromJson(org.json.JSONObject(line)).time }.getOrNull()
            if (time == null || time < cutoff) {
                changed = true
            } else {
                val size = line.toByteArray(Charsets.UTF_8).size + 1
                retained.addLast(Line(line, size))
                bytes += size
                while (retained.size > 800 || bytes > 512 * 1024) {
                    bytes -= retained.removeFirst().size
                    changed = true
                }
            }
        } }
        if (!changed) return
        val text = buildString { for (line in retained) appendLine(line.text) }
        if (rewriteEvents != null) rewriteEvents.invoke(file, text) else atomic(file, text)
    }

    fun clearEvents(done: (Boolean) -> Unit) = submit(eventIo, rejected = { done(false) }) {
        try {
            initializeEventSequence()
            atomic(eventsFile, "")
        } catch (e: Throwable) {
            done(false)
            throw e
        }
        done(true)
    }

    private fun validateParent(dir: File) {
        val stat = Os.lstat(dir.path)
        require(OsConstants.S_ISDIR(stat.st_mode) && safeDirectory(dir.path, stat.st_uid, stat.st_gid, stat.st_mode)) {
            "Unsafe control directory"
        }
        if (dir.path == ModuleProtocol.COMMAND_DIR) validateParent(directory)
    }

    private fun atomic(file: File, text: String, sync: Boolean = true) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
            runCatching { Os.chmod(parent.path, 448) }
        }
        // Each target belongs to one executor. Temp cleanup skips concurrent status writes.
        val tmp = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
        activeTemps.add(tmp.path)
        try {
            val descriptor = Os.open(tmp.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW, 384)
            try {
                java.io.FileOutputStream(descriptor).use { output ->
                    output.write(text.toByteArray(Charsets.UTF_8))
                    if (sync) output.fd.sync()
                }
                Os.rename(tmp.path, file.path)
            } finally {
                // Android streams do not own a descriptor supplied by the caller.
                Os.close(descriptor)
            }
        } finally {
            try { tmp.delete() } finally { activeTemps.remove(tmp.path) }
        }
    }

    private fun submit(io: Executor, rejected: () -> Unit = {}, action: () -> Unit) {
        try {
            io.execute { guardModule({ fault("storage:${it.javaClass.simpleName}") }, action) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            rejected()
            fault("storage:queue_full")
        }
    }

    companion object {
        internal fun safeDirectory(path: String, uid: Int, gid: Int, mode: Int): Boolean =
            uid == 0 && gid == 1000 && mode and 7 == 0 && when (path) {
                ModuleProtocol.DIR -> mode and 4095 == 1016 // 01770, sticky
                ModuleProtocol.COMMAND_DIR -> mode and 4095 == 504 // 0770
                else -> false
            }

        private fun storageExecutor(name: String): Executor =
            ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
                { action -> Thread(action, "stop-card-$name").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy())

        internal fun cleanTempFiles(dir: File, cutoffMs: Long = System.currentTimeMillis() - 60_000,
            active: (String) -> Boolean = { false }) {
            if (!dir.isDirectory) return
            java.nio.file.Files.newDirectoryStream(dir.toPath(), "*.tmp").use { stream ->
                var scanned = 0
                for (entry in stream) {
                    if (++scanned > 1_024) break
                    runCatching {
                        val attrs = java.nio.file.Files.readAttributes(
                            entry, java.nio.file.attribute.BasicFileAttributes::class.java,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS,
                        )
                        if (attrs.isRegularFile && attrs.lastModifiedTime().toMillis() < cutoffMs && !active(entry.toString())) {
                            java.nio.file.Files.deleteIfExists(entry)
                        }
                    }
                }
            }
        }
    }

}
