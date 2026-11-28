package io.stride.spikes

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * A treadmill that would not start after its safety key had been out, reproduced from what a
 * Commercial 1750 actually did and said.
 *
 * The captured sequence:
 *  1. The console booted with the key out. GlassOS's boot init skipped its one-shot idle-lockout
 *     release ("Unable to set IdleModeLockoutState to UNLOCKED because the console is not IDLE").
 *  2. With the key still out, Connect answered SAFETY_KEY_REMOVED, the workout state was DMK, and
 *     the clearing Stop was refused (WRITE_VALUE_NOT_ALLOWED). The rider was told "The console would
 *     not end its previous workout".
 *  3. With the key back in, the console read IDLE, StartNewWorkout answered `0a 02 10 01`
 *     (success), and the controller logged "Could not set CONSOLE_STATE to WARM_UP". The belt never
 *     moved; Stride reported the start as Ok.
 *  4. `SetIdleModeLockout { 08 01 }` from IDLE answered `10 01`, and the next start ran the belt.
 *  5. Key pulled mid-workout: WORKOUT → SAFETY_KEY_REMOVED → PAUSED on reinsert, lockout still
 *     unlocked; Resume from PAUSED went back to WORKOUT.
 *
 * [Simulated1750] behaves exactly that way, and the coordinator tests drive the real
 * [MachineCoordinator] against it.
 */
class SafetyKeyRecoveryTest {

    private class Simulated1750 : MachineCommands {
        override val transportName = "simulated-1750"

        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

        @Volatile var consoleState: Int = IDLE

        /** The idle-mode lockout GlassOS's boot init left on. */
        @Volatile var locked = true

        /** False stands in for a release that times out, leaving the lock on. */
        @Volatile var releaseAnswers = true

        /** False stands in for a console that acknowledges a resume and stays paused. */
        @Volatile var resumeActs = true

        /** False is a transport that cannot report a console state (direct, FTMS). */
        @Volatile var reportsConsoleState = true

        override fun connect(): Int? {
            calls += "connect"
            return consoleState
        }

        override fun workoutState(): Int? = when (consoleState) {
            SAFETY_KEY_REMOVED -> GlassOsCommands.WORKOUT_DMK
            PAUSED -> GlassOsCommands.WORKOUT_PAUSED
            WORKOUT, WARM_UP -> GlassOsCommands.WORKOUT_RUNNING
            else -> GlassOsCommands.WORKOUT_IDLE
        }

        override fun releaseIdleLockout(): MachineAck {
            calls += "release"
            if (!releaseAnswers) return MachineAck.NoAnswer("timed out")
            if (consoleState != IDLE) return MachineAck.Refused("console is not IDLE")
            locked = false
            return MachineAck.Ok
        }

        /** Answers success whether or not the controller acts on it — the captured `0a 02 10 01`. */
        override fun startWorkout(): MachineAck {
            calls += "start"
            if (consoleState == IDLE && !locked) consoleState = WARM_UP
            return MachineAck.Ok
        }

        override fun resume(): MachineAck {
            calls += "resume"
            if (consoleState == PAUSED && resumeActs) consoleState = WORKOUT
            return MachineAck.Ok
        }

        override fun pause(): MachineAck {
            calls += "pause"
            return MachineAck.Ok
        }

        override fun stop(): MachineAck {
            calls += "stop"
            if (consoleState == SAFETY_KEY_REMOVED) return MachineAck.Refused("WRITE_VALUE_NOT_ALLOWED")
            consoleState = IDLE
            return MachineAck.Ok
        }

        /** True is GlassOS answering the read but unable to see its lower board. */
        @Volatile var readsDisconnected = false

        private val readEntered = Semaphore(0)
        @Volatile private var heldRead: CountDownLatch? = null
        @Volatile private var heldAnswer: Int = IDLE

        /** Block the next state read until the returned latch opens, then answer [answer]. */
        fun holdNextRead(answer: Int): CountDownLatch =
            CountDownLatch(1).also {
                heldAnswer = answer
                heldRead = it
            }

        fun awaitReadHeld() {
            if (!readEntered.tryAcquire(5, TimeUnit.SECONDS)) throw AssertionError("the read was never made")
        }

