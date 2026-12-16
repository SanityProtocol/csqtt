package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerCountPolicyTest {

    @Test
    fun everySupportedTotalRemainsAnExactMultipleOfTen() {
        val supported = (1..CsqttConstants.Tunnel.MAX_WORKERS / CsqttConstants.Tunnel.WORKERS_PER_GROUP)
            .map { it * CsqttConstants.Tunnel.WORKERS_PER_GROUP }
        for ((groups, workers) in supported.withIndex()) {
            assertEquals(workers, WorkerCountPolicy.normalize(workers))
            assertEquals(groups + 1, workers / CsqttConstants.Tunnel.WORKERS_PER_GROUP)
        }
        assertEquals(100, supported.last())
        assertEquals(100, WorkerCountPolicy.normalize(CsqttConstants.Tunnel.MAX_WORKERS))
    }

    @Test
    fun aCountStoredByAnOlderBuildIsWhatItRanAs() {
        // 2.5.3 ran a count in whole tens, so its stored default of 18 ran as 10: the store's first step, step 9, an
        // older backup and an older settings file keep to that. Fewer than ten it ran as five, which no profile
        // holds any more (the operator, 2026-12-01): ten, the fewest
        for (requested in listOf(Int.MIN_VALUE, 0, 3, 5, 9)) {
            assertEquals("requested $requested", 10, WorkerCountPolicy.wholeGroups(requested))
        }
        for (requested in listOf(10, 18, 19)) {
            assertEquals("requested $requested", 10, WorkerCountPolicy.wholeGroups(requested))
        }
        assertEquals(70, WorkerCountPolicy.wholeGroups(75))
        assertEquals(100, WorkerCountPolicy.wholeGroups(250))
        // and with «Экстра потоки» off, or never touched, no more than 70
        assertEquals("a settings file of 2.5.3 holds 18", 10, SettingsStore.countAsItRan(18, extra = false))
        assertEquals(10, SettingsStore.countAsItRan(5, extra = null))
        assertEquals(70, SettingsStore.countAsItRan(100, extra = null))
        assertEquals(100, SettingsStore.countAsItRan(100, extra = true))
        assertEquals(90, SettingsStore.countAsItRan(95, extra = true))
    }


    @Test
    fun aCountIsHeldInTensFromTenUp() {
        // the operator, 2026-12-01: «make the step by 10, not by 5» — a ten is the core's group, one VK entry on one
        // hash. A count stored off the tens (a 5 or a 15 of the builds that stepped by five) reads as the plain
        // rule makes it: the ten under it, ten at least («Doesn't matter, nobody using the app yet»)
        // 0 is «Динамически» (card p3-dynamic-streams), kept as it is: dynamicIsKeptAsItIsHeldByEveryReaderThatCoerces
        for ((requested, held) in listOf(Int.MIN_VALUE to 10, -1 to 10, 3 to 10, 5 to 10, 9 to 10, 10 to 10, 14 to 10, 15 to 10, 18 to 10, 25 to 20, 95 to 90, 99 to 90, 100 to 100, 250 to 100)) {
            assertEquals("requested $requested", held, WorkerCountPolicy.normalize(requested))
        }
        assertEquals("a subscription's node capped at 37", 30, WorkerCountPolicy.normalize(100, maximum = 37))
        assertEquals("a cap below the first stop", 10, WorkerCountPolicy.normalize(100, maximum = 3))
        assertEquals(CsqttConstants.Tunnel.WORKERS_PER_GROUP, WorkerCountPolicy.STEP)
        // a profile's row in «Профили» says the count as it runs, not the number the store holds
        val stored = Store253Snapshots.load(
            """{"strings": {"peer_3": "203.0.113.3", "peer_4": "203.0.113.4", "peer_5": "203.0.113.5"},
                "ints": {"workers_per_hash_3": 15, "workers_per_hash_4": 5, "store_schema_version": 14}}""",
        )
        // a profile that holds no count reads as «Динамически» (card p3-dynamic-streams), where it read as 20 before
        assertEquals(mapOf(3 to 10, 4 to 10, 5 to 0), SettingsStore.profileEntries(stored).associate { it.index to it.workers }.filterKeys { it in 3..5 })
        assertEquals("a new profile starts «Динамически»", CsqttConstants.Tunnel.DYNAMIC_STREAMS, CsqttConstants.Tunnel.DEFAULT_WORKERS)
        assertEquals("«Динамически» grows to the top of the green zone", StreamsPlan.GREEN_PER_HASH, CsqttConstants.Tunnel.DYNAMIC_TOP)
    }

    @Test
    fun theMostAProfileRunsIsTheCoresAndInAutoVkThatModesOwn() {
        // «Экстра потоки» is gone (P3 B3): nothing lifts a maximum, and what is recommended is a count per hash
        assertEquals(CsqttConstants.Tunnel.MAX_WORKERS, WorkerCountPolicy.maximum(accountAutoVk = false))
        assertEquals(CsqttConstants.Tunnel.AUTO_VK_MAX_WORKERS, WorkerCountPolicy.maximum(accountAutoVk = true))
        assertEquals(100, WorkerCountPolicy.normalize(Int.MAX_VALUE, maximum = WorkerCountPolicy.maximum(accountAutoVk = false)))
        assertEquals(70, WorkerCountPolicy.normalize(Int.MAX_VALUE, maximum = WorkerCountPolicy.maximum(accountAutoVk = true)))
    }

    @Test
    fun hashCapacityHasNoHiddenExtraWorkers() {
        assertEquals(10, WorkerCountPolicy.maximumForHashes(1))
        assertEquals(20, WorkerCountPolicy.maximumForHashes(2))
        assertEquals(30, WorkerCountPolicy.maximumForHashes(3))
        assertEquals(40, WorkerCountPolicy.maximumForHashes(4))
        assertEquals(50, WorkerCountPolicy.maximumForHashes(5))
        assertEquals(60, WorkerCountPolicy.maximumForHashes(6))
        assertEquals(70, WorkerCountPolicy.maximumForHashes(7))
    }

    @Test
    fun participantCapacityComesFromLinkBeforeLocalProfileState() {
        assertEquals(
            100,
            WorkerCountPolicy.maximumForSources(
                linkMode = true,
                linkHashCount = 4,
                autoHashMode = false,
                manualHashCount = 0,
            ),
        )
        assertEquals(
            100,
            WorkerCountPolicy.maximumForSources(
                linkMode = false,
                linkHashCount = 4,
                autoHashMode = false,
                manualHashCount = 1,
            ),
        )
        assertEquals(
            100,
            WorkerCountPolicy.maximumForSources(
                linkMode = false,
                linkHashCount = 0,
                autoHashMode = true,
                manualHashCount = 1,
            ),
        )
    }

    @Test
    fun invalidPersistedCountsAreBoundedAndInFives() {
        for (requested in (-1_000..1_000).filter { it != CsqttConstants.Tunnel.DYNAMIC_STREAMS }) {
            val normalized = WorkerCountPolicy.normalize(requested)
            assertTrue(normalized in WorkerCountPolicy.STEP..CsqttConstants.Tunnel.MAX_WORKERS)
            assertEquals(0, normalized % WorkerCountPolicy.STEP)
            assertTrue(normalized <= requested.coerceAtLeast(WorkerCountPolicy.STEP))
        }
    }

    @Test
    fun stalePersistedMaximumIsRecappedByCurrentHashCountAtRuntime() {
        assertEquals(10, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 1))
        assertEquals(20, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 2))
        assertEquals(30, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 3))
        assertEquals(40, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 4))
        assertEquals(50, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 5))
        assertEquals(60, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 6))
        assertEquals(70, WorkerCountPolicy.normalizeForHashes(Int.MAX_VALUE, 7))
    }

    @Test
    fun automaticHashModeAllowsTheFullWorkerRange() {
        for (requested in (-100..300).filter { it != CsqttConstants.Tunnel.DYNAMIC_STREAMS }) {
            val admitted = WorkerCountPolicy.normalize(requested)
            assertTrue(admitted in 5..CsqttConstants.Tunnel.MAX_WORKERS)
            assertEquals(0, admitted % 5)
        }
        assertEquals(100, WorkerCountPolicy.normalize(Int.MAX_VALUE))
    }

    @Test
    fun craftedIntentCountsCannotBypassHashAwareRuntimeAdmission() {
        // 0 is «Динамически», which the core grows from 3 to 20 (dynamicIsKeptAsItIsHeldByEveryReaderThatCoerces)
        for (requested in listOf(Int.MIN_VALUE, -1, 4, 28, 109, Int.MAX_VALUE)) {
            for (hashCount in 1..CsqttConstants.Tunnel.MAX_VK_HASHES) {
                val admitted = WorkerCountPolicy.normalizeForHashes(requested, hashCount)
                assertTrue(admitted in 5..WorkerCountPolicy.maximumForHashes(hashCount))
                assertEquals(0, admitted % WorkerCountPolicy.STEP)
            }
        }
        assertEquals(
            100,
            WorkerCountPolicy.normalizeForHashValues(
                Int.MAX_VALUE,
                listOf("same", " same ", "same", ""),
            ),
        )
        assertEquals(
            100,
            WorkerCountPolicy.normalizeForHashValues(
                Int.MAX_VALUE,
                listOf("one", "two", "three", "four", "five", "six", "ignored-seventh"),
            ),
        )
    }


    @Test
    fun automaticCallFailureCanRedistributeWholeGroupsAcrossCreatedHashes() {
        assertEquals(
            100,
            WorkerCountPolicy.normalizeForHashValues(
                Int.MAX_VALUE,
                listOf("one", "two", "three", "four", "five"),
                allowRedistribution = true,
            ),
        )
    }

    @Test
    fun manualHashesSupportFullWorkerRangeUpToMaxWorkers() {
        assertEquals(
            30,
            WorkerCountPolicy.normalizeForHashValues(
                30,
                listOf("hash1_at_least_16_chars", "hash2_at_least_16_chars"),
                allowRedistribution = false,
            ),
        )
        assertEquals(
            100,
            WorkerCountPolicy.normalizeForHashValues(
                100,
                listOf("hash1_at_least_16_chars", "hash2_at_least_16_chars"),
                allowRedistribution = false,
            ),
        )
        assertEquals(
            50,
            WorkerCountPolicy.normalizeForHashValues(
                50,
                listOf("single_hash_at_least_16_chars"),
                allowRedistribution = false,
            ),
        )
    }

    /** Card p3-dynamic-streams: «Динамически» is 0 in the key, and every reader that coerces a count keeps it. */
    @Test
    fun dynamicIsKeptAsItIsHeldByEveryReaderThatCoerces() {
        assertEquals(0, WorkerCountPolicy.normalize(0))
        assertEquals(0, WorkerCountPolicy.normalize(0, maximum = 40))
        assertEquals(true, WorkerCountPolicy.dynamic(0))
        assertEquals(false, WorkerCountPolicy.dynamic(10))
        // a count stays what it was: under ten reads as ten, as before
        assertEquals(10, WorkerCountPolicy.normalize(5))
        assertEquals(10, WorkerCountPolicy.normalize(-1))
    }

    /** Card p3-dynamic-streams (review F8): «Динамически»'s top is 20, or a subscription's power below it. */
    @Test
    fun `the dynamic top is a power below twenty`() {
        assertEquals(20, WorkerCountPolicy.dynamicTop(null))
        assertEquals(10, WorkerCountPolicy.dynamicTop(10))
        assertEquals("the line under the slider says 10 for 15 (whole tens): so does the core", 10, WorkerCountPolicy.dynamicTop(15))
        assertEquals(StreamsSlider.dynamicReach(15), WorkerCountPolicy.dynamicTop(15))
        assertEquals(20, WorkerCountPolicy.dynamicTop(40))
        assertEquals("a power the slider ignores is none", 20, WorkerCountPolicy.dynamicTop(5))
    }
}
