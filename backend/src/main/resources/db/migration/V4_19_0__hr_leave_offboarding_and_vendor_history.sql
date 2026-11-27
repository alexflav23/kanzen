-- M4 Issues #20 & #35 — Complete HR leave workflows, offboarding checklists, calendar propagation,
-- asset custody person tracking, and vendor connected-record history indexes.

-- 1. Employment lifecycle status (`active` | `offboarding` | `former`) & asset custodian tracking
alter table employment_records
  add column if not exists status text not null default 'active'
    check (status in ('active', 'offboarding', 'former'));

alter table calendar_event_refs
  add column if not exists end_on date;

alter table assets
  add column if not exists custodian_person_id uuid references employment_records(id) on delete set null;

create index if not exists assets_custodian_person_idx on assets(tenant_id, custodian_person_id)
  where custodian_person_id is not null;

alter table asset_custody_history
  add column if not exists custodian_person_id uuid references employment_records(id) on delete set null;

-- 2. Leave requests with approval audit & calendar propagation (`calendar_event_refs`)
create table if not exists leave_requests (
  id                   uuid primary key default gen_random_uuid(),
  tenant_id            uuid not null references tenants(id),
  employment_record_id uuid not null references employment_records(id) on delete cascade,
  start_date           date not null,
  end_date             date not null,
  leave_type           text not null check (leave_type in ('annual', 'sick', 'compassionate', 'unpaid', 'other')),
  days_count           numeric(6, 2) not null check (days_count > 0),
  notes                text,
  status               text not null default 'pending' check (status in ('pending', 'approved', 'rejected', 'cancelled')),
  requested_by         uuid references users(id),
  reviewed_by          uuid references users(id),
  reviewed_at          timestamptz,
  review_note          text,
  calendar_event_id    uuid references calendar_event_refs(id) on delete set null,
  created_at           timestamptz not null default now(),
  check (end_date >= start_date)
);

create index if not exists leave_requests_tenant_idx on leave_requests(tenant_id);
create index if not exists leave_requests_person_idx on leave_requests(tenant_id, employment_record_id, start_date desc);

-- 3. Offboarding workflows & checklist items (assets, open tasks, access revocation, keys, final pay)
create table if not exists offboarding_workflows (
  id                   uuid primary key default gen_random_uuid(),
  tenant_id            uuid not null references tenants(id),
  employment_record_id uuid not null references employment_records(id) on delete cascade,
  effective_date       date not null,
  status               text not null default 'in_progress' check (status in ('in_progress', 'completed', 'cancelled')),
  deactivate_account   boolean not null default true,
  notes                text,
  initiated_by         uuid references users(id),
  completed_by         uuid references users(id),
  completed_at         timestamptz,
  created_at           timestamptz not null default now()
);

create index if not exists offboarding_workflows_tenant_idx on offboarding_workflows(tenant_id);
create index if not exists offboarding_workflows_person_idx on offboarding_workflows(tenant_id, employment_record_id, created_at desc);

create table if not exists offboarding_items (
  id              uuid primary key default gen_random_uuid(),
  tenant_id       uuid not null references tenants(id),
  workflow_id     uuid not null references offboarding_workflows(id) on delete cascade,
  kind            text not null check (kind in ('access_revoke', 'asset_return', 'task_handover', 'key_return', 'final_pay', 'custom')),
  title           text not null,
  target_asset_id uuid references assets(id) on delete set null,
  target_task_id  uuid references tasks(id) on delete set null,
  sort_order      int not null default 0,
  completed       boolean not null default false,
  completed_by    uuid references users(id),
  completed_at    timestamptz,
  created_at      timestamptz not null default now()
);

create index if not exists offboarding_items_tenant_idx on offboarding_items(tenant_id);
create index if not exists offboarding_items_workflow_idx on offboarding_items(tenant_id, workflow_id, sort_order);

-- 4. Supporting indexes for vendor connected-record history lookups
create index if not exists maintenance_plans_vendor_lower_idx
  on maintenance_plans(tenant_id, lower(trim(vendor))) where vendor is not null;
create index if not exists bills_payee_lower_idx
  on bills(tenant_id, lower(trim(payee))) where deleted_at is null;
create index if not exists expenses_payee_lower_idx
  on expenses(tenant_id, lower(trim(payee))) where deleted_at is null and payee is not null;
create index if not exists asset_parties_name_lower_idx
  on asset_parties(tenant_id, lower(trim(name)));
create index if not exists product_vendors_name_lower_idx
  on product_vendors(tenant_id, lower(trim(vendor_name))) where vendor_name is not null;
