variable "name" { type = string }
variable "region" { type = string }
variable "plan" { type = string }
variable "os_id" { type = number }
variable "ssh_key_ids" { type = list(string) }

resource "vultr_firewall_group" "edge" {
  description = "${var.name} Minecraft edge"
}

resource "vultr_firewall_rule" "minecraft" {
  for_each          = { v4 = "0.0.0.0", v6 = "::" }
  firewall_group_id = vultr_firewall_group.edge.id
  ip_type           = each.key
  protocol          = "tcp"
  subnet            = each.value
  subnet_size       = 0
  port              = "25565"
}

resource "vultr_instance" "edge" {
  label             = var.name
  hostname          = var.name
  region            = var.region
  plan              = var.plan
  os_id             = var.os_id
  ssh_key_ids       = var.ssh_key_ids
  firewall_group_id = vultr_firewall_group.edge.id
  enable_ipv6       = true
  depends_on        = [vultr_firewall_rule.minecraft]
}

output "ipv4" { value = vultr_instance.edge.main_ip }
output "ipv6" { value = vultr_instance.edge.v6_main_ip }
