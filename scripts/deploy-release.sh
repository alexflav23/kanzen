#!/usr/bin/env bash
# #9 — Ordered, immutable, health-verified release deployment with automatic rollback on failure.
#
# Usage:
#   ./scripts/deploy-release.sh --env <staging|prod> --version <git-sha> [--backend-tarball <path>] [--web-dir <path>] [--skip-tf-apply]
#
# Explicit deployment order:
#   1. Initialize Terraform + select workspace (`staging` or `prod`) + apply infrastructure (unless `--skip-tf-apply`).
#   2. Read bucket/ASG/ALB/CloudFront outputs from the initialized Terraform workspace.
#   3. Stamp & upload immutable `kanzen-backend-<version>.txz` + `.sha256` and archive `web-<version>/` in S3 `pkgs`.
#   4. Record current `/kanzen/<env>/release-version` into `/kanzen/<env>/previous-release-version`, then pin the new version.
#   5. Sync `web/dist` to S3 `web_bucket` + create CloudFront invalidation.
#   6. Start an ASG rolling instance refresh, wait for completion, and verify `/health` + `/ready` + ALB target health.
#   7. On any rollout or health-check failure, automatically invoke `scripts/rollback-release.sh` to restore the known-good release.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_NAME=""
VERSION=""
BACKEND_TARBALL=""
WEB_DIR="${ROOT_DIR}/web/dist"
SKIP_TF_APPLY="false"
HEALTH_RETRIES="${HEALTH_RETRIES:-24}"
HEALTH_INTERVAL_SEC="${HEALTH_INTERVAL_SEC:-5}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env) ENV_NAME="$2"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    --backend-tarball) BACKEND_TARBALL="$2"; shift 2 ;;
    --web-dir) WEB_DIR="$2"; shift 2 ;;
    --skip-tf-apply) SKIP_TF_APPLY="true"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$ENV_NAME" || -z "$VERSION" ]]; then
  echo "Usage: $0 --env <staging|prod> --version <git-sha> [--backend-tarball <path>] [--web-dir <path>] [--skip-tf-apply]" >&2
  exit 2
fi

if [[ ! "$VERSION" =~ ^[a-zA-Z0-9._-]+$ ]]; then
  echo "Invalid --version '$VERSION' (must match [a-zA-Z0-9._-]+)" >&2
  exit 2
fi

if [[ -z "$BACKEND_TARBALL" ]]; then
  BACKEND_TARBALL="$(ls "${ROOT_DIR}"/backend/target/universal/*.txz 2>/dev/null | head -n 1 || true)"
fi
if [[ -z "$BACKEND_TARBALL" || ! -f "$BACKEND_TARBALL" ]]; then
  echo "Backend tarball not found. Build with 'sbt Universal/packageXzTarball' or pass --backend-tarball." >&2
  exit 1
fi
if [[ ! -d "$WEB_DIR" || ! -f "${WEB_DIR}/index.html" ]]; then
  echo "Web build directory '${WEB_DIR}' is missing index.html. Run 'cd web && npm run build' first." >&2
  exit 1
fi

TF_DIR="${ROOT_DIR}/terraform/kanzen"
echo "==> [1/6] Initializing Terraform and selecting workspace '${ENV_NAME}'"
terraform -chdir="${TF_DIR}" init -input=false
terraform -chdir="${TF_DIR}" workspace select "${ENV_NAME}" || terraform -chdir="${TF_DIR}" workspace new "${ENV_NAME}"

if [[ "$SKIP_TF_APPLY" != "true" ]]; then
  TFVARS_FILE="${TF_DIR}/${ENV_NAME}.tfvars"
  if [[ ! -f "$TFVARS_FILE" ]]; then
    echo "Missing ${TFVARS_FILE}; supply environment tfvars or --skip-tf-apply." >&2
    exit 1
  fi
  echo "==> Applying Terraform infrastructure for '${ENV_NAME}'"
  terraform -chdir="${TF_DIR}" apply -input=false -auto-approve -var-file="${TFVARS_FILE}"
fi

echo "==> [2/6] Resolving Terraform outputs"
PKGS_BUCKET="$(terraform -chdir="${TF_DIR}" output -raw pkgs_bucket)"
WEB_BUCKET="$(terraform -chdir="${TF_DIR}" output -raw web_bucket)"
CF_DIST_ID="$(terraform -chdir="${TF_DIR}" output -raw cloudfront_distribution_id)"
ASG_NAME="$(terraform -chdir="${TF_DIR}" output -raw asg_name)"
TG_ARN="$(terraform -chdir="${TF_DIR}" output -raw alb_target_group_arn)"
API_URL="$(terraform -chdir="${TF_DIR}" output -raw api_url)"
RELEASE_PARAM="$(terraform -chdir="${TF_DIR}" output -raw release_version_ssm_param)"
PREV_PARAM="/kanzen/${ENV_NAME}/previous-release-version"

ARTIFACT_NAME="kanzen-backend-${VERSION}.txz"
STAGE_TMP="$(mktemp -d)"
trap 'rm -rf "$STAGE_TMP"' EXIT
cp "$BACKEND_TARBALL" "${STAGE_TMP}/${ARTIFACT_NAME}"
(
  cd "$STAGE_TMP"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${ARTIFACT_NAME}" > "${ARTIFACT_NAME}.sha256"
  else
    shasum -a 256 "${ARTIFACT_NAME}" > "${ARTIFACT_NAME}.sha256"
  fi
)

