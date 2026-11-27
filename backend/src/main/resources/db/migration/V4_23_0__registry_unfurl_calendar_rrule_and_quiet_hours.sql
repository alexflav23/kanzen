-- M4 (#28, #34, #36) — Registry/Documents image variants, multi-currency collections,
-- Calendar/Tasks RFC 5545 recurrence + exceptions + IANA timezone/all-day semantics,
-- and Notification policies, user quiet-hours preferences, deferred delivery queue & purchase-request dedupe.

-- ============================================================================
-- 1. Issue #28 — Document image variants (`thumbs`), Collection display currency & link indexes
-- ============================================================================
alter table documents
  add column if not exists thumbs jsonb not null default '{}'::jsonb,
  add column if not exists thumb_status text not null default 'not_applicable'
    check (thumb_status in ('not_applicable', 'ready', 'failed')),
  add column if not exists thumb_error text,
  add column if not exists thumb_attempts integer not null default 0,
  add column if not exists thumb_updated_at timestamptz;

create index if not exists documents_s3_key_idx
  on documents (s3_key)
  where s3_key is not null;

create index if not exists document_links_tenant_doc_idx
  on document_links (tenant_id, document_id);

create index if not exists document_links_tenant_target_idx
  on document_links (tenant_id, target_type, target_id);

alter table collections
  add column if not exists display_currency text;

-- ============================================================================
-- 2. Issue #34 — Calendar & Tasks RFC 5545 Recurrence, Exceptions & Timezone/All-Day
-- ============================================================================
alter table calendar_event_refs
  add column if not exists rrule text,
  add column if not exists exdates jsonb not null default '[]'::jsonb,
  add column if not exists time_zone text not null default 'Europe/London',
  add column if not exists all_day boolean not null default false,
  add column if not exists recurrence_master_id uuid references calendar_event_refs(id) on delete cascade,
  add column if not exists original_occurrence_at timestamptz;

update calendar_event_refs
  set time_zone = coalesce(nullif(timezone, ''), 'Europe/London'),
      all_day = (start_time is null);

create index if not exists calendar_event_refs_master_idx
  on calendar_event_refs (tenant_id, recurrence_master_id)
  where recurrence_master_id is not null;

create index if not exists calendar_event_refs_rrule_idx
  on calendar_event_refs (tenant_id)
  where rrule is not null and deleted_at is null;

alter table tasks
  add column if not exists rrule text,
  add column if not exists exdates jsonb not null default '[]'::jsonb,
  add column if not exists time_zone text not null default 'Europe/London',
  add column if not exists recurrence_master_id uuid references tasks(id) on delete cascade,
  add column if not exists original_occurrence_on date;

create index if not exists tasks_master_idx
  on tasks (tenant_id, recurrence_master_id)
  where recurrence_master_id is not null;

-- ============================================================================
-- 3. Issue #36 — Notification Policies, User Preferences, Quiet-Hours Queue & Purchase-Request Dedupe
-- ============================================================================
create table if not exists tenant_notification_policies (
  tenant_id             uuid primary key references tenants(id),
  allowed_channels      jsonb not null default '["in_app","email","push"]'::jsonb,
  mandatory_event_types jsonb not null default '["security.alert","defect.urgent","offboarding.started"]'::jsonb,
  urgent_event_types    jsonb not null default '["security.alert","defect.urgent","offboarding.started"]'::jsonb,
  updated_by            uuid references users(id),
  updated_at            timestamptz not null default now()
);

create index if not exists tenant_notification_policies_tenant_idx
  on tenant_notification_policies (tenant_id);

create table if not exists user_notification_preferences (
  id                  uuid primary key default gen_random_uuid(),
  tenant_id           uuid not null references tenants(id),
  user_id             uuid not null references users(id),
  time_zone           text not null default 'Europe/London',
  quiet_hours_enabled boolean not null default false,
  quiet_start_local   text not null default '22:00',
  quiet_end_local     text not null default '07:00',
  channel_matrix      jsonb not null default '{}'::jsonb,
  updated_at          timestamptz not null default now(),
  unique (tenant_id, user_id)
);

create index if not exists user_notification_preferences_tenant_idx
  on user_notification_preferences (tenant_id);

create table if not exists deferred_notifications (
  id            uuid primary key default gen_random_uuid(),
  tenant_id     uuid not null references tenants(id),
  user_id       uuid not null references users(id),
  channel       text not null check (channel in ('in_app', 'email', 'push')),
  event_type    text not null,
  title         text not null,
  body          text,
  entity_type   text,
  entity_id     uuid,
  payload       jsonb not null default '{}'::jsonb,
  dedupe_key    text not null,
  deliver_after timestamptz not null,
  status        text not null default 'queued'
                  check (status in ('queued', 'delivered', 'cancelled_by_preference', 'skipped_revoked_device', 'failed')),
  attempts      int not null default 0,
  last_error    text,
  created_at    timestamptz not null default now(),
  delivered_at  timestamptz,
  unique (tenant_id, user_id, channel, dedupe_key)
);

create index if not exists deferred_notifications_tenant_idx
  on deferred_notifications (tenant_id);

create index if not exists deferred_notifications_due_idx
  on deferred_notifications (deliver_after, created_at)
  where status = 'queued';

alter table list_items
  add column if not exists source_dedupe_key text;

create unique index if not exists list_items_source_dedupe_uq
  on list_items (tenant_id, source_dedupe_key)
  where source_dedupe_key is not null;
