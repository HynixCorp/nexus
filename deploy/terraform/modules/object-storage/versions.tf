terraform {
  required_version = ">= 1.6, < 2.0"
  required_providers {
    cloudflare = {
      source  = "cloudflare/cloudflare"
      version = "~> 5.29"
    }
    b2 = {
      source  = "Backblaze/b2"
      version = "~> 0.14.1"
    }
  }
}
