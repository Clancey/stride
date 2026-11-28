package io.stride.spikes

/**
 * Decides when to repeat the idle-lockout release GlassOS's boot init makes once and never retries.
 *
 * GlassOS unlocks the console's idle-mode lockout at boot, and only if the console is IDLE at that
 * instant. Boot with the safety key out and the unlock is skipped for good: the console comes back
 * to IDLE when the key goes in, acknowledges every start, and its controller refuses to leave IDLE.
 * Captured on a Commercial 1750 — its own log reads "Unable to set IdleModeLockoutState to UNLOCKED
 * because the console is not IDLE, and is SAFETY_KEY_REMOVED", and every Start after that logged
 * `Could not set CONSOLE_STATE to WARM_UP` while GlassOS replied success.
 *
 * So Stride repeats that one step itself, at the same moment GlassOS would have: the first time the
 * console is IDLE after anything that could have left the lock on. That is
 *  - the first IDLE this link sees, because Stride cannot know what state the console booted in;
 *  - the first IDLE after SAFETY_KEY_REMOVED, because that is the case that was captured;
 *  - the first IDLE after LOCKED, which is the console saying in so many words that it is locked;
 *  - the first IDLE after DISCONNECTED, because a console that lost its treadmill and found it
 *    again has been through the same boot-time window the key-out case fell into.
 *
 * Releasing only from IDLE is deliberate: GlassOS itself refuses the write from any other state,
 * and IDLE is the one state in which the release cannot coincide with a moving belt.
 *
 * Pure, and fed console state names, so the sequences seen on the real machine are its tests.
 */
internal class IdleLockoutRecovery {
    private var owed = true
    private var retries = 0

    /** Numbers every release handed out, so an answer can be matched to the one it is about. */
    private var lastDispatch = 0

    /** The release handed to the coordinator and not yet answered, or null. */
    private var inFlight: Int? = null

    /** IDLE readings since [inFlight] was handed out. */
    private var idleSinceDispatch = 0

    /**
     * Feed one console state. Non-null means release the lockout now, and pass that number to
     * [settled] with its answer; it is then not owed again until the console passes through a state
     * that could have re-armed it, or the release is missed.
     */
    @Synchronized
    fun observe(consoleState: String?): Int? = when (consoleState) {
        GlassOsClient.ConsoleState.SAFETY_KEY_REMOVED_NAME,
        GlassOsClient.ConsoleState.LOCKED_NAME,
        GlassOsClient.ConsoleState.DISCONNECTED_NAME,
        -> {
            owed = true
            retries = 0
            // A release still in flight was for the IDLE before this; its answer says nothing now.
            inFlight = null
            null
        }
        GlassOsClient.ConsoleState.IDLE_NAME -> onIdle()
        else -> null
    }

    private fun onIdle(): Int? {
        if (inFlight != null) {
            // A release that never reports back was dropped from the command queue by a stop: the
            // coordinator discards queued work without answering it. Waiting for that answer would
            // wait forever, so after long enough it counts as a release that went unanswered.
            if (++idleSinceDispatch < LOST_AFTER_IDLE_READINGS) return null
            inFlight = null
            missed()
        }
        if (!owed) return null
        owed = false
        idleSinceDispatch = 0
        return (++lastDispatch).also { inFlight = it }
    }

    /**
     * How release [dispatch] went. A release that never landed — no answer, or overtaken by a stop
     * — is owed again at the next IDLE, a bounded number of times. Bounded because it runs on the
     * command worker, and a console that never answers must not have a rider's Start queue behind an
     * endless series of timeouts; every Start releases the lock anyway, so giving up here costs
     * nothing a rider would notice. A console that answered and declined is not asked again until it
     * next passes through a key-out or locked state. An answer to any release but the one in flight
     * — re-armed, reset or found lost in the meantime — is ignored: it says nothing about the one
     * that replaced it.
     */
    @Synchronized
    fun settled(dispatch: Int, landed: Boolean, answered: Boolean) {
        if (dispatch != inFlight) return
        inFlight = null
        if (landed || answered) {
            retries = 0
            return
        }
        missed()
    }

    private fun missed() {
        if (retries < MAX_RETRIES) {
            retries++
            owed = true
        }
    }

    /** A new link knows nothing about how the console booted. */
    @Synchronized
    fun reset() {
        owed = true
        retries = 0
        inFlight = null
    }

    private companion object {
        const val MAX_RETRIES = 2

        /** About thirty seconds at the resting poll's two — far past the release's own timeout. */
        const val LOST_AFTER_IDLE_READINGS = 15
    }
}
