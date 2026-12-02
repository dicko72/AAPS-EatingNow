# Eating Now (EN)

Eating Now is an APS plugin for AAPS, like OpenAPS SMB. This branch (`LATEST-V4.0.0`) is stock
AAPS v4.0.0 with EN added. This page explains what EN does differently from stock AAPS, what each
setting does, and how to read the loop reason.

**Always check your settings and limits after an update.** EN can give more insulin than stock AAPS
around meals. Max IOB, max bolus and the other AAPS safety limits still apply.

Keep this page up to date: a change to EN dosing, settings or reason text updates this page in the
same commit.

## 1. What is different from stock AAPS

- **EN is its own APS plugin.** Select it in Config Builder in place of OpenAPS SMB. Its dosing is
  based on the OpenAPS SMB algorithm.
- **Daytime and overnight.** EN is on between the start and end time, once something has started it
  (see section 2). Outside those hours, or before it starts, EN is "Off" and doses close to stock
  AAPS.
- **Eating Now Window (ENW).** A meal opens a window with stronger dosing: larger SMBs, a faster temp
  basal, an optional prebolus and optional profile scaling. The window has its own IOB limit.
- **Resistance.** When BG is stuck high outside a window, EN can give more insulin, limited by an IOB
  budget.
- **Hold basal at a high.** When EN is on, BG is high, BG is not falling steadily and the predicted
  low is still far away, EN keeps the scheduled basal instead of a zero temp.
- **ISF scaling** (optional). ISF changes with BG, similar to Dynamic ISF.
- **Phone steps** (optional). The phone can count steps and start EN in the morning.
- **Fasting rise** (optional). Before the first meal of the day, a rise is dosed carefully.
- **More in the loop reason.** EN state, iReqBG, insulinReq and the reason for the dose are shown on
  every run.
- **AAPSClient.** A client with the Admin role can see and change all EN settings. The master and the
  client must both run this build.

## 2. When EN is on

EN is on inside the start and end time, once one of these has happened since the start time today:

- an ENW temp target was set
- carbs of at least "Start ENW with COB" were entered (and "Ignore COB" is off)
- a pump bolus of at least "Start ENW with manual bolus" was given
- "Autostart EN" is on
- the phone steps passed "Steps to start EN"

A high temp target (above the profile target) stops EN, unless an ENW is running.

## 3. EN states and how dosing differs

The loop reason shows the state as `EN: ...`.

| State | Shown as | When |
|---|---|---|
| Off | `EN: Off` | outside EN hours, or EN not started yet |
| Fasting | `EN: Fasting (steps 07:08)` or `EN: Fasting (> 04:00)` | EN is on, nothing eaten yet today |
| Eating | `EN: Eating (26/90m @ 1.15x)` | an ENW is running (26 of 90 minutes, profile scaled 115%) |
| Eaten | `EN: Eaten (ENW ended 35m ago)` or `EN: Eaten (bolus 07:15)` | a meal was eaten today, no ENW running |

A meal is an ENW, a pump bolus of at least the bolus trigger, or carbs entered while BG was at or
above target. Record-only boluses and rescue carbs (entered below target) do not count.

### How an ENW starts and ends

An ENW starts with an Eating Now temp target, a temp target at the profile target, carbs of at least
"Start ENW with COB", or a bolus of at least "Start ENW with manual bolus". It lasts "EN Window
Duration" minutes (or the length of the temp target). Windows that overlap join into one.

**Update a running window:** open the Eating Now button, or tap the ENW / ENW-PB target chip, while the
window runs. This works on AAPSClient too. You can change the
ENW-IOB limit and make the window longer (the length counts from the window start and cannot be made
shorter), then press "Update window". The confirmation shows the window as it was started, with the
insulin given so far (for example `ENW-IOB: 5.80 / 6.00 U`), then only what changes. The running Eating
Now target ends at that moment, and a new one with the same target and reason starts at the window start
(1 second later) for the new length. The history shows both, for example `12:00 - 12:37 37 min` and
`12:00 - 13:30 90 min`. The window keeps its start, so the ENW-IOB count, vCOB and the prebolus carry on,
and no new prebolus is given. A PB window cannot be changed during the prebolus phase: the update waits
until the prebolus is given, or for at most 10 minutes. A higher limit also makes vCOB bigger, so the loop can dose more.
When the ENW-IOB limit is reached, make the limit higher: a longer window alone gives no more EN dosing.
Do not press Stop to get more insulin: Stop ends the window and vCOB with it.

