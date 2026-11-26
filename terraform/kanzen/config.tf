# SSM Parameter Store — declared non-secret backend config under `/kanzen/${env}/…`, derived from Terraform resources.
# #7: `public-base-url` points to `https://api.${var.domain_name}` (the ALB API host, NOT the SPA CloudFront host) so
#     signed `/api/blobs/:key` capability URLs resolve directly against the backend API.
# #9: `release-version` and `previous-release-version` track immutable deployed tarballs (`lifecycle.ignore_changes`
#     preserves operator/CD updates across subsequent `terraform apply` runs).
# #10: `web-origin` configures the restricted production CORS allowlist.

resource "aws_ssm_parameter" "config" {
  for_each = {
    "cognito/issuer"    = "https://cognito-idp.${var.region}.amazonaws.com/${aws_cognito_user_pool.main.id}"
    "cognito/audience"  = aws_cognito_user_pool_client.web.id
    "cognito/audiences" = "${aws_cognito_user_pool_client.web.id},${aws_cognito_user_pool_client.mobile.id}"
    "cognito/jwks-uri"  = "https://cognito-idp.${var.region}.amazonaws.com/${aws_cognito_user_pool.main.id}/.well-known/jwks.json"
    "public-base-url"   = "https://api.${var.domain_name}"
    "web-origin"        = "https://${var.domain_name}"
    "s3/bucket"         = aws_s3_bucket.documents.id
    "s3/region"         = var.region
    "db/url"            = "jdbc:postgresql://${aws_db_instance.main.endpoint}/kanzen"
    "db/user"           = "kanzen"
  }

  name  = "/kanzen/${local.env}/${each.key}"
  type  = "String"
  value = each.value
}

resource "aws_ssm_parameter" "release_version" {
  name  = "/kanzen/${local.env}/release-version"
  type  = "String"
  value = "bootstrap"

  lifecycle {
    ignore_changes = [value]
  }
}

resource "aws_ssm_parameter" "previous_release_version" {
  name  = "/kanzen/${local.env}/previous-release-version"
  type  = "String"
  value = "none"

  lifecycle {
    ignore_changes = [value]
  }
}
