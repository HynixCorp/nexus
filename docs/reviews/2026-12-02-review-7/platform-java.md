# Review 7 — Java platform, Velocity and survival

Reviewed the five Java platform modules, the Velocity plugin, the survival plugin and their Gradle conventions from `4b8c9d47`. The scoped Gradle build and test tasks passed for all seven modules on Temurin 25. Finding line numbers refer to the starting commit.

| ID | Sev | Finding | Fix | Test |
| --- | --- | --- | --- | --- |
| R7-PLATFORM-JAVA-1 | major | `servers/survival/src/main/java/us/jcedeno/nexus/survival/SurvivalPlugin.java:75` enqueued full settings replacements outside the periodic snapshot barrier. Restoring a backup taken immediately after a settings change could restore the earlier configuration alongside the newer world. | `551026f2` registers a final ordered settings write. Disk failure aborts capture. | `ConfigWriterTest.snapshotCheckpointWaitsForPriorWritesAndReportsDiskFailures`, `OnlineSnapshotsTest` |
