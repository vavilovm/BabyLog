# Sleep tracking and predictions

Sleep sessions use `sleepRecordVersion = 1`: a null end means currently asleep.
Version 0 records are historical instant marks. Migration preserves those records,
feeding history, and sleep-position information; none is converted into invented
sleep durations. Birthday and optional due date are stored in the shared baby
profile, independently from events.

## Shared sleep records

Records with a shared window are flagged for review if the starts are at least
one minute apart and their separation exceeds the common window. For other
overlapping records with a common window the journal shows one session: the earliest start and earliest known wake win. A known wake also bounds
older open starts, so they cannot swallow the next nap. Chains of completed
records without one common window, invalid times, and future times require review;
a card above the sleep timer opens the affected records directly.

Resolution is a deterministic read projection shared by the screen, widgets and
notifications. Original records remain in local and remote storage so a late
offline wake can still move the end earlier. Finishing, editing or deleting a
merged session updates every source record through the existing sync outbox.
When two devices stop the same timer, the backend merges tagged wake taps
using the earliest end and highest update timestamp. Manual corrections remain
ordinary edits. Both devices need to mark their taps for this rule to apply.

## Evidence and limits

Sleep pressure and circadian rhythms both contribute to infant sleep timing.
The modelling research below supports considering both mechanisms; it does **not**
validate this app's predictor or establish a universally best next-nap formula.

- Physiological modelling across infancy: https://pmc.ncbi.nlm.nih.gov/articles/PMC11527290/
- Parent diaries and objective measurements differ, even with relatively good
  onset/offset agreement: https://pmc.ncbi.nlm.nih.gov/articles/PMC8033447/
- AASM duration guidance excludes infants under four months because of variability
  and insufficient evidence: https://pmc.ncbi.nlm.nih.gov/articles/PMC4877308/

The app predicts **recorded sleep onset**, not an optimal or medically necessary
bedtime. It does not prescribe sleep training, force sleep quotas, or diagnose
sleep problems. It does not use an LLM or send sleep records to an AI service.

## Model

- Read overlapping sessions independently of paginated history; use the preceding
  28 days for training. Preserve overnight sessions across display boundaries.
- Exclude legacy marks, deleted, future, invalid, conflicting, and overlapping
  sessions. Never bridge an intervening record or an awake interval outside
  5 minutes–8 hours. This cannot detect every missed log: parents must record
  actual sleep and correct omissions.
- Distinguish daytime, evening, and overnight wake contexts. When a daytime or
  evening context is sparse, borrow other daytime observations and keep the
  estimate preliminary; never borrow daytime observations for overnight returns.
- Fit weighted personal medians, time-of-day medians, and ridge regression. Weight
  observations with a seven-day half-life. Regression uses cyclical rhythm time,
  preceding sleep duration, number of earlier sleeps that day, and prior 24-hour
  recorded sleep. Those features use only information available at the forecast.
- Regression requires 30 earlier intervals to train and eight later observations
  for comparison. With at least 38 daytime and evening intervals and three
  in the current phase, pool the two phases and prefer the time-of-day median
  when its error is within 5% of the pooled median. Circular weights fall to
  about half at a time difference of 80 minutes. For smaller or overnight
  histories require 5% lower mean absolute error to select time-of-day.
  Select regression with at least 10% improvement. Otherwise retain the
  simpler model. These are conservative engineering defaults, not clinical rules.
- Derive the nominal 80% range from chronological absolute forecast errors after
  ten evaluations. Coverage is evaluated using only preceding errors to set each
  interval. Coverage remains an empirical diagnostic, not a guarantee. Model
  selection and calibration use the same rolling history and can be optimistic;
  long-term prospective validation is still required.
- Until enough errors exist, use a broad preliminary range; for corrected ages
  under 120 days, its half-width is at least 45 minutes (otherwise 30 minutes),
  and at least 35% of the central awake-duration estimate. These are uncertainty
  defaults, not age-specific wake-window recommendations. No history means no
  precise estimate.
- Every new start, wake, edit, deletion, profile change, or sync emission recomputes
  the result. All durations are measured from the recorded start or wake.
