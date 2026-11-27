-- M4 (#18, #22) — Complete product detail, taxonomy/location/supplier links, immutable stock movements,
-- persisted tenant purchase history + predictive replenishment suggestions, and brand models/aliases/moderation.

create extension if not exists pg_trgm;

-- ============================================================================
-- 1. Issue #22 — Enrich products, product_vendors, list_items & stock ledger
-- ============================================================================
alter table products
  add column if not exists location_id uuid references locations(id),
  add column if not exists taxonomy_node_id uuid references taxonomy_nodes(id),
  add column if not exists preferred_vendor_id uuid references vendors(id),
  add column if not exists brand_id uuid references brands(id),
  add column if not exists current_qty numeric not null default 0,
  add column if not exists min_stock_qty numeric,
  add column if not exists reorder_qty numeric,
  add column if not exists manual_cadence_days numeric;

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'products_stock_status_chk'
  ) then
    alter table products
      add constraint products_stock_status_chk
      check (stock_status in ('in_stock', 'low', 'out', 'out_of_stock'));
  end if;
end $$;

create index if not exists products_tenant_property_idx on products (tenant_id, property_id);
create index if not exists products_tenant_location_idx on products (tenant_id, location_id);
create index if not exists products_tenant_status_idx on products (tenant_id, stock_status);

update products
  set current_qty = case
        when stock_status in ('out', 'out_of_stock') then 0
        when stock_status = 'low' then 1
        else 4
      end,
      min_stock_qty = 2,
      reorder_qty = 6
  where id in (
    'e0000000-0000-0000-0000-000000000001',
    'e0000000-0000-0000-0000-000000000002',
    'e0000000-0000-0000-0000-000000000003'
  ) and min_stock_qty is null;

update products p
  set location_id = '60000000-0000-0000-0000-000000000002'
  where p.id in (
    'e0000000-0000-0000-0000-000000000001',
    'e0000000-0000-0000-0000-000000000002',
    'e0000000-0000-0000-0000-000000000003'
  )
    and p.location_id is null
    and exists (
      select 1 from locations l
      where l.id = '60000000-0000-0000-0000-000000000002' and l.tenant_id = p.tenant_id
    );

-- Backfill full-text search_index for existing products
insert into search_index (tenant_id, entity_type, entity_id, title, subtitle, fts)
select p.tenant_id,
       'product',
       p.id,
       p.name,
       nullif(concat_ws(' · ', p.preferred_spec, p.unit), ''),
       to_tsvector('english', p.name || ' ' || coalesce(p.preferred_spec, '') || ' ' || coalesce(p.unit, ''))
from products p
where p.deleted_at is null
on conflict (tenant_id, entity_type, entity_id)
do update set
  title = excluded.title,
  subtitle = excluded.subtitle,
  fts = excluded.fts;

alter table product_vendors
  add column if not exists vendor_id uuid references vendors(id),
  add column if not exists sku text,
  add column if not exists unit_price_minor bigint check (unit_price_minor is null or unit_price_minor >= 0),
  add column if not exists currency text,
  add column if not exists lead_time_days int check (lead_time_days is null or lead_time_days >= 0),
  add column if not exists created_at timestamptz not null default now();

create index if not exists product_vendors_tenant_product_idx
  on product_vendors (tenant_id, product_id);

alter table list_items
  add column if not exists product_id uuid references products(id);

create index if not exists list_items_tenant_product_idx
  on list_items (tenant_id, product_id)
  where product_id is not null;

create table product_stock_movements (
  id               uuid primary key default gen_random_uuid(),
  tenant_id        uuid not null references tenants(id),
  product_id       uuid not null references products(id),
  delta_qty        numeric not null default 0,
  resulting_qty    numeric not null default 0,
  previous_status  text,
  resulting_status text not null
    check (resulting_status in ('in_stock', 'low', 'out', 'out_of_stock')),
  reason           text not null
    check (reason in ('restock', 'consumption', 'adjustment', 'audit_count', 'mark_low', 'mark_out')),
  notes            text,
  actor_id         uuid,
  created_at       timestamptz not null default now()
);
create index product_stock_movements_tenant_idx on product_stock_movements (tenant_id);
create index product_stock_movements_product_idx
  on product_stock_movements (tenant_id, product_id, created_at desc);