        override fun readConsoleState(): Int? {
            heldRead?.let { gate ->
                heldRead = null
                readEntered.release()
                gate.await(5, TimeUnit.SECONDS)
                return heldAnswer
            }
            if (!reportsConsoleState) return null
            return if (readsDisconnected) DISCONNECTED else consoleState
        }

        override fun setSpeedKph(kph: Double): MachineAck = MachineAck.Ok
        override fun setInclinePercent(percent: Double): MachineAck = MachineAck.Ok
        override fun setFanState(state: Int): MachineAck = MachineAck.Ok
        override fun autoFanSupported(): Boolean? = null
        override fun speedPresetsMph(): List<Double>? = null
        override fun inclinePresets(spacing: InclineSpacing): List<Double>? = null
        override fun limits(): MachineLimits? = null
    }

    private lateinit var console: Simulated1750
    private var savedConfirmMs = 0L

    @Before
    fun bind() {
        console = Simulated1750()
        MachineCoordinator.rebind(console)
        MachineCoordinator.applyMachineLimits(null)
        MachineLink::class.java.getDeclaredField("latestObservation").also {
            it.isAccessible = true
            it.set(MachineLink, null)
        }
        savedConfirmMs = MachineCoordinator.motionConfirmMs
        MachineCoordinator.motionConfirmMs = 600L
    }

    @After
    fun restore() {
        MachineCoordinator.motionConfirmMs = savedConfirmMs
        StopEscalation.acknowledge()
    }

    private fun start(): MachineCoordinator.Outcome {
        val outcomes = ArrayBlockingQueue<MachineCoordinator.Outcome>(1)
        MachineCoordinator.startWorkout { outcome, _ -> outcomes.add(outcome) }
        return outcomes.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("start never settled")
    }

    private fun resume(): MachineCoordinator.Outcome {
        val outcomes = ArrayBlockingQueue<MachineCoordinator.Outcome>(1)
        MachineCoordinator.resume { outcomes.add(it) }
        return outcomes.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("resume never settled")
    }

    // ------------------------------------------------------------------ start

    @Test
    fun `key back in after a key-out boot - the start releases the lockout first and the belt runs`() {
        console.consoleState = IDLE
        console.locked = true

        assertEquals(MachineCoordinator.Outcome.Ok, start())

        assertEquals(WARM_UP, console.consoleState)
        val calls = console.calls.toList()
        assertTrue("release must precede start: $calls", calls.indexOf("release") in 0 until calls.indexOf("start"))
    }

    @Test
    fun `a start the console acknowledges and never acts on is refused, not reported as running`() {
        console.consoleState = IDLE
        console.locked = true
        console.releaseAnswers = false

        val outcome = start()

        assertEquals(MachineCoordinator.Outcome.Rejected(MachineCoordinator.START_NEVER_RAN), outcome)
        assertEquals(IDLE, console.consoleState)
    }

    @Test
    fun `key out - the start says so and sends nothing the console will refuse`() {
        console.consoleState = SAFETY_KEY_REMOVED

        val outcome = start()

        assertEquals(MachineCoordinator.Outcome.Rejected(MachineLink.SAFETY_KEY_OUT_START), outcome)
        assertFalse("no clearing stop with the key out: ${console.calls}", "stop" in console.calls)
        assertFalse("no start with the key out: ${console.calls}", "start" in console.calls)
    }

    @Test
    fun `a transport that cannot report console state is trusted on the ack, as before`() {
        console.consoleState = IDLE
        console.locked = true
        console.releaseAnswers = false
        console.reportsConsoleState = false

        assertEquals(MachineCoordinator.Outcome.Ok, start())
    }

    @Test
    fun `a console that cannot see its lower board after the ack is trusted, not refused`() {
        console.consoleState = IDLE
        console.locked = false
        console.readsDisconnected = true

        assertEquals(MachineCoordinator.Outcome.Ok, start())
    }

    // ----------------------------------------------------------------- resume

    @Test
    fun `key back in mid-workout - resume from PAUSED runs the belt again`() {
        console.consoleState = PAUSED
        console.locked = false

        assertEquals(MachineCoordinator.Outcome.Ok, resume())
        assertEquals(WORKOUT, console.consoleState)
    }

