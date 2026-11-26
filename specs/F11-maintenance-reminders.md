# Feature F11 — Maintenance plans & reminder engine

| | |
|---|---|
| **Feature ID** | F11 |
| **Milestone** | M2 |
| **Domain** | Operations |
| **Status** | ✅ Spec written — **Implemented (sandbox)** (reconciled 2026-11-26; see [`00-implementation-checkpoint.md`](00-implementation-checkpoint.md)) |
| **Depends on** | F04 (assets/systems), F06 (tasks), F07 (calendar), F09 (vendors), F03 (property); the **reminder engine is cross-cutting** |
| **Spec references** | SPEC §3.7, §7.3/§7.14; `input/views/add-maintenance.jsx`, `properties.jsx` (Maintenance tab), App. E.17 |

> **Decisions (revisitable):** **one maintenance + reminder engine** serves both property systems and registry assets (SPEC §3.7); a plan **generates a recurring native task (F06) + calendar event (F07) + reminders**; completion writes a **MaintenanceLog** (cost/notes/docs) feeding the asset's lifetime cost; the **reminder engine is the shared scheduler** for maintenance, warranties, appraisals, backups, permits, reviews, bills and lists.

> **Implementation checkpoint (2026-11-26): Implemented (sandbox).** Maintenance plans, completion roll-forward + `maintenance_logs`, approved-vendor guard, and one-click Spawn task onto the property project/Calendar are implemented. Multi-kind reminder snooze/regeneration and manual-bill/warranty/insurance reminder scheduling are tracked in [#31](https://github.com/alexflav23/kanzen/issues/31) and [#36](https://github.com/alexflav23/kanzen/issues/36) (GL cost cookbook in [#32](https://github.com/alexflav23/kanzen/issues/32)).

## 1. Purpose & user value
Nothing that needs servicing gets forgotten — the HVAC, the pool filter, a watch service, a warranty about to lapse, an annual backup. Plans schedule the work, assign the vendor, remind the right person (Lorna) ahead of time, and record what was done and what it cost. The reminder engine underneath is the platform's single "things coming due" heartbeat (the Inbox **Reminders** stream).

## 2. Roles & permissions
Resource `maintenance_plan`/`maintenance_log`/`reminder`, property-scoped (F02): **Principal/Manager** `write` plans; **Staff** `read` their property's plans + complete "be-present" tasks; vendors restricted to property-approved + insured (F09).

## 3. Data model
`V__maintenance.sql`:
- **`maintenance_plans`** — `id, owner_id, property_id null, asset_id uuid null → assets (system or registry asset), vendor_id → vendors, title, frequency text (RRULE), first_due date, lead_days int, expected_cost_minor bigint null, currency text null, creates_task bool default true, active bool, next_due date, created_at, updated_at, deleted_at`.
- **`maintenance_logs`** — `id, plan_id uuid null, asset_id uuid null, performed_at date, vendor_id, cost_minor bigint null, currency, notes, document_ids uuid[], created_by, created_at`. (Cost optionally becomes an `associated_cost` on the asset — F19/§9.6.)
- **`reminders`** (shared engine) — `id, owner_id, kind ('maintenance'|'warranty'|'appraisal'|'backup'|'permit'|'review'|'bill'|'list'), source_type, source_id, due_at timestamptz, lead_days int, status ('scheduled'|'sent'|'snoozed'|'done'), snooze_until null, channels jsonb, created_at`.

## 4. API
- **Plans**: `GET /api/maintenance/plans?property=` · `GET /:id` · `POST` (the 3-step add-plan) · `PATCH` · `POST /:id/complete` (→ log + roll `next_due` + task) · `DELETE`.
- **Logs**: `GET /api/maintenance/logs?asset=|plan=` · `POST`.
- **Reminders (engine)**: `GET /api/reminders?stream=due` (Inbox) · `POST /api/reminders/:id/snooze` · `/act` · `/done`. A scheduled **scan job** (EventBridge) materialises due reminders across all `kind`s and fans out notifications (in-app/SES/push).

## 5. UI / screens & states
- **Add-maintenance modal** (`add-maintenance.jsx`, App. E.17): 3 steps — **1** Asset & vendor (vendors property-scoped + insured); **2** Schedule (frequency segmented, first due, lead days, expected cost+currency, **Create recurring task** toggle); **3** Review (summary + "reminders go to Lorna, calendar N days before").
- **Property → Maintenance tab** + a top-level **Maintenance** view: plans table (asset, vendor, frequency, next due, expected cost, lead).
- **Inbox → Reminders stream**: maintenance/warranty/appraisal/backup/permit rows with due/lapsed + Snooze/Act (App. E.3).
- **States**: scheduled, due-soon, overdue/lapsed, completed; vendor-insurance-expired warning.

## 6. Business rules & validation
- A plan **generates**: a recurring **native task** (F06, when `creates_task`) assigned to the property's housekeeper/manager; a **calendar event** (F07); and **reminders** at `lead_days`.
- **Completion** (task done or explicit) → `maintenance_log` (cost/notes/docs), rolls `next_due` per RRULE, optionally creates an **associated cost** on the asset (lifetime cost, F19).
- **Reminder engine**: one scan emits all due reminders across domains; **Lorna** is the default maintenance recipient (configurable); snooze/act/done lifecycle; everything also lands in the Inbox Reminders stream and dashboard "expiring within 60 days".
- **Vendor guard**: only property-approved, insured vendors selectable.
- **Variance**: actual vs `expected_cost` flagged (ties to Finance variance, F15/F17).

## 7. Integrations
F06 (task), F07 (event), F09 (vendor), F05 (log documents), F04/F19 (asset + associated cost), EventBridge + SES + push (reminder fan-out). The **reminder engine** also serves F12 (consent expiry), F15 (bill lead), F08 (order day), F10 (permits/reviews), F30 (backup due), F19/F21 (warranty/appraisal).

## 8. Edge cases
- Plan completion before/after due → `next_due` recalculated. Vendor insurance lapses before a visit → warn. Task deleted but plan active → regenerate. Asset sold/archived with active plan → pause plan. Reminder snoozed past next due → coalesce. Backup-due reminder with no plan (system-generated). Multi-property scan performance.

## 9. Acceptance scenarios (UAT)
Actors per `specs/_acceptance-conventions.md`. Each scenario is automated (§10).

**AC1 — 3-step plan creation generates task + calendar event + reminders**  ‹maps: `MaintenancePlanIT.create`, web `maintenance.spec` add-plan›
- **Given** Lorna opens the Add-maintenance modal for the Wardian HVAC system
- **When** she completes all 3 steps (asset/vendor → schedule → review) and saves
- **Then** a `maintenance_plan` is created, a recurring native task (F06, `source_type = 'maintenance_plan'`) is generated for the assignee, a Google Calendar event (F07) is created, and reminders at `lead_days` are scheduled
- **And** the review step summarises "reminders go to Lorna, calendar N days before" before saving.

**AC2 — Completing service writes MaintenanceLog and rolls next_due**  ‹maps: `MaintenanceCompleteIT`, web `maintenance.spec` complete›
- **Given** a scheduled maintenance plan for the Singapore pool filter with `expected_cost`
- **When** Lorna marks the service complete (cost, notes, and document uploaded)
- **Then** a `MaintenanceLog` is created with `performed_at`, `vendor_id`, cost, and linked `document_ids`; `next_due` rolls forward per the RRULE
- **And** an `associated_cost` entry is written to the asset (F19) for lifetime-cost tracking, audited.

**AC3 — Cross-domain reminder engine surfaces all kinds in the Inbox**  ‹maps: `ReminderEngineIT.multiKind`, web `reminders.spec` inbox›
- **Given** the system has a due maintenance plan, a lapsed warranty (F19/F21), an upcoming appraisal (F21), and a backup-due reminder (F30)
- **When** the EventBridge scan job runs
- **Then** all four appear in the **Inbox → Reminders stream** with correct `kind`, `due_at`, and status (`scheduled`/`due`)
- **And** each originates from the **one shared reminder engine** (single scan, single `reminders` table).

**AC4 — Vendor with expired insurance cannot be selected (negative)**  ‹maps: `VendorInsuranceGuardIT`, web `maintenance.spec` vendor-guard›
- **Given** a vendor whose insurance has lapsed (F09)
- **When** Lorna opens the Add-maintenance modal and searches for that vendor
- **Then** the vendor is **not available** for selection (blocked with a clear warning)
- **And** existing plans referencing that vendor show an insurance-expired warning.

**AC5 — Snooze/act/done reminder lifecycle is tracked and audited**  ‹maps: `ReminderLifecycleIT`, web `reminders.spec` snooze›
- **Given** a maintenance reminder in `scheduled` state
- **When** Lorna snoozes it, then later acts on it, then marks it done
- **Then** each transition is reflected: `snoozed → scheduled → sent → done`, with `snooze_until` set and cleared
- **And** each state change is audited; snoozed-past-next-due coalesces rather than accumulating duplicates.

**AC6 — Staff can read plans but cannot create or modify them (negative)**  ‹maps: `MaintenanceAuthzIT`›
- **Given** Marcia (Wardian-Staff)
- **When** she attempts `POST /api/maintenance/plans` or `PATCH /api/maintenance/plans/:id`
- **Then** she is **denied (403, default-deny)**
- **And** she can view her property's maintenance plan list and complete a "be-present" task assigned to her, but cannot create or edit plans.

**AC7 — Recurring task regenerated if deleted while plan remains active**  ‹maps: `MaintenanceTaskRegenerateIT`›
- **Given** a maintenance plan with `creates_task = true` whose linked task was manually deleted
- **When** the next materialisation cycle runs (or the plan is next accessed)
- **Then** a new recurring task is generated for the plan — the plan is never silently left without a task
- **And** the regeneration is audited with a note indicating the prior task was absent.

## 10. Test plan
Backend (weaver+PG; mock EventBridge): plan→task/event/reminder generation; completion→log+roll+associated-cost; multi-kind reminder scan + fan-out; vendor guard; RRULE rolling; snooze coalescing. Web: Vitest add-maintenance stepper + reminders stream; Playwright create-plan→complete.

## 11. Observability & audit
Audit: plan CRUD, completion/log, reminder snooze/act/done. Metrics: overdue plans, reminder delivery success, expected-vs-actual cost variance, reminders by kind.

## 12. Open questions / decisions

1. **Default reminder recipients by kind** ([`DEC-047`](03-decision-register.md), `2026-11-26 — Decided — Scheduled in #31`) — Operational reminders (maintenance, bills, permits, vendor compliance) route to Manager + Principal; Principal-private reminders (insurance, appraisals, backup) route strictly to Principal ([#31](https://github.com/alexflav23/kanzen/issues/31), [#36](https://github.com/alexflav23/kanzen/issues/36)).
2. **Default lead-day windows** ([`DEC-048`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Default lead windows: bills `5` days (`tenant_preferences.bill_reminder_days`), maintenance `14` days (`maintenance_plans.lead_days`), permits/warranties/insurance/vendor compliance `60` days.
3. **Reminder engine placement** ([`DEC-049`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Specced in `F11` and executed in-process over domain due dates + `F34` `NotificationFanout` ([#31](https://github.com/alexflav23/kanzen/issues/31), [#36](https://github.com/alexflav23/kanzen/issues/36)).
4. **Maintenance cost creation on completion** ([`DEC-050`](03-decision-register.md), `2026-11-26 — Decided & Implemented`) — Completion records `cost_minor` on `maintenance_logs` / `asset_events` feeding asset lifetime cost, with automatic GL posting wired via [#32](https://github.com/alexflav23/kanzen/issues/32).
