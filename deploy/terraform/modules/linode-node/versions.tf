terraform {
  required_version = ">= 1.6, < 2.0"
  required_providers {
    linode = {
      source  = "linode/linode"
      version = "~> 4.10"
    }
  }
}
