-- M1 (#1, #2, #3, #4) — Complete tenant isolation across every tenant-owned table & outbox,
-- scope unique constraints per-tenant, and add impersonation/correlation/outcome columns to audit_log_entries.

-- ============================================================================
-- 1. Issue #4 — Audit log: real_actor_id, correlation_id, outcome
-- ============================================================================
alter table audit_log_entries add column if not exists real_actor_id uuid;
alter table audit_log_entries add column if not exists correlation_id text;
alter table audit_log_entries add column if not exists outcome text not null default 'allow';

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'audit_log_entries_outcome_chk'
  ) then
    alter table audit_log_entries
      add constraint audit_log_entries_outcome_chk check (outcome in ('allow', 'denied'));
  end if;
end $$;

update audit_log_entries
  set real_actor_id = actor_id
  where real_actor_id is null and actor_id is not null;

create index if not exists audit_log_entries_tenant_at_idx
  on audit_log_entries (tenant_id, at desc);
create index if not exists audit_log_entries_tenant_target_idx
  on audit_log_entries (tenant_id, target_type, target_id, at desc);

-- ============================================================================
-- 2. Issue #1 — Add tenant_id to all remaining tenant-owned tables
-- ============================================================================

-- Insurance & warranties
alter table asset_insurance add column if not exists tenant_id uuid references tenants(id);
update asset_insurance i set tenant_id = a.tenant_id
  from assets a where a.id = i.asset_id and i.tenant_id is null;
update asset_insurance set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_insurance alter column tenant_id set not null;
create index if not exists asset_insurance_tenant_idx on asset_insurance (tenant_id);

alter table asset_warranties add column if not exists tenant_id uuid references tenants(id);
update asset_warranties w set tenant_id = a.tenant_id
  from assets a where a.id = w.asset_id and w.tenant_id is null;
update asset_warranties set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_warranties alter column tenant_id set not null;
create index if not exists asset_warranties_tenant_idx on asset_warranties (tenant_id);

-- Asset move/custody history & join tables
alter table asset_custody_history add column if not exists tenant_id uuid references tenants(id);
update asset_custody_history h set tenant_id = a.tenant_id
  from assets a where a.id = h.asset_id and h.tenant_id is null;
update asset_custody_history set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_custody_history alter column tenant_id set not null;
create index if not exists asset_custody_history_tenant_idx on asset_custody_history (tenant_id);

alter table asset_location_history add column if not exists tenant_id uuid references tenants(id);
update asset_location_history h set tenant_id = a.tenant_id
  from assets a where a.id = h.asset_id and h.tenant_id is null;
update asset_location_history set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_location_history alter column tenant_id set not null;
create index if not exists asset_location_history_tenant_idx on asset_location_history (tenant_id);

alter table asset_group_members add column if not exists tenant_id uuid references tenants(id);
update asset_group_members m set tenant_id = g.tenant_id
  from asset_groups g where g.id = m.group_id and m.tenant_id is null;
update asset_group_members set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_group_members alter column tenant_id set not null;
create index if not exists asset_group_members_tenant_idx on asset_group_members (tenant_id);

alter table asset_tags add column if not exists tenant_id uuid references tenants(id);
update asset_tags atg set tenant_id = a.tenant_id
  from assets a where a.id = atg.asset_id and atg.tenant_id is null;
update asset_tags set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table asset_tags alter column tenant_id set not null;
create index if not exists asset_tags_tenant_idx on asset_tags (tenant_id);

-- Payments & Ledger
alter table bill_payments add column if not exists tenant_id uuid references tenants(id);
update bill_payments bp set tenant_id = b.tenant_id
  from bills b where b.id = bp.bill_id and bp.tenant_id is null;
update bill_payments bp set tenant_id = pm.tenant_id
  from payment_methods pm where pm.id = bp.payment_method_id and bp.tenant_id is null;
