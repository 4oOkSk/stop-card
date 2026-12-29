package io.github.user4ooksk.stopcard.bridge

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class RecoveryScriptTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var assets: File
    private lateinit var state: File
    private lateinit var recovery: File
    private lateinit var proc: File
    private lateinit var bin: File
    private val marker get() = File(state, "emergency_disabled")
    private val request get() = File(state, ".root/rearm")
    private val ledger get() = File(recovery, "boot-attempt")

    @Before fun prepare() {
        assumeTrue(System.getProperty("os.name").orEmpty().contains("Linux"))
        val flock = ProcessBuilder("sh", "-c", "command -v flock").start()
        assumeTrue(flock.waitFor(5, TimeUnit.SECONDS) && flock.exitValue() == 0)
        assets = sequenceOf(File("src/main/assets/recovery"), File("app/src/main/assets/recovery")).first { it.isDirectory }
        state = File(folder.root, "state")
        recovery = File(folder.root, "recovery")
        proc = folder.newFolder("proc")
        bin = folder.newFolder("bin")
        File(proc, "sys/kernel/random").mkdirs()
        File(proc, "sys/kernel/random/uuid").writeText("nonce\n")
        boot("boot-a")
        File(proc, "uptime").writeText("120.99 100.00\n")
        File(proc, "3232").mkdirs()
        File(proc, "3232/stat").writeText("3232 (system server)) S ${List(18) { "0" }.joinToString(" ")} 42\n")
        stub("pidof", "printf '3232\\n'")
        stub("chown", "exit 0")
        stub("getprop", "exit 0")
        stub("stat", "mode=\$(/usr/bin/stat -c '%a' \"\$3\") || exit 1\nprintf '0:0:%s\\n' \"\$mode\"")
    }

    @Test fun `timed out rearm is cleaned and cannot remove a new manual lock`() {
        assertEquals(0, disable())
        val old = marker.readText()
        assertEquals(0, disable("--request-rearm", "old-request"))
        val stale = request.readText()
        assertEquals(1, disable("--wait-rearm", "new-request"))
        assertFalse(request.exists())
        File(recovery, "rearm").writeText("legacy request\n")
        assertEquals(0, disable())
        assertFalse(File(recovery, "rearm").exists())
        val current = marker.readText()
        assertNotEquals(old, current)
        heartbeat("paused", "120900")
        assertEquals(1, disable("--rearm-once"))
        request.writeText(stale)
        assertEquals(1, disable("--rearm-once"))
        assertFalse(request.exists())
        assertEquals(current, marker.readText())
    }

    @Test fun `only an allowed heartbeat with numeric elapsed can clear the exact lock`() {
        assertEquals(0, disable())
        assertEquals(0, disable("--request-rearm", "request"))
        heartbeat("starting")
        assertEquals(1, disable("--rearm-once"))
        heartbeat("paused", "\"120900\"")
        assertEquals(1, disable("--rearm-once"))
        heartbeat("starting", "120900")
        assertEquals(1, disable("--rearm-once"))
        heartbeat("paused", "120900", "other-boot")
        assertEquals(1, disable("--rearm-once"))
        assertTrue(marker.exists())
        heartbeat("paused", "120900")
        assertEquals(0, disable("--rearm-once"))
        assertFalse(marker.exists())
        assertFalse(request.exists())
    }

    @Test fun `concurrent disables avoid private temporary file collisions`() {
        val first = start("disable.sh")
        val second = start("disable.sh")
        assertEquals(0, finish(first))
        assertEquals(0, finish(second))
        assertEquals("manual_emergency_disable", marker.readLines().first())
        assertTrue(marker.readLines()[1].startsWith("lock_id=boot-a-120-"))
        assertTrue(File(state, ".root").listFiles()!!.none { it.name.endsWith(".tmp") })
        assertFalse(File(state, "emergency_disabled.tmp").exists())
    }

    @Test fun `expired request cannot remove its lock even after a healthy heartbeat`() {
        assertEquals(0, disable())
        assertEquals(0, disable("--request-rearm", "expires"))
        File(proc, "uptime").writeText("136.00 100.00\n")
        heartbeat("paused", "136000")
        assertEquals(1, disable("--rearm-once"))
        assertTrue(marker.exists())
        assertFalse(request.exists())
    }

    @Test fun `early boot records repeated unclean attempts before late_start`() {
        assertEquals(0, earlyBoot())
        assertTrue(ledger.readText().startsWith("boot-a 0 0 0 "))
        boot("boot-b")
        assertEquals(0, earlyBoot())
        assertEquals(0, earlyBoot())
        assertTrue(ledger.readText().startsWith("boot-b 0 0 1 "))
        boot("boot-c")
        assertEquals(0, earlyBoot())
        assertEquals("repeated_unclean_boot", marker.readLines().first())
    }

    @Test fun `clean or healthy previous boot resets cross-boot count`() {
        assertEquals(0, earlyBoot())
        ledger.writeText("boot-a 1 0 2 0 0 0 0\n")
        boot("boot-b")
        assertEquals(0, earlyBoot())
        assertTrue(ledger.readText().startsWith("boot-b 0 0 0 "))
        ledger.writeText("boot-b 0 1 2 0 0 0 0\n")
        boot("boot-c")
        assertEquals(0, earlyBoot())
        assertTrue(ledger.readText().startsWith("boot-c 0 0 0 "))
        assertFalse(marker.exists())
    }

    private fun heartbeat(status: String, elapsed: String? = null, boot: String = "boot-a") {
        val time = elapsed?.let { ",\"elapsed\":$it" }.orEmpty()
        File(state, "ready.json").writeText("""{"boot":"$boot","pid":3232,"status":"$status"$time}""")
    }

    private fun boot(id: String) = File(proc, "sys/kernel/random/boot_id").writeText("$id\n")

    private fun stub(name: String, script: String) {
        File(bin, name).apply { writeText("#!/bin/sh\n$script\n"); setExecutable(true) }
    }

    private fun disable(vararg args: String) = finish(start("disable.sh", *args))
    private fun earlyBoot() = finish(start("post-fs-data.sh"))

    private fun start(script: String, vararg args: String): Process =
        ProcessBuilder("sh", File(assets, script).path, *args).redirectErrorStream(true).apply {
            environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            environment()["SC_DIR"] = state.path
            environment()["SC_ROOT"] = recovery.path
            environment()["SC_PROC"] = proc.path
        }.start()

    private fun finish(process: Process): Int {
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Recovery script did not finish")
        }
        process.inputStream.close()
        return process.exitValue()
    }

    private fun tick(): org.json.JSONObject {
        val driver = File(assets, "service.sh")
        val command = """
            SC_LIBRARY_ONLY=1
            . '${File(assets, "disable.sh").absolutePath}'
            . '${driver.absolutePath}'
            sc_init && sc_locked sc_tick
        """.trimIndent()
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).apply {
            environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            environment()["SC_DIR"] = state.path
            environment()["SC_ROOT"] = recovery.path
            environment()["SC_PROC"] = proc.path
        }.start()
        assertEquals(0, finish(process))
        return org.json.JSONObject(File(state, "recovery.json").readText()).also { assertEquals(3, it.getInt("protocol")) }
    }

    @Test fun healthyTickRecordsAgentIdentity() {
        state.mkdirs()
        heartbeat("ready", "119900")
        assertEquals("watching", tick().getString("status"))
        assertEquals("boot-a 0 1 0 3232 42 0 119900", ledger.readText().trim())
    }

    @Test fun failedHeartbeatDisablesImmediately() {
        state.mkdirs()
        heartbeat("failed", "119900")
        assertEquals("paused", tick().getString("status"))
        assertEquals("repeated_agent_control_failure", marker.readLines().first())
    }

    @Test fun staleHeartbeatOnlyDisablesAfterAgentSeen() {
        tick()
        assertFalse(marker.exists())
        heartbeat("ready", "120000")
        tick()
        File(proc, "uptime").writeText("166.00 0\n")
        tick()
        assertEquals("agent_heartbeat_stale", marker.readLines().first())
    }

    @Test fun repeatedServerRestartDisables() {
        assertEquals(0, earlyBoot())
        ledger.writeText("boot-a 0 0 1 3232 41 100 0\n")
        assertEquals(2, tick().getInt("failures"))
        assertEquals("repeated_system_server_failure", marker.readLines().first())
    }

    @Test fun cleanShutdownSkipsFaultsAndRearm() {
        assertEquals(0, earlyBoot())
        stub("getprop", "echo shutdown")
        ledger.writeText("boot-a 0 0 1 3232 41 100 0\n")
        state.mkdirs()
        heartbeat("failed", "120000")
        assertEquals(1, tick().getInt("failures"))
        assertFalse(marker.exists())
        assertTrue(ledger.readText().startsWith("boot-a 1 "))
    }

    @Test fun tickRearmsOnlyAnExplicitRequestIncludingLegacyLock() {
        assertEquals(0, disable())
        marker.writeText("old_lock\n")
        heartbeat("paused", "120000")
        assertEquals("paused", tick().getString("status"))
        assertEquals(0, disable("--request-rearm", "legacy"))
        assertEquals("watching", tick().getString("status"))
        assertFalse(marker.exists())
        assertFalse(request.exists())
    }
}
