# Review 7 — persistent realms and four match plugins

Review started at `4b8c9d47` on SkyBlock, Prison, Lifesteal, Walls, Capture the Wool, Pillars and Wool Battle. Source inspection and module builds are in progress.

| ID | Sev | Finding | Fix | Test |
| --- | --- | --- | --- | --- |

## Checked and sound

- All three realm ledgers force a temporary file and atomically replace the destination on a serial writer. Their snapshot handlers register a future with the Paper save barrier.
