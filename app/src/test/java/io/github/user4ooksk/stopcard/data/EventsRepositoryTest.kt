package io.github.user4ooksk.stopcard.data

import io.github.user4ooksk.stopcard.data.db.EventDao
import io.github.user4ooksk.stopcard.data.db.EventEntity
import io.github.user4ooksk.stopcard.data.db.PackageCount
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.model.isStop
import io.github.user4ooksk.stopcard.module.ModuleProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventsRepositoryTest {
    private val dao = MemoryEvents()
    private var cutoff = 0L
    private val repository = EventsRepository(dao, { cutoff }, { cutoff = it }, { 100L })

    @Test fun `batch waiting to insert during clear cannot restore older records`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        dao.beforeDelete = { entered.complete(Unit); release.await() }
        val clear = async { repository.clear() }
        entered.await()
        val add = async(start = CoroutineStart.UNDISPATCHED) { repository.add(listOf(event(1_000))) }
        release.complete(Unit)
        clear.await()
        add.await()
        assertTrue(repository.recent(10).first().isEmpty())
        repository.add(listOf(event(1_001)))
        assertEquals(1_001L, repository.latestId())
    }

    @Test fun `a module read that started before clear cannot restore a high id`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sync = async {
            repository.importLatest { reading.complete(Unit); release.await(); listOf(event(1_000)) }
        }
        reading.await()
        repository.clear()
        release.complete(Unit)
        sync.await()
        assertTrue(repository.recent(10).first().isEmpty())
    }

    @Test fun `explicit module cutoff survives subsequent imports`() = runBlocking {
        repository.add(listOf(event(900)))
        repository.clear(upTo = 1_000)
        repository.add(listOf(event(999), event(1_001)))
        assertEquals(listOf(1_001L), repository.recent(10).first().map { it.id })
    }

    private fun event(id: Long) = ModuleProtocol.Event(id, id, "com.example.app", "manual")

    private class MemoryEvents : EventDao {
        private val records = MutableStateFlow(emptyList<EventEntity>())
        var beforeDelete: suspend () -> Unit = {}

        override suspend fun insert(events: List<EventEntity>) {
            records.value = (records.value + events).distinctBy { it.id }
        }
        override fun observeSince(since: Long) = records.map { list -> list.filter { it.time >= since } }
        override fun observeRecent(limit: Int) = records.map { it.sortedByDescending { row -> row.time }.take(limit) }
        override fun observeCounts(since: Long) = records.map { list ->
            list.filter { it.time >= since && StopReason.of(it.reason).isStop }.groupBy { it.packageName }.map { (pkg, events) ->
                PackageCount(pkg, events.size, events.maxOf { it.time })
            }
        }
        override fun observeStopCountForPackage(packageName: String, since: Long) =
            observeCounts(since).map { list -> list.firstOrNull { it.packageName == packageName }?.count ?: 0 }
        override fun observeForPackage(packageName: String, limit: Int) = records.map { list ->
            list.filter { it.packageName == packageName }.sortedByDescending { it.time }.take(limit)
        }
        override suspend fun maxId(): Long? = records.value.maxOfOrNull { it.id }
        override suspend fun deleteOlderThan(before: Long) { records.value = records.value.filter { it.time >= before } }
        override suspend fun deleteAll() { beforeDelete(); records.value = emptyList() }
        override suspend fun trimTo(max: Int) { records.value = records.value.sortedByDescending { it.time }.take(max) }
    }
}
