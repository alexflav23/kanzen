#!/usr/bin/env bash
# #9 — Redeploy a previous known-good immutable release (backend + archived web bundle) and verify health.
#
# Usage:
#   ./scripts/rollback-release.sh --env <staging|prod> [--to <kanzen-backend-<sha>.txz | <sha>>]
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_NAME=""
TARGET=""
HEALTH_RETRIES="${HEALTH_RETRIES:-24}"
HEALTH_INTERVAL_SEC="${HEALTH_INTERVAL_SEC:-5}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env) ENV_NAME="$2"; shift 2 ;;
    --to) TARGET="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$ENV_NAME" ]]; then
  echo "Usage: $0 --env <staging|prod> [--to <version-or-artifact>]" >&2
  exit 2
fi

TF_DIR="${ROOT_DIR}/terraform/kanzen"
terraform -chdir="${TF_DIR}" init -input=false >/dev/null
terraform -chdir="${TF_DIR}" workspace select "${ENV_NAME}" >/dev/null

PKGS_BUCKET="$(terraform -chdir="${TF_DIR}" output -raw pkgs_bucket)"
WEB_BUCKET="$(terraform -chdir="${TF_DIR}" output -raw web_bucket)"
CF_DIST_ID="$(terraform -chdir="${TF_DIR}" output -raw cloudfront_distribution_id)"
ASG_NAME="$(terraform -chdir="${TF_DIR}" output -raw asg_name)"
API_URL="$(terraform -chdir="${TF_DIR}" output -raw api_url)"
RELEASE_PARAM="$(terraform -chdir="${TF_DIR}" output -raw release_version_ssm_param)"
PREV_PARAM="/kanzen/${ENV_NAME}/previous-release-version"

if [[ -z "$TARGET" ]]; then
  TARGET="$(aws ssm get-parameter --name "${PREV_PARAM}" --query 'Parameter.Value' --output text)"
fi

if [[ -z "$TARGET" || "$TARGET" == "none" || "$TARGET" == "bootstrap" ]]; then
  echo "ERROR: No valid rollback target found (checked --to and ${PREV_PARAM})." >&2
  exit 1
fi

if [[ "$TARGET" != *.txz ]]; then
  ARTIFACT_NAME="kanzen-backend-${TARGET}.txz"
  VERSION_SLUG="${TARGET}"
else
  ARTIFACT_NAME="${TARGET}"
  VERSION_SLUG="${TARGET#kanzen-backend-}"
  VERSION_SLUG="${VERSION_SLUG%.txz}"
fi

echo "==> Verifying rollback artifact s3://${PKGS_BUCKET}/${ARTIFACT_NAME}"
aws s3api head-object --bucket "${PKGS_BUCKET}" --key "${ARTIFACT_NAME}" >/dev/null
aws s3api head-object --bucket "${PKGS_BUCKET}" --key "${ARTIFACT_NAME}.sha256" >/dev/null

echo "==> Repointing ${RELEASE_PARAM} -> ${ARTIFACT_NAME}"
aws ssm put-parameter --name "${RELEASE_PARAM}" --type String --value "${ARTIFACT_NAME}" --overwrite >/dev/null

if aws s3 ls "s3://${PKGS_BUCKET}/web-${VERSION_SLUG}/index.html" >/dev/null 2>&1; then
  echo "==> Restoring matching web bundle s3://${PKGS_BUCKET}/web-${VERSION_SLUG}/ -> s3://${WEB_BUCKET}/"
  aws s3 sync "s3://${PKGS_BUCKET}/web-${VERSION_SLUG}/" "s3://${WEB_BUCKET}/" --delete
  aws cloudfront create-invalidation --distribution-id "${CF_DIST_ID}" --paths '/*' >/dev/null
fi

echo "==> Triggering ASG instance refresh on '${ASG_NAME}' for rollback"
REFRESH_ID="$(aws autoscaling start-instance-refresh \
  --auto-scaling-group-name "${ASG_NAME}" \
  --strategy Rolling \
  --query 'InstanceRefreshId' --output text)"

for ((i = 1; i <= 60; i++)); do
  STATUS="$(aws autoscaling describe-instance-refreshes \
    --auto-scaling-group-name "${ASG_NAME}" \
    --instance-refresh-ids "${REFRESH_ID}" \
    --query 'InstanceRefreshes[0].Status' --output text)"
  echo "    Rollback refresh ${REFRESH_ID}: ${STATUS}"
  if [[ "$STATUS" == "Successful" ]]; then
    break
  elif [[ "$STATUS" == "Failed" || "$STATUS" == "Cancelled" ]]; then
    echo "ERROR: Rollback ASG instance refresh ended in ${STATUS}" >&2
    exit 1
  fi
  if [[ $i -eq 60 ]]; then
    echo "ERROR: Timed out waiting for rollback ASG refresh" >&2
    exit 1
  fi
  sleep 10
done

for ((attempt = 1; attempt <= HEALTH_RETRIES; attempt++)); do
  if curl -fsS "${API_URL}/health" >/dev/null 2>&1; then
    echo "==> Rollback to ${ARTIFACT_NAME} on '${ENV_NAME}' succeeded and is healthy."
    exit 0
  fi
  sleep "${HEALTH_INTERVAL_SEC}"
done

echo "ERROR: Rollback completed ASG refresh, but ${API_URL}/health did not respond 200." >&2
exit 1
