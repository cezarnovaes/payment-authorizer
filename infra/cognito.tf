# Machine-to-machine only, no users. Each token issued costs $0.00225, with no free tier, so
# clients must reuse a token until it expires: 1,000 tokens are $2.25.

resource "random_id" "domain" {
  byte_length = 4 # the domain prefix is unique per region across all AWS accounts
}

resource "aws_cognito_user_pool" "main" {
  name                = local.name
  deletion_protection = "INACTIVE"

  admin_create_user_config {
    allow_admin_create_user_only = true # nobody signs up
  }
}

resource "aws_cognito_user_pool_domain" "main" {
  domain       = "${local.name}-${random_id.domain.hex}"
  user_pool_id = aws_cognito_user_pool.main.id
}

resource "aws_cognito_resource_server" "main" {
  identifier   = "authorizer"
  name         = local.name
  user_pool_id = aws_cognito_user_pool.main.id

  scope {
    scope_name        = "accounts"
    scope_description = "Open and read accounts"
  }

  scope {
    scope_name        = "payments"
    scope_description = "Authorize, capture, void and refund"
  }
}

resource "aws_cognito_user_pool_client" "main" {
  for_each = {
    issuer   = "accounts"
    merchant = "payments"
  }

  name         = "${local.name}-${each.key}"
  user_pool_id = aws_cognito_user_pool.main.id

  generate_secret                      = true
  allowed_oauth_flows_user_pool_client = true
  allowed_oauth_flows                  = ["client_credentials"]
  allowed_oauth_scopes                 = ["${aws_cognito_resource_server.main.identifier}/${each.value}"]

  # Longer than a test, so that one token per client is enough.
  access_token_validity = 4
  token_validity_units {
    access_token = "hours"
  }
}
