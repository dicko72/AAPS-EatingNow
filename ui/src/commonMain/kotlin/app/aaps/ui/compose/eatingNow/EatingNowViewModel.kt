package app.aaps.ui.compose.eatingNow

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aaps.core.data.configuration.Constants
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.TT
import app.aaps.core.data.time.T
import app.aaps.core.data.ue.Sources
import app.aaps.core.data.ui.ConfirmationLine
import app.aaps.core.data.ui.ConfirmationRole
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.bolus.BatchAction
import app.aaps.core.interfaces.bolus.BatchExecutor
import app.aaps.core.interfaces.clientcontrol.ActionProgress
import app.aaps.core.interfaces.clientcontrol.isNotDeliveryError
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventShowDialog
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.interfaces.utils.HardLimits
import app.aaps.core.interfaces.utils.Round
import app.aaps.core.keys.BooleanNonKey
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.clientcontrol.failText
import app.aaps.core.ui.compose.formatMinutesAsDuration
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/**
 * ViewModel for the Eating Now entry. It writes an Eating Now temp target through the Client-Control
 * batch channel (same two-step prepare → confirm → commit as the other treatment dialogs). The prebolus
 * amount and ENW-IOB limit are NOT delivered here: they are saved as preferences on a successful commit,
 * and the Eating Now plugin reads the `_PB` temp target later to deliver the prebolus.
 */
