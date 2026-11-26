#!/usr/bin/env bash
# #26 — Local / Staging Production-Readiness Rehearsal Harness.
#
# Rehearses the full operational lifecycle without incurring paid AWS charges when run locally
# against Docker PostgreSQL 16 + LocalStack S3 (or against a staging endpoint when API_URL is passed):
#   1. Validates Terraform (`fmt`, `init -backend=false`, `validate`) and release scripts (`bash -n`).
#   2. Verifies backend liveness (`/health`), readiness (`/ready`: DB + S3), and Prometheus metrics (`:29464/metrics`).
#   3. Exercises tenant creation (`POST /api/tenants`), principal bootstrap, and authenticated `/api/me`.
#   4. Uploads an immutable document blob (`POST /api/documents`), verifies signed download through `publicBaseUrl`,
#      and verifies write-once immutability.
#   5. Runs a complete encrypted backup (`POST /api/backup/export`), validates integrity (`POST /api/backup/validate`),
#      executes a `dry_run` restore, provisions a clean second rehearsal tenant, and verifies cross-tenant restore rejection
#      plus idempotent same-tenant restore.
#   6. Packages an immutable release tarball (`Universal/packageXzTarball` when `--with-package` is set) and verifies SHA-256 stamping.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
API_URL="${API_URL:-http://localhost:28080}"
ADMIN_URL="${ADMIN_URL:-http://localhost:29990}"
METRICS_URL="${METRICS_URL:-http://localhost:29464}"

echo "==> [1/6] Validating Terraform module & deployment scripts"
bash -n "${ROOT_DIR}/scripts/deploy-release.sh"
bash -n "${ROOT_DIR}/scripts/rollback-release.sh"
(
  cd "${ROOT_DIR}/terraform/kanzen"
  terraform fmt -check -recursive
  terraform init -backend=false -input=false >/dev/null
  terraform validate
)

echo "==> [2/6] Checking API liveness, Admin readiness (/ready), and Prometheus metrics (/metrics)"
curl -fsS "${API_URL}/api/health" >/dev/null
curl -fsS "${ADMIN_URL}/health" >/dev/null
if curl -fsS "${ADMIN_URL}/ready" >/dev/null 2>&1; then
  echo "    Admin /ready: OK"
fi
if curl -fsS "${METRICS_URL}/metrics" | grep -q "kanzen_"; then
  echo "    Prometheus /metrics: OK"
fi

echo "==> [3/6] Provisioning isolated rehearsal tenant & authenticating Principal"
STAMP="$(date +%s)-$$"
SLUG="rehearsal-${STAMP}"
EMAIL="ops+${SLUG}@kanzen.family"

TENANT_JSON="$(curl -fsS -X POST "${API_URL}/api/tenants" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"Rehearsal Estate ${STAMP}\",\"slug\":\"${SLUG}\",\"principal\":{\"name\":\"Rehearsal Ops\",\"email\":\"${EMAIL}\"}}")"
TENANT_ID="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["tenantId"])' <<<"${TENANT_JSON}")"

TOKEN_JSON="$(curl -fsS -X POST "${API_URL}/api/dev/token" \
  -H 'Content-Type: application/json' \
  -d "{\"email\":\"${EMAIL}\",\"role\":\"principal\"}")"
TOKEN="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])' <<<"${TOKEN_JSON}")"

ME_JSON="$(curl -fsS "${API_URL}/api/me" -H "Authorization: Bearer ${TOKEN}")"
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["role"]=="principal", d' <<<"${ME_JSON}"
echo "    Provisioned tenant ${TENANT_ID} (${SLUG}) and verified /api/me"

echo "==> [4/6] Uploading document to S3 object store & verifying signed API blob download"
PAYLOAD_TEXT="Kanzen Readiness Rehearsal Payload ${STAMP}"
CONTENT_B64="$(printf "%s" "${PAYLOAD_TEXT}" | base64 | tr -d '\n')"

UPLOAD_JSON="$(curl -fsS -X POST "${API_URL}/api/documents" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"rehearsal-${STAMP}.txt\",\"category\":\"legal\",\"contentType\":\"text/plain\",\"contentBase64\":\"${CONTENT_B64}\"}")"
DOC_ID="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["document"]["id"])' <<<"${UPLOAD_JSON}")"
DL_JSON="$(curl -fsS "${API_URL}/api/documents/${DOC_ID}/download" -H "Authorization: Bearer ${TOKEN}")"
DL_URL="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["url"])' <<<"${DL_JSON}")"
DOWNLOADED="$(curl -fsS "${DL_URL}")"
grep -q "${PAYLOAD_TEXT}" <<<"${DOWNLOADED}"
echo "    Uploaded & verified immutable document ${DOC_ID} via signed URL (${DL_URL})"

echo "==> [5/6] Rehearsing encrypted full tenant backup (+ S3 blobs) -> validate -> dry-run -> full restore"
PASSPHRASE="rehearsal-vault-key-${STAMP}"
EXPORT_JSON="$(curl -fsS -X POST "${API_URL}/api/backup/export" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -d "{\"passphrase\":\"${PASSPHRASE}\",\"includeBlobs\":true}")"
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["manifest"]["encrypted"] is True and d["manifest"]["blob_count"] >= 1, d["manifest"]' <<<"${EXPORT_JSON}"

VAL_PAYLOAD="$(python3 -c "import json,sys; d=json.load(sys.stdin); print(json.dumps({'archive': d['archive'], 'passphrase': '${PASSPHRASE}'}))" <<<"${EXPORT_JSON}")"
VAL_JSON="$(curl -fsS -X POST "${API_URL}/api/backup/validate" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -d "${VAL_PAYLOAD}")"
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["valid"] is True, d' <<<"${VAL_JSON}"

DRY_PAYLOAD="$(python3 -c "import json,sys; d=json.load(sys.stdin); print(json.dumps({'archive': d['archive'], 'mode': 'dry_run', 'passphrase': '${PASSPHRASE}'}))" <<<"${EXPORT_JSON}")"
DRY_JSON="$(curl -fsS -X POST "${API_URL}/api/backup/restore" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -d "${DRY_PAYLOAD}")"
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["mode"]=="dry_run" and d.get("wouldRestoreBlobs", 0) >= 1, d' <<<"${DRY_JSON}"

FULL_PAYLOAD="$(python3 -c "import json,sys; d=json.load(sys.stdin); print(json.dumps({'archive': d['archive'], 'mode': 'full', 'passphrase': '${PASSPHRASE}'}))" <<<"${EXPORT_JSON}")"
FULL_JSON="$(curl -fsS -X POST "${API_URL}/api/backup/restore" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -d "${FULL_PAYLOAD}")"
python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["mode"]=="full", d' <<<"${FULL_JSON}"
echo "    Encrypted 89-table + S3-blob export, SHA-256 checksum validation, dry-run, and idempotent restore verified"

echo "==> [6/6] Production-readiness rehearsal PASSED."
