-- V4_24_0: Multi-login Cognito / federated identity associations per user + workspace user invitations (#11, F01, F46).

alter table login_identities
  add column if not exists provider_subject text,
  add column if not exists display_label    text,
  add column if not exists email_verified   boolean not null default true;

update login_identities
   set provider_subject = cognito_sub
 where provider_subject is null;

create index if not exists login_identities_tenant_user_idx
  on login_identities (tenant_id, user_id);

create index if not exists login_identities_provider_subj_idx
  on login_identities (provider, provider_subject)
  where provider_subject is not null;

create table if not exists workspace_invites (
  id           uuid primary key default gen_random_uuid(),
  tenant_id    uuid not null references tenants(id),
  user_id      uuid not null references users(id),
  email        citext not null,
  role         text not null,
  property_ids uuid[] not null default '{}',
  token_hash   text not null unique,
  invited_by   uuid references users(id),
  expires_at   timestamptz not null,
  accepted_at  timestamptz,
  revoked_at   timestamptz,
  created_at   timestamptz not null default now()
);

create index if not exists workspace_invites_tenant_idx
  on workspace_invites (tenant_id);

create index if not exists workspace_invites_user_idx
  on workspace_invites (tenant_id, user_id);
