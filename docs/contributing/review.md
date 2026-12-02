# Prepare a change for review

Keep rules, timings and loot in YAML or server settings. Localize player-facing text through MiniMessage bundles. Keep Bukkit world mutations on the server thread and move blocking work off it. Document public APIs and put non-trivial rules under tests. Use the module's established formatting and shared helpers. [Repository rules](../../AGENTS.md)

Identify the module that owns each file. Coordinate shared registrations with its owner. Preserve wire and CRD field meanings across versions, regenerate the affected outputs and describe the migration or compatibility implications. For a local helper with multiple prospective users, list it under **Promotion candidates**. Use Conventional Commits and stage only named paths in a shared working tree. [Contribution guide](../../CONTRIBUTING.md)

Review lifecycle changes through disconnects, re-entry, teardown and partial failure. For storage and rewards, check retries, concurrent delivery and the caller's actual identity. Include a regression test at the layer where the problem appeared. For an existing review finding, cite its ID, the affected path and the fixing commit, then record the verification and outstanding limits. [Platform trackers](../reviews/)

## Issue labels

| Label | Use |
| --- | --- |
| `bug` | Observed behavior differs from the documented or expected result. |
| `enhancement` | New capability or a change to existing behavior. |
| `game-proposal` | A proposed game with rules, lifecycle, capacity and an acceptance scenario. Use with `enhancement`. |
| `documentation` | Contributor, player or operator documentation changes. |
| `good first issue` | A bounded change with a named module, reproduction or example and a focused check. |

Maintainers can create missing labels in the repository settings. Report sensitive findings through the [security policy](../../SECURITY.md).
