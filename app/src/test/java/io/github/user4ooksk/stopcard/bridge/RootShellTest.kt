package io.github.user4ooksk.stopcard.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Executes the production shell through Linux sh with Android ownership and flock shims. */
class RootShellTest {
    @get:Rule val folder = TemporaryFolder()
    private val root = RootShell()
    private lateinit var bin: File
    private lateinit var config: File
    private lateinit var flock: String

    @Before
    fun prepare() {
        assumeTrue(System.getProperty("os.name").orEmpty().contains("Linux"))
        flock = ProcessBuilder("sh", "-c", "command -v flock").start()
            .inputStream.bufferedReader().use { it.readText().trim() }
        assumeTrue(flock.startsWith("/") && File(flock).canExecute())
        bin = folder.newFolder("bin")
        File(bin, "chown").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
        File(bin, "stat").apply {
            writeText("#!/bin/sh\nmode=\$(/usr/bin/stat -c '%a' \"\$3\") || exit 1\nprintf '0:0:%s\\n' \"\$mode\"\n")
            setExecutable(true)
        }
        // Match Toybox's FD-only interface and reproduce loss of higher inherited FDs.
        File(bin, "flock").apply {
            writeText("""
                |#!/bin/sh
                |if test "${'$'}#" != 2 || test "${'$'}1" != -n; then
                |    echo "flock: Unknown option 'c'" >&2
                |    exit 1
                |fi
                |case "${'$'}2" in
                |    ''|*[!0-9]*) echo 'flock: expected fd' >&2; exit 1 ;;
                |esac
                |exec 9>&-
                |exec '$flock' "${'$'}@"
            """.trimMargin() + "\n")
            setExecutable(true)
        }
        config = File(folder.root, "control with 'quote/config.json")
    }

