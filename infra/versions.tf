terraform {
  required_version = ">= 1.11" # write-only arguments and ephemeral resources

  # Local state on purpose: one person creates this environment, uses it for an hour or two and
  # destroys it from the same machine. A remote backend would be one more bucket to create before
  # and to delete after. The state is gitignored and holds the Cognito client secrets (the provider
  # has no other way to return them), never the database password.

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.9"
    }
  }
}

provider "aws" {
  region = var.region

  # up.sh records the account it was confirmed for. A destroy with other credentials would
  # otherwise find nothing, empty the state and leave everything running and billed.
  allowed_account_ids = [var.account_id]

  default_tags {
    tags = {
      Project = local.name
    }
  }
}

locals {
  name = "payment-authorizer"
}
