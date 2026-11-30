package io.github.user4ooksk.stopcard.data

import android.content.Context
import android.content.SharedPreferences
import io.github.user4ooksk.stopcard.data.db.EventDao
import io.github.user4ooksk.stopcard.data.db.EventEntity
import io.github.user4ooksk.stopcard.data.db.PackageCount
import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.module.ModuleProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class EventsRepository internal constructor(
    private val dao: EventDao,
    private val readCutoff: () -> Long,
    private val saveCutoff: suspend (Long) -> Unit,
    private val wall: () -> Long,
) {
    constructor(context: Context, dao: EventDao) : this(dao, context.getSharedPreferences("events", Context.MODE_PRIVATE))

    private constructor(dao: EventDao, prefs: SharedPreferences) : this(
        dao,
        { prefs.getLong(KEY_CLEARED_UP_TO, 0) },
        { id -> withContext(Dispatchers.IO) {
            check(prefs.edit().putLong(KEY_CLEARED_UP_TO, id).commit()) { "无法保存记录清除位置" }
        } },
        System::currentTimeMillis,
    )

    private val mutations = Mutex()
    private val clearRevision = AtomicLong()

    fun since(time: Long): Flow<List<StopEvent>> = dao.observeSince(time).map { list -> list.map { it.toModel() } }

    fun recent(limit: Int): Flow<List<StopEvent>> = dao.observeRecent(limit).map { list -> list.map { it.toModel() } }

    fun forPackage(packageName: String, limit: Int): Flow<List<StopEvent>> =
        dao.observeForPackage(packageName, limit).map { list -> list.map { it.toModel() } }

    /** Number of real stops per package since [time]. */
    fun countsSince(time: Long): Flow<Map<String, PackageCount>> =
        dao.observeCounts(time).map { list -> list.associateBy { it.packageName } }

    fun observeStopCountForPackage(packageName: String, since: Long): Flow<Int> =
        dao.observeStopCountForPackage(packageName, since)

    suspend fun add(events: List<ModuleProtocol.Event>) {
        val revision = clearRevision.get()
        mutations.withLock { if (revision == clearRevision.get()) insertFresh(events) }
    }

    internal suspend fun importLatest(read: suspend (Long) -> List<ModuleProtocol.Event>) {
        val (afterId, revision) = mutations.withLock { latestIdLocked() to clearRevision.get() }
        val incoming = read(afterId)
        mutations.withLock { if (revision == clearRevision.get()) insertFresh(incoming) }
    }

    private suspend fun insertFresh(events: List<ModuleProtocol.Event>) {
        val cleared = readCutoff()
        val fresh = events.filter { it.id > cleared }
        if (fresh.isEmpty()) return
        dao.insert(fresh.map {
            EventEntity(it.id, it.time, it.packageName, it.reason, 0, it.detail)
        })
    }

    suspend fun latestId(): Long = mutations.withLock { latestIdLocked() }

    private suspend fun latestIdLocked(): Long = maxOf(dao.maxId() ?: 0, readCutoff())

    suspend fun prune() = mutations.withLock {
        dao.deleteOlderThan(wall() - RETENTION_MS)
        dao.trimTo(MAX_EVENTS)
    }

    suspend fun clear() = clear(upTo = 0)

    internal suspend fun clear(upTo: Long) {
        mutations.withLock {
            val cutoff = maxOf(latestIdLocked(), wall(), upTo)
            withContext(NonCancellable) {
                saveCutoff(cutoff)
                dao.deleteAll()
                clearRevision.incrementAndGet()
            }
        }
    }

    private fun EventEntity.toModel() = StopEvent(
        id = id,
        time = time,
        packageName = packageName,
        reason = StopReason.of(reason),
        detail = detail,
    )

    companion object {
        /** The design keeps seven days of local diagnostic history. */
        val RETENTION_MS = TimeUnit.DAYS.toMillis(7)
        private const val KEY_CLEARED_UP_TO = "cleared_up_to"
        private const val MAX_EVENTS = 5_000
    }
}
