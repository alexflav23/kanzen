# How to read the Kanzen specifications

The files in this directory serve different purposes. They are not interchangeable
sources of implementation status.

## Authority order

1. [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md) records the
   current audited implementation state and links every known gap to GitHub.
2. [GitHub issues](https://github.com/alexflav23/kanzen/issues) and
   [milestones](https://github.com/alexflav23/kanzen/milestones) are the executable
   roadmap and completion record.
3. `F__-*.md`, `W*.md`, and the platform spec define intended product behavior and
   acceptance contracts. `Spec complete` means the requirement is written, not
   that the code satisfies it.
4. [`00-master-implementation-plan.md`](00-master-implementation-plan.md) is a
   historical build journal and sequencing plan. Its dated checkmarks and
   `Done (sandbox)` labels are evidence of slices landed at the time, not a current
   production-readiness assessment.
5. [`01-data-model.md`](01-data-model.md) is a target/consolidation design. The
   Flyway migrations and code repositories are authoritative for the live schema.

## Status rule

Use the checkpoint vocabulary: **production-ready**, **implemented (sandbox)**,
**partial**, **adapter seam only**, and **spec only**. Any contradictory older claim
is superseded by the checkpoint until it has been reverified.

Every deferred item, unmet acceptance scenario, operator gate, or unresolved
decision must have a GitHub issue owner. The formal no-orphan reconciliation is
tracked by [#5](https://github.com/alexflav23/kanzen/issues/5); unresolved product
decisions are tracked by [#38](https://github.com/alexflav23/kanzen/issues/38).

Files under `input/` are design references and captured source material. They are
not current-state reports and are deliberately not rewritten during status audits.