    @Test
    fun `initial configuration uses fd only and works when descriptor nine is lost`() {
        checkNotNull(config.parentFile).mkdirs()
        val old = shell("exec 9> '${File(folder.root, "old.lock").path}'; flock -n 9")
        old.outputStream.close()
        val failure = finish(old)
        assertTrue(failure.first != 0)

        val unsupported = shell("flock -n '${File(folder.root, "old.lock").path}' sh -c 'echo wrong'")
        unsupported.outputStream.close()
        val pathFailure = finish(unsupported)
        assertEquals(1, pathFailure.first)
        assertFalse(pathFailure.second.contains("wrong"))

        val text = "{\"configGeneration\":1,\"note\":\"配置\"}\n"
        assertEquals(0, write(text, null).first)
        assertEquals(text, config.readText())
        assertTrue(File(config.parentFile, ".root/config.lock").isFile)
        assertPrivateDirectory()
        assertTrue(checkNotNull(config.parentFile).listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `stale expected content is rejected and an up to date retry succeeds`() {
        val original = "{\"configGeneration\":1}"
        val next = "{\"configGeneration\":2}"
        assertEquals(0, write(original, null).first)
        assertEquals(74, write(next, null).first)
        assertEquals(74, write(next, "stale").first)
        assertEquals(original, config.readText())
        assertEquals(0, write(next, original).first)
        assertEquals(next, config.readText())
    }

    @Test
    fun `an occupied lock prevents writes and is released with its process`() {
        val original = "original"
        assertEquals(0, write(original, null).first)
        val holder = ProcessBuilder(flock, "-n", File(config.parentFile, ".root/config.lock").path,
            "sh", "-c", "printf 'locked\\n'; cat >/dev/null").start()
        try {
            assertEquals("locked", holder.inputStream.bufferedReader().readLine())
            assertTrue(write("next", original).first != 0)
            assertEquals(original, config.readText())
        } finally {
            holder.outputStream.close()
            if (!holder.waitFor(5, TimeUnit.SECONDS)) holder.destroyForcibly()
        }
        assertEquals(0, write("next", original).first)
        assertEquals("next", config.readText())
    }

    @Test
    fun `two writers with the same expected content cannot both replace it`() {
        assertEquals(0, write("initial", null).first)
        val first = startWrite("first", "initial")
        val second = startWrite("second", "initial")
        val results = listOf(finish(first).first, finish(second).first)
        assertEquals(1, results.count { it == 0 })
        assertTrue(config.readText() in setOf("first", "second"))
        assertPrivateDirectory()
    }

    @Test
    fun `writer keeps the inherited stdin lock until the replacement finishes`() {
        assertEquals(0, write("initial", null).first)
        val entered = File(folder.root, "entered")
        val release = File(folder.root, "release")
        val move = ProcessBuilder("sh", "-c", "command -v mv").start()
            .inputStream.bufferedReader().use { it.readText().trim() }
        File(bin, "mv").apply {
            writeText("""
                |#!/bin/sh
                |touch '${entered.path}'
                |while ! test -e '${release.path}'; do sleep 0.05; done
                |exec '$move' "${'$'}@"
            """.trimMargin() + "\n")
            setExecutable(true)
        }
        val first = startWrite("first", "initial")
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!entered.exists() && first.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("The first writer must reach rename", entered.exists())
            assertEquals(75, write("second", "initial").first)
            assertEquals("initial", config.readText())
        } finally {
            release.createNewFile()
            if (!first.waitFor(5, TimeUnit.SECONDS)) first.destroyForcibly()
        }
        assertEquals(0, first.exitValue())
        assertEquals("first", config.readText())
        assertFalse(checkNotNull(config.parentFile).listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun `shared legacy lock is ignored and symlink target is refused`() {
        checkNotNull(config.parentFile).mkdir()
        val external = folder.newFile("untouched").apply { writeText("untouched") }
        Files.createSymbolicLink(File(config.parentFile, "config.lock").toPath(), external.toPath())
        Files.createSymbolicLink(config.toPath(), external.toPath())
        assertEquals(73, write("first", null).first)
        assertEquals("untouched", external.readText())
        Files.delete(config.toPath())
        assertEquals(0, write("first", null).first)
        assertEquals("untouched", external.readText())
    }

    @Test
    fun `symbolic parent and unsuitable root staging directory are refused`() {
        val external = folder.newFolder("external")
        Files.createSymbolicLink(checkNotNull(config.parentFile).toPath(), external.toPath())
        assertEquals(73, write("first", null).first)
        assertTrue(external.listFiles()!!.isEmpty())

        Files.delete(checkNotNull(config.parentFile).toPath())
        checkNotNull(config.parentFile).mkdir()
        val stage = File(config.parentFile, ".root")
        Files.createSymbolicLink(stage.toPath(), external.toPath())
        assertEquals(73, write("first", null).first)
        assertTrue(external.listFiles()!!.isEmpty())
        Files.delete(stage.toPath())
        Files.createDirectory(stage.toPath())
        Files.setPosixFilePermissions(stage.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwx---"))
        assertEquals(73, write("first", null).first)
    }

    @Test
    fun `stdout remains clean and both output streams are bounded`() = runBlocking {
        val local = RootShell(::shell)
        val small = local.exec("printf '{}'; printf 'diagnostic' >&2")
        assertEquals(RootShell.Result(0, "{}", "diagnostic"), small)
        val large = local.exec("head -c 600000 /dev/zero; head -c 40000 /dev/zero >&2")
        assertEquals(0, large.code)
        assertTrue(large.truncated)
        assertFalse(large.ok)
        assertEquals(512 * 1024, large.output.length)
        assertEquals(32 * 1024, large.error.length)
    }

    @Test
    fun `read distinguishes missing failure timeout and complete 512 KiB`() = runBlocking {
        val local = RootShell(::shell)
        val log = File(folder.root, "events.jsonl")
        assertEquals(RootShell.FileRead.Missing, local.readFile(log.path))
        assertTrue(local.readFile(folder.root.path) is RootShell.FileRead.Failed)
        val text = "汉".repeat((512 * 1024 - 2) / 3) + "\n\n"
        assertEquals(512 * 1024, text.toByteArray().size)
        log.writeText(text)
        assertEquals(RootShell.FileRead.Content(text), local.readFull(log.path))
        log.appendText("x")
        assertTrue((local.readFull(log.path) as RootShell.FileRead.Failed).result.truncated)

        lateinit var process: Process
        val hung = RootShell { shell("exec sleep 30").also { process = it } }
        assertTrue(hung.readFile(log.path, timeoutMs = 50) is RootShell.FileRead.TimedOut)
        assertFalse(process.isAlive)
    }

    @Test
    fun `cancelling a root request reaps its process`() = runBlocking {
        val started = CompletableDeferred<Process>()
        val hung = RootShell { shell("exec sleep 30").also { started.complete(it) } }
        val request = async { hung.exec("ignored") }
        val process = started.await()
        request.cancelAndJoin()
        assertFalse(process.isAlive)
    }

    @Test
    fun `UTF-8 limits reject input before starting a shell`() = runBlocking {
        val noShell = RootShell { error("Must not start a shell") }
        assertFalse(noShell.writeConfiguration("汉".repeat(100_000), null).ok)
        assertFalse(noShell.writeCommand(1, "汉".repeat(25_000)).ok)
    }

    private fun assertPrivateDirectory() {
        val stage = File(config.parentFile, ".root")
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(stage.toPath())))
        assertTrue(stage.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    private fun write(text: String, expected: String?) = finish(startWrite(text, expected))

    private fun startWrite(text: String, expected: String?): Process {
        val digest = expected?.let { MessageDigest.getInstance("SHA-256")
            .digest(it.toByteArray(Charsets.UTF_8)).joinToString("") { byte -> "%02x".format(byte) } } ?: "absent"
        return shell(root.atomicWriteCommand(config.path, digest)).also { process ->
            runCatching { process.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) } }
        }
    }

    private fun shell(command: String): Process = ProcessBuilder("sh", "-c", command)
        .apply { environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}" }.start()

    private fun finish(process: Process): Pair<Int, String> {
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Shell command did not finish")
        }
        return process.exitValue() to process.inputStream.bufferedReader().use { it.readText() }
    }

    @Test fun stateAndAgentShareOneBoundedShellAndRejectLinks() = runBlocking {
        val dir = folder.newFolder("shared")
        val file = File(dir, "state.json")
        var shells = 0
        val local = RootShell { script ->
            shells++
            shell(script.replace("/data/system/stop_card", dir.path).replace("/data/system", folder.root.path)
                .replace("pidof system_server", "echo 123").replace("cat /proc/sys/kernel/random/boot_id", "echo boot"))
        }
        assertEquals(RootShell.FileRead.Missing, local.readState())
        file.writeText("{}")
        assertEquals(RootShell.FileRead.Content("{}", "boot", 123), local.readState())
        assertEquals(2, shells)
        file.writeText("a".repeat(512 * 1024 + 1))
        assertTrue((local.readState() as RootShell.FileRead.Failed).result.truncated)
        file.delete()
        Files.createSymbolicLink(file.toPath(), folder.newFile("untrusted").toPath())
        assertEquals(73, (local.readState() as RootShell.FileRead.Failed).result.code)
    }

    @Test fun installerRejectsSymbolicPathsAndUnsafeLocksBeforeStaging() {
        val modules = folder.newFolder("modules")
        val recovery = folder.newFolder("recovery")
        val external = folder.newFolder("untrusted")
        Files.setPosixFilePermissions(recovery.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        val script = recoveryInstallScript { "exit 0" }.replace("/data/adb/stop_card_recovery", recovery.path)
            .replace("/data/adb/modules", modules.path).replace("/system/bin/sh", "/bin/sh")
        fun rejected() {
            assertEquals(1, finish(shell(script)).first)
            assertTrue(modules.listFiles()!!.none { it.name.startsWith(".") })
            assertTrue(external.listFiles()!!.isEmpty())
        }
        val lock = File(recovery, "install.lock")
        Files.createSymbolicLink(lock.toPath(), external.toPath())
        rejected()
        lock.delete()
        lock.createNewFile()
        Files.setPosixFilePermissions(lock.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        rejected()
        Files.setPosixFilePermissions(lock.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        val module = File(modules, "stop_card_guard")
        Files.createSymbolicLink(module.toPath(), external.toPath())
        rejected()
        module.delete()
        Files.createSymbolicLink(File(recovery, "disable.sh").toPath(), external.toPath())
        rejected()
    }
}
