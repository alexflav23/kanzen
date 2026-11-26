# SSM Parameter Store — declared non-secret backend config under `/kanzen/${env}/…`, derived from Terraform resources.
# The app IAM role grants reads and the NixOS unit is intended to map values into typesafe-config. End-to-end runtime
# compatibility is not yet staging-proven (#7/#26).
#
# Intended Cognito chain: pool outputs → SSM → NixOS environment → HttpJwks. Live login/principal bootstrap proof is
# still required under #11/#26.
resource "aws_ssm_parameter" "config" {
  for_each = {
    "cognito/issuer"   = "https://cognito-idp.${var.region}.amazonaws.com/${aws_cognito_user_pool.main.id}"
    "cognito/audience" = aws_cognito_user_pool_client.web.id
    "cognito/jwks-uri" = "https://cognito-idp.${var.region}.amazonaws.com/${aws_cognito_user_pool.main.id}/.well-known/jwks.json"
    "public-base-url"  = "https://${var.domain_name}"
    "s3/bucket"        = aws_s3_bucket.documents.id
    "s3/region"        = var.region
    "db/url"           = "jdbc:postgresql://${aws_db_instance.main.endpoint}/kanzen"
    "db/user"          = "kanzen"
  }

  name  = "/kanzen/${local.env}/${each.key}"
  type  = "String"
  value = each.value
}
