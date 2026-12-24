# Optional. Copy to terraform.tfvars (gitignored) to change a size. These are the defaults.
# The region comes from AWS_REGION; account and allowed address are filled in by up.sh.

kubernetes_version = "1.37"
db_instance_class  = "db.m8g.xlarge"
db_storage_gb      = 400
db_max_connections = 500