update bill_payments set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table bill_payments alter column tenant_id set not null;
create index if not exists bill_payments_tenant_idx on bill_payments (tenant_id);

alter table ledger_accounts add column if not exists tenant_id uuid references tenants(id);
update ledger_accounts set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table ledger_accounts alter column tenant_id set not null;
alter table ledger_accounts drop constraint if exists ledger_accounts_code_key;
create unique index if not exists ledger_accounts_tenant_code_idx on ledger_accounts (tenant_id, code);
create index if not exists ledger_accounts_tenant_idx on ledger_accounts (tenant_id);

alter table ledger_posting_groups add column if not exists tenant_id uuid references tenants(id);
update ledger_posting_groups set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table ledger_posting_groups alter column tenant_id set not null;
create index if not exists ledger_posting_groups_tenant_idx on ledger_posting_groups (tenant_id);

alter table ledger_postings add column if not exists tenant_id uuid references tenants(id);
update ledger_postings lp set tenant_id = g.tenant_id
  from ledger_posting_groups g where g.id = lp.group_id and lp.tenant_id is null;
update ledger_postings set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table ledger_postings alter column tenant_id set not null;
create index if not exists ledger_postings_tenant_idx on ledger_postings (tenant_id);

alter table gl_splits add column if not exists tenant_id uuid references tenants(id);
update gl_splits s set tenant_id = t.tenant_id
  from gl_transactions t where t.id = s.transaction_id and s.tenant_id is null;
update gl_splits set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table gl_splits alter column tenant_id set not null;
create index if not exists gl_splits_tenant_idx on gl_splits (tenant_id);

alter table gl_accounts drop constraint if exists gl_accounts_code_key;
create unique index if not exists gl_accounts_tenant_code_idx on gl_accounts (tenant_id, code);

-- Push devices & Transactional Outbox
alter table device_tokens add column if not exists tenant_id uuid references tenants(id);
update device_tokens dt set tenant_id = u.tenant_id
  from users u where u.id = dt.user_id and dt.tenant_id is null;
update device_tokens set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table device_tokens alter column tenant_id set not null;
create index if not exists device_tokens_tenant_idx on device_tokens (tenant_id);

alter table event_outbox add column if not exists tenant_id uuid references tenants(id);
update event_outbox set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table event_outbox alter column tenant_id set not null;
create index if not exists event_outbox_tenant_seq_idx on event_outbox (tenant_id, seq);

-- Remaining tenant-owned child/link tables
alter table document_links add column if not exists tenant_id uuid references tenants(id);
update document_links dl set tenant_id = d.tenant_id
  from documents d where d.id = dl.document_id and dl.tenant_id is null;
update document_links set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table document_links alter column tenant_id set not null;
create index if not exists document_links_tenant_idx on document_links (tenant_id);

alter table email_attachments add column if not exists tenant_id uuid references tenants(id);
update email_attachments ea set tenant_id = m.tenant_id
  from email_messages m where m.id = ea.message_id and ea.tenant_id is null;
update email_attachments set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table email_attachments alter column tenant_id set not null;
create index if not exists email_attachments_tenant_idx on email_attachments (tenant_id);

alter table entity_tags add column if not exists tenant_id uuid references tenants(id);
update entity_tags et set tenant_id = t.tenant_id
  from tags t where t.id = et.tag_id and et.tenant_id is null;
update entity_tags set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table entity_tags alter column tenant_id set not null;
create index if not exists entity_tags_tenant_idx on entity_tags (tenant_id);

alter table taxonomy_nodes add column if not exists tenant_id uuid references tenants(id);
update taxonomy_nodes tn set tenant_id = tx.tenant_id
  from taxonomies tx where tx.id = tn.taxonomy_id and tn.tenant_id is null;
update taxonomy_nodes set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table taxonomy_nodes alter column tenant_id set not null;
create index if not exists taxonomy_nodes_tenant_idx on taxonomy_nodes (tenant_id);

