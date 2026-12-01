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
variable "hidden_version_days" {
  description = "Days a superseded or deleted world object version is kept on B2 before it is removed for good."
  type        = number
  default     = 7
  validation {
    condition     = var.hidden_version_days >= 1 && floor(var.hidden_version_days) == var.hidden_version_days
    error_message = "Keep hidden versions for a whole number of days, at least one."
  }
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

  # B2 keeps every version of a file. The agent and the control plane delete
  # exact versions, and this rule removes whatever was only hidden: superseded
  # latest.json manifests and archives deleted without a version ID. Current
  # versions are never expired. R2 has no object versions, so deletes there
  # are already final.
  lifecycle_rules {
    file_name_prefix             = "servers/"
    days_from_hiding_to_deleting = var.hidden_version_days
  }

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
