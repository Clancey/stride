package io.stride.spikes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * S3 + S10 spike: overlay windows and the edge-swipe gesture layer.
 *
 * Deliberately built from native Android views, not a second Flutter engine. S8 decides whether
 * Flutter is fast enough on this SoC for the always-visible strip; until then, native keeps the
 * spike honest about what the window mechanics can do.
 *
 * Three window types are used, because FLAG_NOT_TOUCHABLE is a whole-window flag - you cannot have
 * inert regions inside a single touchable window (this was a mistake in revision 1 of the plan):
 *
 *  1. Edge rails      - separate touchable windows at the left, right, top, and bottom edges.
 *  2. Edge strips     - thin, touchable, capture the start of an edge swipe.
 *  3. Handle tab      - the always-present bottom-center recovery affordance.
 *
 * THESIS: Stride is an edge-only workout console that refuses to cover the media surface or imply
 * treadmill authority. OWN-WORLD: near-black rounded slabs, amber incline language, cyan speed
 * language, and blunt locked states. STORY: the runner sees one honest timer, unknown machine
 * metrics, working media volume, and clear instructions to use the console/safety key for the belt.
 * FIRST VIEWPORT: a top floating metrics pill, left incline rail, right speed rail, bottom action bar,
 * and no center window at all. FORM: iFit's edge information architecture translated into Stride's
 * safety-first glass console.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "io.stride.spikes.OVERLAY_START"
        const val ACTION_STOP = "io.stride.spikes.OVERLAY_STOP"

        /** The running overlay, so the launcher can drive it over the method channel. */
        private var active: OverlayService? = null

        /**
         * Whether the rider has explicitly chosen a track-floor state this session.
         *
         * Until they do, the floor follows what is playing underneath: it is a decorative surface
         * in the middle of the screen, which is exactly where a film is. An explicit choice is
         * remembered and stops the automatic suppression second-guessing it. Held here rather than
         * per-instance so the setting survives an overlay restart and is readable from the bridge.
         */
        @Volatile
        var trackFloorChosen: Boolean? = null
            private set

        /**
         * True when the floor is currently drawn — the rider's choice, or the automatic default.
         *
         * The default is deliberately narrow: a track floor is a picture of *motion*, so it earns
         * the middle of the screen only while a workout is under way, and it yields to video even
         * then. An explicit choice overrides both, in either direction.
         */
        fun trackFloorOn(context: Context): Boolean = trackFloorChosen
            ?: (WorkoutSession.state != WorkoutSession.State.IDLE &&
                !MainActivity.launcherForeground &&
                !MediaNowPlaying.videoIsPlaying(context))

        /** Set (or, with null, un-set) the rider's choice and redraw if the overlay is up. */
        fun setTrackFloor(chosen: Boolean?) {
            trackFloorChosen = chosen
            // The console reboots. A choice the rider made about their own screen has to still be
            // true afterwards, so this is written through rather than held in memory.
            StrideSettings.trackFloor = chosen
            refreshChrome()
        }

        /**
         * Whether a track floor window is attached and drawing **right now**.
         *
         * Deliberately not the same question as [trackFloorOn], which answers what the rider asked
         * for. The two come apart whenever the overlay is not in a position to honour it: the
         * service has not started, `SYSTEM_ALERT_WINDOW` was revoked, the rider collapsed the
         * chrome, or `addView` threw and the floor was quietly dropped.
         *
         * The launcher's plain backdrop hangs off this rather than off the choice, because blanking
         * Stride's own home screen for a track that is not on screen would leave a console with no
         * Home button showing nothing at all.
         */
        val trackFloorVisible: Boolean get() = active?.trackFloorView != null

        /**
         * Rebuild the overlay's windows, if one is running.
         *
         * Needed whenever something outside the service changes what the chrome is made of —
         * setting a goal adds a ring, clearing one takes it away — as opposed to merely changing
         * what an existing view says.
         */
        fun refreshChrome() {
            active?.let { svc -> svc.mainHandler.post { svc.rebuildChromeViews() } }
        }

        /**
         * Tell the rider their workout did not start, why, and what they can still do.
         *
         * A card rather than a toast, and unconditional rather than best-effort: the belt not
         * moving is the one thing on this overlay nobody should have to infer. Before this, a
         * refused start left the UI showing "Pause workout" over a stationary belt, and the only
         * record of the refusal was a log line.
         *
         * It offers a retry rather than just an apology, and the retry goes all the way to the
         * console. A head unit can drop its link to the lower board and get it back, and Stride's
         * own opinion about that link is never allowed to be the thing that stops a rider from
         * asking their treadmill to move.
         *
         * A no-op when no overlay is up, because there is then no rider looking at one. The state
         * has already been rolled back by [WorkoutMachineCoupling] either way, so nothing depends
         * on this being seen.
         */
        fun reportStartRefused(detail: String) {
            val svc = active ?: return
            svc.mainHandler.post {
                if (detail == MachineLink.SAFETY_KEY_OUT_START && !StopEscalation.active) {
                    // Its own card, because the generic one is wrong in every line for this case:
                    // the console did not malfunction, and nothing about it needs a stop.
                    svc.showFixIt(
                        title = "Clip in the safety key",
                        body = "The treadmill won't start while the safety key is out. Clip it " +
                            "back onto the console, then try again.",
                        where = null,
                        actionLabel = "Try again",
                        dismissLabel = "Not now",
                    ) {
                        WorkoutMachineCoupling.retryStart()
                    }
                    return@post
                }
                svc.showFixIt(
                    title = "The treadmill didn't start",
                    body = if (MachineLink.consoleDetached) {
                        MachineLink.CONSOLE_DETACHED_NOTICE
                    } else {
                        "The console refused to start a workout, so Stride's timer has been put " +
                            "back. A stop was sent as well, in case the treadmill got the start " +
                            "after all."
                    },
                    where = detail.takeIf { it.isNotBlank() },
                    actionLabel = "Try again",
                    dismissLabel = "Not now",
                ) {
                    WorkoutMachineCoupling.retryStart()
                }
            }
        }

        /**
         * Tell the rider their resume did not take, and leave the next tap to them.
         *
         * The session has already been put back to paused by [WorkoutMachineCoupling]. The action
         * is a resume because that is what the rider was trying to do — but it is their tap, never
         * an automatic retry, because the belt restarting on its own is exactly what must not
         * happen with someone standing on it.
         */
        fun reportResumeRefused(detail: String) {
            val svc = active ?: return
            svc.mainHandler.post {
                // Never over the stop escalation, which only its own acknowledgement may close.
                if (StopEscalation.active) return@post
                val keyOut = detail == MachineLink.SAFETY_KEY_OUT_RESUME
                svc.showFixIt(
                    title = if (keyOut) "Clip in the safety key" else "The treadmill didn't resume",
                    body = if (keyOut) {
                        "Your workout is paused. Clip the safety key back onto the console, then " +
                            "tap Resume."
                    } else {
                        "Your workout is still paused."
                    },
                    where = detail.takeIf { !keyOut && it.isNotBlank() },
                    actionLabel = "Resume",
                    dismissLabel = "Not now",
                ) {
                    WorkoutSession.resume()
                }
            }
        }

        /**
         * Say why the console paused itself when the safety key came off mid-workout.
         *
         * The console's own screen on a Commercial 1750 does not, and a rider who pulled the clip by
         * accident has no other way to learn why their belt stopped. Acknowledge only: resuming is
         * the rider's call once the key is back, from the Resume button they already have.
         */
        fun reportSafetyKeyOut() {
            val svc = active ?: return
            svc.mainHandler.post {
                if (StopEscalation.active) return@post
                svc.showFixIt(
                    title = "The safety key is out",
                    body = "Your workout is paused. Clip the safety key back onto the console, " +
                        "then tap Resume.",
                    where = null,
                    actionLabel = "OK",
                    dismissLabel = null,
                ) {}
            }
        }

        // v2: Android freezes a channel's importance at creation time, so raising this from MIN to
        // LOW needs a new id to reach consoles that already ran an older build.
        private const val CHANNEL_ID = "stride_overlay_v2"
        private const val NOTIFICATION_ID = 4321

        /**
         * A second channel, at IMPORTANCE_HIGH, for the one thing worth interrupting a rider for.
         *
         * Separate rather than raising [CHANNEL_ID] for the same reason [CHANNEL_ID] carries a `v2`:
         * importance is frozen when a channel is created, so a console that has already run Stride
         * would keep the old one. And the overlay's own notification *should* stay LOW — it is a
         * way back to the launcher, not an alarm.
         */
        private const val ALERT_CHANNEL_ID = "stride_safety_alert_v1"
        private const val ALERT_NOTIFICATION_ID = 4322

        /** Minimum travel before an edge touch is treated as navigation rather than passed up. */
        private const val SWIPE_THRESHOLD_DP = 48f

        /** Width of the always-present touchable edge strips. */
        private const val EDGE_STRIP_WIDTH_DP = 20f

        /** Non-zero first-frame top inset until the metrics pill reports its real laid-out height. */
        private const val HUD_TOP_ESTIMATE_DP = 92f

        /** Non-zero first-frame bottom inset until the bottom bar reports its real laid-out height. */
        private const val HUD_BOTTOM_ESTIMATE_DP = 112f

        /** Width of a quick-pick column. */
        private const val RAIL_WIDTH_DP = 132f

        /**
         * The quick picks shown when the machine has not published its own.
         *
         * Whole steps over the range a NordicTrack treadmill covers, highest first to match the
         * order GlassOS publishes and the order the column is laid out in. These are a fallback for
         * display, not a claim about the machine: every value picked from them still goes through
         * [MachineCoordinator]'s clamp before it reaches the belt.
         */
        private val INCLINE_LADDER =
            listOf(12.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.0, 2.0, 1.0, 0.0, -1.0, -2.0, -3.0)

        /**
         * The same fallback for a rider who asked for the coarse column.
         *
         * Derived rather than spelled out, so the fallback cannot drift from the column that
         * replaces it: the endpoints are [INCLINE_LADDER]'s, and the spacing is whatever
         * [MachinePresets.inclineLadder] currently produces over them. That keeps the rail from
         * visibly re-spacing itself the moment the machine's real range lands.
         *
         * [INCLINE_LADDER] above is deliberately *not* derived the same way. It skips 11, 9 and 7,
         * so generating it would quietly change the column every rider who never opened the setting
         * has been looking at — and this whole setting is only defensible because its default is
         * untouched.
         */
        private val INCLINE_LADDER_COARSE = MachinePresets.inclineLadder(
            INCLINE_LADDER.last(),
            INCLINE_LADDER.first(),
            InclineSpacing.COARSE,
        )

        private val SPEED_LADDER = listOf(12.0, 10.0, 9.0, 8.0, 7.0, 6.0, 5.0, 4.0, 3.0, 2.0, 1.0)

        /**
         * How far past the end rungs a value may sit and still mark that rung.
         *
         * Small on purpose. Its whole job is to absorb rounding, not to pull a stopped belt onto
         * the lowest speed pill.
         */
        private const val RAIL_MARK_TOLERANCE = 0.25

        /**
         * How close the machine must get before a requested value counts as reached.
         *
         * Per control, because the units are not comparable: half a mile an hour is a stride
         * change, half a percent of incline is not perceptible and the console reports incline in
         * whole steps anyway.
         */
        private const val SPEED_ARRIVED_TOLERANCE = 0.3
        private const val INCLINE_ARRIVED_TOLERANCE = 0.5

        /**
         * How long a requested value stays marked with no progress toward it.
         *
         * Refreshed every time the machine moves closer, so this is the timeout for a request that
         * is going *nowhere* — refused, lost, or overridden — not a budget for the whole ramp. A
         * long climb outlasts it comfortably; an ignored tap clears in a few seconds.
         */
        private const val PENDING_GRACE_MS = 5_000L

        /** Wide enough for the five fan segments, which are the sheet's widest row. */
        private const val MENU_WIDTH_DP = 700f
        private val DESTRUCTIVE_INK = Color.rgb(255, 138, 128)

        /**
         * Gaps the track floor leaves around the middle of the screen.
         *
         * The floor is sized to the whole centre region rather than to a fixed footprint. It is the
         * one surface on this screen that is *about* the shape it draws, and a 1020 x 300 dp strip
         * sitting on the bottom bar gave it a quarter of the space and a squashed oval to draw in.
         * The corners it leaves empty are exactly where the goal ring and the now-playing card sit,
         * so filling the middle costs nothing that was being used.
         */
        private const val FLOOR_SIDE_GAP_DP = 16f
        private const val FLOOR_EDGE_GAP_DP = 10f

        /** Fallback top inset for the floor when the metric strip is collapsed away. */
        private const val FLOOR_TOP_FALLBACK_DP = 72f

        /** Diameter of the circular corner toggles, and the room the rails must leave them. */
        private const val CORNER_SIZE_DP = 84f

        /** Diameter of the goal ring window. */
        private const val RING_SIZE_DP = 260f

        /**
         * Bottom space the now-playing card occupies, reserved for Stride's own Flutter UI.
         *
         * The card floats over whatever is underneath, and third-party apps neither know nor care.
         * The launcher does: without this the card sat on top of a pinned tile and hid its label.
         */
        private const val NOW_PLAYING_RESERVE_DP = 130f

        /** Stock draws a quarter-mile lap, and the rider's sense of "a lap" should match it. */
        private const val LAP_MILES = 0.25
        private const val LAP_TITLE = "\u00BC mile"

        private const val HANDLE_HEIGHT_DP = 80f

        /**
         * Shared so the "Show" handle lands exactly where "Hide overlay" was.
         *
         * The two are one control in the rider's head — the same switch in its two positions — so
         * having Hide sit bottom-right and Show reappear bottom-centre made it read as a different
         * button and cost a hunt every time.
         *
         * The inset is measured, not derived: the bar's own bottom padding also carries the safety
         * notice, so matching the padding alone left the handle sitting 25 px low.
         */
        private const val HIDE_BUTTON_WIDTH_DP = 150f
        private const val BAR_SIDE_PADDING_DP = 22f
        private const val BAR_BOTTOM_PADDING_DP = 10f
        private const val HANDLE_BOTTOM_INSET_DP = 39f

        /** Fraction of the screen height the edge strips span, centred vertically. */
        private const val EDGE_STRIP_SPAN = 0.5f

        /**
         * Gesture-tracking strategy toggle for S3, so both approaches can be measured on the real
         * device.
         *
         * false (default, safer): do NOT resize the strip on ACTION_DOWN. Android delivers the whole
         * pointer stream (MOVE/UP, even outside the window bounds) to the window that received
         * ACTION_DOWN, so raw coordinates alone are enough to track the drag. Nothing ever grows to
         * full screen, so there is no way to strand a fullscreen window that swallows every touch on
         * a device with no Home button.
         *
         * true: grow the strip to full screen on ACTION_DOWN (the classic third-party gesture-nav
         * trick). Kept behind this flag purely to A/B it on hardware; the expansion path is made
         * crash-safe below so a failure can never leave a fullscreen window stranded.
         */
        private const val RESIZE_ON_DOWN = false

        @Volatile
        var isRunning: Boolean = false
            private set

        /** Last measured top edge chrome height. The bridge uses this to inset Flutter independently. */
        @Volatile
        var hudTopPx: Int = 0
            private set

        /** Last measured bottom edge chrome height. The bridge uses this to inset Flutter independently. */
        @Volatile
        var hudBottomPx: Int = 0

        /**
         * Extra bottom space occupied by floating overlay cards, over and above the bottom bar.
         *
         * Kept separate from [hudBottomPx] on purpose: the bar height is what the overlay's own
         * windows anchor to, so folding the card's height into it would push the card up by its
         * own height every time it appeared. Only the inset published to Flutter adds this.
         */
        var hudBottomExtraPx: Int = 0
            private set

        /** Compatibility for older Flutter/bridge lanes while they migrate to hudTopPx/hudBottomPx. */
        @Volatile
        var hudHeightPx: Int = 0
            private set

        /**
         * Last measured width of the incline rail down the left edge.
         *
         * Reported separately from the top and bottom insets because the rails are what actually
         * cover the launcher's app grid, and a launcher that lays out tiles underneath an opaque
         * rail hides the very thing it exists to show.
         */
        @Volatile
        var hudLeftPx: Int = 0
            private set

        /** Last measured width of the speed rail down the right edge. */
        @Volatile
        var hudRightPx: Int = 0
            private set

        /** Diagnostics for the spike harness. */
        @Volatile
        var lastGesture: String = "none"
            private set

        /**
         * Separated interference counters (plan section 3.3, "the unavoidable cost").
         *
         * The old single edgeTouchCount conflated three very different things. They are split so the
         * tester can tell intentional navigation apart from genuinely stolen input:
         */

        /** Every ACTION_DOWN that landed in an edge strip. Each one is a touch taken from the app. */
        @Volatile
        var edgeTouchCount: Int = 0
            private set

        /** Touches that became a real navigation swipe. Intentional; the strip did its job. */
        @Volatile
        var navGestureCount: Int = 0
            private set

        /**
         * Touches that entered a strip but never navigated (short taps, tiny drags). This is the
         * pure-interference number: input stolen from the app underneath for no benefit, and it
         * cannot be re-injected without INJECT_EVENTS.
         */
        @Volatile
        var stolenTouchCount: Int = 0
            private set

        /** Gestures the system cancelled (ACTION_CANCEL). Cleanup only; never a completed swipe. */
        @Volatile
        var cancelledGestureCount: Int = 0
            private set

        /** Foreground package at the moment of the last edge touch, for per-app attribution. */
        @Volatile
        var lastTouchForegroundPackage: String? = null
            private set

        fun resetCounters() {
            edgeTouchCount = 0
            navGestureCount = 0
            stolenTouchCount = 0
            cancelledGestureCount = 0
            lastTouchForegroundPackage = null
            lastGesture = "counters reset"
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var systemAudio: SystemAudio
    private val mainHandler = Handler(Looper.getMainLooper())
    private var topMetricsView: View? = null
    private var leftInclineView: View? = null
    private var rightSpeedView: View? = null
    /** Which [MachineLink.presetsGeneration] the rails on screen were built from. */
    private var appliedPresetsGeneration: Int = -1

    private var inclineRail: RailBinding? = null
    private var speedRail: RailBinding? = null
    private var bottomBarView: View? = null
    private var handleView: TextView? = null
    private val edgeViews = mutableListOf<View>()
    private var chromeVisible: Boolean = true
    private var metricsVisible: Boolean = true
    private var railsVisible: Boolean = true
    private var trackFloorView: TrackFloorView? = null
    private var trackFloorRoot: View? = null

    /**
     * Where the rider is around the lap. Outlives the floor's window on purpose: collapsing the
     * chrome and opening it again should put the marker back where it was, not back at the start.
     */
    private val lapTracker = LapTracker(LAP_MILES)

    /**
     * The last lap number the machine actually reported, or 1 before it has reported any.
     *
     * Held here rather than left to the view because [addTrackFloor] builds a *new* [TrackFloorView]
     * on every chrome rebuild, and the lap number is what picks the track's colour now. Without
     * this, a rebuild on lap seven — a goal being set, a video starting, the rails being hidden —
     * would repaint the loop back to its lap-one colour and claim the workout had restarted.
     *
     * Survives a dropped reading for the same reason: [LapTracker] gives up after twelve seconds,
     * and "we cannot see you" is not "you are back at the beginning".
     */
    private var lastKnownLap = 1
    private var goalRingView: GoalRingView? = null
    private var goalRingRoot: View? = null
    private var cornerLeftView: View? = null
    private var cornerRightView: View? = null
    private var nowPlayingRoot: View? = null
    private var nowPlayingArt: ImageView? = null
    private var nowPlayingTitle: TextView? = null
    private var nowPlayingArtist: TextView? = null
    private var nowPlayingPlay: TextView? = null

    private var elapsedHeroView: TextView? = null
    private var primaryTransportButton: TextView? = null
    private var endTransportButton: TextView? = null
    private var volumeValueView: TextView? = null
    private var moreMenuView: View? = null
    private var fixItView: View? = null
    private val fanSegmentViews = mutableMapOf<Int, TextView>()

    private val amber = Color.rgb(255, 178, 55)
    private val amberMuted = Color.rgb(255, 222, 171)
    private val cyan = Color.rgb(40, 199, 255)
    private val cyanMuted = Color.rgb(190, 234, 255)

    /**
     * The fan's colour, and deliberately none of the three this overlay already spends.
     *
     * Amber is incline, cyan is speed, and the salmon of [DESTRUCTIVE_INK] is a machine that will
     * not answer. A fan cell wearing any of them would be making a claim about the treadmill that
     * it does not mean. This is the violet from `StrideColors.appFallbacks`, which nothing in the
     * top strip uses.
     */
    private val fanViolet = Color.rgb(182, 146, 255)

    /**
     * The fan readout's own views, kept apart from [machineCells].
     *
     * The generic ticker can only rewrite a cell's text between two fixed colours and two fixed
     * sizes. This one also has to change its *label*, and to appear and disappear, because a
     * treadmill with no fan must not have a fan cell at all — so it gets its own refresh.
     */
    private class FanCell(
        val root: View,
        val divider: View,
        val value: TextView,
        val label: TextView,
    )

    private var fanCell: FanCell? = null

    private val workoutListener = WorkoutSession.Listener { state, _ ->
        mainHandler.post {
            // A setpoint the rider asked for before the machine would take one. RUNNING is the
            // first moment the console will accept it; IDLE means the start was refused or given
            // up on, and a request that outlived its workout must never be replayed into the next.
            when (state) {
                WorkoutSession.State.RUNNING -> pendingSetpoint?.let {
                    pendingSetpoint = null
                    it()
                }
                WorkoutSession.State.IDLE -> pendingSetpoint = null
                else -> Unit
            }
            // A lap position measured against the previous session says nothing about this one, and
            // the machine's own distance counter resets underneath us at the same moment. The
            // colour the track earned goes with it: a new workout starts on lap one's palette.
            if (state == WorkoutSession.State.IDLE) {
                lapTracker.reset()
                lastKnownLap = 1
            }
            // The track floor and the goal ring only exist while a workout does, so a state change
            // is a structural change to the chrome, not just new text in it. Rebuilding only when
            // the answer actually flipped keeps pause/resume from tearing the overlay down twice.
            val structural = trackFloorWanted() != (trackFloorView != null) ||
                WorkoutGoal.trackable() != (goalRingView != null)
            if (chromeVisible && structural) {
                rebuildChromeViews()
            } else {
                updateWorkoutUi()
                scheduleElapsedTicker()
            }
        }
    }

    private val elapsedTicker = object : Runnable {        override fun run() {
            updateElapsedDisplays()
            if (WorkoutSession.state == WorkoutSession.State.RUNNING) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    /**
     * A readout whose value comes from the machine, with the closure that re-reads it.
     *
     * These refresh on their own clock, not on the workout timer's, because the belt's speed is a
     * fact about the machine and not about whether Stride's own session happens to be running. A
     * readout that only updated while our timer ran would freeze at the moment someone pauses
     * Stride and keeps walking.
     *
     * The sizes and colours are carried per readout rather than assumed, because the top pills and
     * the side rails style themselves differently, and a refresh that imposed one style on the
     * other would quietly redesign the overlay a second after it appeared.
     */
    private data class MachineCell(
        val root: View,
        val unit: String,
        val valueColor: Int,
        val blankColor: Int,
        val valueSize: Float,
        val blankSize: Float,
        val read: () -> String,
    )

    private val machineCells = mutableListOf<MachineCell>()
    private var machineNoticeView: TextView? = null

    private val machineTicker = object : Runnable {
        override fun run() {
            updateMachineMetrics()
            // Re-arm for as long as the chrome is on screen. Keying this to the metric cells alone
            // would freeze the track floor, the goal ring, and the now-playing card whenever the
            // rider collapsed the top strip — which is exactly when those are the only readout left.
            if (chromeVisible) mainHandler.postDelayed(this, 1000L)
        }
    }

    private fun updateMachineMetrics() {
        // The rails are built before any machine has been asked what it offers, so the first build
        // always uses the fallback ladder. When the real answer lands the pills themselves have to
        // change — not just their highlight — and that means adding and removing views, which only
        // a rebuild does. Gated on the generation so this happens once or twice a session rather
        // than every tick; we are on the main handler here, so a rebuild is safe.
        val presets = MachineLink.presetsGeneration.get()
        if (presets != appliedPresetsGeneration) {
            appliedPresetsGeneration = presets
            rebuildChromeViews()
            return
        }
        syncRailHighlights()
        machineCells.forEach { entry ->
            val view = entry.root.findViewWithTag<TextView>("value") ?: return@forEach
            val value = entry.read()
            val blank = value == MachineLink.NO_READING
            view.text = if (entry.unit.isEmpty() || blank) value else "$value ${entry.unit}"
            // "Not measured" is a long string and must never be styled like a confident reading.
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (blank) entry.blankSize else entry.valueSize)
            view.setTextColor(if (blank) entry.blankColor else entry.valueColor)
        }
        machineNoticeView?.let { notice ->
            notice.text = MachineLink.metricsNotice
            // An error has to read like one. In the normal case this line is a quiet reminder about
            // the safety key; when the console has lost the treadmill it is the only thing on
            // screen saying so, and parchment-on-black is not how you say "nothing will move".
            notice.setTextColor(
                if (MachineLink.consoleDetached) Color.rgb(255, 138, 128) else Color.rgb(238, 226, 202),
            )
        }
        trackFloorView?.let { applyLapPosition(it) }
        goalRingView?.let { applyGoalRing(it) }
        applyFanReadout()
        // The fan picker in the menu sheet has the same problem the readout does, from the other
        // end: it only repainted on a tap, so anything that moved the fan while the sheet was open
        // left it lit on a state that had gone. Stride's own automatic fan writes at the start and
        // end of a workout do exactly that, and so does the console's own fan button.
        refreshFanSegments()
        refreshNowPlaying()
    }

    /**
     * Register a top metric pill for live refresh.
     *
     * The unit now lives in the label under the figure, so nothing is appended to the number
     * itself; the cell keeps an empty unit and the strip stays a column of bare numerals.
     */
    private fun trackPill(cell: View, read: () -> String) {
        machineCells += MachineCell(
            root = cell,
            unit = "",
            valueColor = Color.WHITE,
            blankColor = Color.rgb(150, 165, 188),
            valueSize = 31f,
            blankSize = 15f,
            read = read,
        )
    }

    private val overlayType: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /**
     * Raise or clear the safety-key warning, on every surface this service owns.
     *
     * Registered rather than called, so the confirmation thread does not have to know whether an
     * overlay exists. Posted to the main thread because it adds a window.
     */
    private val escalationListener = StopEscalation.Listener { escalationActive ->
        mainHandler.post {
            if (escalationActive) {
                showStopEscalation()
                raiseEscalationNotification()
            } else {
                clearEscalationNotification()
            }
            // The primary control changes with it: Start is withheld while this is up.
            updateTransportButtons()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = this
        // Before anything reads a setting. The overlay can be started by BootReceiver with no
        // Activity ever having run, so it cannot assume the launcher attached the store first.
        StrideSettings.attach(this)
        // Android drops enabled_accessibility_services on reinstall, which silently kills Back and
        // Recents. If Stride holds WRITE_SECURE_SETTINGS it just puts them back here, before the
        // rider ever finds out. Without that grant this is a no-op and the setup card asks instead.
        StridePermissions.repair(this)
        trackFloorChosen = StrideSettings.trackFloor
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        systemAudio = SystemAudio(this)
        WorkoutSession.addListener(workoutListener)
        StopEscalation.addListener(escalationListener)
        // After the listener, so a latch that outlived the process raises the card and the alert on
        // the way past rather than sitting in memory with nothing drawing it. This is the case that
        // matters most: the service being killed while a stop was unconfirmed is exactly when a
        // rider needs to be told again, and it is exactly when nothing would otherwise tell them.
        StopEscalation.restore()
        // Start reading the machine here rather than in the Activity: the overlay outlives the
        // launcher UI, and the metrics on it are exactly what someone mid-run is looking at.
        MachineLink.attach(this)
        // Also attached here, not only from the bridge: the overlay outlives the Flutter engine,
        // and the pause button on it must still stop the belt after the launcher UI is gone.
        WorkoutMachineCoupling.attach()
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> showOverlays()
        }
        // STICKY so S9 can observe whether the system restarts us under memory pressure.
        return START_STICKY
    }

    override fun onDestroy() {
        WorkoutSession.removeListener(workoutListener)
        StopEscalation.removeListener(escalationListener)
        mainHandler.removeCallbacks(elapsedTicker)
        hideOverlays()
        isRunning = false
        // Only clear the shared handle if it still points at us: a restart can construct the new
        // service before the old one is destroyed, and nulling it then would strand the live one.
        if (active === this) active = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notification

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Stride overlay",
                // LOW, not MIN: MIN can be collapsed out of sight, and this notification is the
                // only way back to Stride from screens that hide our overlay.
                NotificationManager.IMPORTANCE_LOW,
            )
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        }
        // Android hides our overlay windows over Settings (anti-tapjacking), which takes Back and
        // Home away exactly where a rider is most likely to get lost. The shade is a system window
        // and stays reachable, so this notification is the escape hatch back to the launcher.
        val home = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        val backToStride = PendingIntent.getActivity(this, 0, home, flags)
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Stride is running")
            .setContentText("Tap to return to the launcher")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(backToStride)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    // ---------------------------------------------------------------- windows

    private fun showOverlays() {
        if (isRunning) return
        // Edge strips are independent from the rails, so swipe recovery still works when all visible
        // chrome is hidden and no center overlay window exists.
        addEdgeStrip(Gravity.START)
        addEdgeStrip(Gravity.END)
        isRunning = true
        chromeVisible = true
        metricsVisible = true
        rebuildChromeViews()
        addHandle()
        updateWorkoutUi()
        scheduleElapsedTicker()
    }

    private fun hideOverlays() {
        removeChromeViews()
        dismissMoreMenu()
        dismissFixIt()
        handleView?.let { safeRemove(it) }
        handleView = null
        edgeViews.forEach { safeRemove(it) }
        edgeViews.clear()
        elapsedHeroView = null
        primaryTransportButton = null
        endTransportButton = null
        volumeValueView = null
        publishTopInset(0)
        publishBottomInset(0)
    }

    private fun safeRemove(v: View) {
        try {
            windowManager.removeView(v)
        } catch (_: IllegalArgumentException) {
            // Already detached.
        }
    }

    private fun dp(value: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics,
    ).toInt()

    private fun roundedRect(color: Int, radius: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (strokeColor != null) {
                setStroke(dp(1f), strokeColor)
            }
        }

    private fun oval(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private fun rippleRounded(color: Int, radius: Float, strokeColor: Int? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(90, 255, 255, 255)),
            roundedRect(color, radius, strokeColor),
            roundedRect(Color.WHITE, radius),
        )

    private fun textView(
        text: String,
        sizeSp: Float,
        color: Int = Color.WHITE,
        bold: Boolean = false,
        gravity: Int = Gravity.START,
    ): TextView = TextView(this).apply {
        this.text = text
        setTextColor(color)
        textSize = sizeSp
        typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        this.gravity = gravity
        includeFontPadding = false
    }

    private fun scheduleElapsedTicker() {
        mainHandler.removeCallbacks(elapsedTicker)
        updateElapsedDisplays()
        if (WorkoutSession.state == WorkoutSession.State.RUNNING) {
            mainHandler.postDelayed(elapsedTicker, 1000L)
        }
    }

    private fun updateElapsedDisplays() {
        val elapsed = WorkoutSession.formatElapsed(WorkoutSession.elapsedMs())
        elapsedHeroView?.text = elapsed
    }

    private fun updateWorkoutUi() {
        updateElapsedDisplays()
        updateTransportButtons()
        updateVolumeViews()
    }

    private fun updateTransportButtons() {
        val primary = primaryTransportButton ?: return
        // Ending only makes sense once the rider has already stopped moving. While the belt runs,
        // Pause is the single thing worth reaching for, and a stop lives one tap deeper.
        if (WorkoutSession.state == WorkoutSession.State.PAUSED) {
            endTransportButton?.visibility = View.VISIBLE
        }
        when (WorkoutSession.state) {
            WorkoutSession.State.IDLE -> {
                // Start is withheld while a stop is outstanding and unexplained. Offering to set a
                // belt moving that Stride could not confirm had stopped is the same mistake as
                // reporting it stopped, one screen later — and the card over this is telling the
                // rider to go and use the safety key. It comes back the moment they acknowledge it.
                val escalated = StopEscalation.active
                configureActionText(
                    primary,
                    label = if (escalated) "Use the safety key" else "Start workout",
                    primary = true,
                    enabled = true,
                    destructive = escalated,
                ) {
                    if (escalated) {
                        showStopEscalation()
                        lastGesture = "safety key warning reopened"
                    } else {
                        WorkoutSession.start()
                        lastGesture = "timer started"
                    }
                }
                // Hidden rather than greyed out. A disabled "End workout" beside "Start workout"
                // is a control the rider has to read and dismiss every time they glance down.
                endTransportButton?.visibility = View.GONE
            }

            WorkoutSession.State.STARTING -> {
                // Says what is actually happening, and stays tappable as a cancel. A disabled
                // button here would be the app telling a rider standing on a treadmill to wait
                // with no way out, and the belt may be about to move — reaching for the screen to
                // call it off is exactly what they should be able to do.
                configureActionText(
                    primary,
                    label = "Starting…",
                    primary = true,
                    enabled = true,
                ) {
                    WorkoutSession.abandon()
                    lastGesture = "start cancelled"
                }
                endTransportButton?.visibility = View.GONE
            }

            WorkoutSession.State.STOPPING -> {
                // The honest sentence for the gap this state exists to cover: the stop is on the
                // wire and nothing has confirmed the belt is at rest. It stays tappable, and it
                // sends the stop again — a rider pressing a stop control twice means it harder.
                // The one thing it must not say is that the workout is over.
                configureActionText(
                    primary,
                    label = "Stopping…",
                    primary = true,
                    enabled = true,
                    destructive = true,
                ) {
                    WorkoutSession.stop()
                    lastGesture = "stop re-sent"
                }
                endTransportButton?.visibility = View.GONE
            }

            WorkoutSession.State.RUNNING -> {
                configureActionText(
                    primary,
                    label = "Pause workout",
                    primary = true,
                    enabled = true,
                ) {
                    WorkoutSession.pause()
                    lastGesture = "timer paused"
                }
                endTransportButton?.visibility = View.GONE
            }

            WorkoutSession.State.PAUSED -> {
                configureActionText(
                    primary,
                    label = "Resume workout",
                    primary = true,
                    enabled = true,
                ) {
                    WorkoutSession.resume()
                    lastGesture = "timer resumed"
                }
                configureActionText(
                    endTransportButton,
                    label = "End workout",
                    primary = false,
                    enabled = true,
                    destructive = true,
                ) {
                    WorkoutSession.stop()
                    lastGesture = "workout ended"
                }
            }
        }
    }

    private fun configureActionText(
        button: TextView?,
        label: String,
        primary: Boolean,
        enabled: Boolean,
        destructive: Boolean = false,
        onClick: () -> Unit,
    ) {
        button ?: return
        button.text = label
        button.isEnabled = enabled
        button.isClickable = enabled
        button.alpha = if (enabled) 1f else 0.5f
        // Ending a workout is the only irreversible thing on this bar, so it carries the warning
        // colour in its text and edge. An outline rather than a red slab: it must read as serious
        // without competing with the primary action for the eye.
        button.setTextColor(
            when {
                !enabled -> Color.rgb(150, 161, 178)
                destructive -> DESTRUCTIVE_INK
                else -> Color.WHITE
            },
        )
        button.background = rippleRounded(
            color = when {
                !enabled -> Color.rgb(30, 36, 45)
                destructive -> Color.argb(60, 120, 30, 34)
                primary -> Color.rgb(20, 109, 255)
                else -> Color.rgb(48, 58, 74)
            },
            radius = 24f,
            strokeColor = when {
                !enabled -> Color.argb(120, 93, 105, 124)
                destructive -> DESTRUCTIVE_INK
                else -> Color.argb(180, 178, 211, 255)
            },
        )
        button.setOnClickListener(if (enabled) View.OnClickListener { onClick() } else null)
    }

    private fun updateVolumeViews() {
        volumeValueView?.text = volumeText()
    }

    private fun changeVolume(delta: Int) {
        val snapshot = systemAudio.snapshot()
        val current = snapshot["level"] ?: 0
        systemAudio.setLevel(current + delta)
        updateVolumeViews()
        lastGesture = "media volume ${if (delta > 0) "up" else "down"}"
    }

    private fun volumeText(): String {
        val snapshot = systemAudio.snapshot()
        val level = snapshot["level"] ?: 0
        val max = snapshot["max"] ?: 0
        return String.format(Locale.US, "%d / %d", level, max)
    }

    private fun showMachineControlUnavailable() {
        val reason = MachineLink.unavailableReason()
        lastGesture = if (MachineLink.canCommand()) {
            "machine command blocked: console refusing writes"
        } else {
            "machine command blocked: disconnected"
        }
        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
    }

    /**
     * Back and Recents, or an explanation of why they did nothing.
     *
     * Android clears `enabled_accessibility_services` on its own — reinstalling Stride does it,
     * and so did uninstalling an unrelated app. Before this, Back simply stopped working: no
     * error, no log the rider can see, just a dead button on a console with no physical buttons.
     * That is how someone ends up stranded inside Netflix.
     *
     * So a failure is never silent. It says what broke and opens the page that fixes it.
     */
    private fun navigateOrExplain(label: String, action: (StrideAccessibilityService) -> Boolean) {
        val svc = StrideAccessibilityService.instance
        if (svc != null && action(svc)) {
            lastGesture = "$label ok"
            return
        }
        // Try to fix it outright before bothering the rider. When Stride holds WRITE_SECURE_SETTINGS
        // this turns a dead button into a working one with no dialog at all — though the service
        // still has to be bound by the system, so this press may be the one that pays for it.
        if (StridePermissions.repair(this).isNotEmpty()) {
            lastGesture = "$label restored the accessibility grant"
            StrideAccessibilityService.instance?.let {
                if (action(it)) return
            }
        }
        lastGesture = "$label failed: accessibility service not connected"
        showFixIt(
            title = "$label isn't working",
            body = "Android switched Stride's accessibility service off, and it is the only way to " +
                "send $label to another app. Turn it back on and this button works again.",
            where = "Find Stride Spikes in the list and switch it on.",
            actionLabel = "Open settings",
        ) {
            StridePermissions.openSettingsFor(this, StridePermissions.ACCESSIBILITY)
        }
    }

    /**
     * A modal the rider can act on, over whatever app is running.
     *
     * A Toast would be wrong here: it is unreadable at arm's length on a moving treadmill, and it
     * cannot carry the button that actually fixes the problem. Telling someone a permission is
     * missing without taking them to it is the same as not telling them.
     */
    private fun showFixIt(
        title: String,
        body: String,
        where: String?,
        actionLabel: String,
        dismissLabel: String? = "Not now",
        /**
         * Whether tapping the scrim closes the card.
         *
         * False for the safety-key escalation, and that is the whole difference between a card that
         * *informs* and one that *warns*. Every other card here can be waved away with a tap
         * anywhere, which is right when the cost of missing it is a fan left on. It is wrong when
         * the cost is a rider stepping onto a belt Stride could not confirm had stopped.
         */
        dismissible: Boolean = true,
        accent: Int = Color.rgb(214, 158, 62),
        onAction: () -> Unit,
    ) {
        dismissFixIt()
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(196, 2, 5, 11))
            isClickable = true
            if (dismissible) setOnClickListener { dismissFixIt() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.rgb(9, 14, 24), 30f, Color.argb(180, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setPadding(dp(34f), dp(28f), dp(34f), dp(28f))
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                dp(720f),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        card.addView(textView(title, 30f, Color.rgb(236, 242, 255), bold = true))
        card.addView(
            textView(body, 19f, Color.rgb(178, 192, 216)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12f) }
            },
        )
        if (where != null) {
            card.addView(
                textView(where, 19f, accent, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10f) }
                },
            )
        }
        card.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(24f) }
                addView(menuAction("Not now") { dismissFixIt() }.apply {
                    if (dismissLabel == null) visibility = View.GONE else text = dismissLabel
                })
                addView(
                    menuAction(actionLabel) {
                        dismissFixIt()
                        onAction()
                    }.apply {
                        setTextColor(Color.rgb(5, 10, 18))
                        background = rippleRounded(
                            color = accent,
                            radius = 22f,
                            strokeColor = accent,
                        )
                    },
                )
            },
        )
        scrim.addView(card)
        try {
            windowManager.addView(
                scrim,
                baseParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    Gravity.TOP or Gravity.START,
                ),
            )
            fixItView = scrim
        } catch (_: Exception) {
            fixItView = null
        }
    }

    private fun dismissFixIt() {
        fixItView?.let { safeRemove(it) }
        fixItView = null
    }

    /**
     * Draw the one card in this app that a rider is not allowed to wave away.
     *
     * `docs/PLAN.md` §5.4 requires that a stop which is neither acked nor observed to decelerate
     * escalates here rather than to "stopped". Everything about this card is chosen against that
     * sentence:
     *
     * - **No scrim dismiss and no "Not now".** Every other card closes on a tap anywhere, which is
     *   right when the cost of missing it is a fan left running. It is wrong when the cost is a
     *   rider stepping onto a belt nothing confirmed had stopped. The only way out is the one
     *   action, and the action is an acknowledgement rather than a fix — Stride cannot fix this.
     * - **Red, not the amber every other card uses.** This is not a thing that went wrong with the
     *   app. It is a thing that may be wrong with the treadmill.
     * - **It says what failed before it says what to do.** "The console never accepted the stop"
     *   and "the console accepted it and the belt is still moving" are the same verdict and very
     *   different things to be standing next to.
     *
     * It is drawn in the fix-it layer, above the chrome, so it cannot occlude the pinned stop
     * control — the hazard table's "navigation panel or edge gesture hides the stop control while
     * moving" row applies here more than anywhere.
     */
    private fun showStopEscalation() {
        showFixIt(
            title = "USE THE SAFETY KEY",
            body = StopEscalation.explain(StopEscalation.lastReason) + "\n\n" +
                StopEscalation.INSTRUCTION,
            where = null,
            actionLabel = "I've stopped the belt",
            dismissLabel = null,
            dismissible = false,
            accent = Color.rgb(226, 72, 72),
        ) {
            StopEscalation.acknowledge()
            lastGesture = "safety key warning acknowledged"
        }
    }

    /**
     * The same warning, in the shade, for the case where nobody is looking at the overlay.
     *
     * [WorkoutSession]'s own note is that the overlay outlives the Flutter engine and keeps
     * counting "while the user is inside Netflix" — which is exactly when no card of ours is on
     * screen. An alarm only a foreground view can raise is not an alarm, so this one goes through
     * the notification the foreground service already owns.
     *
     * A **separate high-importance channel**, because Android freezes a channel's importance at
     * creation and the overlay's own channel is deliberately LOW. Tapping it returns to the
     * launcher, which draws the same warning.
     */
    private fun raiseEscalationNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // No SDK_INT guard, unlike startForegroundWithNotification above: minSdk is 26, so both
        // NotificationChannel and FLAG_IMMUTABLE are always available and lint says so. The older
        // guards predate that floor and are left alone rather than tidied from here.
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Treadmill safety alerts",
            NotificationManager.IMPORTANCE_HIGH,
        )
        channel.enableVibration(true)
        nm.createNotificationChannel(channel)
        val home = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        val backToStride = PendingIntent.getActivity(
            this,
            1,
            home,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = Notification.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle("USE THE SAFETY KEY")
            .setContentText(StopEscalation.INSTRUCTION)
            .setStyle(Notification.BigTextStyle().bigText(StopEscalation.INSTRUCTION))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentIntent(backToStride)
            // Ongoing and un-cancellable by a swipe: this is a latch, and a rider clearing it from
            // the shade would be dismissing a safety warning without ever reading what it said.
            .setOngoing(true)
            .setAutoCancel(false)
            .build()
        runCatching { nm.notify(ALERT_NOTIFICATION_ID, notification) }
            .onFailure {
                android.util.Log.w("OverlayService", "could not raise the safety-key notification", it)
            }
    }

    private fun clearEscalationNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(ALERT_NOTIFICATION_ID) }
    }

    private fun distanceText(): String =
        MachineLink.distanceMiles?.let { String.format(Locale.US, "%.2f", it) }
            ?: MachineLink.NO_READING

    private fun paceText(): String =
        MachineLink.paceMinPerMile?.let { pace ->
            val minutes = pace.toInt()
            val seconds = ((pace - minutes) * 60.0).roundToInt()
            String.format(Locale.US, "%d:%02d", minutes + seconds / 60, seconds % 60)
        } ?: MachineLink.NO_READING

    private fun speedText(): String =
        MachineLink.speedMph?.let { String.format(Locale.US, "%.1f", it) }
            ?: MachineLink.NO_READING

    private fun inclineText(): String =
        MachineLink.inclinePercent?.let { String.format(Locale.US, "%.1f", it) }
            ?: MachineLink.NO_READING

    private fun caloriesText(): String =
        MachineLink.calories?.let { String.format(Locale.US, "%.0f", it) }
            ?: MachineLink.NO_READING

    private fun vertGainText(): String =
        MachineLink.vertGainFeet?.let { String.format(Locale.US, "%.0f", it) }
            ?: MachineLink.NO_READING

    /**
     * Heart rate, or [MachineLink.NO_READING].
     *
     * Never a zero. A strap searching for a signal reports 0 bpm and the codec already drops that;
     * drawing it would be the same lie as a fabricated speed, and a more alarming one — it is a
     * claim about the rider rather than about the machine.
     */
    private fun heartRateText(): String =
        MachineLink.heartRateBpm?.toString() ?: MachineLink.NO_READING

    private fun baseParams(width: Int, height: Int, gravity: Int): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            width,
            height,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = gravity
        return params
    }

    private fun publishTopInset(value: Int) {
        hudTopPx = value
        hudHeightPx = value
        repositionRails()
        repositionTrackFloor()
    }

    private fun publishBottomInset(value: Int) {
        hudBottomPx = value
        repositionRails()
        repositionTrackFloor()
    }

    private fun publishSideInset(left: Boolean, value: Int) {
        if (left) hudLeftPx = value else hudRightPx = value
    }

    private fun publishInsetFromLayout(view: View, top: Boolean) {
        val measured = view.height
        if (measured > 0) {
            if (top) publishTopInset(measured) else publishBottomInset(measured)
        }
    }

    private fun showChrome() {
        if (chromeVisible) return
        chromeVisible = true
        rebuildChromeViews()
        updateHandle()
        lastGesture = "overlay chrome shown"
    }

    private fun hideChrome() {
        if (!chromeVisible) return
        chromeVisible = false
        removeChromeViews()
        publishTopInset(0)
        publishBottomInset(0)
        updateHandle()
        lastGesture = "overlay chrome hidden"
    }

    private fun rebuildChromeViews() {
        removeChromeViews()
        if (!chromeVisible) return
        if (metricsVisible) addTopMetrics()
        else addCollapsedMetricsToggle()
        addTrackFloor()
        addGoalRing()
        if (railsVisible) {
            addInclineRail()
            addSpeedRail()
        }
        addCornerControls()
        addNowPlaying()
        addBottomBar()
        updateWorkoutUi()
        scheduleElapsedTicker()
        // Restart the machine ticker against the freshly built views. removeCallbacks first so a
        // rebuild cannot leave two tickers running and double the poll rate.
        mainHandler.removeCallbacks(machineTicker)
        mainHandler.post(machineTicker)
    }

    /**
     * Whether the track floor should currently be drawn.
     *
     * An explicit choice always wins. Absent one, the floor stays out of the way of video: it
     * occupies the middle of the screen, which is where a film is, and nobody put Netflix on to
     * watch a lap counter over it. Music is deliberately not treated the same way -- there is
     * nothing to occlude, and the floor is the more interesting thing to look at.
     */
    private fun trackFloorWanted(): Boolean = trackFloorOn(this)

    private fun addTrackFloor() {
        if (!trackFloorWanted()) return
        val floor = TrackFloorView(this).apply {
            lapTitle = LAP_TITLE
            lapSubtitle = "track length"
            dim = 0.92f
        }
        val root = FrameLayout(this).apply { addView(floor) }
        // Explicitly untouchable: the floor covers the middle of the screen, and the app running
        // underneath owns every tap that lands there. A decorative surface that eats touches is a
        // broken remote control.
        val params = baseParams(0, 0, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        applyTrackFloorBounds(params)
        try {
            windowManager.addView(root, params)
            trackFloorRoot = root
            trackFloorView = floor
            applyLapPosition(floor)
        } catch (_: Exception) {
            trackFloorRoot = null
            trackFloorView = null
        }
    }

    /**
     * Size the floor to the whole middle of the screen: everything the HUD is not using.
     *
     * Measured, not assumed. The bars publish their real heights once they have laid out, and the
     * first frame runs on the estimates, so the floor has to be re-placed when the real numbers
     * land — see [repositionTrackFloor]. Placing it once against the estimate left it sitting
     * roughly 20 px off the bar for the life of the session.
     */
    private fun applyTrackFloorBounds(params: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        // The rails are windows of their own and the floor must not run under them; with the rails
        // away the only things out at the edges are the corner buttons, which sit below the oval.
        val side = if (railsVisible) dp(30f + RAIL_WIDTH_DP + FLOOR_SIDE_GAP_DP) else dp(FLOOR_SIDE_GAP_DP)
        val top = when {
            hudTopPx > 0 -> hudTopPx
            metricsVisible -> dp(HUD_TOP_ESTIMATE_DP)
            else -> dp(FLOOR_TOP_FALLBACK_DP)
        }
        val bottom = if (hudBottomPx > 0) hudBottomPx else dp(HUD_BOTTOM_ESTIMATE_DP)
        val gap = dp(FLOOR_EDGE_GAP_DP)
        params.width = (screenWidth - 2 * side).coerceAtLeast(dp(320f))
        params.height = (screenHeight - top - bottom - 2 * gap).coerceAtLeast(dp(180f))
        params.y = bottom + gap
    }

    private fun repositionTrackFloor() {
        val root = trackFloorRoot ?: return
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return
        val width = lp.width
        val height = lp.height
        val y = lp.y
        applyTrackFloorBounds(lp)
        if (lp.width == width && lp.height == height && lp.y == y) return
        try {
            windowManager.updateViewLayout(root, lp)
        } catch (_: Exception) {
            // The floor is already gone; the next rebuild will place it correctly.
        }
    }

    /**
     * Where the rider is on the lap, or nothing at all.
     *
     * Null is passed through deliberately: [TrackFloorView] draws an empty track for it rather than
     * parking the marker on the start line, which is a claim about a workout we cannot see rather
     * than a report of one.
     *
     * Position and lap go over in one call. They are one sample and the view colours itself from
     * the lap, so handing them across separately let a lap boundary paint the incoming colour
     * around the whole loop for the second it took the marker to animate through the wrap.
     */
    private fun applyLapPosition(floor: TrackFloorView) {
        val position = lapTracker.sample(MachineLink.distanceMiles, System.currentTimeMillis())
        if (position != null) lastKnownLap = position.lap
        floor.setLapPosition(position?.progress, lastKnownLap)
        floor.lapBadge = position?.let { "LAP ${it.lap}" } ?: ""
    }

    private fun addGoalRing() {
        if (!WorkoutGoal.trackable()) return
        val ring = GoalRingView(this).apply {
            title = if (WorkoutGoal.kind == WorkoutGoal.Kind.DISTANCE) "DISTANCE GOAL" else "TIME GOAL"
        }
        applyGoalRing(ring)
        val root = FrameLayout(this).apply {
            addView(ring, FrameLayout.LayoutParams(dp(RING_SIZE_DP), dp(RING_SIZE_DP)))
        }
        // Bottom-right, mirroring the now-playing card on the left. The ring started in the top
        // right and collided with the launcher's own header controls there; nothing else competes
        // for this corner, and it puts goal and media on the same baseline with the track floor
        // running between them.
        val params = baseParams(dp(RING_SIZE_DP), dp(RING_SIZE_DP), Gravity.BOTTOM or Gravity.END)
        params.x = dp(if (railsVisible) RAIL_WIDTH_DP + 24f else CORNER_SIZE_DP + 50f)
        params.y = (hudBottomPx.takeIf { it > 0 } ?: dp(HUD_BOTTOM_ESTIMATE_DP)) + dp(18f)
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try {
            windowManager.addView(root, params)
            goalRingRoot = root
            goalRingView = ring
        } catch (_: Exception) {
            goalRingRoot = null
            goalRingView = null
        }
    }

    private fun applyGoalRing(ring: GoalRingView) {
        val fraction = WorkoutGoal.progressFraction()
        ring.progress = fraction?.toFloat() ?: 0f
        ring.caption = if (fraction == null) "NOT MEASURED" else "COMPLETE"
        val eta = WorkoutGoal.etaMs()
        ring.footnote = when {
            eta == null -> WorkoutGoal.targetLabel()
            eta <= 0L -> "Goal reached"
            else -> "${WorkoutSession.formatElapsed(eta)} to go"
        }
    }

    /**
     * The circular incline and speed buttons in the bottom corners.
     *
     * Stock opens a rotary fine-adjust dial from these. Stride cannot command the machine, so a
     * dial would be a control that does nothing; they show and hide their own quick-pick column
     * instead, which is the useful half of what stock does with that corner.
     */
    private fun addCornerControls() {
        cornerLeftView = addCornerControl(
            icon = R.drawable.ic_metric_incline,
            accent = amber,
            gravity = Gravity.START or Gravity.BOTTOM,
            description = if (railsVisible) "Hide incline and speed columns" else "Show incline and speed columns",
        )
        cornerRightView = addCornerControl(
            icon = R.drawable.ic_metric_speed,
            accent = cyan,
            gravity = Gravity.END or Gravity.BOTTOM,
            description = if (railsVisible) "Hide incline and speed columns" else "Show incline and speed columns",
        )
    }

    private fun addCornerControl(icon: Int, accent: Int, gravity: Int, description: String): View? {
        val size = dp(CORNER_SIZE_DP)
        val button = ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(
                if (railsVisible) Color.rgb(8, 14, 26) else Color.argb(235, 226, 236, 252),
            )
            val inset = dp(22f)
            setPadding(inset, inset, inset, inset)
            background = rippleRounded(
                color = if (railsVisible) accent else Color.argb(226, 15, 22, 40),
                radius = 42f,
                strokeColor = if (railsVisible) null else Color.argb(150, 62, 76, 116),
            )
            contentDescription = description
            elevation = dp(10f).toFloat()
            setOnClickListener {
                railsVisible = !railsVisible
                rebuildChromeViews()
                lastGesture = if (railsVisible) "quick picks shown" else "quick picks hidden"
            }
        }
        val root = FrameLayout(this).apply { addView(button, FrameLayout.LayoutParams(size, size)) }
        val params = baseParams(size, size, gravity)
        params.x = dp(34f)
        params.y = (hudBottomPx.takeIf { it > 0 } ?: dp(HUD_BOTTOM_ESTIMATE_DP)) + dp(18f)
        return try {
            windowManager.addView(root, params)
            root
        } catch (_: Exception) {
            null
        }
    }

    /**
     * A now-playing card for *music*, anchored above the bottom bar on the left.
     *
     * Deliberately not shown for video: a film already fills the screen with its own art and title,
     * so a card repeating them is noise laid over the thing the rider chose to watch. Music has no
     * on-screen presence at all, which is the gap this fills.
     */
    private fun addNowPlaying() {
        val snapshot = MediaNowPlaying.snapshot(this) ?: return
        if (snapshot.isVideo) return

        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedRect(Color.argb(255, 22, 28, 46), 16f, Color.argb(120, 70, 84, 124))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16f).toFloat())
                }
            }
        }
        val title = textView("", 21f, Color.WHITE, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val artist = textView("", 15f, Color.argb(215, 168, 182, 210)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(artist)
        }
        val play = mediaTransport("\u23F8") { MediaNowPlaying.playPause(this); refreshNowPlaying() }
        val service = this
        val transport = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(mediaTransport("\u23EE") {
                MediaNowPlaying.skipPrevious(service)
                service.refreshNowPlaying()
            })
            addView(play)
            addView(mediaTransport("\u23ED") {
                MediaNowPlaying.skipNext(service)
                service.refreshNowPlaying()
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(14f), dp(18f), dp(14f))
            background = roundedRect(Color.argb(250, 12, 17, 32), 26f, Color.argb(140, 58, 72, 112))
            elevation = dp(10f).toFloat()
            addView(art, LinearLayout.LayoutParams(dp(84f), dp(84f)))
            addView(text, LinearLayout.LayoutParams(dp(300f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(16f)
            })
            addView(transport, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10f) })
        }
        val root = FrameLayout(this).apply { addView(row) }
        val params = baseParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START,
        )
        params.x = dp(if (railsVisible) RAIL_WIDTH_DP + 24f else CORNER_SIZE_DP + 50f)
        params.y = (hudBottomPx.takeIf { it > 0 } ?: dp(HUD_BOTTOM_ESTIMATE_DP)) + dp(18f)
        try {
            windowManager.addView(root, params)
            hudBottomExtraPx = dp(NOW_PLAYING_RESERVE_DP)
            nowPlayingRoot = root
            nowPlayingArt = art
            nowPlayingTitle = title
            nowPlayingArtist = artist
            nowPlayingPlay = play
            applyNowPlaying(snapshot)
        } catch (_: Exception) {
            clearNowPlayingRefs()
        }
    }

    private fun mediaTransport(glyph: String, onTap: () -> Unit): TextView {
        val size = dp(56f)
        return TextView(this).apply {
            text = glyph
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Color.argb(240, 226, 236, 252))
            gravity = Gravity.CENTER
            background = rippleRounded(Color.argb(210, 22, 30, 52), 28f, Color.argb(110, 62, 76, 116))
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginStart = dp(8f) }
            setOnClickListener { onTap() }
        }
    }

    private fun applyNowPlaying(snapshot: MediaNowPlaying.Snapshot) {
        nowPlayingTitle?.text = snapshot.title ?: "Playing"
        nowPlayingArtist?.text = listOfNotNull(
            snapshot.artist?.takeIf { it.isNotBlank() },
            snapshot.album?.takeIf { it.isNotBlank() },
        ).joinToString(" \u00B7 ").ifEmpty { snapshot.packageName }
        nowPlayingPlay?.text = if (snapshot.isPlaying) "\u23F8" else "\u25B6"
        val art = MediaNowPlaying.artwork(this)
        if (art != null) nowPlayingArt?.setImageBitmap(art) else nowPlayingArt?.setImageDrawable(null)
    }

    /**
     * Reconcile the card with reality. The card is added and removed rather than merely hidden,
     * because a touchable window parked over a media app would keep eating taps meant for it long
     * after the music stopped.
     */
    private fun refreshNowPlaying() {
        if (!chromeVisible) return
        val snapshot = MediaNowPlaying.snapshot(this)?.takeIf { !it.isVideo }
        if (snapshot == null) {
            nowPlayingRoot?.let { safeRemove(it) }
            clearNowPlayingRefs()
            return
        }
        if (nowPlayingRoot == null) addNowPlaying() else applyNowPlaying(snapshot)
    }

    private fun clearNowPlayingRefs() {
        hudBottomExtraPx = 0
        nowPlayingRoot = null
        nowPlayingArt = null
        nowPlayingTitle = null
        nowPlayingArtist = null
        nowPlayingPlay = null
    }

    private fun removeChromeViews() {
        listOfNotNull(
            topMetricsView, leftInclineView, rightSpeedView, bottomBarView,
            trackFloorRoot, goalRingRoot, cornerLeftView, cornerRightView, nowPlayingRoot,
        ).forEach { safeRemove(it) }
        topMetricsView = null
        leftInclineView = null
        rightSpeedView = null
        inclineRail = null
        speedRail = null
        bottomBarView = null
        trackFloorRoot = null
        trackFloorView = null
        goalRingRoot = null
        goalRingView = null
        cornerLeftView = null
        cornerRightView = null
        clearNowPlayingRefs()
        elapsedHeroView = null
        primaryTransportButton = null
        endTransportButton = null
        volumeValueView = null
        // These hold detached views once the windows are gone. Not clearing them would keep every
        // pill from every rebuild alive and let the ticker write into views nobody can see.
        machineCells.clear()
        machineNoticeView = null
        fanCell = null
        // Every edge is free again. Leaving stale insets published would strand the launcher with
        // dead margins where the chrome used to be, which is most obvious right after the user
        // hides the overlay to watch something.
        publishTopInset(0)
        publishBottomInset(0)
        publishSideInset(left = true, value = 0)
        publishSideInset(left = false, value = 0)
    }

    private fun addTopMetrics() {
        publishTopInset(dp(HUD_TOP_ESTIMATE_DP))
        val root = FrameLayout(this).apply {
            setPadding(dp(142f), dp(12f), dp(142f), dp(0f))
            addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
                val laidOutHeight = bottom - top
                if (laidOutHeight > 0) publishTopInset(laidOutHeight) else publishInsetFromLayout(view, top = true)
            }
        }

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.argb(242, 8, 13, 28), 40f, Color.argb(90, 108, 128, 168))
            elevation = dp(14f).toFloat()
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            )
        }

        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(64f),
            )
        }
        metrics.addView(metricPillCell("incline %", inclineText(), R.drawable.ic_metric_incline, amber, 1f).also {
            trackPill(it) { inclineText() }
        })
        metrics.addView(metricDivider())
        metrics.addView(metricPillCell("miles", distanceText(), R.drawable.ic_metric_miles, Color.rgb(126, 162, 255), 1f).also {
            trackPill(it) { distanceText() }
        })
        metrics.addView(metricDivider())
        metrics.addView(metricPillCell("pace/mi", paceText(), R.drawable.ic_metric_pace, Color.rgb(78, 232, 190), 1f).also {
            trackPill(it) { paceText() }
        })
        metrics.addView(metricDivider())
        metrics.addView(metricPillCell("elapsed", WorkoutSession.formatElapsed(WorkoutSession.elapsedMs()), R.drawable.ic_metric_elapsed, Color.rgb(96, 186, 255), 1.12f).also {
            elapsedHeroView = it.findViewWithTag("value")
        })
        metrics.addView(metricDivider())
        metrics.addView(metricPillCell("cals (est)", caloriesText(), R.drawable.ic_metric_cals, Color.rgb(255, 143, 74), 1f).also {
            trackPill(it) { caloriesText() }
        })
        metrics.addView(metricDivider())
        metrics.addView(metricPillCell("vert gain (ft)", vertGainText(), R.drawable.ic_metric_vertgain, Color.rgb(104, 235, 126), 1f).also {
            trackPill(it) { vertGainText() }
        })
        metrics.addView(metricDivider())
        // Only when the rider has turned the strap on. A permanently blank eighth pill would narrow
        // the seven that do work, to report the absence of an accessory most riders do not own.
        if (StrideSettings.heartRateStrap) {
            metrics.addView(
                metricPillCell("bpm", heartRateText(), R.drawable.ic_metric_heart, Color.rgb(255, 106, 128), 1f).also {
                    trackPill(it) { heartRateText() }
                },
            )
            metrics.addView(metricDivider())
        }
        metrics.addView(metricPillCell("speed mph", speedText(), R.drawable.ic_metric_speed, cyan, 1f).also {
            trackPill(it) { speedText() }
        })
        // The fan goes last because it is the only cell here that is not about the workout — it is
        // an appliance on the console, and trailing it keeps the seven workout metrics in the order
        // and the relative positions a rider already knows.
        addFanCell(metrics)
        pill.addView(metrics)
        // No safety notice here. The bottom bar already carries it, and the same warning printed
        // twice on one screen is read as decoration -- which is exactly how a rider learns to stop
        // reading the one that matters.
        root.addView(pill)

        val params = baseParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        )
        try {
            windowManager.addView(root, params)
            topMetricsView = root
            root.post { publishInsetFromLayout(root, top = true) }
        } catch (_: Exception) {
            topMetricsView = null
            publishTopInset(0)
        }
    }

    private fun addCollapsedMetricsToggle() {
        publishTopInset(dp(72f))
        val root = FrameLayout(this).apply {
            setPadding(dp(0f), dp(12f), dp(0f), dp(0f))
            addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
                val laidOutHeight = bottom - top
                if (laidOutHeight > 0) publishTopInset(laidOutHeight) else publishInsetFromLayout(view, top = true)
            }
        }
        root.addView(smallPillButton("Show metrics", Color.rgb(8, 16, 28), Color.rgb(226, 238, 255)) {
            metricsVisible = true
            rebuildChromeViews()
            lastGesture = "metrics shown"
        }.apply {
            layoutParams = FrameLayout.LayoutParams(dp(150f), dp(72f), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        })
        val params = baseParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        )
        try {
            windowManager.addView(root, params)
            topMetricsView = root
            root.post { publishInsetFromLayout(root, top = true) }
        } catch (_: Exception) {
            topMetricsView = null
            publishTopInset(0)
        }
    }

    /**
     * One readout in the top strip: a tinted icon beside the figure, with the unit written into
     * the label beneath rather than trailing the number.
     *
     * The figure itself is always white and the colour is carried entirely by the icon. Tinting
     * seven numbers seven different colours reads as seven warnings; the rider needs to scan the
     * row, and identical numerals with a coloured glyph to anchor each one scans far faster.
     */
    private fun metricPillCell(
        label: String,
        value: String,
        icon: Int,
        accent: Int,
        weight: Float,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight)
        setPadding(dp(14f), 0, dp(6f), 0)
        addView(ImageView(this@OverlayService).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(10f) }
        })
        addView(LinearLayout(this@OverlayService).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(textView(value, if (value == MachineLink.NO_READING) 15f else 31f, Color.WHITE, bold = true).apply {
                tag = "value"
                maxLines = 1
                setTextColor(if (value == MachineLink.NO_READING) Color.rgb(150, 165, 188) else Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
            addView(textView(label, 13f, Color.rgb(139, 152, 174), bold = false).apply {
                // Tagged for the same reason the figure above is: the fan cell's label changes with
                // what is known about the fan, and a refresh has to be able to find it.
                tag = "label"
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
        })
    }

    /**
     * The fan readout, and the reason it is built here rather than through [trackPill].
     *
     * Three things this cell does that no other metric does. It can be **absent** — a treadmill
     * with no fan must not carry a fan cell reading "Not measured" forever, which is a different
     * and worse statement than saying nothing. It changes its **label**, because the difference
     * between a reading and a request is the whole point and a rider cannot be expected to decode
     * it from a colour alone. And its value is a **word**, not a figure.
     *
     * Presence is decided every tick and applied with `GONE`, not by rebuilding the chrome.
     * `docs/PLAN.md` §3.9 requires a rebuild for anything that adds or removes a *window*; this
     * adds and removes a child inside one, which LinearLayout excludes from weight distribution
     * when it is `GONE`, so a fanless machine gets exactly the layout it had before this existed.
     * Rebuilding would have been actively wrong: the signal comes from the machine, and a chrome
     * rebuild driven by a machine answer that flickers is the flashing overlay `OverlayRebuildTest`
     * exists to prevent.
     */
    private fun addFanCell(metrics: LinearLayout) {
        val divider = metricDivider()
        val cell = metricPillCell("fan", MachineLink.NO_READING, R.drawable.ic_metric_fan, fanViolet, 1f)
        val value = cell.findViewWithTag<TextView>("value") ?: return
        val label = cell.findViewWithTag<TextView>("label") ?: return
        metrics.addView(divider)
        metrics.addView(cell)
        fanCell = FanCell(root = cell, divider = divider, value = value, label = label)
        applyFanReadout()
    }

    /**
     * Draw whatever is currently known about the fan.
     *
     * The three visible states are deliberately not interchangeable, and the styling is the same
     * argument [styleRailEntry] makes for the quick-pick columns: a value the machine confirmed and
     * a value Stride merely asked for must not look alike. Item 9 of the checklist on
     * [MachineLink.canCommand] is the rule — the UI distinguishes requested, confirmed and unknown,
     * and never shows a requested value styled as a measured one.
     *
     * - **Measured** is white at full size, exactly like every other reading in this strip, because
     *   that is what it is.
     * - **Requested** carries the accent colour instead of white and says so underneath. Tinting
     *   rather than dimming is on purpose: the rider asked for this and it is the most useful thing
     *   we have, it simply is not confirmed.
     * - **Unknown** is [MachineLink.NO_READING] in the muted style the rest of the strip uses for a
     *   metric nothing has answered for. Never "Off" — `FAN_OFF` is a state the fan can be in, and
     *   claiming it because nobody answered is the failure this whole readout exists to avoid.
     */
    private fun applyFanReadout() {
        val cell = fanCell ?: return
        val readout = MachineLink.fanReadout()
        val visible = readout != MachineLink.FanReadout.Absent
        val visibility = if (visible) View.VISIBLE else View.GONE
        cell.root.visibility = visibility
        cell.divider.visibility = visibility
        if (!visible) return

        val measured = readout as? MachineLink.FanReadout.Measured
        val requested = readout as? MachineLink.FanReadout.Requested
        val state = measured?.state ?: requested?.state
        val text = state?.let(GlassOsCommands::fanStateName) ?: MachineLink.NO_READING
        cell.value.text = text
        cell.value.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (state == null) 15f else 31f)
        cell.value.setTextColor(
            when {
                state == null -> Color.rgb(150, 165, 188)
                requested != null -> fanViolet
                else -> Color.WHITE
            },
        )
        cell.label.text = if (requested != null) "fan · requested" else "fan"
        // Spoken as one sentence. "High, requested" read out as two labels a swipe apart loses the
        // qualifier, which is the only part that matters.
        cell.root.contentDescription = when {
            state == null -> "Fan, not measured"
            requested != null -> "Fan $text, requested, not confirmed"
            else -> "Fan $text"
        }
    }


    private fun metricDivider(): View = View(this).apply {
        setBackgroundColor(Color.argb(70, 128, 148, 184))
        layoutParams = LinearLayout.LayoutParams(dp(1f), LinearLayout.LayoutParams.MATCH_PARENT).apply {
            topMargin = dp(10f)
            bottomMargin = dp(10f)
        }
    }

    /**
     * Format a preset for a pill.
     *
     * Not [roundToInt]: the direct path builds its ladder from the machine's own `MIN_KPH`/`MAX_KPH`
     * and `MIN_GRADE`/`MAX_GRADE`, which on plenty of treadmills step in halves. Rounding turned
     * 0.5 and 1.0 into two pills both reading "1" — two buttons, same label, different commands.
     * Whole numbers still render without a trailing ".0".
     */
    private fun formatPreset(value: Double): String = formatRailPreset(value)

    /**
     * Preset columns come from the machine when it has told us what it supports — GlassOS answers
     * from its published control list, the direct path from the machine's own limit registers.
     *
     * The fallback ladder is used only until that answer lands, and is intersected with whatever
     * limits we do know: offering a 12% incline on a machine that tops out at 10% is a button that
     * can only be refused, and on the direct path we usually know the real ceiling from the probe
     * before the preset read completes.
     */
    private fun addInclineRail() {
        val limits = MachineCoordinator.machineLimits
        val spacing = StrideSettings.inclineSpacing
        val floor = maxOf(
            MachineCoordinator.MIN_INCLINE,
            limits?.minInclinePercent ?: MachineCoordinator.MIN_INCLINE,
        )
        val ceiling = minOf(
            MachineCoordinator.MAX_INCLINE,
            limits?.maxInclinePercent ?: MachineCoordinator.MAX_INCLINE,
        )
        val presets = railEntries(
            published = MachineLink.inclinePresets,
            // The rider's spacing reaches the fallback too. Skipping it would leave the column at 1%
            // for as long as the machine has published nothing — which on GlassOS is every idle
            // console, and on the direct path is every moment before the probe lands — and then
            // re-space itself under their hand.
            ladder = if (limits != null) {
                MachinePresets.inclineLadder(
                    limits.minInclinePercent,
                    limits.maxInclinePercent,
                    spacing,
                )
            } else if (spacing == InclineSpacing.COARSE) {
                INCLINE_LADDER_COARSE
            } else {
                INCLINE_LADDER
            },
            floor = floor,
            ceiling = ceiling,
        )
        val binding = addRail(
            accent = amber,
            entries = presets,
            entrySuffix = "%",
            currentEntry = MachineLink.inclinePercent?.roundToInt()?.toString(),
            gravity = Gravity.START or Gravity.TOP,
            minimumAllowed = floor,
            maximumAllowed = ceiling,
            // Live whenever a command could travel at all. The console declining setpoints from
            // idle is a state a tap can fix, not a reason to grey the column out — see requestSetpoint.
            usable = { MachineLink.canCommand() },
            measured = { MachineLink.inclinePercent },
            pending = PendingSetpoint(tolerance = INCLINE_ARRIVED_TOLERANCE, graceMs = PENDING_GRACE_MS),
            onPick = { percent ->
                // Never starts a belt: tilting the deck is not a request for motion. See
                // requestSetpoint.
                requestSetpoint(mayStart = false) { done ->
                    MachineCoordinator.setInclinePercent(percent, done)
                }
                lastGesture = "incline -> $percent%"
            },
        )
        inclineRail = binding
        leftInclineView = binding?.scroll
    }

    /**
     * Which entries a rail should actually show.
     *
     * Three rules, in order, and the first two are the ones that were missing.
     *
     * A rail with no pills in it is never the right answer. The column is still a live control —
     * Stride can command speed and incline whether or not the console publishes buttons for them —
     * so an empty column is a toggle that opens onto nothing, which is precisely what the rider
     * reported: the corner button lights up, the rail window is created at full size, and there is
     * nothing inside it. A machine that publishes no presets gets the derived ladder instead.
     *
     * That case is not hypothetical or a decoding fault. GlassOS answers `GetControls` from the
     * *current workout*, so a console sitting idle returns a `ControlList` with no controls at all —
     * a well-formed, successful, empty answer. Treating it as the machine's final word left both
     * rails permanently blank on a console that was working perfectly.
     *
     * Both published controls and fallback ladders are intersected with the effective machine and
     * installation range. A published list with no usable values falls back to the honest ladder;
     * an invalid empty intersection offers no button that the coordinator would silently change.
     */
    private fun railEntries(
        published: List<Double>?,
        ladder: List<Double>,
        floor: Double?,
        ceiling: Double?,
    ): List<String> = railPresetEntries(published, ladder, floor, ceiling)

    /**
     * A setpoint the rider asked for before the machine would take one, held until it will.
     *
     * Cleared on every resolution — applied on RUNNING, dropped on IDLE — so a request can never
     * outlive the tap that made it and surprise a later workout.
     */
    private var pendingSetpoint: (() -> Unit)? = null

    /**
     * Send a setpoint, starting a workout first if that is the only thing in the way.
     *
     * The console refuses speed and incline from idle, and Stride used to draw the columns dead and
     * explain why on tap. That is honest and it is not what the rider meant: they tapped 5 because
     * they want the belt at 5, and being told to press a different button first is the app declining
     * to do the obvious thing. It was reported, reasonably, as the buttons not working.
     *
     * So a tap that cannot land now starts the workout and lands afterwards. This is a deliberate
     * motion path and it is treated as one: it is only reached from a rider's own tap on a specific
     * value, it goes through [WorkoutSession] exactly as the Start button does — so the same
     * handshake, the same watchdog and the same refusal reporting apply — and if the start is
     * refused the setpoint is dropped rather than replayed at whatever happens next.
     *
     * ## Why [mayStart] is not simply true
     *
     * Only a *speed* tap may start a belt. Asking for 5 mph on a stopped machine is a request for
     * motion and reads as one; asking for 4% incline is a request to tilt the deck, and starting the
     * belt because someone wanted the deck moved is surprise motion — the one thing the safety rules
     * here are written against. It is also what the machine's own keys do: a speed key starts a
     * NordicTrack, an incline key does not.
     *
     * So incline still says what it needs rather than taking a liberty, and the column stays live
     * either way so nothing looks broken.
     */
    private fun requestSetpoint(
        mayStart: Boolean,
        apply: (onDone: ((MachineCoordinator.Outcome) -> Unit)?) -> Unit,
    ) {
        apply { outcome ->
            if (outcome !is MachineCoordinator.Outcome.Rejected) return@apply
            mainHandler.post {
                if (!mayStart || WorkoutSession.state != WorkoutSession.State.IDLE) {
                    showMachineControlUnavailable()
                    return@post
                }
                // Re-sent rather than remembered as a value, so the retry goes through the same
                // clamp and the same ramp the first attempt did.
                pendingSetpoint = { apply(null) }
                WorkoutSession.start()
            }
        }
    }

    private fun addSpeedRail() {
        val limits = MachineCoordinator.machineLimits
        val floor = maxOf(
            MachineCoordinator.MIN_SPEED_MPH,
            limits?.minSpeedMph ?: MachineCoordinator.MIN_SPEED_MPH,
        )
        val ceiling = minOf(
            MachineCoordinator.MAX_SPEED_MPH,
            limits?.maxSpeedMph ?: MachineCoordinator.MAX_SPEED_MPH,
        )
        val presets = railEntries(
            published = MachineLink.speedPresets,
            ladder = limits?.let {
                MachinePresets.speedLadder(it.minSpeedMph, it.maxSpeedMph)
            } ?: SPEED_LADDER,
            floor = floor,
            ceiling = ceiling,
        )
        val binding = addRail(
            accent = cyan,
            entries = presets,
            entrySuffix = "",
            // A fallback setpoint may be useful in the metric strip, but a solid rail pill means
            // measured belt motion. Keep both the initial and live marks on raw ACTUAL_KPH.
            currentEntry = MachineLink.observedSpeedMph?.roundToInt()?.toString(),
            gravity = Gravity.END or Gravity.TOP,
            minimumAllowed = floor,
            maximumAllowed = ceiling,
            usable = { MachineLink.canCommand() },
            measured = { MachineLink.observedSpeedMph },
            pending = PendingSetpoint(tolerance = SPEED_ARRIVED_TOLERANCE, graceMs = PENDING_GRACE_MS),
            onPick = { mph ->
                requestSetpoint(mayStart = true) { done ->
                    MachineCoordinator.setSpeedMph(mph, done)
                }
                lastGesture = "speed -> $mph mph"
            },
        )
        speedRail = binding
        rightSpeedView = binding?.scroll
    }

    /**
     * Vertical bounds for a side rail: the gap between the top chrome and the bottom bar.
     *
     * Prefers the heights the top and bottom bars actually reported after layout, falling back to
     * the DP estimates only before the first measurement lands. The estimates alone were wrong —
     * the top chrome carries a notice line *below* the metrics pill that they did not account for,
     * so the rails were drawn over it.
     *
     * Deliberately no minimum height. The previous `coerceAtLeast(560dp)` guaranteed an overlap
     * rather than preventing one: whenever the real gap was smaller than the floor, the rail was
     * forced to extend under the bottom bar. A rail that has to scroll is fine; a rail that hides
     * the transport controls is not.
     */
    private fun railBounds(): Pair<Int, Int> {
        val screenHeight = resources.displayMetrics.heightPixels
        val measuredTop = hudTopPx
        val top = when {
            measuredTop > 0 -> measuredTop
            metricsVisible -> dp(HUD_TOP_ESTIMATE_DP)
            else -> dp(72f)
        }
        val bottom = if (hudBottomPx > 0) hudBottomPx else dp(HUD_BOTTOM_ESTIMATE_DP)
        val gap = dp(12f)
        val y = top + gap
        // The circular quick-pick toggles live in the same columns as the rails, just above the
        // bottom bar. Without reserving their footprint the last pill slides underneath one and
        // becomes unreadable and untappable at the same time.
        val corners = dp(CORNER_SIZE_DP + 18f + 12f)
        val height = (screenHeight - y - bottom - corners - gap).coerceAtLeast(dp(120f))
        return y to height
    }

    /** Re-place the rails once the top or bottom chrome reports its true height. */
    private fun repositionRails() {
        val (y, height) = railBounds()
        listOfNotNull(leftInclineView, rightSpeedView).forEach { rail ->
            val lp = rail.layoutParams as? WindowManager.LayoutParams ?: return@forEach
            if (lp.y == y && lp.height == height) return@forEach
            lp.y = y
            lp.height = height
            try {
                windowManager.updateViewLayout(rail, lp)
            } catch (_: Exception) {
                // The rail is already gone; the next rebuild will place it correctly.
            }
        }
    }

    /**
     * A quick-pick column: bare pills floating against the video, with no card behind them.
     *
     * The card that used to wrap these carried a title, the live reading and a LOCKED badge, all
     * of which the top strip already says once. Repeating them down the edge cost a broad opaque
     * slab over whatever the rider was watching, to tell them nothing new. Stock has no card here
     * for the same reason.
     */
    private fun addRail(
        accent: Int,
        entries: List<String>,
        entrySuffix: String,
        currentEntry: String?,
        gravity: Int,
        minimumAllowed: Double,
        maximumAllowed: Double,
        usable: () -> Boolean,
        measured: () -> Double?,
        pending: PendingSetpoint,
        onPick: (Double) -> Unit,
    ): RailBinding? {
        val (railTop, railHeight) = railBounds()
        var railSettling = false
        var ignoreClicksUntilMs = 0L
        val clearSettling = Runnable { railSettling = false }
        var activeView: View? = null
        // The digit a quick second tap would extend, and when it was tapped. Per rail, because
        // typing 6 on the speed column has nothing to do with the incline column.
        var lastPick: Double? = null
        var lastPickAt = 0L
        val buttons = LinkedHashMap<String, TextView>()
        val binding = RailBinding(
            accent = accent,
            buttons = buttons,
            scroll = ScrollView(this),
            usable = usable,
            measured = measured,
            pending = pending,
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            this.gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        entries.forEach { entry ->
            val active = currentEntry == entry
            val button = railEntryButton(
                label = "$entry$entrySuffix",
                accent = accent,
                mark = if (active) RailMark.MEASURED else RailMark.NONE,
                enabled = binding.enabled,
            ) {
                if (railSettling || SystemClock.uptimeMillis() < ignoreClicksUntilMs) return@railEntryButton
                // The pill's own label is the source of the value, so what the rider sees is
                // exactly what gets sent. Parsing can only fail if a preset is not a number, in
                // which case sending nothing is the right answer.
                val tapped = entry.toDoubleOrNull()
                if (tapped == null || tapped !in minimumAllowed..maximumAllowed || !usable()) {
                    showMachineControlUnavailable()
                    return@railEntryButton
                }
                val now = SystemClock.uptimeMillis()
                // A quick second tap types a tenth onto the first: 5 then 5 is 5.5, 6 then 4 is 6.4.
                val resolved = resolveRailTap(
                    previous = lastPick,
                    previousAtMs = lastPickAt,
                    tapped = tapped,
                    nowMs = now,
                    windowMs = COMPOSE_WINDOW_MS,
                    minimumAllowed = minimumAllowed,
                    maximumAllowed = maximumAllowed,
                )
                val value = resolved.value
                lastPick = resolved.nextPrevious
                lastPickAt = now
                onPick(value)
                // Mark the tap immediately. The belt will take seconds to get here and telemetry
                // will keep reporting the old figure throughout; without this the rider's own
                // choice is the one thing on screen that does not acknowledge them.
                binding.pending.request(
                    value = value,
                    label = formatRailPreset(value),
                    nowMs = now,
                    measured = measured(),
                )
                syncRailHighlights()
            }
            if (active) activeView = button
            buttons[entry] = button
            content.addView(button)
        }

        content.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        val rail = binding.scroll.apply {
            // Faded rather than guillotined: a pill sliced flat at the boundary reads as clipped
            // by the bar above or below it, instead of as a list with more in it.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(40f))
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isClickable = true
            setOnScrollChangeListener { _, _, _, _, _ ->
                railSettling = true
                mainHandler.removeCallbacks(clearSettling)
                mainHandler.postDelayed(clearSettling, 260L)
            }
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && railSettling) {
                    (view as ScrollView).fling(0)
                    railSettling = false
                    ignoreClicksUntilMs = SystemClock.uptimeMillis() + 300L
                    true
                } else {
                    false
                }
            }
            addView(content)
        }
        val params = baseParams(dp(RAIL_WIDTH_DP), railHeight, gravity)
        params.x = dp(30f)
        params.y = railTop
        binding.applied = currentEntry
        binding.isSettling = { railSettling }
        try {
            windowManager.addView(rail, params)
            // Report the edge this rail occupies, offset included, so Flutter can inset its grid
            // out from under it. Measured after layout rather than assumed from the constant,
            // because the rail is what is actually on screen and the constant is only the ask.
            rail.post {
                val occupied = params.x + (if (rail.width > 0) rail.width else dp(RAIL_WIDTH_DP))
                publishSideInset(left = (gravity and Gravity.START) == Gravity.START, value = occupied)
                activeView?.let { active ->
                    val target = (active.top - (rail.height - active.height) / 2).coerceAtLeast(0)
                    rail.scrollTo(0, target)
                }
            }
            return binding
        } catch (_: Exception) {
            return null
        }
    }

    /** How a rail pill is currently marked. The three states are deliberately not two. */
    private enum class RailMark {
        NONE,

        /** What the rider asked for, not yet reached. Outlined, never filled. */
        REQUESTED,

        /** What the machine reports. The only state drawn as a solid, confirmed value. */
        MEASURED,
    }

    /**
     * A live handle on one rail, so the highlight can follow the machine instead of freezing at the
     * value that happened to be true when the window was built.
     *
     * This matters beyond tidiness: the console's own physical buttons and any residual iFit
     * workout can move speed and incline without Stride asking. A rail that still marks the last
     * value *Stride* sent is telling the rider the belt is somewhere it is not, which is exactly the
     * kind of confident-but-wrong readout the safety-copy rule in MachineLink exists to prevent.
     */
    private class RailBinding(
        val accent: Int,
        val buttons: Map<String, TextView>,
        val scroll: ScrollView,
        /** Whether the machine will take a write for this control at this instant. */
        val usable: () -> Boolean,
        val measured: () -> Double?,
        val pending: PendingSetpoint,
    ) {
        var applied: String? = null
        var appliedRequest: String? = null
        var enabled: Boolean = usable()
        var appliedEnabled: Boolean? = null
        var isSettling: () -> Boolean = { false }
    }

    /**
     * Re-mark both rails from current telemetry. Text and background only — no view is added or
     * removed — so this is safe from the one-second tick, unlike a rebuild.
     */
    private fun syncRailHighlights() {
        val now = SystemClock.uptimeMillis()
        applyRailHighlight(inclineRail, now)
        applyRailHighlight(speedRail, now)
    }

    /**
     * Mark the pill nearest the machine's actual value, and separately the one the rider asked for.
     *
     * Nearest rather than exact-match: the console's own buttons move in half steps, so an exact
     * string comparison against integer presets leaves the whole column unmarked at 2.5 mph — the
     * rider gets a scale with no position on it precisely when they are looking for one. The top
     * strip stays the authoritative number; the rail is a picker showing which rung they are on.
     *
     * Both marks can be on screen at once, and that is the point: mid-ramp the column shows the
     * belt at 3 *and* the 5 the rider chose, in two visibly different styles. Collapsing them into
     * one mark would force a choice between ignoring the tap and claiming a speed the belt has not
     * reached.
     */
    private fun applyRailHighlight(rail: RailBinding?, nowMs: Long) {
        val binding = rail ?: return
        val current = binding.measured()

        val enabled = binding.usable()
        val enabledChanged = enabled != binding.appliedEnabled
        if (enabled != binding.enabled) {
            binding.enabled = enabled
            // A control that has just gone dead cannot still be promising a value.
            if (!enabled) binding.pending.clear()
        }

        binding.pending.observe(current, nowMs)
        val requested = binding.pending.label?.takeIf { binding.enabled && binding.buttons.containsKey(it) }

        val target = current?.let { value ->
            val rungs = binding.buttons.keys.mapNotNull { key -> key.toDoubleOrNull()?.let { key to it } }
            val lowest = rungs.minOfOrNull { it.second }
            val highest = rungs.maxOfOrNull { it.second }
            // Off the bottom of the scale is not the bottom rung. A stopped belt sits below the
            // lowest speed preset, and snapping it to "1" would light a pill claiming the machine
            // is walking when it is standing still. Nothing marked is the truthful answer there.
            val offScale = lowest == null || highest == null ||
                value < lowest - RAIL_MARK_TOLERANCE || value > highest + RAIL_MARK_TOLERANCE
            if (offScale) null else rungs.minByOrNull { abs(it.second - value) }?.first
        }
        // The measured mark wins when both land on the same rung: it is the stronger claim, and
        // outlining a value the machine has already reached would understate it.
        val request = requested?.takeIf { it != target }

        val changed = binding.applied != target || binding.appliedRequest != request
        val previousMarks = setOfNotNull(binding.applied, binding.appliedRequest)
        binding.applied = target
        binding.appliedRequest = request
        // An enable/disable flip repaints the whole column; a mark move repaints only the pills
        // whose state actually changed.
        val repaint = when {
            enabledChanged -> binding.buttons.keys
            changed -> previousMarks + setOfNotNull(target, request)
            else -> emptySet()
        }
        binding.appliedEnabled = enabled
        repaint.forEach { key ->
            val view = binding.buttons[key] ?: return@forEach
            val mark = when (key) {
                target -> RailMark.MEASURED
                request -> RailMark.REQUESTED
                else -> RailMark.NONE
            }
            styleRailEntry(view, binding.accent, mark, binding.enabled)
        }

        if (!changed) return
        // Follow the rider's own choice first: mid-ramp they are watching the value they picked,
        // not the one the belt has crawled to.
        val focus = (request ?: target)?.let { binding.buttons[it] }
        // Never yank the column out from under a rider mid-scroll; they are reaching for a value and
        // moving the list would make them miss it.
        if (focus != null && !binding.isSettling()) {
            binding.scroll.post {
                val to = (focus.top - (binding.scroll.height - focus.height) / 2).coerceAtLeast(0)
                binding.scroll.smoothScrollTo(0, to)
            }
        }
    }

    /**
     * One quick-pick pill. Muted by default and accented only when it is the value the machine
     * currently reports, so the column reads as a scale with the rider's position marked on it
     * rather than as sixteen competing buttons.
     */
    private fun railEntryButton(
        label: String,
        accent: Int,
        mark: RailMark,
        enabled: Boolean,
        onClick: () -> Unit,
    ): TextView =
        textView(label, 30f, Color.rgb(206, 214, 232), bold = true, gravity = Gravity.CENTER).apply {
            isFocusable = true
            contentDescription = label
            styleRailEntry(this, accent, mark, enabled)
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(66f))
            lp.topMargin = dp(11f)
            layoutParams = lp
            minimumHeight = dp(66f)
        }

    /**
     * The one place a rail pill's look is defined, so build and refresh cannot drift.
     *
     * A disabled pill is drawn flat and unlit and cannot be pressed into a command. It keeps its
     * click listener on purpose: the machine refusing writes is exactly the moment a rider needs
     * telling *why* the column stopped working, and a control that dies silently is the anti-pattern
     * this overlay is built to avoid. The tap explains, it does not actuate.
     */
    private fun styleRailEntry(view: TextView, accent: Int, mark: RailMark, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = true
        view.alpha = if (enabled) 1f else 0.42f
        if (!enabled) {
            view.setTextColor(Color.rgb(150, 161, 178))
            view.background = roundedRect(Color.argb(180, 16, 21, 34), 34f, Color.argb(90, 62, 76, 116))
            return
        }
        view.setTextColor(
            when (mark) {
                RailMark.MEASURED -> Color.rgb(5, 10, 18)
                RailMark.REQUESTED -> accent
                RailMark.NONE -> Color.rgb(206, 214, 232)
            },
        )
        view.background = rippleRounded(
            color = when (mark) {
                RailMark.MEASURED -> accent
                // Outlined, not filled: a requested value must never be styled as a measured one.
                RailMark.REQUESTED -> Color.argb(232, 18, 25, 46)
                RailMark.NONE -> Color.argb(224, 18, 25, 46)
            },
            radius = 34f,
            strokeColor = when (mark) {
                RailMark.MEASURED -> Color.WHITE
                RailMark.REQUESTED -> accent
                RailMark.NONE -> Color.argb(150, 62, 76, 116)
            },
        )
    }

    // ------------------------------------------------------------------ more menu

    /**
     * The occasional controls, one tap away instead of always on screen.
     *
     * A modal sheet rather than an expanding bar section: the sheet can be as tall as it needs to
     * be without moving the transport controls, and the transport controls staying exactly where
     * they were is the point. A rider reaching for pause must not find that opening a menu shifted
     * it.
     */
    private fun showMoreMenu() {
        if (moreMenuView != null) {
            dismissMoreMenu()
            return
        }
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(168, 2, 5, 11))
            isClickable = true
            setOnClickListener { dismissMoreMenu() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.rgb(9, 14, 24), 30f, Color.argb(150, 96, 118, 152))
            setPadding(dp(26f), dp(20f), dp(26f), dp(24f))
            // Swallows its own taps so a miss inside the sheet does not dismiss it.
            isClickable = true
            // Explicit width, not WRAP_CONTENT. A wrapping card measures its MATCH_PARENT rows
            // against a width it has not decided yet, and the sheet collapsed into a single column
            // with one fan pill and a three-line toggle. Sized to the widest row: five fan segments
            // plus the card's own padding.
            val lp = FrameLayout.LayoutParams(
                dp(MENU_WIDTH_DP),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            )
            lp.bottomMargin = (if (hudBottomPx > 0) hudBottomPx else dp(HUD_BOTTOM_ESTIMATE_DP)) + dp(16f)
            // Clear of the speed rail, so the sheet reads as sitting beside the column rather than
            // dropped on top of it.
            lp.marginEnd = dp(30f) + dp(RAIL_WIDTH_DP) + dp(18f)
            layoutParams = lp
        }

        card.addView(menuSectionLabel("Navigation", first = true))
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            addView(menuAction("‹  Back") {
                dismissMoreMenu()
                navigateOrExplain("Back") { it.goBack() }
            })
            addView(menuAction("⌂  Home") {
                dismissMoreMenu()
                goHomeFromService()
                lastGesture = "HOME ok"
            })
            addView(menuAction("▣  Recents") {
                dismissMoreMenu()
                navigateOrExplain("Recents") { it.goRecents() }
            })
        })

        card.addView(menuSectionLabel("Fan", first = false))
        card.addView(fanSegments())

        card.addView(menuSectionLabel("Media volume", first = false))
        card.addView(volumeCluster().apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(88f),
            )
        })

        card.addView(menuSectionLabel("Overlay", first = false))
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            addView(menuToggle("Metrics", metricsVisible) {
                metricsVisible = !metricsVisible
                dismissMoreMenu()
                rebuildChromeViews()
                lastGesture = if (metricsVisible) "metrics shown" else "metrics hidden"
            })
            addView(menuToggle("Track floor", trackFloorWanted()) {
                trackFloorChosen = !trackFloorWanted()
                dismissMoreMenu()
                rebuildChromeViews()
                lastGesture = if (trackFloorChosen == true) "track floor shown" else "track floor hidden"
            })
        })

        scrim.addView(card)
        val params = baseParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            Gravity.TOP or Gravity.START,
        )
        try {
            windowManager.addView(scrim, params)
            moreMenuView = scrim
        } catch (_: Exception) {
            moreMenuView = null
        }
    }

    private fun dismissMoreMenu() {
        moreMenuView?.let { safeRemove(it) }
        moreMenuView = null
        // The volume readout lived in the sheet. Leaving the reference set would let the ticker
        // keep writing into a view that is no longer attached to anything.
        volumeValueView = null
        fanSegmentViews.clear()
    }

    /** A section heading. More space above than below, so the label binds to what it introduces. */
    private fun menuSectionLabel(title: String, first: Boolean): TextView =
        textView(title, 15f, Color.rgb(150, 168, 196), bold = true).apply {
            letterSpacing = 0.06f
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = if (first) 0 else dp(26f)
            lp.bottomMargin = dp(10f)
            layoutParams = lp
        }

    /**
     * The fan, as a scale rather than a lock.
     *
     * This control used to read "Locked" because Stride had no fan implementation at all — the pill
     * was decoration describing a limitation. It now writes FanStateService, and Auto is offered
     * only when the machine says it can match fan speed to effort.
     */
    private fun fanSegments(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        val current = selectedFanSegment()
        val usable = MachineLink.canCommandFan()
        val states = listOf(
            GlassOsCommands.FAN_OFF,
            GlassOsCommands.FAN_LOW,
            GlassOsCommands.FAN_MEDIUM,
            GlassOsCommands.FAN_HIGH,
            GlassOsCommands.FAN_AUTO,
        )
        states.forEachIndexed { index, state ->
            val active = current == state
            val pill = textView(
                GlassOsCommands.fanStateName(state),
                19f,
                if (active) Color.rgb(28, 18, 4) else Color.rgb(206, 214, 232),
                bold = true,
                gravity = Gravity.CENTER,
            ).apply {
                isClickable = true
                isFocusable = true
                contentDescription = "Fan ${GlassOsCommands.fanStateName(state)}"
                styleFanSegment(this, active, usable)
                val lp = LinearLayout.LayoutParams(dp(108f), dp(72f))
                if (index > 0) lp.marginStart = dp(8f)
                layoutParams = lp
                minimumHeight = dp(72f)
                setOnClickListener {
                    if (!MachineLink.canCommandFan()) {
                        showMachineControlUnavailable()
                        return@setOnClickListener
                    }
                    StrideSettings.fanState = state
                    MachineCoordinator.setFan(state)
                    lastGesture = "fan -> ${GlassOsCommands.fanStateName(state)}"
                    refreshFanSegments()
                }
            }
            fanSegmentViews[state] = pill
            addView(pill)
        }
    }

    /**
     * Which fan segment to light, best evidence first.
     *
     * Uses the same evidence ordering as the top-strip readout: a pending request outranks telemetry
     * from before the tap, current telemetry outranks an accepted write, and either outranks the
     * rider's remembered preference. Keeping this shared prevents the picker and readout from
     * disagreeing during the poll between request and acknowledgement.
     *
     * The remembered preference stays as the last resort because this is a picker, not a readout:
     * with nothing lit it looks broken, and the remembered value is at least the one the next
     * `restoreFan` will send. The readout in the top strip is where "we do not know" is said
     * honestly, and it is deliberately not said twice in two different vocabularies.
     */
    private fun selectedFanSegment(): Int? =
        MachineLink.fanSelection() ?: StrideSettings.fanState

    private fun refreshFanSegments() {
        if (fanSegmentViews.isEmpty()) return
        val selected = selectedFanSegment()
        val usable = MachineLink.canCommandFan()
        fanSegmentViews.forEach { (state, view) ->
            styleFanSegment(view, active = state == selected, usable = usable)
        }
    }

    /**
     * The one place a fan segment's look is defined. Dimmed and inert when the console will not
     * take a fan write, for the same reason the rails are: an unusable control must look unusable.
     *
     * The active fill is the fan's own violet, not the amber it used to be. Amber is what this
     * overlay says incline with — the left corner toggle, the incline rail and the incline pill all
     * wear it — and a fan control lit in it was borrowing a colour that means something else about
     * the treadmill. The fan now says one thing in one colour, here and in the top strip.
     */
    private fun styleFanSegment(view: TextView, active: Boolean, usable: Boolean) {
        view.isEnabled = usable
        view.alpha = if (usable) 1f else 0.42f
        if (!usable) {
            view.setTextColor(Color.rgb(150, 161, 178))
            view.background = roundedRect(Color.argb(180, 16, 21, 34), 26f, Color.argb(90, 62, 76, 116))
            return
        }
        view.setTextColor(if (active) Color.rgb(14, 10, 26) else Color.rgb(206, 214, 232))
        view.background = rippleRounded(
            color = if (active) fanViolet else Color.argb(224, 18, 25, 46),
            radius = 26f,
            strokeColor = if (active) Color.WHITE else Color.argb(140, 62, 76, 116),
        )
    }

    private fun menuToggle(label: String, on: Boolean, onClick: () -> Unit): TextView =
        textView(
            if (on) "$label  on" else "$label  off",
            17f,
            if (on) Color.rgb(190, 232, 255) else Color.rgb(150, 165, 188),
            bold = true,
            gravity = Gravity.CENTER,
        ).apply {
            isClickable = true
            isFocusable = true
            contentDescription = if (on) "$label on" else "$label off"
            background = rippleRounded(
                color = if (on) Color.rgb(20, 38, 52) else Color.rgb(20, 24, 33),
                radius = 24f,
                strokeColor = if (on) Color.argb(190, 90, 170, 214) else Color.argb(120, 78, 92, 118),
            )
            setPadding(dp(20f), 0, dp(20f), 0)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(72f))
            lp.marginEnd = dp(10f)
            layoutParams = lp
            minimumHeight = dp(72f)
            setOnClickListener { onClick() }
        }

    private fun menuAction(label: String, onClick: () -> Unit): TextView =
        textView(label, 17f, Color.rgb(226, 233, 245), bold = true, gravity = Gravity.CENTER).apply {
            isClickable = true
            isFocusable = true
            contentDescription = label
            background = rippleRounded(Color.rgb(20, 24, 33), 24f, Color.argb(120, 78, 92, 118))
            setPadding(dp(20f), 0, dp(20f), 0)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(72f))
            lp.marginEnd = dp(10f)
            layoutParams = lp
            minimumHeight = dp(72f)
            setOnClickListener { onClick() }
        }

    private fun addBottomBar() {
        publishBottomInset(dp(HUD_BOTTOM_ESTIMATE_DP))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.argb(238, 4, 9, 18), 0f, Color.argb(110, 90, 112, 142))
            setPadding(
                dp(BAR_SIDE_PADDING_DP),
                dp(BAR_BOTTOM_PADDING_DP),
                dp(BAR_SIDE_PADDING_DP),
                dp(BAR_BOTTOM_PADDING_DP),
            )
            minimumHeight = dp(HUD_BOTTOM_ESTIMATE_DP)
            addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
                val laidOutHeight = bottom - top
                if (laidOutHeight > 0) publishBottomInset(laidOutHeight) else publishInsetFromLayout(view, top = false)
            }
        }
        // A frame rather than a row: the workout controls are centred against the whole bar, so
        // they sit under the rider's eye rather than off in one corner, and they stay put as the
        // transport changes width. The menu and the hide control ride the far edge independently,
        // which a single row could not do without the centre drifting whenever they resized.
        val row = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        row.addView(
            timerCluster(),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        // Three controls, and one of them is the workout. Back, Home and Recents moved into the
        // menu: they are reachable there and by the edge swipe, and keeping them on the bar meant
        // the belt controls shared a row with navigation for a machine that is mostly not being
        // navigated.
        // Back and Home ride the near edge. This console has no physical buttons at all, so these
        // are not conveniences -- they are the only way out of an app that has taken the screen.
        // They were briefly menu-only, which put the most-pressed control on the machine two taps
        // deep. Recents stays in the menu; it is the one a rider genuinely reaches for rarely.
        val navCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navCluster.addView(bottomNavButton("Back", "‹", width = dp(104f)) {
            navigateOrExplain("Back") { it.goBack() }
        })
        navCluster.addView(bottomNavButton("Home", "⌂", width = dp(104f)) {
            goHomeFromService()
            lastGesture = "HOME ok"
        })
        row.addView(
            navCluster,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )
        val edgeCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        edgeCluster.addView(bottomNavButton("Menu", "⋯", width = dp(104f)) { showMoreMenu() })
        edgeCluster.addView(bottomNavButton("Hide overlay", "⌄", width = dp(HIDE_BUTTON_WIDTH_DP)) { hideChrome() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })
        row.addView(
            edgeCluster,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ),
        )
        root.addView(row)
        // Bound to machineNoticeView so the 1s ticker can keep it honest. Built from a constant it
        // froze at "doesn't control" and printed that beside a full row of "Not measured", which
        // claims we are reading the machine at the exact moment we are not.
        root.addView(textView(MachineLink.metricsNotice, 14f, Color.rgb(238, 226, 202), bold = true, gravity = Gravity.CENTER).apply {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dp(8f)
            layoutParams = lp
            machineNoticeView = this
        })

        val params = baseParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        )
        try {
            windowManager.addView(root, params)
            bottomBarView = root
            root.post { publishInsetFromLayout(root, top = false) }
        } catch (_: Exception) {
            bottomBarView = null
            publishBottomInset(0)
        }
    }

    private fun bottomNavButton(label: String, icon: String, width: Int = 0, onClick: () -> Unit): View {
        val buttonWidth = if (width > 0) width
            else if (resources.displayMetrics.widthPixels < dp(1500f)) dp(86f) else dp(96f)
        return navSurfaceButton(
            label = label,
            icon = icon,
            subtitle = null,
            width = buttonWidth,
            height = dp(80f),
            compact = true,
            onClick = onClick,
        ).apply {
            val lp = LinearLayout.LayoutParams(buttonWidth, dp(80f))
            lp.marginEnd = dp(10f)
            layoutParams = lp
        }
    }

    private fun timerCluster(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundedRect(Color.rgb(10, 19, 32), 28f, Color.argb(120, 108, 132, 164))
        setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        // Sized to the words, not to the row. Stretched across the full bar the primary action
        // read as a banner rather than something to press, and a button that wide gives a rider no
        // target to aim at — every part of it is equally the middle of nowhere.
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(88f))
        lp.marginStart = dp(12f)
        lp.marginEnd = dp(12f)
        layoutParams = lp
        primaryTransportButton = textView("", 22f, Color.WHITE, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(dp(360f), dp(72f))
            minimumHeight = dp(72f)
        }
        addView(primaryTransportButton)
        endTransportButton = textView("", 19f, Color.WHITE, bold = true, gravity = Gravity.CENTER).apply {
            val endLp = LinearLayout.LayoutParams(dp(224f), dp(72f))
            endLp.marginStart = dp(12f)
            layoutParams = endLp
            minimumHeight = dp(72f)
        }
        addView(endTransportButton)
        // No separate state chip. The primary button already reads "Start" or "Pause", so a
        // "Running" label beside it spent bar width restating the button next to it.
    }

    /**
     * Volume, as a value with two steppers.
     *
     * No inner title: the sheet's section heading already says "Media volume", and repeating it
     * inside the control put the same two words on screen twice in a row. Styled like the other
     * rows rather than in its own blue, so the sheet reads as one surface instead of a stack of
     * competing widgets.
     */
    private fun volumeCluster(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundedRect(Color.rgb(20, 24, 33), 24f, Color.argb(120, 78, 92, 118))
        setPadding(dp(20f), dp(8f), dp(10f), dp(8f))
        volumeValueView = textView(volumeText(), 26f, Color.WHITE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        addView(volumeValueView)
        addView(controlButton("▼", enabled = true) { changeVolume(-1) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(72f), dp(72f))
        })
        addView(controlButton("▲", enabled = true) { changeVolume(1) }.apply {
            val plusLp = LinearLayout.LayoutParams(dp(72f), dp(72f))
            plusLp.marginStart = dp(8f)
            layoutParams = plusLp
        })
    }

    private fun smallPillButton(label: String, fill: Int, textColor: Int, onClick: () -> Unit): TextView =
        textView(label, 14f, textColor, bold = true, gravity = Gravity.CENTER).apply {
            isClickable = true
            isFocusable = true
            contentDescription = label
            background = rippleRounded(fill, 20f, Color.argb(120, 134, 158, 188))
            setPadding(dp(14f), dp(0f), dp(14f), dp(0f))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(72f))
            minimumHeight = dp(72f)
        }

    private fun navSurfaceButton(
        label: String,
        icon: String,
        subtitle: String?,
        width: Int,
        height: Int,
        compact: Boolean,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        minimumWidth = if (width > 0) width else dp(72f)
        minimumHeight = dp(72f)
        isClickable = true
        isFocusable = true
        contentDescription = label
        background = rippleRounded(
            color = Color.rgb(18, 25, 34),
            radius = 22f,
            strokeColor = Color.argb(125, 126, 148, 176),
        )
        elevation = dp(if (compact) 2f else 4f).toFloat()
        setPadding(dp(if (compact) 8f else 18f), dp(8f), dp(if (compact) 8f else 18f), dp(8f))
        layoutParams = LinearLayout.LayoutParams(width, height)
        addView(TextView(context).apply {
            text = icon
            setTextColor(Color.WHITE)
            textSize = if (compact) 26f else 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                if (compact) LinearLayout.LayoutParams.MATCH_PARENT else dp(44f),
                if (compact) dp(28f) else LinearLayout.LayoutParams.MATCH_PARENT,
            )
        })
        val labelBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (compact) Gravity.CENTER else Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                if (compact) LinearLayout.LayoutParams.MATCH_PARENT else 0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (compact) 0f else 1f,
            )
        }
        labelBlock.addView(TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = if (compact) 13f else 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = if (compact) Gravity.CENTER else Gravity.START
            includeFontPadding = false
        })
        if (subtitle != null) {
            labelBlock.addView(TextView(context).apply {
                text = subtitle
                setTextColor(Color.rgb(202, 216, 234))
                textSize = 14f
                includeFontPadding = false
                val subtitleLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                subtitleLp.topMargin = dp(4f)
                layoutParams = subtitleLp
            })
        }
        addView(labelBlock)
        setOnClickListener { onClick() }
    }

    private fun controlButton(label: String, enabled: Boolean, onClick: (() -> Unit)?): TextView =
        textView(label, 32f, if (enabled) Color.WHITE else Color.rgb(255, 222, 171), bold = true, gravity = Gravity.CENTER)
            .apply {
                minimumWidth = dp(72f)
                minimumHeight = dp(72f)
                isEnabled = true
                isClickable = onClick != null
                background = rippleRounded(
                    color = if (enabled) Color.rgb(26, 92, 197) else Color.rgb(66, 43, 18),
                    radius = 22f,
                    strokeColor = if (enabled) Color.argb(180, 164, 202, 255)
                    else Color.rgb(255, 178, 55),
                )
                if (onClick != null) setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(dp(72f), dp(72f))
            }

    private fun addHandle() {
        handleView?.let { safeRemove(it) }
        if (chromeVisible) {
            handleView = null
            return
        }
        val handle = textView("⌃", 28f, Color.WHITE, bold = true, gravity = Gravity.CENTER).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Show Stride overlay"
            background = rippleRounded(Color.argb(244, 8, 16, 28), 22f, Color.argb(190, 182, 207, 238))
            setOnClickListener { showChrome() }
            elevation = dp(16f).toFloat()
        }
        val params = baseParams(
            dp(HIDE_BUTTON_WIDTH_DP),
            dp(HANDLE_HEIGHT_DP),
            Gravity.BOTTOM or Gravity.END,
        )
        params.x = dp(BAR_SIDE_PADDING_DP)
        params.y = dp(HANDLE_BOTTOM_INSET_DP)
        try {
            windowManager.addView(handle, params)
            handleView = handle
        } catch (_: Exception) {
            handleView = null
        }
    }

    private fun updateHandle() {
        // The handle is the recovery affordance for a hidden overlay, so it only earns its place
        // when the chrome is actually hidden. While the bottom bar is up it carries its own "Hide
        // overlay" button, and a second control doing the same job sat centred on top of the
        // transport row — covering the End workout button and the safety notice behind it.
        if (chromeVisible) {
            handleView?.let { safeRemove(it) }
            handleView = null
            return
        }
        val handle = handleView ?: run {
            addHandle()
            return
        }
        handle.text = "⌃"
        handle.contentDescription = "Show Stride overlay"
        val lp = handle.layoutParams as? WindowManager.LayoutParams ?: return
        lp.y = dp(HANDLE_BOTTOM_INSET_DP)
        try {
            windowManager.updateViewLayout(handle, lp)
        } catch (_: Exception) {
            addHandle()
        }
    }

    private fun goHomeFromService() {
        // No accessibility needed: we are (or want to be) the home app.
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    /**
     * Raw screen X for a pointer index, safe on API 26-28.
     *
     * [MotionEvent.getRawX] with a pointer-index argument is API 29+. The console is API 26-28, where
     * calling it throws NoSuchMethodError and kills OverlayService outright. That is not a cosmetic
     * bug: on a machine with no physical Home or Back button the overlay is the only navigation, so
     * the crash strands the user in whatever app is foregrounded. Derive the raw coordinate from the
     * pointer-0 raw/local delta instead, which is exact because every pointer in one MotionEvent
     * shares the same window-to-screen offset.
     */
    private fun rawXCompat(event: MotionEvent, pointerIndex: Int): Float =
        if (pointerIndex == 0) event.rawX
        else event.getX(pointerIndex) + (event.rawX - event.getX(0))

    /** Raw screen Y for a pointer index, safe on API 26-28. See [rawXCompat]. */
    private fun rawYCompat(event: MotionEvent, pointerIndex: Int): Float =
        if (pointerIndex == 0) event.rawY
        else event.getY(pointerIndex) + (event.rawY - event.getY(0))

    /**
     * A thin, always-touchable strip at one edge.
     *
     * Gesture tracking is bound to a single pointer (the one that started the gesture). The cost is
     * real and is documented in plan section 3.3: any touch that lands in the strip is stolen from
     * the app underneath, because a non-system app cannot re-inject a swallowed touch without
     * INJECT_EVENTS.
     */
    private fun addEdgeStrip(gravity: Int) {
        val stripWidth = dp(EDGE_STRIP_WIDTH_DP)
        val screenHeight = resources.displayMetrics.heightPixels
        val stripHeight = (screenHeight * EDGE_STRIP_SPAN).toInt()

        val container = FrameLayout(this).apply {
            // Invisible by design: when chrome is hidden the bottom handle is the only visible affordance.
            setBackgroundColor(Color.TRANSPARENT)
        }

        val params = baseParams(stripWidth, stripHeight, gravity or Gravity.CENTER_VERTICAL)
        val fromStart = gravity == Gravity.START

        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var downX = 0f
        var downY = 0f
        var expanded = false

        fun restoreStrip(view: View) {
            if (!expanded) return
            params.width = stripWidth
            params.height = stripHeight
            params.gravity = gravity or Gravity.CENTER_VERTICAL
            expanded = false
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
                // Cleanup path: if we cannot shrink the window back, it would be stranded at full
                // screen and swallow every touch on a device with no Home button. Recreate the strip
                // from scratch so the display is always recoverable.
                recreateEdgeStrip(view, gravity)
            }
        }

        fun expandToFullScreen(view: View) {
            val savedWidth = params.width
            val savedHeight = params.height
            val savedGravity = params.gravity
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.height = WindowManager.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.TOP or Gravity.START
            try {
                windowManager.updateViewLayout(view, params)
                expanded = true
            } catch (_: Exception) {
                // Expansion failed: restore the strip geometry immediately so we never leave a
                // half-applied fullscreen layout behind.
                params.width = savedWidth
                params.height = savedHeight
                params.gravity = savedGravity
                expanded = false
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (_: Exception) {
                    recreateEdgeStrip(view, gravity)
                }
            }
        }

        fun evaluateGesture(rawX: Float, rawY: Float) {
            val dx = rawX - downX
            val dy = rawY - downY
            val threshold = dp(SWIPE_THRESHOLD_DP)
            val travelledInward = if (fromStart) dx > threshold else -dx > threshold
            val mostlyHorizontal = abs(dx) > abs(dy)

            if (travelledInward && mostlyHorizontal) {
                navGestureCount++
                lastGesture = "edge swipe from ${if (fromStart) "left" else "right"} " +
                    "(fg=${lastTouchForegroundPackage ?: "?"})"
                toggleNavPanel()
            } else {
                stolenTouchCount++
                lastGesture = "edge touch stolen from app (travel ${dx.toInt()}px < " +
                    "threshold ${threshold}px, fg=${lastTouchForegroundPackage ?: "?"})"
            }
        }

        container.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        // Already tracking a gesture; ignore a stray new primary down.
                        return@setOnTouchListener true
                    }
                    activePointerId = event.getPointerId(0)
                    downX = event.rawX
                    downY = event.rawY
                    edgeTouchCount++
                    lastTouchForegroundPackage = StrideAccessibilityService.foregroundPackage
                    if (RESIZE_ON_DOWN) expandToFullScreen(view)
                    true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Multi-touch: reject the extra pointer. The gesture stays bound to the first
                    // pointer so a second finger cannot corrupt the tracked start/end coordinates.
                    true
                }

                MotionEvent.ACTION_MOVE -> true

                MotionEvent.ACTION_POINTER_UP -> {
                    // If the pointer that started the gesture is the one lifting, we can no longer
                    // trust the remaining pointers - cancel the gesture as cleanup, do not complete.
                    val liftedId = event.getPointerId(event.actionIndex)
                    if (liftedId == activePointerId) {
                        cancelledGestureCount++
                        lastGesture = "edge gesture abandoned (active pointer lifted mid multi-touch)"
                        restoreStrip(view)
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val ours = activePointerId != MotionEvent.INVALID_POINTER_ID &&
                        event.findPointerIndex(activePointerId) != -1
                    if (ours) {
                        val idx = event.findPointerIndex(activePointerId)
                        evaluateGesture(rawXCompat(event, idx), rawYCompat(event, idx))
                    }
                    restoreStrip(view)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    // Cleanup only. A cancelled stream is NOT a completed gesture and must never open
                    // the nav panel.
                    cancelledGestureCount++
                    lastGesture = "edge gesture cancelled by system"
                    restoreStrip(view)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    true
                }

                else -> false
            }
        }

        try {
            windowManager.addView(container, params)
            edgeViews.add(container)
        } catch (_: Exception) {
            // Missing SYSTEM_ALERT_WINDOW etc. - fail soft, do not crash the service.
        }
    }

    /**
     * Remove a possibly-stranded edge view and rebuild a fresh strip in its place. This is the
     * last-resort recovery so a failed resize can never leave a fullscreen window intercepting every
     * touch on a console with no Home button.
     */
    private fun recreateEdgeStrip(old: View, gravity: Int) {
        safeRemove(old)
        edgeViews.remove(old)
        addEdgeStrip(gravity)
    }

    private fun toggleNavPanel() {
        if (!chromeVisible) {
            showChrome()
            lastGesture = "edge swipe restored overlay chrome"
        } else {
            lastGesture = "edge swipe: overlay chrome already visible"
        }
    }


}