    @Test
    fun `key still out - resume is refused before anything is sent`() {
        console.consoleState = SAFETY_KEY_REMOVED

        assertEquals(MachineCoordinator.Outcome.Rejected(MachineLink.SAFETY_KEY_OUT_RESUME), resume())
        assertFalse("resume must not be sent with the key out: ${console.calls}", "resume" in console.calls)
    }

    @Test
    fun `a resume acknowledged over a console that stays paused is refused`() {
        console.consoleState = PAUSED
        console.resumeActs = false

        assertEquals(MachineCoordinator.Outcome.Rejected(MachineCoordinator.RESUME_NEVER_RAN), resume())
    }

    @Test
    fun `a stop asked for while the resume checks the key is not overtaken by that resume`() {
        console.consoleState = PAUSED
        val gate = console.holdNextRead(PAUSED)
        val outcomes = ArrayBlockingQueue<MachineCoordinator.Outcome>(1)
        MachineCoordinator.resume { outcomes.add(it) }
        console.awaitReadHeld()

        MachineCoordinator.stop()
        gate.countDown()

        assertEquals(MachineCoordinator.Outcome.Superseded, outcomes.poll(10, TimeUnit.SECONDS))
        awaitCall("stop")
        assertFalse("the belt was resumed behind the rider's stop: ${console.calls}", "resume" in console.calls)
    }

