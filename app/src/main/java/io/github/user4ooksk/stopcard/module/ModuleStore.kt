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

    fun control(path: String, maxBytes: Int = ModuleProtocol.MAX_CONFIG_BYTES): String? {
        val file = File(path)
        if (!file.exists()) return null
        validateParent(file.parentFile ?: error("No parent"))
        val stat = Os.lstat(path)
        require(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == 0 && stat.st_gid == 1000 && stat.st_mode and 23 == 0) { "Unsafe control file metadata" }
        require(stat.st_size in 1..maxBytes.toLong()) { "Control file size" }
        // Bound the actual read as a root writer may replace the path after lstat.
        return file.inputStream().use { input ->
            val bytes = input.readNBytes(maxBytes + 1)
            require(bytes.size in 1..maxBytes) { "Control file size" }
            bytes.toString(Charsets.UTF_8)
        }
    }

    fun paused(): Boolean = File(ModuleProtocol.PAUSE).exists() || File(ModuleProtocol.EMERGENCY_DISABLED).exists()

    fun emergencyReason(): String? {
        val file = File(ModuleProtocol.EMERGENCY_DISABLED)
        if (!file.exists()) return null
        return runCatching { control(file.path, 1024)?.lineSequence()?.firstOrNull()?.trim()?.take(64) }
            .getOrNull().orEmpty().ifBlank { "locked" }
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
        val retained = ArrayDeque<String>()
        var bytes = 0
        file.useLines { lines -> lines.forEach { line ->
            val time = runCatching { org.json.JSONObject(line).getLong("time") }.getOrDefault(0)
            if (time >= cutoff) {
                retained.addLast(line)
                bytes += line.toByteArray(Charsets.UTF_8).size + 1
                while (retained.size > 800 || bytes > 512 * 1024) {
                    bytes -= retained.removeFirst().toByteArray(Charsets.UTF_8).size + 1
                }
            }
        } }
        atomic(file, retained.joinToString("\n", postfix = if (retained.isEmpty()) "" else "\n"))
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
        require(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == 0 && stat.st_gid == 1000 && stat.st_mode and 7 == 0) { "Unsafe control directory" }
        if (dir.path != ModuleProtocol.DIR) validateParent(File(ModuleProtocol.DIR))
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
