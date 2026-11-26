# How to read the Kanzen specifications

The files in this directory serve distinct roles. They are not interchangeable sources
of live implementation status.

## Authority order

1. [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md) is the
   authoritative audited implementation report, capability status record, and formal
   `F00`–`F48` (+ `W9.4b-iii`) acceptance-scenario traceability matrix ([#5](https://github.com/alexflav23/kanzen/issues/5)).
2. [GitHub issues (`#1`–`#39`)](https://github.com/alexflav23/kanzen/issues) and
   [milestones (`M1`–`M4`)](https://github.com/alexflav23/kanzen/milestones) are the
   executable engineering roadmap and completion record.
3. [`03-decision-register.md`](03-decision-register.md) (`DEC-001`–`DEC-160`) and
   [`02-accounting-ledger-architecture.md`](02-accounting-ledger-architecture.md)
   (`ADR-001`) are the binding architectural and product decisions closing
   [#38](https://github.com/alexflav23/kanzen/issues/38). Where an older paragraph in a
   spec conflicts with `ADR-001` or `DEC-001`–`DEC-160`, the decision register wins.
4. [`01-data-model.md`](01-data-model.md) documents the reconciled live PostgreSQL
   schema (`V1_0_0` through `V4_13_0`) alongside scheduled target-spec tables; the
   Flyway migrations in `backend/src/main/resources/db/migration/` remain the ground
   truth for physical DDL.
5. `F00-*.md`..`F48-*.md`, `W*.md`, and [`../Kanzen-Platform-Spec.md`](../Kanzen-Platform-Spec.md)
   define intended product behavior and acceptance contracts. `Spec complete` means the
   contract is written, **never** that every scenario is production-complete; each spec
   carries a dated **Implementation checkpoint** banner linking open `#<issue>` and
   `DEC-NNN` items.
6. [`00-master-implementation-plan.md`](00-master-implementation-plan.md) is a
   historical build journal and wave-sequencing log. Its dated checkmarks and
   `Done (sandbox)` labels record slices landed at the time, not current production
   readiness.

## Status & no-orphan hygiene

Use the checkpoint vocabulary everywhere: **production-ready**, **implemented (sandbox)**,
**partial**, **critical partial**, **adapter seam only**, and **spec only**.

Every open question, deferred slice, or unmet acceptance scenario must resolve to an
entry in [`03-decision-register.md`](03-decision-register.md) (`DEC-NNN`) and/or a
tracked GitHub issue (`#1`–`#39`). Run the machine-checkable audit before committing
specification changes:

```sh
python3 scripts/check_spec_traceability.py
```

Files under `../input/` and [`03-brand-catalogue.md`](03-brand-catalogue.md) are design
references and domain notes; current status always defers to
[`00-implementation-checkpoint.md`](00-implementation-checkpoint.md).
