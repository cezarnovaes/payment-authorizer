# The password never reaches the state: Terraform generates it in memory and writes it to Secrets
# Manager through a write-only argument. RDS then reads it back from the secret instead of from the
# generator, which gives a new value on every run: an apply that stopped halfway would otherwise
# leave the secret and the database with different passwords.
ephemeral "random_password" "db" {
  length  = 40
  special = false
}

resource "aws_secretsmanager_secret" "db" {
  name                    = "${local.name}-db"
  description             = "Password of the PostgreSQL user of the authorizer"
  recovery_window_in_days = 0 # deleted at once, so the name is free for the next run
}

resource "aws_secretsmanager_secret_version" "db" {
  secret_id                = aws_secretsmanager_secret.db.id
  secret_string_wo         = ephemeral.random_password.db.result
  secret_string_wo_version = 1
}

ephemeral "aws_secretsmanager_secret_version" "db" {
  secret_id = aws_secretsmanager_secret_version.db.secret_id
}

resource "aws_db_subnet_group" "main" {
  name       = local.name
  subnet_ids = [for subnet in aws_subnet.database : subnet.id]
}

resource "aws_security_group" "database" {
  name        = "${local.name}-database"
  description = "PostgreSQL, from the cluster only"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${local.name}-database" }
}

# Auto Mode puts nodes and pods in the cluster's security group. No egress rule: the database
# opens no connection.
resource "aws_vpc_security_group_ingress_rule" "database" {
  security_group_id            = aws_security_group.database.id
  description                  = "PostgreSQL from the EKS cluster"
  referenced_security_group_id = aws_eks_cluster.main.vpc_config[0].cluster_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "aws_db_parameter_group" "main" {
  name   = local.name
  family = "postgres18"

  # Already the default since PostgreSQL 15. Written down because the project depends on it.
  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }

  parameter {
    name         = "max_connections"
    value        = var.db_max_connections
    apply_method = "pending-reboot" # static; a new instance starts with it
  }
}

resource "aws_db_instance" "main" {
  identifier     = local.name
  engine         = "postgres"
  engine_version = "18" # RDS picks its default minor version
  instance_class = var.db_instance_class

  db_name             = "authorizer"
  username            = "authorizer"
  password_wo         = ephemeral.aws_secretsmanager_secret_version.db.secret_string
  password_wo_version = aws_secretsmanager_secret_version.db.secret_string_wo_version

  multi_az               = true # the test forces a failover
  db_subnet_group_name   = aws_db_subnet_group.main.name
  vpc_security_group_ids = [aws_security_group.database.id]
  parameter_group_name   = aws_db_parameter_group.main.name
  publicly_accessible    = false

  storage_type      = "gp3"
  allocated_storage = var.db_storage_gb
  storage_encrypted = true

  # The free tier of Database Insights: seven days of Performance Insights.
  database_insights_mode                = "standard"
  performance_insights_enabled          = true
  performance_insights_retention_period = 7

  # One day keeps WAL archiving on, as in production, so that the measured write cost is honest.
  backup_retention_period  = 1
  delete_automated_backups = true

  auto_minor_version_upgrade = false # no maintenance during a test
  apply_immediately          = true

  # The data is synthetic and the environment lives for hours. Protection or a final snapshot
  # would block down.sh or leave something billed. Production needs the opposite of both.
  deletion_protection = false
  skip_final_snapshot = true
}
