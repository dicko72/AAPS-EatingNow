package app.aaps.ui.compose.eatingNow

import androidx.compose.runtime.Immutable
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.TT

/**
 * UI state for the Eating Now entry (opens the Eating Now window).
 *
 * The user sets an Eating Now temp target (optionally with an up-front prebolus). All values are held
 * in user units for display; the view model converts the target to mg/dL when it writes the batch.
 */
@Immutable
data class EatingNowUiState(
    val units: GlucoseUnit = GlucoseUnit.MGDL,
    // Target in user units.
    val target: Double = 0.0,
    // Duration in minutes.
    val durationMinutes: Int = 0,
    // ENW-IOB limit (units of insulin) and its upper bound (maxIobSMB).
    val enwIob: Double = 0.0,
    val maxIob: Double = 0.0,
    // Prebolus toggle and amount (units of insulin). The amount only applies when the toggle is on.
    val prebolusChecked: Boolean = false,
    val prebolus: Double = 0.0,
    val maxPrebolus: Double = 0.0,
    val bolusStep: Double = 0.1,
    // True when a temp target is already running: the entry then offers to cancel it and hides the
    // prebolus controls (there is nothing to prebolus for when cancelling).
    val hasActiveTT: Boolean = false,
    // Set while an Eating Now window runs: OK then updates that window instead of starting a new one.
    val running: RunningWindow? = null,
    val isLoading: Boolean = true
) {

    // An update can only make the window longer, and must leave it a few minutes to run.
    // Stop is the way to end a window.
    val minDurationMinutes: Int get() = running?.let { maxOf(it.lengthMinutes, it.runMinutes + MIN_MINUTES_LEFT) } ?: 0

    companion object {

        const val MIN_MINUTES_LEFT = 5
    }
}

/**
 * The Eating Now window that is running. An update keeps all of it the same
 * except the ENW-IOB limit and the window length.
 */
@Immutable
data class RunningWindow(
    val reason: TT.Reason,
    val targetMgdl: Double,
    // Window start (ms). The window length is counted from here.
    val startTime: Long,
    // Start of the running Eating Now target (ms). Usually the window start.
    val targetStart: Long,
    // Window length in minutes when the screen opened
    val lengthMinutes: Int,
    // Minutes the window has already run. The new length must stay above this.
    val runMinutes: Int,
    // Net insulin given in the window so far, and the limit when the screen opened
    val given: Double,
    val limit: Double,
    // Prebolus saved for this window (only shown for a prebolus window)
    val prebolus: Double
)