### Dosing for a rise in each state

| | Eating (ENW running) | Eaten / Fasting | Fasting with the fasting rule on | Off |
|---|---|---|---|---|
| Reacts to | almost any rise | a fast rise (delta above 6-7 mg/dL, about 0.35 mmol/L) or a UAM+ rise | same as Eaten | a fast rise, no UAM+ |
| BG used for the dose | the highest of the UAM prediction (UAM+) and eventual BG, else the higher of BG and eventual BG for a meal rise, else the lower of minPredBG and eventual BG. All of them include vCOB. | an average of predictions, or eventual BG for UAM+ | the lowest IOB prediction, never above stock AAPS | stock AAPS |
| ISF | scaled (if ISF scaling is on) | scaled (if on) | profile ISF | scaled (if on) |
| SMB size | the EN maxBolus settings | stock AAPS maxBolus | stock AAPS maxBolus | stock AAPS maxBolus |
| SMB amount | the full insulinReq | half the insulinReq | half the insulinReq | half the insulinReq |
| Temp basal | 4x insulinReq for a meal rise (over ~15 min), else 2x | 2x insulinReq (over ~30 min) | 2x insulinReq | 2x insulinReq |
| Limit | ENW max units (IOB in the window) | resistance budget, never below stock AAPS | resistance budget, can be below stock AAPS | resistance budget (1h of basal) |

Notes:

- **vCOB (virtual COB):** in the window, EN puts the ENW max units into the COB maths, like a carb
  entry that was never made. Nothing is saved: no carbs in the history, Nightscout or on the client.
  - The meal is the whole ENW max units, in grams with the CR, as if carbs were entered when the
    window started. Example: 6 U with CR 7 is 42 g.
  - It is absorbed like real COB: every 5 minutes it goes down by the BG rise that insulin does not
    explain (deviation), but at least by the minimum carb impact (the oref1 "min_5m_carbimpact"
    setting). So it also goes down slowly when BG stays flat.
  - From there the normal COB prediction runs: COBpredBG, eventual BG and minPredBG use it, and the
    insulin on board is taken off, so the prebolus and every SMB count. With enough insulin on board
    the meal is covered and insulinReq goes down, as with real COB.
  - It starts with the window. In a flat window the loop doses the meal still to come and does not
    wait for a rise. The dose is still limited by the ENW max units and the UAM maxBolus.
  - When the ENW max units are used up, vCOB stays in the prediction. The loop cannot give more, but
    a meal still to come keeps the prediction up, so it zero temps less. It still zero temps when
    the prediction shows a low.
  - It is off when real carbs are entered (then real COB is used). It goes to 0 when the window ends.
  - The rescue carbs warning (carbsReq) and the maxBolus choice use real carbs only. No carbs were
    entered, so SMBs use the UAM maxBolus and UAM+ maxBolus as before. The COB maxBolus is for real
    carbs only.
- **When the ENW max units are used up,** the temp basal stays at profile basal (the reason shows `⊘`).
  What happens to SMBs depends on "Allow UAM maxBolus when ENWNetIOBMax is insufficient":
  - Off: no more SMBs until the window ends or the limit is made higher.
  - On: SMBs go on with stock AAPS dosing. The dose uses the stock BG choice, so vCOB and the UAM+ jump
    no longer raise it, and it is given only when stock AAPS asks for insulin. The SMB is the whole
    request, up to the stock maxBolus (`ENW-IOB maxBolus` in the reason). With this setting on, the
    last SMB before the limit is also not cut down to the room left, so the window can end a little
    over its limit.
- **After the window ends,** dosing is much more careful. A late rise (for example fat or protein) gets
  stock maxBolus and a 2x temp basal. If late rises are under-dosed, look at the window duration and
  ENW max units first.
- **Prebolus:** with a prebolus temp target, the prebolus is given as one SMB in the first 10 minutes
  of the window, up to the AAPS max bolus. The prebolus is finished when the boluses given in the window
  (SMBs and manual boluses) reach the prebolus amount. If part of it is still missing, only that part is
  given, not the whole prebolus again. The prebolus counts toward the ENW max units, and it never goes
  past them, also with "Allow UAM maxBolus when ENWNetIOBMax is insufficient" on.
- **Stuck high (resistance):** when BG stays above the high BG threshold, is not falling and no window
  is running, EN can dose on the current BG with a stronger ISF. The extra IOB is limited to about
  1.5 x the insulin peak time of basal (1 hour of basal when EN is off).
