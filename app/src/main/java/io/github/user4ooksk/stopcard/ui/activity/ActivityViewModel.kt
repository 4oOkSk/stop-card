package io.github.user4ooksk.stopcard.ui.activity

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.data.EventsRepository
import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.model.isStop
import io.github.user4ooksk.stopcard.ui.dayStarts
import io.github.user4ooksk.stopcard.ui.daysBefore
import io.github.user4ooksk.stopcard.ui.startOfDay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class ActivityViewModel(private val graph: AppGraph) : ViewModel() {

    enum class Filter { ALL, CARD, BLOCKED, OBSERVE, MANUAL }

    /** One line in the list, including a repeat count for matching events. */
    data class Row(val event: StopEvent, val label: String, val count: Int)

    data class Day(val start: Long, val rows: List<Row>)

    data class ChartDay(val start: Long, val stops: Int)

    data class State(
        val loading: Boolean = true,
        val days: List<Day> = emptyList(),
        val week: List<ChartDay> = emptyList(),
        val weekTotal: Int = 0,
        val isEmpty: Boolean = true,
    )

    val filter = MutableStateFlow(Filter.ALL)

    private data class EventDay(val start: Long, val rows: Map<Filter, List<FoldedEvent>>)
    private data class Timeline(val days: List<EventDay>, val week: List<ChartDay>)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val recentEvents = dayStarts().flatMapLatest { today ->
        val cutoff = minOf(daysBefore(today, 6), System.currentTimeMillis() - EventsRepository.RETENTION_MS)
        graph.events.since(cutoff).map { events -> today to events }
    }

    private val timeline = recentEvents.map { (today, events) ->
        val byDay = events.groupBy { startOfDay(it.time) }.toSortedMap(compareByDescending { it })
        val week = (6 downTo 0).map { daysAgo ->
            val start = daysBefore(today, daysAgo)
            ChartDay(start, byDay[start].orEmpty().count { it.reason.isStop })
        }
        val days = byDay.map { (start, events) ->
            val byFilter = events.mapNotNull { event -> event.filter()?.let { it to event } }
                .groupBy({ it.first }, { it.second })
            EventDay(start, byFilter.mapValues { foldEvents(it.value) } + (Filter.ALL to foldEvents(events)))
        }
        Timeline(days, week)
    }.flowOn(Dispatchers.Default)

    val state: StateFlow<State> = combine(timeline, graph.apps.apps, filter) { timeline, apps, filter ->
        State(
            loading = false,
            days = timeline.days.mapNotNull { day ->
                val rows = day.rows[filter] ?: return@mapNotNull null
                Day(day.start, rows.map { (event, count) ->
                    Row(event, apps?.get(event.packageName)?.label ?: event.packageName, count)
                })
            },
            week = timeline.week,
            weekTotal = timeline.week.sumOf { it.stops },
            isEmpty = timeline.days.isEmpty(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), State())

    private fun StopEvent.filter(): Filter? = when (reason) {
        StopReason.CARD_REMOVED, StopReason.LAST_VISIBLE, StopReason.FLOW_FINISHED -> Filter.CARD
        StopReason.BLOCKED, StopReason.CLOSED_APP_RESTARTED -> Filter.BLOCKED
        StopReason.OBSERVE -> Filter.OBSERVE
        StopReason.MANUAL -> Filter.MANUAL
        else -> null
    }
}
