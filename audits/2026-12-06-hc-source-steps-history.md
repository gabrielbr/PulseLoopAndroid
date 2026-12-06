# Audit: a watch as the data source shows its steps, and its past year

Date: 2026-12-06 · PR: see the PR linking this file · Auditor: Claude Code.
- **ux-user-flows, impeccable, graphic-design-fundamentals, less-is-more:** applied by hand.
- **Device check:** owed.
- **Design canvas:** the Use-without-a-ring board gains two warning lines. Owed.

## Scope

The owner wears a watch with Health Connect as the data source and saw 0 steps: "make sure you
grab historical data". Steps, distance and calories were read with Health Connect's aggregate
calls, which skip apps outside the data-priority list. They are now read as records. The first
pass also reaches back a year when the user allows past data.

UI change: the source screen asks for one more permission (past data) and shows two new lines:
- "Allow past data to bring in the last year, not just the last 30 days." (when not granted and
  the phone supports it);
- "Some data couldn't be read on the last try. PulseLoop will read those days again." (after a
  pass with a failure).

## ux-user-flows (§13 flow review checklist)

- **Entry:** Settings → Connected apps → Use without a ring, as before.
- **Steps:** "Allow more" asks for every missing permission, past data included, in Health
  Connect's own sheet. Then "Import now".
- **States:**
  - **Past data not granted:** the line says what granting it adds.
  - **Phone without the feature:** the line and the ask are hidden; 30 days are read.
  - **A failed type:** the error line; the next pass re-reads, since the watermark didn't move.
- **Exits:** denying keeps the 30-day import; nothing is lost.
- **Nothing irreversible:** a day that already holds ring data isn't overwritten.

## impeccable

| # | Dimension | Score | Key finding |
|---|---|---|---|
| 1 | Accessibility | 4 | Plain text lines; no new controls. |
| 2 | Performance | 3 | A year of raw records is a large first read, done once, in the background worker. |
| 3 | Appearance & theming | 4 | Same warning style as the existing missing-permission line. |
| 4 | Platform conformance | 4 | The Health Connect permission sheet, feature-checked. |
| 5 | Adaptivity | 4 | Lines wrap; no fixed widths. |
| | **Total** | **19/20** | |

No P0 or P1.

## graphic-design-fundamentals (§13 checklist)

- **Hierarchy:** warnings stay under the status, above the actions.
- **Colour, type:** existing tokens and `PulseType` sizes; nothing new.
- **Copy:** sentence case, says what happens for the person; both lines translated to pt-BR.

## less-is-more

| Element | Verdict |
|---|---|
| Past-data line | Kept: without it the one-year import is invisible; hidden once granted |
| Error line | Kept: shown only after a failure, says it fixes itself |
| A "history range" picker | Left out: one year, once, covers it |
| A separate "Import history" button | Left out: the existing "Import now" does it |

No action gained a tap: the extra permission rides on the existing "Allow more".
