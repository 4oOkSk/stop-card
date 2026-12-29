package io.github.user4ooksk.stopcard.policy

import org.junit.Assert.*
import org.junit.Test

class PermissionPolicyTest {
    private val a = AppKey(0, "shop.app", 10001, 1, "a")
    private val b = AppKey(0, "pay.app", 10002, 2, "b")
    private val c = AppKey(0, "bank.app", 10003, 3, "c")
    private val t1 = TaskKey(0, 1, "boot")
    private val t2 = TaskKey(0, 2, "boot")
    private val rule = AccessRule(enabled = true, observe = false, generation = 1)
    private fun policy() = PermissionPolicy().apply {
        setApps(listOf(a, b, c), 0); configure(rule, 0); pause(false, 0); reconcile(world(), 1)
    }
    private fun task(key: TaskKey = t1, pkg: String = a.packageName, visible: Boolean = false, eligible: Boolean = true) =
        TaskFact(key, pkg, setOf(pkg), if (visible) setOf(pkg) else emptySet(), eligible)
    private fun world(vararg tasks: TaskFact, complete: Boolean = true, boot: String = "boot", visible: Set<String> = emptySet()) =
        WorldSnapshot(tasks.toList(), visible, complete, boot)
    private fun target(app: AppKey = a, kind: EntryKind = EntryKind.SERVICE, name: String = "Component") =
        CallTarget(app.packageName, "${app.packageName}/$name", kind)
    private fun opened(p: PermissionPolicy) {
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, 100)
        p.reconcile(world(task(visible = true)), 100)
        p.reconcile(world(task()), 101)
    }
    private fun closing(p: PermissionPolicy): StopTicket {
        p.removed(t1, a.packageName, true, 200); p.reconcile(world(), 201)
        assertTrue(p.stops(201).isEmpty())
        return p.stops(701).single()
    }
    private fun stopped(p: PermissionPolicy, app: AppKey = a, at: Long = 10) {
        val ticket = p.manual(app.packageName)!!
        assertTrue(p.valid(ticket))
        p.completed(ticket, true, false, at)
    }

    @Test fun freshInventoryAndNewProcessesAreNotPermissionViolations() {
        val p = policy()
        for (kind in EntryKind.entries) assertTrue(p.entry(0, target(kind = kind), b).allow)
        p.running(setOf(a.packageName), 3, baseline = true)
        p.running(setOf(a.packageName, b.packageName), 4, baseline = false)
        p.runningWithoutPermission(c.packageName, 5)
        assertTrue(p.stops(100_000).isEmpty())
        assertTrue(p.views().all { it.running })
    }

    @Test fun installerOpenAndAllOtherActivitiesBelongToAndroidEvenAfterAStop() {
        val p = policy(); stopped(p)
        for (caller in listOf(null, b, a)) assertTrue(p.entry(0, target(kind = EntryKind.ACTIVITY), caller).allow)
        assertTrue(p.isRestricted(a.packageName)) // Admission alone does not pretend a page started.
        p.starting(a.packageName, 12)
        assertTrue(p.entry(0, target(kind = EntryKind.PROVIDER), b).allow)
        p.opened(a.packageName, null, OpenSource.ACTIVITY, 14)
        assertFalse(p.isRestricted(a.packageName))
    }

    @Test fun onlySuccessfulStopRestrictsKnownBackgroundCallers() {
        val p = policy(); opened(p)
        val ticket = closing(p)
        assertTrue(p.entry(0, target(), b).allow)
        p.completed(ticket, false, false, 703)
        assertTrue(p.entry(0, target(), b).allow)
        p.completed(ticket, true, false, 705)
        for (kind in EntryKind.entries.filter { it != EntryKind.ACTIVITY }) {
            assertFalse(p.entry(0, target(kind = kind), b).allow)
        }
        assertTrue(p.entry(0, target(c), b).allow)
    }

    @Test fun unknownCallerSystemAndOtherUsersFailOpen() {
        val p = policy(); stopped(p)
        assertTrue(p.entry(0, target()).allow)
        assertTrue(p.entry(0, target(), b.copy(installedAt = 99)).allow)
        val system = AppKey(0, "android", 1000, 1, "platform")
        p.setApps(listOf(a, b, c, system), 12)
        assertTrue(p.entry(0, target(), system).allow)
        assertTrue(p.entry(10, target(), b).allow)
    }

    @Test fun lastCardUserCloseWaitsForReviewAndExplicitStopSuccess() {
        val p = policy(); opened(p)
        val ticket = closing(p)
        assertTrue(p.valid(ticket))
        assertNotEquals("stopped", p.views().single().state)
        p.completed(ticket, true, false, 702)
        assertEquals("stopped", p.views().single().state)
        assertTrue(p.isRestricted(a.packageName))
    }

    @Test fun ordinaryFinishOrProcessAppearanceCannotCreateCloseIntent() {
        val p = policy(); opened(p)
        p.removed(t1, a.packageName, false, 200)
        p.reconcile(world(), 201)
        p.runningWithoutPermission(a.packageName, 202)
        p.visible(b.packageName, t2, true, 203)
        p.visible(b.packageName, t2, false, 204)
        p.reconcile(world(), 205)
        assertTrue(p.stops(100_000).isEmpty())
    }

    @Test fun multipleDocumentCardsSurviveOriginalCardRemoval() {
        val p = policy(); opened(p)
        val t3 = t2.copy(taskId = 3)
        p.visible(a.packageName, t2, true, 150, "doc2")
        p.visible(a.packageName, t2, false, 151, "doc2")
        p.visible(a.packageName, t3, true, 152, "doc3")
        p.visible(a.packageName, t3, false, 153, "doc3")
        p.reconcile(world(task(), task(t2), task(t3)), 154)
        assertEquals(3, p.views().single().cards)
        p.removed(t1, a.packageName, true, 200)
        p.reconcile(world(task(t2), task(t3)), 201)
        assertEquals(2, p.views().single().cards)
        assertTrue(p.stops(701).isEmpty())
        p.removed(t2, a.packageName, true, 702)
        p.reconcile(world(task(t3)), 703)
        assertTrue(p.stops(1203).isEmpty())
        p.removed(t3, a.packageName, true, 1204)
        p.reconcile(world(), 1205)
        assertTrue(p.stops(1205).isEmpty())
        assertTrue(p.valid(p.stops(1705).single()))
    }

    @Test fun actualVisiblePageActivatesOnlyItsOwnEligibleTask() {
        val p = policy()
        p.reconcile(world(task(t1, visible = true), task(t2)), 100)
        assertEquals(1, p.views().single().cards)
        p.reconcile(world(task(t1), task(t2)), 101)
        assertEquals(1, p.views().single().cards)
    }

    @Test fun swipingOneDocumentThenNaturallyClosingAnotherCreatesNoStop() {
        val p = policy()
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, 10, eligible = true)
        p.opened(a.packageName, t2, OpenSource.ACTIVITY, 11, eligible = true)
        p.removed(t1, a.packageName, true, 12)
        p.removed(t2, a.packageName, false, 13)
        p.reconcile(world(), 14)
        assertTrue(p.stops(10_000).isEmpty())
        assertTrue(p.stops(10_500).isEmpty())
    }

    @Test fun historicCardSwipeAfterRestartDoesNotCreateStop() {
        val p = policy()
        val history = t1.copy(boot = "restarted")
        p.reconcile(world(task(history), boot = "restarted"), 10)
        p.removed(history, a.packageName, true, 11)
        p.reconcile(world(boot = "restarted"), 12)
        assertTrue(p.stops(20).isEmpty())
        assertTrue(p.stops(520).isEmpty())
    }

    @Test fun olderSnapshotCannotEraseActivationOrTheNewWindow() {
        val p = policy()
        p.reconcile(world().copy(snapshotSeq = 1), 10)
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, 11, snapshotSeq = 3, eligible = true)
        p.visible(a.packageName, t1, true, 12, "visible", snapshotSeq = 3, eligible = true)
        p.reconcile(world().copy(snapshotSeq = 2, windows = emptyMap()), 13)
        assertEquals(1, p.views().single().cards)
        assertTrue(p.views().single().visible)
        p.reconcile(world(task(t1)).copy(snapshotSeq = 3, windows = emptyMap()), 14)
        assertEquals("card", p.views().single().state)
        p.reconcile(world().copy(snapshotSeq = 2), 15)
        assertEquals(1, p.views().single().cards)
    }

    @Test fun excludedPagesAndPipAreProtectedWithoutInventingCards() {
        val p = policy(); opened(p)
        p.reconcile(world(task(visible = true, eligible = false)), 200)
        assertEquals(0, p.views().single().cards)
        assertEquals("visible", p.views().single().state)
        p.reconcile(world(task()), 201)
        assertEquals(1, p.views().single().cards)
        assertTrue(p.stops(10_000).isEmpty())
    }

    @Test fun reopeningBeforeProcessStartCancelsOldStopWithoutCallerProof() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.starting(a.packageName, 702)
        assertFalse(p.valid(ticket))
        p.runningWithoutPermission(a.packageName, 703)
        p.reconcile(world(), 10_000)
        assertTrue(p.stops(10_000).isEmpty())
        p.opened(a.packageName, t2, OpenSource.ACTIVITY, 10_001)
        p.reconcile(world(task(t2)), 10_002)
        assertEquals(1, p.views().single().cards)
    }

    @Test fun rejectedNativeActivityCannotRevokeAnExistingRestriction() {
        val p = policy(); stopped(p)
        p.starting(a.packageName, 11)
        p.reconcile(world(), 100_000)
        assertTrue(p.isRestricted(a.packageName))
        assertFalse(p.entry(0, target(), b).allow)
        assertTrue(p.stops(100_501).isEmpty()) // It is still stopped; no extra force-stop.
    }

    @Test fun historicalTasksAndInitializationAreNeverSwept() {
        val p = PermissionPolicy().apply {
            setApps(listOf(a), 0); configure(rule, 0); pause(false, 0)
            reconcile(world(task()), 100)
        }
        assertEquals(0, p.views().single().cards)
        assertTrue(p.entry(0, target(), a).allow)
        assertTrue(p.stops(100_000).isEmpty())
    }

    @Test fun initialExplicitCloseIsRetainedUntilFactsBecomeReady() {
        val p = PermissionPolicy()
        p.setApps(listOf(a), 0); p.configure(rule, 0); p.pause(false, 0)
        p.removed(t1, a.packageName, true, 1)
        assertTrue(p.stops(2).isEmpty())
        p.reconcile(world(), 100)
        assertTrue(p.stops(100).isEmpty())
        assertEquals("user_closed", p.stops(600).single().reason)
    }

    @Test fun activeCardCallerCanUseStoppedDependenciesWithoutComponentOrTouchProof() {
        val p = policy(); stopped(p, b)
        opened(p)
        for (kind in listOf(EntryKind.SERVICE, EntryKind.BIND, EntryKind.PROVIDER, EntryKind.BROADCAST)) {
            assertTrue(p.entry(0, target(b, kind, "Different"), a).allow)
        }
        assertFalse(p.entry(0, target(b), c).allow)
        val flow = p.beginFlow(a.packageName, "source", target(b), 104, observed = true)!!
        assertTrue(p.entry(0, target(b, EntryKind.BIND, "Other"), c).allow)
        assertTrue(p.extendFlow(flow, b.packageName, target(c, EntryKind.SERVICE), 106))
        assertEquals("operation", p.views().first { it.app == c }.state)
    }

    @Test fun completedOperationAloneDoesNotStopItsParticipants() {
        val p = policy()
        val service = target(b)
        p.beginFlow(a.packageName, "source", service, 100)!!
        assertTrue(p.componentStarted("service", a, service, 101))
        assertTrue(p.componentRemoved("service", 102))
        assertFalse(p.componentRemoved("service", 103))
        assertTrue(p.liveFlowIds().isEmpty())
        assertTrue(p.stops(100_000).isEmpty())
        assertTrue(p.entry(0, target(b), c).allow)
    }

    @Test fun pendingUserCloseWaitsForLastUnbindAndActualDestructionBeyondTimeout() {
        val p = policy()
        val service = target(b, EntryKind.BIND)
        val flow = p.beginFlow(a.packageName, "source", service, 100)!!
        assertTrue(p.bind(flow, "connection", service, 101, a))
        p.componentStarted("service-record", a, service, 102)
        p.opened(b.packageName, t2, OpenSource.ACTIVITY, 102, eligible = true)
        p.reconcile(world(task(t2, b.packageName)), 102)
        p.removed(t2, b.packageName, true, 103)
        p.reconcile(world(), 100_000)
        assertTrue(p.stops(100_000).isEmpty())
        p.unbind("connection", 100_001)
        assertTrue(p.stops(150_000).isEmpty())
        p.componentRemoved("service-record", 150_001)
        p.reconcile(world(), 150_002)
        assertTrue(p.stops(150_002).isEmpty())
        assertEquals(b, p.stops(150_502).single().app)
    }

    @Test fun orderedBroadcastRecordProtectsGapBetweenReceivers() {
        val p = policy()
        val broadcast = target(b, EntryKind.BROADCAST)
        p.beginFlow(a.packageName, null, broadcast, 100)!!
        p.componentStarted("record", a, broadcast, 101)
        p.componentStarted("receiver0", a, broadcast, 102)
        p.opened(b.packageName, t2, OpenSource.ACTIVITY, 102, eligible = true)
        p.reconcile(world(task(t2, b.packageName)), 102)
        p.removed(t2, b.packageName, true, 103)
        p.componentRemoved("receiver0", 104)
        p.reconcile(world(), 100_000)
        assertTrue(p.stops(100_000).isEmpty())
        p.componentStarted("receiver1", a, broadcast, 100_001)
        p.componentRemoved("receiver1", 100_002)
        p.componentRemoved("record", 100_003)
        p.reconcile(world(), 100_004)
        assertTrue(p.stops(100_004).isEmpty())
        assertEquals(b, p.stops(100_504).single().app)
    }

    @Test fun idleOperationExpiresWithoutCreatingCloseIntent() {
        val p = policy()
        p.beginFlow(a.packageName, null, target(b), 100)
        p.reconcile(world(), 30_100)
        assertTrue(p.liveFlowIds().isEmpty())
        assertTrue(p.stops(30_600).isEmpty())
    }

    @Test fun systemBindingCreatedPausedSurvivesResumeAndHiddenTimeout() {
        val p = policy(); p.pause(true, 100)
        val tile = target(b, EntryKind.BIND)
        val flow = p.beginFlow(a.packageName, null, tile, 101, systemBinding = true)!!
        assertEquals(flow, p.beginFlow(a.packageName, null, tile, 102, systemBinding = true))
        p.bind(flow, "tile", tile, 103, a); p.componentStarted("service", a, tile, 104)
        p.opened(b.packageName, t2, OpenSource.ACTIVITY, 104, eligible = true)
        p.reconcile(world(task(t2, b.packageName)), 104)
        p.removed(t2, b.packageName, true, 105)
        p.pause(false, 100_000); p.reconcile(world(), 100_001)
        assertTrue(p.stops(100_001).isEmpty())
        assertTrue(p.systemBound(b))
        assertTrue(p.entry(0, target(b, EntryKind.SERVICE, "Helper"), b).allow)
    }

    @Test fun widgetVpnAndExceptionsCancelPendingStopAndRemovalDoesNotInventOne() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.configure(rule.copy(essential = mapOf(a.packageName to setOf("app_widget", "vpn"))), 702)
        assertFalse(p.valid(ticket)); assertNull(p.manual(a.packageName))
        assertTrue(p.stops(1000).isEmpty())
        p.configure(rule, 1001)
        assertTrue(p.stops(1001).isEmpty())
        assertTrue(p.valid(p.stops(1501).single())) // Existing close intent still applies.
        val q = policy(); q.running(setOf(a.packageName), 2, baseline = false)
        q.configure(rule.copy(exceptions = setOf(a)), 3); q.configure(rule, 4)
        assertTrue(q.stops(100_000).isEmpty())
    }

    @Test fun uncertainCallerDefersResurrectionStopUntilFreshReview() {
        val p = policy(); stopped(p)
        p.reviewLater(a.packageName, 11); p.runningWithoutPermission(a.packageName, 12)
        p.reconcile(world(), 30_010); assertTrue(p.stops(30_010).isEmpty())
        p.reconcile(world(), 30_011); assertTrue(p.stops(30_011).isEmpty())
        assertTrue(p.valid(p.stops(30_511).single()))
    }

    @Test fun completedCloseRestrictsResurrectionButNotUnrelatedProcesses() {
        val p = policy(); stopped(p)
        p.running(setOf(a.packageName, b.packageName), 11, baseline = false)
        assertTrue(p.stops(11).isEmpty())
        assertEquals(listOf(a), p.stops(511).map { it.app })
    }

    @Test fun manualStopRevokesOldThumbnailUntilAnyNativePageOpen() {
        val p = policy(); opened(p); stopped(p, at = 200)
        p.reconcile(world(task()), 201)
        assertEquals("stopped", p.views().single().state)
        assertFalse(p.entry(0, target(), b).allow)
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, 203)
        p.reconcile(world(task()), 204)
        assertEquals("card", p.views().single().state)
        assertFalse(p.isRestricted(a.packageName))
    }

    @Test fun pauseConfigurationAndUnknownFactsInvalidateOldTickets() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.pause(true, 702); assertFalse(p.valid(ticket))
        p.pause(false, 703); p.configure(rule.copy(generation = 2), 704)
        assertFalse(p.valid(ticket)); assertTrue(p.stops(704).isEmpty())
        val next = p.stops(1204).single(); p.unknown(1205)
        assertFalse(p.valid(next)); p.reconcile(world(), 5000)
        assertTrue(p.stops(5000).isEmpty()); assertTrue(p.valid(p.stops(5500).single()))
    }

    @Test fun newUnobservedTaskDefersStopWithoutDeadlineBasedKill() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.reconcile(world(task(t2)), 702)
        assertFalse(p.valid(ticket)); p.reconcile(world(task(t2)), 100_000)
        assertTrue(p.stops(100_000).isEmpty())
    }

    @Test fun installationChangeRevokesRestrictionsExceptionsAndOldTickets() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.completed(ticket, true, false, 702)
        p.configure(rule.copy(exceptions = setOf(a)), 703)
        val replacement = a.copy(installedAt = 99, signer = "new")
        p.setApps(listOf(replacement, b, c), 704); p.reconcile(world(), 705)
        assertFalse(p.valid(ticket)); assertFalse(p.isRestricted(a.packageName))
        assertTrue(p.entry(0, target(), b).allow)
    }

    @Test fun reinstallingSourceDropsOperationWithoutStoppingOtherParticipants() {
        val p = policy(); p.beginFlow(a.packageName, "source", target(b), 100)
        p.setApps(listOf(a.copy(installedAt = 99), b, c), 101)
        assertTrue(p.liveFlowIds().isEmpty()); assertTrue(p.stops(100_000).isEmpty())
    }

    @Test fun sharedUidNewSessionAndUnknownMemberBlockNativeStop() {
        val sibling = b.copy(uid = a.uid)
        val p = policy(); p.setApps(listOf(a, sibling, c), 2); opened(p)
        assertTrue(p.sharedUidBlocksEntry(a, setOf(a.packageName, b.packageName)))
        stopped(p, sibling, at = 150)
        val ticket = closing(p)
        assertTrue(p.valid(ticket, setOf(a.packageName, b.packageName)))
        assertFalse(p.sharedUidBlocksEntry(a, setOf(a.packageName, b.packageName)))
        p.starting(b.packageName, 702)
        assertFalse(p.valid(ticket, setOf(a.packageName, b.packageName)))
        assertFalse(p.valid(ticket, setOf(a.packageName, "unknown")))
    }

    @Test fun sharedUidActiveCardBlocksStopUntilBothSiblingsArePending() {
        val sibling = b.copy(uid = a.uid)
        val group = setOf(a.packageName, sibling.packageName)
        val p = policy(); p.setApps(listOf(a, sibling, c), 2)
        p.opened(a.packageName, t1, OpenSource.LAUNCHER, 10)
        p.opened(sibling.packageName, t2, OpenSource.LAUNCHER, 11)
        p.reconcile(world(task(t1, a.packageName), task(t2, sibling.packageName)), 12)
        p.removed(t1, a.packageName, true, 100)
        p.reconcile(world(task(t2, sibling.packageName)), 101)
        assertTrue(p.stops(102).isEmpty())
        val ticketA = p.stops(700).single { it.app == a }
        assertFalse(p.valid(ticketA, group))
        p.removed(t2, sibling.packageName, true, 710)
        p.reconcile(world(), 711)
        p.stops(712)
        val tickets = p.stops(1_300)
        assertEquals(setOf(a, sibling), tickets.map { it.app }.toSet())
        assertTrue(tickets.all { p.valid(it, group) })
    }

    @Test fun otherUserVisibilityAndNewBootDoNotReuseOldPolicyState() {
        val p = policy(); stopped(p)
        p.reconcile(world(task(t1.copy(userId = 10), visible = true)), 11)
        assertFalse(p.views().any { it.visible })
        p.reconcile(world(boot = "next"), 12)
        assertFalse(p.isRestricted(a.packageName)); assertTrue(p.stops(100_000).isEmpty())
    }

    @Test fun observeOnlyRecordsExplicitCloseAndNeverCreatesRestrictions() {
        val p = policy(); opened(p)
        p.configure(rule.copy(observe = true, generation = 2), 150)
        val ticket = closing(p)
        assertFalse(p.valid(ticket)); p.completed(ticket, false, true, 702)
        assertTrue(p.stops(10_000).isEmpty()); assertFalse(p.isRestricted(a.packageName))
        p.configure(rule.copy(generation = 3), 10_001)
        assertTrue(p.stops(10_001).isEmpty()); assertTrue(p.valid(p.stops(10_501).single()))
    }

    @Test fun failedStopRetriesWithoutRestrictingOrFalselyMarkingStopped() {
        val p = policy(); opened(p); val ticket = closing(p)
        p.completed(ticket, false, false, 702)
        assertFalse(p.isRestricted(a.packageName)); assertNotEquals("stopped", p.views().single().state)
        assertTrue(p.stops(30_701).isEmpty()); assertEquals(1, p.stops(30_702).size)
    }

    @Test fun manualStopCannotInterruptVisibleOperationOrSystemRole() {
        val p = policy(); opened(p); assertNotNull(p.manual(a.packageName))
        p.visible(a.packageName, t1, true, 200); assertNull(p.manual(a.packageName))
        p.visible(a.packageName, t1, false, 201)
        p.beginFlow(a.packageName, null, target(b), 202)
        assertNull(p.manual(a.packageName)); assertNull(p.manual(b.packageName))
    }

    @Test fun unrelatedUnbindAndActivityFinishDoNotMutateFlowsWhilePendingWorkTracksDeadlines() {
        val p = policy()
        assertFalse(p.hasPendingWork())
        assertFalse(p.unbind("unrelated-conn", 50))
        assertFalse(p.activityFinished("unrelated-activity", 51))
        val service = target(b, EntryKind.BIND)
        val flow = p.beginFlow(a.packageName, "source-act", service, 100)!!
        assertTrue(p.hasPendingWork())
        assertTrue(p.bind(flow, "real-conn", service, 101, a))
        assertFalse(p.unbind("unrelated-conn", 102))
        assertTrue(p.activityFinished("source-act", 103))
        assertTrue(p.unbind("real-conn", 104))
        assertFalse(p.hasPendingWork())
    }

    @Test fun oneTargetEndsWhileAnotherTargetKeepsItsOwnLongBinding() {
        val p = policy()
        val service = target(b, EntryKind.BIND)
        val provider = target(c, EntryKind.PROVIDER)
        val flow = p.beginFlow(a.packageName, "source", service, 100)!!
        assertTrue(p.extendFlow(flow, a.packageName, provider, 101))
        assertTrue(p.bind(flow, "long-binding", service, 102, a))
        assertTrue(p.componentStarted("provider", a, provider, 103))
        assertTrue(p.componentRemoved("provider", 104))
        assertEquals(setOf("long-binding"), p.operationTokens())
        assertEquals(0, p.views().single { it.app == c }.flows)
        assertEquals(1, p.views().single { it.app == b }.flows)
        assertFalse(p.componentRemoved("provider", 100_000))
        assertTrue(p.unbind("long-binding", 100_001))
        assertTrue(p.operationTokens().isEmpty())
    }

    @Test fun removingOneTokenReleasesItsWorkInEveryFlowAndIsIdempotent() {
        val p = policy()
        val provider = target(c, EntryKind.PROVIDER)
        for (caller in listOf(a, b)) {
            p.beginFlow(caller.packageName, null, provider, 100)!!
            assertTrue(p.componentStarted("shared-native-token", caller, provider, 101))
        }
        assertEquals(2, p.liveFlowIds().size)
        assertTrue(p.componentRemoved("shared-native-token", 102))
        assertFalse(p.componentRemoved("shared-native-token", 103))
        assertTrue(p.liveFlowIds().isEmpty())
        assertTrue(p.operationTokens().isEmpty())
    }

    @Test fun widgetRemovalProtectsThroughTheEnqueueGapAndUntilTheBroadcastEnds() {
        val platform = AppKey(0, "android", 1000, 1, "platform")
        val p = policy()
        p.setApps(listOf(a, b, c, platform), 2)
        opened(p)
        val ticket = closing(p)
        p.widgetRemoving(a.packageName, 702)
        assertFalse(p.valid(ticket))
        assertTrue(p.stops(900).isEmpty())
        assertTrue(p.widgetQueued("deleted-record", platform, target(kind = EntryKind.BROADCAST), 901))
        p.reconcile(world(), 100_000)
        assertTrue(p.stops(100_000).isEmpty())
        assertTrue(p.componentRemoved("deleted-record", 100_001))
        assertTrue(p.stops(100_002).isEmpty())
        assertEquals(a, p.stops(100_502).single().app)
    }

    @Test fun policyClockIsSampledWhileHoldingItsMonitor() {
        lateinit var p: PermissionPolicy
        var time = 10L
        p = PermissionPolicy {
            assertTrue(Thread.holdsLock(p))
            time++
        }
        p.setApps(listOf(a))
        p.configure(rule)
        p.pause(false)
        p.reconcile(world())
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, at = 100_000)
        p.reconcile(world(task()), at = 1)
        assertTrue(p.valid(p.manual(a.packageName)!!))
    }

    @Test fun restoredDormantPersistedTasksAfterInitialReconcileDoNotBecomeUncertain() {
        val p = policy()
        val dormant = TaskFact(t1, a.packageName, emptySet(), emptySet(), eligible = true)
        p.reconcile(world(dormant), 10)
        val view = p.views().single { it.app == a }
        assertNotEquals("uncertain", view.state)
        assertEquals(0, view.cards)
        val decision = p.entry(0, target(kind = EntryKind.BROADCAST), b)
        assertTrue(decision.allow)
        assertFalse(decision.wouldBlock)
        assertNotEquals("task_provenance_unknown", decision.reason)

        // Swiping a dormant restored card only removes the task without creating a stop.
        p.removed(t1, a.packageName, true, 12)
        p.reconcile(world(), 13)
        assertTrue(p.stops(1_000).isEmpty())

        // Tapping a dormant restored task in Recents still activates it as a normal card.
        val dormant2 = TaskFact(t2, a.packageName, emptySet(), emptySet(), eligible = true)
        p.reconcile(world(dormant2), 1_001)
        p.opened(a.packageName, t2, OpenSource.RECENTS, 1_002)
        p.reconcile(world(task(t2)), 1_003)
        assertEquals(1, p.views().single { it.app == a }.cards)
        assertEquals("card", p.views().single { it.app == a }.state)

        // If a dormant task later gains a live activity without an open/visible hook, uncertainty still engages.
        val dormantB = TaskFact(TaskKey(0, 3, "boot"), b.packageName, emptySet(), emptySet(), eligible = true)
        p.reconcile(world(task(t2), dormantB), 1_010)
        assertNotEquals("uncertain", p.views().single { it.app == b }.state)
        p.reconcile(world(task(t2), dormantB.copy(participants = setOf(b.packageName))), 1_011)
        assertEquals("uncertain", p.views().single { it.app == b }.state)
    }

    @Test fun seededStoppedPackagesRestrictUnauthorizedBackgroundWakeupsUntilOpened() {
        val p = policy()
        val system = AppKey(0, "android", 1000, 1, "platform")
        p.setApps(listOf(a, b, c, system), 2)
        p.updateProcessStates(mapOf(c.packageName to 935), emptySet(), 3, baseline = true)
        p.seedStopped(setOf(a.packageName, c.packageName), 4)
        assertTrue(p.isRestricted(a.packageName))
        assertEquals("stopped", p.views().single { it.app == a }.state)
        // Already running package is not falsely seeded as stopped.
        assertFalse(p.isRestricted(c.packageName))
        assertTrue(p.stops(1_000).isEmpty())

        // Cardless third-party caller is blocked immediately.
        assertFalse(p.entry(0, target(a, EntryKind.PROVIDER), b).allow)
        // System caller and active-session caller remain allowed.
        assertTrue(p.entry(0, target(a, EntryKind.SERVICE), system).allow)
        p.opened(b.packageName, t2, OpenSource.ACTIVITY, 12)
        p.reconcile(world(task(t2, b.packageName)), 13)
        assertTrue(p.entry(0, target(a, EntryKind.PROVIDER), b).allow)
        // Opening the seeded app clears its restriction.
        p.opened(a.packageName, t1, OpenSource.LAUNCHER, 15)
        assertFalse(p.isRestricted(a.packageName))
    }

    @Test fun idleCachedCardlessAppStopsAfterGraceWindowWithUnlicensedReason() {
        val p = policy()
        p.configure(rule.copy(stopIdleBackground = true, generation = 2), 2)
        p.updateProcessStates(mapOf(a.packageName to 935), emptySet(), 1_000, baseline = true)
        assertTrue(p.hasIdleCandidate(a.packageName))
        assertTrue(p.stops(30_999).isEmpty())
        assertTrue(p.stops(31_000).isEmpty()) // Enters 500ms review window after 30s idle.
        val ticket = p.stops(31_500).single()
        assertEquals(a, ticket.app)
        assertEquals("unlicensed_running", ticket.reason)
        assertTrue(p.valid(ticket))
        p.completed(ticket, true, false, 31_501)
        assertEquals("stopped", p.views().single { it.app == a }.state)
        assertTrue(p.isRestricted(a.packageName))
        assertFalse(p.hasIdleCandidate(a.packageName))
    }

    @Test fun activeProcessNotificationExternalWakeAndSystemBindingCancelIdleStop() {
        val p = policy()
        val system = AppKey(0, "android", 1000, 1, "platform")
        p.setApps(listOf(a, b, c, system), 2)
        p.configure(rule.copy(stopIdleBackground = true, generation = 2), 2)

        // Active priority (< 900) and invalid/starting priority (1001) never start idle countdown.
        p.updateProcessStates(mapOf(a.packageName to 500, b.packageName to 1001), emptySet(), 1_000, baseline = true)
        assertTrue(p.stops(100_000).isEmpty())

        // Active status-bar notification protects idle app until dismissed.
        p.updateProcessStates(mapOf(a.packageName to 945), setOf(a.packageName), 100_001, baseline = false)
        assertTrue(p.stops(200_000).isEmpty())

        // Once notification is dismissed, idle countdown starts fresh and matures after 30s.
        p.updateProcessStates(mapOf(a.packageName to 945), emptySet(), 200_001, baseline = false)
        assertTrue(p.stops(230_000).isEmpty())
        assertTrue(p.stops(230_001).isEmpty())
        val ticket = p.stops(230_501).single()
        assertTrue(p.valid(ticket))

        // Fresh notification posted before commit immediately invalidates the in-flight ticket.
        p.notificationPosted(a.packageName, 230_502)
        assertFalse(p.valid(ticket))
        assertTrue(p.stops(300_000).isEmpty())

        // Dismiss again, mature ticket, then verify external background activity resets and invalidates.
        p.updateProcessStates(mapOf(a.packageName to 945), emptySet(), 300_001, baseline = false)
        p.stops(330_001)
        val ticket2 = p.stops(330_501).single()
        assertTrue(p.valid(ticket2))
        p.backgroundActivity(a.packageName, 330_502)
        assertFalse(p.valid(ticket2))
        assertTrue(p.stops(400_000).isEmpty())

        // System binding (e.g., SyncAdapter or QS tile) cancels idle stop while active.
        p.updateProcessStates(mapOf(a.packageName to 945), emptySet(), 400_001, baseline = false)
        p.stops(430_001)
        val ticket3 = p.stops(430_501).single()
        assertTrue(p.valid(ticket3))
        val flow = p.beginFlow("android", null, target(a, EntryKind.BIND), 430_502, systemBinding = true)!!
        assertFalse(p.valid(ticket3))
        assertTrue(p.bind(flow, "sync-conn", target(a, EntryKind.BIND), 430_503, system))
        assertTrue(p.stops(500_000).isEmpty())
        assertTrue(p.unbind("sync-conn", 500_001))

        // Unknown notification snapshot (null) or sampling failure fails safe and never issues idle stops.
        p.updateProcessStates(mapOf(a.packageName to 945), null, 500_002, baseline = false)
        assertTrue(p.stops(600_000).isEmpty())
        p.updateProcessStates(mapOf(a.packageName to 945), emptySet(), 600_001, baseline = false)
        p.clearIdleCandidates(610_000)
        assertTrue(p.stops(700_000).isEmpty())
    }

    @Test fun sharedUidIdleBackgroundRequiresAllRunningSiblingsIdle() {
        val sibling = b.copy(uid = a.uid)
        val group = setOf(a.packageName, sibling.packageName)
        val p = policy()
        p.setApps(listOf(a, sibling, c), 2)
        p.configure(rule.copy(stopIdleBackground = true, generation = 2), 2)

        // a is idle-cached while sibling b is still actively running (adj 500).
        p.updateProcessStates(mapOf(a.packageName to 935, sibling.packageName to 500), emptySet(), 1_000, baseline = true)
        p.stops(31_000)
        val ticketA = p.stops(31_500).single { it.app == a }
        assertFalse(p.valid(ticketA, group))

        // Once sibling b also settles to idle-cached for 30s, both become pending and valid.
        p.updateProcessStates(mapOf(a.packageName to 935, sibling.packageName to 935), emptySet(), 32_000, baseline = false)
        p.stops(62_000)
        val tickets = p.stops(62_500)
        assertEquals(setOf(a, sibling), tickets.map { it.app }.toSet())
        assertTrue(tickets.all { p.valid(it, group) })
    }

    @Test fun lostFactsDoNotTurnDormantHistoryIntoAUserClose() {
        val p = policy()
        p.reconcile(world(task().copy(participants = emptySet())), 2)
        p.unknown(3)
        p.removed(t1, a.packageName, true, 4)
        p.reconcile(world(), 5)
        assertTrue(p.stops(6).isEmpty())
        assertTrue(p.stops(1000).isEmpty())
        p.opened(a.packageName, t1, OpenSource.ACTIVITY, 1100, eligible = true)
        p.unknown(1101)
        p.removed(t1, a.packageName, true, 1102)
        p.reconcile(world(), 1103)
        p.stops(5000)
        assertEquals("user_closed", p.stops(5500).single().reason)
    }

    @Test fun unsuccessfulStartKeepsOriginalCloseReason() {
        val p = policy()
        opened(p)
        val old = closing(p)
        p.starting(a.packageName, 800)
        assertFalse(p.valid(old))
        p.stops(31000)
        assertEquals("user_closed", p.stops(31500).single().reason)
    }

    @Test fun liveUidRecheckCancelsOnlyAffectedIdleTimers() {
        val group = setOf(a.packageName, b.packageName)
        val cached = (group + c.packageName).associateWith { 950 }
        for (change in 0..2) {
            val p = policy()
            p.setApps(listOf(a, b.copy(uid = a.uid), c), 2)
            p.configure(rule.copy(stopIdleBackground = true), 3)
            p.updateProcessStates(cached, emptySet(), 4, true)
            p.stops(30004)
            val tickets = p.stops(30504).associateBy { it.app.packageName }
            val ticket = tickets.getValue(a.packageName)
            assertTrue(p.recheckIdleGroup(ticket, group, cached, emptySet(), 30505))
            val adjs = if (change == 0) cached + (b.packageName to 100) else cached
            val notifications = when (change) { 0 -> emptySet(); 1 -> setOf(b.packageName); else -> null }
            assertFalse(p.recheckIdleGroup(ticket, group, adjs, notifications, 30506))
            for (pkg in group) assertFalse(p.valid(tickets.getValue(pkg), group))
            assertTrue(p.valid(tickets.getValue(c.packageName)))
        }
    }

    @Test fun liveSystemBindingNeedsNoShortPolling() {
        val p = policy()
        val target = target(b, EntryKind.BIND)
        val flow = p.beginFlow(a.packageName, null, target, 2, systemBinding = true)!!
        assertTrue(p.hasPendingWork())
        assertTrue(p.bind(flow, "live", target, 3, a))
        assertFalse(p.hasPendingWork())
        assertTrue(p.unbind("live", 4))
        p.beginFlow(a.packageName, null, target, 5)
        assertTrue(p.hasPendingWork())
    }

    @Test fun staleTicketsDoNotReportSharedUidProtection() {
        val group = setOf(a.packageName, b.packageName)
        val changes = listOf<(PermissionPolicy) -> Unit>(
            { it.starting(a.packageName, 703) },
            { it.pause(true, 703) },
            { it.configure(rule.copy(generation = 2), 703) },
        )
        for (change in changes) {
            val p = policy()
            p.setApps(listOf(a, b.copy(uid = a.uid)), 2)
            opened(p)
            val ticket = closing(p)
            assertEquals(PermissionPolicy.StopCheck.VALID, p.checkStop(ticket, group))
            p.starting(b.packageName, 702)
            assertEquals(PermissionPolicy.StopCheck.PROTECTED, p.checkStop(ticket, group))
            change(p)
            assertEquals(PermissionPolicy.StopCheck.CANCELED, p.checkStop(ticket, group))
        }
    }
}
