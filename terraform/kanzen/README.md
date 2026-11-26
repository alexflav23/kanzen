# Kanzen infrastructure (`terraform/kanzen`)

> **Status: declared and locally validated, not apply-proven (`2026-11-26`, `d7b7ad5`).**
> No staging deployment/recovery rehearsal is recorded yet. Authoritative status lives in
> [`../../specs/00-implementation-checkpoint.md`](../../specs/00-implementation-checkpoint.md)
> and binding decisions in [`../../specs/03-decision-register.md`](../../specs/03-decision-register.md).
> Known storage, rollout, CI, observability, Cognito provisioning, and launch gaps are
> tracked in [#7](https://github.com/alexflav23/kanzen/issues/7)–[#11](https://github.com/alexflav23/kanzen/issues/11)
> and [#26](https://github.com/alexflav23/kanzen/issues/26).

This is the intended AWS substrate (**eu-west-1**) for the **M2 — Production-Ready Core**
milestone: EC2 autoscaling + **NixOS**, ALB (`:8080` API/WS, `:9990 /health`, `:9464`
metrics target `#10`), **RDS PostgreSQL 16**, **S3**, **Cognito**, and **CloudFront**
(local Docker uses `+20000` host ports: `:23020` web, `:28080` API, `:29990` admin,
`:25432` Postgres, `:24566` LocalStack).

## What it creates
- **network.tf** — VPC, public/private subnets ×2 AZ, NAT, and the ALB→app→db security-group chain.
- **data.tf** — RDS Postgres 16 (multi-AZ + deletion-protection in prod) + S3 buckets: `documents`
  (versioned, encrypted source originals; S3 Object Lock Governance/Compliance alignment + IAM role credential fix tracked in `DEC-004` / [#7](https://github.com/alexflav23/kanzen/issues/7)) and `pkgs` (release tarballs).
- **cognito.tf** — declares the Cognito user pool (SRP + TOTP MFA + Google/Apple Hosted UI OIDC per `DEC-002` / `DEC-011`). Automated principal bootstrap and live auth proof remain [#11](https://github.com/alexflav23/kanzen/issues/11)/[#26](https://github.com/alexflav23/kanzen/issues/26); ensure `KANZEN_DEMO_MODE` stays unset/`false` in deployed environments.
- **compute.tf** — IAM role/instance-profile (S3 + SSM + Secrets read), launch template (NixOS AMI),
  ASG, and ALB target group/listener (HTTPS; health check on `:9990 /health`).
- **cloudfront.tf** — S3 + CloudFront serving the Vite/React SPA (`kanzen` / `light` / `dark` themes, `DEC-006`).
- **outputs.tf** — ALB DNS, CloudFront domain, RDS endpoint, Cognito issuer/pool/client, bucket names.

## Operator runbook (only after `#7`–`#11` blockers are closed)
1. Create the state bucket `kanzen-tfstate` once (`use_lockfile`).
2. Review Terraform-generated SSM values and populate operator-owned Secrets Manager containers (see [`../../SETUP.md`](../../SETUP.md) and [`../../DEPLOY.md`](../../DEPLOY.md)).
3. `terraform init && terraform workspace new staging`
4. `terraform plan -var-file=staging.tfvars` → review → `apply` as part of [#26](https://github.com/alexflav23/kanzen/issues/26).
5. Build and sync the SPA + versioned `.txz` backend release ([#9](https://github.com/alexflav23/kanzen/issues/9)).

> `terraform validate` proves HCL syntax and provider consistency only — resolve [#7](https://github.com/alexflav23/kanzen/issues/7)–[#10](https://github.com/alexflav23/kanzen/issues/10) and record the live rehearsal in [#26](https://github.com/alexflav23/kanzen/issues/26).
