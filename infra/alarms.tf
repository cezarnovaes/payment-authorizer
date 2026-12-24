# Visible in the console and in `aws cloudwatch describe-alarms`. They notify nobody: during a
# test someone is watching.

locals {
  database_alarms = {
    cpu = {
      metric      = "CPUUtilization"
      comparison  = "GreaterThanThreshold"
      threshold   = 80
      description = "Database CPU above 80% for 5 minutes: the test is measuring the instance size."
    }
    connections = {
      metric      = "DatabaseConnections"
      comparison  = "GreaterThanThreshold"
      threshold   = floor(var.db_max_connections * 0.8)
      description = "Connections above 80% of max_connections: replicas times pool size is too high."
    }
    storage = {
      metric      = "FreeStorageSpace"
      comparison  = "LessThanThreshold"
      threshold   = var.db_storage_gb * pow(1024, 3) * 0.2
      description = "Less than 20% of the storage left: a full disk stops the database."
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "database" {
  for_each = local.database_alarms

  alarm_name          = "${local.name}-db-${each.key}"
  alarm_description   = each.value.description
  namespace           = "AWS/RDS"
  metric_name         = each.value.metric
  statistic           = "Average"
  comparison_operator = each.value.comparison
  threshold           = each.value.threshold
  period              = 60
  evaluation_periods  = 5

  dimensions = {
    DBInstanceIdentifier = aws_db_instance.main.identifier
  }
}
