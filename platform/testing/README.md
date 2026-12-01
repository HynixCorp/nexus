# Paper integration tests

Add `testImplementation(project(":platform:testing"))` to a Paper module and register a `PaperExtension` with JUnit's `@RegisterExtension`. The extension starts and tears down one MockBukkit server per test. Use `paper.enable(plugin -> ...)` to mount a game or listener while Paper lifecycle registrations are available.

Install `FakeNexusApi` with a test context and set standalone to false to capture the managed shutdown request. Its status records heartbeat snapshots at each state, slot or metadata write, and lets a test control the result and shutdown futures. Menus record the current menu and navigation history. Sidebars retain the callbacks for each viewer. The message double renders MiniMessage strings and English bundle entries.

`MatchDriver` joins fake players through Bukkit and advances Paper scheduler ticks. It can also publish a simulated death to regular gameplay listeners. The test server completes chunk and teleport futures immediately and tracks plugin chunk tickets in memory.

The registry mapping resource overlays the MockBukkit 4.130.0 class table with the world-clock and timeline classes required by Paper 26.3 build 273. See [MockBukkit issue #1684](https://github.com/MockBukkit/MockBukkit/issues/1684). The test world also supplies a replacement for the removed time-event constructor used by this MockBukkit version.
