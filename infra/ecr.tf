resource "aws_ecr_repository" "main" {
  name                 = local.name
  image_tag_mutability = "IMMUTABLE"
  force_delete         = true # destroy also removes the images

  image_scanning_configuration {
    scan_on_push = true
  }
}
