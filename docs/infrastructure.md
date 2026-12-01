# Nexus infrastructure

## Where the network runs

Run one k3s server on an always-on Linux host with disk backups and a stable overlay address. Join the i7-4790K machines, a Linux VM on the Mac mini, and rented dedicated Linux servers as agents. Size the VM explicitly and disable host sleep. An Arm VM needs arm64-compatible container images for every workload it can receive. Apply architecture placement for images published only for amd64.

Put Velocity behind a TCP LoadBalancer Service on port 25565. The Ansible edge flag adds `svccontroller.k3s.cattle.io/enablelb=true`, switching ServiceLB into an allow list. Bring up at least one labelled edge before deploying the proxy Service. Traefik is disabled. A rented edge with a public address avoids forwarding game traffic through a home router. For an edge behind NAT, forward TCP 25565 to that host and publish the router's public address. Publish IPv6 only after verifying inbound IPv6 connectivity. [k3s ServiceLB](https://docs.k3s.io/networking/networking-services)

The public records for `play.<domain>` point to the edges. The wildcard `*.play.<domain>` points to the same proxies. Velocity reads the hostname in the Minecraft handshake and asks the control plane to resolve or wake the corresponding server. Creating or hibernating a player's world requires no DNS mutation. Keep Postgres, NATS, k3s, kubelets and Paper backends private.

## Tailnet connectivity