- **Hold basal:** with no carbs entered, the prediction expects a rise to stop soon, so it often
  predicts a low from the insulin on board while BG is still high. Stock AAPS then sets a zero or low
  temp. EN keeps the scheduled basal instead (no SMB) while all of these are true:
  - EN is on (not overnight, not with a high temp target, not before EN has started)
  - BG is above the high BG threshold
  - the prediction stays above the low threshold for the insulin peak time + 15 minutes or more
    (90 minutes with a peak of 75). The held basal then does not have its peak effect at the low.
  - BG is not falling steadily: fewer than 5 of the last 6 five-minute steps are falling. One or two
    sharp drops do not stop the hold, because a flat high often follows them.
  - there is a reading for every 5 minutes of the last 30 minutes

  Every run checks again. When one of these stops being true, the normal zero temp is set. The reason
  then shows `no hold basal (...)` with the cause.
- **SMB below a BG limit:** with no window running, no SMB is given while BG is below target plus the
  daytime limit. When EN is off, the overnight limit also applies.

## 4. Settings

### EN General

| Setting | Default | What it does |
|---|---|---|
| Start Time | 9 | Hour (24h) when EN hours start. |
| End Time | 17 | Hour (24h) when EN hours end. |
| Autostart EN | off | Turn EN on at the start time without waiting for a meal. |
| Count phone steps | off | Count steps with the phone and show them in the reason. Asks for the activity permission. Steps are counted on the master phone only. |
| Steps to start EN | 0 (off) | Start EN when the steps since the start time pass this number. Needs "Count phone steps". |
| Ignore UAM prediction when fasting | off | Before the first meal, dose a rise on the IOB prediction only, with profile ISF and no negative IOB. **Only turn on if every meal is logged with an ENW or a pump bolus,** or the first meal may get too little insulin. |
| Overnight SMB Restriction | 0 | No SMB outside EN hours while BG is below target plus this. |
| Daytime SMB Restriction | 0 | No SMB while no window is running and BG is below target plus this. |
| Ignore COB | off | Ignore COB predictions, and carbs do not start EN or a window. Useful with rescue carbs. |
| ISF Scaling | off | ISF changes with BG, anchored at the profile ISF at target. Turns off Dynamic ISF. |
| High BG Threshold | 0 (off) | BG above target plus this counts as high, for resistance and UAM+. |

### ENW (Eating Now Window)

| Setting | Default | What it does |
|---|---|---|
| EN Window Duration | 15 min | How long a window lasts. 0 = no window. |
| Profile Scaling During ENW | 100% | Scale CR and ISF during the window, like a profile switch. |
| ENW SMB % | 100 | Shown in the plugin values. Not used in the dosing at the moment. |
| COB maxBolus | 0 | Max SMB in the window when the COB prediction leads. 0 = stock maxBolus. |
| UAM maxBolus | 0 | Max SMB in the window when the UAM prediction leads. 0 = stock maxBolus. |
| ENW max units | 0 | Max insulin in the window. When reached, see "When the ENW max units are used up" above. |
| PreBolus | 0 | Prebolus given with a prebolus temp target. |
| UAM+ maxBolus | 0 (off) | Max SMB for a fast rise in the window. 0 turns UAM+ off. |
| Allow UAM maxBolus when ENWNetIOBMax is insufficient | off | In the window, SMBs are not cut to the room left under ENW max units. When the units are used up, SMBs go on with stock dosing (see above). It does not check for a fast rise. |
| Start ENW with manual bolus | 0 (off) | A pump bolus of this size or more starts a window. |
| Start ENW with COB | 0 (off) | Carbs of this amount or more start a window. |

## 5. Reading the loop reason

Example:

```
EN: Eating (26/90m @ 1.15x), Steps: 2482, ENW-IOB: 3.10/4.0, PeakIOB: 50m 104%,
iReqBG: 9.8→11.6, insulinReq: 1.2U→2.4U, Microbolusing 1.5U. • EN: UAM+
```

