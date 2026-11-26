# Kanzen — Staging Deploy Runbook

> **Status: unverified engineering draft — do not treat as a copy-paste launch
> runbook (reconciled `2026-11-26` at `d7b7ad5`).** Terraform, packaging, and NixOS
> declarations exist and validate syntactically, but no successful staging
> apply/rehearsal is recorded. Authoritative status lives in
> [`specs/00-implementation-checkpoint.md`](specs/00-implementation-checkpoint.md) and
> binding decisions in [`specs/03-decision-register.md`](specs/03-decision-register.md).
> Known storage, artifact rollout/rollback, CI/E2E, observability, and auth bootstrap
> gaps are tracked in [#7](https://github.com/alexflav23/kanzen/issues/7)–[#11](https://github.com/alexflav23/kanzen/issues/11)
> and the staging rehearsal in [#26](https://github.com/alexflav23/kanzen/issues/26).
> Resolve those issues and revalidate every command before using this document.

This file records the intended staging sequence. Region is **eu-west-1**
throughout. In deployed environments, container/ALB ports use `:8080` (API/WS) and
`:9990` (`/health`, with `:9464` metrics pending [#10](https://github.com/alexflav23/kanzen/issues/10)), whereas local Docker
development uses the `+20000` host ports (`:23020` web, `:28080` API, `:29990` admin,
`:25432` Postgres, `:24566` LocalStack).

> Secrets never go in git. `db_password` rides `TF_VAR_db_password`; integration creds go straight to Secrets Manager / the in-app Settings cards.

---

## 0. Prerequisites (gather once)
- An **AWS account** + operator credentials with admin-ish rights (`aws sts get-caller-identity` works, region `eu-west-1`).
- A **domain** you control DNS for (e.g. `kanzen.family`).
- A machine with **`terraform` ≥ 1.6**, **`aws` CLI v2**, and (for step 3) **Nix** with flakes.

---

## 1. Bootstrap the Terraform state bucket (one-time, per org)
The backend in `terraform/kanzen/versions.tf` expects `s3://kanzen-tfstate` with native locking:
```sh
aws s3api create-bucket --bucket kanzen-tfstate --region eu-west-1 \
  --create-bucket-configuration LocationConstraint=eu-west-1
aws s3api put-bucket-versioning --bucket kanzen-tfstate \
  --versioning-configuration Status=Enabled
```

## 2. DNS + TLS certificates — declared in Terraform, not apply-verified
The module expects an **existing** Route 53 zone and declares ACM certificates,
validation records, and application aliases inside it. Confirm domain
ownership/delegation and inspect the plan; the
repository audit did not verify that the zone is already delegated or that
certificate validation succeeds in a real account.

## 3. Build the NixOS EC2 AMI
On a Nix builder (Linux, flakes enabled):
```sh
nix build .#amazon-image           # produces a VHD/raw image under ./result
# Upload + register it as an AMI (vmimport role required — AWS one-time setup):
aws s3 cp result/nixos-amazon-image-*.vhd s3://kanzen-tfstate/images/kanzen.vhd
aws ec2 import-snapshot --description kanzen --disk-container \
  Format=VHD,UserBucket="{S3Bucket=kanzen-tfstate,S3Key=images/kanzen.vhd}"
# …then `aws ec2 register-image` with the imported snapshot → note the AMI id (ami-…).
```
> No Nix builder handy? Use any NixOS AMI to bootstrap first and refine later — the host pulls the app from S3 pkgs regardless; the custom AMI just bakes the `kanzen-backend` service.

## 4. Fill `staging.tfvars`
```sh
cd terraform/kanzen
cp staging.tfvars.example staging.tfvars
# edit just: domain_name (e.g. staging.kanzen.family) + nixos_ami_id. Certs/DNS are auto; no ARNs needed.
export AWS_PROFILE=outworkers
export TF_VAR_db_password="$(openssl rand -base64 24)"   # strong; lands in Secrets Manager, not git
```

## 5. Plan; apply only as part of the tracked staging rehearsal
```sh
terraform init                                   # configures the S3 backend
terraform workspace new staging                  # (or: terraform workspace select staging)
terraform plan  -var-file=staging.tfvars         # review
terraform apply -var-file=staging.tfvars         # only after #7–#10 blockers are dispositioned
terraform output                                 # grab api_alb_dns, web_cloudfront_domain, cognito_*, etc.
```
Terraform declares SSM configuration and Secrets Manager entries. Their runtime
compatibility has not been proven end to end; #7 and #26 own that validation.

## 6. DNS records — created only after a successful apply
The module is intended to create the `web`/`www`/`api` aliases. Verify the actual
resources and outputs during #26; they do not exist merely because the declarations
are checked in.

## 7. Ship the app (provisional manual sequence)
```sh
TF="terraform -chdir=terraform/kanzen"
# backend release → S3 pkgs (NixOS pulls it on the next ASG instance refresh)
( cd backend && sbt Universal/packageXzTarball )
aws s3 cp backend/target/universal/kanzen-backend-*.txz s3://kanzen-staging-pkgs/
# web SPA — embeds the API URL + the Cognito pool so the SPA shows the REAL sign-in (not the dev persona switcher)
export VITE_API_URL="$($TF output -raw api_url)"
export VITE_COGNITO_USER_POOL_ID="$($TF output -raw cognito_user_pool_id)"
export VITE_COGNITO_CLIENT_ID="$($TF output -raw cognito_web_client_id)"
# Optional: VITE_COGNITO_HOSTED_URL enables Google Workspace / Sign in with Apple OIDC buttons (DEC-002 / DEC-011).
( cd web && npm ci && npm run build )
aws s3 sync web/dist "s3://$($TF output -raw web_bucket)" --delete
aws cloudfront create-invalidation --distribution-id "$($TF output -raw cloudfront_distribution_id)" --paths '/*'
```
> Set the same `VITE_COGNITO_*` (+ `VITE_API_URL=http://localhost:28080`) locally at `:23020` if you want to exercise
> live Cognito SRP + TOTP MFA + Hosted UI SSO alongside isolated **Demo Mode** (`KANZEN_DEMO_MODE=true`, `DEC-002`).
> In production (`KANZEN_ENV=prod`), leave `KANZEN_DEMO_MODE` unset/`false` so `/api/dev/token` is disabled. The SPA
> ships all three themes (`kanzen` default, `light`, `dark` — `DEC-006`) in one static build.
> The checked-in GitLab job is legacy and is not an authoritative production gate.
> GitHub Actions, deterministic E2E startup, versioned artifacts, rollout, and
> rollback are tracked in #8/#9.

## 8. First sign-in (Cognito is invite-only — no self-signup)
Create the Cognito user with `custom:role=principal` (the UI role hint; the DB role is authoritative):
```sh
POOL=$(terraform -chdir=terraform/kanzen output -raw cognito_user_pool_id)
aws cognito-idp admin-create-user --user-pool-id "$POOL" --username flv@kanzen.family \
  --user-attributes Name=email,Value=flv@kanzen.family Name=email_verified,Value=true Name=custom:role,Value=principal
# first sign-in: you set a password + register TOTP MFA in the app's login screen
```
Then make sure a **Kanzen `users` row** matches `flv@kanzen.family` with `role=principal`, so the principal carve-outs
apply and you own the registry. The backend resolves the token's email → that row (DB role authoritative). The simplest
for a single household is to point the seeded principal at your real email (one statement, against the RDS):
```sql
UPDATE users SET email = 'flv@kanzen.family'
WHERE role = 'principal' AND tenant_id = '7e000000-0000-0000-0000-000000000001';
```
> **Do not run the seed mutation in production.** A clean, tenant-safe principal
> bootstrap and production seed policy must be implemented and rehearsed under
> #11/#26. The SQL above is only a legacy single-household staging aid.

## 9. Intended smoke test
- `https://api.kanzen.family/api/health` → `{"status":"ok"}` (via the ALB → backend; `HttpJwks` is now validating real Cognito tokens).
- `https://kanzen.family` → the SPA loads; sign in with the Cognito user.

## 10. Integrations are engineering work, not credential switches
Credentials alone do **not** replace the currently hard-wired Workspace, Calendar,
Gmail, SES, bank, Bedrock, market-data, or push stubs. The target accounts and
secret inputs are listed in `SETUP.md`; implementation and production wiring are
tracked in #12–#17 and #39. Verify each adapter end to end before enabling it in a
deployed environment.

---

### Teardown (staging)
```sh
cd terraform/kanzen && terraform destroy -var-file=staging.tfvars
```
(prod has `deletion_protection` + a final snapshot; staging does not.)
