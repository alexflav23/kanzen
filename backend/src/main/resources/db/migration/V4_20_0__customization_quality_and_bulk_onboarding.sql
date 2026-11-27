-- M4 (#29, #30) — Deepen templates/custom-fields/taxonomies/tag guards, tenant-safe completeness
-- caching & explainable duplicate/anomaly/unknown-key scans, isolated CSV bulk import staging/commit/undo,
-- and extended non-destructive asset restructure operations (regroup, convert, reallocate).

-- ============================================================================
-- 1. Issue #29 — Custom fields: select/enum options with stable IDs & display labels
-- ============================================================================
alter table custom_field_definitions drop constraint if exists custom_field_definitions_type_check;
alter table custom_field_definitions add constraint custom_field_definitions_type_check
  check (type in ('text', 'string', 'number', 'money', 'date', 'bool', 'enum', 'select', 'url'));

alter table custom_field_definitions add column if not exists display_label text;
alter table custom_field_definitions add column if not exists enum_options jsonb not null default '[]'::jsonb;
alter table custom_field_definitions add column if not exists required boolean not null default false;
alter table custom_field_definitions add column if not exists updated_at timestamptz not null default now();

update custom_field_definitions
  set display_label = label
  where display_label is null;

create index if not exists taxonomy_nodes_tax_sort_idx
  on taxonomy_nodes (tenant_id, taxonomy_id, sort_order, name);

-- ============================================================================
-- 2. Issue #29 — Data quality flags (unknown_key + merge routing), completeness cache & scan telemetry
-- ============================================================================
alter table asset_quality_flags drop constraint if exists asset_quality_flags_kind_check;
alter table asset_quality_flags add constraint asset_quality_flags_kind_check
  check (kind in (
    'missing_photo', 'missing_location', 'missing_proof', 'expensive_no_proof',
    'suspected_duplicate', 'anomaly', 'no_category', 'unknown_key'
  ));

alter table asset_quality_flags drop constraint if exists asset_quality_flags_status_check;
alter table asset_quality_flags add constraint asset_quality_flags_status_check
  check (status in ('open', 'resolved', 'dismissed', 'merged'));

alter table asset_quality_flags add column if not exists resolution_note text;
alter table asset_quality_flags add column if not exists routed_op_id uuid references restructure_operations(id);

drop index if exists asset_quality_flags_open_idx;
create unique index if not exists asset_quality_flags_open_idx
  on asset_quality_flags (tenant_id, asset_id, kind)
  where status = 'open';

create table if not exists asset_completeness_cache (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references tenants(id),
  asset_id       uuid not null references assets(id) on delete cascade,
  score          int not null check (score >= 0 and score <= 100),
  missing_checks jsonb not null default '[]'::jsonb,
  computed_at    timestamptz not null default now(),
  unique (tenant_id, asset_id)
);

create index if not exists asset_completeness_cache_tenant_idx
  on asset_completeness_cache (tenant_id);

-- Deterministic, tenant-safe cache invalidation triggers across asset, document, valuation & schema writes
create or replace function invalidate_asset_completeness_on_asset()
returns trigger
language plpgsql
as $$
begin
  if tg_op = 'DELETE' then
    delete from asset_completeness_cache
      where tenant_id = old.tenant_id and asset_id = old.id;
    return old;
  else
    delete from asset_completeness_cache
      where tenant_id = new.tenant_id and asset_id = new.id;
    return new;
  end if;
end;
$$;

drop trigger if exists assets_completeness_invalidate_trg on assets;
create trigger assets_completeness_invalidate_trg
  after update or delete on assets
  for each row execute function invalidate_asset_completeness_on_asset();

create or replace function invalidate_asset_completeness_on_doc_link()
returns trigger
language plpgsql
as $$
begin
  if tg_op = 'DELETE' then
    if old.target_type = 'asset' then
      delete from asset_completeness_cache
        where tenant_id = old.tenant_id and asset_id = old.target_id;
    end if;
    return old;
  else
    if new.target_type = 'asset' then
      delete from asset_completeness_cache
        where tenant_id = new.tenant_id and asset_id = new.target_id;
    end if;
    if tg_op = 'UPDATE' and old.target_type = 'asset' and old.target_id <> new.target_id then
      delete from asset_completeness_cache
        where tenant_id = old.tenant_id and asset_id = old.target_id;
    end if;
    return new;
  end if;
end;
$$;

drop trigger if exists doc_links_completeness_invalidate_trg on document_links;
create trigger doc_links_completeness_invalidate_trg
  after insert or update or delete on document_links
  for each row execute function invalidate_asset_completeness_on_doc_link();

create or replace function invalidate_asset_completeness_on_document()
returns trigger
language plpgsql
as $$
declare
  v_doc_id uuid := coalesce(new.id, old.id);
  v_tenant_id uuid := coalesce(new.tenant_id, old.tenant_id);
begin
  delete from asset_completeness_cache
    where tenant_id = v_tenant_id
      and asset_id in (
        select target_id from document_links
        where document_id = v_doc_id
          and target_type = 'asset'
          and tenant_id = v_tenant_id
      );
  if tg_op = 'DELETE' then
    return old;
  else
    return new;
  end if;
end;
$$;

drop trigger if exists documents_completeness_invalidate_trg on documents;
create trigger documents_completeness_invalidate_trg
  after update or delete on documents
  for each row execute function invalidate_asset_completeness_on_document();

create or replace function invalidate_asset_completeness_on_valuation()
returns trigger
language plpgsql
as $$
begin
  if tg_op = 'DELETE' then
    delete from asset_completeness_cache
      where tenant_id = old.tenant_id and asset_id = old.asset_id;
    return old;
  else
    delete from asset_completeness_cache
      where tenant_id = new.tenant_id and asset_id = new.asset_id;
    return new;
  end if;
end;
$$;

drop trigger if exists valuations_completeness_invalidate_trg on asset_valuation_snapshots;
create trigger valuations_completeness_invalidate_trg
  after insert or update or delete on asset_valuation_snapshots
  for each row execute function invalidate_asset_completeness_on_valuation();

create or replace function invalidate_asset_completeness_on_template()
returns trigger
language plpgsql
as $$
declare
  v_tenant_id uuid := coalesce(new.tenant_id, old.tenant_id);
  v_vertical text := coalesce(new.vertical_key, old.vertical_key);
begin
  if v_tenant_id is not null then
    delete from asset_completeness_cache
      where tenant_id = v_tenant_id
        and asset_id in (
          select id from assets where tenant_id = v_tenant_id and vertical = v_vertical
        );
  else
    delete from asset_completeness_cache
      where asset_id in (
        select id from assets where vertical = v_vertical
      );
  end if;
  if tg_op = 'DELETE' then
    return old;
  else
    return new;
  end if;
end;
$$;

drop trigger if exists templates_completeness_invalidate_trg on category_templates;
create trigger templates_completeness_invalidate_trg
  after insert or update or delete on category_templates
  for each row execute function invalidate_asset_completeness_on_template();

create or replace function invalidate_asset_completeness_on_custom_field()
returns trigger
language plpgsql
as $$
declare
  v_tenant_id uuid := coalesce(new.tenant_id, old.tenant_id);
  v_entity_type text := coalesce(new.entity_type, old.entity_type);
begin
  if v_entity_type = 'asset' then
    delete from asset_completeness_cache where tenant_id = v_tenant_id;
  end if;
  if tg_op = 'DELETE' then
    return old;
  else
    return new;
  end if;
end;
$$;

drop trigger if exists custom_fields_completeness_invalidate_trg on custom_field_definitions;
create trigger custom_fields_completeness_invalidate_trg
  after insert or update or delete on custom_field_definitions
  for each row execute function invalidate_asset_completeness_on_custom_field();

create table if not exists quality_scan_runs (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references tenants(id),
  trigger_mode       text not null default 'manual' check (trigger_mode in ('manual', 'scheduled')),
  idempotency_key    text,
  assets_scanned     int not null default 0,
  flags_raised       int not null default 0,
  duplicates_found   int not null default 0,
  anomalies_found    int not null default 0,
  unknown_keys_found int not null default 0,
  duration_ms        bigint not null default 0,
  triggered_by       uuid references users(id),
  created_at         timestamptz not null default now()
);

create index if not exists quality_scan_runs_tenant_idx
  on quality_scan_runs (tenant_id, created_at desc);

create unique index if not exists quality_scan_runs_idempotency_uq_idx
  on quality_scan_runs (tenant_id, idempotency_key)
  where idempotency_key is not null;

-- ============================================================================
-- 3. Issue #30 — Isolated CSV bulk import staging, mapping, validation & resumable commit
-- ============================================================================
create table if not exists bulk_import_batches (
  id              uuid primary key default gen_random_uuid(),
  tenant_id       uuid not null references tenants(id),
  target_domain   text not null check (target_domain in ('assets', 'vendors', 'products', 'people')),
  filename        text not null,
  headers         jsonb not null default '[]'::jsonb,
  column_mapping  jsonb not null default '{}'::jsonb,
  status          text not null default 'staged'
                    check (status in ('staged', 'validated', 'committed', 'undone', 'failed')),
  summary_report  jsonb not null default '{}'::jsonb,
  idempotency_key text,
  created_by      uuid not null references users(id),
  committed_at    timestamptz,
  undone_at       timestamptz,
  created_at      timestamptz not null default now(),
  updated_at      timestamptz not null default now()
);

create index if not exists bulk_import_batches_tenant_idx
  on bulk_import_batches (tenant_id, created_at desc);

create unique index if not exists bulk_import_batches_tenant_idempotency_uq_idx
  on bulk_import_batches (tenant_id, idempotency_key)
  where idempotency_key is not null;

create table if not exists bulk_import_rows (
  id                  uuid primary key default gen_random_uuid(),
  tenant_id           uuid not null references tenants(id),
  batch_id            uuid not null references bulk_import_batches(id) on delete cascade,
  row_number          int not null,
  raw_data            jsonb not null default '{}'::jsonb,
  normalized_data     jsonb not null default '{}'::jsonb,
  validation_errors   jsonb not null default '[]'::jsonb,
  duplicate_of_id     uuid,
  duplicate_reason    text,
  resolution          text not null default 'import'
                        check (resolution in ('import', 'skip', 'update_existing')),
  committed_entity_id uuid,
  previous_snapshot   jsonb,
  created_at          timestamptz not null default now(),
  updated_at          timestamptz not null default now(),
  unique (tenant_id, batch_id, row_number)
);

create index if not exists bulk_import_rows_tenant_idx
  on bulk_import_rows (tenant_id);

create index if not exists bulk_import_rows_batch_idx
  on bulk_import_rows (tenant_id, batch_id, row_number);
