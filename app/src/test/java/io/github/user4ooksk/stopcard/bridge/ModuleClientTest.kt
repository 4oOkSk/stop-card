package io.github.user4ooksk.stopcard.bridge

import io.github.user4ooksk.stopcard.module.ModuleProtocol
import io.github.user4ooksk.stopcard.policy.AppKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModuleClientTest {
    private val key = AppKey(0, "a", 10001, 1, "a".repeat(64))
    private val desired = ModuleProtocol.Config(selfPackage = "example.controller", enabled = true,
        configGeneration = 7, stopIdleBackground = false, exceptionIdentities = setOf(key))
    private val legacy = JSONObject(desired.copy(configGeneration = 12).toJson()).put("protocol", 2).toString()
    private val connected = ModuleClient.State.Connected(ModuleProtocol.ModuleState())

    @Test fun mismatchedOrUnconfirmedAgentNeverUpgradesDisk() {
        assertNull(ModuleProtocol.Config.fromJson(legacy))
        val mismatch = ModuleClient.State.Failed(ModuleClient.FailureReason.VERSION_MISMATCH, "old")
        for (state in listOf(mismatch, ModuleClient.State.Waiting, ModuleClient.State.NoRoot)) {
            assertThrows(IllegalStateException::class.java) {
                ModuleClient.upgradeLegacy(desired, legacy, desired.selfPackage, 0, state)
            }
        }
    }

    @Test fun upgradePreservesLocalRulesAndAdvancesBeyondEveryKnownGeneration() {
        for ((local, loaded, expected) in listOf(Triple(7L, 9L, 13L), Triple(14L, 9L, 15L), Triple(14L, 20L, 21L))) {
            val next = ModuleClient.upgradeLegacy(desired.copy(configGeneration = local), legacy, desired.selfPackage, loaded, connected)
            assertEquals(desired.copy(configGeneration = expected), ModuleProtocol.Config.fromJson(next.toJson()))
        }
    }

    @Test fun invalidAndForeignDocumentsAreNeverReplaced() {
        val invalid = listOf("protocol" to 4, "protocol" to "2", "selfPackage" to "other", "userId" to 1,
            "configGeneration" to -1, "configGeneration" to 1.5, "enabled" to "yes", "exceptionIdentities" to "broken")
        for (text in invalid.map { (k, v) -> JSONObject(legacy).put(k, v).toString() } + listOf("{", "$legacy{}")) {
            val failure = assertThrows(IllegalStateException::class.java) {
                ModuleClient.upgradeLegacy(desired, text, desired.selfPackage, 0, connected)
            }
            assertEquals("系统配置无效", failure.message)
        }
    }

    @Test fun replacementBetweenClickAndSubmissionIsRejected() {
        assertTrue(ModuleClient.matchesInstallations(setOf(key)) { key })
        assertFalse(ModuleClient.matchesInstallations(setOf(key)) { key.copy(installedAt = 2) })
        assertFalse(ModuleClient.matchesInstallations(setOf(key)) { null })
    }

    @Test fun incompleteBatchWaitsForConfirmation() {
        assertNull(ModuleClient.receipt(1, "{\"a\":\"stop"))
        val receipt = ModuleClient.receipt(1, """{"a":"stopped","<omitted>":2}""") as ModuleClient.CommandOutcome.Completed
        assertEquals(2, receipt.omitted)
        assertEquals("stopped", receipt.outcomes["a"])
    }
}
