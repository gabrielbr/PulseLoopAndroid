# Audit: another device's workout uses its heart rate

Date: 2026-12-03 · PR: see the PR linking this file · Auditor: Claude Code.
- **Renders:** none in this session; the change is one caption line and a reworded prompt, both in
  existing components.
- **Device check:** owed.
- **All four skills:** applied by hand.

## Scope

The owner's 57-minute gym session was recorded by their Huawei watch at 114 bpm average and
accepted in PulseLoop from Health Connect. The workout screen read 77 bpm from two JRing background
readings ("Readings cover 6 of 57 min"), with every minute in Rest.

A workout another app recorded (`hc-` id) is now scored on that app's heart rate from Health
Connect:
- **When:** on accept, when its summary opens, and in the post-sync re-score.
- **Read:** under that app's `DataOrigin` only.
- **Fallback:** the ring's log, when the device's heart rate can't be read.

UI:
- **Workout → Heart rate:** a caption, "Heart rate from {app}, which recorded this workout.", when
  the readings are the device's.
- **Activity, "Workouts from your other devices" prompt:** it now also asks for heart rate, says so,
  and shows again when only workouts were allowed.

## ux-user-flows (§13)

- **Entry:**
  - accepting a suggested workout from another device;
  - opening any such workout, including ones accepted before this change, which are re-scored on
    open.
- **States:**
  - **The device's heart rate is readable:** its average, max, zones, load and chart, with the
    caption.
  - **Not readable** (no permission, Health Connect missing, or the device wrote none): ring
    readings, as before, with no caption.
  - **Health Connect is the data source:** unchanged; that import already brings the heart rate in.
- **Exits:** unchanged.

## impeccable

| # | Dimension | Score | Note |
|---|---|---|---|
| 1 | Accessibility | 4 | Caption is plain text, 12sp muted, same as the coverage line. |
| 2 | Performance | 4 | One Health Connect read per open, a workout's window only. |
| 3 | Appearance | 4 | Existing card and text styles. |
| 4 | Platform | 4 | Standard Health Connect permission sheet. |
| 5 | Adaptivity | 4 | Wraps under the chart. |
| | **Total** | **20/20** | |

Critique: the figures now match what the user's watch shows (match real world). Saying whose
readings these are is the status the screen lacked. No P0–P2.

## graphic-design-fundamentals

No new colours, sizes or components. The caption sits with the coverage line, so the provenance
reads in the same place as the gap note.

## less-is-more

| Element | Verdict |
|---|---|
| Caption | Kept: without it the numbers silently differ from the ring's other readings |
| A source switch (ring vs watch) | Left out: the device that recorded the workout is the answer |
| The Activity prompt | Reworded, not added; no extra tap |

## Follow-up: the device's other figures (v40)

The owner asked for the rest of what the watch recorded to be kept too. The Huawei showed 458 kcal
total and 379 active for the session; PulseLoop showed its own estimate from the ring.

`OtherDeviceWorkouts.recorded` now reads, under the same single `DataOrigin`:
- total and active calories, steps and distance, through the aggregate API (only the part of each
  record inside the workout's window counts);
- SpO₂ readings.

Each figure replaces the estimate only where the device wrote one (`withDevice`, unit-tested).

Storage: a GPS route keeps its own distance. `activity_sessions` gains `steps` and `activeCalories`
(DB v40, in the backup).

UI:
- **Summary tab:** Steps and Average SpO₂ rows appear only when the device gave them (a dash would
  read as zero), with one muted line under the card, "These figures come from {app}, which recorded
  this workout.", which names no figure the device didn't send.
- **Activity prompt:** it asks for these reads too, and says so.

- **ux-user-flows:** same entry points. States: device figures present (rows and caption), absent
  (as before).
- **impeccable:** existing FactRow and caption styles; 12sp muted caption. No P0–P2.
- **graphic-design-fundamentals:** no new colours or sizes; the rows follow the existing order
  (headline calories, then facts).
- **less-is-more:** no empty rows; one caption for all device figures rather than a label per row.
