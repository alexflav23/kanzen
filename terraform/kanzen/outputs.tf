# Intended URLs after DNS/cert creation and a successful deployment; outputs do not prove reachability.
output "web_url" {
  description = "The web app URL."
  value       = "https://${var.domain_name}"
}

output "api_url" {
  description = "The API URL — set the web build's VITE_API_URL to this."
  value       = "https://api.${var.domain_name}"
}

output "api_alb_dns" {
  description = "ALB DNS; after a successful apply the API alias is intended to target it."
  value       = aws_lb.main.dns_name
}

output "web_cloudfront_domain" {
  description = "CloudFront domain targeted by the Terraform-managed web alias."
  value       = aws_cloudfront_distribution.web.domain_name
}

output "cloudfront_distribution_id" {
  description = "CloudFront distribution id — for the deploy job's cache invalidation."
  value       = aws_cloudfront_distribution.web.id
}

output "rds_endpoint" {
  description = "Postgres endpoint (host:port) for the backend DB config."
  value       = aws_db_instance.main.endpoint
}

output "cognito_user_pool_id" {
  value = aws_cognito_user_pool.main.id
}

output "cognito_issuer" {
  description = "JWKS issuer the backend validates tokens against (F01)."
  value       = "https://cognito-idp.${var.region}.amazonaws.com/${aws_cognito_user_pool.main.id}"
}

output "cognito_hosted_domain" {
  description = "Cognito Hosted UI domain for OAuth2 PKCE + federated Google/Apple SSO (#11)."
  value       = "${aws_cognito_user_pool_domain.main.domain}.auth.${var.region}.amazoncognito.com"
}

output "cognito_web_client_id" {
  value = aws_cognito_user_pool_client.web.id
}

output "cognito_mobile_client_id" {
  description = "Native Flutter PKCE Cognito app client ID (#11 / #23)."
  value       = aws_cognito_user_pool_client.mobile.id
}

output "documents_bucket" {
  value = aws_s3_bucket.documents.id
}

output "pkgs_bucket" {
  value = aws_s3_bucket.pkgs.id
}

output "web_bucket" {
  description = "S3 bucket the Vite build is synced to before CloudFront invalidation."
  value       = aws_s3_bucket.web.id
}

output "asg_name" {
  description = "Backend Auto Scaling Group name for rolling instance refreshes (#9)."
  value       = aws_autoscaling_group.app.name
}

output "alb_target_group_arn" {
  description = "ALB target group ARN for target-health verification during deploy/rollback (#9)."
  value       = aws_lb_target_group.app.arn
}

output "release_version_ssm_param" {
  description = "SSM parameter holding the pinned immutable backend release artifact name (#9)."
  value       = aws_ssm_parameter.release_version.name
}