-- ============================================================================
-- 2. Issue #18 — Persisted purchase history & reviewable replenishment
-- ============================================================================
create table product_purchase_events (
  id           uuid primary key default gen_random_uuid(),
  tenant_id    uuid not null references tenants(id),
  product_id   uuid not null references products(id),
  purchased_on date not null,
  quantity     numeric not null default 1 check (quantity > 0),
  amount_minor bigint,
  currency     text,
  vendor_id    uuid references vendors(id),
  source_type  text not null
    check (source_type in ('receipt', 'expense', 'list_item', 'stock_restock', 'manual')),
  source_id    uuid,
  excluded     boolean not null default false,
  notes        text,
  created_at   timestamptz not null default now()
);
create index product_purchase_events_tenant_idx on product_purchase_events (tenant_id);
create index product_purchase_events_lookup_idx
  on product_purchase_events (tenant_id, product_id, purchased_on desc);
create unique index product_purchase_events_source_uq
  on product_purchase_events (tenant_id, product_id, source_type, source_id)
  where source_id is not null;

create table replenishment_suggestions (
  id                    uuid primary key default gen_random_uuid(),
  tenant_id             uuid not null references tenants(id),
  product_id            uuid not null references products(id),
  trigger_kind          text not null default 'cadence_scan'
    check (trigger_kind in ('cadence_scan', 'low_stock', 'out_of_stock')),
  predicted_due_on      date,
  cadence_days          numeric,
  confidence            numeric not null default 0 check (confidence >= 0 and confidence <= 1),
  evidence              jsonb not null default '{}'::jsonb,
  status                text not null default 'pending'
    check (status in ('pending', 'accepted', 'deferred', 'dismissed')),
  deferred_until        date,
  override_cadence_days numeric,
  target_list_id        uuid references shopping_lists(id),
  created_list_item_id  uuid references list_items(id),
  reviewed_by           uuid,
  reviewed_at           timestamptz,
  created_at            timestamptz not null default now()
);
create index replenishment_suggestions_tenant_idx on replenishment_suggestions (tenant_id);
create index replenishment_suggestions_active_idx
  on replenishment_suggestions (tenant_id, status, predicted_due_on);
create index replenishment_suggestions_product_idx
  on replenishment_suggestions (tenant_id, product_id, created_at desc);

-- Link demo receipt line items to seeded products where brand matches (within same tenant)
update receipt_line_items rli
  set product_id = 'e0000000-0000-0000-0000-000000000001'
  where rli.receipt_id = '4b000000-0000-0000-0000-000000000001'
    and rli.brand_norm = 'nespresso'
    and rli.product_id is null
    and exists (
      select 1 from products p
      where p.id = 'e0000000-0000-0000-0000-000000000001' and p.tenant_id = rli.tenant_id
    );

update receipt_line_items rli
  set product_id = 'e0000000-0000-0000-0000-000000000003'
  where rli.receipt_id = '4b000000-0000-0000-0000-000000000001'
    and rli.brand_norm = 'frantoia'
    and rli.product_id is null
    and exists (
      select 1 from products p
      where p.id = 'e0000000-0000-0000-0000-000000000003' and p.tenant_id = rli.tenant_id
    );

update receipt_line_items rli
  set product_id = 'e0000000-0000-0000-0000-000000000002'
  where rli.receipt_id = '4b000000-0000-0000-0000-000000000001'
    and rli.brand_norm = 'finish'
    and rli.product_id is null
    and exists (
      select 1 from products p
      where p.id = 'e0000000-0000-0000-0000-000000000002' and p.tenant_id = rli.tenant_id
    );

-- Seed sample purchase history for default demo household supplies
insert into product_purchase_events (id, tenant_id, product_id, purchased_on, quantity, amount_minor, currency, source_type, notes)
select v.id::uuid,
       p.tenant_id,
       p.id,
       (current_date - (v.days_ago || ' days')::interval)::date,
       v.qty,
       v.amt,
       'GBP',
       'manual',
       v.note