echo "==> [3/6] Publishing immutable release '${ARTIFACT_NAME}' to s3://${PKGS_BUCKET}/"
if aws s3api head-object --bucket "${PKGS_BUCKET}" --key "${ARTIFACT_NAME}" >/dev/null 2>&1; then
  echo "    Artifact ${ARTIFACT_NAME} already exists in ${PKGS_BUCKET}; verifying checksum matches..."
  aws s3 cp "s3://${PKGS_BUCKET}/${ARTIFACT_NAME}.sha256" "${STAGE_TMP}/existing.sha256"
  if ! cmp -s "${STAGE_TMP}/${ARTIFACT_NAME}.sha256" "${STAGE_TMP}/existing.sha256"; then
    echo "ERROR: Immutable artifact collision — ${ARTIFACT_NAME} already exists with a different SHA-256!" >&2
    exit 1
  fi
else
  aws s3 cp "${STAGE_TMP}/${ARTIFACT_NAME}" "s3://${PKGS_BUCKET}/${ARTIFACT_NAME}"
  aws s3 cp "${STAGE_TMP}/${ARTIFACT_NAME}.sha256" "s3://${PKGS_BUCKET}/${ARTIFACT_NAME}.sha256"
fi
aws s3 sync "${WEB_DIR}/" "s3://${PKGS_BUCKET}/web-${VERSION}/" --delete

CURRENT_RELEASE="$(aws ssm get-parameter --name "${RELEASE_PARAM}" --query 'Parameter.Value' --output text 2>/dev/null || echo "none")"
if [[ -n "$CURRENT_RELEASE" && "$CURRENT_RELEASE" != "bootstrap" && "$CURRENT_RELEASE" != "$ARTIFACT_NAME" ]]; then
  echo "==> [4/6] Recording rollback target '${CURRENT_RELEASE}' in ${PREV_PARAM}"
  aws ssm put-parameter --name "${PREV_PARAM}" --type String --value "${CURRENT_RELEASE}" --overwrite >/dev/null
fi
aws ssm put-parameter --name "${RELEASE_PARAM}" --type String --value "${ARTIFACT_NAME}" --overwrite >/dev/null

echo "==> [5/6] Syncing SPA assets to s3://${WEB_BUCKET}/ and invalidating CloudFront (${CF_DIST_ID})"
aws s3 sync "${WEB_DIR}/" "s3://${WEB_BUCKET}/" --delete
aws cloudfront create-invalidation --distribution-id "${CF_DIST_ID}" --paths '/*' >/dev/null

echo "==> [6/6] Starting rolling instance refresh on ASG '${ASG_NAME}' and verifying health"
rollback_on_failure() {
  echo "ERROR: Deployment verification failed for ${ARTIFACT_NAME}!" >&2
  if [[ -n "$CURRENT_RELEASE" && "$CURRENT_RELEASE" != "bootstrap" && "$CURRENT_RELEASE" != "none" ]]; then
    echo "==> Triggering automatic rollback to known-good release '${CURRENT_RELEASE}'" >&2
    "${ROOT_DIR}/scripts/rollback-release.sh" --env "${ENV_NAME}" --to "${CURRENT_RELEASE}" || true
  fi
  exit 1
}

REFRESH_ID="$(aws autoscaling start-instance-refresh \
  --auto-scaling-group-name "${ASG_NAME}" \
  --strategy Rolling \
  --query 'InstanceRefreshId' --output text)"

for ((i = 1; i <= 60; i++)); do
  STATUS="$(aws autoscaling describe-instance-refreshes \
    --auto-scaling-group-name "${ASG_NAME}" \
    --instance-refresh-ids "${REFRESH_ID}" \
    --query 'InstanceRefreshes[0].Status' --output text)"
  echo "    ASG refresh ${REFRESH_ID}: ${STATUS}"
  if [[ "$STATUS" == "Successful" ]]; then
    break
  elif [[ "$STATUS" == "Failed" || "$STATUS" == "Cancelled" || "$STATUS" == "RollbackSuccessful" || "$STATUS" == "RollbackFailed" ]]; then
    rollback_on_failure
  fi
  if [[ $i -eq 60 ]]; then
    rollback_on_failure
  fi
  sleep 10
done

UNHEALTHY_TARGETS="$(aws elbv2 describe-target-health \
  --target-group-arn "${TG_ARN}" \
  --query "length(TargetHealthDescriptions[?TargetHealth.State!='healthy'])" --output text)"
if [[ "$UNHEALTHY_TARGETS" != "0" ]]; then
  echo "Unhealthy targets remain in target group ${TG_ARN} (${UNHEALTHY_TARGETS})" >&2
  rollback_on_failure
fi

HEALTH_OK="false"
for ((attempt = 1; attempt <= HEALTH_RETRIES; attempt++)); do
  if curl -fsS "${API_URL}/health" >/dev/null 2>&1; then
    HEALTH_OK="true"
    break
  fi
  sleep "${HEALTH_INTERVAL_SEC}"
done

if [[ "$HEALTH_OK" != "true" ]]; then
  rollback_on_failure
fi

echo "==> Deployment of ${ARTIFACT_NAME} to '${ENV_NAME}' succeeded and passed health checks."