alter table entity_taxonomy_links add column if not exists tenant_id uuid references tenants(id);
update entity_taxonomy_links etl set tenant_id = tn.tenant_id
  from taxonomy_nodes tn where tn.id = etl.taxonomy_node_id and etl.tenant_id is null;
update entity_taxonomy_links set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table entity_taxonomy_links alter column tenant_id set not null;
create index if not exists entity_taxonomy_links_tenant_idx on entity_taxonomy_links (tenant_id);

alter table incoming_emails add column if not exists tenant_id uuid references tenants(id);
update incoming_emails ie set tenant_id = aa.tenant_id
  from agent_actions aa where aa.email_id = ie.id and ie.tenant_id is null;
update incoming_emails set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table incoming_emails alter column tenant_id set not null;
create index if not exists incoming_emails_tenant_idx on incoming_emails (tenant_id);
alter table agent_actions alter column tenant_id drop default;

alter table list_items add column if not exists tenant_id uuid references tenants(id);
update list_items li set tenant_id = sl.tenant_id
  from shopping_lists sl where sl.id = li.list_id and li.tenant_id is null;
update list_items set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table list_items alter column tenant_id set not null;
create index if not exists list_items_tenant_idx on list_items (tenant_id);

alter table login_identities add column if not exists tenant_id uuid references tenants(id);
update login_identities li set tenant_id = u.tenant_id
  from users u where u.id = li.user_id and li.tenant_id is null;
update login_identities set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table login_identities alter column tenant_id set not null;
create index if not exists login_identities_tenant_idx on login_identities (tenant_id);

alter table maintenance_logs add column if not exists tenant_id uuid references tenants(id);
update maintenance_logs ml set tenant_id = mp.tenant_id
  from maintenance_plans mp where mp.id = ml.plan_id and ml.tenant_id is null;
update maintenance_logs set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table maintenance_logs alter column tenant_id set not null;
create index if not exists maintenance_logs_tenant_idx on maintenance_logs (tenant_id);

alter table match_members add column if not exists tenant_id uuid references tenants(id);
update match_members mm set tenant_id = rm.tenant_id
  from reconciliation_matches rm where rm.id = mm.match_id and mm.tenant_id is null;
update match_members set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table match_members alter column tenant_id set not null;
create index if not exists match_members_tenant_idx on match_members (tenant_id);

alter table product_vendors add column if not exists tenant_id uuid references tenants(id);
update product_vendors pv set tenant_id = p.tenant_id
  from products p where p.id = pv.product_id and pv.tenant_id is null;
update product_vendors set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table product_vendors alter column tenant_id set not null;
create index if not exists product_vendors_tenant_idx on product_vendors (tenant_id);

alter table receipt_line_items add column if not exists tenant_id uuid references tenants(id);
update receipt_line_items rli set tenant_id = r.tenant_id
  from receipts r where r.id = rli.receipt_id and rli.tenant_id is null;
update receipt_line_items set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table receipt_line_items alter column tenant_id set not null;
create index if not exists receipt_line_items_tenant_idx on receipt_line_items (tenant_id);

alter table task_links add column if not exists tenant_id uuid references tenants(id);
update task_links tl set tenant_id = t.tenant_id
  from tasks t where t.id = tl.task_id and tl.tenant_id is null;
update task_links set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table task_links alter column tenant_id set not null;
create index if not exists task_links_tenant_idx on task_links (tenant_id);

alter table trust_settings add column if not exists tenant_id uuid references tenants(id);
update trust_settings set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table trust_settings alter column tenant_id set not null;
alter table trust_settings drop constraint if exists trust_settings_category_key;
create unique index if not exists trust_settings_tenant_category_idx on trust_settings (tenant_id, category);
create index if not exists trust_settings_tenant_idx on trust_settings (tenant_id);

