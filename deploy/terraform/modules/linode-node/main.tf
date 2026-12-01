variable "name" { type = string }
variable "region" { type = string }
variable "plan" { type = string }
variable "image" { type = string }
variable "ssh_public_keys" { type = list(string) }

resource "linode_firewall" "edge" {
  label           = "${var.name}-edge"
  inbound_policy  = "DROP"
  outbound_policy = "ACCEPT"

  inbound {
    label    = "minecraft"
    action   = "ACCEPT"
    protocol = "TCP"
    ports    = "25565"
    ipv4     = ["0.0.0.0/0"]
    ipv6     = ["::/0"]
  }
}

resource "linode_instance" "edge" {
  label                = var.name
  region               = var.region
  type                 = var.plan
  image                = var.image
  authorized_keys      = var.ssh_public_keys
  interface_generation = "legacy_config"
  firewall_id          = linode_firewall.edge.id
}

output "ipv4" { value = linode_instance.edge.ip_address }
output "ipv6" { value = split("/", linode_instance.edge.ipv6)[0] }
