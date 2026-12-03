// Modified for Eating Now
package app.aaps.plugins.aps.EN

import android.Manifest
import android.os.Build
import androidx.collection.LongSparseArray
import androidx.collection.forEach
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Palette
import app.aaps.core.data.aps.SMBDefaults
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.TT
import app.aaps.core.data.model.getPassedDurationToTimeInMinutes
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.aps.APS
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatus
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.ENConfig
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.bgQualityCheck.BgQualityCheck
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.constraints.Constraint
import app.aaps.core.interfaces.constraints.ConstraintsChecker
import app.aaps.core.interfaces.constraints.PluginConstraints
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.db.ProcessedTbrEbData
import app.aaps.core.interfaces.insulin.ConcentrationHelper
import app.aaps.core.interfaces.iob.GlucoseStatusProvider
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.plugin.PermissionGroup
import app.aaps.core.interfaces.plugin.PluginBaseWithPreferences
import app.aaps.core.interfaces.plugin.PluginDescription
import app.aaps.core.interfaces.profile.EffectiveProfile
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.profiling.Profiler
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventAPSCalculationFinished
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.HardLimits
import app.aaps.core.interfaces.utils.MidnightTime
import app.aaps.core.interfaces.utils.Round
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.TextRef.Companion.withArgs
import app.aaps.core.objects.constraints.ConstraintObject
import app.aaps.core.objects.extensions.convertedToAbsolute
import app.aaps.core.objects.extensions.plannedRemainingMinutes
import app.aaps.core.objects.extensions.target
import app.aaps.core.objects.profile.ProfileSealed
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.icons.IcEatingNow
import app.aaps.core.ui.compose.icons.IcPluginOpenAPS
import app.aaps.core.ui.compose.preference.PreferenceSubScreenDef
import app.aaps.core.data.time.SystemTimeZone
import app.aaps.plugins.aps.ApsStrings
import app.aaps.plugins.aps.R
import app.aaps.plugins.aps.events.EventOpenAPSUpdateGui
import app.aaps.plugins.aps.events.EventResetOpenAPSGui
import app.aaps.plugins.aps.openAPS.TddStatus
import app.aaps.plugins.aps.openAPSSMB.GlucoseStatusCalculatorSMB
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

