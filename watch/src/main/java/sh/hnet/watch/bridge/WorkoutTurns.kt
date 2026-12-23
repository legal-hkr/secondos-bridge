package sh.hnet.watch.bridge

/**
 * Whose turn it is among the workouts the phone hasn't got (health LOGIKA §57). One that wasn't written – Health
 * Connect busy, no answer – isn't tried again at once: no other goes either until the next round ([begin]: a quarter
 * of an hour, another workout over), and then the others go before it. So one that never succeeds holds up neither
 * them nor the quarters. Pure; used on the bridge's options thread.
 */
class WorkoutTurns {
    private val notTaken = LinkedHashSet<Long>()
    private var over = false

    fun begin() {
        over = false
    }

    /** The phone's word on what it takes has changed: whatever failed before may not now. */
    fun startAnew() {
        notTaken.clear()
        over = false
    }

    fun notTaken(id: Long) {
        notTaken += id
        over = true
    }

    /** The next workout, by [find], which is given those to pass over; null when there is none, or no more in this round. */
    fun <T : Any> next(find: (Set<Long>) -> T?): T? {
        if (over) return null
        find(notTaken)?.let { return it }
        if (notTaken.isEmpty()) return null
        notTaken.clear()
        return find(notTaken)
    }
}
