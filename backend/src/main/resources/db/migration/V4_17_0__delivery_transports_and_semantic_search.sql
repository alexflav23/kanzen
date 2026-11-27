-- M3 (#15, #17) — Production delivery transports (SESv2 email, APNs/FCM push, DLQ replay,
-- PostgreSQL LISTEN/NOTIFY cross-instance realtime bridge) and semantic citation search
-- (document/OCR body extraction, portable embeddings + optional pgvector, guarded NL proposals).

-- ============================================================================
-- 1. Optional pgvector extension + portable L2 cosine similarity function
-- ============================================================================
do $$
begin
  create extension if not exists vector;
exception when others then
  null;
end $$;

create or replace function cosine_similarity_f8(a double precision[], b double precision[])
returns double precision
language sql
immutable
strict
parallel safe
as $$
  select coalesce(sum(x * y), 0.0)
  from unnest(a, b) as t(x, y);
$$;

-- ============================================================================
-- 2. Issue #15 — Outbound email delivery state, idempotency, backoff & DLQ
-- ============================================================================
alter table outbound_emails add column if not exists status text not null default 'pending';
alter table outbound_emails add column if not exists max_attempts int not null default 5;
alter table outbound_emails add column if not exists next_attempt_at timestamptz not null default now();
alter table outbound_emails add column if not exists provider_message_id text;
alter table outbound_emails add column if not exists idempotency_key text;
alter table outbound_emails add column if not exists last_error text;

update outbound_emails
  set status = 'sent'
  where delivered_at is not null and status = 'pending';

update outbound_emails
  set last_error = delivery_error
  where last_error is null and delivery_error is not null;

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'outbound_emails_status_chk'
  ) then
    alter table outbound_emails
      add constraint outbound_emails_status_chk
      check (status in ('pending', 'retrying', 'sent', 'dead_letter'));
  end if;
end $$;

create unique index if not exists outbound_emails_idempotency_uq_idx
  on outbound_emails (coalesce(tenant_id, '00000000-0000-0000-0000-000000000000'::uuid), idempotency_key)
  where idempotency_key is not null;

create index if not exists outbound_emails_due_idx
  on outbound_emails (next_attempt_at, created_at)
  where status in ('pending', 'retrying');

create index if not exists outbound_emails_tenant_status_idx
  on outbound_emails (tenant_id, status, created_at desc);

-- ============================================================================
-- 3. Issue #15 — Push device lifecycle & notification push retry/DLQ tracking
-- ============================================================================
alter table device_tokens add column if not exists active boolean not null default true;
alter table device_tokens add column if not exists revoked_at timestamptz;
alter table device_tokens add column if not exists revoked_reason text;
alter table device_tokens add column if not exists device_id text;

create index if not exists device_tokens_active_user_idx
  on device_tokens (tenant_id, user_id, last_seen_at desc)
  where active = true;

create index if not exists device_tokens_active_token_idx
  on device_tokens (token)
  where active = true;

alter table notifications add column if not exists push_status text not null default 'pending';
alter table notifications add column if not exists push_attempts int not null default 0;
alter table notifications add column if not exists push_max_attempts int not null default 5;
alter table notifications add column if not exists push_next_attempt_at timestamptz not null default now();
alter table notifications add column if not exists push_provider_id text;

update notifications
  set push_status = 'sent'
  where pushed_at is not null;

update notifications
  set push_status = 'not_applicable'
  where pushed_at is null and not (channels_sent @> '["push"]'::jsonb);

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'notifications_push_status_chk'
  ) then
    alter table notifications
      add constraint notifications_push_status_chk
      check (push_status in ('not_applicable', 'pending', 'retrying', 'sent', 'dead_letter'));
  end if;
end $$;

create index if not exists notifications_push_due_idx
  on notifications (push_next_attempt_at, created_at)
  where push_status in ('pending', 'retrying') and channels_sent @> '["push"]'::jsonb;

create index if not exists notifications_tenant_push_dlq_idx
  on notifications (tenant_id, created_at desc)
  where push_status = 'dead_letter';

-- ============================================================================
-- 4. Issue #15 — PostgreSQL LISTEN / NOTIFY wakeup on event_outbox commits
-- ============================================================================
create or replace function notify_kanzen_outbox()
returns trigger
language plpgsql
as $$
begin
  perform pg_notify('kanzen_outbox', new.seq::text);
  return new;
end;
$$;

drop trigger if exists event_outbox_notify_trg on event_outbox;
create trigger event_outbox_notify_trg
  after insert on event_outbox
  for each row execute function notify_kanzen_outbox();

-- ============================================================================
-- 5. Issue #17 — Document/OCR extracted bodies, semantic embeddings & NL proposals
-- ============================================================================
alter table documents add column if not exists extracted_text text;
alter table receipts add column if not exists ocr_text text;

alter table entity_documents add column if not exists source_document_id uuid references documents(id) on delete set null;
alter table entity_documents add column if not exists embedding double precision[];

create index if not exists entity_documents_tenant_type_idx
  on entity_documents (tenant_id, entity_type);

alter table search_index add column if not exists property_id uuid;
alter table search_index add column if not exists visibility text not null default 'household';
alter table search_index add column if not exists source_document_id uuid;
alter table search_index add column if not exists embedding double precision[];

create table if not exists nl_action_proposals (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references tenants(id),
  created_by         uuid not null references users(id),
  prompt             text not null,
  action_type        text not null check (action_type in ('task.create', 'list_item.add', 'maintenance.create')),
  summary            text not null,
  fields             jsonb not null default '{}'::jsonb,
  status             text not null default 'pending' check (status in ('pending', 'confirmed', 'dismissed')),
  result_entity_type text,
  result_entity_id   uuid,
  confirmed_by       uuid references users(id),
  decided_at         timestamptz,
  created_at         timestamptz not null default now()
);

create index if not exists nl_action_proposals_tenant_idx
  on nl_action_proposals (tenant_id);

create index if not exists nl_action_proposals_user_pending_idx
  on nl_action_proposals (tenant_id, created_by, created_at desc)
  where status = 'pending';
