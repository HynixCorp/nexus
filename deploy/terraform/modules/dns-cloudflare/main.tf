variable "zone_id" { type = string }
variable "domain" { type = string }
variable "ipv4" { type = map(string) }
variable "ipv6" { type = map(string) }
variable "publish_srv" {
  type    = bool
  default = false
}

locals {
  play = "play.${trimsuffix(var.domain, ".")}"
}

resource "cloudflare_dns_record" "ipv4" {
  for_each = var.ipv4
  zone_id  = var.zone_id
  name     = local.play
  type     = "A"
  content  = each.value
  ttl      = 120
  proxied  = false
}

resource "cloudflare_dns_record" "ipv6" {
  for_each = var.ipv6
  zone_id  = var.zone_id
  name     = local.play
  type     = "AAAA"
  content  = each.value
  ttl      = 120
  proxied  = false
}

resource "cloudflare_dns_record" "slug" {
  zone_id = var.zone_id
  name    = "*.${local.play}"
  type    = "CNAME"
  content = local.play
  ttl     = 120
  proxied = false

  lifecycle {
    precondition {
      condition     = length(var.ipv4) + length(var.ipv6) > 0
      error_message = "Provide at least one reachable Minecraft edge address."
    }
  }
}

resource "cloudflare_dns_record" "minecraft" {
  count   = var.publish_srv ? 1 : 0
  zone_id = var.zone_id
  name    = "_minecraft._tcp.${local.play}"
  type    = "SRV"
  ttl     = 120
  data = {
    priority = 0
    weight   = 0
    port     = 25565
    target   = local.play
  }
}