alter table vendor_property_link add column if not exists tenant_id uuid references tenants(id);
update vendor_property_link vpl set tenant_id = v.tenant_id
  from vendors v where v.id = vpl.vendor_id and vpl.tenant_id is null;
update vendor_property_link set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table vendor_property_link alter column tenant_id set not null;
create index if not exists vendor_property_link_tenant_idx on vendor_property_link (tenant_id);

alter table user_property_scopes add column if not exists tenant_id uuid references tenants(id);
update user_property_scopes ups set tenant_id = p.tenant_id
  from properties p where p.id = ups.property_id and ups.tenant_id is null;
update user_property_scopes set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table user_property_scopes alter column tenant_id set not null;
create index if not exists user_property_scopes_tenant_idx on user_property_scopes (tenant_id);

create index if not exists outbound_emails_tenant_idx on outbound_emails (tenant_id);

-- ============================================================================
-- 3. RBAC sets, teams, roles, rules, role_sets & user_roles tenant scoping
-- ============================================================================

-- Decouple single-column role_name FKs so custom role names are tenant-scoped
alter table permission_rules drop constraint if exists permission_rules_role_name_fkey;
alter table role_sets drop constraint if exists role_sets_role_name_fkey;
alter table team_roles drop constraint if exists team_roles_role_name_fkey;
alter table user_roles drop constraint if exists user_roles_role_name_fkey;
alter table roles drop constraint if exists roles_parent_role_fkey;
alter table roles drop constraint if exists roles_name_key;
alter table permission_rules drop constraint if exists permission_rules_role_name_resource_field_key;

-- Roles: seeded roles keep tenant_id IS NULL (shared starter catalogue); custom tenant roles set tenant_id = p.tenantId
alter table roles add column if not exists tenant_id uuid references tenants(id);
create unique index if not exists roles_global_name_idx on roles (name) where tenant_id is null;
create unique index if not exists roles_tenant_name_idx on roles (tenant_id, name) where tenant_id is not null;
create index if not exists roles_tenant_idx on roles (tenant_id);

-- Permission rules: seeded rules keep tenant_id IS NULL; tenant-level edits set tenant_id = p.tenantId (tenant wins)
alter table permission_rules add column if not exists tenant_id uuid references tenants(id);
create unique index if not exists permission_rules_global_uq_idx
  on permission_rules (role_name, resource, coalesce(field, '')) where tenant_id is null;
create unique index if not exists permission_rules_tenant_uq_idx
  on permission_rules (tenant_id, role_name, resource, coalesce(field, '')) where tenant_id is not null;
create index if not exists permission_rules_tenant_idx on permission_rules (tenant_id);

-- Permission sets: system sets have is_system = true and tenant_id is null; custom sets have tenant_id not null
alter table permission_sets add column if not exists tenant_id uuid references tenants(id);
update permission_sets set tenant_id = '7e000000-0000-0000-0000-000000000001'
  where not is_system and tenant_id is null;
alter table permission_sets drop constraint if exists permission_sets_name_key;
do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'permission_sets_tenancy_chk'
  ) then
    alter table permission_sets
      add constraint permission_sets_tenancy_chk
      check ((is_system and tenant_id is null) or (not is_system and tenant_id is not null));
  end if;
end $$;
create unique index if not exists permission_sets_system_name_idx
  on permission_sets (name) where tenant_id is null and deleted_at is null;
create unique index if not exists permission_sets_tenant_name_idx
  on permission_sets (tenant_id, name) where tenant_id is not null and deleted_at is null;
create index if not exists permission_sets_tenant_idx on permission_sets (tenant_id);

-- Role-to-set attachments: tenant-scoped
alter table role_sets add column if not exists tenant_id uuid references tenants(id);
update role_sets set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table role_sets alter column tenant_id set not null;
alter table role_sets drop constraint if exists role_sets_pkey;
alter table role_sets add primary key (tenant_id, role_name, set_id);
create index if not exists role_sets_tenant_idx on role_sets (tenant_id);

