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
    vultr = {
      source  = "vultr/vultr"
      version = "~> 2.33"
    }
    linode = {
      source  = "linode/linode"
      version = "~> 4.10"
    }
  }
}
