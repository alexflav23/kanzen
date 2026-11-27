-- M4 (#21, #32, #33, #37) — Domain-event double-entry ledger cookbook + Peter Selinger trading splits,
-- wealth accounting depth (dividends, corporate actions, liabilities/LTV, ownership %, inter-entity
-- eliminations, period close/lock), UK tax estimation support, and multi-currency statement translation.

-- ============================================================================
-- 1. Issue #32 & #37 — GL transaction idempotency, source-event linkage & FX splits
-- ============================================================================
alter table gl_transactions
  add column if not exists entity_id uuid references wealth_entities(id),
  add column if not exists source_event_id uuid,
  add column if not exists idempotency_key text,
  add column if not exists transaction_currency text not null default 'GBP';

create unique index if not exists gl_transactions_tenant_idempotency_uq
  on gl_transactions (tenant_id, idempotency_key)
  where idempotency_key is not null;

create unique index if not exists gl_transactions_tenant_source_event_uq
  on gl_transactions (tenant_id, source_event_id)
  where source_event_id is not null;

create index if not exists gl_transactions_tenant_occurred_idx
  on gl_transactions (tenant_id, occurred_on desc);

alter table gl_splits
  add column if not exists value_minor bigint,
  add column if not exists fx_rate double precision,
  add column if not exists inter_entity_counterparty_id uuid references wealth_entities(id),
  add column if not exists reconcile_state text not null default 'n'
    check (reconcile_state in ('n', 'c', 'y'));

update gl_splits set value_minor = amount_minor where value_minor is null;

create index if not exists gl_splits_inter_entity_idx
  on gl_splits (tenant_id, inter_entity_counterparty_id)
  where inter_entity_counterparty_id is not null;

-- Reviewable failure queue for unsupported, ambiguous, closed-period, or unbalanced domain events (#32).
create table ledger_posting_failures (
  id              uuid primary key default gen_random_uuid(),
  tenant_id       uuid not null references tenants(id),
  owner_id        uuid,
  source_event_id uuid,
  idempotency_key text,
  event_type      text not null,
  event_payload   jsonb not null default '{}'::jsonb,
  reason          text not null,
  status          text not null default 'needs_review'
    check (status in ('needs_review', 'resolved', 'dismissed')),
  resolution_note text,
  resolved_by     uuid,
  resolved_at     timestamptz,
  created_at      timestamptz not null default now()
);
create index ledger_posting_failures_tenant_idx on ledger_posting_failures (tenant_id);
create index ledger_posting_failures_status_idx on ledger_posting_failures (tenant_id, status, created_at desc);
create unique index ledger_posting_failures_open_idem_uq
  on ledger_posting_failures (tenant_id, idempotency_key)
  where idempotency_key is not null and status = 'needs_review';

-- ============================================================================
-- 2. Issue #21 & #33 — Dividends, Corporate Actions & FIFO Lot Audit Preservation
-- ============================================================================
alter table investment_lots
  add column if not exists initial_quantity numeric,
  add column if not exists initial_cost_basis_minor bigint;

update investment_lots
  set initial_quantity = quantity,
      initial_cost_basis_minor = cost_basis_minor
  where initial_quantity is null or initial_cost_basis_minor is null;

create table investment_distributions (
  id                    uuid primary key default gen_random_uuid(),
  tenant_id             uuid not null references tenants(id),
  owner_id              uuid,
  entity_id             uuid not null references wealth_entities(id),
  security_id           uuid not null references securities(id),
  kind                  text not null default 'cash_dividend'
    check (kind in ('cash_dividend', 'reinvested_dividend', 'interest', 'return_of_capital')),
  gross_amount_minor    bigint not null check (gross_amount_minor >= 0),
  withholding_tax_minor bigint not null default 0 check (withholding_tax_minor >= 0),
  net_amount_minor      bigint not null check (net_amount_minor >= 0),
  currency              text not null default 'GBP',
  reinvested_quantity   numeric,
  reinvested_lot_id     uuid references investment_lots(id),
  ex_date               date,
  paid_on               date not null default current_date,
  notes                 text,
  created_at            timestamptz not null default now()
);
create index investment_distributions_tenant_idx on investment_distributions (tenant_id);
create index investment_distributions_entity_date_idx
  on investment_distributions (tenant_id, entity_id, paid_on desc);

create table corporate_actions (
  id                   uuid primary key default gen_random_uuid(),
  tenant_id            uuid not null references tenants(id),
  owner_id             uuid,
  entity_id            uuid not null references wealth_entities(id),
  security_id          uuid not null references securities(id),
  target_security_id   uuid references securities(id),
  action_type          text not null
    check (action_type in ('stock_split', 'reverse_split', 'return_of_capital', 'spin_off')),
  effective_date       date not null,
  ratio_numerator      numeric not null default 1 check (ratio_numerator > 0),
  ratio_denominator    numeric not null default 1 check (ratio_denominator > 0),
  cash_amount_minor    bigint not null default 0 check (cash_amount_minor >= 0),
  basis_allocation_pct numeric(7,4)
    check (basis_allocation_pct is null or (basis_allocation_pct >= 0 and basis_allocation_pct <= 100)),
  lot_adjustments      jsonb not null default '[]'::jsonb,
  notes                text,
  created_at           timestamptz not null default now()
);
create index corporate_actions_tenant_idx on corporate_actions (tenant_id);
create index corporate_actions_security_idx
  on corporate_actions (tenant_id, security_id, effective_date desc);

-- ============================================================================
-- 3. Issue #21 — Liabilities, Credit-Line Utilization, Margin LTV & Repayments
-- ============================================================================
create table wealth_liabilities (
  id                          uuid primary key default gen_random_uuid(),
  tenant_id                   uuid not null references tenants(id),
  owner_id                    uuid,
  entity_id                   uuid not null references wealth_entities(id),
  gl_account_id               uuid references gl_accounts(id),
  name                        text not null,
  kind                        text not null default 'loan'
    check (kind in ('mortgage', 'term_loan', 'credit_line', 'margin_loan', 'inter_entity_loan')),
  currency                    text not null default 'GBP',
  principal_outstanding_minor bigint not null default 0 check (principal_outstanding_minor >= 0),
  credit_limit_minor          bigint check (credit_limit_minor is null or credit_limit_minor >= 0),
  collateral_value_minor      bigint check (collateral_value_minor is null or collateral_value_minor >= 0),
  ltv_limit_pct               numeric(6,2)
    check (ltv_limit_pct is null or (ltv_limit_pct > 0 and ltv_limit_pct <= 100)),
  ltv_warning_pct             numeric(6,2)
    check (ltv_warning_pct is null or (ltv_warning_pct > 0 and ltv_warning_pct <= 100)),
  interest_rate_bps           int not null default 0 check (interest_rate_bps >= 0),
  counterparty_entity_id      uuid references wealth_entities(id),
  created_at                  timestamptz not null default now()
);
create index wealth_liabilities_tenant_idx on wealth_liabilities (tenant_id);
create index wealth_liabilities_entity_idx on wealth_liabilities (tenant_id, entity_id);

create table liability_repayments (
  id                uuid primary key default gen_random_uuid(),
  tenant_id         uuid not null references tenants(id),
  owner_id          uuid,
  liability_id      uuid not null references wealth_liabilities(id),
  event_kind        text not null default 'repayment'
    check (event_kind in ('drawdown', 'repayment')),
  principal_minor   bigint not null check (principal_minor >= 0),
  interest_minor    bigint not null default 0 check (interest_minor >= 0),
  currency          text not null default 'GBP',
  occurred_on       date not null default current_date,
  gl_transaction_id uuid references gl_transactions(id),
  memo              text,
  created_at        timestamptz not null default now()
);
create index liability_repayments_tenant_idx on liability_repayments (tenant_id);
create index liability_repayments_liability_idx
  on liability_repayments (tenant_id, liability_id, occurred_on desc);

-- ============================================================================
-- 4. Issue #21 — Authoritative Ownership % Edges & Accounting Period Close/Lock
-- ============================================================================
alter table wealth_entities
  add column if not exists ownership_pct numeric(7,4) not null default 100.0000
    check (ownership_pct > 0 and ownership_pct <= 100);

create table entity_ownership_edges (
  id               uuid primary key default gen_random_uuid(),
  tenant_id        uuid not null references tenants(id),
  owner_id         uuid,
  parent_entity_id uuid not null references wealth_entities(id),
  child_entity_id  uuid not null references wealth_entities(id),
  ownership_pct    numeric(7,4) not null check (ownership_pct > 0 and ownership_pct <= 100),
  effective_from   date not null default current_date,
  notes            text,
  created_at       timestamptz not null default now(),
  check (parent_entity_id <> child_entity_id),
  unique (tenant_id, parent_entity_id, child_entity_id)
);
create index entity_ownership_edges_tenant_idx on entity_ownership_edges (tenant_id);
create index entity_ownership_edges_child_idx on entity_ownership_edges (tenant_id, child_entity_id);
create index entity_ownership_edges_parent_idx on entity_ownership_edges (tenant_id, parent_entity_id);

-- Backfill existing single-parent links into entity_ownership_edges
insert into entity_ownership_edges (tenant_id, owner_id, parent_entity_id, child_entity_id, ownership_pct)
select tenant_id, owner_id, parent_entity_id, id, ownership_pct
from wealth_entities
where parent_entity_id is not null
on conflict (tenant_id, parent_entity_id, child_entity_id) do nothing;

create table accounting_period_locks (
  id              uuid primary key default gen_random_uuid(),
  tenant_id       uuid not null references tenants(id),
  entity_id       uuid references wealth_entities(id),
  period_end_date date not null,
  status          text not null default 'locked'
    check (status in ('locked', 'unlocked')),
  locked_by       uuid not null,
  locked_at       timestamptz not null default now(),
  unlocked_by     uuid,
  unlocked_at     timestamptz,
  unlock_reason   text,
  notes           text,
  created_at      timestamptz not null default now()
);
create index accounting_period_locks_tenant_idx on accounting_period_locks (tenant_id);
create index accounting_period_locks_lookup_idx
  on accounting_period_locks (tenant_id, entity_id, period_end_date desc)
  where status = 'locked';
