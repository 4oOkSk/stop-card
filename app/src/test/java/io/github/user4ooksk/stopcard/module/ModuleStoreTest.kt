package io.github.user4ooksk.stopcard.module

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class ModuleStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun rootDirectoryRequiresStickyBitAndCommandDirectoryRequiresExactMode() {
        val shared = ModuleProtocol.DIR
        val commands = ModuleProtocol.COMMAND_DIR
        assertTrue(ModuleStore.safeDirectory(shared, 0, 1000, "1770".toInt(8)))
        assertTrue(ModuleStore.safeDirectory(commands, 0, 1000, "770".toInt(8)))
        assertFalse(ModuleStore.safeDirectory(shared, 0, 1000, "770".toInt(8)))
        assertFalse(ModuleStore.safeDirectory(shared, 0, 1000, "1750".toInt(8)))
        assertFalse(ModuleStore.safeDirectory(shared, 0, 1000, "3770".toInt(8)))
        assertFalse(ModuleStore.safeDirectory(commands, 0, 1000, "1770".toInt(8)))
        for (path in listOf(shared, commands)) {
            val mode = (if (path == shared) "1770" else "770").toInt(8)
            assertFalse(ModuleStore.safeDirectory(path, 1000, 1000, mode))
            assertFalse(ModuleStore.safeDirectory(path, 0, 0, mode))
            assertFalse(ModuleStore.safeDirectory(path, 0, 1000, mode or 1))
        }
    }

    private class Queue(private val limit: Int = Int.MAX_VALUE) : Executor {
        private val pending = ArrayDeque<Runnable>()

        @Synchronized override fun execute(command: Runnable) {
            if (pending.size >= limit) throw RejectedExecutionException()
            pending.addLast(command)
        }

        @Synchronized fun next(): Runnable? = pending.removeFirstOrNull()

        fun drain() {
            while (true) (next() ?: return).run()
        }
    }

    @Test fun concurrentStatusUpdatesDrainTheNewestSlotAfterTheCurrentWrite() {
        val status = Queue()
        val writes = mutableListOf<String>()
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val store = ModuleStore({ error(it) }, folder.root, status, Queue(), { 1_000 }, writeStatus = { _, value ->
            writes += value
            if (value == "first") {
                started.countDown()
                check(resume.await(2, TimeUnit.SECONDS))
            }
        })
        store.state("first")
        val worker = Thread { status.drain() }.apply { start() }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            store.state("second")
            store.state("third")
        } finally {
            resume.countDown()
            worker.join(2_000)
        }
        assertFalse(worker.isAlive)
        assertEquals(listOf("first", "third"), writes)
    }

    @Test fun eventIdsFollowExecutorOrderAndResumeAboveThePersistedMaximum() {
        val file = File(folder.root, "events.jsonl")
        val old = ModuleProtocol.Event(50_000, 900, "persisted", "closed").toJson()
        val outOfOrder = ModuleProtocol.Event(40_000, 901, "older-id", "closed").toJson()
        file.writeText("$old\n$outOfOrder\n{\"id\":")
        val queue = Queue()
        val firstClockRead = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val time = java.util.concurrent.atomic.AtomicLong(1_000)
        val store = ModuleStore({ error(it) }, folder.root, Queue(), queue, {
            val captured = time.get()
            if (Thread.currentThread().name == "first-event") {
                firstClockRead.countDown()
                check(releaseFirst.await(2, TimeUnit.SECONDS))
            }
            captured
        }, appendEvent = { output, line -> output.appendText(line) })
        val first = Thread({ store.event("first", "close") }, "first-event").apply { start() }
        try {
            assertTrue(firstClockRead.await(2, TimeUnit.SECONDS))
            time.set(900)
            store.event("second", "close")
        } finally {
            releaseFirst.countDown()
            first.join(2_000)
        }
        assertFalse(first.isAlive)
        queue.drain()
        val appended = ModuleProtocol.Event.listFromJsonLines(file.readText()).takeLast(2)
        assertEquals(listOf("second", "first"), appended.map { it.packageName })
        assertEquals(listOf(50_001L, 50_002L), appended.map { it.id })
    }

    @Test fun fullEventQueueDoesNotBlockReadyHeartbeatOrStatusWrites() {
        val status = Queue()
        val events = Queue(limit = 1)
        val faults = mutableListOf<String>()
        val writes = mutableListOf<Pair<String, String>>()
        val store = ModuleStore({ faults += it }, folder.root, status, events, { 1_000 },
            writeStatus = { path, json -> writes += path.name to json }, appendEvent = { _, _ -> failUnexpectedAppend() })
        store.event("first", "close")
        store.event("overflow", "close")
        store.ready("heartbeat")
        store.state("state")
        status.drain()
        assertEquals(listOf("storage:queue_full"), faults)
        assertEquals(listOf("ready.json" to "heartbeat", "state.json" to "state"), writes)
    }

    private fun failUnexpectedAppend(): Nothing = error("Event executor should still be queued")

    @Test fun cleanTempFilesRemovesOnlyExpiredRegularTempEntries() {
        val dir = folder.newFolder("stop_card")
        val now = 1_000_000L
        val cutoff = now - 60_000L

        val staleReady = File(dir, ".ready.json.034de64e-d99f-445f-b9af-bd6f3c8c11ef.tmp").apply {
            writeText("stale")
            setLastModified(cutoff - 5_000L)
        }
        val staleState = File(dir, ".state.json.tmp").apply {
            writeText("stale")
            setLastModified(cutoff - 1_000L)
        }
        val freshTmp = File(dir, "config.json.999.tmp").apply {
            writeText("in-flight")
            setLastModified(now)
        }
        val durable = File(dir, "state.json").apply {
            writeText("{}")
            setLastModified(cutoff - 100_000L)
        }
        val rootStage = File(File(dir, ".root").apply { mkdir() }, "config.tmp").apply {
            writeText("root writer")
            setLastModified(cutoff - 100_000L)
        }

        ModuleStore.cleanTempFiles(dir, cutoff)

        assertFalse(staleReady.exists())
        assertFalse(staleState.exists())
        assertTrue(freshTmp.exists())
        assertTrue(durable.exists())
        assertTrue(rootStage.exists())
    }

    @Test fun cleanTempFilesNeverFollowsOrRemovesSymbolicLinks() {
        assumeTrue(System.getProperty("os.name").orEmpty().contains("Linux"))
        val dir = folder.newFolder("stop_card_links")
        val target = folder.newFile("target.json").apply {
            writeText("keep")
            setLastModified(1_000L)
        }
        val symlink = dir.toPath().resolve("evil.tmp")
        Files.createSymbolicLink(symlink, target.toPath())

        ModuleStore.cleanTempFiles(dir, cutoffMs = Long.MAX_VALUE)

        assertTrue(Files.exists(symlink, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(target.exists())
    }

    @Test fun maintenanceRewritesOnlyAfterRemovingExpiredTornOrExcessLines() {
        val events = Queue()
        val file = File(folder.root, "events.jsonl")
        val now = TimeUnit.DAYS.toMillis(10)
        var writes = 0
        val store = ModuleStore({ error(it) }, folder.root, Queue(), events, { now },
            rewriteEvents = { target, text -> writes++; target.writeText(text) })
        fun row(id: Long, time: Long = now) = ModuleProtocol.Event(id, time, "a", "manual", "记录").toJson().toString() + "\n"
        file.writeText(row(1))
        store.maintenance(0); events.drain()
        assertEquals(0, writes)
        file.appendText(row(2, 1) + "{")
        store.maintenance(60000); events.drain()
        assertEquals(row(1), file.readText())
        file.appendText((2L..801L).joinToString("") { row(it) })
        store.maintenance(120000); events.drain()
        assertEquals(800, file.readLines().size)
        store.maintenance(180000); events.drain()
        assertEquals(2, writes)
    }
}