/**
 * Format one quick-pick value for its pill.
 *
 * Not `roundToInt`: the direct path builds its ladder from the machine's own `MIN_KPH`/`MAX_KPH` and
 * `MIN_GRADE`/`MAX_GRADE`, which on plenty of treadmills step in halves. Rounding turned 0.5 and 1.0
 * into two pills both reading "1" — two buttons, same label, different commands. Whole numbers still
 * render without a trailing ".0".
 *
 * Top-level so it can be tested without a Service; [OverlayService] delegates to it.
 */
internal fun formatRailPreset(value: Double): String =
    if (value == kotlin.math.round(value) && kotlin.math.abs(value) < Int.MAX_VALUE) {
        value.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }

/**
 * Which entries a quick-pick rail should show, given what the machine published and what it can do.
 *
 * Three rules, in order, and the first two are the ones that were missing.
 *
 * A rail with no pills in it is never the right answer. The column is still a live control — Stride
 * commands speed and incline whether or not the console publishes buttons for them — so an empty
 * column is a toggle that opens onto nothing. That is exactly what was reported: the corner button
 * lights up, the rail window is created at its full 132×722, and there is nothing inside it.
 *
 * That case is neither hypothetical nor a decoding fault. GlassOS answers `GetControls` out of the
 * *current workout*, so a console sitting idle returns a well-formed, successful, **empty**
 * `ControlList`. Treating that as the machine's final word left both rails permanently blank on a
 * console that was working perfectly.
 *
 * Published controls and the fallback are both intersected with the effective range. If a published
 * list has no usable controls, the fallback still gives the rider an honest column. An invalid empty
 * intersection gives no buttons rather than labels that the coordinator would silently change.
 */
