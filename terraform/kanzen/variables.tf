# Every environment-specific / secret input is a variable (nothing secret in git). The operator
# supplies these via <env>.tfvars + TF_VAR_… env vars / Secrets Manager at the launch wave.

variable "region" {
  description = "AWS region (CLAUDE.md: eu-west-1)."
  type        = string
  default     = "eu-west-1"
}

variable "vpc_cidr" {
  description = "CIDR for the Kanzen VPC."
  type        = string
  default     = "10.0.0.0/16"
}

variable "domain_name" {
  description = "The web host for this env — the apex `kanzen.family` for prod, or e.g. `staging.kanzen.family`. The API is served at `api.<this>`, and both certs + records are auto-created in route53_zone_name."
  type        = string
}

# TLS certs are now requested + DNS-validated by Terraform in the Route 53 zone (see dns.tf) — no manual ARNs.
variable "route53_zone_name" {
  description = "The Route 53 hosted zone the domain lives in (delegated from GoDaddy). Always the apex."
  type        = string
  default     = "kanzen.family"
}

variable "nixos_ami_id" {
  description = "NixOS AMI built + published by CI (the packaged backend pulls its release from S3)."
  type        = string
}

variable "instance_type" {
  description = "EC2 instance type for the backend ASG."
  type        = string
  default     = "t3.small"
}

variable "asg_min_size" {
  type    = number
  default = 1
}

variable "asg_max_size" {
  type    = number
  default = 3
}

variable "db_instance_class" {
  type    = string
  default = "db.t3.small"
}

variable "db_allocated_storage" {
  type    = number
  default = 20
}

variable "db_password" {
  description = "RDS master password (from Secrets Manager; never in git)."
  type        = string
  sensitive   = true
}

variable "ssh_cidr_blocks" {
  description = "CIDRs allowed SSH to instances (ops bastion / VPN)."
  type        = list(string)
  default     = []
}

variable "metrics_cidr_blocks" {
  description = "Additional CIDRs (e.g. ops Prometheus scraper) allowed to scrape :9464 /metrics beyond vpc_cidr (#10)."
  type        = list(string)
  default     = []
}

variable "documents_object_lock_enabled" {
  description = "Enable S3 Object Lock on the source documents bucket so write-once immutability is backed by S3 retention (#7)."
  type        = bool
  default     = true
}

variable "documents_retention_days" {
  description = "Default S3 Object Lock GOVERNANCE retention period in days for source documents (default 2555 = 7 years, #7)."
  type        = number
  default     = 2555
}

variable "cognito_mfa_configuration" {
  description = "Cognito pool MFA enforcement ('ON' requires TOTP authenticator for every password sign-in; #11)."
  type        = string
  default     = "ON"
  validation {
    condition     = contains(["ON", "OPTIONAL"], var.cognito_mfa_configuration)
    error_message = "cognito_mfa_configuration must be ON or OPTIONAL."
  }
}

variable "cognito_domain_prefix" {
  description = "Optional custom Cognito Hosted UI prefix; defaults to `kanzen-<workspace>` (#11)."
  type        = string
  default     = ""
}

variable "google_oauth_client_id" {
  description = "Optional Google Workspace OAuth2 client ID for federated Cognito SSO (#11)."
  type        = string
  default     = ""
}

variable "google_oauth_client_secret" {
  description = "Optional Google Workspace OAuth2 client secret for federated Cognito SSO (#11)."
  type        = string
  default     = ""
  sensitive   = true
}

variable "apple_services_id" {
  description = "Optional Sign in with Apple Services ID for federated Cognito SSO (#11)."
  type        = string
  default     = ""
}

variable "apple_team_id" {
  description = "Optional Apple Developer Team ID for Sign in with Apple (#11)."
  type        = string
  default     = ""
}

variable "apple_key_id" {
  description = "Optional Apple Sign-In private key ID (#11)."
  type        = string
  default     = ""
}

variable "apple_private_key" {
  description = "Optional Apple Sign-In private key PEM (#11)."
  type        = string
  default     = ""
  sensitive   = true
}

variable "cognito_extra_callback_urls" {
  description = "Optional additional OAuth2 PKCE callback URLs (e.g. localhost or preview hosts) for the Cognito web client (#11)."
  type        = list(string)
  default     = []
}

variable "cognito_extra_logout_urls" {
  description = "Optional additional OAuth2 sign-out redirect URLs for the Cognito web client (#11)."
  type        = list(string)
  default     = []
}

variable "cognito_oidc_providers" {
  description = "Optional map of custom OIDC identity providers (e.g. Okta, Microsoft Entra, Google Workspace OIDC) to attach to the Cognito User Pool (#11)."
  type = map(object({
    issuer_url       = string
    client_id        = string
    client_secret    = string
    authorize_scopes = optional(string, "openid email profile")
  }))
  default   = {}
  sensitive = true
}
