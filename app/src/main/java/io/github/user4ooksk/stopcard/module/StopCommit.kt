package io.github.user4ooksk.stopcard.module

/** Bridges the worker's preliminary guard and the native AMS commit hook on the same thread. */
internal class StopCommit(private val unverified: () -> Unit = {}, private val guard: (String) -> Boolean) {
    private class Canceled : RuntimeException(null, null, false, false)
    private class Attempt(val packageName: String, val userId: Int) {
        var verified = false
        var missingLock = false
        var canceled: Canceled? = null
    }
    private val inFlight = ThreadLocal<Attempt>()

    fun run(packageName: String, userId: Int, native: () -> Unit): Boolean {
        if (!guard(packageName)) return false
        val previous = inFlight.get()
        val attempt = Attempt(packageName, userId)
        inFlight.set(attempt)
        try {
            native()
            return attempt.verified && attempt.canceled == null
        } catch (error: Throwable) {
            if (attempt.canceled == null || generateSequence(error) { it.cause }.none { it === attempt.canceled }) throw error
            return false
        } finally {
            if (previous == null) inFlight.remove() else inFlight.set(previous)
            // Report a broken hook contract after leaving AMS. A normal ticket veto is expected.
            if (attempt.missingLock || (!attempt.verified && attempt.canceled == null)) unverified()
        }
    }

    /** Unwind the public force-stop caller too, including any follow-up native teardown. */
    fun cancellation(packageName: String?, userId: Int, lockHeld: Boolean): Throwable? {
        val attempt = inFlight.get() ?: return null
        if (attempt.packageName != packageName || attempt.userId != userId) return null
        attempt.canceled?.let { return it }
        if (!lockHeld) attempt.missingLock = true
        if (lockHeld && runCatching { guard(attempt.packageName) }.getOrDefault(false)) {
            attempt.verified = true
            return null
        }
        return Canceled().also { attempt.canceled = it }
    }
}
