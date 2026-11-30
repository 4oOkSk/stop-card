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
}