    /**
     * The rider taps Resume; while Stride's resume is still checking the key, the console is
     * paused and resumed from its own buttons, and the belt is running. The old answer — taken
     * from a key-out reading before all that — must not pause the session over a moving belt.
     */
    @Test
    fun `a resume answer the console has since moved past does not pause a running workout`() {
        WorkoutSession.settle()
        WorkoutSession.abandon()
        WorkoutMachineCoupling.attach()
        try {
            console.consoleState = IDLE
            console.locked = false
            WorkoutSession.start()
            awaitSession(WorkoutSession.State.RUNNING)
            WorkoutSession.pause()
            console.consoleState = PAUSED

            val gate = console.holdNextRead(SAFETY_KEY_REMOVED)
            WorkoutSession.resume()
            console.awaitReadHeld()

            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))
            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(PAUSED))
            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))
            assertEquals(WorkoutSession.State.RUNNING, WorkoutSession.state)

            gate.countDown()
            awaitWorker()

            assertEquals(WorkoutSession.State.RUNNING, WorkoutSession.state)
        } finally {
            WorkoutMachineCoupling.forgetConsole()
            WorkoutSession.settle()
            WorkoutSession.abandon()
            StopEscalation.acknowledge()
        }
    }

    /**
     * The key comes out mid-workout and the session pauses to match. The rider taps Resume while
     * the key is still out, so Stride's key check reads it out — then clips it in and resumes from
     * the console before that answer lands. The session is already running, so the console's
     * WORKOUT is no transition at all; it must still outrank the older key-out reading.
     */
    @Test
    fun `a key-out resume answer that lands after the console reports the belt running is ignored`() {
        WorkoutSession.settle()
        WorkoutSession.abandon()
        WorkoutMachineCoupling.attach()
        try {
            console.consoleState = IDLE
            console.locked = false
            WorkoutSession.start()
            awaitSession(WorkoutSession.State.RUNNING)
            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))
            console.consoleState = SAFETY_KEY_REMOVED
            WorkoutMachineCoupling.observeConsole(KEY_OUT)
            assertEquals(WorkoutSession.State.PAUSED, WorkoutSession.state)

            val gate = console.holdNextRead(SAFETY_KEY_REMOVED)
            WorkoutSession.resume()
            console.awaitReadHeld()

            console.consoleState = WORKOUT
            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))

            gate.countDown()
            awaitWorker()

            assertEquals(WorkoutSession.State.RUNNING, WorkoutSession.state)
        } finally {
            WorkoutMachineCoupling.forgetConsole()
            WorkoutSession.settle()
            WorkoutSession.abandon()
            StopEscalation.acknowledge()
        }
    }

    /**
     * The same rider, but the console's WORKOUT reaches Stride in the instant between the refusal
     * being judged current and the session being put back to paused. That reading must not be lost
     * behind the revert: the screen would sit paused over a running belt, with no edge left to fix it.
     */
    @Test
    fun `a moving reading that lands while a refusal is being applied still leaves the workout running`() {
        WorkoutSession.settle()
        WorkoutSession.abandon()
        WorkoutMachineCoupling.attach()
        val observer = AtomicReference<Thread>()
        try {
            console.consoleState = IDLE
            console.locked = false
            WorkoutSession.start()
            awaitSession(WorkoutSession.State.RUNNING)
            WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))
            console.consoleState = SAFETY_KEY_REMOVED
            WorkoutMachineCoupling.observeConsole(KEY_OUT)
            assertEquals(WorkoutSession.State.PAUSED, WorkoutSession.state)

            WorkoutMachineCoupling.beforeResumeRevertForTest = {
                WorkoutMachineCoupling.beforeResumeRevertForTest = null
                console.consoleState = WORKOUT
                val observed = CountDownLatch(1)
                observer.set(
                    thread {
                        WorkoutMachineCoupling.observeConsole(GlassOsClient.ConsoleState.name(WORKOUT))
                        observed.countDown()
                    },
                )
                // Without the fix the reading completes here, inside the window. With it, the
                // reading waits for the revert to finish, and this stops waiting for it.
                observed.await(300, TimeUnit.MILLISECONDS)
            }
            val gate = console.holdNextRead(SAFETY_KEY_REMOVED)
            WorkoutSession.resume()
            console.awaitReadHeld()
            gate.countDown()
            awaitWorker()
            observer.get()?.join(5_000) ?: throw AssertionError("the refusal was never applied")

            assertEquals(WorkoutSession.State.RUNNING, WorkoutSession.state)
        } finally {
            WorkoutMachineCoupling.beforeResumeRevertForTest = null
            WorkoutMachineCoupling.forgetConsole()
            WorkoutSession.settle()
            WorkoutSession.abandon()
            StopEscalation.acknowledge()
        }
    }

    private fun awaitSession(state: WorkoutSession.State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (WorkoutSession.state != state) {
            if (System.nanoTime() > deadline) throw AssertionError("session stuck in ${WorkoutSession.state}")
            Thread.sleep(5)
        }
    }

    private fun awaitCall(what: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (what !in console.calls) {
            if (System.nanoTime() > deadline) throw AssertionError("'$what' never sent; saw ${console.calls}")
            Thread.sleep(5)
        }
    }

    /** Everything queued so far has run and been answered: the worker is single-threaded. */
    private fun awaitWorker() {
        val done = CountDownLatch(1)
        MachineCoordinator.releaseIdleLockout { done.countDown() }
        if (!done.await(10, TimeUnit.SECONDS)) throw AssertionError("the worker never drained")
    }

    @Test
    fun `only a refused resume puts the session back to paused`() {
        val running = WorkoutSession.State.RUNNING
        val refused = MachineCoordinator.Outcome.Rejected(MachineLink.SAFETY_KEY_OUT_RESUME)
        assertEquals(ResumeSettlement.REVERT, resumeSettlement(refused, stale = false, state = running))
        // Silence may be a reply lost behind a belt that did restart.
        assertEquals(
            ResumeSettlement.IGNORE,
            resumeSettlement(MachineCoordinator.Outcome.Failed("no reply"), stale = false, state = running),
        )
        assertEquals(ResumeSettlement.IGNORE, resumeSettlement(refused, stale = true, state = running))
        assertEquals(
            ResumeSettlement.IGNORE,
            resumeSettlement(refused, stale = false, state = WorkoutSession.State.PAUSED),
        )
    }

    // ------------------------------------------------------------------- wire

    @Test
    fun `the release is the captured request, and the captured reply is success`() {
        val request = GlassOsWire.encodeVarintField(1, GlassOsCommands.IDLE_LOCKOUT_UNLOCKED)
        assertEquals("08 01", request.joinToString(" ") { String.format("%02x", it) })

        val reply = GlassOsWire.parse(byteArrayOf(0x10, 0x01))
        assertEquals(MachineAck.Ok, interpretIdleLockoutResult(reply))
    }

    @Test
    fun `a release reply that is not UNLOCKED is a refusal`() {
        assertTrue(interpretIdleLockoutResult(GlassOsWire.parse(byteArrayOf(0x10, 0x02))) is MachineAck.Refused)
        assertTrue(interpretIdleLockoutResult(GlassOsWire.parse(ByteArray(0))) is MachineAck.Refused)
    }

    // -------------------------------------------------------- when to release

    private fun releasesFor(recovery: IdleLockoutRecovery, vararg states: String): List<String> =
        states.filter { recovery.observe(it) != null }

    /** The release [state] must send, as the number its answer is matched by. */
    private fun IdleLockoutRecovery.sends(state: String): Int =
        observe(state) ?: throw AssertionError("expected a release at $state")

    @Test
    fun `key-out boot then key in - released once, at the first IDLE`() {
        val recovery = IdleLockoutRecovery()
        val released = releasesFor(recovery, KEY_OUT, KEY_OUT, IDLE_NAME, IDLE_NAME, IDLE_NAME)
        assertEquals(listOf(IDLE_NAME), released)
    }

    @Test
    fun `a new link releases at its first IDLE, because it cannot know how the console booted`() {
        val recovery = IdleLockoutRecovery()
        recovery.sends(IDLE_NAME)
        assertNull(recovery.observe(IDLE_NAME))
        recovery.reset()
        recovery.sends(IDLE_NAME)
    }

    @Test
    fun `key pulled mid-workout - released once, when the console is next IDLE`() {
        val recovery = IdleLockoutRecovery()
        recovery.observe(IDLE_NAME)
        val sequence = listOf("WORKOUT", KEY_OUT, "PAUSED", "WORKOUT", "WORKOUT_RESULTS", IDLE_NAME, IDLE_NAME)
        val released = sequence.filter { recovery.observe(it) != null }
        assertEquals(listOf(IDLE_NAME), released)
    }

    @Test
    fun `an unanswered release is retried at the next IDLE, a bounded number of times`() {
        val recovery = IdleLockoutRecovery()
        var sent = 0
        repeat(6) {
            recovery.observe(IDLE_NAME)?.let {
                sent++
                recovery.settled(it, landed = false, answered = false)
            }
        }
        assertEquals(3, sent)
    }

    @Test
    fun `an answered release is not repeated until the key comes out again`() {
        val recovery = IdleLockoutRecovery()
        recovery.settled(recovery.sends(IDLE_NAME), landed = false, answered = true)
        assertNull(recovery.observe(IDLE_NAME))
        recovery.observe(KEY_OUT)
        recovery.sends(IDLE_NAME)
    }

    /** A stop clears the coordinator's queue without answering what it drops, release included. */
    @Test
    fun `a release that never reports back is sent again once it is plainly lost`() {
        val recovery = IdleLockoutRecovery()
        recovery.sends(IDLE_NAME)

        val next = List(15) { recovery.observe(IDLE_NAME) }

        assertEquals(List(14) { false } + true, next.map { it != null })
        recovery.settled(next.last()!!, landed = true, answered = true)
        assertNull(recovery.observe(IDLE_NAME))
    }

    /**
     * Release A is still out when the key comes out; the next IDLE sends B, and a stop drops B from
     * the queue unanswered. A's late refusal is about A, so B must still be found lost and re-sent.
     */
    @Test
    fun `a late answer to an older release does not stand in for the one now in flight`() {
        val recovery = IdleLockoutRecovery()
        val a = recovery.sends(IDLE_NAME)
        recovery.observe(KEY_OUT)
        recovery.sends(IDLE_NAME)

        recovery.settled(a, landed = false, answered = true)

        assertNotNull("B was never re-sent", List(15) { recovery.observe(IDLE_NAME) }.last())
    }

    private companion object {
        const val DISCONNECTED = 0
        const val IDLE = 2
        const val WORKOUT = 3
        const val PAUSED = 4
        const val SAFETY_KEY_REMOVED = 6
        const val WARM_UP = 7

        val IDLE_NAME = GlassOsClient.ConsoleState.IDLE_NAME
        val KEY_OUT = GlassOsClient.ConsoleState.SAFETY_KEY_REMOVED_NAME
    }
}
