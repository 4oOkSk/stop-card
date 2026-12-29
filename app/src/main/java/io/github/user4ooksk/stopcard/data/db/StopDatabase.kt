package io.github.user4ooksk.stopcard.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "rules")
data class RuleEntity(
    @PrimaryKey val packageName: String,
    val mode: String,
    val userId: Int? = null,
    val uid: Int? = null,
    val installedAt: Long? = null,
    val signer: String? = null,
)

@Entity(tableName = "events", indices = [Index("time"), Index("packageName")])
data class EventEntity(
    @PrimaryKey val id: Long,
    val time: Long,
    val packageName: String,
    val reason: String,
    val detail: String = "",
)

private const val STOP_REASONS = "reason IN ('card_removed','manual','unlicensed_running','closed_app_restarted')"

@Dao
interface RuleDao {
    @Query("SELECT * FROM rules")
    fun observeAll(): Flow<List<RuleEntity>>

    @Query("SELECT * FROM rules")
    suspend fun all(): List<RuleEntity>

    @Upsert
    suspend fun upsert(rules: List<RuleEntity>)

    @Query("DELETE FROM rules WHERE packageName IN (:packageNames)")
    suspend fun delete(packageNames: List<String>)

    @Query("DELETE FROM rules")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(rules: List<RuleEntity>) {
        deleteAll()
        upsert(rules)
    }

    @Transaction
    suspend fun applyChanges(remove: List<String>, put: List<RuleEntity>) {
        if (remove.isNotEmpty()) delete(remove)
        if (put.isNotEmpty()) upsert(put)
    }
}

@Dao
interface EventDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(events: List<EventEntity>)

    @Query("SELECT * FROM events WHERE time >= :since ORDER BY time DESC")
    fun observeSince(since: Long): Flow<List<EventEntity>>

    @Query("SELECT * FROM events ORDER BY time DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<EventEntity>>

    @Query("SELECT COUNT(*) FROM events WHERE packageName = :packageName AND time >= :since AND " + STOP_REASONS)
    fun observeStopCountForPackage(packageName: String, since: Long): Flow<Int>

    @Query("SELECT * FROM events WHERE packageName = :packageName ORDER BY time DESC LIMIT :limit")
    fun observeForPackage(packageName: String, limit: Int): Flow<List<EventEntity>>

    @Query("SELECT MAX(id) FROM events")
    suspend fun maxId(): Long?

    @Query("DELETE FROM events WHERE time < :before")
    suspend fun deleteOlderThan(before: Long)

    @Query("DELETE FROM events")
    suspend fun deleteAll()

    @Query("DELETE FROM events WHERE id NOT IN (SELECT id FROM events ORDER BY time DESC LIMIT :max)")
    suspend fun trimTo(max: Int)
}

@Database(entities = [RuleEntity::class, EventEntity::class], version = 3)
abstract class StopDatabase : RoomDatabase() {
    abstract fun rules(): RuleDao

    abstract fun events(): EventDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rules ADD COLUMN userId INTEGER")
                db.execSQL("ALTER TABLE rules ADD COLUMN uid INTEGER")
                db.execSQL("ALTER TABLE rules ADD COLUMN installedAt INTEGER")
                db.execSQL("ALTER TABLE rules ADD COLUMN signer TEXT")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE rules_new (packageName TEXT NOT NULL PRIMARY KEY, mode TEXT NOT NULL, " +
                    "userId INTEGER, uid INTEGER, installedAt INTEGER, signer TEXT)")
                db.execSQL("INSERT INTO rules_new SELECT packageName, mode, userId, uid, installedAt, signer FROM rules")
                db.execSQL("DROP TABLE rules")
                db.execSQL("ALTER TABLE rules_new RENAME TO rules")
                db.execSQL("CREATE TABLE events_new (id INTEGER NOT NULL PRIMARY KEY, time INTEGER NOT NULL, " +
                    "packageName TEXT NOT NULL, reason TEXT NOT NULL, detail TEXT NOT NULL)")
                db.execSQL("INSERT INTO events_new SELECT id, time, packageName, " +
                    "CASE WHEN reason IN ('last_visible','flow_finished') THEN 'card_removed' ELSE reason END, detail " +
                    "FROM events WHERE reason NOT IN ('review','canceled')")
                db.execSQL("DROP TABLE events")
                db.execSQL("ALTER TABLE events_new RENAME TO events")
                db.execSQL("CREATE INDEX index_events_time ON events(time)")
                db.execSQL("CREATE INDEX index_events_packageName ON events(packageName)")
            }
        }

        fun create(context: Context): StopDatabase =
            Room.databaseBuilder(context, StopDatabase::class.java, "stopcard.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}