from (values
  ('e4000000-0000-0000-0000-000000000001', 'e0000000-0000-0000-0000-000000000001', 42, 2, 6400, 'Bi-weekly Nespresso sleeve restock'),
  ('e4000000-0000-0000-0000-000000000002', 'e0000000-0000-0000-0000-000000000001', 28, 2, 6400, 'Bi-weekly Nespresso sleeve restock'),
  ('e4000000-0000-0000-0000-000000000003', 'e0000000-0000-0000-0000-000000000001', 14, 2, 6400, 'Bi-weekly Nespresso sleeve restock'),
  ('e4000000-0000-0000-0000-000000000004', 'e0000000-0000-0000-0000-000000000003', 60, 2, 2560, 'Monthly olive oil order'),
  ('e4000000-0000-0000-0000-000000000005', 'e0000000-0000-0000-0000-000000000003', 30, 2, 2560, 'Monthly olive oil order')
) as v(id, prod_id, days_ago, qty, amt, note)
join products p on p.id = v.prod_id::uuid
on conflict (id) do nothing;

-- ============================================================================
-- 3. Issue #22 — Global Brand Catalogue models, aliases & moderation metadata
-- ============================================================================
alter table brands
  add column if not exists merged_into_id uuid references brands(id),
  add column if not exists verified_by uuid,
  add column if not exists verified_at timestamptz;

create index if not exists brands_normalized_trgm_idx on brands using gin (normalized gin_trgm_ops);

create table brand_models (
  id             uuid primary key default gen_random_uuid(),
  brand_id       uuid not null references brands(id),
  name           text not null,
  normalized     text not null,
  reference_code text,
  status         text not null default 'verified' check (status in ('verified', 'community')),
  usage_count    bigint not null default 0,
  created_by     uuid,
  created_at     timestamptz not null default now(),
  deleted_at     timestamptz,
  unique (brand_id, normalized)
);
create index brand_models_brand_norm_idx on brand_models (brand_id, normalized);
create index brand_models_trgm_idx on brand_models using gin (normalized gin_trgm_ops);

create table brand_aliases (
  id               uuid primary key default gen_random_uuid(),
  brand_id         uuid not null references brands(id),
  alias            text not null,
  normalized_alias text not null,
  created_by       uuid,
  created_at       timestamptz not null default now(),
  unique (brand_id, normalized_alias)
);
create index brand_aliases_norm_idx on brand_aliases (normalized_alias);
create index brand_aliases_brand_idx on brand_aliases (brand_id);
create index brand_aliases_trgm_idx on brand_aliases using gin (normalized_alias gin_trgm_ops);

-- Seed household appliance & supply brands into global catalogue
insert into brands (name, normalized, category, status, usage_count) values
  ('Miele', 'miele', 'appliances', 'verified', 420),
  ('Gaggenau', 'gaggenau', 'appliances', 'verified', 390),
  ('Sub-Zero', 'sub-zero', 'appliances', 'verified', 370),
  ('Wolf', 'wolf', 'appliances', 'verified', 350),
  ('Dyson', 'dyson', 'appliances', 'verified', 340),
  ('V-ZUG', 'v-zug', 'appliances', 'verified', 300),
  ('Nespresso', 'nespresso', 'supplies', 'verified', 380),
  ('Aesop', 'aesop', 'supplies', 'verified', 340),
  ('Frantoia', 'frantoia', 'supplies', 'verified', 260),
  ('Finish', 'finish', 'supplies', 'verified', 250)
on conflict (category, normalized) do nothing;

