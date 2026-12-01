variable "backend" {
  type = string
  validation {
    condition     = contains(["r2", "b2"], var.backend)
    error_message = "Choose r2 or b2."
  }
}
variable "bucket_name" { type = string }
variable "cloudflare_account_id" {
  type    = string
  default = null
}
variable "b2_region" {
  type    = string
  default = null
}

resource "cloudflare_r2_bucket" "worlds" {
  count      = var.backend == "r2" ? 1 : 0
  account_id = var.cloudflare_account_id
  name       = var.bucket_name

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = var.cloudflare_account_id != null
      error_message = "Provide the R2 account ID."
    }
  }
}

resource "b2_bucket" "worlds" {
  count       = var.backend == "b2" ? 1 : 0
  bucket_name = var.bucket_name
  bucket_type = "allPrivate"

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = var.b2_region != null
      error_message = "Provide the B2 account region for the S3 endpoint."
    }
  }
}

output "endpoint" {
  value = var.backend == "r2" ? "https://${var.cloudflare_account_id}.r2.cloudflarestorage.com" : "https://s3.${var.b2_region}.backblazeb2.com"
}
output "region" { value = var.backend == "r2" ? "auto" : var.b2_region }
output "bucket" { value = var.bucket_name }
