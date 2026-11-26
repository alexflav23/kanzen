# Kanzen Operational Runbooks (`#10`)

Every alert rule in [`ops/alerts.yml`](alerts.yml) maps to a section below. All logs emit correlation IDs (`X-Request-Id` / `correlation_id`) and tenant UUIDs (`tenant_id`) while redacting Authorization tokens, cookies, passphrases, and secret payloads.

---

## 1. Availability & Readiness (`KanzenBackendDown` / `KanzenNotReady`)

### Symptoms
- ALB target group marks instances unhealthy (`:9990/ready` non-200) or `:9464/metrics` stops responding.

### Triage
1. Check target health and systemd status:
   ```bash
   aws elbv2 describe-target-health --target-group-arn "$TG_ARN"
   journalctl -u kanzen-backend -n 200 --no-pager
   ```
2. Call `:9990/ready` locally on an instance to inspect dependency breakdown (`{"status":"degraded","db":true,"s3":false}`):
   - **`db: false`** — Verify RDS endpoint reachability on `:5432`, `kanzen/<env>/db-password` in Secrets Manager, and RDS CPU/connections in CloudWatch.
   - **`s3: false`** — Verify EC2 instance profile IAM role (`kanzen-<env>-app`), bucket name in SSM `/kanzen/<env>/s3/bucket`, and S3 regional status.
3. If caused by a bad deploy, roll back immediately:
   ```bash
   ./scripts/rollback-release.sh --env <staging|prod>
   ```

---

## 2. Elevated HTTP 5xx / Latency (`KanzenHighHttp5xxRate`)

### Triage
1. Extract failing `X-Request-Id` entries from `journalctl -u kanzen-backend` (`status=500`..`599`) — never share raw tokens; filter by `correlation_id`.
2. Inspect DB pool metrics on `:9464/metrics` (`kanzen_db_check_duration_seconds`, `kanzen_http_requests_total`).
3. If regressions started immediately after a release, execute `./scripts/rollback-release.sh --env <staging|prod>`.

---

## 3. Queue & Delivery Backlog (`KanzenOutboxBacklogGrowing` / `KanzenDeliveryDlqNonZero`)

### Triage
1. Inspect per-queue gauges on `:9464/metrics` (`kanzen_queue_backlog_rows{queue="outbox|email_outbox|push_queue|calendar_sync_dlq"}`).
2. Check external provider credentials & quotas:
   - **SES (`email_outbox_failed`):** Confirm domain DKIM/verification and SES sending quota in `eu-west-1`.
   - **Google Workspace (`calendar_sync_dlq` / `gmail_send_failed`):** Check `Settings -> Integrations` validation state and Workspace service-account delegation.
   - **APNs / FCM (`push_dlq`):** Stale device tokens (`410 Unregistered`) are auto-deactivated; persistent `401/403` indicates rotated APNs `.p8` or FCM credentials in Secrets Manager.
3. Once upstream credentials/connectivity are restored, replay dead-letter items via the admin replay endpoint (`POST /api/admin/dlq/replay`) or runbook SQL update (`status = 'pending', next_attempt_at = now()`).

---

## 4. Object Storage Failures (`KanzenObjectStoreErrors`)

### Triage
1. Check `kanzen_s3_operations_total{op="put|get|head",outcome="error"}`.
2. Note that source documents are **write-once immutable** (`If-None-Match: "*"` + S3 Object Lock `GOVERNANCE` retention):
   - HTTP `412 PreconditionFailed` / `IllegalStateException: object exists (write-once)` on duplicate key writes is an immutability guard, not bucket downtime.
   - `403 AccessDenied` indicates IAM policy drift on `aws_iam_role.app` (`compute.tf`) or KMS/bucket policy changes.

---

## 5. Backup & Restore Incidents (`KanzenBackupStaleOrFailed`)

### Triage
1. Sign in as a `Principal` -> navigate to `/backup` (or query `export_jobs` / `restore_jobs` for `status = 'failed'`).
2. Trigger an encrypted full export (`POST /api/backup/export` with encryption passphrase / server key) and run `POST /api/backup/validate` to verify SHA-256 section + blob checksums.
3. Before any live recovery, ALWAYS run `POST /api/backup/restore` with `"mode": "dry_run"` first and confirm zero cross-tenant or schema-version errors before executing `"mode": "full"`.
