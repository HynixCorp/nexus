variable "domain" { type = string }
variable "zone_id" { type = string }
variable "account_id" {
  type    = string
  default = null
}
variable "storage_backend" { type = string }
variable "bucket_name" { type = string }
variable "b2_region" {
  type    = string
  default = null
}
variable "dedicated_ipv4" {
  type    = map(string)
  default = {}
}
variable "dedicated_ipv6" {
  type    = map(string)
  default = {}
}
variable "publish_srv" {
  type    = bool
  default = false
}
variable "vultr_edges" {
  type    = map(object({ region = string, plan = string, os_id = number, ssh_key_ids = list(string) }))
  default = {}
}
variable "linode_edges" {
  type    = map(object({ region = string, plan = string, image = string, ssh_public_keys = list(string) }))
  default = {}
}

module "vultr" {
  source      = "../../modules/vultr-node"
  for_each    = var.vultr_edges
  name        = each.key
  region      = each.value.region
  plan        = each.value.plan
  os_id       = each.value.os_id
  ssh_key_ids = each.value.ssh_key_ids
}

module "linode" {
  source          = "../../modules/linode-node"
  for_each        = var.linode_edges
  name            = each.key
  region          = each.value.region
  plan            = each.value.plan
  image           = each.value.image
  ssh_public_keys = each.value.ssh_public_keys
}

module "dns" {
  source      = "../../modules/dns-cloudflare"
  domain      = var.domain
  zone_id     = var.zone_id
  publish_srv = var.publish_srv
  ipv4 = merge(var.dedicated_ipv4,
    { for k, node in module.vultr : "vultr-${k}" => node.ipv4 },
    { for k, node in module.linode : "linode-${k}" => node.ipv4 }
  )
  ipv6 = merge(var.dedicated_ipv6,
    { for k, node in module.vultr : "vultr-${k}" => node.ipv6 },
    { for k, node in module.linode : "linode-${k}" => node.ipv6 }
  )
}

module "storage" {
  source                = "../../modules/object-storage"
  backend               = var.storage_backend
  cloudflare_account_id = var.account_id
  bucket_name           = var.bucket_name
  b2_region             = var.b2_region
}

output "s3_endpoint" { value = module.storage.endpoint }
output "s3_region" { value = module.storage.region }
output "s3_bucket" { value = module.storage.bucket }
