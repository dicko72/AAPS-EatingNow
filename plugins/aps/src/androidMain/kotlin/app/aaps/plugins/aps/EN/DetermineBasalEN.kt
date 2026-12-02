// Modified for Eating Now
package app.aaps.plugins.aps.EN

import app.aaps.core.data.model.TT
import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.ENConfig
import app.aaps.core.interfaces.aps.GlucoseStatus
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.Predictions
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.utils.fabric.FabricPrivacy
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.text.DecimalFormat
import java.time.Instant
import java.time.ZoneId
import kotlin.math.absoluteValue
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

// Modified for Eating Now
@SingleIn(AppScope::class)
@Inject
class DetermineBasalEN(
    private val profileUtil: ProfileUtil,
    private val fabricPrivacy: FabricPrivacy
) {

    private companion object {
        // Hold basal ends this long after the insulin peak before the predicted low,
        // so the basal it keeps does not have its peak effect at the low
        const val HOLD_BASAL_PEAK_MARGIN_MINS = 15
        // Hold basal stops when this many of the last 6 five-minute BG steps are falling (a steady fall)
        const val HOLD_BASAL_MAX_FALLING_STEPS = 5
    }

    private val consoleError = mutableListOf<String>()
    private val consoleLog = mutableListOf<String>()

    private fun Double.toFixed2(): String = DecimalFormat("0.00#").format(round(this, 2))

    fun round_basal(value: Double): Double = value

    // Rounds value to 'digits' decimal places
    // different for negative numbers fun round(value: Double, digits: Int): Double = BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).toDouble()
    fun round(value: Double, digits: Int): Double {
        // Pass NaN and ±Infinity through untouched. Math.round saturates at Long.MAX_VALUE, so an
        // infinite value would otherwise come back as a finite-looking huge number and hide itself
        // from the isFinite() guards downstream.
        if (!value.isFinite()) return value
        val scale = 10.0.pow(digits.toDouble())
        return Math.round(value * scale) / scale
    }

    fun Double.withoutZeros(): String = DecimalFormat("0.##").format(this)
    fun round(value: Double): Int =
        // Crash backstop: roundToInt() throws on NaN and saturates on ±Infinity. Substitute 0 and
        // record it so the non-finite value is not silently laundered.
        if (!value.isFinite()) {
            consoleError.add("round(): non-finite value substituted with 0 (roundNonFinite=$value)")
            0
        } else value.roundToInt()

    // kotlin.math.max and Double.coerceAtLeast both propagate NaN. This variant pins NaN/±Infinity
    // to `minimum` and otherwise behaves like coerceAtLeast.
    private fun Double.coerceAtLeastFinite(minimum: Double): Double =
        if (isFinite()) maxOf(this, minimum) else minimum

    // we expect BG to rise or fall at the rate of BGI,
    // adjusted by the rate at which BG would need to rise /
    // fall to get eventualBG to target over 2 hours
    fun calculate_expected_delta(targetBg: Double, eventualBg: Double, bgi: Double): Double {
        // (hours * mins_per_hour) / 5 = how many 5 minute periods in 2h = 24
        val fiveMinBlocks = (2 * 60) / 5
        val targetDelta = targetBg - eventualBg
        return /* expectedDelta */ round(bgi + (targetDelta / fiveMinBlocks), 1)
    }

    fun convert_bg(value: Double): String {
        // Explicitly convert from mg/dL to user units, no guessing!
        val convertedValue = profileUtil.fromMgdlToUnits(value)
        return DecimalFormat("0.0#").format(convertedValue).replace("-0.0", "0.0")
    }

    fun enable_smb(profile: OapsProfile, microBolusAllowed: Boolean, meal_data: MealData, target_bg: Double, enConfig: ENConfig, bg: Double): Boolean {

        // Disable SMB overnight when option enabled and BG is too low
        if (!enConfig.ENActive && !profile.temptargetSet && bg <= enConfig.OvernightSMBRestrict) {
            consoleError.add("SMB disabled: EN inactive and BG ${convert_bg(bg)} <= overnight limit of ${convert_bg(enConfig.OvernightSMBRestrict)}")
            return false
        }

        // Disable SMB overnight when option enabled and BG is too low
        if (enConfig.ENWActive == null && bg <= enConfig.DaytimeSMBRestrict) {
            consoleError.add("SMB disabled: ENW inactive and BG ${convert_bg(bg)} <= daytime limit of ${convert_bg(enConfig.DaytimeSMBRestrict)}")
            return false
        }

        // disable SMB when a high temptarget is set
        if (!microBolusAllowed) {
            consoleError.add("SMB disabled (!microBolusAllowed)")
            return false
        } else if (!profile.allowSMB_with_high_temptarget && profile.temptargetSet && target_bg > enConfig.normalTargetBG) {
            consoleError.add("SMB disabled due to high temptarget of $target_bg")
            return false
        }

        // enable SMB/UAM if always-on (unless previously disabled for high temptarget)
        if (profile.enableSMB_always) {
            consoleError.add("SMB enabled due to enableSMB_always")
            return true
        }

        // enable SMB/UAM (if enabled in preferences) while we have COB
        if (profile.enableSMB_with_COB && meal_data.mealCOB != 0.0 && !enConfig.IgnoreCOB) {
            consoleError.add("SMB enabled for COB of ${meal_data.mealCOB}")
            return true
        }

        // enable SMB/UAM (if enabled in preferences) for a full 6 hours after any carb entry
        // (6 hours is defined in carbWindow in lib/meal/total.js)
        if (profile.enableSMB_after_carbs && meal_data.carbs != 0.0 && !enConfig.IgnoreCOB) {
            consoleError.add("SMB enabled for 6h after carb entry")
            return true
        }

        // enable SMB/UAM (if enabled in preferences) if a low temptarget is set
        if (profile.enableSMB_with_temptarget && (profile.temptargetSet && target_bg < 100)) {
            consoleError.add("SMB enabled for temptarget of ${convert_bg(target_bg)}")
            return true
        }

        consoleError.add("SMB disabled (no enableSMB preferences active or no condition satisfied)")
        return false
    }

    fun reason(rT: RT, msg: String) {
        if (rT.reason.toString().isNotEmpty()) rT.reason.append(". ")
        rT.reason.append(msg)
        consoleError.add(msg)
    }

    private fun getMaxSafeBasal(profile: OapsProfile): Double =
        min(profile.max_basal, min(profile.max_daily_safety_multiplier * profile.max_daily_basal, profile.current_basal_safety_multiplier * profile.current_basal))

    fun setTempBasal(_rate: Double, duration: Int, profile: OapsProfile, rT: RT, currenttemp: CurrentTemp): RT {
        //var maxSafeBasal = Math.min(profile.max_basal, 3 * profile.max_daily_basal, 4 * profile.current_basal);

        val maxSafeBasal = getMaxSafeBasal(profile)
        var rate = _rate
        // A non-finite rate would pass both clamps below untouched (every comparison with NaN is
        // false) and become a real pump command. Fall back to the profile basal rather than invent a
        // dose from a broken value.
        if (!rate.isFinite()) {
            consoleError.add("setTempBasal: setTempBasalRate=$_rate is not finite, using profile basal instead")
            rate = profile.current_basal
        }
        if (rate < 0) rate = 0.0
        else if (rate > maxSafeBasal) rate = maxSafeBasal

        val suggestedRate = round_basal(rate)
        if (currenttemp.duration > (duration - 10) && currenttemp.duration <= 120 && suggestedRate <= currenttemp.rate * 1.2 && suggestedRate >= currenttemp.rate * 0.8 && duration > 0) {
            rT.reason.append(" ${currenttemp.duration}m left and ${currenttemp.rate.withoutZeros()} ~ req ${suggestedRate.withoutZeros()}U/hr: no temp required")
            return rT
        }

        if (suggestedRate == profile.current_basal) {
            if (profile.skip_neutral_temps) {
                if (currenttemp.duration > 0) {
                    reason(rT, "Suggested rate is same as profile rate, a temp basal is active, canceling current temp")
                    rT.duration = 0
                    rT.rate = 0.0
                    return rT
                } else {
                    reason(rT, "Suggested rate is same as profile rate, no temp basal is active, doing nothing")
                    return rT
                }
            } else {
                reason(rT, "Setting neutral temp basal of ${profile.current_basal}U/hr")
                rT.duration = duration
                rT.rate = suggestedRate
                return rT
            }
        } else {
            rT.duration = duration
            rT.rate = suggestedRate
            return rT
        }
    }

    /**
     * Give up on this run instead of turning a broken internal value into a dose.
     *
     * Same policy the invalid-input check uses for bad CGM data: put a running high temp back to a
     * neutral temp, shorten a long zero temp, otherwise leave the pump alone. Never suspend, never
     * guess a rate. Ported from `DetermineBasalSMB` so a non-finite value aborts cleanly rather than
     * throwing (an uncaught throw loses the whole loop run).
     */
    private fun abortNonFinite(token: String, rT: RT, currenttemp: CurrentTemp, basal: Double, deliverAt: Long): RT {
        consoleError.add("Aborting run: $token")
        rT.reason.append("Aborting run: $token. ")
        if (currenttemp.rate > basal) {
            rT.reason.append("Replacing high temp basal of ${currenttemp.rate} with neutral temp of $basal. ")
            rT.deliverAt = deliverAt
            rT.duration = 30
            rT.rate = basal
        } else if (currenttemp.rate == 0.0 && currenttemp.duration > 30) {
            rT.reason.append("Shortening ${currenttemp.duration}m long zero temp to 30m. ")
            rT.deliverAt = deliverAt
            rT.duration = 30
            rT.rate = 0.0
        } else {
            rT.reason.append("Temp ${currenttemp.rate} <= current basal ${round(basal, 2)}U/hr; doing nothing. ")
        }
        return rT
    }

    fun determine_basal(
        glucose_status: GlucoseStatus, currenttemp: CurrentTemp, iob_data_array: Array<IobTotal>, profile: OapsProfile, autosens_data: AutosensResult, meal_data: MealData,
        microBolusAllowed: Boolean, currentTime: Long, flatBGsDetected: Boolean, dynIsfMode: Boolean, enConfig: ENConfig
    ): RT {
        consoleError.clear()
        consoleLog.clear()

        // Eating now IgnoreCOB
        // Real carbs only. The ENW meal (vCOB) is added to activeCOB / activeCarbs below, once sens is known.
        val realCOB = if (enConfig.IgnoreCOB) 0.0 else meal_data.mealCOB
        val realCarbs = if (enConfig.IgnoreCOB) 0.0 else meal_data.carbs

        var rT = RT(
            algorithm = APSResult.Algorithm.SMB,
            runningDynamicIsf = dynIsfMode,
            timestamp = currentTime,
            consoleLog = consoleLog,
            consoleError = consoleError
        )

        // TODO eliminate
        val deliverAt = currentTime

        // TODO eliminate
        val profile_current_basal = round_basal(profile.current_basal)
        var basal = profile_current_basal

        // TODO eliminate
        val systemTime = currentTime

        // TODO eliminate
        val bgTime = glucose_status.date
        val minAgo = round((systemTime - bgTime) / 60.0 / 1000.0, 1)
        // TODO eliminate
        val bg = glucose_status.glucose
        // TODO eliminate
        val noise = glucose_status.noise
        // 38 is an xDrip error state that usually indicates sensor failure
        // all other BG values between 11 and 37 mg/dL reflect non-error-code BG values, so we should zero temp for those
        if (bg <= 10 || bg == 38.0 || noise >= 3) {  //Dexcom is in ??? mode or calibrating, or xDrip reports high noise
            rT.reason.append("CGM is calibrating, in ??? state, or noise is high")
        }
        if (minAgo > 12 || minAgo < -5) { // Dexcom data is too old, or way in the future
            rT.reason.append("If current system time $systemTime is correct, then BG data is too old. The last BG data was read ${minAgo}m ago at $bgTime")
            // if BG is too old/noisy, or is changing less than 1 mg/dL/5m for 45m, cancel any high temps and shorten any long zero temps
        } else if (bg > 60 && flatBGsDetected) {
            rT.reason.append("Error: CGM data is unchanged for the past ~45m")
        }
        if (bg <= 10 || bg == 38.0 || noise >= 3 || minAgo > 12 || minAgo < -5 || (bg > 60 && flatBGsDetected)) {
            if (currenttemp.rate > basal) { // high temp is running
                rT.reason.append(". Replacing high temp basal of ${currenttemp.rate} with neutral temp of $basal")
                rT.deliverAt = deliverAt
                rT.duration = 30
                rT.rate = basal
                return rT
            } else if (currenttemp.rate == 0.0 && currenttemp.duration > 30) { //shorten long zero temps to 30m
                rT.reason.append(". Shortening " + currenttemp.duration + "m long zero temp to 30m. ")
                rT.deliverAt = deliverAt
                rT.duration = 30
                rT.rate = 0.0
                return rT
            } else { //do nothing.
                rT.reason.append(". Temp ${currenttemp.rate} <= current basal ${round(basal, 2)}U/hr; doing nothing. ")
                return rT
            }
        }

        // TODO eliminate
        val max_iob = profile.max_iob // maximum amount of non-bolus IOB OpenAPS will ever deliver

        // if min and max are set, then set target to their average
        var target_bg = (profile.min_bg + profile.max_bg) / 2
        var min_bg = profile.min_bg
        var max_bg = profile.max_bg

        var sensitivityRatio: Double
        val high_temptarget_raises_sensitivity = profile.exercise_mode || profile.high_temptarget_raises_sensitivity
        val normalTarget = enConfig.normalTargetBG // evaluate high/low temptarget against normal target, not scheduled target (which might change)
        // when temptarget is 160 mg/dL, run 50% basal (120 = 75%; 140 = 60%),  80 mg/dL with low_temptarget_lowers_sensitivity would give 1.5x basal, but is limited to autosens_max (1.2x by default)
        val halfBasalTarget = profile.half_basal_exercise_target

        if (dynIsfMode) {
            consoleError.add("---------------------------------------------------------")
            consoleError.add(" Dynamic ISF version 2.0 ")
            consoleError.add("---------------------------------------------------------")
        }

        if (high_temptarget_raises_sensitivity && profile.temptargetSet && target_bg > normalTarget
            || profile.low_temptarget_lowers_sensitivity && profile.temptargetSet && target_bg < normalTarget
        ) {
            // w/ target 100, temp target 110 = .89, 120 = 0.8, 140 = 0.67, 160 = .57, and 200 = .44
            // e.g.: Sensitivity ratio set to 0.8 based on temp target of 120; Adjusting basal from 1.65 to 1.35; ISF from 58.9 to 73.6
            //sensitivityRatio = 2/(2+(target_bg-normalTarget)/40);
            val c = (halfBasalTarget - normalTarget).toDouble()
            sensitivityRatio = c / (c + target_bg - normalTarget)
            // limit sensitivityRatio to profile.autosens_max (1.2x by default)
            sensitivityRatio = min(sensitivityRatio, profile.autosens_max)
            sensitivityRatio = round(sensitivityRatio, 2)
            consoleLog.add("Sensitivity ratio set to $sensitivityRatio based on temp target of $target_bg; ")
        } else {
            sensitivityRatio = autosens_data.ratio
            consoleLog.add("Autosens ratio: $sensitivityRatio; ")
        }
        basal = profile.current_basal * sensitivityRatio
        basal = round_basal(basal)
        if (basal != profile_current_basal)
            consoleLog.add("Adjusting basal from $profile_current_basal to $basal; ")
        else
            consoleLog.add("Basal unchanged: $basal; ")

        // adjust min, max, and target BG for sensitivity, such that 50% increase in ISF raises target from 100 to 120
        if (profile.temptargetSet) {
            //console.log("Temp Target set, not adjusting with autosens; ");
        } else {
            if (profile.sensitivity_raises_target && autosens_data.ratio < 1 || profile.resistance_lowers_target && autosens_data.ratio > 1) {
                // with a target of 100, default 0.7-1.2 autosens min/max range would allow a 93-117 target range
                min_bg = round((min_bg - 60) / autosens_data.ratio, 0) + 60
                max_bg = round((max_bg - 60) / autosens_data.ratio, 0) + 60
                var new_target_bg = round((target_bg - 60) / autosens_data.ratio, 0) + 60
                // don't allow target_bg below 80
                new_target_bg = max(80.0, new_target_bg)
                if (target_bg == new_target_bg)
                    consoleLog.add("target_bg unchanged: $new_target_bg; ")
                else
                    consoleLog.add("target_bg from $target_bg to $new_target_bg; ")

                target_bg = new_target_bg
            }
        }

        // val iobArray = iob_data_array
        // val iob_data = iobArray[0]
        val iobArray = iob_data_array        // Safety check: Return early if there is no IOB data to prevent crash
        if (iobArray.isEmpty()) {
            rT.reason.append("No IOB data found; ")
            return rT
        }

        val iob_data = iobArray[0]

        val tick: String

        tick = if (glucose_status.delta > -0.5) {
            "+" + round(glucose_status.delta)
        } else {
            round(glucose_status.delta).toString()
        }
        val minDelta = min(glucose_status.delta, glucose_status.shortAvgDelta)
        val minAvgDelta = min(glucose_status.shortAvgDelta, glucose_status.longAvgDelta)
        val maxDelta = max(glucose_status.delta, max(glucose_status.shortAvgDelta, glucose_status.longAvgDelta))

        // Eating Now Initial variables
        val ENActive = enConfig.ENActive
        val ENWActive = enConfig.ENWActive != null
        // Past the ENW + 1h grace (or no ENW at all): aggressive meal delivery not permitted —
        // corrections are bounded to the resistance budget. Drives both the clamp and the ⊘ glyph.
        val ENWEndedAgoMins = max(0L,(currentTime - (enConfig.ENWEndTime ?: currentTime)) / 60_000L)
        val OverrideENWNetIOBMax = ENActive && ENWActive && enConfig.OverrideENWNetIOBMax
        val ENWNetIOBExceeded = OverrideENWNetIOBMax && enConfig.ENWNetIOBRemaining == 0.0   // in-window: ENW-IOB stake spent
        val highBGthresholdActive = enConfig.highBGthreshold > 0 && bg > enConfig.highBGthreshold  // used for isHighLogic and peakIOBmins


        // Eating Now Delta Acceleration for UAM+
        var deltaPctS = 1.0
        var deltaPctL = 1.0

        if (glucose_status.shortAvgDelta != 0.0) {
            deltaPctS = round(1.0 + ((glucose_status.delta - glucose_status.shortAvgDelta) / kotlin.math.abs(glucose_status.shortAvgDelta)), 2)
        }
        if (glucose_status.longAvgDelta != 0.0) {
            deltaPctL = round(1.0 + ((glucose_status.delta - glucose_status.longAvgDelta) / kotlin.math.abs(glucose_status.longAvgDelta)), 2)
        }

        // Upcoming insulin activity peak using position (index) of the maximum future insulin activity
        val peakIndex = iobArray.indices.maxByOrNull { iobArray[it].activity } ?: 0
        val basalActivity = profile.current_basal / 60.0
        val relativeActivityPct  = if (enConfig.pastPeakActivity > 0.0001) round(100.0 * iob_data.activity / enConfig.pastPeakActivity, 0).toInt() else -1
        val isRidingPeak = iob_data.activity > max(basalActivity * 2.0, 0.02) && (relativeActivityPct < 0 || relativeActivityPct >= 70)   // still near the recent peak, not deep in the tail
        // peakIOBmins: (neg) mins since past summit · (0) now · (pos) mins to future peak · (null) no wave
        var peakIOBmins: Int? = (peakIndex * 5).takeUnless {
            !highBGthresholdActive && iob_data.iob < (profile.current_basal / 4.0)
        }
        if (peakIOBmins != null && peakIOBmins > 0) {
            // 1. FUTURE: a peak is coming — keep the positive offset
        } else if (isRidingPeak) {
            peakIOBmins = 0   // 2. NOW: riding the wave
        } else {
            // 3. PAST: wave has peaked & passed — carry ENPlugin's summit as a negative offset;
            //    null only when there's no meaningful wave at all (negligible IOB / empty scan)
            peakIOBmins = if (enConfig.pastPeakActivity > 0.0001 && enConfig.pastPeakAgoMins > 0)
                -enConfig.pastPeakAgoMins else null
        }
        val peakPassed = (peakIOBmins != null && peakIOBmins <= -15) || enConfig.minutesHigh > enConfig.insulinPeakMins   // high longer than insulin's peak → its chance has passed
        val isRestrictedENW = !ENWActive && !peakPassed                    // post-window, peak not yet passed
        // when delta is rising fast for UAM+ — the bar to fire scales with how much
        // insulin is already working on the rise (declared meal < no peak coming < peak coming)
        val deltaFastUp = when {
            // ENW running: user declared a meal, confidence inherited — react to any rise
            ENWActive -> glucose_status.delta > 0.0 && (deltaPctS >= 1.0 || bg < enConfig.highBGthreshold)

            // Outside ENW, no peak coming
            peakIOBmins == null || peakIOBmins < 0 -> glucose_status.delta > 6.0 && glucose_status.delta >= glucose_status.shortAvgDelta

            // Outside ENW, peak coming
            // (deltaPctS >= 1.2 = latest delta ≥20% over the short avg; steady fast-climbs fall
            //  through to the persistence route instead)
            else -> glucose_status.delta >= glucose_status.shortAvgDelta &&
                glucose_status.delta > 7.0 &&
                glucose_status.delta >= glucose_status.longAvgDelta &&
                deltaPctS >= 1.2
        }

        //  Calculate stubborn high logic BG High for ~15 minutes (short average is flat)
        // Constants for stubborn high logic tuning
        val STABLE_BG_THRESHOLD = 4.0

        // Helper to check if a delta is within the stability threshold
        fun Double.isStable() = this.absoluteValue < STABLE_BG_THRESHOLD

        // Stability checks for different time horizons (is BG plateaued?)
        val isShortTermStable = glucose_status.shortAvgDelta.isStable()

        // Direction: BG has not started to drop yet (resistance backs off the moment it turns).
        // Smoothed: a single noisy CGM down-tick must not de-authorise a stuck-high ramp;
        // a genuine descent flips shortAvgDelta negative within 2–3 readings anyway.
        val isNotFalling = glucose_status.shortAvgDelta >= -2.0

        // Over the last ~40 minutes BG has not been falling either. A pause in a fall is not a stuck high.
        val isNotFallingLongTerm = glucose_status.longAvgDelta >= -2.0

        // stuck high: high + plateaued + not falling now + not falling over the last ~40 minutes.
        val isStuckHigh = highBGthresholdActive && isNotFalling && isNotFallingLongTerm && isShortTermStable && enConfig.minutesHigh > 30

        // Prebolus amounts
        // The prebolus left is the prebolus minus the boluses given in the window (from the treatments).
        // Once the boluses reach the prebolus, the prebolus is finished and only the ENW-IOB limit (net insulin) counts.
        // Less than one bolus step left counts as finished. The prebolus SMB gives only what is left (see ENW-PB maxBolus).
        val remainingPrebolus = (enConfig.ENWprebolus - enConfig.ENWBolus).coerceAtLeast(0.0)
        val isPrebolusing = enConfig.ENWActive == TT.Reason.EATING_NOW_PB && remainingPrebolus >= profile.bolus_increment && enConfig.ENWRunTime < 10 // if prebolusing

        val UAMplusEnabled = enConfig.ENWuamPlusMaxbolus > 0.0
        val useISFscaler = (enConfig.useISFscaler) // using EN ISF Scaler

        val sens =
            if (dynIsfMode && !useISFscaler) profile.variable_sens
            else {
                val profile_sens = round(profile.sens, 1)
                val adjusted_sens = round(profile.sens / sensitivityRatio, 1)
                if (adjusted_sens != profile_sens) {
                    consoleLog.add("ISF from $profile_sens to $adjusted_sens")
                } else {
                    consoleLog.add("ISF unchanged: $adjusted_sens")
                }
                adjusted_sens
                //console.log(" (autosens ratio "+sensitivityRatio+")");
            }

        // vCOB: the ENW meal fed into the COB maths, for the window only, like carbs entered at the ENW start.
        // The meal is the whole ENW-IOB limit in carbs (limit x CR). It is absorbed like COB (ENWAbsorbed),
        // and the insulin already given (IOB) covers it in the predictions, just as it covers real COB.
        // Not used when real carbs are on board. It ends with the window. Nothing is stored.
        val vCOBUnits = if (ENWActive && realCarbs == 0.0)
            max(0.0, enConfig.ENWNetIOBMax - enConfig.ENWAbsorbed / sens)
        else 0.0
        val vCOB = vCOBUnits * profile.carb_ratio                                                    // g
        val vCarbs = if (vCOB > 0.0) enConfig.ENWNetIOBMax * profile.carb_ratio else 0.0           // g, the whole meal
        val activeCOB = realCOB + vCOB
        val activeCarbs = realCarbs + vCarbs
        // vCOB counts from the ENW start, like carbs entered at that time
        val lastCarbTime = if (vCOB > 0.0) enConfig.ENWStartTime ?: meal_data.lastCarbTime else meal_data.lastCarbTime
        consoleError.add("CR:${profile.carb_ratio}")

        //calculate BG impact: the amount BG "should" be rising or falling based on insulin activity alone
        val bgi = round((-iob_data.activity * sens * 5), 2)
        // project deviations for 30 minutes
        var deviation = round(30 / 5 * (minDelta - bgi))
        // don't overreact to a big negative delta: use minAvgDelta if deviation is negative
        if (deviation < 0) {
            deviation = round((30 / 5) * (minAvgDelta - bgi))
            // and if deviation is still negative, use long_avgdelta
            if (deviation < 0) {
                deviation = round((30 / 5) * (glucose_status.longAvgDelta - bgi))
            }
        }

        // calculate the naive (bolus calculator math) eventual BG based on net IOB and sensitivity
        val naive_eventualBG =
            if (dynIsfMode || useISFscaler)
                round(bg - (iob_data.iob * sens), 0)
            else {
                if (iob_data.iob > 0) round(bg - (iob_data.iob * sens), 0)
                else  // if IOB is negative, be more conservative and use the lower of sens, profile.sens
                    round(bg - (iob_data.iob * min(sens, profile.sens)), 0)
            }
        // and adjust it for the deviation above
        var eventualBG = naive_eventualBG + deviation

        // raise target for noisy / raw CGM data
        if (bg > max_bg && profile.adv_target_adjustments && !profile.temptargetSet) {
            // with target=100, as BG rises from 100 to 160, adjustedTarget drops from 100 to 80
            val adjustedMinBG = round(max(80.0, min_bg - (bg - min_bg) / 3.0), 0)
            val adjustedTargetBG = round(max(80.0, target_bg - (bg - target_bg) / 3.0), 0)
            val adjustedMaxBG = round(max(80.0, max_bg - (bg - max_bg) / 3.0), 0)
            // if eventualBG, naive_eventualBG, and target_bg aren't all above adjustedMinBG, don’t use it
            //console.error("naive_eventualBG:",naive_eventualBG+", eventualBG:",eventualBG);
            if (eventualBG > adjustedMinBG && naive_eventualBG > adjustedMinBG && min_bg > adjustedMinBG) {
                consoleLog.add("Adjusting targets for high BG: min_bg from $min_bg to $adjustedMinBG; ")
                min_bg = adjustedMinBG
            } else {
                consoleLog.add("min_bg unchanged: $min_bg; ")
            }
            // if eventualBG, naive_eventualBG, and target_bg aren't all above adjustedTargetBG, don’t use it
            if (eventualBG > adjustedTargetBG && naive_eventualBG > adjustedTargetBG && target_bg > adjustedTargetBG) {
                consoleLog.add("target_bg from $target_bg to $adjustedTargetBG; ")
                target_bg = adjustedTargetBG
            } else {
                consoleLog.add("target_bg unchanged: $target_bg; ")
            }
            // if eventualBG, naive_eventualBG, and max_bg aren't all above adjustedMaxBG, don’t use it
            if (eventualBG > adjustedMaxBG && naive_eventualBG > adjustedMaxBG && max_bg > adjustedMaxBG) {
                consoleError.add("max_bg from $max_bg to $adjustedMaxBG")
                max_bg = adjustedMaxBG
            } else {
                consoleError.add("max_bg unchanged: $max_bg")
            }
        }

        val expectedDelta = calculate_expected_delta(target_bg, eventualBG, bgi)

        // min_bg of 90 -> threshold of 65, 100 -> 70 110 -> 75, and 130 -> 85
        var threshold = min_bg - 0.5 * (min_bg - 40)
        if (profile.lgsThreshold != null) {
            val lgsThreshold = profile.lgsThreshold ?: error("lgsThreshold missing")
            if (lgsThreshold > threshold) {
                consoleError.add("Threshold set from ${convert_bg(threshold)} to ${convert_bg(lgsThreshold.toDouble())}; ")
                threshold = lgsThreshold.toDouble()
            }
        }

        //console.error(reservoir_data);

        rT = RT(
            algorithm = APSResult.Algorithm.SMB,
            runningDynamicIsf = dynIsfMode,
            timestamp = currentTime,
            bg = bg,
            tick = tick,
            eventualBG = eventualBG,
            targetBG = target_bg,
            insulinReq = 0.0,
            deliverAt = deliverAt, // The time at which the microbolus should be delivered
            sensitivityRatio = sensitivityRatio, // autosens ratio (fraction of normal basal)
            consoleLog = consoleLog,
            consoleError = consoleError,
            variable_sens = profile.variable_sens
        )

        // generate predicted future BGs based on IOB, COB, and current absorption rate

        var COBpredBGs = mutableListOf<Double>()
        var aCOBpredBGs = mutableListOf<Double>()
        var IOBpredBGs = mutableListOf<Double>()
        var UAMpredBGs = mutableListOf<Double>()
        var ZTpredBGs = mutableListOf<Double>()
        COBpredBGs.add(bg)
        aCOBpredBGs.add(bg)
        IOBpredBGs.add(bg)
        ZTpredBGs.add(bg)
        UAMpredBGs.add(bg)

        var enableSMB = enable_smb(profile, microBolusAllowed, meal_data, target_bg, enConfig, bg)

        // enable UAM (if enabled in preferences)
        val enableUAM = profile.enableUAM

        //console.error(meal_data);
        // carb impact and duration are 0 unless changed below
        var ci: Double
        val cid: Double
        // calculate current carb absorption rate, and how long to absorb all carbs
        // CI = current carb impact on BG in mg/dL/5m
        ci = round((minDelta - bgi), 1)
        val uci = round((minDelta - bgi), 1)
        // ISF (mg/dL/U) / CR (g/U) = CSF (mg/dL/g)

        // TODO: remove commented-out code for old behavior
        //if (profile.temptargetSet) {
        // if temptargetSet, use unadjusted profile.sens to allow activity mode sensitivityRatio to adjust CR
        //var csf = profile.sens / profile.carb_ratio;
        //} else {
        // otherwise, use autosens-adjusted sens to counteract autosens meal insulin dosing adjustments
        // so that autotuned CR is still in effect even when basals and ISF are being adjusted by autosens
        //var csf = sens / profile.carb_ratio;
        //}
        // use autosens-adjusted sens to counteract autosens meal insulin dosing adjustments so that
        // autotuned CR is still in effect even when basals and ISF are being adjusted by TT or autosens
        // this avoids overdosing insulin for large meals when low temp targets are active
        val csf = sens / profile.carb_ratio
        consoleError.add("profile.sens: ${profile.sens}, sens: $sens, CSF: $csf")

        val maxCarbAbsorptionRate = 30 // g/h; maximum rate to assume carbs will absorb if no CI observed
        // limit Carb Impact to maxCarbAbsorptionRate * csf in mg/dL per 5m
        val maxCI = round(maxCarbAbsorptionRate * csf * 5 / 60, 1)
        if (ci > maxCI) {
            consoleError.add("Limiting carb impact from $ci to $maxCI mg/dL/5m ( $maxCarbAbsorptionRate g/h )")
            ci = maxCI
        }
        var remainingCATimeMin = 3.0 // h; duration of expected not-yet-observed carb absorption
        // adjust remainingCATime (instead of CR) for autosens if sensitivityRatio defined
        remainingCATimeMin = remainingCATimeMin / sensitivityRatio
        // 20 g/h means that anything <= 60g will get a remainingCATimeMin, 80g will get 4h, and 120g 6h
        // when actual absorption ramps up it will take over from remainingCATime
        val assumedCarbAbsorptionRate = 20 // g/h; maximum rate to assume carbs will absorb if no CI observed
        var remainingCATime = remainingCATimeMin
        if (activeCarbs != 0.0) {
            // if carbs * assumedCarbAbsorptionRate > remainingCATimeMin, raise it
            // so <= 90g is assumed to take 3h, and 120g=4h
            remainingCATimeMin = Math.max(remainingCATimeMin, activeCOB / assumedCarbAbsorptionRate)
            val lastCarbAge = round((systemTime - lastCarbTime) / 60000.0)

            val fractionCOBAbsorbed = (activeCarbs - activeCOB) / activeCarbs
            remainingCATime = remainingCATimeMin + 1.5 * lastCarbAge / 60
            remainingCATime = round(remainingCATime, 1)
            //console.error(fractionCOBAbsorbed, remainingCATimeAdjustment, remainingCATime)
            consoleError.add("Last carbs " + lastCarbAge + "minutes ago; remainingCATime:" + remainingCATime + "hours;" + round(fractionCOBAbsorbed * 100) + "% carbs absorbed")
        }

        // calculate the number of carbs absorbed over remainingCATime hours at current CI
        // CI (mg/dL/5m) * (5m)/5 (m) * 60 (min/hr) * 4 (h) / 2 (linear decay factor) = total carb impact (mg/dL)
        val totalCI = Math.max(0.0, ci / 5 * 60 * remainingCATime / 2)
        // totalCI (mg/dL) / CSF (mg/dL/g) = total carbs absorbed (g)
        val totalCA = totalCI / csf
        val remainingCarbsCap: Int // default to 90
        remainingCarbsCap = min(90, profile.remainingCarbsCap)
        var remainingCarbs = max(0.0, activeCOB - totalCA)
        remainingCarbs = Math.min(remainingCarbsCap.toDouble(), remainingCarbs)
        // assume remainingCarbs will absorb in a /\ shaped bilinear curve
        // peaking at remainingCATime / 2 and ending at remainingCATime hours
        // area of the /\ triangle is the same as a remainingCIpeak-height rectangle out to remainingCATime/2
        // remainingCIpeak (mg/dL/5m) = remainingCarbs (g) * CSF (mg/dL/g) * 5 (m/5m) * 1h/60m / (remainingCATime/2) (h)
        val remainingCIpeak = remainingCarbs * csf * 5 / 60 / (remainingCATime / 2)
        // Was a throw. Nothing catches it, so the whole loop run was lost - no dose, no result.
        // Stop the run in a defined state instead.
        if (!remainingCIpeak.isFinite()) {
            consoleError.add("remainingCarbs=$remainingCarbs remainingCATime=$remainingCATime profile.remainingCarbsCap=${profile.remainingCarbsCap} csf=$csf")
            return abortNonFinite("remainingCIpeak=$remainingCIpeak", rT, currenttemp, basal, deliverAt)
        }
        //console.error(profile.min_5m_carbimpact,ci,totalCI,totalCA,remainingCarbs,remainingCI,remainingCATime);

        // calculate peak deviation in last hour, and slope from that to current deviation
        val slopeFromMaxDeviation = round(meal_data.slopeFromMaxDeviation, 2)
        // calculate lowest deviation in last hour, and slope from that to current deviation
        val slopeFromMinDeviation = round(meal_data.slopeFromMinDeviation, 2)
        // assume deviations will drop back down at least at 1/3 the rate they ramped up
        val slopeFromDeviations = Math.min(slopeFromMaxDeviation, -slopeFromMinDeviation / 3)
        //console.error(slopeFromMaxDeviation);

        val aci = 10
        //5m data points = g * (1U/10g) * (40mg/dL/1U) / (mg/dL/5m)
        // duration (in 5m data points) = COB (g) * CSF (mg/dL/g) / ci (mg/dL/5m)
        // limit cid to remainingCATime hours: the reset goes to remainingCI
        if (ci == 0.0) {
            // avoid divide by zero
            cid = 0.0
        } else {
            cid = min(remainingCATime * 60 / 5 / 2, Math.max(0.0, activeCOB * csf / ci))
        }
        val acid = max(0.0, activeCOB * csf / aci)
        // duration (hours) = duration (5m) * 5 / 60 * 2 (to account for linear decay)
        consoleError.add("Carb Impact: $ci mg/dL per 5m; CI Duration: ${round(cid * 5 / 60 * 2, 1)} hours; remaining CI (~2h peak): ${round(remainingCIpeak, 1)} mg/dL per 5m")
        //console.error("Accel. Carb Impact:",aci,"mg/dL per 5m; ACI Duration:",round(acid*5/60*2,1),"hours");

        var minIOBPredBG = 999.0
        var minCOBPredBG = 999.0
        var minUAMPredBG = 999.0
        var minGuardBG: Double
        var minCOBGuardBG = 999.0
        var minUAMGuardBG = 999.0
        var minIOBGuardBG = 999.0
        var minZTGuardBG = 999.0
        var minPredBG: Double
        var avgPredBG: Double
        var IOBpredBG: Double = eventualBG
        var maxIOBPredBG = bg
        var maxCOBPredBG = bg
        var maxUAMPredBG = bg
        var maxUAMPredBGMins = 0
        //var maxPredBG = bg;
        //var eventualPredBG = bg
        val lastIOBpredBG: Double
        var lastCOBpredBG: Double? = null
        var lastUAMpredBG: Double? = null
        //var lastZTpredBG: Int
        var UAMduration = 0.0
        var remainingCItotal = 0.0
        val remainingCIs = mutableListOf<Int>()
        val predCIs = mutableListOf<Int>()
        var UAMpredBG: Double? = null
        var COBpredBG: Double? = null
        var aCOBpredBG: Double?
        // Report once per call if any IOB tick has non-finite activity (or sens is NaN), so these
        // group in Crashlytics with a stack trace. NaN here propagates through the predictions into
        // minPredBG, insulinReq and the rate, and points to an upstream IOB/insulin-model bug.
        val firstBadIobTick = iobArray.firstOrNull {
            it.activity.isNaN() || it.iobWithZeroTemp?.activity?.isNaN() == true
        }
        if (firstBadIobTick != null || sens.isNaN()) {
            val msg = "Eating Now non-finite IOB inputs: " +
                "activity=${firstBadIobTick?.activity} " +
                "iobWithZeroTemp.activity=${firstBadIobTick?.iobWithZeroTemp?.activity} " +
                "sens=$sens"
            consoleError.add(msg)
            fabricPrivacy.logException(IllegalStateException(msg))
        }
        iobArray.forEach { iobTick ->
            //console.error(iobTick);
            val predBGI: Double = round((-iobTick.activity * sens * 5), 2)
            val IOBpredBGI: Double =
                if (dynIsfMode) round((-iobTick.activity * (1800 / (profile.TDD * (ln((max(IOBpredBGs[IOBpredBGs.size - 1], 39.0) / profile.insulinDivisor) + 1)))) * 5), 2)
                else predBGI
            iobTick.iobWithZeroTemp ?: error("iobTick.iobWithZeroTemp missing")
            val predZTBGI =
                if (dynIsfMode) round((-iobTick.iobWithZeroTemp!!.activity * (1800 / (profile.TDD * (ln((max(ZTpredBGs[ZTpredBGs.size - 1], 39.0) / profile.insulinDivisor) + 1)))) * 5), 2)
                else round((-iobTick.iobWithZeroTemp!!.activity * sens * 5), 2)
            val predUAMBGI =
                if (dynIsfMode) round((-iobTick.activity * (1800 / (profile.TDD * (ln((max(UAMpredBGs[UAMpredBGs.size - 1], 39.0) / profile.insulinDivisor) + 1)))) * 5), 2)
                else predBGI
            // for IOBpredBGs, predicted deviation impact drops linearly from current deviation down to zero
            // over 60 minutes (data points every 5m)
            val predDev: Double = ci * (1 - min(1.0, IOBpredBGs.size / (60.0 / 5.0)))
            IOBpredBG = IOBpredBGs[IOBpredBGs.size - 1] + IOBpredBGI + predDev
            // calculate predBGs with long zero temp without deviations
            val ZTpredBG = ZTpredBGs[ZTpredBGs.size - 1] + predZTBGI
            // for COBpredBGs, predicted carb impact drops linearly from current carb impact down to zero
            // eventually accounting for all carbs (if they can be absorbed over DIA)
            val predCI: Double = max(0.0, max(0.0, ci) * (1 - COBpredBGs.size / max(cid * 2, 1.0)))
            val predACI = max(0.0, max(0, aci) * (1 - COBpredBGs.size / max(acid * 2, 1.0)))
            // if any carbs aren't absorbed after remainingCATime hours, assume they'll absorb in a /\ shaped
            // bilinear curve peaking at remainingCIpeak at remainingCATime/2 hours (remainingCATime/2*12 * 5m)
            // and ending at remainingCATime h (remainingCATime*12 * 5m intervals)
            val intervals = Math.min(COBpredBGs.size.toDouble(), ((remainingCATime * 12) - COBpredBGs.size))
            val remainingCI = Math.max(0.0, intervals / (remainingCATime / 2 * 12) * remainingCIpeak)
            // Was a throw, same problem as remainingCIpeak above: uncaught, so the loop run vanished.
            if (!remainingCI.isFinite()) {
                consoleError.add("intervals=$intervals remainingCIpeak=$remainingCIpeak")
                return abortNonFinite("remainingCI=$remainingCI", rT, currenttemp, basal, deliverAt)
            }
            remainingCItotal += predCI + remainingCI
            remainingCIs.add(round(remainingCI))
            predCIs.add(round(predCI))
            //console.log(round(predCI,1)+"+"+round(remainingCI,1)+" ");
            COBpredBG = COBpredBGs[COBpredBGs.size - 1] + predBGI + min(0.0, predDev) + predCI + remainingCI
            aCOBpredBG = aCOBpredBGs[aCOBpredBGs.size - 1] + predBGI + min(0.0, predDev) + predACI
            // for UAMpredBGs, predicted carb impact drops at slopeFromDeviations
            // calculate predicted CI from UAM based on slopeFromDeviations
            val predUCIslope = max(0.0, uci + (UAMpredBGs.size * slopeFromDeviations))
            // if slopeFromDeviations is too flat, predicted deviation impact drops linearly from
            // current deviation down to zero over 3h (data points every 5m)
            val predUCImax = max(0.0, uci * (1 - UAMpredBGs.size / max(3.0 * 60 / 5, 1.0)))
            //console.error(predUCIslope, predUCImax);
            // predicted CI from UAM is the lesser of CI based on deviationSlope or DIA
            val predUCI = min(predUCIslope, predUCImax)
            if (predUCI > 0) {
                //console.error(UAMpredBGs.length,slopeFromDeviations, predUCI);
                UAMduration = round((UAMpredBGs.size + 1) * 5 / 60.0, 1)
            }
            UAMpredBG = UAMpredBGs[UAMpredBGs.size - 1] + predUAMBGI + min(0.0, predDev) + predUCI
            //console.error(predBGI, predCI, predUCI);
            // truncate all BG predictions at 4 hours
            if (IOBpredBGs.size < 48) IOBpredBGs.add(IOBpredBG)
            if (COBpredBGs.size < 48) COBpredBGs.add(COBpredBG)
            if (aCOBpredBGs.size < 48) aCOBpredBGs.add(aCOBpredBG)
            if (UAMpredBGs.size < 48) UAMpredBGs.add(UAMpredBG)
            if (ZTpredBGs.size < 48) ZTpredBGs.add(ZTpredBG)
            // calculate minGuardBGs without a wait from COB, UAM, IOB predBGs
            if (COBpredBG < minCOBGuardBG) minCOBGuardBG = round(COBpredBG).toDouble()
            if (UAMpredBG < minUAMGuardBG) minUAMGuardBG = round(UAMpredBG).toDouble()
            if (IOBpredBG < minIOBGuardBG) minIOBGuardBG = IOBpredBG
            if (ZTpredBG < minZTGuardBG) minZTGuardBG = round(ZTpredBG, 0)

            // set minPredBGs starting when currently-dosed insulin activity will peak
            // look ahead 60m (regardless of insulin type) so as to be less aggressive on slower insulins
            // add 30m to allow for insulin delivery (SMBs or temps)
            val insulinPeakTime = 90
            val insulinPeak5m = (insulinPeakTime / 60.0) * 12.0
            //console.error(insulinPeakTime, insulinPeak5m, profile.insulinPeakTime, profile.curve);

            // wait 90m before setting minIOBPredBG
            if (IOBpredBGs.size > insulinPeak5m && (IOBpredBG < minIOBPredBG)) minIOBPredBG = round(IOBpredBG, 0)
            if (IOBpredBG > maxIOBPredBG) maxIOBPredBG = IOBpredBG
            // wait 85-105m before setting COB and 60m for UAM minPredBGs
            if ((cid != 0.0 || remainingCIpeak > 0) && COBpredBGs.size > insulinPeak5m && (COBpredBG < minCOBPredBG)) minCOBPredBG = round(COBpredBG, 0)
            if ((cid != 0.0 || remainingCIpeak > 0) && COBpredBG > maxIOBPredBG) maxCOBPredBG = COBpredBG
            if (enableUAM && UAMpredBGs.size > 12 && (UAMpredBG < minUAMPredBG)) minUAMPredBG = round(UAMpredBG, 0)
            // if (enableUAM && UAMpredBG!! > maxIOBPredBG) maxUAMPredBG = UAMpredBG!!
            if (enableUAM && UAMpredBG > maxUAMPredBG) {
                maxUAMPredBG = UAMpredBG // set the max UAM prediction
                maxUAMPredBGMins = UAMpredBGs.size * 5 // set the max UAM prediction time
            }
        }
        // set eventualBG to include effect of carbs
        //console.error("PredBGs:",JSON.stringify(predBGs));
        if (activeCOB > 0) {
            consoleError.add("predCIs (mg/dL/5m):" + predCIs.joinToString(separator = " "))
            consoleError.add("remainingCIs:      " + remainingCIs.joinToString(separator = " "))
        }
        rT.predBGs = Predictions()
        IOBpredBGs = IOBpredBGs.map { round(min(401.0, it.coerceAtLeastFinite(39.0)), 0) }.toMutableList()
        for (i in IOBpredBGs.size - 1 downTo 13) {
            if (IOBpredBGs[i - 1] != IOBpredBGs[i]) break
            else IOBpredBGs.removeAt(IOBpredBGs.lastIndex)
        }
        rT.predBGs?.IOB = IOBpredBGs.map { it.toInt() }
        lastIOBpredBG = round(IOBpredBGs[IOBpredBGs.size - 1]).toDouble()
        ZTpredBGs = ZTpredBGs.map { round(min(401.0, it.coerceAtLeastFinite(39.0)), 0) }.toMutableList()
        for (i in ZTpredBGs.size - 1 downTo 7) {
            // stop displaying ZTpredBGs once they're rising and above target
            if (ZTpredBGs[i - 1] >= ZTpredBGs[i] || ZTpredBGs[i] <= target_bg) break
            else ZTpredBGs.removeAt(ZTpredBGs.lastIndex)
        }
        rT.predBGs?.ZT = ZTpredBGs.map { it.toInt() }
        if (activeCOB > 0) {
            aCOBpredBGs = aCOBpredBGs.map { round(min(401.0, it.coerceAtLeastFinite(39.0)), 0) }.toMutableList()
            for (i in aCOBpredBGs.size - 1 downTo 13) {
                if (aCOBpredBGs[i - 1] != aCOBpredBGs[i]) break
                else aCOBpredBGs.removeAt(aCOBpredBGs.lastIndex)
            }
        }
        if (activeCOB > 0 && (ci > 0 || remainingCIpeak > 0)) {
            COBpredBGs = COBpredBGs.map { round(min(401.0, it.coerceAtLeastFinite(39.0)), 0) }.toMutableList()
            for (i in COBpredBGs.size - 1 downTo 13) {
                if (COBpredBGs[i - 1] != COBpredBGs[i]) break
                else COBpredBGs.removeAt(COBpredBGs.lastIndex)
            }
            rT.predBGs?.COB = COBpredBGs.map { it.toInt() }
            lastCOBpredBG = COBpredBGs[COBpredBGs.size - 1]
            eventualBG = max(eventualBG, round(COBpredBGs[COBpredBGs.size - 1], 0))
        }
        if (ci > 0 || remainingCIpeak > 0) {
            if (enableUAM) {
                UAMpredBGs = UAMpredBGs.map { round(min(401.0, it.coerceAtLeastFinite(39.0)), 0) }.toMutableList()
                for (i in UAMpredBGs.size - 1 downTo 13) {
                    if (UAMpredBGs[i - 1] != UAMpredBGs[i]) break
                    else UAMpredBGs.removeAt(UAMpredBGs.lastIndex)
                }
                rT.predBGs?.UAM = UAMpredBGs.map { it.toInt() }
                lastUAMpredBG = UAMpredBGs[UAMpredBGs.size - 1]
                eventualBG = max(eventualBG, round(UAMpredBGs[UAMpredBGs.size - 1], 0))
            }

            // set eventualBG based on COB or UAM predBGs
            rT.eventualBG = eventualBG
        }

        consoleError.add("UAM Impact: $uci mg/dL per 5m; UAM Duration: $UAMduration hours")
        consoleLog.add("EventualBG is $eventualBG ;")

        // UAM+ CONFIDENCE: This high-confidence check authorizes the algorithm to use maxUAMPredBG for insulinReq
        // Determine the allowed UAM prediction window based on the Eating Now state
        val allowedUAMRange = when {
            ENWActive -> 15 until 180 // Deep look-ahead while eating
            peakIOBmins == null || peakIOBmins < 0 -> 15 until 90                 // no future peak (past or none)
            peakIOBmins == 0                        -> 45 until 90                 // riding now
            else                                    -> (peakIOBmins + 16) until 90 // future (positive)
        }

        // CERTAIN RISE: high, well above threshold (+25%), still climbing, and the active
        // insulin has had its fair chance — 40m patience while the wave is live (>60%),
        // 15m once spent. Persistence route into UAMplusConfidence for steady climbs.
        val certaintyMins = if (relativeActivityPct  > 60) 40 else 15
        val isPersistentRise = highBGthresholdActive && isNotFalling && !isShortTermStable &&
            bg > enConfig.highBGthreshold * 1.25 &&
            enConfig.minutesHigh >= certaintyMins

        val UAMplusConfidence = UAMplusEnabled && minUAMPredBG < 999 && ENActive && when {
            // High and still rising after the active insulin has had time to work —
            // the rise has outlasted the wave, so more insulin is certainly needed
            isPersistentRise -> true

            // Within ENW: BG accelerating and UAM predicts a further rise
            ENWActive && deltaFastUp && maxUAMPredBG > bg &&
                maxUAMPredBGMins in allowedUAMRange -> true

            // Outside ENW: BG accelerating above target and UAM predicts a
            // significant rise (15% above current, or any rise when already well above target)
            bg > target_bg && deltaFastUp && maxUAMPredBGMins in allowedUAMRange &&
                (maxUAMPredBG > bg * 1.15 || (bg > target_bg * 1.3 && maxUAMPredBG > bg)) -> true

            else -> false
        }

        // variables for allowing some overrides
        val resistanceGain = (1.0 + 0.20 * (enConfig.minutesHigh / 60.0)).coerceIn(1.0, profile.autosens_max)
        val highRangeHours = enConfig.insulinPeakMins * 3 / 2 / 60.0   // 1.5 × insulin peak, in hours ≈ 1.87 for Novorapid peak 75
        // Resistance IOB cap. The budget is compared with insulin on board, not with recent delivery,
        // so a zero temp cannot refund it and repeated doses cannot stack past it.
        // IOB that a plain correction to target needs. Uses the weaker ISF, so the cap assumes insulin works fully.
        val correctionIOB = max(0.0, bg - max(target_bg, enConfig.normalTargetBG)) / max(sens, profile.sens)
        // Extra IOB accepted above that: about what a zero temp can take back. Smaller overnight (EN off).
        // resistanceGain does not raise it: the gain only makes dosing faster.
        val resistanceBudget = profile.current_basal * (if (ENActive) highRangeHours else 1.0)
        val resistanceBudgetUsed = max(0.0, iob_data.iob - correctionIOB)   // IOB above a plain correction
        val resistanceBudgetLeft = max(0.0, resistanceBudget - resistanceBudgetUsed)
        val isBasalDeficit = resistanceBudgetLeft > 0.0
        val isHighTempSet = profile.temptargetSet && target_bg > enConfig.normalTargetBG
        val isAuthorisedMealRise = ENWActive && !isHighTempSet && (UAMplusConfidence || isPrebolusing || deltaFastUp)
        // No peak gate here: the IOB cap above is what limits resistance dosing.
        val isAuthorisedResistance = isStuckHigh && isBasalDeficit && !isHighTempSet && !ENWActive

        // Fasting: EN is on but nothing was eaten today (no ENW, meal carbs or meal bolus since the start time).
        // A rise now is most likely a waking rise (hormones), not food. It stops by itself, often before the insulin peaks.
        val isFasting = ENActive && !ENWActive && enConfig.ENFirstMeal == null
        // With the setting on, a fasting rise is dosed carefully: IOB prediction only, no negative IOB, profile ISF.
        // A long high still gets the resistance path, so illness or a bad site is not held back.
        val isFastingRule = isFasting && enConfig.FastingRise && !isAuthorisedResistance && !isPrebolusing

        // The predictions above are clamped to [39, 401], but a non-finite tick escapes that clamp
        // and reaches here. rT.eventualBG is stored and uploaded, and predBGs are written with
        // toInt() where NaN becomes 0 (a 0 mg/dL predicted BG). Stop the run rather than dose on it.
        if (!eventualBG.isFinite()) return abortNonFinite("eventualBG=$eventualBG", rT, currenttemp, basal, deliverAt)

        minIOBPredBG = minIOBPredBG.coerceAtLeastFinite(39.0)
        minCOBPredBG = minCOBPredBG.coerceAtLeastFinite(39.0)
        minUAMPredBG = minUAMPredBG.coerceAtLeastFinite(39.0)
        minPredBG = round(minIOBPredBG, 0)

        var minPredBGEN = if (isAuthorisedMealRise || isAuthorisedResistance)
            max(minPredBG, round(max(minIOBPredBG, minUAMPredBG), 0))
        else minPredBG

        // Dynamic ISF
        var future_sens = profile.sens // start with profile ISF
        val fSensBG = min(minPredBGEN, bg)
        if (dynIsfMode && !useISFscaler) {
            if (bg > target_bg && glucose_status.delta < 3 && glucose_status.delta > -3 && glucose_status.shortAvgDelta > -3 && glucose_status.shortAvgDelta < 3 && eventualBG > target_bg && eventualBG < bg) {
                future_sens = (1800 / (ln((((fSensBG * 0.5) + (bg * 0.5)) / profile.insulinDivisor) + 1) * profile.TDD))
                future_sens = round(future_sens, 1)
                consoleLog.add("Future state sensitivity is $future_sens based on eventual and current bg due to flat glucose level above target")
                rT.reason.append("Dosing sensitivity: " + convert_bg(future_sens) + " using eventual BG;")
            } else if (glucose_status.delta > 0 && eventualBG > target_bg || eventualBG > bg) {
                future_sens = (1800 / (ln((bg / profile.insulinDivisor) + 1) * profile.TDD))
                future_sens = round(future_sens, 1)
                consoleLog.add("Future state sensitivity is $future_sens using current bg due to small delta or variation")
                rT.reason.append("Dosing sensitivity: " + convert_bg(future_sens) + " using current BG;")
            } else {
                future_sens = (1800 / (ln((fSensBG / profile.insulinDivisor) + 1) * profile.TDD))
                future_sens = round(future_sens, 1)
                consoleLog.add("Future state sensitivity is $future_sens based on eventual bg due to -ve delta")
                rT.reason.append("Dosing sensitivity: " + convert_bg(future_sens) + " using eventual BG;")
            }
        }

        // activeCarbs can drop to 0 while activeCOB is still > 0 (slow or stalled absorption), and
        // activeCOB / 0 is Infinity, which made avgPredBG below Infinity - Infinity = NaN and spread
        // the NaN into minPredBG -> insulinReq -> rate. Fall back to 0.0, the same choice the no-carb
        // branch of minGuardBG makes.
        val fractionCarbsLeft = if (activeCarbs > 0.0) activeCOB / activeCarbs else 0.0
        // if we have COB and UAM is enabled, average both
        if (minUAMPredBG < 999 && minCOBPredBG < 999) {
            // weight COBpredBG vs. UAMpredBG based on how many carbs remain as COB
            avgPredBG = round((1 - fractionCarbsLeft) * UAMpredBG!! + fractionCarbsLeft * COBpredBG!!, 0)
            // if UAM is disabled, average IOB and COB
        } else if (minCOBPredBG < 999) {
            avgPredBG = round((IOBpredBG + COBpredBG!!) / 2.0, 0)
            // if we have UAM but no COB, average IOB and UAM
        } else if (minUAMPredBG < 999) {
            avgPredBG = round((IOBpredBG + UAMpredBG!!) / 2.0, 0)
        } else {
            avgPredBG = round(IOBpredBG, 0)
        }
        // if avgPredBG is below minZTGuardBG, bring it up to that level
        if (minZTGuardBG > avgPredBG) {
            avgPredBG = minZTGuardBG
        }

        // if we have both minCOBGuardBG and minUAMGuardBG, blend according to fractionCarbsLeft
        if ((cid > 0.0 || remainingCIpeak > 0)) {
            if (enableUAM) {
                minGuardBG = fractionCarbsLeft * minCOBGuardBG + (1 - fractionCarbsLeft) * minUAMGuardBG
            } else {
                minGuardBG = minCOBGuardBG
            }
        } else if (enableUAM) {
            minGuardBG = minUAMGuardBG
        } else {
            minGuardBG = minIOBGuardBG
        }
        minGuardBG = round(minGuardBG, 0)
        // A non-finite minGuardBG is worse than a wrong number: every guard that reads it is a "<"
        // comparison, false for NaN, so it would silently switch off both the SMB suppression and the
        // predictive low-glucose suspend below - and still look finite afterwards. Stop the run.
        if (!minGuardBG.isFinite()) return abortNonFinite("minGuardBG=$minGuardBG", rT, currenttemp, basal, deliverAt)
        //console.error(minCOBGuardBG, minUAMGuardBG, minIOBGuardBG, minGuardBG);

        // EN-trusted guard, mirroring minPredBGEN: while genuinely stuck-high with budget unused
        // (IOB not above a plain correction), a low prediction is deviation/UAM fiction — lift the guard to the
        // least-pessimistic real sub-prediction. Gated on budget; never applied to an actual low.
        val minGuardBGEN = if (isAuthorisedResistance && resistanceBudgetUsed <= 0.0)
            max(minGuardBG, round(max(minIOBGuardBG, minUAMGuardBG), 0))
        else minGuardBG

        var minZTUAMPredBG = minUAMPredBG
        // if minZTGuardBG is below threshold, bring down any super-high minUAMPredBG by averaging
        // this helps prevent UAM from giving too much insulin in case absorption falls off suddenly
        if (minZTGuardBG < threshold) {
            minZTUAMPredBG = (minUAMPredBG + minZTGuardBG) / 2.0
            // if minZTGuardBG is between threshold and target, blend in the averaging
        } else if (minZTGuardBG < target_bg) {
            // target 100, threshold 70, minZTGuardBG 85 gives 50%: (85-70) / (100-70)
            val blendPct = (minZTGuardBG - threshold) / (target_bg - threshold)
            val blendedMinZTGuardBG = minUAMPredBG * blendPct + minZTGuardBG * (1 - blendPct)
            minZTUAMPredBG = (minUAMPredBG + blendedMinZTGuardBG) / 2.0
            //minZTUAMPredBG = minUAMPredBG - target_bg + minZTGuardBG;
            // if minUAMPredBG is below minZTGuardBG, bring minUAMPredBG up by averaging
            // this allows more insulin if lastUAMPredBG is below target, but minZTGuardBG is still high
        } else if (minZTGuardBG > minUAMPredBG) {
            minZTUAMPredBG = (minUAMPredBG + minZTGuardBG) / 2.0
        }
        minZTUAMPredBG = round(minZTUAMPredBG, 0)
        //console.error("minUAMPredBG:",minUAMPredBG,"minZTGuardBG:",minZTGuardBG,"minZTUAMPredBG:",minZTUAMPredBG);
        // if any carbs have been entered recently
        if (activeCarbs != 0.0) {

            // if UAM is disabled, use max of minIOBPredBG, minCOBPredBG
            if (!enableUAM && minCOBPredBG < 999) {
                minPredBG = round(max(minIOBPredBG, minCOBPredBG), 0)
                // if we have COB, use minCOBPredBG, or blendedMinPredBG if it's higher
            } else if (minCOBPredBG < 999) {
                // calculate blendedMinPredBG based on how many carbs remain as COB
                val blendedMinPredBG = fractionCarbsLeft * minCOBPredBG + (1 - fractionCarbsLeft) * minZTUAMPredBG
                // if blendedMinPredBG > minCOBPredBG, use that instead
                minPredBG = round(max(minIOBPredBG, max(minCOBPredBG, blendedMinPredBG)), 0)
                // if carbs have been entered, but have expired, use minUAMPredBG
            } else if (enableUAM) {
                minPredBG = minZTUAMPredBG
            } else {
                minPredBG = minGuardBG
            }
            // in pure UAM mode, use the higher of minIOBPredBG,minUAMPredBG
        } else if (enableUAM) {
            minPredBG = round(max(minIOBPredBG, minZTUAMPredBG), 0)
        }
        // make sure minPredBG isn't higher than avgPredBG
        minPredBG = min(minPredBG, avgPredBG)
        // Final defensive guard: minPredBG can still be NaN if the chain above poisoned it, and
        // min(...) propagates NaN. Pin to the floor so insulinReq / rT.insulinReq stay finite.
        if (!minPredBG.isFinite()) minPredBG = 39.0

        // Decide which BG value to use based on the delta for the insulinReq later
        val insulinReqBG = when {
            // Fasting rise: IOB prediction only, without the UAM projection, and never above the AAPS BG
            isFastingRule -> minOf(minPredBG, eventualBG, minIOBPredBG, lastIOBpredBG)

            // No ENW-IOB remaining and slowing so less aggressive prediction
            ENWNetIOBExceeded                  -> min(minPredBG, eventualBG)   // over budget: use AAPS safety until more insulin clearly needed

            // UAM++ accelerating BG rise with UAM peaking after IOB peak ⇈✓
            UAMplusConfidence && ENWActive -> max(maxUAMPredBG, eventualBG)   // eventualBG carries the declared meal (vCOB)
            UAMplusConfidence              -> max(eventualBG, bg)                 // post-window certainty: IOB-aware, no naive peak

            // Authorised meal rise condition is met
            isAuthorisedMealRise -> max(bg, eventualBG)

            // Flat/Stubborn High: Use current BG or eventualBG for  ⎺⎺→ 15m and ⎺⎺→ 40m
            isAuthorisedResistance ->  max(bg, eventualBG)
            isStuckHigh ->  (min(minPredBG, bg) + bg) * 0.5

            // UAM+ accelerating BG rise without prediction factors ⇈
            deltaFastUp -> (minPredBG + bg + eventualBG) / 3

            // any other rise stick to current BG for scaling ↗
            glucose_status.delta > 4 && eventualBG > target_bg -> (minPredBG + bg) * 0.5

            // Standard AAPS safety: Includes dropping or recovering safety ↘ → ⇊
            else -> min(minPredBG, eventualBG)
        }

        // The strongest ISF any EN scaling may reach
        val minSafeIsf = profile.sens * 0.4

        // ISF Scaling similar to dynamic ISF but using profile target BG ISF as the anchor
        fun scaledIsf(forBg: Double): Double {
            // Prevent divide-by-zero or math errors with extremely low BGs
            val safeBG = max(40.0, forBg)
            val insVal = profile.insulinDivisor
            // The base ISF from the normal log curve
            val baseAdaptiveISF = (profile.sens / ln((safeBG / insVal) + 1.0)) * ln((target_bg / insVal) + 1.0)
            // Prevent the algorithm from giving you too much or too little insulin
            return round(baseAdaptiveISF.coerceIn(minSafeIsf, profile.sens * 1.5), 1)
        }
        if (useISFscaler && !isHighTempSet) future_sens = scaledIsf(insulinReqBG)

        // make ISF stronger when resistant, but never stronger than the safe floor
        if (isAuthorisedResistance) future_sens = max(min(sens, future_sens) / resistanceGain, minSafeIsf)

        // Fasting rise: no stronger ISF for a rise that is not food
        if (isFastingRule) future_sens = sens


        consoleLog.add("minPredBG: $minPredBG minIOBPredBG: $minIOBPredBG minZTGuardBG: $minZTGuardBG")
        if (minCOBPredBG < 999) {
            consoleLog.add(" minCOBPredBG: $minCOBPredBG")
        }
        if (minUAMPredBG < 999) {
            consoleLog.add(" minUAMPredBG: $minUAMPredBG")
        }
        consoleError.add(" avgPredBG: $avgPredBG COB: ${activeCOB} / ${activeCarbs}")
        // But if the COB line falls off a cliff, don't trust UAM too much:
        // use maxCOBPredBG if it's been set and lower than minPredBG
        if (maxCOBPredBG > bg) {
            minPredBG = min(minPredBG, maxCOBPredBG)
        }

        // Hold the EN trusted prediction as a floor over the recomputed minPredBG
        minPredBGEN = if (isAuthorisedMealRise || isAuthorisedResistance) max(minPredBGEN, minPredBG) else minPredBG

        rT.COB = meal_data.mealCOB
        rT.IOB = iob_data.iob

        val deltaText = when {
            deltaFastUp && deltaPctS >= 1.0 -> "⇈"                           // fast up AND accelerating
            deltaFastUp                     -> "↑"                           // fast up, not accelerating
            glucose_status.delta < -9.0     -> "⇊"                           // fast down
            // flat-high detail (duration, budget used/cap, resistance gain) is carried by the • EN note now,
            // so no ⎺→ glyph here — fall through to the plain delta arrow.
            glucose_status.delta >  1.5     -> "↗"                           // mild up
            glucose_status.delta < -1.5     -> "↘"                           // mild down
            else                            -> "→"                           // flat
        }.let { base ->
            if (UAMplusConfidence) "$base+" else base                        // + = UAM+ confidence
        }.let { base ->
            val authorised = isAuthorisedMealRise && minGuardBGEN >= threshold   // resistance signals itself via the • EN: Resistance note, so no ✓
            val restricted =
                (isRestrictedENW && (isAuthorisedResistance || UAMplusConfidence)) ||    // post-grace resistance budget
                (ENWActive && enConfig.ENWNetIOBRemaining == 0.0) ||                     // in-window ENW stake exhausted (both prefs)
                iob_data.iob >= max_iob                                                  // global max_iob ceiling
            when {
                restricted -> "$base⊘"   // delivery capped — post-grace budget OR over the ENW stake
                authorised -> "$base✓"
                else       -> base
            }
        }

        rT.reason.apply {
            append("Delta: ${convert_bg(glucose_status.delta)} $deltaPctS/$deltaPctL $deltaText, ")
            append("COB: ${round(realCOB, 1).withoutZeros()}, ")
            if (vCOB > 0.0) append("vCOB: ${round(vCOB, 0).withoutZeros()}, ")
            append("Dev: ${convert_bg(deviation.toDouble())}, ")
            append("BGI: ${convert_bg(bgi)}, ")
            // original=dosing ISF shown inline every cycle; the • EN note just names the decisive reason
            append("ISF: ${convert_bg(sens)}→${convert_bg(future_sens)}, ")
            append("CR: ${round(profile.carb_ratio, 2).withoutZeros()}, ")
            append("Target: ${convert_bg(target_bg)}, ")
            append("minPredBG: ${convert_bg(minPredBG)}")
            if (minPredBGEN != minPredBG) append("→${convert_bg(minPredBGEN)}")
            append(", ")
            append("minGuardBG: ${convert_bg(minGuardBG)}")
            if (minGuardBGEN != minGuardBG) append("→${convert_bg(minGuardBGEN)}")
            append(", ")
            append("IOBpredBG: ${convert_bg(lastIOBpredBG)}")
        }
        if (lastCOBpredBG != null) {
            rT.reason.append(", COBpredBG " + convert_bg(lastCOBpredBG.toDouble()))
        }
        if (lastUAMpredBG != null) {
            rT.reason.append(", UAMpredBG " + convert_bg(lastUAMpredBG.toDouble()))
            maxUAMPredBG?.let { bgValue ->
                rT.reason.append("^${convert_bg(bgValue)}@${maxUAMPredBGMins}m")
            }
        }
        rT.reason.append("; ")

        // Eating Now Reason
        // EN state, which also holds the ENW status:
        //   Off, Fasting (what started EN, e.g. "steps 04:32"),
        //   Eating (ENW running: run time/duration and profile scale, e.g. "26/90m @ 1.15x"),
        //   Eaten (how long ago the last ENW ended, or the first meal when no ENW ended today).
        // "Eating" uses the same ENWActive check as the dosing, so the label matches the dosing mode.
        val enwRunning = "${enConfig.ENWRunTime}/${enConfig.ENWDuration}m @ ${enConfig.enwProfileScalePct}x"
        val enState = when {
            !enConfig.ENActive && ENWActive -> "Off (ENW $enwRunning)"
            !enConfig.ENActive              -> "Off"
            ENWActive                       -> "Eating ($enwRunning)"
            ENWEndedAgoMins > 0             -> "Eaten (ENW ended ${ENWEndedAgoMins}m ago)"
            enConfig.ENFirstMeal != null    -> "Eaten (${enConfig.ENFirstMeal})"
            enConfig.ENStartCause != null   -> "Fasting (${enConfig.ENStartCause})"
            else                            -> "Fasting"
        }
        rT.reason.append("EN: $enState, ")

        // Phone steps since the most recent EN start time (only when step counting is on)
        enConfig.stepsSinceStart?.let { rT.reason.append(if (it < 0) "Steps: n/a, " else "Steps: $it, ") }

        // show ENWIOB if it meets the threshold
        if (enConfig.ENWNetIOB > 0 || ENWActive && enConfig.ENWNetIOBMax > 0) {
            rT.reason.append("ENW-IOB: ${enConfig.ENWNetIOB}/${enConfig.ENWNetIOBMax}, ")
        }

        // show peakIOBmins and relativeActivityPct
        rT.reason.append("PeakIOB: ")
        rT.reason.append(when (peakIOBmins) {
            null -> "None"
            0 -> "Now"
            else -> "${peakIOBmins}m"
        })
        rT.reason.append(" ${relativeActivityPct }%,")

        // use naive_eventualBG if above 40, but switch to minGuardBG if both eventualBGs hit floor of 39
        var carbsReqBG = naive_eventualBG
        if (carbsReqBG < 40) {
            carbsReqBG = min(minGuardBG, carbsReqBG)
        }
        var bgUndershoot: Double = threshold - carbsReqBG
        // calculate how long until COB (or IOB) predBGs drop below min_bg
        var minutesAboveMinBG = 240
        var minutesAboveThreshold = 240
        if (activeCOB > 0 && (ci > 0 || remainingCIpeak > 0)) {
            for (i in COBpredBGs.indices) {
                //console.error(COBpredBGs[i], min_bg);
                if (COBpredBGs[i] < min_bg) {
                    minutesAboveMinBG = 5 * i
                    break
                }
            }
            for (i in COBpredBGs.indices) {
                //console.error(COBpredBGs[i], threshold);
                if (COBpredBGs[i] < threshold) {
                    minutesAboveThreshold = 5 * i
                    break
                }
            }
        } else {
            for (i in IOBpredBGs.indices) {
                //console.error(IOBpredBGs[i], min_bg);
                if (IOBpredBGs[i] < min_bg) {
                    minutesAboveMinBG = 5 * i
                    break
                }
            }
            for (i in IOBpredBGs.indices) {
                //console.error(IOBpredBGs[i], threshold);
                if (IOBpredBGs[i] < threshold) {
                    minutesAboveThreshold = 5 * i
                    break
                }
            }
        }

        if (enableSMB && minGuardBGEN < threshold && !isAuthorisedMealRise && !UAMplusConfidence) { // when prebolusing or high-rising allow SMB
            consoleError.add("minGuardBG ${convert_bg(minGuardBG)} projected below ${convert_bg(threshold)} - disabling SMB")
            //rT.reason += "minGuardBG "+minGuardBG+"<"+threshold+": SMB disabled; ";
            enableSMB = false
        }
        if (maxDelta > 0.20 * bg && !isAuthorisedMealRise) { // when prebolusing allow SMB
            consoleError.add("maxDelta ${convert_bg(maxDelta)} > 20% of BG ${convert_bg(bg)} - disabling SMB")
            rT.reason.append("maxDelta " + convert_bg(maxDelta) + " > 20% of BG " + convert_bg(bg) + ": SMB disabled; ")
            enableSMB = false
        }

        consoleError.add("BG projected to remain above ${convert_bg(min_bg)} for $minutesAboveMinBG minutes")
        if (minutesAboveThreshold < 240 || minutesAboveMinBG < 60) {
            consoleError.add("BG projected to remain above ${convert_bg(threshold)} for $minutesAboveThreshold minutes")
        }
        // include at least minutesAboveThreshold worth of zero temps in calculating carbsReq
        // always include at least 30m worth of zero temp (carbs to 80, low temp up to target)
        val zeroTempDuration = minutesAboveThreshold
        // BG undershoot, minus effect of zero temps until hitting min_bg, converted to grams, minus COB
        val zeroTempEffectDouble = profile.current_basal * sens * zeroTempDuration / 60
        // don't count the last 25% of COB against carbsReq
        // real carbs only: vCOB is food that may not come, so it must not hide a need for rescue carbs
        val COBforCarbsReq = max(0.0, realCOB - 0.25 * realCarbs)
        val carbsReq = round(((bgUndershoot - zeroTempEffectDouble) / csf - COBforCarbsReq))
        val zeroTempEffect = round(zeroTempEffectDouble)
        consoleError.add("naive_eventualBG: $naive_eventualBG bgUndershoot: $bgUndershoot zeroTempDuration $zeroTempDuration zeroTempEffect: $zeroTempEffect carbsReq: $carbsReq")
        if (carbsReq >= profile.carbsReqThreshold && minutesAboveThreshold <= 45) {
            rT.carbsReq = carbsReq
            rT.carbsReqWithin = minutesAboveThreshold
            rT.reason.append("$carbsReq add\'l carbs req w/in ${minutesAboveThreshold}m; ")
        }

        // Hold basal at a high BG. The predicted low below comes mostly from insulin on board: with no COB,
        // UAM expects the rise to stop soon. While BG is above the high BG threshold and the prediction itself
        // stays above the LGS threshold for the insulin peak + 15m or more, there is time to react on a later run.
        // So keep the scheduled basal (no zero or low temp, no SMB) instead of taking insulin away now.
        // Every run checks again: a real fall makes minutesAboveThreshold shorter, and then the normal LGS runs.
        // Safeguards, each one falls back to stock:
        // - EN must be on: no hold overnight, with a high temp target or before EN has started.
        // - No hold in a steady fall: 5 or more of the last 6 five-minute steps falling. One or two sharp
        //   drops do not count, because those are often followed by a flat high.
        // - No hold when a reading is missing in the last 30 minutes (fallingSteps30m is null).
        val holdBasalMins = enConfig.insulinPeakMins + HOLD_BASAL_PEAK_MARGIN_MINS
        val fallingSteps30m = enConfig.fallingSteps30m
        val isHoldBasalTime = highBGthresholdActive && minutesAboveThreshold >= holdBasalMins
        val isSteadyFall = fallingSteps30m == null || fallingSteps30m >= HOLD_BASAL_MAX_FALLING_STEPS
        val isHoldBasal = isHoldBasalTime && ENActive && !isSteadyFall
        // Tell why a hold was not used, so real loop runs can be checked
        fun noHoldReason() {
            if (!isHoldBasalTime || isHoldBasal) return
            val why = when {
                !ENActive              -> "EN off"
                fallingSteps30m == null -> "BG data missing"
                else                   -> "falling $fallingSteps30m/6"
            }
            rT.reason.append(", no hold basal ($why)")
        }
        fun holdBasal(separator: String = ", but "): RT {
            rT.reason.append("${separator}BG high and predicted above ${convert_bg(threshold)} for ${minutesAboveThreshold}m, falling ${fallingSteps30m}/6: keep basal")
            val result = if (currenttemp.duration > 15 && round_basal(basal) == round_basal(currenttemp.rate)) {
                rT.reason.append(", temp ${currenttemp.rate} ~ req ${round(basal, 2).withoutZeros()}U/hr. ")
                rT
            } else {
                rT.reason.append("; setting current basal of ${round(basal, 2)} as temp. ")
                setTempBasal(basal, 30, profile, rT, currenttemp)
            }
            result.reason.append("  • EN: Hold basal")
            return result
        }

        // don't low glucose suspend if IOB is already super negative and BG is rising faster than predicted
        if (bg < threshold && iob_data.iob < -profile.current_basal * 20 / 60 && minDelta > 0 && minDelta > expectedDelta) {
            rT.reason.append("IOB ${iob_data.iob} < ${round(-profile.current_basal * 20 / 60, 2)}")
            rT.reason.append(" and minDelta ${convert_bg(minDelta)} > expectedDelta ${convert_bg(expectedDelta)}; ")
            // predictive low glucose suspend mode: BG is / is projected to be < threshold
            // Standard LGS logic only runs if NO authorisation is active
        } else if ((bg < threshold || minGuardBGEN < threshold) && !ENWActive) {
            rT.reason.append("minGuardBG " + convert_bg(minGuardBG) + " < " + convert_bg(threshold))
            if (isHoldBasal) return holdBasal()
            noHoldReason()
            bgUndershoot = target_bg - minGuardBG
            val worstCaseInsulinReq = bgUndershoot / sens
            var durationReq = round(60 * worstCaseInsulinReq / profile.current_basal)
            durationReq = round(durationReq / 30.0) * 30
            // always set a 30-120m zero temp (oref0-pump-loop will let any longer SMB zero temp run)
            durationReq = min(120, max(30, durationReq))
            return setTempBasal(0.0, durationReq, profile, rT, currenttemp)
        }

        // if not in LGS mode, cancel temps before the top of the hour to reduce beeping/vibration
        // console.error(profile.skip_neutral_temps, rT.deliverAt.getMinutes());
        val minutes = Instant.ofEpochMilli(rT.deliverAt!!).atZone(ZoneId.systemDefault()).toLocalDateTime().minute
        if (profile.skip_neutral_temps && minutes >= 55) {
            rT.reason.append("; Canceling temp at " + minutes + "m past the hour. ")
            return setTempBasal(0.0, 0, profile, rT, currenttemp)
        }

        if (eventualBG < min_bg && !isAuthorisedMealRise && !UAMplusConfidence && !isAuthorisedResistance) { // if eventual BG is below target, but not prebolusing or high-rising
            rT.reason.append("Eventual BG ${convert_bg(eventualBG)} < ${convert_bg(min_bg)}")
            if (isHoldBasal) return holdBasal()
            noHoldReason()
            // if 5m or 30m avg BG is rising faster than expected delta
            if (minDelta > expectedDelta && minDelta > 0 && carbsReq == 0) {
                // if naive_eventualBG < 40, set a 30m zero temp (oref0-pump-loop will let any longer SMB zero temp run)
                if (naive_eventualBG < 40) {
                    rT.reason.append(", naive_eventualBG < 40. ")
                    return setTempBasal(0.0, 30, profile, rT, currenttemp)
                }
                if (glucose_status.delta > minDelta) {
                    rT.reason.append(", but Delta ${convert_bg(tick.toDouble())} > expectedDelta ${convert_bg(expectedDelta)}")
                } else {
                    rT.reason.append(", but Min. Delta ${minDelta.toFixed2()} > Exp. Delta ${convert_bg(expectedDelta)}")
                }
                if (currenttemp.duration > 15 && (round_basal(basal) == round_basal(currenttemp.rate))) {
                    rT.reason.append(", temp " + currenttemp.rate + " ~ req " + round(basal, 2).withoutZeros() + "U/hr. ")
                    return rT
                } else {
                    rT.reason.append("; setting current basal of ${round(basal, 2)} as temp. ")
                    return setTempBasal(basal, 30, profile, rT, currenttemp)
                }
            }

            // calculate 30m low-temp required to get projected BG up to target
            // multiply by 2 to low-temp faster for increased hypo safety
            var insulinReq =
                if (dynIsfMode || useISFscaler) 2 * min(0.0, (eventualBG - target_bg) / future_sens)
                else 2 * min(0.0, (eventualBG - target_bg) / sens)
            insulinReq = round(insulinReq, 2)
            // calculate naiveInsulinReq based on naive_eventualBG
            var naiveInsulinReq = min(0.0, (naive_eventualBG - target_bg) / sens)
            naiveInsulinReq = round(naiveInsulinReq, 2)
            if (minDelta < 0 && minDelta > expectedDelta) {
                // if we're barely falling, newinsulinReq should be barely negative
                val newinsulinReq = round((insulinReq * (minDelta / expectedDelta)), 2)
                //console.error("Increasing insulinReq from " + insulinReq + " to " + newinsulinReq);
                insulinReq = newinsulinReq
            }
            // rate required to deliver insulinReq less insulin over 30m:
            var rate = basal + (2 * insulinReq)
            rate = round_basal(rate)

            // if required temp < existing temp basal
            val insulinScheduled = currenttemp.duration * (currenttemp.rate - basal) / 60
            // if current temp would deliver a lot (30% of basal) less than the required insulin,
            // by both normal and naive calculations, then raise the rate
            val minInsulinReq = Math.min(insulinReq, naiveInsulinReq)
            if (insulinScheduled < minInsulinReq - basal * 0.3) {
                rT.reason.append(", ${currenttemp.duration}m@${(currenttemp.rate).toFixed2()} is a lot less than needed. ")
                return setTempBasal(rate, 30, profile, rT, currenttemp)
            }
            if (currenttemp.duration > 5 && rate >= currenttemp.rate * 0.8) {
                rT.reason.append(", temp ${currenttemp.rate} ~< req ${round(rate, 2)}U/hr. ")
                return rT
            } else {
                // calculate a long enough zero temp to eventually correct back up to target
                if (rate <= 0) {
                    bgUndershoot = (target_bg - naive_eventualBG)
                    val worstCaseInsulinReq = bgUndershoot / sens
                    var durationReq = round(60 * worstCaseInsulinReq / profile.current_basal)
                    if (durationReq < 0) {
                        durationReq = 0
                        // don't set a temp longer than 120 minutes
                    } else {
                        durationReq = round(durationReq / 30.0) * 30
                        durationReq = min(120, max(0, durationReq))
                    }
                    //console.error(durationReq);
                    if (durationReq > 0) {
                        rT.reason.append(", setting ${durationReq}m zero temp. ")
                        return setTempBasal(rate, durationReq, profile, rT, currenttemp)
                    }
                } else {
                    rT.reason.append(", setting ${round(rate, 2)}U/hr. ")
                }
                return setTempBasal(rate, 30, profile, rT, currenttemp)
            }
        }

        // if eventual BG is above min but BG is falling faster than expected Delta
        if (minDelta < expectedDelta && !isAuthorisedMealRise) { // when prebolusing allow insulin
            // if in SMB mode, don't cancel SMB zero temp
            if (!(microBolusAllowed && enableSMB)) {
                if (glucose_status.delta < minDelta) {
                    rT.reason.append(
                        "Eventual BG ${convert_bg(eventualBG)} > ${convert_bg(min_bg)} but Delta ${convert_bg(tick.toDouble())} < Exp. Delta ${
                            convert_bg(expectedDelta)
                        }"
                    )
                } else {
                    rT.reason.append("Eventual BG ${convert_bg(eventualBG)} > ${convert_bg(min_bg)} but Min. Delta ${minDelta.toFixed2()} < Exp. Delta ${convert_bg(expectedDelta)}")
                }
                if (currenttemp.duration > 15 && (round_basal(basal) == round_basal(currenttemp.rate))) {
                    rT.reason.append(", temp " + currenttemp.rate + " ~ req " + round(basal, 2).withoutZeros() + "U/hr. ")
                    return rT
                } else {
                    rT.reason.append("; setting current basal of ${round(basal, 2)} as temp. ")
                    return setTempBasal(basal, 30, profile, rT, currenttemp)
                }
            }
        }
        // eventualBG or minPredBG is below max_bg
        if (min(eventualBG, minPredBG) < max_bg && !isAuthorisedMealRise && !isAuthorisedResistance) { // when prebolusing allow insulin
            // if in SMB mode, don't cancel SMB zero temp
            if (!(microBolusAllowed && enableSMB)) {
                rT.reason.append("${convert_bg(eventualBG)}-${convert_bg(minPredBG)} in range: no temp required")
                if (currenttemp.duration > 15 && (round_basal(basal) == round_basal(currenttemp.rate))) {
                    rT.reason.append(", temp ${currenttemp.rate} ~ req ${round(basal, 2).withoutZeros()}U/hr. ")
                    return rT
                } else {
                    rT.reason.append("; setting current basal of ${round(basal, 2)} as temp. ")
                    return setTempBasal(basal, 30, profile, rT, currenttemp)
                }
            }
        }

        // eventual BG is at/above target
        // if iob is over max, just cancel any temps
        if (eventualBG >= max_bg) {
            rT.reason.append("Eventual BG " + convert_bg(eventualBG) + " >= " + convert_bg(max_bg) + ", ")
        }
        if (iob_data.iob > max_iob) {
            rT.reason.append("IOB ${round(iob_data.iob, 2)} > max_iob $max_iob")
            if (currenttemp.duration > 15 && (round_basal(basal) == round_basal(currenttemp.rate))) {
                rT.reason.append(", temp ${currenttemp.rate} ~ req ${round(basal, 2).withoutZeros()}U/hr. ")
                return rT
            } else {
                rT.reason.append("; setting current basal of ${round(basal, 2)} as temp. ")
                return setTempBasal(basal, 30, profile, rT, currenttemp)
            }
        } else { // otherwise, calculate 30m high-temp required to get projected BG down to target
            // changeReason: a short human-readable note explaining why insulinReq diverged from baseline.
            // Composed once below (when the driver is known) and appended as the LAST item of the reason
            // text on every dosing exit via done(), so it reads as a trailing summary.
            var changeReason = ""
            fun done(r: RT): RT {
                if (changeReason.isNotEmpty()) r.reason.append("  • EN: $changeReason")
                return r
            }
            // insulinReq is the additional insulin required to get minPredBG down to target_bg
            //console.error(minPredBG,eventualBG);

            val insulinReqOrig = round((min(minPredBG, eventualBG) - target_bg) / sens, 2) // original insulinReq for transparency

            var insulinReq = if (dynIsfMode || useISFscaler) {
                round((insulinReqBG - target_bg) / future_sens, 2)
            } else {
                round((insulinReqBG - target_bg) / sens, 2)
            }
            // Fasting rise: negative IOB counts as zero. It comes from zero temps when less insulin was needed,
            // so it is not insulin that must be made up. The IOB prediction above still holds it, so take it off here.
            val fastingIobIgnored = if (isFastingRule && iob_data.iob < 0.0) round(iob_data.iob, 2) else 0.0
            if (fastingIobIgnored < 0.0) insulinReq = round(insulinReq + fastingIobIgnored, 2)
            val insulinReqENW = insulinReq

            // iReqBG transparency: AAPS doses on min(minPredBG, eventualBG); EN can pick a higher or lower BG.
            // Shown every run: one value when EN used the same BG, "orig→EN" when it changed.
            val insulinReqBGorig = min(minPredBG, eventualBG)
            if (round(insulinReqBG, 0) != round(insulinReqBGorig, 0))
                rT.reason.append("iReqBG: ${convert_bg(insulinReqBGorig)}→${convert_bg(insulinReqBG)}, ")
            else
                rT.reason.append("iReqBG: ${convert_bg(insulinReqBG)}, ")

            // ---- decisive-reason tracking ----------------------------------------------------------------
            // Pick the ONE reason that set the final insulinReq: the driver that asked for the most insulin,
            // unless a restraint capped the dose below that ask — then the restraint is the decisive reason.
            val baselineReq = max(insulinReqOrig, 0.0)        // plain high-BG correction (profile ISF), floored at 0
            val driverLabel = when {                          // what authorised/named dosing above baseline
                isPrebolusing          -> "Prebolus"
                isAuthorisedResistance -> "Resistance"
                isAuthorisedMealRise   -> "Meal rise"
                UAMplusConfidence      -> "UAM+"
                else                   -> "High"
            }
            var topAsk = insulinReqENW                        // largest amount any driver wanted, pre-caps
            var restraint = ""                                // label of the binding restraint, if one bound below topAsk
            // --------------------------------------------------------------------------------------------

            if (isPrebolusing) {
                insulinReq = max(remainingPrebolus, insulinReq) // Give the minimum in the prebolus
                topAsk = max(topAsk, remainingPrebolus)
            }

            // Resistance is metered: EN's own extra dosing never goes past the room left under the resistance IOB cap.
            // The cap is on insulin on board, so repeated requests cannot stack past it.
            // The cap limits only what EN adds: the second line puts back the plain AAPS request (insulinReqOrig),
            // so the result is never below what conservative AAPS asks for. A fasting rise is the exception:
            // there the lower request is the point, so the AAPS request is not put back.
            // Inside a declared window the ENW-IOB stake is the meter (the prebolus IOB is there on purpose),
            // so a stuck high there only limits the size of one request.
            // A prebolus is never metered here: the user chose the amount, and BG is often high before a meal.
            if ((isStuckHigh || !ENWActive) && !isPrebolusing) {   // meter everything outside a declared window; declared meals (ENWActive) dose full
                insulinReq = min(insulinReq, if (ENWActive) resistanceBudget else resistanceBudgetLeft)
                if (!isFastingRule) insulinReq = max(insulinReq, insulinReqOrig)
            }

            // if that would put us over max_iob, then reduce accordingly
            if (insulinReq > max_iob - iob_data.iob) {
                rT.reason.append("max_iob $max_iob, ")
                insulinReq = max_iob - iob_data.iob
                restraint = "Max IOB"        // applied after the budget — a tighter, later cap, so it is decisive
            }


            // ============== EATING NOW IOB RESTRICTION  ==============
            // restrict insulinReq and TBR when ENWBolusIOB will be exceeded
            if (ENWActive && enConfig.ENWNetIOBMax > 0 && !OverrideENWNetIOBMax  && insulinReq > enConfig.ENWNetIOBRemaining) {
                insulinReq = min(insulinReq,enConfig.ENWNetIOBRemaining)
                restraint = "ENW IOB"
            }

            // rate required to deliver insulinReq more insulin over 30m:
            // isAuthorisedMealRise allows the rate to deliver insulinReq more insulin over 15m.
            // Resistance keeps the 30m rule: if the loop stops running, the temp gives insulinReq and no more.
            // While prebolusing the SMB gives the whole dose. The temp stays at profile basal,
            // so it does not add insulin on top of the prebolus the user chose.
            val basalRateMultiplier = if (isAuthorisedMealRise) 4.0 else 2.0
            var rate = if (isPrebolusing) basal else basal + (basalRateMultiplier * insulinReq)

            // TBR cannot exceed ENWNetIOBMax
            if (ENWActive && enConfig.ENWNetIOBMax > 0)
                rate = min(rate, basal + 2.0 * enConfig.ENWNetIOBRemaining)

            rate = round_basal(rate)
            insulinReq = round(insulinReq, 3)
            rT.insulinReq = insulinReq

            // insulinReq transparency, shown on every dosing run (SMB or temp only): AAPS request → EN request → final.
            // A step is left out when it is the same as the next one.
            rT.reason.apply {
                append("insulinReq: ")
                if (insulinReqOrig != insulinReqENW) append(insulinReqOrig).append("U→")
                if (insulinReqENW != insulinReq) append(insulinReqENW).append("U→")
                append(insulinReq).append("U, ")
            }

            // No insulin needed by the low prediction, but BG is high and the low is far away: keep basal, no low temp
            if (isHoldBasal && insulinReq <= 0.0) return holdBasal(separator = "")

            // Decisive-reason note (appended last via done()): the ONE reason insulinReq diverged from the
            // plain baseline correction.
            //   • a hard ceiling (Max IOB / ENW IOB) bound the dose → name it, it's the binding limit; else
            //   • the fasting rule is active → always named, also when the dose is the same as AAPS; else
            //   • stuck high outside a meal → the resistance context: duration, budget used/cap, ISF gain as a %
            //     (used = IOB above a plain correction; factual — budget may still have room, so no "over budget" claim); else
            //   • a driver delivered above baseline → name it; else nothing.
            val addl = round(insulinReq - baselineReq, 2)     // extra delivered over the plain baseline correction
            val withheld = round(topAsk - insulinReq, 2)      // how much the binding cap held back
            changeReason = when {
                restraint.isNotEmpty() && withheld > 0.05 -> "$restraint capped"   // Max IOB capped / ENW IOB capped
                isFastingRule ->
                    if (fastingIobIgnored < 0.0) "Fasting rise, IOB<0 ignored (${fastingIobIgnored}U)" else "Fasting rise"
                enConfig.minutesHigh > 0 && !ENWActive ->
                    "Resistance ${enConfig.minutesHigh}m, budget (${round(resistanceBudgetUsed, 2)}/${round(resistanceBudget, 2)}U) ISF ${round(resistanceGain * 100)}%"
                addl > 0.05 -> if (driverLabel == "High") "High correction" else driverLabel
                else        -> "No change"           // dose matches the plain baseline correction
            }
            //console.error(iob_data.lastBolusTime);
            //console.error(profile.temptargetSet, target_bg, rT.COB);
            // only allow microboluses with COB or low temp targets, or within DIA hours of a bolus
            var maxBolus: Double
            if (microBolusAllowed && enableSMB && (bg > threshold || isAuthorisedMealRise || isAuthorisedResistance)) {
                // Allow the correction to fire because the rise and resistance is "Authorised"
                // never bolus more than maxSMBBasalMinutes worth of basal
                // real carbs only: with vCOB no carbs were entered, so the UAM maxBolus applies
                val mealInsulinReq = round(realCOB / profile.carb_ratio, 3)
                if (iob_data.iob > mealInsulinReq && iob_data.iob > 0) {
                    consoleError.add("IOB ${iob_data.iob} > COB ${realCOB}; mealInsulinReq = $mealInsulinReq")
                    consoleError.add("profile.maxUAMSMBBasalMinutes: ${profile.maxUAMSMBBasalMinutes} profile.current_basal: ${profile.current_basal}")
                    maxBolus = round(profile.current_basal * profile.maxUAMSMBBasalMinutes / 60, 1)
                } else {
                    consoleError.add("profile.maxSMBBasalMinutes: ${profile.maxSMBBasalMinutes} profile.current_basal: ${profile.current_basal}")
                    maxBolus = round(profile.current_basal * profile.maxSMBBasalMinutes / 60, 1)
                }
            val maxBolusAAPS = maxBolus

                // Eating now maxBolus overrides
                val (ENmaxBolusType, maxBolus) = when {
                    isPrebolusing -> {
                        // Give only the prebolus that is left, so a second prebolus run cannot give the whole amount again.
                        // Never past the ENW-IOB room, also with the override on: the limit the user set for the meal.
                        // A limit of 0 means no limit.
                        val prebolusMax = min(remainingPrebolus, enConfig.SafetyMaxBolus)
                        "ENW-PB" to if (enConfig.ENWNetIOBMax > 0) min(prebolusMax, enConfig.ENWNetIOBRemaining) else prebolusMax
                    }
                    isRestrictedENW -> {
                        // peak not yet passsed so fallback to maxBolusAAPS
                        "ENW-PEAK" to maxBolusAAPS
                    }
                    ENWNetIOBExceeded -> {
                        // STRICT SAFETY: past the window limit (or bypassing it), DO NOT use custom
                        // EN boluses. Strictly enforce the standard AAPS maxBolus to slowly catch up.
                        "ENW-IOB" to maxBolusAAPS
                    }
                    !ENWActive && UAMplusConfidence && enConfig.ENWuamPlusMaxbolus > 0 && realCarbs == 0.0 -> {
                        "ENW-OFF" to maxBolusAAPS
                    }
                    ENWActive && UAMplusConfidence && enConfig.ENWuamPlusMaxbolus > 0 && realCarbs == 0.0 -> {
                        // EN entitlement capped by the remaining budget, floored at standard size —
                        // the final bolus spends the account to exactly zero, never past it
                        "ENW-UAM+" to min(enConfig.ENWuamPlusMaxbolus, max(enConfig.ENWNetIOBRemaining, maxBolusAAPS))
                    }
                    ENWActive && enConfig.ENWcobMaxbolus > 0 && realCOB > 0.0 && eventualBG == lastCOBpredBG -> {
                        "ENW-COB" to min(enConfig.ENWcobMaxbolus, max(enConfig.ENWNetIOBRemaining, maxBolusAAPS))
                    }
                    // vCOB is not entered carbs, so a vCOB-led dose uses the UAM maxBolus
                    ENWActive && enConfig.ENWuamMaxbolus > 0 && (eventualBG == lastUAMpredBG || (vCOB > 0.0 && eventualBG == lastCOBpredBG)) -> {
                        "ENW-UAM" to min(enConfig.ENWuamMaxbolus, max(enConfig.ENWNetIOBRemaining, maxBolusAAPS))
                    }
                    else -> {
                        "" to maxBolusAAPS // Fallback to existing maxBolus
                    }
                }

                // bolus 1/2 the insulinReq, up to maxBolus, rounding down to nearest bolus increment
                val roundSMBTo = 1 / profile.bolus_increment
                val microBolus = if (ENWActive || isAuthorisedMealRise) {
                    Math.floor(Math.min(insulinReq, maxBolus) * roundSMBTo) / roundSMBTo // EN PreBolus Override for microBolus
                } else {
                    // bolus 1/2 the insulinReq, up to maxBolus, rounding down to nearest bolus increment
                    Math.floor(Math.min(insulinReq / 2, maxBolus) * roundSMBTo) / roundSMBTo
                }
                // calculate a long enough zero temp to eventually correct back up to target
                val smbTarget = target_bg
                val worstCaseInsulinReq = (smbTarget - (naive_eventualBG + minIOBPredBG) / 2.0) / sens
                var durationReq = round(60 * worstCaseInsulinReq / profile.current_basal)

                // if insulinReq > 0 but not enough for a microBolus, don't set an SMB zero temp
                if (insulinReq > 0 && microBolus < profile.bolus_increment) {
                    durationReq = 0
                }

                // If in an authorised rise/high, do NOT set a low/zero temp.
                // Safe for resistance because insulinReq is clamped to resistanceBudgetLeft
                // and the gate de-authorises the moment BG starts to fall (isNotFalling).
                // Bypass (high+rising) likewise must not have basal cut beneath its SMBs.
                if (isAuthorisedMealRise || isAuthorisedResistance || UAMplusConfidence) {
                    durationReq = 0
                }

                var smbLowTempReq = 0.0
                if (durationReq <= 0) {
                    durationReq = 0
                    // don't set an SMB zero temp longer than 60 minutes
                } else if (durationReq >= 30) {
                    durationReq = round(durationReq / 30.0) * 30
                    durationReq = min(60, max(0, durationReq))
                } else {
                    // if SMB durationReq is less than 30m, set a nonzero low temp
                    smbLowTempReq = round(basal * durationReq / 30.0, 2)
                    durationReq = 30
                }

                val smbNotes = mutableListOf<String>()
                if (microBolus >= maxBolus || maxBolus > maxBolusAAPS) { // if the maxBolus has increased due to EN
                    smbNotes.add("$ENmaxBolusType maxBolus $maxBolus")
                }
                if (durationReq > 0) {
                    smbNotes.add("setting ${durationReq}m low temp of ${smbLowTempReq}U/h")
                }
                if (smbNotes.isNotEmpty()) rT.reason.append(smbNotes.joinToString("; ")).append(". ")

                // seconds since last bolus
                val lastBolusAge = (systemTime - iob_data.lastBolusTime) / 1000.0
                //console.error(lastBolusAge);
                // allow SMBIntervals between 1 and 10 minutes
                val SMBInterval = min(10, max(1, profile.SMBInterval)) * 60.0   // in seconds
                //console.error(naive_eventualBG, insulinReq, worstCaseInsulinReq, durationReq);
                consoleError.add("naive_eventualBG $naive_eventualBG,${durationReq}m ${smbLowTempReq}U/h temp needed; last bolus ${round(lastBolusAge / 60.0, 1)}m ago; maxBolus: $maxBolus")
                if (lastBolusAge > SMBInterval - 6.0) {   // 6s tolerance
                    if (microBolus > 0) {
                        rT.units = microBolus
                        if (isPrebolusing){
                                rT.reason.append("Prebolusing ${microBolus}U. ")
                        } else {
                                rT.reason.append("Microbolusing ${microBolus}U. ")
                        }
                    }
                } else {
                    val nextBolusMins = (SMBInterval - lastBolusAge) / 60.0
                    val nextBolusSeconds = (SMBInterval - lastBolusAge) % 60
                    val waitingSeconds = round(nextBolusSeconds, 0) % 60
                    val waitingMins = round(nextBolusMins - waitingSeconds / 60.0, 0)
                    rT.reason.append("Waiting ${waitingMins.withoutZeros()}m ${waitingSeconds.withoutZeros()}s to microbolus again.")
                }
                //rT.reason += ". ";

                // if no zero temp is required, don't return yet; allow later code to set a high temp
                if (durationReq > 0) {
                    rT.rate = smbLowTempReq
                    rT.duration = durationReq
                    return done(rT)
                }

            }

            val maxSafeBasal = getMaxSafeBasal(profile)

            if (rate > maxSafeBasal) {
                rT.reason.append("adj. req. rate: ${round(rate, 2)} to maxSafeBasal: ${maxSafeBasal.withoutZeros()}, ")
                rate = round_basal(maxSafeBasal)
            }

            val insulinScheduled = currenttemp.duration * (currenttemp.rate - basal) / 60
            if (insulinScheduled >= insulinReq * 2) { // if current temp would deliver >2x more than the required insulin, lower the rate
                rT.reason.append("${currenttemp.duration}m@${(currenttemp.rate).toFixed2()} > 2 * insulinReq. Setting temp basal of ${round(rate, 2)}U/hr. ")
                return done(setTempBasal(rate, 30, profile, rT, currenttemp))
            }

            if (currenttemp.duration == 0) { // no temp is set
                rT.reason.append("no temp, setting " + round(rate, 2).withoutZeros() + "U/hr. ")
                return done(setTempBasal(rate, 30, profile, rT, currenttemp))
            }

            if (currenttemp.duration > 5 && (round_basal(rate) <= round_basal(currenttemp.rate))) { // if required temp <~ existing temp basal
                rT.reason.append("temp ${(currenttemp.rate).toFixed2()} >~ req ${round(rate, 2).withoutZeros()}U/hr. ")
                return done(rT)
            }

            // required temp > existing temp basal
            rT.reason.append("temp ${currenttemp.rate.toFixed2()} < ${round(rate, 2).withoutZeros()}U/hr. ")
            return done(setTempBasal(rate, 30, profile, rT, currenttemp))
        }
    }
}
