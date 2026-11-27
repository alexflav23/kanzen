-- M3 (#12, #27, #39) — Live Workspace credentials & bounded retry queues, bidirectional Calendar sync
-- with per-event timezone/etag, Google Drive import provenance & idempotent export tracking, and
-- constrained email-agent classification runs + attachment safety quarantine.

-- ============================================================================
-- 1. Issue #12 — Workspace encrypted credentials, operational mailboxes & retry queues
-- ============================================================================

alter table workspace_integrations add column if not exists encrypted_credentials text;
alter table workspace_integrations add column if not exists key_version int not null default 1;
alter table workspace_integrations add column if not exists updated_at timestamptz not null default now();

-- Scope mail_inboxes unique constraint per tenant so onboarding/Workspace connection can provision
-- operational mailboxes (deliveries@, accounts@, house@, vendors@, concierge@) cleanly per tenant.
alter table mail_inboxes drop constraint if exists mail_inboxes_address_key;
do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'mail_inboxes_tenant_address_uq'
  ) then
    alter table mail_inboxes
      add constraint mail_inboxes_tenant_address_uq unique (tenant_id, address);
  end if;
end $$;
alter table mail_inboxes add column if not exists gmail_history_id text;
alter table mail_inboxes add column if not exists last_synced_at timestamptz;

-- Provider & RFC-2822 message idempotency + raw .eml evidence link on email_messages
alter table email_messages add column if not exists provider_message_id text;
alter table email_messages add column if not exists rfc_message_id text;
alter table email_messages add column if not exists raw_document_id uuid references documents(id);

create unique index if not exists email_messages_tenant_provider_msg_idx
  on email_messages (tenant_id, provider_message_id)
  where provider_message_id is not null;

create unique index if not exists email_messages_tenant_rfc_msg_idx
  on email_messages (tenant_id, thread_id, rfc_message_id)
  where rfc_message_id is not null;

-- Bounded exponential backoff & dead-letter support on gmail_send_queue
alter table gmail_send_queue add column if not exists next_attempt_at timestamptz not null default now();
alter table gmail_send_queue add column if not exists max_attempts int not null default 5;
alter table gmail_send_queue add column if not exists dead_lettered_at timestamptz;
alter table gmail_send_queue add column if not exists idempotency_key text;

create index if not exists gmail_send_queue_pickup_idx
  on gmail_send_queue (next_attempt_at, created_at)
  where status in ('pending', 'retrying');
create index if not exists gmail_send_queue_tenant_status_idx
  on gmail_send_queue (tenant_id, status, created_at desc);

-- Bounded exponential backoff & dead-letter support on calendar_sync_queue
alter table calendar_sync_queue add column if not exists next_attempt_at timestamptz not null default now();
alter table calendar_sync_queue add column if not exists max_attempts int not null default 5;
alter table calendar_sync_queue add column if not exists dead_lettered_at timestamptz;

create index if not exists calendar_sync_queue_pickup_idx
  on calendar_sync_queue (next_attempt_at, created_at)
  where status in ('pending', 'retrying');
create index if not exists calendar_sync_queue_tenant_status_idx
  on calendar_sync_queue (tenant_id, status, created_at desc);

-- Bidirectional Google Calendar sync cursor, watch renewal & per-event timezone / etag
alter table workspace_calendar_map add column if not exists sync_token text;
alter table workspace_calendar_map add column if not exists watch_channel_id text;
alter table workspace_calendar_map add column if not exists watch_resource_id text;
alter table workspace_calendar_map add column if not exists watch_expires_at timestamptz;
alter table workspace_calendar_map add column if not exists last_synced_at timestamptz;

alter table calendar_event_refs add column if not exists timezone text not null default 'Europe/London';
alter table calendar_event_refs add column if not exists etag text;
alter table calendar_event_refs add column if not exists remote_updated_at timestamptz;
alter table calendar_event_refs add column if not exists updated_at timestamptz not null default now();

-- Backfill Singapore-scoped seeded events to Asia/Singapore timezone
update calendar_event_refs c
set timezone = 'Asia/Singapore'
from properties p
where c.property_id = p.id
  and lower(coalesce(p.jurisdiction, '')) in ('sg', 'singapore');

-- ============================================================================
-- 2. Issue #27 — Google Drive import provenance & idempotent export tracking
-- ============================================================================

create table if not exists drive_provenance (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references tenants(id) on delete cascade,
  document_id    uuid not null references documents(id) on delete cascade,
  drive_file_id  text not null,
  drive_revision text not null,
  drive_name     text not null,
  mime_type      text,
  source_url     text not null,
  source_account text not null,
  retrieved_at   timestamptz not null default now(),
  imported_by    uuid references users(id),
  unique (tenant_id, drive_file_id, drive_revision)
);
create index if not exists drive_provenance_tenant_idx on drive_provenance (tenant_id);
create index if not exists drive_provenance_doc_idx on drive_provenance (tenant_id, document_id);

create table if not exists drive_exports (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references tenants(id) on delete cascade,
  document_id        uuid not null references documents(id) on delete cascade,
  destination_folder text not null,
  export_name        text not null,
  version_no         int not null default 1,
  document_sha256    text,
  drive_file_id      text,
  drive_web_url      text,
  status             text not null default 'exported',
  last_error         text,
  retry_after_sec    int,
  exported_by        uuid references users(id),
  created_at         timestamptz not null default now(),
  updated_at         timestamptz not null default now(),
  unique (tenant_id, document_id, destination_folder, version_no)
);
create index if not exists drive_exports_tenant_idx on drive_exports (tenant_id);
create index if not exists drive_exports_lookup_idx on drive_exports (tenant_id, document_id, destination_folder, version_no desc);

-- ============================================================================
-- 3. Issue #39 — Constrained email-agent classification runs & attachment quarantine
-- ============================================================================

create table if not exists email_classification_runs (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references tenants(id) on delete cascade,
  thread_id      uuid references email_threads(id) on delete cascade,
  message_id     uuid references email_messages(id) on delete cascade,
  email_id       uuid references incoming_emails(id) on delete cascade,
  model_version  text not null,
  prompt_version text not null,
  schema_version text not null,
  category       text,
  confidence     numeric,
  evidence       jsonb not null default '[]'::jsonb,
  proposals_json jsonb not null default '[]'::jsonb,
  status         text not null,
  error_reason   text,
  created_at     timestamptz not null default now()
);
create index if not exists email_classification_runs_tenant_idx on email_classification_runs (tenant_id);
create index if not exists email_classification_runs_msg_idx on email_classification_runs (tenant_id, message_id);
create index if not exists email_classification_runs_thread_idx on email_classification_runs (tenant_id, thread_id);

alter table email_attachments add column if not exists quarantine_status text not null default 'clean';
alter table email_attachments add column if not exists quarantine_reason text;
alter table email_attachments add column if not exists sha256 text;

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'email_attachments_quarantine_status_chk'
  ) then
    alter table email_attachments
      add constraint email_attachments_quarantine_status_chk
      check (quarantine_status in ('clean', 'quarantined', 'blocked'));
  end if;
end $$;

update email_attachments
set quarantine_status = case when coalesce(safe, true) then 'clean' else 'quarantined' end
where quarantine_status is null;

alter table agent_actions add column if not exists classification_run_id uuid references email_classification_runs(id) on delete set null;
alter table agent_actions add column if not exists evidence jsonb;
alter table agent_actions add column if not exists schema_version text;
