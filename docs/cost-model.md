# What does a month of Nexus cost?

A network pays for the machines that stay on, the time it rents overflow workers and the compressed worlds it retains. A sleeping world releases its pod's CPU and memory. Cash savings depend on whether the released capacity lets a worker shut down or a purchase be avoided.

## Planning inputs

| Input | Illustrative value | Where to replace it |
| --- | --- | --- |
| Owned i7-4790K-class worker | 32 GiB installed, 120 W average wall draw, USD 0.18/kWh | Measure whole-machine power and usable node capacity. Hardware is already owned in this example. |
| Rented always-on edge | USD 45/month | Use the actual fixed infrastructure bill. The example includes control services within this baseline. |
| Vultr burst / Linode burst | USD 0.060 / 0.065 per VM-hour | These are **configured example rates**, 60 / 65 milli-USD, for the disabled `vultr-ewr` / `linode-us-east` pools. Replace with actual provider/region/plan rates. Both example pools declare 7,000 MiB allocatable and 3,500 millicpu. |
| Object storage | R2 Standard USD 0.015/GB-month or B2 starting at USD 6.95/TB-month (~0.00695/decimal GB-month) | Gross storage rates checked December 1, 2026. Apply account allowances, usage tiers, operation charges, transfer and billing-unit rounding for the actual bill. |
| Compressed world | 0.8 GB per full archive, five retained on average | Measure actual stored bytes over the billing period. Snapshots are full archives, so a large world dominates storage even if it rarely wakes. |

The infrastructure guide covers dedicated machines, Terraform-managed edge resources and storage. The autoscaler only provisions against configured NodePool rates, quotas and fit. R2 needs a suitable writer provisioning strategy. The built-in per-world issuers target B2 and MinIO. [Infrastructure](infrastructure.md) · [Terraform](../deploy/terraform/) · [Pool examples](../deploy/helm/nexus/values.yaml) · [Autoscaler](autoscaler.md) · [R2 pricing](https://developers.cloudflare.com/r2/pricing/) · [B2 pricing](https://www.backblaze.com/cloud-storage/pricing)

## Memory and player capacity

These ratios divide configured slots by the default pod memory request. They describe admission ceilings. Effective players per GiB also depend on world generation, entities, plugins, view distance, tick time, CPU and player behavior. Measure TPS/MSPT and actual concurrency before sizing a production node. The memory budget covers the container, with a smaller JVM heap. [Template values](../deploy/helm/nexus/values.yaml) · [Pod sizing](../services/internal/operator/pod.go)

| Default template | GiB per pod | Configured slots | Slots/GiB |
| --- | ---: | ---: | ---: |
| Lobby | 1 | 100 (soft capacity 80) | 100 (80 soft) |
| UHC | 3 | 48 | 16 |
| Custom UHC | 3 | 32 | 10.7 |
| Meetup | 1.5 | 24 | 16 |
| Hunger Games | 2 | 24 | 12 |
| SkyWars, each queue | 1.5 | 24 | 16 |
| FightClub | 1 | 16 | 16 |
| Vanilla Survival | 2 | 12 | 6 |

Limbo has no base template to price. Keeping one warm lobby and one member in each of the six stock game queues requests **11.5 GiB** before any survival pod. A live match can trigger another warm member. Use observed replica counts for a running network.

## Formulas

- **Baseline power** = average watts ÷ 1,000 × hours powered × price per kWh.
- **Burst compute** = sum across workers of billed VM-hours × worker rate. Include provisioning, boot, empty-node delay and billing increments.
- **Storage per world** ≈ average retained full archives × mean compressed GB × price per GB-month. Add temporary overlapping uploads, noncurrent object versions, orphaned archives and separately retained recovery copies if applicable.
- **Concurrent fit** = floor((allocatable MiB − other pod requests) ÷ world request in MiB), further constrained by CPU, placement and disk. Peak overlap determines required workers. Mean player count alone cannot predict it.
- **Monthly total** = fixed rental + baseline power + burst compute + object storage + requests/transfer + other operating costs.

## Worked example in USD

Assume a 730-hour month, one owned box and one rented edge. Reserve 8 GiB of the owned machine for system services and headroom. The stock warm fleet takes 11.5 GiB, leaving 12.5 GiB, enough for six 2 GiB survival pods. Assume nine worlds become active together in 30 four-hour windows. The other three fit one 7,000 MiB burst worker (6,144 MiB requested). This example assumes measured CPU and placement also permit that packing and the warm fleets stay at their baseline size.

Budget ten additional minutes per window for the survival idle timer and ten for the empty worker delay, plus a provisioning/boot allowance of ten minutes. Then 30 × 4.5 = **135 billed VM-hours** under an hourly-rate model with fractional hours. Replace this estimate with provider billing records.

| Monthly line | Calculation | USD |
| --- | --- | ---: |
| Dedicated power | 0.120 kW × 730 h × 0.18 | 15.77 |
| Edge rental | Assumed flat charge | 45.00 |
| Vultr-model overflow | 135 h × 0.060 | 8.10 |
| R2 gross storage | 9 worlds × 5 versions × 0.8 GB × 0.015 | 0.54 |
| **Modeled subtotal** | Power + edge + overflow + storage | **69.41** |

At the B2 example rate, 36 GB costs about USD 0.25, or **USD 69.12** with the same compute. At the Linode pool's configured rate, overflow is about USD 8.78. Per world, steady retained storage is roughly USD 0.060/month on R2 or USD 0.028/month on B2 before allowances.

Keeping all nine worlds resident requires the example overflow VM for 730 hours, or USD 43.80 at the Vultr rate. Sleeping them avoids **595 modeled VM-hours and USD 35.70/month**. The owned machine and edge remain powered throughout. The subtotal excludes taxes, ISP, hardware replacement, operations labor, extra backup copies and metered API/transfer charges. In an installation where the worlds already fit on dedicated hardware, the immediate benefit is room for more games.