-- Multi-role user assignments: tenant-scoped
alter table user_roles add column if not exists tenant_id uuid references tenants(id);
update user_roles ur set tenant_id = u.tenant_id
  from users u where u.id = ur.user_id and ur.tenant_id is null;
update user_roles set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table user_roles alter column tenant_id set not null;
alter table user_roles drop constraint if exists user_roles_pkey;
alter table user_roles add primary key (tenant_id, user_id, role_name);
create index if not exists user_roles_tenant_idx on user_roles (tenant_id);

-- Teams & team membership/roles/scopes: strictly tenant-owned
alter table teams add column if not exists tenant_id uuid references tenants(id);
update teams set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table teams alter column tenant_id set not null;
create index if not exists teams_tenant_idx on teams (tenant_id);

alter table team_members add column if not exists tenant_id uuid references tenants(id);
update team_members tm set tenant_id = t.tenant_id
  from teams t where t.id = tm.team_id and tm.tenant_id is null;
update team_members set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table team_members alter column tenant_id set not null;
create index if not exists team_members_tenant_idx on team_members (tenant_id);

alter table team_roles add column if not exists tenant_id uuid references tenants(id);
update team_roles tr set tenant_id = t.tenant_id
  from teams t where t.id = tr.team_id and tr.tenant_id is null;
update team_roles set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table team_roles alter column tenant_id set not null;
create index if not exists team_roles_tenant_idx on team_roles (tenant_id);

alter table team_property_scopes add column if not exists tenant_id uuid references tenants(id);
update team_property_scopes tps set tenant_id = t.tenant_id
  from teams t where t.id = tps.team_id and tps.tenant_id is null;
update team_property_scopes set tenant_id = '7e000000-0000-0000-0000-000000000001' where tenant_id is null;
alter table team_property_scopes alter column tenant_id set not null;
create index if not exists team_property_scopes_tenant_idx on team_property_scopes (tenant_id);

-- ============================================================================
-- 4. Hybrid system + tenant override catalogues & tenant-scoped unique keys
-- ============================================================================

-- Category templates: system defaults have tenant_id IS NULL; custom overrides set tenant_id = p.tenantId
alter table category_templates add column if not exists tenant_id uuid references tenants(id);
create index if not exists category_templates_tenant_vertical_idx
  on category_templates (tenant_id, vertical_key, version desc);

-- Securities: seeded market tickers keep tenant_id IS NULL; tenant-created securities set tenant_id = p.tenantId
alter table securities add column if not exists tenant_id uuid references tenants(id);
alter table securities drop constraint if exists securities_symbol_key;
create unique index if not exists securities_global_symbol_idx on securities (symbol) where tenant_id is null;
create unique index if not exists securities_tenant_symbol_idx on securities (tenant_id, symbol) where tenant_id is not null;
create index if not exists securities_tenant_idx on securities (tenant_id);

-- Tenant-scoped unique constraints on existing tenant_id tables
alter table calendar_event_refs drop constraint if exists calendar_event_refs_google_event_id_key;
create unique index if not exists calendar_event_refs_tenant_google_idx
  on calendar_event_refs (tenant_id, google_event_id) where google_event_id is not null;

alter table custom_field_definitions drop constraint if exists custom_field_definitions_entity_type_key_key;
alter table custom_field_definitions add constraint custom_field_definitions_tenant_entity_key_uq
  unique (tenant_id, entity_type, key);

alter table brand_usage drop constraint if exists brand_usage_pkey;
alter table brand_usage add primary key (tenant_id, brand_id, owner_id);

alter table entity_documents drop constraint if exists entity_documents_entity_type_entity_id_key;
alter table entity_documents add constraint entity_documents_tenant_entity_uq
  unique (tenant_id, entity_type, entity_id);

alter table search_index drop constraint if exists search_index_pkey;
alter table search_index add primary key (tenant_id, entity_type, entity_id);