internal fun railPresetEntries(
    published: List<Double>?,
    ladder: List<Double>,
    floor: Double?,
    ceiling: Double?,
): List<String> {
    fun List<Double>.withinLimits(): List<Double> = mapNotNull { raw ->
        if (!raw.isFinite()) return@mapNotNull null
        val command = formatRailPreset(raw).toDoubleOrNull() ?: return@mapNotNull null
        command.takeIf { (floor == null || it >= floor) && (ceiling == null || it <= ceiling) }
    }
    val values = published
        ?.takeIf { it.isNotEmpty() }
        ?.withinLimits()
        ?.takeIf { it.isNotEmpty() }
        ?: ladder.withinLimits()
    return values.map(::formatRailPreset).distinct()
}

/**
 * How long a second tap has to land to be read as a second digit rather than a new choice.
 *
 * Long enough to type two pills that may be far apart on a scrolling column, short enough that a
 * rider who picks 6 and then changes their mind to 4 gets 4 rather than 6.4. This is the one number
 * here that is a judgement rather than a derivation.
 */
internal const val COMPOSE_WINDOW_MS = 1_000L

/**
 * The value a tap means, when a quick previous tap turns it into a second digit.
 *
 * Tapping 5 and then 5 again asks for 5.5; 6 then 4 asks for 6.4. The rails are whole numbers, so
 * without this the only way to reach a half step is the console's own buttons — and on a column of
 * big round pills, tapping twice is a far more natural way to say 6.4 than any spinner would be.
 *
 * Returns null when the tap is an ordinary pick, which is the common case and the safe default:
 *
 *  - nothing was tapped before, or not recently enough ([windowMs]);
 *  - the first tap was not a whole number, so there is no digit to extend — a machine that
 *    publishes 7.5 as a preset is choosing its own steps and should not have them re-typed;
 *  - the second tap is not a single digit, because "12" cannot be a tenths place.
 *  - the composed value falls outside [minimumAllowed]..[maximumAllowed], in which case the second
 *    tap remains an ordinary independent pick.
 *
 * The sign of the first value is kept and the magnitude grows, so on an incline column -2 then 5
 * reads as -2.5, which is how it would be typed and how it would be read back.
 *
 * Deliberately pure: this decides what a treadmill is asked to do, from two taps whose meaning
 * depends on a clock, and every branch of it should be checkable without a treadmill.
 */
