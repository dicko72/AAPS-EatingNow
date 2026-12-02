// Modified for Eating Now
package app.aaps.core.interfaces.aps

import app.aaps.core.data.model.TT
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.Serializable

@OptIn(InternalSerializationApi::class)
@Serializable
data class ENConfig(
    //General
    var ENTimeStart: Long,
    var ENTimeEnd: Long,
    var ENActive: Boolean,
    var AutoStartEN: Boolean,
    var OvernightSMBRestrict: Double,
    var DaytimeSMBRestrict: Double,
    var IgnoreCOB: Boolean,
    var SafetyMaxBolus: Double,
    var useISFscaler: Boolean,
    var highBGthreshold: Double,
    var minutesHigh: Int,
    var pastPeakAgoMins: Int,
    var pastPeakActivity: Double,
    var insulinPeakMins: Int,
    var normalTargetBG: Double,

    // ENW variables
    var ENWfirstMeal: Boolean,
    var ENWActive: TT.Reason?,
    var ENWStartTime: Long?,
    var ENWEndTime: Long?,
    var ENWRunTime: Int,
    var ENWDuration: Int,
    var enwProfileScalePct: Double,
    var ENWcobMaxbolus: Double,
    var ENWuamMaxbolus: Double,
    var ENWNetIOB: Double,
    // Bolus insulin given since the ENW start, from the treatments (also SMB and record-only, not priming)
    var ENWBolus: Double,
    var ENWNetIOBMax: Double,
    var ENWNetIOBRemaining: Double,
    var ENWprebolus: Double,
    var ENWsmbPct: Int,
    var ENWuamPlusMaxbolus: Double,
    var OverrideENWNetIOBMax: Boolean,
    var ENWBolusTrigger: Double,
    var ENWCOBTrigger: Double,

    // Phone steps since the most recent EN start time. -1 = counting is on but cannot run. null = counting is off.
    var stepsSinceStart: Int? = null,
    // What started EN first, e.g. "steps 04:32" or "autostart". null when EN is off.
    var ENStartCause: String? = null,
    // First meal since the EN start time, e.g. "ENW 11:30" or "bolus 07:15". null = nothing eaten yet (fasting).
    var ENFirstMeal: String? = null,
    // Setting: before the first meal, dose a rise as a waking rise, not as food
    var FastingRise: Boolean = false,
    // How many of the last 6 five-minute BG steps are falling, for Hold basal. null = a reading is missing.
    var fallingSteps30m: Int? = null,
    // The ENW meal absorbed since the ENW start, in mg/dL: each 5 min step adds the deviation,
    // but at least the minimum carb impact, like oref1 COB absorption. vCOB is the meal minus this.
    var ENWAbsorbed: Double = 0.0


    // Outside ENW
    // Outside ENW maxBolus
    // SMB Percentage outside ENW

    // ENW Advanced
    // ENW Min Bolus
    // Use GhostCOB always
    // Use GhostCOB after ENW
    // Min COB Limit
    // SMB Percentage within ENW (moved to ENW other meals)

    // UAM+
    // UAM+ Breakfast maxBolus
    // UAM+ maxBolus (moved to ENW other meals)

    // UAM+ Advanced Settings
    // Allow UAM+ SMB outside ENW
    // Deliver ENW insulin faster

    // ISF Settings
    // Use dynamic ISF - No longer required?
    // ISF BG Scaler - No longer required?
    // Use TDD for ISF - No longer required?
    // TDD ISF Scaling - No longer required?
    // Use TDD based Sensitivity Ratio - No longer required?

    // Sensitivity & Resistance Settings
    // TIRS% resistance per hour
    // Enable BG+
    // Postprandial ISF Duration

    // Experimental Variant
    // Use LCTDD for ISF - No longer required?
)