// Registers itself: @ViewModelKey infers the key from the class. No graph entry, and deliberately
// unscoped so each screen gets its own.
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
@Stable
@Inject
class EatingNowViewModel(
    private val profileFunction: ProfileFunction,
    private val profileUtil: ProfileUtil,
    private val preferences: Preferences,
    private val activePlugin: ActivePlugin,
    private val persistenceLayer: PersistenceLayer,
    private val batchExecutor: BatchExecutor,
    private val hardLimits: HardLimits,
    val rh: TextResolver,
    val dateUtil: DateUtil,
    private val decimalFormatter: DecimalFormatter,
    private val tddCalculator: TddCalculator,
    private val config: Config,
    private val rxBus: RxBus,
    private val aapsLogger: AAPSLogger,
    // Unqualified: @ApplicationScope is a javax qualifier and cannot appear in commonMain. The graph
    // binds the same instance under both names.
    private val appScope: CoroutineScope
) : ViewModel() {

    private val _uiState = MutableStateFlow(EatingNowUiState())
    val uiState: StateFlow<EatingNowUiState> = _uiState.asStateFlow()

    sealed class SideEffect {

        /** The master prepared the batch and returned its merged confirmation [lines]; show them, then [commit] [id]. */
        data class ShowConfirmation(val id: Long, val lines: List<ConfirmationLine>) : SideEffect()

        /** A plain message to show in a dialog (e.g. the prebolus-over-limit warning). */
        data class ShowMessage(val message: String) : SideEffect()
    }

    private val _sideEffect = MutableSharedFlow<SideEffect>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val sideEffect: SharedFlow<SideEffect> = _sideEffect.asSharedFlow()

    init {
        viewModelScope.launch { loadInitial() }
    }

    private suspend fun loadInitial() {
        try {
            val units = profileUtil.units
            val profile = profileFunction.getProfile()
            val targetMgdl = profile?.getTargetMgdl() ?: 100.0
            val bolusStep = activePlugin.activePump.pumpDescription.bolusStep
            val now = dateUtil.now()
            val activeTT = persistenceLayer.getTemporaryTargetActiveAt(now)
            val running = runningWindow(activeTT, now)

            _uiState.update {
                EatingNowUiState(
                    units = units,
                    target = roundForDisplay(profileUtil.fromMgdlToUnits(running?.targetMgdl ?: targetMgdl, units), units),
                    durationMinutes = running?.lengthMinutes ?: preferences.get(IntKey.Eatingnow_enw_minutes),
                    enwIob = running?.limit ?: preferences.get(DoubleKey.Eatingnow_enw_maxiob),
                    maxIob = hardLimits.maxIobSMB(),
                    prebolusChecked = false,
                    prebolus = 0.0,
                    maxPrebolus = Constants.MAX_EN_PREBOLUS,
                    bolusStep = bolusStep,
                    hasActiveTT = activeTT != null,
                    running = running,
                    isLoading = false
                )
            }
        } catch (e: Exception) {
            aapsLogger.error(LTag.UI, "Failed to load Eating Now defaults", e)
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    /**
     * The running Eating Now window, from data a client has too: today's Eating Now targets, the net insulin
     * since the window start (the same sum the loop uses for ENW-IOB) and the saved limit and prebolus.
     * Targets that touch or overlap join into one window, as in the loop. Null when no Eating Now target runs.
     */
    private suspend fun runningWindow(activeTT: TT?, now: Long): RunningWindow? {
        if (activeTT == null || activeTT.reason !in listOf(TT.Reason.EATING_NOW, TT.Reason.EATING_NOW_PB)) return null
        var start = 0L
        var end = 0L
        for (tt in persistenceLayer.getENTemporaryTargetsFromTime(now - T.hours(WINDOW_LOOKBACK_HOURS).msecs(), true)) {
            if (tt.timestamp > now) break
            if (end == 0L || tt.timestamp > end) {
                start = tt.timestamp
                end = tt.timestamp + tt.duration
            } else end = maxOf(end, tt.timestamp + tt.duration)
        }
        if (end == 0L || now < start || now >= end) return null
        val given = tddCalculator.calculateIntervalNet(start, now, allowMissingData = true)?.totalAmount ?: 0.0
        return RunningWindow(
            reason = activeTT.reason,
            targetMgdl = activeTT.lowTarget,
            startTime = start,
            targetStart = activeTT.timestamp,
            lengthMinutes = ((end - start) / 60_000L).toInt(),
            runMinutes = ((now - start) / 60_000L).toInt(),
            given = given,
            limit = preferences.get(DoubleKey.Eatingnow_enw_maxiob),
            prebolus = if (activeTT.reason == TT.Reason.EATING_NOW_PB) preferences.get(DoubleKey.Eatingnow_enw_prebolus) else 0.0
        )
    }

    /** Round a target to what the user can actually see: 0.1 mmol/L, or 1 mg/dL. */
    private fun roundForDisplay(value: Double, units: GlucoseUnit): Double = when (units) {
        GlucoseUnit.MMOL -> (value * 10).roundToInt() / 10.0
        GlucoseUnit.MGDL -> value.roundToInt().toDouble()
    }

    fun updateTarget(target: Double) {
        _uiState.update { it.copy(target = target) }
    }

    fun updateDuration(minutes: Int) {
        _uiState.update { it.copy(durationMinutes = minutes.coerceIn(it.minDurationMinutes, Constants.MAX_ENTT_DURATION.toInt())) }
    }

    fun updateEnwIob(value: Double) {
        _uiState.update { it.copy(enwIob = value.coerceIn(0.0, it.maxIob)) }
    }

    fun updatePrebolusChecked(checked: Boolean) {
        _uiState.update {
            it.copy(
                prebolusChecked = checked,
                // Default the amount to the saved prebolus when ticking on; clear it when ticking off.
                prebolus = if (checked) preferences.get(DoubleKey.Eatingnow_enw_prebolus) else 0.0
            )
        }
    }

    fun updatePrebolus(value: Double) {
        _uiState.update { it.copy(prebolus = value.coerceIn(0.0, it.maxPrebolus)) }
    }

    @Volatile private var confirmedState: EatingNowUiState? = null

    /**
     * Tap-confirm → ask the master to PREPARE the temp-target batch (and return the merged confirmation lines).
     * A target or duration of 0 cancels the current temp target instead. The prebolus must not exceed the
     * ENW-IOB limit; if it does, nothing is prepared and a warning is shown.
     */
    fun prepareAndConfirm() {
        appScope.launch {
            val state = uiState.value
            confirmedState = state

            val roundedPrebolus = Round.roundTo(state.prebolus, 0.01)
            if (state.prebolusChecked && roundedPrebolus > state.enwIob) {
                _sideEffect.tryEmit(SideEffect.ShowMessage(rh.gs(CoreUiStrings.eatingnow_prebolus_exceeds_iob)))
                return@launch
            }

            val label = rh.gs(CoreUiStrings.eatingnow)
            val running = state.running
            if (running != null && !isCancelling(state)) {
                prepareUpdate(state, running, label)
                return@launch
            }
            val action = if (isCancelling(state)) {
                // Cancel the running temp target — a duration-0 action, as the TT dialog does.
                BatchAction.TempTarget(reason = TT.Reason.CUSTOM.text, lowMgdl = 0.0, highMgdl = 0.0, durationMinutes = 0, startOffsetMinutes = 0)
            } else {
                val reason = if (state.prebolusChecked) TT.Reason.EATING_NOW_PB else TT.Reason.EATING_NOW
                val mgdl = profileUtil.convertToMgdl(state.target, state.units)
                BatchAction.TempTarget(reason = reason.text, lowMgdl = mgdl, highMgdl = mgdl, durationMinutes = state.durationMinutes, startOffsetMinutes = 0)
            }

            when (val prepared = batchExecutor.prepare(listOf(action), Sources.TTDialog, label)) {
                is ActionProgress.Prepared -> _sideEffect.tryEmit(SideEffect.ShowConfirmation(prepared.id, prepared.lines + enwConfirmLines(state)))
                is ActionProgress.Rejected ->
                    if (!config.AAPSCLIENT || prepared.reason.isNotDeliveryError())
                        rxBus.send(EventShowDialog.Ok(title = label, message = prepared.detail ?: rh.gs(prepared.reason.failText())))

                else                       -> Unit
            }
        }
    }

    /**
     * Update the running window: the master ends the running Eating Now target now and adds a longer one from the
     * same start, with the same reason and target BG, ending at the window start + the new length. The history
     * shows both, and the window keeps its start, so the ENW-IOB count, vCOB and the prebolus stay as they are.
     * The confirmation shows the window as it was started, then only what changes; the master's own target
     * line is left out.
     */
    private suspend fun prepareUpdate(state: EatingNowUiState, running: RunningWindow, label: String) {
        // No update while the loop may still give the prebolus (the loop's own rule, read again now)
        if (running.reason == TT.Reason.EATING_NOW_PB) {
            val now = dateUtil.now()
            val given = tddCalculator.calculateIntervalNet(running.startTime, now, allowMissingData = true)?.totalAmount ?: 0.0
            if (given < running.prebolus && (now - running.startTime) < T.mins(PREBOLUS_MINUTES.toLong()).msecs()) {
                _sideEffect.tryEmit(SideEffect.ShowMessage(rh.gs(CoreUiStrings.eatingnow_wait_prebolus)))
                return
            }
        }
        val limitChanged = Round.roundTo(state.enwIob, 0.01) != Round.roundTo(running.limit, 0.01)
        val lengthChanged = state.durationMinutes != running.lengthMinutes
        if (!limitChanged && !lengthChanged) {
            _sideEffect.tryEmit(SideEffect.ShowMessage(rh.gs(CoreUiStrings.eatingnow_no_change)))
            return
        }
        // The length the master gets is counted from the running target's start
        val end = running.startTime + state.durationMinutes * 60_000L
        // Rounded up, so a length that did not change never ends before the running target
        val minutesFromTargetStart = ((end - running.targetStart + 59_999L) / 60_000L).toInt()
        val action = BatchAction.TempTarget(
            reason = running.reason.text,
            lowMgdl = running.targetMgdl,
            highMgdl = running.targetMgdl,
            durationMinutes = minutesFromTargetStart,
            startOffsetMinutes = 0,
            extendRunning = true
        )
        when (val prepared = batchExecutor.prepare(listOf(action), Sources.TTDialog, label)) {
            is ActionProgress.Prepared -> _sideEffect.tryEmit(SideEffect.ShowConfirmation(prepared.id, updateConfirmLines(state, running, limitChanged, lengthChanged)))
            is ActionProgress.Rejected ->
                if (!config.AAPSCLIENT || prepared.reason.isNotDeliveryError())
                    rxBus.send(EventShowDialog.Ok(title = label, message = prepared.detail ?: rh.gs(prepared.reason.failText())))

            else                       -> Unit
        }
    }

    /** The start confirmation of the running window, then an update section with only the changed values. */
    private fun updateConfirmLines(state: EatingNowUiState, running: RunningWindow, limitChanged: Boolean, lengthChanged: Boolean): List<ConfirmationLine> {
        val unitLabel = if (state.units == GlucoseUnit.MMOL) rh.gs(CoreUiStrings.mmol) else rh.gs(CoreUiStrings.mgdl)
        val target = decimalFormatter.to1Decimal(profileUtil.fromMgdlToUnits(running.targetMgdl, state.units))
        return buildList {
            add(ConfirmationLine(ConfirmationRole.HEADING, rh.gs(CoreUiStrings.eatingnow_window_heading)))
            add(ConfirmationLine(ConfirmationRole.TEMP_TARGET, rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.target_label), rh.gs(CoreUiStrings.value_with_unit, target, unitLabel))))
            add(ConfirmationLine(ConfirmationRole.NORMAL, rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.duration), formatMinutesAsDuration(running.lengthMinutes, rh))))
            add(ConfirmationLine(ConfirmationRole.NORMAL, ""))
            if (running.reason == TT.Reason.EATING_NOW_PB) {
                // The loop's own rule: the prebolus is done once the window has given that much, and it is
                // only given in the first PREBOLUS_MINUTES of the window.
                val amount = rh.gs(InterfacesStrings.format_insulin_units, running.prebolus)
                val prebolusText = when {
                    running.given >= running.prebolus         -> rh.gs(CoreUiStrings.eatingnow_prebolus_given, amount)
                    running.runMinutes >= PREBOLUS_MINUTES -> rh.gs(CoreUiStrings.eatingnow_prebolus_not_given, amount)
                    else                                       -> amount
                }
                add(ConfirmationLine(ConfirmationRole.BOLUS, rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.prebolus_label), prebolusText)))
            }
            add(
                ConfirmationLine(
                    ConfirmationRole.INFO,
                    rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.eatingnow_enw_iob), rh.gs(CoreUiStrings.eatingnow_enw_iob_value, running.given, running.limit))
                )
            )
            add(ConfirmationLine(ConfirmationRole.NORMAL, ""))
            add(ConfirmationLine(ConfirmationRole.HEADING, rh.gs(CoreUiStrings.eatingnow_window_update)))
            if (limitChanged)
                add(
                    ConfirmationLine(
                        ConfirmationRole.INFO,
                        rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.eatingnow_enw_iob), rh.gs(CoreUiStrings.eatingnow_change_units, running.limit, state.enwIob))
                    )
                )
            if (lengthChanged)
                add(
                    ConfirmationLine(
                        ConfirmationRole.NORMAL,
                        rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.eatingnow_window_label), rh.gs(CoreUiStrings.eatingnow_change_minutes, running.lengthMinutes, state.durationMinutes))
                    )
                )
        }
    }

    /**
     * Confirm the master's prepared batch. On a successful set (not a cancel) the Eating Now preferences are
     * saved, mirroring the old dialog: the prebolus (when ticked), the ENW-IOB limit, and the duration.
     * [onSuccess] runs on the main thread only after the commit actually applies, so the screen closes on a
     * real write, not when the dialog appears.
     */
    fun commit(id: Long, onSuccess: () -> Unit) {
        appScope.launch {
            val state = confirmedState ?: uiState.value
            val label = rh.gs(CoreUiStrings.eatingnow)
            when (val result = batchExecutor.commit(id, Sources.TTDialog, label)) {
                is ActionProgress.Applied  -> {
                    if (state.durationMinutes == 10) preferences.put(BooleanNonKey.ObjectivesTempTargetUsed, true)
                    // Save the preferences only on a real set, never on a cancel.
                    if (!isCancelling(state)) {
                        if (state.prebolusChecked) preferences.put(DoubleKey.Eatingnow_enw_prebolus, Round.roundTo(state.prebolus, 0.01))
                        preferences.put(DoubleKey.Eatingnow_enw_maxiob, state.enwIob)
                        preferences.put(IntKey.Eatingnow_enw_minutes, state.durationMinutes)
                    }
                    withContext(Dispatchers.Main) { onSuccess() }
                }

                is ActionProgress.Rejected ->
                    if (!config.AAPSCLIENT || result.reason.isNotDeliveryError())
                        rxBus.send(EventShowDialog.Ok(title = label, message = result.detail ?: rh.gs(result.reason.failText())))

                else                       -> Unit
            }
        }
    }

    /**
     * Stop the running temp target. Sets the duration to 0 (which [prepareAndConfirm] reads as a cancel) and
     * runs the same prepare → confirm flow, so the user still sees the master's confirmation.
     */
    fun requestCancel() {
        _uiState.update { it.copy(durationMinutes = 0) }
        prepareAndConfirm()
    }

    /**
     * Extra confirmation lines for the Eating Now window: a blank line, then the prebolus (when ticked), then the
     * ENW-IOB limit being set. Empty on a cancel, where there is nothing to prebolus for.
     */
    private fun enwConfirmLines(state: EatingNowUiState): List<ConfirmationLine> {
        if (isCancelling(state)) return emptyList()
        return buildList {
            add(ConfirmationLine(ConfirmationRole.NORMAL, ""))
            if (state.prebolusChecked)
                add(
                    ConfirmationLine(
                        ConfirmationRole.BOLUS,
                        rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.prebolus_label), rh.gs(InterfacesStrings.format_insulin_units, Round.roundTo(state.prebolus, 0.01)))
                    )
                )
            add(
                ConfirmationLine(
                    ConfirmationRole.INFO,
                    rh.gs(InterfacesStrings.confirmation_line, rh.gs(CoreUiStrings.eatingnow_enw_iob), rh.gs(InterfacesStrings.format_insulin_units, state.enwIob))
                )
            )
        }
    }

    /** A target or duration of 0 means "stop the current target" rather than "set an Eating Now target". */
    private fun isCancelling(state: EatingNowUiState): Boolean = state.target == 0.0 || state.durationMinutes == 0

    private companion object {

        // The loop gives the prebolus only in the first minutes of the window (`DetermineBasalEN.isPrebolusing`)
        const val PREBOLUS_MINUTES = 10

        // How far back to look for the Eating Now targets that make up the running window
        const val WINDOW_LOOKBACK_HOURS = 12L
    }
}
