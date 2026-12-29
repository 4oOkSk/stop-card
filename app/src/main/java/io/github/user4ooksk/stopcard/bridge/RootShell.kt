package io.github.user4ooksk.stopcard.bridge

import io.github.user4ooksk.stopcard.module.ModuleProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import io.github.user4ooksk.stopcard.sha256Hex
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RootShell internal constructor(private val start: (String) -> Process) {
    constructor() : this({ ProcessBuilder("su", "-c", it).start() })

    data class Result(
        val code: Int,
        val output: String,
        val error: String = "",
        val timedOut: Boolean = false,
        val truncated: Boolean = false,
    ) {
        val ok: Boolean get() = code == 0 && !timedOut && !truncated
        internal fun diagnostic(): String = when {
            timedOut -> "Root 操作超时"
            truncated -> "Root 输出超过大小限制"
            else -> error.trim().take(240).ifBlank { "Root 操作失败（退出码 $code）" }
        }
    }

    sealed interface FileRead {
        data class Content(val text: String, val boot: String? = null, val pid: Int? = null) : FileRead
        data object Missing : FileRead
        data class TimedOut(val result: Result) : FileRead
        data class Failed(val result: Result) : FileRead
    }

    private val accessMutex = Mutex()
    private var access: Result? = null

    internal suspend fun probe(force: Boolean = false): Result = accessMutex.withLock {
        if (!force) access?.let { return@withLock it }
        val result = exec("id -u")
        if (!result.timedOut) access = result
        result
    }

    suspend fun available(force: Boolean = false): Boolean = probe(force).let { it.ok && it.output.trim() == "0" }

    suspend fun exec(command: String, stdin: String? = null, timeoutMs: Long = 8_000): Result =
        execute(command, stdin?.toByteArray(Charsets.UTF_8), timeoutMs, MAX_FILE_BYTES)

    private suspend fun execute(command: String, stdin: ByteArray?, timeoutMs: Long, outputLimit: Int): Result =
        runInterruptible(Dispatchers.IO) {
            val process = try {
                start(command)
            } catch (e: IOException) {
                return@runInterruptible Result(-1, "", e.message.orEmpty())
            } catch (e: SecurityException) {
                return@runInterruptible Result(-1, "", e.message.orEmpty())
            }
            val failure = AtomicReference<IOException?>()
            val stdout = BoundedOutput(outputLimit)
            val stderr = BoundedOutput(MAX_ERROR_BYTES)
            fun worker(name: String, block: () -> Unit) = Thread({
                try {
                    block()
                } catch (e: IOException) {
                    failure.compareAndSet(null, e)
                }
            }, name).apply { isDaemon = true; start() }

            val workers = mutableListOf(
                worker("stop-card-root-stdout") { stdout.drain(process.inputStream) },
                worker("stop-card-root-stderr") { stderr.drain(process.errorStream) },
            )
            try {
                if (stdin == null) {
                    try { process.outputStream.close() } catch (e: IOException) { failure.compareAndSet(null, e) }
                } else workers += worker("stop-card-root-stdin") { process.outputStream.use { it.write(stdin) } }
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                val exited = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                for (thread in workers) {
                    val left = deadline - System.nanoTime()
                    if (exited && left > 0) TimeUnit.NANOSECONDS.timedJoin(thread, left)
                }
                val timedOut = !exited || workers.any { it.isAlive }
                val code = if (timedOut) -1 else process.exitValue()
                val streamFailure = failure.get()
                // A command rejecting its input can close stdin before consuming the payload.
                val error = listOfNotNull(stderr.text().takeIf { it.isNotBlank() }, streamFailure?.message)
                    .joinToString("\n")
                Result(if (code == 0 && streamFailure != null) -1 else code, stdout.text(), error,
                    timedOut, stdout.truncated || stderr.truncated)
            } finally {
                if (process.isAlive) process.destroyForcibly()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
                process.waitFor(1, TimeUnit.SECONDS)
            }
        }

    suspend fun readFile(path: String, maxBytes: Int = MAX_FILE_BYTES, timeoutMs: Long = 8_000): FileRead =
        read(path, maxBytes, timeoutMs, withAgent = false)

    internal suspend fun readState(): FileRead = read(ModuleProtocol.STATE, MAX_FILE_BYTES, 8_000, withAgent = true)

    private suspend fun read(path: String, maxBytes: Int, timeoutMs: Long, withAgent: Boolean): FileRead {
        require(maxBytes in 1..MAX_FILE_BYTES)
        val target = quote(path)
        val shared = path.startsWith("${ModuleProtocol.DIR}/")
        val parentDir = quote(path.substringBeforeLast('/', ".").ifEmpty { "/" })
        val parents = if (shared) "${quote(ModuleProtocol.DIR)} $parentDir" else parentDir
        val parent = """
            ${if (shared) "test -d /data/system && test -x /data/system || exit 73" else ""}
            for sc_dir in $parents; do
                test ! -L "${'$'}sc_dir" || exit 73
                test -e "${'$'}sc_dir" || exit 66
                test -d "${'$'}sc_dir" && test -x "${'$'}sc_dir" || exit 73
            done
        """
        val read = if (shared) """
            exec 0< $target || exit 73
            sc_open=${'$'}(readlink /proc/${'$'}$/fd/0) || exit 73
            case "${'$'}sc_open" in $target|$target' (deleted)') ;; *) exit 73 ;; esac
            test -f /proc/${'$'}$/fd/0 || exit 73
            head -c ${maxBytes + 1}
        """ else "head -c ${maxBytes + 1} $target"
        val agent = if (withAgent) """
            sc_boot=${'$'}(cat /proc/sys/kernel/random/boot_id) || exit 73
            sc_pid=${'$'}(pidof system_server) || sc_pid=
            printf '%s\n%s\n' "${'$'}sc_boot" "${'$'}{sc_pid%% *}" || exit 73
        """ else ""
        val result = execute("""
            $parent
            test ! -L $target || exit 73
            test -e $target || exit 66
            test -f $target && test -r $target || exit 73
            $agent
            $read
        """.trimIndent(), null, timeoutMs, maxBytes + if (withAgent) 128 else 0)
        return when {
            result.timedOut -> FileRead.TimedOut(result)
            result.ok && withAgent -> {
                val parts = result.output.split('\n', limit = 3)
                when {
                    parts.size != 3 -> FileRead.Failed(result.copy(code = 73))
                    parts[2].toByteArray().size > maxBytes -> FileRead.Failed(result.copy(truncated = true))
                    else -> FileRead.Content(parts[2], parts[0], parts[1].toIntOrNull())
                }
            }
            result.ok -> FileRead.Content(result.output)
            result.code == 66 && !result.truncated -> FileRead.Missing
            else -> FileRead.Failed(result)
        }
    }

    suspend fun readFull(path: String): FileRead = readFile(path, MAX_FILE_BYTES)

    internal suspend fun writeCommand(id: Long, content: String): Result {
        require(id > 0)
        return writeAtomic(ModuleProtocol.commandPath(id), content, limit = ModuleProtocol.MAX_COMMAND_BYTES)
    }

    suspend fun writeConfiguration(content: String, expected: String?): Result =
        writeAtomic(ModuleProtocol.CONFIG, content, expected?.let(::digest) ?: "absent", ModuleProtocol.MAX_CONFIG_BYTES)

    private suspend fun writeAtomic(path: String, content: String, expected: String? = null, limit: Int): Result {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > limit) return Result(76, "", "内容超过 $limit 字节限制")
        return execute(atomicWriteCommand(path, expected), bytes, 8_000, MAX_FILE_BYTES)
    }

    internal fun atomicWriteCommand(path: String, expected: String? = null): String {
        val base = if (path.startsWith("${ModuleProtocol.DIR}/")) ModuleProtocol.DIR else path.substringBeforeLast('/')
        val target = quote("./" + path.removePrefix("$base/"))
        val commandDir = if (path.startsWith("${ModuleProtocol.COMMAND_DIR}/")) """
            sc_directory ./commands
            restorecon ./commands 2>/dev/null || true
        """ else ""
        val replace = """
            test ! -L $target && { test ! -e $target || test -f $target; } || exit 73
            mv -fT "${'$'}sc_tmp" $target
            restorecon $target 2>/dev/null || true
        """.trimIndent()
        val install = if (expected == null) replace else configLock("""
            test ! -L $target || exit 73
            if test -e $target; then
                test -f $target || exit 73
                sc_hash=${'$'}(sha256sum $target)
                sc_hash=${'$'}{sc_hash%% *}
            else
                sc_hash=absent
            fi
            test "${'$'}sc_hash" = ${quote(expected)} || exit 74
            $replace
        """.trimIndent())
        return """
            ${prepareSharedDirectory(base)}
            $commandDir
            test ! -L $target || exit 73
            sc_tmp=.root/.write.${'$'}$.${System.nanoTime()}.tmp
            (set -C; : > "${'$'}sc_tmp") || exit 73
            trap 'rm -f "${'$'}sc_tmp"' EXIT
            cat > "${'$'}sc_tmp"
            restorecon "${'$'}sc_tmp" 2>/dev/null || true
            chown 0:1000 "${'$'}sc_tmp"
            chmod 0640 "${'$'}sc_tmp"
            $install
        """.trimIndent()
    }

    suspend fun pause(): Boolean = writeAtomic(ModuleProtocol.PAUSE, "paused ${System.currentTimeMillis()}\n",
        limit = ModuleProtocol.MAX_COMMAND_BYTES).ok

    internal suspend fun resume(boot: String, pid: Int, configText: String): Result = exec("""
        ${prepareSharedDirectory(ModuleProtocol.DIR)}
        ${configLock("""
            test ! -L ./config.json && test -f ./config.json || exit 74
            sc_hash=${'$'}(sha256sum ./config.json)
            test "${'$'}{sc_hash%% *}" = ${quote(digest(configText))} || exit 74
            test "${'$'}(cat /proc/sys/kernel/random/boot_id)" = ${quote(boot)} || exit 74
            sc_pid=${'$'}(pidof system_server)
            test "${'$'}{sc_pid%% *}" = $pid || exit 74
            test ! -L ./emergency_disabled && test ! -e ./emergency_disabled || exit 74
            test ! -L ./paused || exit 73
            rm -f ./paused
        """.trimIndent())}
    """.trimIndent())

    suspend fun diagnostics(): String = exec("""
        echo "uid=$(id -u)"
        echo "sdk=$(getprop ro.build.version.sdk)"
        echo "release=$(getprop ro.build.version.release)"
        if test ! -L ${quote(ModuleProtocol.DIR)}; then
            ls -ld ${quote(ModuleProtocol.DIR)}
            ls -l ${quote(ModuleProtocol.DIR)}
        fi
    """.trimIndent()).let { listOf(it.output, it.error).filter(String::isNotBlank).joinToString("\n") }

    private class BoundedOutput(private val limit: Int) {
        private val bytes = ByteArrayOutputStream()
        @Volatile var truncated = false
            private set

        fun drain(input: InputStream) = input.use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                val keep = minOf(count, limit - bytes.size())
                bytes.write(buffer, 0, keep)
                if (keep < count) truncated = true
            }
        }

        fun text(): String = bytes.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val MAX_FILE_BYTES = 512 * 1024
        private const val MAX_ERROR_BYTES = 32 * 1024

        internal fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        private fun digest(text: String) = sha256Hex(text.toByteArray())

        private fun prepareSharedDirectory(base: String) = """
            set -eu
            umask 077
            sc_base=${quote(base)}
            test ! -L "${'$'}sc_base" || exit 73
            if test ! -d "${'$'}sc_base"; then mkdir "${'$'}sc_base" || test -d "${'$'}sc_base"; fi
            cd -P "${'$'}sc_base"
            test "${'$'}(pwd -P)" = "${'$'}sc_base" || exit 73
            # Sticky ownership protects .root and root-owned controls in the shared directory.
            chown 0:1000 .
            chmod 1770 .
            restorecon . 2>/dev/null || true
            if test ! -e .root && test ! -L .root; then mkdir -m 0700 .root || test -d .root; fi
            test ! -L .root && test -d .root && test "${'$'}(stat -c '%u:%g:%a' .root)" = 0:0:700 || exit 73
            restorecon .root 2>/dev/null || true
            sc_directory() {
                test ! -L "${'$'}1" || exit 73
                if test ! -d "${'$'}1"; then
                    mkdir "${'$'}1" && chown 0:1000 "${'$'}1" && chmod 0770 "${'$'}1" || exit 73
                fi
                test -d "${'$'}1" && test ! -L "${'$'}1" && test "${'$'}(stat -c '%u:%g:%a' "${'$'}1")" = 0:1000:770 || exit 73
            }
        """.trimIndent()

        private fun configLock(action: String) = """
            (set -C; : > .root/config.lock) 2>/dev/null || true
            test ! -L .root/config.lock && test -f .root/config.lock &&
                test "${'$'}(stat -c '%u:%g:%a' .root/config.lock)" = 0:0:600 || exit 73
            (
                flock -n 0 || exit 75
                $action
            ) < .root/config.lock
        """.trimIndent()
    }
}
