data "aws_availability_zones" "available" {
  state = "available"

  # EKS cannot place its control plane in these zones.
  exclude_zone_ids = ["use1-az3", "usw1-az2", "cac1-az3"]

  filter {
    name   = "opt-in-status"
    values = ["opt-in-not-required"]
  }
}

locals {
  # Three zones: losing one leaves two for the pods and the RDS standby.
  zones = { for i, zone in slice(data.aws_availability_zones.available.names, 0, 3) : zone => i }
}

resource "aws_vpc" "main" {
  cidr_block           = "10.40.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = local.name }
}

# Closes the default group: nothing uses it.
resource "aws_default_security_group" "closed" {
  vpc_id = aws_vpc.main.id
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = local.name }
}

# Holds only the NAT gateway. The application has no public endpoint and no load balancer:
# the load test runs inside the cluster.
resource "aws_subnet" "public" {
  vpc_id            = aws_vpc.main.id
  availability_zone = keys(local.zones)[0]
  cidr_block        = "10.40.0.0/24"
  tags              = { Name = "${local.name}-public" }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${local.name}-public" }

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }
}

resource "aws_route_table_association" "public" {
  subnet_id      = aws_subnet.public.id
  route_table_id = aws_route_table.public.id
}

resource "aws_eip" "nat" {
  domain = "vpc"
  tags   = { Name = "${local.name}-nat" }

  depends_on = [aws_internet_gateway.main]
}

# One NAT gateway, not one per zone. It carries image pulls, tokens and Cognito keys, never
# payments, which stay between pods and database. If its zone fails, running pods keep authorizing.
# Production would pay for one per zone, so that new nodes can also start.
resource "aws_nat_gateway" "main" {
  allocation_id = aws_eip.nat.id
  subnet_id     = aws_subnet.public.id
  tags          = { Name = local.name }

  depends_on = [aws_route_table_association.public]
}

resource "aws_subnet" "nodes" {
  for_each = local.zones

  vpc_id            = aws_vpc.main.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(aws_vpc.main.cidr_block, 4, each.value + 1)
  tags              = { Name = "${local.name}-nodes-${each.key}" }
}

resource "aws_route_table" "nodes" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${local.name}-nodes" }

  route {
    cidr_block     = "0.0.0.0/0"
    nat_gateway_id = aws_nat_gateway.main.id
  }
}

resource "aws_route_table_association" "nodes" {
  for_each = aws_subnet.nodes

  subnet_id      = each.value.id
  route_table_id = aws_route_table.nodes.id
}

# Free, and keeps ECR layers off the NAT gateway, which charges per GB.
resource "aws_vpc_endpoint" "s3" {
  vpc_id          = aws_vpc.main.id
  service_name    = "com.amazonaws.${var.region}.s3"
  route_table_ids = [aws_route_table.nodes.id]
  tags            = { Name = "${local.name}-s3" }
}

# No route table association: they use the VPC's main table, which has no way out.
resource "aws_subnet" "database" {
  for_each = local.zones

  vpc_id            = aws_vpc.main.id
  availability_zone = each.key
  cidr_block        = cidrsubnet(aws_vpc.main.cidr_block, 8, each.value + 101)
  tags              = { Name = "${local.name}-database-${each.key}" }
}
