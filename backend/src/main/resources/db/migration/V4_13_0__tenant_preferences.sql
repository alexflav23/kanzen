-- F-system: durable, tenant-scoped financial & vault preferences (replaces hardcoded Settings.tsx arrays).
create table if not exists tenant_preferences (
  tenant_id                    uuid primary key references tenants(id) on delete cascade,
  approval_threshold_gbp_minor bigint not null default 150000,
  approval_threshold_sgd_minor bigint not null default 250000,
  display_currency             text not null default 'native',
  variance_flag_pct            int not null default 15,
  bill_reminder_days           int not null default 5,
  onepassword_vaults           text[] not null default array[]::text[],
  updated_at                   timestamptz not null default now(),
  updated_by                   uuid references users(id)
);

-- Seed the Demo Household ('default' tenant) with its sample vault references; newly created real tenants start clean.
insert into tenant_preferences (
  tenant_id, approval_threshold_gbp_minor, approval_threshold_sgd_minor,
  display_currency, variance_flag_pct, bill_reminder_days, onepassword_vaults
) values (
  '7e000000-0000-0000-0000-000000000001', 150000, 250000,
  'native', 15, 5, array['Wardian — Apt 5206', 'Singapore Residence']
) on conflict (tenant_id) do nothing;
