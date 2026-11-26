-- M3 (#13, #14, #16) — GoCardless AIS bank connections + unified deduplication,
-- versioned receipt OCR parse runs + tenant merchant-category hints + idempotent expense posting,
-- and live FX/market quote provenance + Principal-only tenant-scoped overrides.

-- ============================================================================
-- 1. Issue #13 — GoCardless AIS bank_connections & unified transaction dedup
-- ============================================================================
create table bank_connections (
  id                    uuid primary key default gen_random_uuid(),
  tenant_id             uuid not null references tenants(id),
  account_id            uuid not null references financial_accounts(id),
  provider              text not null default 'gocardless',
  institution_id        text not null,
  institution_name      text,
  requisition_id        text,
  encrypted_credentials jsonb not null,
  consent_url           text,
  consent_expires_at    timestamptz,
  last_synced_at        timestamptz,
  cursor_date           date,
  status                text not null default 'active'
    check (status in ('active', 'expired', 'disconnected', 'error')),
  last_error            text,
  created_by            uuid,
  created_at            timestamptz not null default now(),
  updated_at            timestamptz not null default now(),
  unique (tenant_id, account_id)
);
create index bank_connections_tenant_idx on bank_connections (tenant_id);

alter table bank_transactions
  add column if not exists dedup_fingerprint text,
  add column if not exists signed_amount_minor bigint;

update bank_transactions
  set signed_amount_minor = case
    when direction = 'debit' then -abs(amount_minor)
    else abs(amount_minor)
  end
  where signed_amount_minor is null;

create unique index if not exists bank_transactions_account_fingerprint_uq
  on bank_transactions (account_id, dedup_fingerprint)
  where dedup_fingerprint is not null;

-- ============================================================================
-- 2. Issue #14 — Versioned receipt OCR parse runs, learning seed & expense link
-- ============================================================================
alter table receipts
  add column if not exists receipt_date date,
  add column if not exists tax_minor bigint,
  add column if not exists category text,
  add column if not exists posted_expense_id uuid references expenses(id);

create unique index if not exists receipts_posted_expense_uq
  on receipts (tenant_id, posted_expense_id)
  where posted_expense_id is not null;

create table receipt_parse_runs (
  id                   uuid primary key default gen_random_uuid(),
  tenant_id            uuid not null references tenants(id),
  receipt_id           uuid not null references receipts(id),
  run_number           int not null,
  model_version        text not null,
  schema_version       text not null,
  raw_extraction       jsonb not null,
  extracted_fields     jsonb not null,
  overall_confidence   numeric not null,
  field_confidences    jsonb not null,
  superseded_by_run_id uuid references receipt_parse_runs(id),
  created_at           timestamptz not null default now(),
  unique (receipt_id, run_number)
);
create index receipt_parse_runs_tenant_idx on receipt_parse_runs (tenant_id);
create index receipt_parse_runs_receipt_idx on receipt_parse_runs (receipt_id, run_number desc);

create table merchant_category_hints (
  id                  uuid primary key default gen_random_uuid(),
  tenant_id           uuid not null references tenants(id),
  normalized_merchant text not null,
  display_merchant    text,
  category            text not null,
  confirmation_count  int not null default 1,
  updated_by          uuid,
  created_at          timestamptz not null default now(),
  updated_at          timestamptz not null default now(),
  unique (tenant_id, normalized_merchant)
);
create index merchant_category_hints_tenant_idx on merchant_category_hints (tenant_id);

-- ============================================================================
-- 3. Issue #16 — FX & market quote provenance metadata + tenant overrides
-- ============================================================================
alter table fx_rates
  add column if not exists provider text,
  add column if not exists observed_at timestamptz not null default now(),
  add column if not exists effective_date date;

update fx_rates
  set provider = coalesce(source, 'seed'),
      effective_date = as_of
  where provider is null or effective_date is null;

alter table fx_rates alter column provider set default 'manual';
alter table fx_rates alter column provider set not null;
alter table fx_rates alter column effective_date set default current_date;
alter table fx_rates alter column effective_date set not null;

alter table security_prices
  add column if not exists provider text,
  add column if not exists observed_at timestamptz not null default now(),
  add column if not exists effective_date date;

update security_prices
  set provider = coalesce(source, 'seed'),
      effective_date = as_of
  where provider is null or effective_date is null;

alter table security_prices alter column provider set default 'manual';
alter table security_prices alter column provider set not null;
alter table security_prices alter column effective_date set default current_date;
alter table security_prices alter column effective_date set not null;

create table tenant_fx_overrides (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references tenants(id),
  base_currency  text not null,
  quote_currency text not null,
  rate           double precision not null check (rate > 0),
  effective_date date not null,
  reason         text not null,
  created_by     uuid not null,
  created_at     timestamptz not null default now(),
  unique (tenant_id, base_currency, quote_currency, effective_date)
);
create index tenant_fx_overrides_tenant_idx on tenant_fx_overrides (tenant_id);
create index tenant_fx_overrides_lookup_idx
  on tenant_fx_overrides (tenant_id, base_currency, quote_currency, effective_date desc);

create table tenant_security_price_overrides (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references tenants(id),
  security_id    uuid not null references securities(id),
  price_minor    bigint not null check (price_minor >= 0),
  currency       text not null,
  effective_date date not null,
  reason         text not null,
  created_by     uuid not null,
  created_at     timestamptz not null default now(),
  unique (tenant_id, security_id, effective_date)
);
create index tenant_security_price_overrides_tenant_idx on tenant_security_price_overrides (tenant_id);
create index tenant_security_price_overrides_lookup_idx
  on tenant_security_price_overrides (tenant_id, security_id, effective_date desc);
