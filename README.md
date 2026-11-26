# Kanzen

Kanzen is a family-office and household-operations platform. The repository is a
**broad local sandbox alpha**: substantial web, mobile, API, and PostgreSQL-backed
workflows exist, but the system is not production-ready.

Start with:

- [`BUILD.md`](BUILD.md) for a concise current-state summary and local commands.
- [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md)
  for the audited capability matrix, evidence, critical gaps, and complete roadmap
  traceability.
- [GitHub issues](https://github.com/alexflav23/kanzen/issues) and
  [milestones](https://github.com/alexflav23/kanzen/milestones) for the executable
  backlog.
- [`specs/README.md`](specs/README.md) for how to interpret product specs, historic
  build notes, and current implementation status.
- [`SETUP.md`](SETUP.md) for operator-provided accounts, credentials, and external
  service inputs.

Do not infer production readiness from a feature spec, a `Done (sandbox)` label, a
Terraform declaration, or the presence of an adapter. Live integrations,
cross-tenant guarantees, complete audit/backup coverage, CI, deployment, and
operations still have tracked gaps.
