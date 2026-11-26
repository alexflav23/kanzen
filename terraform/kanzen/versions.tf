# Kanzen infrastructure target: AWS eu-west-1, EC2 autoscaling + NixOS,
# a module-owned ALB/VPC, RDS Postgres 16, S3, Cognito, and CloudFront.
#
# Usage (operator, at the launch wave — needs real AWS credentials + the SETUP.md inputs):
#   cd terraform/kanzen
#   terraform init                              # configures the S3 backend below
#   terraform workspace select staging || terraform workspace new staging
#   terraform plan -var-file=staging.tfvars
#   terraform apply -var-file=staging.tfvars
#
# This module is declared and locally validated but not apply/rehearsal-proven (#26).

terraform {
  required_version = ">= 1.6"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.6"
    }
  }

  # Remote state in S3 (bucket created out-of-band, once per org). Per-env state
  # is keyed by the Terraform workspace, so staging/prod never collide.
  backend "s3" {
    bucket       = "kanzen-tfstate"
    key          = "kanzen/terraform.tfstate"
    region       = "eu-west-1"
    encrypt      = true
    use_lockfile = true
  }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project   = "kanzen"
      Env       = terraform.workspace
      ManagedBy = "terraform"
    }
  }
}

# A second provider in us-east-1 — CloudFront's ACM certificate must live there.
provider "aws" {
  alias  = "us_east_1"
  region = "us-east-1"
}

locals {
  env     = terraform.workspace
  name    = "kanzen-${terraform.workspace}"
  azs     = ["${var.region}a", "${var.region}b"]
  is_prod = terraform.workspace == "prod"
}