-- Seed canonical brand aliases (abbreviations & common shorthand)
insert into brand_aliases (brand_id, alias, normalized_alias)
select b.id, a.alias, lower(trim(a.alias))
from (values
  ('watches',    'audemars piguet',     'AP'),
  ('watches',    'audemars piguet',     'Audemars'),
  ('watches',    'patek philippe',      'PP'),
  ('watches',    'patek philippe',      'Patek'),
  ('watches',    'vacheron constantin', 'VC'),
  ('watches',    'vacheron constantin', 'Vacheron'),
  ('watches',    'jaeger-lecoultre',    'JLC'),
  ('watches',    'jaeger-lecoultre',    'Jaeger'),
  ('watches',    'a. lange & söhne',    'ALS'),
  ('watches',    'a. lange & söhne',    'Lange'),
  ('watches',    'a. lange & söhne',    'Lange & Sohne'),
  ('watches',    'richard mille',       'RM'),
  ('vehicles',   'volkswagen',          'VW'),
  ('vehicles',   'mercedes-benz',       'Merc'),
  ('vehicles',   'mercedes-benz',       'MB'),
  ('vehicles',   'mercedes-benz',       'Mercedes'),
  ('vehicles',   'land rover',          'JLR'),
  ('vehicles',   'range rover',         'JLR'),
  ('vehicles',   'range rover',         'Land Rover'),
  ('vehicles',   'rolls-royce',         'RR'),
  ('vehicles',   'aston martin',        'Aston'),
  ('jewellery',  'van cleef & arpels',  'VCA'),
  ('jewellery',  'van cleef & arpels',  'Van Cleef'),
  ('jewellery',  'tiffany & co.',       'Tiffany')
) as a(cat, brand_norm, alias)
join brands b on b.category = a.cat and b.normalized = a.brand_norm and b.deleted_at is null
on conflict (brand_id, normalized_alias) do nothing;

-- Seed curated brand models across vehicles, watches, and household appliances
insert into brand_models (brand_id, name, normalized, reference_code, status, usage_count)
select b.id, m.model_name, lower(trim(m.model_name)), m.ref_code, 'verified', m.pop
from (values
  ('vehicles',   'porsche',          '911 GT3 Touring',           '992',    220),
  ('vehicles',   'porsche',          'Taycan Turbo S',            'J1',     200),
  ('vehicles',   'porsche',          'Taycan',                    'J1',     210),
  ('vehicles',   'porsche',          'Cayenne Turbo GT',          'E3',     180),
  ('vehicles',   'porsche',          '911 Carrera GTS',           '992',    190),
  ('vehicles',   'porsche',          'Panamera',                  'G3',     150),
  ('vehicles',   'ferrari',          '296 GTB',                   'F171',   190),
  ('vehicles',   'ferrari',          'Purosangue',                'F175',   185),
  ('vehicles',   'ferrari',          'Roma',                      'F169',   170),
  ('vehicles',   'range rover',      'Range Rover Autobiography', 'L460',   210),
  ('vehicles',   'range rover',      'Range Rover Sport SV',      'L461',   190),
  ('vehicles',   'land rover',       'Defender 110',              'L663',   215),
  ('vehicles',   'mercedes-benz',    'G 63 AMG',                  'W463',   205),
  ('vehicles',   'mercedes-benz',    'S 580 L',                   'W223',   180),
  ('vehicles',   'volkswagen',       'Golf R',                    'MK8',    160),
  ('watches',    'patek philippe',   'Nautilus 5711',             '5711/1A', 260),
  ('watches',    'patek philippe',   'Calatrava',                 '6119G',  230),
  ('watches',    'patek philippe',   'Aquanaut',                  '5167A',  240),
  ('watches',    'patek philippe',   'Grand Complications',       '5270P',  210),
  ('watches',    'rolex',            'Submariner Date',           '126610LN', 270),
  ('watches',    'rolex',            'Cosmograph Daytona',        '126500LN', 265),
  ('watches',    'rolex',            'GMT-Master II',             '126710BLRO', 255),
  ('watches',    'rolex',            'Day-Date 40',               '228238', 240),
  ('watches',    'audemars piguet',  'Royal Oak Jumbo',           '16202ST', 255),
  ('watches',    'audemars piguet',  'Royal Oak Offshore',        '26420SO', 210),
  ('watches',    'audemars piguet',  'Code 11.59',                '15210BC', 180),
  ('appliances', 'miele',            'G 7000',                    'G7000',  230),
  ('appliances', 'miele',            'W1 TwinDos',                'WWV980', 210),
  ('appliances', 'miele',            'Triflex HX2',               'HX2',    195),
  ('appliances', 'miele',            'CM 6360 MilkPerfection',    'CM6360', 185),
  ('appliances', 'gaggenau',         '400 Series Combi-Steam',    'BS470',  190),
  ('appliances', 'sub-zero',         'Designer Wine Storage',     'IW-24',  185)
) as m(cat, brand_norm, model_name, ref_code, pop)
join brands b on b.category = m.cat and b.normalized = m.brand_norm and b.deleted_at is null
on conflict (brand_id, normalized) do nothing;