// Modified for Eating Now
@SingleIn(AppScope::class)
@Inject
open class ENPlugin(
    aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val constraintsChecker: ConstraintsChecker,
    override val rh: TextResolver,
    private val profileFunction: ProfileFunction,
    private val profileUtil: ProfileUtil,
    private val config: Config,
    private val activePlugin: ActivePlugin,
    private val iobCobCalculator: IobCobCalculator,
    private val hardLimits: HardLimits,
    preferences: Preferences,
    protected val dateUtil: DateUtil,
    private val processedTbrEbData: ProcessedTbrEbData,
    private val persistenceLayer: PersistenceLayer,
    private val glucoseStatusProvider: GlucoseStatusProvider,
    private val tddCalculator: TddCalculator,
    private val bgQualityCheck: BgQualityCheck,
    private val uiInteraction: UiInteraction,
    notificationManager: NotificationManager,
    private val determineBasalEN: DetermineBasalEN,
    private val profiler: Profiler,
    private val glucoseStatusCalculatorSMB: GlucoseStatusCalculatorSMB,
    private val ch: ConcentrationHelper, // Modified for Eating Now: 4.0 insulin-concentration conversion
    private val phoneStepCounter: PhoneStepCounter,
    private val apsResultProvider: () -> APSResult
) : PluginBaseWithPreferences(
    PluginDescription()
        .mainType(PluginType.APS)
        .composeContent { plugin ->
            app.aaps.plugins.aps.compose.OpenAPSComposeContent(
                apsPlugin = plugin as APS,
                rxBus = rxBus,
                rh = rh,
                dateUtil = dateUtil
            )
        }
        .icon(IcPluginOpenAPS)
        .pluginName(ApsStrings.eatingnow_plugin)
        .preferencesVisibleInSimpleMode(false)
        .showInList { config.APS || config.AAPSCLIENT }   // AAPSCLIENT: visible so a client follows the master's APS and can edit EN settings
        .description(ApsStrings.eatingnow_plugin_description)
        .setDefault(),
    ownPreferences = emptyList(),
    aapsLogger, rh, preferences, notificationManager
), APS, PluginConstraints {

    override suspend fun onStart() {
        super.onStart()
        var count = 0
        val apsResults = persistenceLayer.getApsResults(dateUtil.now() - T.days(1).msecs(), dateUtil.now())
        apsResults.forEach {
            val glucose = it.glucoseStatus?.glucose ?: return@forEach
            val variableSens = it.variableSens ?: return@forEach
            val timestamp = it.date
            val key = timestamp - timestamp % T.mins(30).msecs() + glucose.toLong()
            if (variableSens > 0) dynIsfCache.put(key, variableSens)
            count++
        }
        aapsLogger.debug(LTag.APS, "Loaded $count variable sensitivity values from database")
    }

    override suspend fun onStop() {
        phoneStepCounter.stop()
        super.onStop()
    }

    // The step counter needs "physical activity" from Android 10. Asked only when step counting is on.
    override fun requiredPermissions(): List<PermissionGroup> =
        // Not on a client: the setting syncs from the master, but the steps are counted on the master phone only.
        if (!config.AAPSCLIENT && preferences.get(BooleanKey.EatingNow_PhoneSteps) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listOf(
            PermissionGroup(
                permissions = listOf(Manifest.permission.ACTIVITY_RECOGNITION),
                rationaleTitle = ApsStrings.eatingnow_permission_steps_title,
                rationaleDescription = ApsStrings.eatingnow_permission_steps_description,
            )
        ) else emptyList()

    // last values
    override var lastAPSRun: Long = 0
    override val algorithm = APSResult.Algorithm.SMB
    override var lastAPSResult: APSResult? = null
    override fun usingDynamicIsf(): Boolean = preferences.get(BooleanKey.ApsUseDynamicSensitivity)
    override fun offersDynamicSensitivity(): Boolean = true

    override fun getIsfMgdl(profile: Profile, caller: String): Double? {
        val start = dateUtil.now()
        val multiplier = (profile as ProfileSealed.EPS).value.originalPercentage / 100.0
        val sensitivity = runBlocking { calculateVariableIsf(start, multiplier) }
        if (sensitivity.second == null)
            notificationManager.post(
                NotificationId.DYN_ISF_FALLBACK,
                ApsStrings.fallback_to_isf_no_tdd.withArgs(sensitivity.first),
                level = NotificationLevel.INFO,
                date = start,
                validTo = dateUtil.now() + T.mins(1).msecs()
            )
        else
            notificationManager.dismiss(NotificationId.DYN_ISF_FALLBACK)
        profiler.log(LTag.APS, "getIsfMgdl() multiplier=${multiplier} reason=${sensitivity.first} sensitivity=${sensitivity.second} caller=$caller", start)
        return sensitivity.second
    }

    // Modified for Eating Now: 4.0 dropped getAverageIsfMgdl from the APS interface; kept as a plain helper
    fun getAverageIsfMgdl(timestamp: Long, caller: String): Double? {
        var count = 0
        var sum = 0.0
        val start = timestamp - T.hours(24).msecs()
        dynIsfCache.forEach { key, value ->
            if (key in start..timestamp) {
                count++
                sum += value
            }
        }
        val sensitivity = if (count == 0) null else sum / count
        aapsLogger.debug(LTag.APS, "getAverageIsfMgdl() $sensitivity from $count values ${dateUtil.dateAndTimeAndSecondsString(timestamp)} $caller")
        return sensitivity
    }

    // Modified for Eating Now: 4.0 PluginBase dropped specialEnableCondition/specialShowInListCondition
    // (temp-basal-capability gating is handled by the APS framework now, as in OpenAPSSMBPlugin).

    private val dynIsfCache = LongSparseArray<Double>()

    // Modified for Eating Now: 4.0 — suspend (was @Synchronized), DB + TDD calls are suspend now
    private suspend fun calculateVariableIsf(timestamp: Long, multiplier: Double): Pair<String, Double?> {
        if (!preferences.get(BooleanKey.ApsUseDynamicSensitivity)) return Pair("OFF", null)

        val result = persistenceLayer.getApsResultCloseTo(timestamp)
        if (result?.variableSens != null && result.variableSens != 0.0) {
            //aapsLogger.debug("calculateVariableIsf $caller DB  ${dateUtil.dateAndTimeAndSecondsString(timestamp)} ${result.variableSens}")
            return Pair("DB", result.variableSens)
        }

        val glucose = glucoseStatusProvider.glucoseStatusData?.glucose ?: return Pair("GLUC", null)
        // Round down to 30 min and use it as a key for caching
        // Add BG to key as it affects calculation
        val key = timestamp - timestamp % T.mins(30).msecs() + glucose.toLong()
        val cached = dynIsfCache[key]
        if (cached != null && timestamp < dateUtil.now()) {
            //aapsLogger.debug("calculateVariableIsf $caller HIT ${dateUtil.dateAndTimeAndSecondsString(timestamp)} $cached")
            return Pair("HIT", cached)
        }

        val dynIsfResult = calculateRawDynIsf(multiplier)
        if (!dynIsfResult.tddPartsCalculated()) return Pair("TDD miss", null)
        // no cached result found, let's calculate the value
        val variableSensitivity = dynIsfResult.variableSensitivity ?: return Pair("CALC miss", null) // Modified for Eating Now: nullable in 4.0
        dynIsfCache.put(key, variableSensitivity)
        if (dynIsfCache.size() > 1000) dynIsfCache.clear()
        return Pair("CALC", variableSensitivity)
    }

    internal class DynIsfResult {

        var tdd1D: Double? = null
        var tdd7D: Double? = null
        var tddLast24H: Double? = null
        var tddLast4H: Double? = null
        var tddLast8to4H: Double? = null
        var tdd: Double? = null
        var variableSensitivity: Double? = null
        var insulinDivisor: Int = 0

        var tddLast24HCarbs = 0.0
        var tdd7DDataCarbs = 0.0
        var tdd7DAllDaysHaveCarbs = false

        fun tddPartsCalculated() = tdd1D != null && tdd7D != null && tddLast24H != null && tddLast4H != null && tddLast8to4H != null

        fun log() =
            "DynIsfResult: tdd1D=$tdd1D tdd7D=$tdd7D tddLast24H=$tddLast24H tddLast4H=$tddLast4H tddLast8to4H=$tddLast8to4H tdd=$tdd variableSensitivity=$variableSensitivity insulinDivisor=$insulinDivisor tdd7DDataCarbs=$tdd7DDataCarbs tdd7DAllDaysHaveCarbs=$tdd7DAllDaysHaveCarbs"
    }

    private suspend fun calculateRawDynIsf(multiplier: Double): DynIsfResult {
        val dynIsfResult = DynIsfResult()
        // DynamicISF specific
        // without these values DynISF doesn't work properly
        // Current implementation is fallback to SMB if TDD history is not available. Thus calculated here
        val glucoseStatus = glucoseStatusProvider.glucoseStatusData as GlucoseStatusSMB?
        dynIsfResult.tdd1D = tddCalculator.averageTDD(tddCalculator.calculate(1, allowMissingDays = false))?.data?.totalAmount
        tddCalculator.averageTDD(tddCalculator.calculate(7, allowMissingDays = false))?.let {
            dynIsfResult.tdd7D = it.data.totalAmount
            dynIsfResult.tdd7DDataCarbs = it.data.carbs
            dynIsfResult.tdd7DAllDaysHaveCarbs = it.allDaysHaveCarbs
        }
        tddCalculator.calculateDaily(-24, 0)?.also {
            dynIsfResult.tddLast24H = it.totalAmount
            dynIsfResult.tddLast24HCarbs = it.carbs
        }
        dynIsfResult.tddLast4H = tddCalculator.calculateDaily(-4, 0)?.totalAmount
        dynIsfResult.tddLast8to4H = tddCalculator.calculateDaily(-8, -4)?.totalAmount

        // Modified for Eating Now: 4.0 moved insulin peak to profile.iCfg (ActivePlugin.activeInsulin removed)
        val peak = (profileFunction.getProfile() as? ProfileSealed.EPS)?.value?.iCfg?.peak ?: 75
        dynIsfResult.insulinDivisor = when {
            peak > 65 -> 55 // rapid peak: 75
            peak > 50 -> 65 // ultra rapid peak: 55
            else      -> 75 // lyumjev peak: 45
        }


        if (dynIsfResult.tddPartsCalculated() && glucoseStatus != null) {
            val tddStatus = TddStatus(dynIsfResult.tdd1D!!, dynIsfResult.tdd7D!!, dynIsfResult.tddLast24H!!, dynIsfResult.tddLast4H!!, dynIsfResult.tddLast8to4H!!)
            val tddWeightedFromLast8H = ((1.4 * tddStatus.tddLast4H) + (0.6 * tddStatus.tddLast8to4H)) * 3
            dynIsfResult.tdd = ((tddWeightedFromLast8H * 0.33) + (tddStatus.tdd7D * 0.34) + (tddStatus.tdd1D * 0.33)) * preferences.get(IntKey.ApsDynIsfAdjustmentFactor) / 100.0 * multiplier
            dynIsfResult.variableSensitivity = Round.roundTo(1800 / (dynIsfResult.tdd!! * (ln((glucoseStatus.glucose / dynIsfResult.insulinDivisor) + 1))), 0.1)
            aapsLogger.debug(LTag.APS, "multiplier=$multiplier dynIsfResult=${dynIsfResult.log()} glucoseStatus=${glucoseStatus.glucose} insulinDivisor=${dynIsfResult.insulinDivisor}")
        }
        return dynIsfResult
    }

    override suspend fun invoke(initiator: String, tempBasalFallback: Boolean) {
        aapsLogger.debug(LTag.APS, "invoke from $initiator tempBasalFallback: $tempBasalFallback")
        lastAPSResult = null
        val glucoseStatus = glucoseStatusProvider.glucoseStatusData
        val profile = profileFunction.getProfile()
        val pump = activePlugin.activePump
        if (profile == null) {
            rxBus.send(EventResetOpenAPSGui(rh.gs(CoreUiStrings.no_profile_set)))
            aapsLogger.debug(LTag.APS, rh.gs(CoreUiStrings.no_profile_set))
            return
        }
        if (!isEnabled()) {
            rxBus.send(EventResetOpenAPSGui(rh.gs(ApsStrings.openapsma_disabled)))
            aapsLogger.debug(LTag.APS, rh.gs(ApsStrings.openapsma_disabled))
            return
        }
        if (glucoseStatus == null) {
            rxBus.send(EventResetOpenAPSGui(rh.gs(ApsStrings.openapsma_no_glucose_data)))
            aapsLogger.debug(LTag.APS, rh.gs(ApsStrings.openapsma_no_glucose_data))
            return
        }

        val inputConstraints = ConstraintObject(0.0, aapsLogger) // fake. only for collecting all results

        // Modified for Eating Now: 4.0 hard-limit API (iCfg.dia, diaRange/icRange/LIMIT_ISF, InterfacesStrings)
        if (!hardLimits.checkHardLimits(profile.iCfg.dia, InterfacesStrings.profile_dia, hardLimits.diaRange())) return
        if (!hardLimits.checkHardLimits(
                profile.getIcTimeFromMidnight(MidnightTime.secondsFromMidnight(SystemTimeZone.current())),
                InterfacesStrings.profile_carbs_ratio_value,
                hardLimits.icRange()
            )
        ) return
        if (!hardLimits.checkHardLimits(profile.getIsfMgdl("OpenAPSSMBPlugin"), InterfacesStrings.profile_sensitivity_value, HardLimits.LIMIT_ISF)) return
        if (!hardLimits.checkHardLimits(profile.getMaxDailyBasal(), CoreUiStrings.profile_max_daily_basal_value, 0.02, hardLimits.maxBasal())) return
        if (!hardLimits.checkHardLimits(ch.fromPump(pump.baseBasalRate), CoreUiStrings.current_basal_value, 0.01, hardLimits.maxBasal())) return

        // End of check, start gathering data

        val dynIsfMode =
            preferences.get(BooleanKey.ApsUseDynamicSensitivity) && hardLimits.checkHardLimits(
                preferences.get(IntKey.ApsDynIsfAdjustmentFactor).toDouble(),
                ApsStrings.dyn_isf_adjust_title,
                IntKey.ApsDynIsfAdjustmentFactor.min.toDouble(),
                IntKey.ApsDynIsfAdjustmentFactor.max.toDouble()
            )
        val smbEnabled = preferences.get(BooleanKey.ApsUseSmb)
        // val advancedFiltering = if (ENActive) true else constraintsChecker.isAdvancedFilteringEnabled().also { inputConstraints.copyReasons(it) }.value()

        val now = dateUtil.now()
        val tb = processedTbrEbData.getTempBasalIncludingConvertedExtended(now)
        val currentTemp = CurrentTemp(
            duration = tb?.plannedRemainingMinutes ?: 0,
            rate = tb?.convertedToAbsolute(now, profile) ?: 0.0,
            minutesrunning = tb?.getPassedDurationToTimeInMinutes(now)
        )
        var minBg = hardLimits.verifyHardLimits(Round.roundTo(profile.getTargetLowMgdl(), 0.1), InterfacesStrings.profile_low_target, HardLimits.LIMIT_MIN_BG)
        var maxBg = hardLimits.verifyHardLimits(Round.roundTo(profile.getTargetHighMgdl(), 0.1), InterfacesStrings.profile_high_target, HardLimits.LIMIT_MAX_BG)
        var targetBg = hardLimits.verifyHardLimits(profile.getTargetMgdl(), CoreUiStrings.temp_target_value, HardLimits.LIMIT_TARGET_BG)
        var isTempTarget = false
        persistenceLayer.getTemporaryTargetActiveAt(dateUtil.now())?.let { tempTarget ->
            isTempTarget = true
            minBg = hardLimits.verifyHardLimits(tempTarget.lowTarget, CoreUiStrings.temp_target_low_target, HardLimits.LIMIT_TEMP_MIN_BG)
            maxBg = hardLimits.verifyHardLimits(tempTarget.highTarget, CoreUiStrings.temp_target_high_target, HardLimits.LIMIT_TEMP_MAX_BG)
            targetBg = hardLimits.verifyHardLimits(tempTarget.target(), CoreUiStrings.temp_target_value, HardLimits.LIMIT_TEMP_TARGET_BG)
        }

        var autosensResult = AutosensResult()
        // var variableSensitivity = 0.0
        // var tdd = 0.0
        // var insulinDivisor = 0
        val dynIsfResult = calculateRawDynIsf((profile as ProfileSealed.EPS).value.originalPercentage / 100.0)
        if (dynIsfMode && !dynIsfResult.tddPartsCalculated()) {
            notificationManager.post(
                NotificationId.SMB_FALLBACK,
                ApsStrings.fallback_smb_no_tdd,
                level = NotificationLevel.INFO,
                validTo = dateUtil.now() + T.mins(1).msecs()
            )
            inputConstraints.copyReasons(
                ConstraintObject(false, aapsLogger).also {
                    it.set(false, rh.gs(ApsStrings.fallback_smb_no_tdd), this)
                }
            )
            inputConstraints.copyReasons(
                ConstraintObject(false, aapsLogger).apply {
                    set(true, "tdd1D=${dynIsfResult.tdd1D} tdd7D=${dynIsfResult.tdd7D} tddLast4H=${dynIsfResult.tddLast4H} tddLast8to4H=${dynIsfResult.tddLast8to4H} tddLast24H=${dynIsfResult.tddLast24H}", this)
                }
            )
        }
        if (dynIsfMode && dynIsfResult.tddPartsCalculated()) {
            notificationManager.dismiss(NotificationId.SMB_FALLBACK)
            // Compare insulin consumption of last 24h with last 7 days average
            val tddRatio = if (preferences.get(BooleanKey.ApsDynIsfAdjustSensitivity)) dynIsfResult.tddLast24H!! / dynIsfResult.tdd7D!! else 1.0
            // Because consumed carbs affects total amount of insulin compensate final ratio by consumed carbs ratio
            // take only 60% (expecting 40% basal). We cannot use bolus/total because of SMBs
            val carbsRatio = if (
                preferences.get(BooleanKey.ApsDynIsfAdjustSensitivity) &&
                dynIsfResult.tddLast24HCarbs != 0.0 &&
                dynIsfResult.tdd7DDataCarbs != 0.0 &&
                dynIsfResult.tdd7DAllDaysHaveCarbs
            ) ((dynIsfResult.tddLast24HCarbs / dynIsfResult.tdd7DDataCarbs - 1.0) * 0.6) + 1.0 else 1.0
            autosensResult = AutosensResult(
                ratio = tddRatio / carbsRatio,
                ratioFromTdd = tddRatio,
                ratioFromCarbs = carbsRatio
            )
        } else {
            if (constraintsChecker.isAutosensModeEnabled().value()) {
                val autosensData = iobCobCalculator.getLastAutosensDataWithWaitForCalculationFinish("OpenAPSPlugin")
                if (autosensData == null) {
                    rxBus.send(EventResetOpenAPSGui(rh.gs(ApsStrings.openaps_no_as_data)))
                    return
                }
                autosensResult = autosensData.autosensResult
            } else autosensResult.sensResult = "autosens disabled"
        }

        @Suppress("KotlinConstantConditions")
        val iobArray = iobCobCalculator.calculateIobArrayForSMB(autosensResult, SMBDefaults.exercise_mode, SMBDefaults.half_basal_exercise_target, isTempTarget)
        val mealData = iobCobCalculator.getMealDataWithWaitingForCalculationFinish()

        // Eating Now Variables

        // Define the initial start time variables
        val startHour = preferences.get(IntKey.Eatingnow_timestart)
        val endHour = preferences.get(IntKey.Eatingnow_timeend)

        val midnightToday = MidnightTime.before(now, SystemTimeZone.current())
        val oneHourMs = 3_600_000L
        val oneDayMs = 86_400_000L

        val startMs = midnightToday + (startHour * oneHourMs)
        val endMs = midnightToday + (endHour * oneHourMs)

        val (EatingNowTimeStart, EatingNowTimeEnd) = when {
            endHour > startHour -> startMs to endMs             // Normal same-day window
            now < endMs -> (startMs - oneDayMs) to endMs        // Crosses midnight, currently early morning
            else -> startMs to (endMs + oneDayMs)               // Crosses midnight, currently evening/daytime
        }
        val ENTimeOK = now >= EatingNowTimeStart && now < EatingNowTimeEnd
        val AutoStartEN = preferences.get(BooleanKey.EatingNow_AutoStart)

        // Phone steps, counted from the most recent EN start time and shown in the reason all day.
        // -1 = on, but the counter cannot run (no permission or no step sensor). null = step counting is off.
        // Outside the EN hours the start time above can be later today, so step back one day.
        val lastStartTime = if (EatingNowTimeStart > now) EatingNowTimeStart - oneDayMs else EatingNowTimeStart
        val stepsLimit = preferences.get(IntKey.Eatingnow_steps_start)
        var stepsLimitTime: Long? = null   // when the steps passed the limit in this EN period
        val stepsSinceStart: Int? = if (preferences.get(BooleanKey.EatingNow_PhoneSteps)) {
            // The setting can be turned on from a client, also on a phone without permission or step sensor.
            // A step counter error must never stop the loop: show "Steps: n/a" and do not start EN by steps.
            try {
                phoneStepCounter.start()
                phoneStepCounter.flush(now)
                if (!phoneStepCounter.isRunning) -1
                else {
                    if (stepsLimit > 0 && ENTimeOK) stepsLimitTime = phoneStepCounter.timeStepsReached(lastStartTime, now, stepsLimit)
                    phoneStepCounter.stepsSince(lastStartTime, now)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                aapsLogger.error(LTag.APS, "PhoneStepCounter failed", e)
                stepsLimitTime = null
                -1
            }
        } else {
            phoneStepCounter.stop()
            null
        }

        // Eating Now Treatments to trigger ENW and Start EN
        val todaysENTargets = persistenceLayer.getENTemporaryTargetsFromTime(EatingNowTimeStart, true)

        // COB Trigger
        val ignoreCOB = preferences.get(BooleanKey.EatingNow_IgnoreCOB)
        val ENWCOBTrigger = preferences.get(DoubleKey.Eatingnow_enw_triggercob)
        val todaysCarbs = if (ENWCOBTrigger > 0.0 && !ignoreCOB) {
            persistenceLayer.getCarbsFromTime(EatingNowTimeStart, true)
                .filter { it.amount >= ENWCOBTrigger && it.duration == 0L }
        } else {
            emptyList()
        }



        // Filter immediately without storing the intermediate list
        val ENWBolusTrigger = max(Round.roundTo(preferences.get(DoubleKey.Eatingnow_enw_triggerbolus), 0.01), 0.0)
        val todaysTriggerBoluses = if (ENWBolusTrigger > 0.0) {
            persistenceLayer.getBolusesFromTime(EatingNowTimeStart, true)
                .filter { it.amount >= ENWBolusTrigger && it.type == BS.Type.NORMAL }
        } else {
            emptyList() // Instantly return nothing if the trigger is disabled
        }

        // Variables based on todays ENW TTs
        val mealCount = todaysENTargets.size
        // Steps start EN like Autostart, but only once the user is up: the steps since the start time passed the limit
        val stepsStartedEN = stepsLimitTime != null
        val ENStarted = todaysENTargets.isNotEmpty() || (todaysCarbs.isNotEmpty() && !ignoreCOB) || todaysTriggerBoluses.isNotEmpty() || (ENTimeOK && AutoStartEN) || stepsStartedEN

        // What started EN first, for the reason text, e.g. "steps 04:32"
        val ENStartCause = listOfNotNull(
            if (ENTimeOK && AutoStartEN) EatingNowTimeStart to "autostart" else null,
            todaysENTargets.minOfOrNull { it.timestamp }?.let { it to "ENW" },
            todaysCarbs.minOfOrNull { it.timestamp }?.let { it to "carbs" },
            todaysTriggerBoluses.minOfOrNull { it.timestamp }?.let { it to "bolus" },
            stepsLimitTime?.let { it to "steps" }
        ).minByOrNull { it.first }?.let { (time, cause) ->
            if (cause == "autostart") "> ${dateUtil.timeString(time)}" else "$cause ${dateUtil.timeString(time)}"
        }

        // Directly extract the timestamps rather than the events, avoiding list concatenations
        val lastENTT = todaysENTargets.maxByOrNull { it.timestamp }
        val lastENTTTime = todaysENTargets.maxOfOrNull { it.timestamp }

        // Temp ENWTT is when TT is at target
        val activeTT = persistenceLayer.getTemporaryTargetActiveAt(now)
        val manualENTT = isTempTarget &&
            targetBg == profile.getTargetMgdl() &&
            activeTT?.reason !in listOf(TT.Reason.EATING_NOW, TT.Reason.EATING_NOW_PB)
        val manualENTTDuration = activeTT?.duration?.div(60_000L.toInt()) ?: 0
        val manualENTTtimestamp = activeTT?.timestamp ?: 0L

        val ENWDurationMs = preferences.get(IntKey.Eatingnow_enw_minutes) * 60_000L

        // Gather all valid trigger windows as pairs of (startTime, endTime)
        val allTriggerWindows = mutableListOf<Pair<Long, Long>>()
        if (!ignoreCOB) todaysCarbs.forEach { allTriggerWindows.add(it.timestamp to (it.timestamp + ENWDurationMs)) }
        todaysTriggerBoluses.forEach { allTriggerWindows.add(it.timestamp to (it.timestamp + ENWDurationMs)) }
        todaysENTargets.forEach { allTriggerWindows.add(it.timestamp to (it.timestamp + it.duration)) }

        // Sort chronologically to build continuous overlapping windows
        val sortedWindows = allTriggerWindows.filter { it.first <= now }.sortedBy { it.first }

        var calculatedStartTime: Long? = null
        var calculatedEndTime: Long? = null

        for (window in sortedWindows) {
            val start = window.first
            val end = window.second
            if (calculatedEndTime == null || start > calculatedEndTime) {
                // No overlap detected, start a brand new window block
                calculatedStartTime = start
                calculatedEndTime = end
            } else {
                // Overlap detected! Keep the original start time, extend the end time if needed
                calculatedEndTime = max(calculatedEndTime, end)
            }
        }

        val ENWStartTime = when {
            manualENTT -> manualENTTtimestamp
            else -> calculatedStartTime
        }

        val ENWEndTime = when {
            manualENTT -> manualENTTtimestamp + (manualENTTDuration * 60_000L)
            else -> calculatedEndTime
        }

        // Are any ENW TTs in that list CURRENTLY active
        val activeENTT = todaysENTargets.find {
            val start = it.timestamp
            val end = start + (it.duration)
            now >= start && now < end // true if 'now' falls inside the target's time window
        }
        // a high temp target = TT active AND its target is above profile target
        val isHighTempTarget = isTempTarget && targetBg > profile.getTargetMgdl()

        val ENWStarted = ENWStartTime != null && ENWEndTime != null && now >= ENWStartTime && now < ENWEndTime // check to see if TT or COB would mean the ENW is started

        // Other ENW variables
        val ENWActive = when {
            manualENTT -> TT.Reason.EATING_NOW
            ENWStarted -> activeENTT?.reason ?: TT.Reason.EATING_NOW
            else -> null
        }

        val ENWfirstMeal = (mealCount == 1 && activeENTT != null) // is this the firstmeal?
        val ENActive = ENTimeOK && ENStarted && (!isHighTempTarget || ENWActive != null || manualENTT) // is EN activated?
        val advancedFiltering = if (ENWActive != null) true else constraintsChecker.isAdvancedFilteringEnabled().also { inputConstraints.copyReasons(it) }.value()

        // Calculate the amount of time ENW has been running
        val ENWRunTime = if (ENWStartTime != null && now >= ENWStartTime) {
            // If ENWEndTime exists, don't let the calculation go past it!
            val calcEndTime = if (ENWEndTime != null) now.coerceAtMost(ENWEndTime) else now
            ((calcEndTime - ENWStartTime) / 60_000L).toInt()
        } else 0

            // Calculate vars using the prefs or manualENTT
        val ENWNetIOBMax = if (manualENTT) manualENTTDuration/10.0 else preferences.get(DoubleKey.Eatingnow_enw_maxiob)
        val ENWDuration = if (manualENTT) manualENTTDuration.toInt() else preferences.get(IntKey.Eatingnow_enw_minutes)

        // Calculate Net IOB (Using the start time of the most recent target)
        val isENWIOBActive = ENWStartTime != null && ENWEndTime != null && now < ENWEndTime + T.hours(3).msecs()
        val ENWNetIOB = if (isENWIOBActive) tddCalculator.calculateIntervalNet(ENWStartTime, now, allowMissingData = true)?.totalAmount ?: 0.0  else 0.0
        val ENWNetIOBRemaining = if (isENWIOBActive) max(ENWNetIOBMax - ENWNetIOB, 0.0) else 0.0
        // Bolus insulin given in the window, counted from the treatments. Only the prebolus test uses this:
        // a low temp must not make a given prebolus look unfinished. The ENW-IOB limit stays on net insulin.
        val ENWBolus = if (isENWIOBActive)
            persistenceLayer.getBolusesFromTime(ENWStartTime, true)
                .filter { it.type != BS.Type.PRIMING }
                .sumOf { it.amount }
        else 0.0

        // The ENW meal absorbed so far, in mg/dL, worked out the way oref1 absorbs COB: each 5 min step
        // absorbs the deviation (BG change that insulin does not explain), but never less than the
        // minimum carb impact, so the meal also runs out when BG stays flat.
        var ENWAbsorbed = 0.0
        val enwStart = ENWStartTime
        if (ENWStarted && enwStart != null) {
            val minCarbImpact = preferences.get(DoubleKey.ApsSmbMin5MinCarbsImpact)   // mg/dL per 5 min
            val counted = mutableSetOf<Long>()
            var t = enwStart
            while (t <= now) {
                val ad = iobCobCalculator.ads.getAutosensDataAtTime(t)
                if (ad != null && ad.time >= enwStart && counted.add(ad.time))
                    ENWAbsorbed += max(ad.deviation, minCarbImpact)
                t += T.mins(5).msecs()
            }
        }

        val normalTargetBG = profile.getTargetMgdl() // profile target bg at this time

        // First meal since the EN start time: an ENW, meal carbs or a meal bolus. null = nothing eaten yet (fasting).
        // A meal bolus is a NORMAL bolus the pump delivered; a record-only bolus has no pump type.
        // With the bolus trigger at 0 every such bolus counts, so fasting ends too early rather than too late.
        val mealBoluses = persistenceLayer.getBolusesFromTime(EatingNowTimeStart, true).filter {
            it.type == BS.Type.NORMAL && it.amount >= ENWBolusTrigger && it.ids.pumpType != null && it.ids.pumpType != PumpType.USER
        }
        // Carbs taken while BG was below target are rescue carbs, not a meal
        val mealCarbs = if (todaysCarbs.isEmpty()) emptyList() else {
            val bgSinceStart = persistenceLayer.getBgReadingsDataFromTimeToTime(EatingNowTimeStart - T.mins(15).msecs(), now, ascending = true)
            todaysCarbs.filter { carbs ->
                val bgAtCarbs = bgSinceStart.lastOrNull { it.timestamp <= carbs.timestamp }?.value
                bgAtCarbs == null || bgAtCarbs >= normalTargetBG
            }
        }
        val ENFirstMeal = listOfNotNull(
            todaysENTargets.minOfOrNull { it.timestamp }?.let { it to "ENW" },
            if (manualENTT) manualENTTtimestamp to "ENW" else null,
            mealCarbs.minOfOrNull { it.timestamp }?.let { it to "carbs" },
            mealBoluses.minOfOrNull { it.timestamp }?.let { it to "bolus" }
        ).filter { it.first <= now }.minByOrNull { it.first }?.let { (time, cause) -> "$cause ${dateUtil.timeString(time)}" }

        // Calculate how long BG has been high, for resistance assistance
        // highBGthreshold is a glucose delta stored in mg/dl (see DoubleKey.glucoseDelta).
        val highThresholdMgdl = preferences.get(DoubleKey.highBGthreshold) + normalTargetBG
        val recentBg = persistenceLayer.getBgReadingsDataFromTimeToTime(now - T.hours(6).msecs(), now, ascending = false)
        var highSinceTime = now
        var belowSince: Long? = null
        for (gv in recentBg) {                                   // newest→oldest
            if (gv.value > highThresholdMgdl) {
                highSinceTime = gv.timestamp
                belowSince = null
            } else {
                if (belowSince == null) belowSince = gv.timestamp
                if (belowSince!! - gv.timestamp >= T.mins(15).msecs()) break   // >15min continuous sub-threshold = real recovery
            }
        }
        val minutesHigh = ((now - highSinceTime) / 60_000L).toInt()

        // Count the falling 5-minute steps in the last 30 minutes, for Hold basal.
        // Takes the reading nearest to every 5 minutes back from the newest one.
        // null = the newest reading is old or a reading is missing; then Hold basal is not used.
        val fallingSteps30m: Int? = run {
            val newest = recentBg.firstOrNull() ?: return@run null
            if (now - newest.timestamp > T.mins(10).msecs()) return@run null
            val points = (0..6).map { step ->
                val at = newest.timestamp - T.mins(5L * step).msecs()
                recentBg.filter { abs(it.timestamp - at) <= T.secs(150).msecs() }
                    .minByOrNull { abs(it.timestamp - at) } ?: return@run null
            }
            points.zipWithNext().count { (newer, older) -> newer.value < older.value }
        }

        // Past insulin activity summit — same computation the Overview activity line plots.
        // Telemetry for the signed peak timeline (−y) and waveLive calibration; NOT used for dosing yet.
        var pastPeakTime = now
        var pastPeakActivity = 0.0
        val pastPeakRangeMins = profile.iCfg.peak * 3 / 2
        var t = now - T.mins(pastPeakRangeMins.toLong()).msecs()
        while (t <= now) {
            val p = profileFunction.getProfile(t)
            if (p != null) {
                val act = iobCobCalculator.calculateFromTreatmentsAndTemps(t, p).activity
                if (act >= pastPeakActivity) { pastPeakActivity = act; pastPeakTime = t }
            }
            t += T.mins(5).msecs()
        }
        val pastPeakAgoMins = ((now - pastPeakTime) / 60_000L).toInt()

        // using ISF scaling?
        val useISFscaler = preferences.get(BooleanKey.EatingNow_UseISFscaler)
        if (useISFscaler) preferences.put(BooleanKey.ApsUseDynamicSensitivity,false) // disable DynISF if using ISF scaler

        // EN profile scaling within ENW
        val profileCarbRatio = profile.getIc()
        val profileIsf = profileUtil.convertToMgdlDetect(profile.getIsfMgdl("ENPlugin"))

        val enwProfileScalePct = preferences.get(IntKey.enwProfileScalePct)/100.0
        val scaleMultiplier = if (ENWActive != null) {
            enwProfileScalePct // use prefs 125 1.25
        } else {
            1.0 // Standard 100% profile 1.0
        }
        val scaledCarbRatio = Round.roundTo(profileCarbRatio / scaleMultiplier, 0.01)
        val scaledIsf = Round.roundTo(profileIsf / scaleMultiplier, 0.1)

        @Suppress("KotlinConstantConditions")
        val oapsProfile = OapsProfile(
            dia = 0.0, // not used
            min_5m_carbimpact = 0.0, // not used
            max_iob = constraintsChecker.getMaxIOBAllowed().also { inputConstraints.copyReasons(it) }.value(),
            max_daily_basal = profile.getMaxDailyBasal(),
            max_basal = constraintsChecker.getMaxBasalAllowed(profile).also { inputConstraints.copyReasons(it) }.value(),
            min_bg = minBg,
            max_bg = maxBg,
            target_bg = targetBg,
            carb_ratio = scaledCarbRatio,
            // sens = profile.getIsfMgdl("ENPlugin"),
            // OVERRIDE: Safety firewall to catch if the Profile leaked mmol/L (e.g. 8.0) instead of mg/dL
            sens = scaledIsf,
            autosens_adjust_targets = false, // not used
            max_daily_safety_multiplier = preferences.get(DoubleKey.ApsMaxDailyMultiplier),
            current_basal_safety_multiplier = preferences.get(DoubleKey.ApsMaxCurrentBasalMultiplier),
            lgsThreshold = profileUtil.convertToMgdlDetect(preferences.get(UnitDoubleKey.ApsLgsThreshold)).toInt(),
            high_temptarget_raises_sensitivity = true,
            low_temptarget_lowers_sensitivity = false,
            sensitivity_raises_target = preferences.get(BooleanKey.ApsSensitivityRaisesTarget),
            resistance_lowers_target = preferences.get(BooleanKey.ApsResistanceLowersTarget),
            adv_target_adjustments = SMBDefaults.adv_target_adjustments,
            exercise_mode = SMBDefaults.exercise_mode,
            half_basal_exercise_target = SMBDefaults.half_basal_exercise_target,
            maxCOB = SMBDefaults.maxCOB,
            skip_neutral_temps = pump.setNeutralTempAtFullHour(),
            remainingCarbsCap = SMBDefaults.remainingCarbsCap,
            enableUAM = constraintsChecker.isUAMEnabled().also { inputConstraints.copyReasons(it) }.value(),
            A52_risk_enable = SMBDefaults.A52_risk_enable,
            SMBInterval = preferences.get(IntKey.ApsMaxSmbFrequency),
            enableSMB_with_COB = smbEnabled && preferences.get(BooleanKey.ApsUseSmbWithCob),
            enableSMB_with_temptarget = smbEnabled && preferences.get(BooleanKey.ApsUseSmbWithLowTt),
            allowSMB_with_high_temptarget = smbEnabled && preferences.get(BooleanKey.ApsUseSmbWithHighTt),
            enableSMB_always = smbEnabled && preferences.get(BooleanKey.ApsUseSmbAlways) && advancedFiltering,
            enableSMB_after_carbs = smbEnabled && preferences.get(BooleanKey.ApsUseSmbAfterCarbs) && advancedFiltering,
            maxSMBBasalMinutes = preferences.get(IntKey.ApsMaxMinutesOfBasalToLimitSmb),
            maxUAMSMBBasalMinutes = preferences.get(IntKey.ApsUamMaxMinutesOfBasalToLimitSmb),
            bolus_increment = pump.pumpDescription.bolusStep,
            carbsReqThreshold = preferences.get(IntKey.ApsCarbsRequestThreshold),
            current_basal = ch.fromPump(activePlugin.activePump.baseBasalRate),
            temptargetSet = isTempTarget,
            autosens_max = preferences.get(DoubleKey.AutosensMax),
            out_units = if (profileFunction.getUnits() == GlucoseUnit.MMOL) "mmol/L" else "mg/dl",
            variable_sens = if (dynIsfMode) dynIsfResult.variableSensitivity ?: 0.0 else 0.0,
            insulinDivisor = dynIsfResult.insulinDivisor,
            TDD = dynIsfResult.tdd ?: 0.0
        )

        // Define the variables to be available to DetermineBasalEN.kt
        @Suppress("KotlinConstantConditions")
        val enConfig = ENConfig(
            // General
            ENTimeStart = EatingNowTimeStart,
            ENTimeEnd = EatingNowTimeEnd,
            ENActive = ENActive,
            AutoStartEN = preferences.get(BooleanKey.EatingNow_AutoStart),
            OvernightSMBRestrict = preferences.get(DoubleKey.Eatingnow_overnightSMB) + normalTargetBG,
            DaytimeSMBRestrict = preferences.get(DoubleKey.Eatingnow_daytimeSMB) + normalTargetBG,
            IgnoreCOB = ignoreCOB,
            SafetyMaxBolus = preferences.get(DoubleKey.SafetyMaxBolus),
            useISFscaler = useISFscaler,
            highBGthreshold = preferences.get(DoubleKey.highBGthreshold) + normalTargetBG,
            minutesHigh = minutesHigh,
            fallingSteps30m = fallingSteps30m,
            pastPeakAgoMins = pastPeakAgoMins,
            pastPeakActivity = Round.roundTo(pastPeakActivity, 0.0001),
            normalTargetBG = normalTargetBG,
            insulinPeakMins = profile.iCfg.peak,

            // ENW variables
            ENWfirstMeal = ENWfirstMeal,
            ENWActive = ENWActive,
            ENWStartTime = ENWStartTime,
            ENWEndTime = ENWEndTime,
            ENWRunTime = ENWRunTime,
            ENWNetIOB = Round.roundTo(ENWNetIOB, 0.01),
            ENWBolus = Round.roundTo(ENWBolus, 0.01),
            ENWDuration = ENWDuration,
            enwProfileScalePct = enwProfileScalePct,
            ENWsmbPct = preferences.get(IntKey.Eatingnow_enw_smb_pct),
            ENWcobMaxbolus = max(Round.roundTo(preferences.get(DoubleKey.Eatingnow_enw_cob_maxbolus), 0.01), 0.0),
            ENWuamMaxbolus = max(Round.roundTo(preferences.get(DoubleKey.Eatingnow_enw_uam_maxbolus), 0.01), 0.0),
            ENWNetIOBMax = max(Round.roundTo(ENWNetIOBMax, 0.01), 0.0),
            ENWNetIOBRemaining = max(Round.roundTo(ENWNetIOBRemaining, 0.01), 0.0),
            ENWprebolus = max(Round.roundTo(preferences.get(DoubleKey.Eatingnow_enw_prebolus), 0.01), 0.0),
            ENWuamPlusMaxbolus = max(Round.roundTo(preferences.get(DoubleKey.Eatingnow_enw_uamplus_maxbolus), 0.01), 0.0),
            OverrideENWNetIOBMax =  preferences.get(BooleanKey.EatingNow_OverrideENWNetIOBMax),
            ENWBolusTrigger = ENWBolusTrigger,
            ENWCOBTrigger = ENWCOBTrigger,
            stepsSinceStart = stepsSinceStart,
            ENStartCause = if (ENActive) ENStartCause else null,
            ENFirstMeal = ENFirstMeal,
            FastingRise = preferences.get(BooleanKey.EatingNow_FastingRise),
            ENWAbsorbed = Round.roundTo(ENWAbsorbed, 0.1)
        )

        val microBolusAllowed = constraintsChecker.isSMBModeEnabled(ConstraintObject(tempBasalFallback.not(), aapsLogger)).also { inputConstraints.copyReasons(it) }.value()
        val flatBGsDetected = bgQualityCheck.state == BgQualityCheck.State.FLAT

        aapsLogger.debug(LTag.APS, ">>> Invoking determine_basal SMB <<<")
        aapsLogger.debug(LTag.APS, "Glucose status:     $glucoseStatus")
        aapsLogger.debug(LTag.APS, "Current temp:       $currentTemp")
        aapsLogger.debug(LTag.APS, "IOB data:           ${iobArray.joinToString()}")
        aapsLogger.debug(LTag.APS, "Profile:            $oapsProfile")
        aapsLogger.debug(LTag.APS, "ENConfig:           $enConfig")
        aapsLogger.debug(LTag.APS, "Autosens data:      $autosensResult")
        aapsLogger.debug(LTag.APS, "Meal data:          $mealData")
        aapsLogger.debug(LTag.APS, "MicroBolusAllowed:  $microBolusAllowed")
        aapsLogger.debug(LTag.APS, "flatBGsDetected:    $flatBGsDetected")
        aapsLogger.debug(LTag.APS, "DynIsfMode:         $dynIsfMode")

        determineBasalEN.determine_basal(
            glucose_status = glucoseStatus,
            currenttemp = currentTemp,
            iob_data_array = iobArray,
            profile = oapsProfile,
            enConfig = enConfig,
            autosens_data = autosensResult,
            meal_data = mealData,
            microBolusAllowed = microBolusAllowed,
            currentTime = now,
            flatBGsDetected = flatBGsDetected,
            dynIsfMode = dynIsfMode && dynIsfResult.tddPartsCalculated()
        ).also {
            val determineBasalResult = apsResultProvider().with(it)
            // Preserve input data
            determineBasalResult.inputConstraints = inputConstraints
            determineBasalResult.autosensResult = autosensResult
            determineBasalResult.iobData = iobArray
            determineBasalResult.glucoseStatus = glucoseStatus
            determineBasalResult.currentTemp = currentTemp
            determineBasalResult.oapsProfile = oapsProfile
            determineBasalResult.mealData = mealData
            determineBasalResult.enConfig = enConfig
            lastAPSResult = determineBasalResult
            lastAPSRun = now
            aapsLogger.debug(LTag.APS, "Result: $it")
            rxBus.send(EventAPSCalculationFinished())
        }

        rxBus.send(EventOpenAPSUpdateGui())
    }

    override fun getGlucoseStatusData(allowOldData: Boolean): GlucoseStatus? = glucoseStatusCalculatorSMB.getGlucoseStatusData(allowOldData)

    override fun isSuperBolusEnabled(value: Constraint<Boolean>): Constraint<Boolean> {
        value.set(false)
        return value
    }

    override suspend fun applyMaxIOBConstraints(maxIob: Constraint<Double>): Constraint<Double> {
        if (isEnabled()) {
            val maxIobPref = preferences.get(DoubleKey.ApsSmbMaxIob)
            maxIob.setIfSmaller(maxIobPref, rh.gs(ApsStrings.limiting_iob, maxIobPref, rh.gs(ApsStrings.maxvalueinpreferences)), this)
            maxIob.setIfSmaller(hardLimits.maxIobSMB(), rh.gs(ApsStrings.limiting_iob, hardLimits.maxIobSMB(), rh.gs(ApsStrings.hardlimit)), this)
        }
        return maxIob
    }

    override fun applyBasalConstraints(absoluteRate: Constraint<Double>, profile: Profile): Constraint<Double> {
        if (isEnabled()) {
            var maxBasal = preferences.get(DoubleKey.ApsMaxBasal)
            if (maxBasal < profile.getMaxDailyBasal()) {
                maxBasal = profile.getMaxDailyBasal()
                absoluteRate.addReason(rh.gs(ApsStrings.increasing_max_basal), this)
            }
            absoluteRate.setIfSmaller(maxBasal, rh.gs(CoreUiStrings.limitingbasalratio, maxBasal, rh.gs(ApsStrings.maxvalueinpreferences)), this)

            // Check percentRate but absolute rate too, because we know real current basal in pump
            val maxBasalMultiplier = preferences.get(DoubleKey.ApsMaxCurrentBasalMultiplier)
            val maxFromBasalMultiplier = floor(maxBasalMultiplier * profile.getBasal() * 100) / 100
            absoluteRate.setIfSmaller(
                maxFromBasalMultiplier,
                rh.gs(CoreUiStrings.limitingbasalratio, maxFromBasalMultiplier, rh.gs(ApsStrings.max_basal_multiplier)),
                this
            )
            val maxBasalFromDaily = preferences.get(DoubleKey.ApsMaxDailyMultiplier)
            val maxFromDaily = floor(profile.getMaxDailyBasal() * maxBasalFromDaily * 100) / 100
            absoluteRate.setIfSmaller(maxFromDaily, rh.gs(CoreUiStrings.limitingbasalratio, maxFromDaily, rh.gs(ApsStrings.max_daily_basal_multiplier)), this)
        }
        return absoluteRate
    }

    override suspend fun isSMBModeEnabled(value: Constraint<Boolean>): Constraint<Boolean> {
        val enabled = preferences.get(BooleanKey.ApsUseSmb)
        if (!enabled) value.set(false, rh.gs(ApsStrings.smb_disabled_in_preferences), this)
        return value
    }

    override fun isUAMEnabled(value: Constraint<Boolean>): Constraint<Boolean> {
        val enabled = preferences.get(BooleanKey.ApsUseUam)
        if (!enabled) value.set(false, rh.gs(ApsStrings.uam_disabled_in_preferences), this)
        return value
    }

    override fun isAutosensModeEnabled(value: Constraint<Boolean>): Constraint<Boolean> {
        if (preferences.get(BooleanKey.ApsUseDynamicSensitivity)) {
            // DynISF mode
            if (!preferences.get(BooleanKey.ApsDynIsfAdjustSensitivity))
                value.set(false, rh.gs(ApsStrings.autosens_disabled_in_preferences), this)
        } else {
            // SMB mode
            val enabled = preferences.get(BooleanKey.ApsUseAutosens)
            if (!enabled) value.set(false, rh.gs(ApsStrings.autosens_disabled_in_preferences), this)
        }
        return value
    }

    // Modified for Eating Now: 4.0 dropped the plugin JSON configuration()/applyConfiguration() mechanism

    // Modified for Eating Now
    // 4.0: preferences are declared (not built with androidx.preference). Overview-state keys
    // (OverviewEatingNow*) are intentionally excluded from the settings screen.
    override fun getPreferenceScreenContent() = PreferenceSubScreenDef(
        key = "eatingnow_settings",
        title = ApsStrings.eatingnow_settings,
        // Grouped into collapsible sections (nested subscreens) instead of one long flat list.
        items = listOf(
            // General
            PreferenceSubScreenDef(
                key = "eatingnow_general",
                title = ApsStrings.eatingnow_section_general,
                items = listOf(
                    IntKey.Eatingnow_timestart,
                    IntKey.Eatingnow_timeend,
                    BooleanKey.EatingNow_AutoStart,
                    BooleanKey.EatingNow_PhoneSteps,
                    IntKey.Eatingnow_steps_start,
                    BooleanKey.EatingNow_FastingRise,
                    DoubleKey.Eatingnow_overnightSMB,
                    DoubleKey.Eatingnow_daytimeSMB,
                    BooleanKey.EatingNow_IgnoreCOB,
                    BooleanKey.EatingNow_UseISFscaler,
                    DoubleKey.highBGthreshold
                ),
                icon = Icons.Default.Settings
            ),
            // ENW other meals
            PreferenceSubScreenDef(
                key = "eatingnow_enw",
                title = ApsStrings.eatingnow_section_enw,
                items = listOf(
                    IntKey.Eatingnow_enw_minutes,
                    IntKey.enwProfileScalePct,
                    IntKey.Eatingnow_enw_smb_pct,
                    DoubleKey.Eatingnow_enw_cob_maxbolus,
                    DoubleKey.Eatingnow_enw_uam_maxbolus,
                    DoubleKey.Eatingnow_enw_maxiob,
                    DoubleKey.Eatingnow_enw_prebolus,
                    DoubleKey.Eatingnow_enw_uamplus_maxbolus,
                    BooleanKey.EatingNow_OverrideENWNetIOBMax,
                    DoubleKey.Eatingnow_enw_triggerbolus,
                    DoubleKey.Eatingnow_enw_triggercob
                ),
                icon = IcEatingNow
            ),
            // Appearance - EN-specific overview display options. OverviewShowRecentInsulin was
            // moved here from the main Appearance screen so all EN options live in one place.
            PreferenceSubScreenDef(
                key = "eatingnow_appearance",
                title = CoreUiStrings.appearance,
                items = listOf(
                    BooleanKey.OverviewShowRecentInsulin
                ),
                icon = Icons.Outlined.Palette
            )
        ),
        icon = pluginDescription.icon
    )
}