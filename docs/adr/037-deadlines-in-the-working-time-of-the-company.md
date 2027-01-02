# ADR-037: Deadlines in the Working Time of the Company

## Status
Accepted. Takes the place that [ADR-033](033-sla-behind-a-calendar-port.md) kept for it. `CalendarPort` and `FixedUtcCalendarAdapter` are gone: a real
calendar needs to know the organisation, the asset and the priority, and answers later and not at once.

## Context
"4 business hours" were four hours on the clock of the wall, as ADR-033 says. `calendar-sla-service` now knows when each company works. And a repair that
waited a week for a part was a week late for a reason that was not of the technician.

## Decision
- **The triage asks the calendar service for both deadlines**, with the priority and the asset: the calendar of the place of the asset counts, and
  otherwise the default one of the company.
- **The clock stops while the repair is `AWAITING_PARTS`.** What was left of the resolution target when it stopped is what is left when the repair is
  resumed, and `slaPausedAt` says since when it stands still. The response target is over by then, and does not move.
- **The deadlines stay stored, with the calendar they came from and the waits.** A change of the calendar never moves a deadline that was given.
- **The deadlines, their clock and the status are written together**, guarded by the status the work order had (ADR-035), so a lost race moves nothing.
- **The calendar never stops a repair.** When it does not answer, the clock of the wall counts, and the log says so.
- **Off by default** (`CALENDAR_SLA_ENABLED`): without the calendar service everything is as before. So is a work order from before it.

## Consequences
- A work order with the vendor (`ESCALATED_TO_VENDOR`) keeps its clock running: chasing the vendor is work of the team.
- The triage costs one more call, of at most three seconds.
