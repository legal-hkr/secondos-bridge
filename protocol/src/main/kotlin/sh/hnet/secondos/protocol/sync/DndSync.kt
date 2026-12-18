package sh.hnet.secondos.protocol.sync

import sh.hnet.secondos.protocol.wire.DndState

/**
 * Do Not Disturb kept the same on the phone and the watch (LOGIKA-3 §7), one of these on each. Each device stamps its
 * own changes; the two exchange [DndState] at the start of a session and after every change, and the newer change
 * wins – so a change made while they were apart is not undone when they meet. A state that arrives older than this
 * device's own is answered with this device's, which the other then takes.
 *
 * The stamps are the wall clock's only between changes made apart. A change made after hearing the other device is
 * stamped later than anything heard from it, whatever the two clocks say: the watch's may run ahead or be set while
 * a session is up, and a change just made must not lose to an older one for that (review).
 *
 * Android applies a new state a moment after it is set and then says so ([onLocalChanged]): a state taken from the
 * other device is recognized there as that device's change, and not sent back as news.
 *
 * @param remoteWinsTies The same stamp on both: one side yields (the watch, to the phone)
 */
class DndSync(private val device: Device, private val remoteWinsTies: Boolean) {
    /** The device's Do Not Disturb and what this object remembers of it between runs. */
    interface Device {
        /** On now; null when it can't be told. */
        fun current(): Boolean?

        /** Asks for it on or off; the device applies it later, or not at all. */
        fun set(on: Boolean)

        /** The state last seen, null before the first. */
        var last: Boolean?

        /** The stamp of the change that made [last] what it is. */
        var changedAt: Long
        fun now(): Long
    }

    private var send: ((DndState) -> Unit)? = null

    /** The other device's state this one was asked to take, until the device says it has. */
    private var taking: DndState? = null

    /** The latest stamp heard from the other device. */
    private var heard = 0L

    /** The device's state may have changed (its broadcast, or this process starting): stamped, and sent while a session is up. */
    @Synchronized
    fun onLocalChanged() {
        if (refresh()) state()?.let { send?.invoke(it) }
    }

    /** A session that shares Do Not Disturb is up: this device's state goes first. */
    @Synchronized
    fun onSessionUp(send: (DndState) -> Unit) {
        this.send = send
        refresh()
        state()?.let(send)
    }

    /** That session ended; nothing for another's [send]. */
    @Synchronized
    fun onSessionDown(send: (DndState) -> Unit) {
        if (this.send === send) this.send = null
    }

    /** The other device's state. */
    @Synchronized
    fun onRemote(remote: DndState) {
        val send = send ?: return
        refresh()
        val local = state() ?: return
        heard = maxOf(heard, remote.changedAt)
        if (remote.on == local.on) {
            // The same already: nothing to take, and nothing older left waiting to be taken
            taking = null
            return
        }
        val newer = remote.changedAt > local.changedAt || (remote.changedAt == local.changedAt && remoteWinsTies)
        if (!newer) {
            // This device changed later: the other one follows
            send(local)
            return
        }
        taking = remote
        device.set(remote.on)
        // Where the device applies it at once
        refresh()
    }

    /** Brings what is remembered up to the device's state; true when the device changed by itself. */
    private fun refresh(): Boolean {
        val current = device.current() ?: return false
        if (current == device.last) return false
        val taken = taking?.takeIf { it.on == current }
        val first = device.last == null
        taking = null
        device.last = current
        if (taken != null) {
            // The other device's change, now this one's too
            device.changedAt = taken.changedAt
            return false
        }
        // The first state ever seen is no change: it has been so for an unknown time
        device.changedAt = if (first) 0 else maxOf(device.now(), device.changedAt + 1, heard + 1)
        return true
    }

    private fun state(): DndState? = device.last?.let { DndState(it, device.changedAt) }
}
