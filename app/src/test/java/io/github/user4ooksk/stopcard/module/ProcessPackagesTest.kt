package io.github.user4ooksk.stopcard.module

import org.junit.Assert.*
import org.junit.Test

class ProcessPackagesTest {
    private class ProcessRecord(val mPkgList: Any?)
    private class LegacyRecord(val pkgList: Map<*, *>)
    private class PackageList {
        val names = arrayOf("shared.one", "shared.two")
        fun getPackageListLocked() = names
        fun getPackageNames(): Collection<String> = error("Prefer the locked getter")
    }

    private fun names(record: Any) = buildList {
        ProcessPackages.forEach(record, "primary") { add(it) }
    }

    @Test fun android17PackageListUsesLockedGetter() {
        val packages = PackageList()
        val record = ProcessRecord(packages)
        assertSame(packages.names, ProcessPackages.read(record))
        assertEquals(listOf("primary", "shared.one", "shared.two"), names(record))
    }

    @Test fun wrapperFallsBackToPackageNamesCollectionOrLegacyGetter() {
        val collection = object {
            fun getPackageListLocked(index: Int) = arrayOf(index.toString())
            fun getPackageNames(): Collection<String> = setOf("shared")
        }
        val legacy = object {
            fun getPackageList() = mapOf("legacy" to 1)
            fun getPackageNames() = listOf("wrong")
        }
        repeat(2) {
            assertEquals(listOf("primary", "shared"), names(ProcessRecord(collection)))
            assertEquals(listOf("primary", "legacy"), names(ProcessRecord(legacy)))
        }
    }

    @Test fun processPackageNamesTakesPrecedenceOverField() {
        val record = object {
            val mPkgList = PackageList()
            fun getPackageList() = "unsupported"
            fun getProcessPackageNames() = listOf("shared")
        }
        assertEquals(listOf("primary", "shared"), names(record))
    }

    @Test fun legacyProcessGetterTakesPrecedenceOverProcessPackageNames() {
        val record = object {
            fun getPackageList() = arrayOf("legacy", null)
            fun getProcessPackageNames() = arrayOf("wrong")
        }
        assertEquals(listOf("primary", "legacy"), names(record))
    }

    @Test fun directFieldsUseOriginalContainersAndOnlyStringNames() {
        val map = mapOf("shared" to "value", 1 to 2)
        assertSame(map, ProcessPackages.read(LegacyRecord(map)))
        assertEquals(listOf("primary", "shared"), names(LegacyRecord(map)))
        for (value in listOf(arrayOf<Any>("shared", 1), listOf("shared", null), map)) {
            val record = ProcessRecord(value)
            assertSame(value, ProcessPackages.read(record))
            assertEquals(listOf("primary", "shared"), names(record))
        }
    }

    @Test fun unknownLayoutsAndNullListsKeepOnlyPrimaryWithoutReadingWrapperFields() {
        val unknown = object {
            val mPkgList = mapOf("private" to 1)
            fun getPackageListLocked() = 42
        }
        for (record in listOf(Any(), ProcessRecord(null), ProcessRecord(unknown))) {
            assertNull(ProcessPackages.read(record))
            assertEquals(listOf("primary"), names(record))
        }
    }

    @Test fun allContainersEnforceTheSameSizeLimit() {
        for (size in 4096..4097) {
            val entries = List(size) { it.toString() }
            for (value in listOf(entries, entries.toTypedArray(), entries.associateWith { 1 })) {
                val record = ProcessRecord(value)
                if (size == 4096) assertEquals(size + 1, names(record).size)
                else assertThrows(IllegalArgumentException::class.java) { names(record) }
            }
        }
    }
}
