package io.github.user4ooksk.stopcard.data

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.user4ooksk.stopcard.data.db.StopDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

class StopDatabaseMigrationTest {
    @Test fun `migration adds only the nullable identity columns exported by schema 2`() {
        val statements = mutableListOf<String>()
        val database = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            check(method.name == "execSQL" && args?.size == 1)
            statements += requireNotNull(args)[0] as String
            null
        } as SupportSQLiteDatabase
        val migration = StopDatabase.MIGRATION_1_2
        assertEquals(1, migration.startVersion)
        assertEquals(2, migration.endVersion)
        migration.migrate(database)

        val before = schema(1)
        val after = schema(2)
        assertEquals(before.keys, after.keys)
        assertEquals(before.getValue("events").toString(), after.getValue("events").toString())
        val rulesBefore = before.getValue("rules")
        val rulesAfter = after.getValue("rules")
        assertEquals(rulesBefore.getJSONObject("primaryKey").toString(), rulesAfter.getJSONObject("primaryKey").toString())

        val fieldsBefore = rulesBefore.getJSONArray("fields").objects()
        val fieldsAfter = rulesAfter.getJSONArray("fields").objects()
        assertEquals(fieldsBefore.map(JSONObject::toString), fieldsAfter.take(fieldsBefore.size).map(JSONObject::toString))
        val fieldsAdded = fieldsAfter.drop(fieldsBefore.size)
        assertEquals(setOf("userId", "uid", "installedAt", "signer"), fieldsAdded.map { it.getString("columnName") }.toSet())
        val expected = fieldsAdded.map { field ->
            assertFalse(field.optBoolean("notNull"))
            assertFalse(field.has("defaultValue"))
            "ALTER TABLE rules ADD COLUMN ${field.getString("columnName")} ${field.getString("affinity")}"
        }
        assertEquals(expected, statements)

        val addedSql = fieldsAdded.joinToString("") { ", `${it.getString("columnName")}` ${it.getString("affinity")}" }
        assertEquals(rulesBefore.getString("createSql").replace(", PRIMARY KEY", "$addedSql, PRIMARY KEY"), rulesAfter.getString("createSql"))
    }

    private fun schema(version: Int): Map<String, JSONObject> {
        val directory = sequenceOf(File("schemas"), File("app/schemas")).first { it.isDirectory }
        val file = File(directory, "io.github.user4ooksk.stopcard.data.db.StopDatabase/$version.json")
        val schema = JSONObject(file.readText()).getJSONObject("database")
        assertEquals(version, schema.getInt("version"))
        return schema.getJSONArray("entities").objects().associateBy { it.getString("tableName") }
    }

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test fun bothMigrationsPreserveRulesConvertEventsAndMatchExportedSchema() {
        val sql = mutableListOf<String>()
        val db = Proxy.newProxyInstance(SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
            check(method.name == "execSQL")
            sql += args!![0] as String
            null
        } as SupportSQLiteDatabase
        fun create(version: Int) = schema(version).flatMap { (name, entity) ->
            val indices = entity.optJSONArray("indices")?.objects().orEmpty()
            (listOf(entity) + indices).map { it.getString("createSql").replace("${'$'}{TABLE_NAME}", name) }
        }
        sql += create(1)
        sql += "INSERT INTO rules VALUES ('legacy','ALLOW',1,NULL,12)"
        StopDatabase.MIGRATION_1_2.migrate(db)
        sql += "INSERT INTO rules VALUES ('app','ALLOW',1,NULL,13,0,10001,14,'signer')"
        listOf("last_visible", "flow_finished", "review", "canceled", "manual").forEachIndexed { i, reason ->
            sql += "INSERT INTO events(id,time,packageName,reason,sinceLeftMs,detail) VALUES ($i,10,'app','$reason',0,'d')"
        }
        StopDatabase.MIGRATION_2_3.migrate(db)
        // The Linux test environment supplies Python's standard SQLite driver.
        val script = """
            import sqlite3, json, sys
            actual, expected = [sqlite3.connect(':memory:') for _ in range(2)]
            for connection, statements in zip((actual, expected), json.load(sys.stdin)):
                for statement in statements: connection.execute(statement)
            for table in ('rules','events'):
                pragma = 'PRAGMA table_info(' + table + ')'
                assert actual.execute(pragma).fetchall() == expected.execute(pragma).fetchall()
            def indices(db):
                return {r[1]: (r[2], db.execute('PRAGMA index_info('+r[1]+')').fetchall()) for r in db.execute('PRAGMA index_list(events)')}
            assert indices(actual) == indices(expected) and len(indices(actual)) == 2
            assert actual.execute('SELECT * FROM rules ORDER BY packageName').fetchall() == [('app','ALLOW',0,10001,14,'signer'),('legacy','ALLOW',None,None,None,None)]
            assert actual.execute('SELECT * FROM events ORDER BY id').fetchall() == [(0,10,'app','card_removed','d'),(1,10,'app','card_removed','d'),(4,10,'app','manual','d')]
        """.trimIndent()
        val process = ProcessBuilder("python3", "-c", script).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(JSONArray(listOf(sql, create(3))).toString()) }
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.waitFor())
    }
}
