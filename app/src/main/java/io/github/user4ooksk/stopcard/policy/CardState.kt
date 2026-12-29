package io.github.user4ooksk.stopcard.policy

internal class CardState(val app: AppKey) {
    val activated = HashSet<TaskKey>()
    var cards = emptySet<TaskKey>()
    var candidates = emptySet<TaskKey>()
    var activeCandidates = emptySet<TaskKey>()
    var visible = false
    var closing = false
    var initialClose = false
    var restricted = false
    var reason = ""
    var due: Long? = null
    var stopped = false
    var running = false
    var idleCached = false
    var idleSince: Long? = null
    var hasNotification = false
    var observation: Long? = null
    var openedUntil = 0L
    var widgetUntil = 0L
    var lastActiveAt = 0L
    var lastMutationSeq = 0L
    val uncertainTasks = HashSet<TaskKey>()

    fun activate(task: TaskKey, eligible: Boolean? = null) {
        activated += task
        if (eligible == true || eligible == null && task in candidates) cards = cards + task
        uncertainTasks -= task
    }

    fun remove(task: TaskKey, userClosed: Boolean, baselined: Boolean): Boolean {
        val wasActivated = activated.remove(task)
        cards = cards - task
        candidates = candidates - task
        activeCandidates = activeCandidates - task
        uncertainTasks -= task
        if (!userClosed) return false
        if (!baselined) initialClose = true
        return baselined && wasActivated && cards.isEmpty()
    }

    fun close() {
        closing = true
        reason = "user_closed"
        due = null
    }
}
