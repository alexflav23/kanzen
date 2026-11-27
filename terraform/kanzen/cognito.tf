# Cognito user pool — the auth source of truth (F01 / #11).
# Enforces TOTP software-token MFA (`mfa_configuration = "ON"` by default), Hosted UI PKCE domain,
# optional Google Workspace & Sign in with Apple federated IdPs, and dedicated Web + Mobile PKCE clients
# with refresh-token revocation enabled.
locals {
  enable_google_idp = length(trimspace(var.google_oauth_client_id)) > 0
  enable_apple_idp  = length(trimspace(var.apple_services_id)) > 0
  oidc_idp_names    = sort(keys(nonsensitive(var.cognito_oidc_providers)))
  supported_idps = concat(
    ["COGNITO"],
    local.enable_google_idp ? ["Google"] : [],
    local.enable_apple_idp ? ["SignInWithApple"] : [],
    local.oidc_idp_names,
  )
}

resource "aws_cognito_user_pool" "main" {
  name = local.name

  username_attributes      = ["email"]
  auto_verified_attributes = ["email"]

  mfa_configuration = var.cognito_mfa_configuration

  software_token_mfa_configuration {
    enabled = true
  }

  # custom:role — a hint carried in the ID token so the web UI can gate roles synchronously with the bearer. The
  # backend treats it as a hint only: the DB role (users.role) is authoritative (Principals.resolver).
  schema {
    name                = "role"
    attribute_data_type = "String"
    mutable             = true
    string_attribute_constraints {
      min_length = 0
      max_length = 32
    }
  }

  password_policy {
    minimum_length    = 12
    require_lowercase = true
    require_uppercase = true
    require_numbers   = true
    require_symbols   = true
  }

  account_recovery_setting {
    recovery_mechanism {
      name     = "verified_email"
      priority = 1
    }
  }

  admin_create_user_config {
    allow_admin_create_user_only = true # household is invite-only; no self sign-up
  }
}

resource "aws_cognito_user_pool_domain" "main" {
  domain       = length(trimspace(var.cognito_domain_prefix)) > 0 ? var.cognito_domain_prefix : local.name
  user_pool_id = aws_cognito_user_pool.main.id
}

resource "aws_cognito_identity_provider" "google" {
  count         = local.enable_google_idp ? 1 : 0
  user_pool_id  = aws_cognito_user_pool.main.id
  provider_name = "Google"
  provider_type = "Google"

  provider_details = {
    authorize_scopes = "openid email profile"
    client_id        = var.google_oauth_client_id
    client_secret    = var.google_oauth_client_secret
  }

  attribute_mapping = {
    email    = "email"
    name     = "name"
    username = "sub"
  }
}

resource "aws_cognito_identity_provider" "apple" {
  count         = local.enable_apple_idp ? 1 : 0
  user_pool_id  = aws_cognito_user_pool.main.id
  provider_name = "SignInWithApple"
  provider_type = "SignInWithApple"

  provider_details = {
    authorize_scopes = "email name"
    client_id        = var.apple_services_id
    team_id          = var.apple_team_id
    key_id           = var.apple_key_id
    private_key      = var.apple_private_key
  }

  attribute_mapping = {
    email    = "email"
    name     = "name"
    username = "sub"
  }
}

resource "aws_cognito_identity_provider" "oidc" {
  for_each      = nonsensitive(var.cognito_oidc_providers)
  user_pool_id  = aws_cognito_user_pool.main.id
  provider_name = each.key
  provider_type = "OIDC"

  provider_details = {
    authorize_scopes          = each.value.authorize_scopes
    client_id                 = each.value.client_id
    client_secret             = var.cognito_oidc_providers[each.key].client_secret
    oidc_issuer               = each.value.issuer_url
    attributes_request_method = "GET"
  }

  attribute_mapping = {
    email    = "email"
    name     = "name"
    username = "sub"
  }
}

resource "aws_cognito_user_pool_client" "web" {
  name         = "${local.name}-web"
  user_pool_id = aws_cognito_user_pool.main.id

  explicit_auth_flows           = ["ALLOW_USER_SRP_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"]
  generate_secret               = false # public SPA client (PKCE)
  enable_token_revocation       = true
  prevent_user_existence_errors = "ENABLED"

  callback_urls = distinct(concat(["https://${var.domain_name}/auth/callback"], var.cognito_extra_callback_urls))
  logout_urls   = distinct(concat(["https://${var.domain_name}/"], var.cognito_extra_logout_urls))

  supported_identity_providers         = local.supported_idps
  allowed_oauth_flows                  = ["code"]
  allowed_oauth_scopes                 = ["openid", "email", "profile"]
  allowed_oauth_flows_user_pool_client = true

  access_token_validity  = 60
  id_token_validity      = 60
  refresh_token_validity = 30
  token_validity_units {
    access_token  = "minutes"
    id_token      = "minutes"
    refresh_token = "days"
  }

  depends_on = [
    aws_cognito_identity_provider.google,
    aws_cognito_identity_provider.apple,
    aws_cognito_identity_provider.oidc,
  ]
}

resource "aws_cognito_user_pool_client" "mobile" {
  name         = "${local.name}-mobile"
  user_pool_id = aws_cognito_user_pool.main.id

  explicit_auth_flows           = ["ALLOW_USER_SRP_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"]
  generate_secret               = false # native mobile PKCE client (#11 / #23)
  enable_token_revocation       = true
  prevent_user_existence_errors = "ENABLED"

  callback_urls = ["kanzen://auth/callback"]
  logout_urls   = ["kanzen://auth/logout"]

  supported_identity_providers         = local.supported_idps
  allowed_oauth_flows                  = ["code"]
  allowed_oauth_scopes                 = ["openid", "email", "profile"]
  allowed_oauth_flows_user_pool_client = true

  access_token_validity  = 60
  id_token_validity      = 60
  refresh_token_validity = 30
  token_validity_units {
    access_token  = "minutes"
    id_token      = "minutes"
    refresh_token = "days"
  }

  depends_on = [
    aws_cognito_identity_provider.google,
    aws_cognito_identity_provider.apple,
    aws_cognito_identity_provider.oidc,
  ]
}
