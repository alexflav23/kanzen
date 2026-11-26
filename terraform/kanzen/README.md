# Kanzen infrastructure (`terraform/kanzen`)

> **Status: declared and locally validated, not apply-proven.** No successful
> staging deployment/recovery rehearsal is recorded. Known storage, rollout, CI,
> observability, and launch gaps are tracked in
> [#7](https://github.com/alexflav23/kanzen/issues/7)–[#10](https://github.com/alexflav23/kanzen/issues/10)
> and [#26](https://github.com/alexflav23/kanzen/issues/26).

This is the intended AWS substrate for the **Production-Ready Core** milestone.
The application itself is a broad local sandbox alpha, not a production-complete
artifact.
Per `CLAUDE.md`: AWS **eu-west-1**, EC2 autoscaling + **NixOS**, shared **ALB**, **RDS Postgres 16**,
**S3**, **Cognito**, **CloudFront**; state in S3; **workspaces = env**.

## What it creates
- **network.tf** — VPC, public/private subnets ×2 AZ, NAT, and the ALB→app→db security-group chain.
- **data.tf** — RDS Postgres 16 (multi-AZ + deletion-protection in prod) + S3 buckets: `documents`
  (versioned, encrypted source originals; Object Lock is **not** configured) and `pkgs` (release tarballs the hosts pull).
- **cognito.tf** — declares a user pool + public SPA client (PKCE). Live provisioning, principal bootstrap, and auth-flow proof remain #11/#26.
- **compute.tf** — IAM role/instance-profile (S3 + SSM + Secrets read), launch template (NixOS AMI),
  ASG, and the ALB target group/listener (HTTPS; health check on the implemented admin `:9990 /health`).
- **cloudfront.tf** — S3 + CloudFront for the Vite/React SPA (SPA-routing error responses).
- **outputs.tf** — ALB DNS, CloudFront domain, RDS endpoint, **Cognito issuer/pool/client**, bucket names.

## Operator runbook (launch wave — needs real AWS credentials)
1. Create the state bucket `kanzen-tfstate` once (S3 native locking via `use_lockfile`).
2. Review Terraform-generated SSM values and fill only the operator-owned secret
   containers out of band (see `SETUP.md`).
3. `terraform init && terraform workspace new staging`
4. `terraform plan -var-file=staging.tfvars` → review → `apply`.
5. Verify the generated outputs and runtime config during #26; then feed required Cognito values into the web build,
   `rds_endpoint` + the DB secret into the backend config; sync the SPA build to `web_bucket` and
   invalidate CloudFront; publish the backend tarball to `pkgs_bucket`.

> `terraform validate` proves configuration syntax/provider consistency only. It
> does not prove account permissions, runtime wiring, data durability, successful
> application boot, rollback, or recovery.

Known pre-rehearsal mismatches include the application's static S3 credential
expectation versus the EC2 instance role, the public-base/API blob URL split, and
unversioned package selection/rollout. Do not paper over these with credentials;
resolve #7/#9 and record the real rehearsal in #26.
