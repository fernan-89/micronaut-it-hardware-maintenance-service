# ADR-038: When It Was Resolved

## Status
Accepted.

## Context
A work order has a resolution deadline, and nothing in its answer says whether it was met: `updatedAt` moves with every comment. The monthly report of the deadlines
(`reporting-analytics-service`) needs to know.

## Decision
- **`resolvedAt`** is when the quality check passed. It is stored in the same write, comes in the list too, and goes away when the work order is reopened.
- **No verdict here.** Whoever needs one compares it with `slaResolutionDueAt`, which moves with the calendar (ADR-037).

## Consequences
- A work order that was resolved before this has no `resolvedAt`. Nothing is made up for it.
