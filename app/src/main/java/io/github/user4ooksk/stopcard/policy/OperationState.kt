package io.github.user4ooksk.stopcard.policy

/** All access is under the owning PermissionPolicy monitor. */
internal class OperationState {
    data class Grant(val caller: AppKey, val target: CallTarget)
    class Target(val packageName: String, var reviewAt: Long) {
        val grants = HashSet<Grant>()
        val bindings = HashSet<String>()
        val activities = HashSet<String>()
        var finished = false
        val live: Boolean get() = bindings.isNotEmpty() || activities.isNotEmpty()
    }

    class Flow(val id: Long, val source: String, var sourceActivity: String?, val observed: Boolean, val systemBinding: Boolean) {
        val targets = LinkedHashMap<String, Target>()
        val packages: Set<String> get() = targets.keys + source
        val grants: Sequence<Grant> get() = targets.values.asSequence().flatMap { it.grants.asSequence() }
        val grantCount: Int get() = targets.values.sumOf { it.grants.size }
        fun contains(pkg: String) = pkg == source || pkg in targets
    }

    private data class Launch(val flowId: Long, val target: CallTarget)
    val flows = LinkedHashMap<Long, Flow>()
    private val launches = HashMap<String, Launch>()
    private val tokenTargets = HashMap<String, MutableSet<Target>>()

    fun grant(flow: Flow, grant: Grant, reviewAt: Long) {
        val target = flow.targets.getOrPut(grant.target.packageName) { Target(grant.target.packageName, reviewAt) }
        target.grants += grant
        target.reviewAt = reviewAt
        target.finished = false
    }

    fun rememberLaunch(token: String, flowId: Long, target: CallTarget) {
        launches[token] = Launch(flowId, target)
    }

    fun completeLaunch(originalToken: String, token: String, success: Boolean): Boolean? {
        val launch = launches.remove(originalToken) ?: return null
        val flow = flows[launch.flowId] ?: return null
        val target = flow.targets[launch.target.packageName] ?: return null
        if (success) register(target, token, binding = false) else target.finished = true
        return success
    }

    fun register(target: Target, token: String, binding: Boolean) {
        val tokens = if (binding) target.bindings else target.activities
        if (tokens.add(token)) tokenTargets.getOrPut(token) { HashSet() }.add(target)
    }

    fun ended(token: String, binding: Boolean): Boolean {
        val targets = tokenTargets[token] ?: return false
        var changed = false
        for (target in targets.toList()) {
            val tokens = if (binding) target.bindings else target.activities
            if (tokens.remove(token)) {
                changed = true
                target.finished = true
            }
            if (token !in target.bindings && token !in target.activities) targets.remove(target)
        }
        if (targets.isEmpty()) tokenTargets.remove(token)
        return changed
    }

    fun tokens(): Set<String> = tokenTargets.keys.toSet()

    fun remove(flow: Flow, pkg: String): Target? {
        val target = flow.targets.remove(pkg) ?: return null
        for (token in target.bindings + target.activities) {
            val indexed = tokenTargets[token] ?: continue
            indexed.remove(target)
            if (indexed.isEmpty()) tokenTargets.remove(token)
        }
        launches.entries.removeAll { it.value.flowId == flow.id && it.value.target.packageName == pkg }
        if (flow.targets.isEmpty()) flows.remove(flow.id)
        return target
    }

    fun remove(flow: Flow) {
        flow.targets.keys.toList().forEach { remove(flow, it) }
    }

    fun clear() {
        flows.clear()
        launches.clear()
        tokenTargets.clear()
    }
}