| Part | Meaning |
|---|---|
| `EN: ...` | EN state, see section 3. |
| `Steps: 2482` | Phone steps since the start time. `n/a` = the counter cannot run. |
| `ENW-IOB: 3.10/4.0` | Insulin given in the window / ENW max units. |
| `vCOB: 32` | Virtual COB in grams: the part of the ENW meal not yet absorbed (section 3). `COB:` before it is real carbs only. |
| `PeakIOB: 50m 104%` | When the insulin activity peaks (minutes from now, `Now`, or minus = past), and how strong it is. |
| `iReqBG: 9.8→11.6` | BG used for the dose: stock AAPS → EN. One value when they are the same. |
| `insulinReq: 1.2U→2.4U` | Insulin needed: stock AAPS → EN → after limits. Steps that are the same are left out. |
| `max_iob 5` | Max IOB limited the dose. |
| `ENW-UAM+ maxBolus 2` | An EN maxBolus was used for the SMB. |
| `• EN: ...` | The one reason the dose differs from stock AAPS, see below. |

`• EN:` notes:

| Note | Meaning |
|---|---|
| `Max IOB capped` / `ENW IOB capped` | That limit held the dose back. |
| `Fasting rise` | The fasting rule is active. With `IOB<0 ignored (-0.3U)` when negative IOB was set to zero. |
| `Resistance 45m, budget (0.8/1.9U) ISF 115%` | Stuck high for 45 minutes, resistance IOB used / budget, ISF strength. |
| `Prebolus`, `Meal rise`, `UAM+`, `High correction` | What gave more than stock AAPS. |
| `Hold basal` | BG is high, not falling steadily, and the predicted low is far away, so the scheduled basal runs instead of a zero or low temp. The text before it says how long BG is predicted to stay above the low threshold, and how many of the last 6 five-minute steps were falling (`falling 3/6`). |

When a hold was possible by the prediction but a safeguard stopped it, the reason shows
`no hold basal (falling 5/6)`, `no hold basal (EN off)` or `no hold basal (BG data missing)`, and the
normal zero temp runs.
| `No change` | The dose is the same as stock AAPS. |

## 6. Changes

Newest first. Each block matches a Discord update.

### 7a46927f → (this commit)

- The prebolus is given only once. It is finished when the boluses in the window reach the prebolus
  amount, so a low temp before the window can no longer start a second full prebolus (bugfix).
- If part of the prebolus is still missing, only that part is given.
- The prebolus never goes past the ENW max units, also with "Allow UAM maxBolus when ENWNetIOBMax is
  insufficient" on.
- User guide: what happens when the ENW max units are used up, and what the "Allow UAM maxBolus when
  ENWNetIOBMax is insufficient" setting really does.

### 3b28a846 → 7a46927f

- Loop reason shows the EN state as Fasting / Eating / Eaten, with the ENW status inside it. The
  separate "ENW: On/Off" field is gone.
- The `Fasting rise` note shows whenever the fasting rule is on, also when the dose is the same as AAPS.
- New user guide for Eating Now: `docs/EatingNow.md`.
- At a high BG, keep the scheduled basal instead of a zero temp (`• EN: Hold basal`). Only when EN is
  on, BG is not falling steadily (fewer than 5 of the last 6 steps falling) and the predicted low is
  at least the insulin peak + 15 minutes away.
- In the window, the ENW max units work as virtual COB (`vCOB` in the reason), like carbs entered at
  the window start. It is absorbed like real COB (at least at the minimum carb rate), the insulin on
  board covers it, and it ends with the window. A flat window now doses the meal early instead of
  late. This replaces the old forecast that grew the rise by the minutes left in the window.
- Set the ENW max units from the carbs you expect (carbs ÷ CR): vCOB doses all of it.
- The Eating Now button can update a running window: change the ENW-IOB limit or make the window longer
  without going into the settings, and without a new prebolus or a new ENW-IOB count. Tapping the ENW /
  ENW-PB target chip opens it too, also on AAPSClient.
- When the ENW max units are used up, the temp basal stays at profile basal. If you need more insulin,
  make the limit higher: a longer window alone gives no more EN dosing, and Stop ends vCOB.

### 0a90f814 → e002156d

- Count phone steps. Steps since the EN start time are shown in the loop reason.
- Start EN when phone steps pass a limit ("Steps to start EN").
- Loop reason shows what started EN.
- New setting "Ignore UAM prediction when fasting" (off by default).
- Loop reason shows the EN state, iReqBG and insulinReq on every dosing run.
- AAPSClient can see and change all EN settings.

### 0a90f814

- Show basal rate and time remaining in the TBR chip.
- Eating Now settings grouping.
- Show EN values on the APS run screen.
- Optional treatment history in a sheet within settings.
- Improved resistance safety using the IOB value.
- Always show insulinReq (bugfix).
- Give the prebolus without the resistance safety clamp (bugfix).
