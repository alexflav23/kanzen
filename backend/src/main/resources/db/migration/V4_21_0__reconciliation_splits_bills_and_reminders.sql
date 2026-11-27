-- M4 (#19, #31) — Complete reconciliation splits, refunds/reversals, internal transfers,
-- partial & many-to-one matches, explainable tenant-scoped categorization learning,
-- recurring bill editing with pending-vs-future scope, and idempotent bill + vehicle/asset calendar reminders.

-- ============================================================================
-- 1. Issue #19 — Bank transaction classification, allocation & category columns
-- ============================================================================
alter table bank_transactions
  add column if not exists classification text not null default 'standard'
    check (classification in ('standard', 'split', 'refund_reversal', 'internal_transfer')),
  add column if not exists category_id uuid references categories(id),
  add column if not exists category_label text,
  add column if not exists allocated_minor bigint not null default 0,
  add column if not exists updated_at timestamptz not null default now();

update bank_transactions
  set allocated_minor = abs(amount_minor)
  where reconciliation_state in ('matched', 'reconciled')
    and allocated_minor = 0;

-- ============================================================================
-- 2. Issue #19 — Transaction allocation splits (conservation invariant)
-- ============================================================================
create table transaction_splits (
  id                  uuid primary key default gen_random_uuid(),
  tenant_id           uuid not null references tenants(id),
  bank_transaction_id uuid not null references bank_transactions(id),
  line_number         int not null check (line_number >= 1),
  amount_minor        bigint not null check (amount_minor > 0),
  currency            text not null,
  category_id         uuid references categories(id),
  category_label      text,
  property_id         uuid references properties(id),
  description         text,
  expense_id          uuid references expenses(id),
  bill_payment_id     uuid references bill_payments(id),
  created_at          timestamptz not null default now(),
  unique (bank_transaction_id, line_number)
);
create index transaction_splits_tenant_idx on transaction_splits (tenant_id);
create index transaction_splits_tx_idx
  on transaction_splits (tenant_id, bank_transaction_id, line_number);

-- ============================================================================
-- 3. Issue #19 — Explicit refund/reversal & internal-transfer links + partial/many-to-one matches
-- ============================================================================
create table transaction_links (
  id                    uuid primary key default gen_random_uuid(),
  tenant_id             uuid not null references tenants(id),
  link_kind             text not null
    check (link_kind in ('refund_reversal', 'internal_transfer')),
  primary_tx_id         uuid not null references bank_transactions(id),
  counterparty_tx_id    uuid references bank_transactions(id),
  expense_id            uuid references expenses(id),
  amount_minor          bigint not null check (amount_minor > 0),
  currency              text not null,
  counterparty_minor    bigint check (counterparty_minor is null or counterparty_minor > 0),
  counterparty_currency text,
  implied_fx_rate       double precision check (implied_fx_rate is null or implied_fx_rate > 0),
  observed_fx_rate      double precision check (observed_fx_rate is null or observed_fx_rate > 0),
  fx_provider           text,
  notes                 text,
  created_by            uuid references users(id),
  created_at            timestamptz not null default now(),
  check (
    (link_kind = 'internal_transfer' and counterparty_tx_id is not null and counterparty_tx_id <> primary_tx_id)
    or (
      link_kind = 'refund_reversal'
      and (counterparty_tx_id is not null or expense_id is not null)
      and (counterparty_tx_id is null or counterparty_tx_id <> primary_tx_id)
    )
  )
);
create index transaction_links_tenant_idx on transaction_links (tenant_id);
create index transaction_links_primary_idx on transaction_links (tenant_id, primary_tx_id);
create index transaction_links_counterparty_idx
  on transaction_links (tenant_id, counterparty_tx_id)
  where counterparty_tx_id is not null;
create index transaction_links_expense_idx
  on transaction_links (tenant_id, expense_id)
  where expense_id is not null;
create unique index transaction_links_transfer_pair_uq
  on transaction_links (
    tenant_id,
    least(primary_tx_id::text, counterparty_tx_id::text),
    greatest(primary_tx_id::text, counterparty_tx_id::text)
  )
  where link_kind = 'internal_transfer' and counterparty_tx_id is not null;
create unique index transaction_links_refund_primary_uq
  on transaction_links (tenant_id, primary_tx_id)
  where link_kind = 'refund_reversal';

alter table reconciliation_matches
  add column if not exists match_kind text not null default 'standard'
    check (match_kind in ('standard', 'partial', 'many_to_one', 'refund_reversal', 'internal_transfer')),
  add column if not exists allocated_minor bigint,
  add column if not exists remaining_minor bigint,
  add column if not exists counterparty_tx_id uuid references bank_transactions(id),
  add column if not exists notes text;

alter table expenses
  add column if not exists reconciliation_state text not null default 'unreconciled',
  add column if not exists reconciled_minor bigint not null default 0;

alter table bill_payments
  add column if not exists reconciliation_state text not null default 'unreconciled',
  add column if not exists reconciled_minor bigint not null default 0;

alter table receipts
  add column if not exists reconciliation_state text not null default 'unreconciled',
  add column if not exists reconciled_minor bigint not null default 0;

update receipts r
  set reconciliation_state = 'reconciled',
      reconciled_minor = coalesce(r.total_minor, 0)
  where r.reconciliation_state = 'unreconciled'
    and exists (
      select 1 from match_members m
      where m.tenant_id = r.tenant_id and m.member_type = 'receipt' and m.member_id = r.id
    );

-- ============================================================================
-- 4. Issue #19 — Explainable tenant-scoped categorization learning rules
-- ============================================================================
create table category_rules (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references tenants(id),
  pattern_kind       text not null default 'merchant'
    check (pattern_kind in ('merchant', 'description_prefix', 'exact_description')),
  normalized_pattern text not null,
  display_pattern    text not null,
  category_id        uuid references categories(id),
  category_label     text not null,
  confirmation_count int not null default 1 check (confirmation_count >= 1),
  correction_count   int not null default 0 check (correction_count >= 0),
  last_tx_id         uuid references bank_transactions(id),
  updated_by         uuid references users(id),
  created_at         timestamptz not null default now(),
  updated_at         timestamptz not null default now(),
  unique (tenant_id, pattern_kind, normalized_pattern)
);
create index category_rules_tenant_idx on category_rules (tenant_id);
create index category_rules_lookup_idx
  on category_rules (tenant_id, pattern_kind, normalized_pattern);

-- ============================================================================
-- 5. Issue #31 — Recurring bill lifecycle status & idempotent calendar reminder keys
-- ============================================================================
alter table bills
  add column if not exists status text not null default 'active'
    check (status in ('active', 'paused', 'cancelled')),
  add column if not exists updated_at timestamptz not null default now();

update bills
  set status = case when active then 'active' else 'paused' end
  where status = 'active' and not active;

alter table calendar_event_refs
  add column if not exists reminder_key text,
  add column if not exists linked_entity_type text,
  add column if not exists linked_entity_id uuid;

create unique index if not exists calendar_event_refs_tenant_reminder_key_uq
  on calendar_event_refs (tenant_id, reminder_key)
  where reminder_key is not null;

create index if not exists calendar_event_refs_linked_entity_idx
  on calendar_event_refs (tenant_id, linked_entity_type, linked_entity_id)
  where linked_entity_id is not null;
