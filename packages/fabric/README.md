# SharedWorld Mod

SharedWorld Mod is the current player-facing client package for Fabric. It
adds the Shared Worlds flow to Minecraft and coordinates with the SharedWorld
backend for session ownership, sync, invites, and recovery.

## Current Support

- SharedWorld builds one jar per Minecraft bucket: `1.20.1`, `1.21.1`, `1.21.6`, `1.21.9`, `1.21.11` (default), and `26.1`/`26.2`/`26.3` (modern project, -PsharedworldMcBucket selects)
- The `neoforge/` project builds NeoForge jars for `1.21.1`/`1.21.6`/`1.21.9`/`1.21.11` (default) and `26.1`/`26.2`/`26.3` via `-PsharedworldMcBucket=<bucket>` (26.x uses Java 25). Drop `e4mc-neoforge-<ver>.jar` (covers 1.20.2–26.3, including 26.x) or an `e4steam` NeoForge jar into `packages/fabric/neoforge/local/mods/` for local dev runs.
- The validated stable pair is `Minecraft 1.21.11 + e4mc 6.1.0-fabric`
- Older `e4mc` builds such as `6.0.6` are historical reference points, not the
  current support promise
- Future `e4mc` upgrades should be appended to the manifest allowlist only
  after validation
- `e4steam` (the Steam P2P fork, mod id `e4steam`) is also supported as a soft
  alternative: when classic e4mc is absent, hosting starts a `FRIENDS_ONLY`
  `SteamSession` and publishes its `s-...steam` address (Steam login required;
  guests must be Steam friends of the host and have `e4steam` installed). Drop an
  `e4steam` jar into `packages/fabric/local/mods/` for local dev runs.

## Build Requirements

- Java 21 JDK
- A Fabric-compatible `e4mc` jar available in `packages/fabric/local/mods/`
- A SharedWorld backend if you want to exercise full end-to-end flows locally

Nested jars inside local runtime mods are automatically extracted into the
development classpath so packaged dependencies inside mods like `e4mc` work in
the generated run configurations.

## Build

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
GRADLE_USER_HOME=$HOME/.cache/sharedworld-gradle \
bash ./gradlew --no-daemon -p packages/fabric remapJar
```

The remapped release jar is written to `packages/fabric/build/libs/`.
