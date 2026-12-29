package io.github.user4ooksk.stopcard.ui.apps

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.data.RulesRepository
import io.github.user4ooksk.stopcard.model.AppRule
import io.github.user4ooksk.stopcard.model.InstalledApp
import io.github.user4ooksk.stopcard.model.RuleMode
import io.github.user4ooksk.stopcard.model.RunningApp
import io.github.user4ooksk.stopcard.module.ModuleProtocol.ModuleState
import io.github.user4ooksk.stopcard.policy.AppKey
import io.github.user4ooksk.stopcard.ui.Protection
import io.github.user4ooksk.stopcard.ui.dayStarts
import io.github.user4ooksk.stopcard.ui.daysBefore
import io.github.user4ooksk.stopcard.ui.stopFeedback
import io.github.user4ooksk.stopcard.ui.synchronizationMessage
import java.text.Collator
import java.util.Locale
import io.github.user4ooksk.stopcard.ui.automaticallyProtected
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AppsViewModel(private val graph: AppGraph) : ViewModel() {
    enum class Filter { ALL, MANAGED, EXEMPT, CARD }

    data class Item(
        val app: InstalledApp,
        val rule: AppRule?,
        val isProtected: Boolean,
        val cards: Int = 0,
        val visible: Boolean = false,
        val state: String = "managed",
        val reasons: Set<String> = emptySet(),
        val running: Boolean = false,
        val stopped: Boolean = false,
        val statusKnown: Boolean = false,
    ) {
        val managed: Boolean get() = !isProtected && rule?.exempt != true
        val exempt: Boolean get() = !isProtected && rule?.exempt == true
        val canStopNow: Boolean get() = statusKnown && !isProtected && !exempt && !visible &&
            state in setOf("card", "managed", "pending") && (running || cards > 0)
    }

    data class State(
        val loading: Boolean = true,
        val items: List<Item> = emptyList(),
        /** Every listed app regardless of search and filter, for the details sheet. */
        val all: Map<String, Item> = emptyMap(),
        val counts: Map<Filter, Int> = emptyMap(),
        val showSystem: Boolean = false,
        val protection: Protection = Protection.Starting,
        val syncMessage: String? = null,
    )

    data class Search(val expanded: Boolean = false, val query: String = "")
    data class BulkSelection(val mode: RuleMode, val targets: List<Pair<String, AppKey>>, val unidentified: Int)
    data class UndoNotice(val message: String, val batch: RulesRepository.UndoBatch)
    data class StopResult(val packageName: String, val message: String)

    val search = MutableStateFlow(Search())
    val filter = MutableStateFlow(Filter.ALL)
    val bulkSelection = MutableStateFlow<BulkSelection?>(null)
    val undoNotice = MutableStateFlow<UndoNotice?>(null)
    val notice = MutableStateFlow<String?>(null)
    val editing = MutableStateFlow(false)
    val stopping = MutableStateFlow(false)
    val stopResult = MutableStateFlow<StopResult?>(null)
    val backgroundErrors = graph.backgroundErrors

    private data class Installed(val items: List<Item>?, val showSystem: Boolean)
    private data class Inventory(val installed: Installed, val items: List<Item>, val all: Map<String, Item>)
    private data class Matching(val inventory: Inventory, val filters: Map<Filter, List<Item>>)

    private val installed = combine(
        graph.apps.apps,
        graph.rules.rules,
        graph.settings.settings.map { it.showSystemApps }.distinctUntilChanged(),
    ) { apps, rules, showSystem ->
        val collator = Collator.getInstance(Locale.getDefault())
        Installed(
            apps?.values?.asSequence()
                ?.filter { it.packageName != graph.context.packageName }
                ?.map { app ->
                    val rule = rules[app.packageName]?.takeIf { app.identity != null && it.identity == app.identity }
                    Item(app, rule, isProtected = app.isSystem)
                }
                ?.filter { showSystem || !it.app.isSystem || it.rule?.exempt == true }
                ?.sortedWith(compareBy<Item, String>(collator) { it.app.label }.thenBy { it.app.packageName })
                ?.toList(),
            showSystem,
        )
    }.distinctUntilChanged()

    private val snapshots = graph.module.state
        .map { (it as? ModuleClient.State.Connected)?.module }
        .distinctUntilChanged(::sameAppStatus)

    private val inventory = combine(installed, snapshots) { installed, snapshot ->
        val rows = snapshot?.apps.orEmpty().associateBy { it.packageName }
        val items = installed.items.orEmpty().map { item -> item.withStatus(snapshot, rows[item.app.packageName]) }
        val (withCards, withoutCards) = items.partition { it.cards > 0 }
        Inventory(installed, withCards + withoutCards, items.associateBy { it.app.packageName })
    }

    private val matching = combine(inventory, search.map { it.query.trim() }.distinctUntilChanged()) { inventory, query ->
        val filters = Filter.entries.associateWith { ArrayList<Item>() }
        for (item in inventory.items) {
            if (query.isNotBlank() && !item.app.label.contains(query, ignoreCase = true) &&
                !item.app.packageName.contains(query, ignoreCase = true)) continue
            filters.getValue(Filter.ALL).add(item)
            if (item.managed) filters.getValue(Filter.MANAGED).add(item)
            if (item.exempt) filters.getValue(Filter.EXEMPT).add(item)
            if (item.cards > 0 || item.visible) filters.getValue(Filter.CARD).add(item)
        }
        Matching(inventory, filters)
    }.flowOn(Dispatchers.Default)

    private val synchronization = graph.module.synchronization
    private val protection = combine(graph.settings.settings, graph.module.state, synchronization, Protection::of)
        .distinctUntilChanged()

    val state: StateFlow<State> = combine(matching, filter, protection, synchronization) { matching, filter, protection, sync ->
        State(
            loading = matching.inventory.installed.items == null,
            all = matching.inventory.all,
            items = matching.filters.getValue(filter),
            counts = matching.filters.mapValues { it.value.size },
            showSystem = matching.inventory.installed.showSystem,
            protection = protection,
            syncMessage = synchronizationMessage(sync),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), State())

    fun openSearch() { search.value = Search(expanded = true) }
    fun closeSearch() { search.value = Search() }
    fun updateQuery(query: String) {
        if (search.value.expanded) search.value = Search(expanded = true, query = query)
    }

    fun setAllowed(app: InstalledApp, allowed: Boolean) {
        viewModelScope.launch {
            try {
                val mode = if (allowed) RuleMode.ALLOW else RuleMode.BLOCK
                if (app.identity == null || graph.rules.decideSnapshot(listOf(app.packageName to app.identity), mode).skipped > 0) {
                    notice.value = "应用安装身份已变化，请刷新后重试。"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = "修改规则失败，请重试。"
            }
        }
    }

    fun openBulk(items: List<Item>, mode: RuleMode) {
        val candidates = items.filter { !it.isProtected && if (mode == RuleMode.BLOCK) !it.managed else !it.exempt }
        val targets = candidates.mapNotNull { item -> item.app.identity?.let { item.app.packageName to it } }
        bulkSelection.value = BulkSelection(mode, targets, candidates.size - targets.size)
    }

    fun confirmBulk() {
        val selection = bulkSelection.value ?: return
        if (editing.value || selection.targets.isEmpty()) return
        bulkSelection.value = null
        editing.value = true
        viewModelScope.launch {
            try {
                val result = graph.rules.decideSnapshot(selection.targets, selection.mode)
                val message = if (result.changed == 0) "没有需要修改的应用。" else "已保存 ${result.changed} 个应用的本地规则。"
                val skipped = if (result.skipped > 0) "已跳过 ${result.skipped} 个卸载或安装身份变化的应用。" else ""
                val feedback = "$message$skipped"
                if (result.changed > 0) undoNotice.value = UndoNotice(feedback, result.batch)
                else notice.value = feedback
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = "修改失败，请重试。"
            } finally {
                editing.value = false
            }
        }
    }

    fun undo(value: UndoNotice) {
        if (editing.value || undoNotice.value !== value) return
        editing.value = true
        viewModelScope.launch {
            try {
                val count = graph.rules.undo(value.batch)
                undoNotice.value = null
                notice.value = when (count) {
                    value.batch.count -> "已撤销 $count 个应用的修改。"
                    0 -> "规则已变化，无可撤销的修改。"
                    else -> "已撤销 $count 个应用，其余规则已变化。"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = "撤销失败，请重试。"
            } finally {
                editing.value = false
            }
        }
    }

    fun setShowSystem(show: Boolean) {
        viewModelScope.launch {
            try {
                graph.settings.update { it.copy(showSystemApps = show) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = "无法保存显示设置，请重试。"
            }
        }
    }

    fun stopNow(app: InstalledApp) {
        val packageName = app.packageName
        if (stopping.value) return
        stopping.value = true
        stopResult.value = null
        viewModelScope.launch {
            try {
                val result = if (app.identity == null) "应用安装身份已变化，请刷新后重试。"
                    else graph.stopNow(listOf(app.identity)).stopFeedback(listOf(packageName))
                stopResult.value = StopResult(packageName, result)
            } finally {
                stopping.value = false
            }
        }
    }

    fun history(packageName: String) = graph.events.forPackage(packageName, 5)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun stopCount(packageName: String, daysAgo: Int) = dayStarts().flatMapLatest { today ->
        val since = daysBefore(today, daysAgo)
        graph.events.observeStopCountForPackage(packageName, since)
    }

    private fun Item.withStatus(snapshot: ModuleState?, row: RunningApp?): Item {
        val essential = snapshot?.essentialReasons?.get(app.packageName).orEmpty()
        return copy(
            isProtected = app.automaticallyProtected(row, essential),
            cards = row?.cards ?: 0,
            visible = row?.visible == true,
            state = row?.state ?: "managed",
            reasons = if (app.isSystem) essential + "system_package" else essential,
            running = row?.running == true,
            stopped = row?.stopped == true,
            statusKnown = snapshot.isAppStatusKnown(row),
        )
    }

}

/** Heartbeats and countdown ticks don't change the facts shown in the app list. */
private fun sameAppStatus(previous: ModuleState?, current: ModuleState?): Boolean {
    if (previous == null || current == null) return previous == current
    if (previous.ready != current.ready || previous.runningSampleOk != current.runningSampleOk ||
        previous.appsComplete != current.appsComplete || previous.essentialComplete != current.essentialComplete ||
        previous.stateTruncated != current.stateTruncated || previous.essentialReasons != current.essentialReasons ||
        previous.apps.size != current.apps.size
    ) return false
    return previous.apps.indices.all { index ->
        val before = previous.apps[index]
        val after = current.apps[index]
        before.packageName == after.packageName && before.cards == after.cards && before.visible == after.visible &&
            before.state == after.state && before.running == after.running && before.stopped == after.stopped
    }
}