Use separate ACL groups or tags for cluster servers, dedicated agents, burst agents and administrators. Permit the required traffic **over the overlay**: TCP 6443 from workers and administrative clients to the API, UDP 8472 between nodes for Flannel VXLAN, TCP 10250 between the appropriate control-plane/metrics clients and kubelets, and administrative SSH from your operator identities. The example uses a single k3s server with its default embedded SQLite datastore. An embedded-etcd HA design also needs server-to-server TCP 2379–2380 and a separately designed quorum and backup procedure. [k3s requirements](https://docs.k3s.io/installation/requirements)

The roles configure each kubelet's node IP and Flannel interface to use Tailscale. Ensure node addresses and pod/service CIDRs do not overlap any LAN, VPN or WireGuard routes. Permit outbound access to DNS, time, package and image registries, the Tailscale coordination/relay service and snapshot storage. The static edge cloud firewalls accept TCP 25565. The Linux ingress policy filters the selected external interface before Kubernetes destination NAT and preserves established connections and required IP control traffic. Nodes behind restrictive firewalls can use relays. Verify the latency and throughput between a proxy and each region with `tailscale ping <node>`, then a Minecraft join and snapshot restore.

## Bootstrap dedicated machines

Use a current Debian or Ubuntu Linux image with systemd. Ansible runs from an administrator's machine with SSH keys, privilege escalation and working tailnet access. The example configuration targets one control-plane host. Put your inventory and vault outside the repository.

1. Copy `deploy/ansible/inventory.example.yml` into your private inventory. Set actual hostnames, the correct external interface on each host, all authorized administrator public keys, the k3s version, region, pool and edge flag. Keep the intended control-plane tailnet address or a stable name in `k3s_join_url`.
2. Create an encrypted vault with `ansible-vault create vault.yml`. Supply a tagged `tailscale_auth_key` and distinct high-entropy `k3s_server_token` and `k3s_agent_token` values. Keep the server token with encrypted datastore backups. On first bootstrap with a generated CA, the server takes the initial short server token. For subsequent agents, set `k3s_join_token` to the secure-format contents of `/var/lib/rancher/k3s/server/agent-token` from the control-plane host. Supply the same secure-format credential to burst bootstrap Secrets. [k3s token formats](https://docs.k3s.io/cli/token)
3. For newly imaged hosts use console/private LAN access, an existing login with sudo and that host's initial SSH address. Enroll first with the overlay-only play. If a new cloud edge starts behind its closed firewall, enroll Tailscale through the provider's out-of-band console. Once the host is enrolled, switch `ansible_host` to its numeric Tailscale IPv4 address. The base role checks this before applying firewall rules.
4. Run the full play over Tailscale using the initial authorized SSH user until the administrator account exists. Verify a second SSH session with the new account. The roles configure keys, sudo, SSH, chrony, apt updates, swap, sysctls, process/file limits, the ingress filter and k3s. Hosts update serially. Applying a new k3s version or configuration restarts the relevant service. Schedule that change while game capacity is available.

```sh
cd deploy/ansible
ansible-playbook -i /secure/inventory.yml site.yml --syntax-check
ansible-playbook -i /secure/inventory.yml site.yml --tags overlay -e @/secure/vault.yml --ask-vault-pass
ansible-playbook -i /secure/inventory.yml site.yml -e @/secure/vault.yml --ask-vault-pass
```

The server writes a root-readable kubeconfig to `/etc/rancher/k3s/k3s.yaml`. Use `sudo k3s kubectl get nodes -o wide` on the server. For a separate administrative client, protect the copied kubeconfig with mode 0600 and replace the loopback server address with the overlay API endpoint covered by its TLS SAN. Check the `INTERNAL-IP` column against the overlay addresses. Check labels with `kubectl get nodes -L nexus.jcedeno.us/pool,nexus.jcedeno.us/node-pool,topology.kubernetes.io/region,svccontroller.k3s.cattle.io/enablelb`.

## Terraform

The example root is `deploy/terraform/environments/prod`. The modules manage DNS-only Cloudflare A/AAAA and wildcard records, an optional Java Edition SRV record for the base hostname, one private R2 or B2 bucket and optional static Vultr or Linode edge nodes. Keep Terraform-managed edge instances separate from worker NodePools. At zero burst demand the edge still serves sleeping-world pings.

1. Configure a protected, locked remote state backend suitable for your account. Copy `terraform.tfvars.example` to a private `terraform.tfvars`. Replace every example address, zone/account ID, bucket name and plan. The dedicated edge maps can be used with an existing rented server. Empty cloud edge maps request zero additional always-on instances.
2. Supply credentials through the provider environment. Cloudflare uses `CLOUDFLARE_API_TOKEN` with DNS edit for the zone and R2 storage permission if provisioning R2. B2 uses `B2_APPLICATION_KEY_ID` and `B2_APPLICATION_KEY` with bucket management permissions. Vultr uses `VULTR_API_KEY` and Linode uses `LINODE_TOKEN` for their managed instances/firewalls. Use separate bucket-scoped S3 access keys for the Nexus runtime.
3. Select `storage_backend = "r2"` with `account_id`, or `"b2"` with `b2_region` matching your B2 account. Set per-edge public key IDs for Vultr or SSH public keys for Linode. Inspect the plan before applying, particularly public DNS changes, instance replacements and storage deletions. The bucket resource has destroy protection. For a backend migration, copy and verify the snapshots first, then plan the state transition separately.
4. Initialize, validate and save a plan. Apply the reviewed plan in the target environment and read the `s3_endpoint`, `s3_region` and `s3_bucket` outputs into the Helm runtime configuration. Keep plans, state and credentials private. Commit the generated provider lock file during deployment.

```sh
cd deploy/terraform/environments/prod
terraform init
terraform validate
terraform plan -out=prod.tfplan
terraform apply prod.tfplan
terraform output s3_endpoint
```

For a newly created static edge, enroll and join it through the dedicated-agent play. Set `nexus_edge: true` and verify correct ServiceLB placement before routing players to the new IP. On a live network use separate deployment steps for VM creation and DNS cutover. The DNS module also accepts existing edge maps and can be used in a separate state for this purpose.

## Cost model

Budget the baseline monthly, then add incremental burst consumption. As an **illustrative** calculation, 120 W continuously at USD 0.18/kWh over 730 hours costs USD 15.77 in electricity. Add a USD 45/month rented edge and the baseline is USD 60.77 before storage, ISP, hardware replacement or tax. Two workers configured at 60 milli-USD per hour running for 30 hours each add USD 3.60. At that same configured rate, leaving both workers up for 730 hours adds USD 87.60. Measure actual power at the wall and enter provider prices for each region and plan.

R2 Standard lists USD 0.015/GB-month plus metered operations and free internet egress. B2 starts at USD 6.95/TB-month with egress allowances. At the published unit rates, 100 GB for a full month is about USD 1.50 on R2 or USD 0.70 on B2 before free tiers and ancillary charges. Restore frequency, retained snapshots and object counts affect the total. Pricing checked December 1, 2026. [Cloudflare R2 pricing](https://developers.cloudflare.com/r2/pricing/) · [Backblaze B2 pricing](https://www.backblaze.com/cloud-storage/pricing)

## Runbooks

**Add a dedicated machine.** Install Linux, including inside the Mac mini VM, then add the inventory host under `k3s_agents`. Enroll with `--tags overlay --limit HOST`, switch to the overlay IP, and rerun the full play with `--limit HOST`. Check Ready status, platform image architecture, free node capacity and region/pool labels. Add a static NodePool with a name matching `nexus_node_pool` to report the host. On existing nodes, reconcile label changes explicitly with `kubectl label node HOST KEY=VALUE --overwrite`. k3s registration flags apply at initial registration.

**Rotate credentials.** Replace provider tokens in the existing Kubernetes credential Secret with tokens for the same account. Verify the pool condition and inventory, then revoke the old token. Replace Tailscale enrollment keys in the vault and bootstrap Secrets, revoke the old key and review enrolled devices. WG peers have individual keys and IPs: replace a drained slot's keypair and update both the gateway and bootstrap Secret before reusing it.

For k3s agent-token rotation, stop new purchases with a zero node cap, update the separate agent password in the server vault and rerun the server role. Retrieve the newly issued secure-format agent token. Update dedicated-agent vaults and bootstrap Secrets, roll agents in scheduled maintenance and recycle existing burst nodes as games finish. Verify a staging join, then restore the cap. To rotate the **server** token, take and securely retain a datastore backup with the matching old token first. Use the k3s server-token rotation procedure, update the encrypted server configuration and restart the affected servers/agents as directed. Each backup needs the server token that protected it. [k3s rotation and backup considerations](https://docs.k3s.io/cli/token)

**Add a burst region.** Check the region's plan, OS image, firewall, peer connectivity and measured price. Define a new NodePool, reserve allocatable CPU and memory, pin the cluster's k3s version and cap it at one node for commissioning. Submit one operator-created game pinned to the new region, observe the worker become Ready, join through Velocity, then let the game stop and verify scale-to-zero in both Kubernetes and the provider console. See [the autoscaler runbook](autoscaler.md).

**Change DNS or replace an edge.** Bring up and test the new edge, including direct TCP/25565 reachability from outside the tailnet. Add the new IP to the A/AAAA maps, apply the DNS change and verify `dig +short play.example.org` and `dig +short test.play.example.org`. For SRV, use `dig +short SRV _minecraft._tcp.play.example.org`. Verify a real hostname-based join and wake. Remove the retiring edge's IP, wait at least the previous TTL and drain connected players before decommissioning. Multiple addresses provide distribution; DNS health checks and session migration require separate operations.
