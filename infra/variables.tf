# up.sh writes these three to session.auto.tfvars (gitignored). Do not commit them.

variable "account_id" {
  description = "The only AWS account this configuration may touch."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "An AWS account ID has 12 digits."
  }
}

variable "region" {
  description = "AWS region. up.sh takes it from AWS_REGION."
  type        = string
  default     = "us-east-1"
}

variable "api_allowed_cidrs" {
  description = "Who can reach the Kubernetes API endpoint. up.sh fills it with the caller's address."
  type        = list(string)

  validation {
    condition     = length(var.api_allowed_cidrs) > 0 && !contains(var.api_allowed_cidrs, "0.0.0.0/0")
    error_message = "Give at least one CIDR, and never the whole internet."
  }
}

# Sizes. Override them in terraform.tfvars; see example.tfvars.

variable "kubernetes_version" {
  description = "EKS version, in standard support."
  type        = string
  default     = "1.37" # standard support until 2027-12-01
}

variable "db_instance_class" {
  description = "RDS instance class."
  type        = string
  default     = "db.m8g.xlarge" # 4 vCPU, 16 GiB
}

variable "db_storage_gb" {
  description = "gp3 storage. From 400 GB on, RDS PostgreSQL gives 12,000 IOPS and 500 MiB/s; below it, 3,000 and 125."
  type        = number
  default     = 400
}

variable "db_max_connections" {
  description = "PostgreSQL max_connections. Must cover replicas times DB_POOL_SIZE, with room for a rollout."
  type        = number
  default     = 500
}
