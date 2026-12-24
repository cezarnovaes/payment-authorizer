output "region" {
  value = var.region
}

output "cluster_name" {
  value = aws_eks_cluster.main.name
}

output "db_identifier" {
  description = "For `aws rds reboot-db-instance --force-failover`."
  value       = aws_db_instance.main.identifier
}

output "db_host" {
  value = aws_db_instance.main.address
}

output "db_name" {
  value = aws_db_instance.main.db_name
}

output "db_user" {
  value = aws_db_instance.main.username
}

output "db_secret_name" {
  value = aws_secretsmanager_secret.db.name
}

output "image_repository" {
  value     = aws_ecr_repository.main.repository_url
  sensitive = true # contains the account ID
}

output "oauth_issuer" {
  value = "https://${aws_cognito_user_pool.main.endpoint}"
}

output "token_url" {
  value = "https://${aws_cognito_user_pool_domain.main.domain}.auth.${var.region}.amazoncognito.com/oauth2/token"
}

output "issuer_client_id" {
  value = aws_cognito_user_pool_client.main["issuer"].id
}

output "issuer_client_secret" {
  value     = aws_cognito_user_pool_client.main["issuer"].client_secret
  sensitive = true
}

output "merchant_client_id" {
  value = aws_cognito_user_pool_client.main["merchant"].id
}

output "merchant_client_secret" {
  value     = aws_cognito_user_pool_client.main["merchant"].client_secret
  sensitive = true
}