internal fun composeSetpoint(
    previous: Double?,
    previousAtMs: Long,
    tapped: Double,
    nowMs: Long,
    windowMs: Long,
    minimumAllowed: Double,
    maximumAllowed: Double,
): Double? {
    val first = previous ?: return null
    if (nowMs - previousAtMs !in 0 until windowMs) return null
    if (first != kotlin.math.floor(first)) return null
    if (tapped != kotlin.math.floor(tapped) || tapped < 0.0 || tapped > 9.0) return null
    val magnitude = kotlin.math.abs(first) + tapped / 10.0
    // Rounded because 6 + 4/10 is not exactly 6.4 in binary, and the value becomes a label.
    val rounded = kotlin.math.round(magnitude * 10.0) / 10.0
    val composed = if (first < 0.0) -rounded else rounded
    return composed.takeIf { it in minimumAllowed..maximumAllowed }
}

internal data class ResolvedRailTap(
    val value: Double,
    val nextPrevious: Double?,
)

/**
 * Resolve a rail tap and the digit state carried into the next tap.
 *
 * A rejected composition is the second button as an independent pick, not a request for the first
 * value clipped to the range. It therefore becomes the next possible first digit.
 */
internal fun resolveRailTap(
    previous: Double?,
    previousAtMs: Long,
    tapped: Double,
    nowMs: Long,
    windowMs: Long,
    minimumAllowed: Double,
    maximumAllowed: Double,
): ResolvedRailTap {
    val composed = composeSetpoint(
        previous = previous,
        previousAtMs = previousAtMs,
        tapped = tapped,
        nowMs = nowMs,
        windowMs = windowMs,
        minimumAllowed = minimumAllowed,
        maximumAllowed = maximumAllowed,
    )
    return if (composed == null) {
        ResolvedRailTap(value = tapped, nextPrevious = tapped)
    } else {
        ResolvedRailTap(value = composed, nextPrevious = null)
    }
}