- Project through the end of tomorrow using personal sleep durations and awake intervals,
  with uncertainty increasing as the square root of the number of projected
  sleeps. These are tentative projections rather than separately calibrated
  whole-day prediction intervals. During an active sleep, continue from its expected
  wake, without using synthetic sleeps as training samples or changing the current
  sleep estimate. Keep later projections when the first estimate has passed;
  the card reports when the last supported window expires.
  For projections only, sparse time-of-day contexts borrow available recorded
  durations and awake intervals. Stop when no usable history exists, at the end
  of tomorrow, or after 32 projected sleeps. Projected sleeps never contribute
  to recorded totals. The graph draws estimated sleep blocks without confidence bands;
  uncertainty metadata remains internal to the model.

## Ongoing sleep duration

While a sleep is active, estimate its total recorded duration and a wake-up window
from completed, valid sessions in the 28 days before its start. Separate night
starts (18:00–04:59 local time) from daytime starts. Use a weighted median with a
seven-day recency half-life and circular time-of-day similarity. One matching
session is enough for a clearly preliminary estimate; no matching history means
no invented duration. The active session never trains its own estimate.

For night sleeps, learn the personal bedtime and morning wake from longer sleeps
(at least three hours). A first sleep starting at or after the usual bedtime uses
that overnight history even if short evening sleeps are more numerous. An earlier
evening sleep starting more than an hour before that bedtime first uses
short afternoon and evening sleeps from 15:00 onward when available, once
three overnight observations exist. It can switch to the overnight pattern
once it continues into the learned
bedtime and outlasts typical short episodes. A completed overnight sleep in the
same noon-to-noon night keeps later returns to sleep in the short-episode context.
Overnight wake estimates use historical morning wake times on the rhythm clock, so a later
bedtime does not automatically shift morning wake equally late; timestamp
subtraction still measures the real remaining duration across DST. Other night
contexts select the duration group containing the personal weighted median. The descriptive
window uses weighted 20th–80th percentiles, with a minimum half-width of 10 minutes
for naps and 30 minutes for nights; no proportional padding is added. This is a
typical-history range, not a calibrated probability interval. The prediction card
shows the full range. The rhythm graph shows only the expected-wake marker and
its time; it does not draw the range or its bounds. Tomorrow is included when a
forecast or expected-wake marker is on that day. Central wake labels are rounded
to five minutes.

Night estimates refer to the
next recorded wake, not the total of multiple sleeps interrupted by night wakings.
All elapsed durations use timestamps, including across daylight-saving changes.
The graph draws the remaining projected sleep from now to the estimated wake
using the forecast style and appends tomorrow when a projection overlaps that day.
No future sleep is counted in recorded totals.

## Updating a forecast as time passes

The initial forecast stays in place until its central estimate passes.
At 15-minute checkpoints from the recorded start of a daytime nap (at least
45 minutes in), reconsider the wake time using only similar naps that lasted
longer than the checkpoint. For a calibrated daytime or evening next-sleep
forecast, use past awake periods that exceeded the checkpoint and began
within three hours of the recorded wake on the rhythm clock.

Both updates require at least five qualifying observations. The new estimate
is the weighted median of their total durations. The window uses the weighted
20th and 80th percentiles with ten minutes of padding on either side of the
median when needed. Its lower edge cannot precede the checkpoint. The updated
range is descriptive, so it carries no coverage score from the original model.
When fewer examples remain, keep the last supported checkpoint and allow
the window to expire. Overnight estimates retain their separate bedtime rules.

## Clock changes and travel

The shared profile stores `rhythmZoneId`, an IANA home timezone. New profiles use
this device's zone; database migration 6→7 captures the zone on upgrade. Existing
profiles received from older clients preserve the local saved zone when the
field is absent. The profile editor lets parents correct the home zone, including
when the upgrade happens after travel. Keep it at home while travelling; changing
the device timezone must not move the baby's predictions by the travel offset.

All circadian features, phase matching, nap counts used as features, night grouping,
and historical morning-wake projection use one fixed offset from the home zone
at the beginning of the 28-day training window. A seasonal clock change therefore
changes displayed clock labels without instantly changing the learned rhythm.
The model learns adjustment from actual new records with its existing recency
weights; no automatic jet-lag correction or forced adaptation schedule is added.
When the old offset leaves the window, the remaining observations already fall
under the new offset. Current-sleep classification can still change based on
observed sleep continuing into usual bedtime, as before.

Graphs, date grouping, editors and recorded daily totals use the device's current
civil timezone, shown above the graph. Travel re-renders history in that zone;
original recording-zone labels are not stored per event. Timestamps remain UTC
instants. On 23/25-hour days the graph uses elapsed-time coordinates, with its own
local tick labels, day length and offset-change label. Repeated hours have distinct
positions; short sleep spanning the clock change never draws backwards. Daily
progress bars use the day's actual length, while rolling 24-hour statistics still
mean 24 elapsed hours. Ambiguous clock labels include UTC offsets, and the sleep
editor preserves the chosen repeated-hour occurrence and allows selecting either
offset. Reminder schedules retain their existing local-clock behavior and are
rescheduled by the timezone/time-change receiver.

## Compatibility and rollout

Deploy the functions and Firestore rules **before distributing the updated APK**:

```sh
npm test --prefix functions
firebase deploy --only functions,firestore --project babylog-family
```

New commands are `SLEEP_START_V1`, `SLEEP_SAVE_V1`, and `PROFILE_UPSERT`.
The old backend cannot preserve active timed sleep. The app keeps failed commands
in its outbox and exposes sync errors until the updated backend is available.
Use the updated app on all caregivers' devices; older apps do not understand the
new session semantics and must not edit timed sessions.

The server serialises active-session ownership through the household document.
A competing active record is preserved with `sleepConflict = true` rather than
closing another parent's timer. Clients show it for correction and exclude it
from predictions. Closing or deleting the owning session clears its pointer.
Completed overlapping offline records remain visible and are excluded locally
until their times are corrected or an unwanted record is deleted.

The profile is stored at `households/{household}/profiles/baby`; only household
members can read it. Writes go through authenticated functions. Joining a family
adopts its existing profile. Subsequent profile changes use update timestamps.

## Checks

```sh
./gradlew testDebugUnitTest assembleDebug lintDebug
./gradlew verifyPaparazziDebug
npm test --prefix functions
```

Unit tests cover deterministic prediction, drift, sparse history, no future-data
leakage, overlap exclusion, clock advancement, corrected age, DST elapsed time,
timed-session transitions, profile sync, and migration from the legacy database.
Screenshot fixtures cover charts, dark mode, larger text, and birthday onboarding.
The app exposes historical median timing error and interval coverage. These are
based on logged history; synthetic tests are not a claim of accuracy for a baby.

## Screen timing

Each sleep-record emission captures a fresh observation clock before validation.
This avoids treating a just-started or just-finished sleep as future-dated between
the one-second UI ticks and caching a false conflict for the 15-second prediction
refresh period. Real overlaps and sync conflicts still appear in history.

## Dashboard refresh and presentation

The elapsed-duration leaf owns its one-second clock and uses `derivedStateOf` to
show seconds for the first minute, then hours/minutes. It does not invalidate the whole screen each second.
The screen checks for validity boundaries every 15 seconds and refreshes the
forecast on minute ticks and journal, profile or zone changes. The model sees
a bounded history while the journal can display older entries.

The Rhythm tab compares the first and most recent next-sleep estimates shown on
this device against the following logged onset. It uses adjacent valid sessions
with a 5-minute to 8-hour gap and requires the onset to follow the displayed
estimate. Scores reflect edits and undo. The local sample is limited to 300
wake periods over 90 days. These mean absolute errors are independent of the
model's retrospective calibration.
Historical session validation is remembered until events or start/end validity
boundaries change. Timezone broadcasts invalidate zone-dependent calculations;
aligned clock ticks retain midnight rollover. The chart uses one shared tick list
for its labels and grid at every zoom, including 23/25-hour days.

The app bar keeps its existing height and adds a 48 dp sync action. Its details
separate local saving, pending operations, active exchange, last successful family
sync, and failure. Pending state takes precedence over a historical success;
an unobserved outbox does not imply that it is empty. Last successful sync survives
process recreation. Cancellation propagates through sync, batch/legacy requests,
realtime handlers, and family action results; it does not become a retry/failure.

Review the current [dashboard and chart renders](app/src/test/snapshots/images/).

Wide recorded graph blocks show their start time. Time also appears on
the axis, in accessibility descriptions, and in history.
