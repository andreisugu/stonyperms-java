# Adding a platform

`stonyperms-java` is five Gradle modules: `core` holds everything that is not tied to a server
(including the standalone engine, stores, HTTP/SSE client, and embedded Gate-compatible HTTP/SSE/Web
server), and `paper`, `fabric`, `neoforge`, and `velocity` are four worked examples of adapting it. This
document is the contract a new module follows. It is written from what the existing modules actually
do, so when the code and this page disagree, the code is right and this page is a bug.

## What a platform module is

A platform module is a Gradle subproject that:

- depends on `:core` and registers itself in `settings.gradle.kts`;
- supplies one `CommandPlatform` implementation, which is the only place platform types appear;
- registers the `/stonyperms` command and its two permission nodes with its own server;
- produces exactly one jar named the way `scripts/collect-release-assets.sh` expects.

At runtime the module owns a `CommandHandler`, built as
`new CommandHandler(api, platform)` where `api` is a `StonyPermsAPI` from `core`, and forwards
`execute(Object sender, String label, String[] args)` and
`tabComplete(Object sender, String[] rawArgs)` to it. Everything else — the permission engine,
the stores, the HTTP client, the SSE reader, the whole command tree and its rendering — lives in
`core` and is not the module's business.

## Register the module

`settings.gradle.kts` names the modules the build has:

```kotlin
rootProject.name = "stonyperms-java"

include("core", "paper", "fabric", "neoforge", "velocity")
```

Add your module there and the rest follows from it: `scripts/collect-release-assets.sh` reads
the module list from `./gradlew -q projects` rather than from a list of its own, the root build
(`build.gradle.kts`) sets `group = "dev.stonyperms"` and the derived version on every
subproject, and every `JavaCompile` uses `options.release = 25`. There is nothing to add to the
release workflow either.

The `dependencyResolutionManagement` block in `settings.gradle.kts` is where a new platform's
repository goes — Paper's comes from `repo.papermc.io`, Fabric's from `maven.fabricmc.net` — and
a plugin itself, like Fabric Loom, needs its repository under `pluginManagement` instead.

## Implement `CommandPlatform`

`dev.stonyperms.core.cmd.CommandPlatform` is the whole contract. Every method takes or returns
platform-neutral types:

```java
public interface CommandPlatform {

    record OnlinePlayerRef(UUID uuid, String name, Map<String, String> contexts) {}

    boolean hasAdminPermission(Object sender);
    boolean hasWritePermission(Object sender);
    String actorName(Object sender);
    void sendMessage(Object sender, String message);
    List<String> onlinePlayerNames();
    Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid);
    void requestRefreshAll();
    void requestRefreshPlayer(UUID uuid);
    boolean reload();
    String statusSummary();
    Map<String, String> defaultContexts();

    default List<String> collectKnownPermissions() { return List.of(); }
    default Map<String, List<String>> collectExtraContexts() { return Map.of(); }
    default void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
        sendMessage(sender, prefix + " " + url);
    }
}
```

The `Object sender` is deliberate, not laziness. `CommandHandler` passes back the same object
its caller gave it, so `core` never has to know what a Bukkit `CommandSender`, a Brigadier
`CommandSourceStack` or any future sender type is, and stays compilable with no server on the
classpath. Each implementation narrows it once, at the top of the method, and refuses politely
when it is not its own type:

```java
// paper
public boolean hasAdminPermission(Object sender) {
    return sender instanceof CommandSender cs
            && (cs.hasPermission("stonyperms.admin") || cs.hasPermission("stonyperms.*"));
}
```

```java
// fabric
public boolean hasAdminPermission(Object sender) {
    return sender instanceof CommandSourceStack stack && StonyPermsFabricMod.hasAdminPermission(stack);
}
```

What each method is for, in the order they appear:

| Method | What `core` uses it for |
| :--- | :--- |
| `hasAdminPermission`, `hasWritePermission` | gate every route: read-only routes need admin, mutating ones need write, and mutating routes also fail when `write.enabled` is off |
| `actorName` | the name that lands in the audit log and in `X-StonyPerms-Actor`; a console sender, a player and a blank all have to produce something usable |
| `sendMessage` | all command output; dispatch to the main thread yourself when the caller is not on it, which is why the interface documents it and both modules check |
| `onlinePlayerNames`, `findOnlinePlayer` | tab completion and name-or-UUID lookups; return what the server can actually see |
| `requestRefreshAll`, `requestRefreshPlayer` | apply a new snapshot to permissions the platform already holds |
| `reload`, `statusSummary` | `/stonyperms reload` and `/stonyperms status` |
| `defaultContexts` | the contexts a check is evaluated with when the caller supplies none, for example `server` |
| `collectKnownPermissions`, `collectExtraContexts` | autocomplete in the web editor and the tree viewer, which know nothing about the platform otherwise |
| `sendUrlMessage` | a clickable link where the platform has chat components; the default implementation prints the URL |

The interface holds no lifecycle. `paper` keeps one long-lived implementation as a private inner
class of its plugin and rebuilds the handler on reload; `fabric` builds a short-lived record per
invocation from the command source. Both are correct, because the interface neither requires a
singleton nor forbids one: it is a set of questions about a sender, asked while a command runs.

## Register the command and its permissions

The command is one literal, `/stonyperms`, with two permission nodes, and the platform registers
both in its own idiom. `paper` declares the command and the permissions in `plugin.yml` and
points the executor at itself in `onEnable`:

```yaml
commands:
  stonyperms:
    description: StonyPerms Java administration
    usage: /stonyperms <status|info|refresh|check|search|reload|user|group|track|log|editor|applyedits <code|file <name>>|tree|verbose>
permissions:
  stonyperms.admin:
    default: op
  stonyperms.write:
    default: op
```

```java
if (getCommand("stonyperms") != null) {
    getCommand("stonyperms").setExecutor(this);
    getCommand("stonyperms").setTabCompleter(this);
}
```

`fabric` builds a Brigadier tree and gates each subtree, then wraps the source:

```java
CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
    dispatcher.register(buildCommandTree("stonyperms"));
    if (FabricConfig.peekIsStandalone(FabricLoader.getInstance().getConfigDir())) {
        dispatcher.register(buildCommandTree("sp"));
    }
});
```

Both end at the same place — `handler.execute(sender, label, args)` and
`handler.tabComplete(sender, args)` — because the routes, their arguments and their help text
are `core`'s. The nodes are `stonyperms.admin` for anything that reads or reloads, and
`stonyperms.write` for anything that mutates; `stonyperms.*` is honoured by both modules.

Two things are worth copying from the examples rather than inventing:

- **An alias is a compatibility claim.** Game-server adapters (Paper, Fabric, NeoForge,
  Pumpkin) register `/stonyperms` and `/sp` in both standalone and bridge modes, while proxies
  register only proxy-specific commands (`/spg` / `/stonypermsgate` on Gate, `/spv` /
  `/stonypermsvelocity` on Velocity), matching LuckPerms so proxy and backend commands never
  collide. If your platform is a proxy, never claim `/sp` or `/stonyperms`.
- **A platform's permission check is not the only gate.** `core` re-checks
  `hasWritePermission` on the mutating routes and refuses them outright when `write.enabled` is
  false, so a platform that is too generous in its own tree still cannot mutate through the
  command. Do not move that logic into the module.

## Name the artefact

`scripts/collect-release-assets.sh` is the release contract, and it is enforced on every pull
request, not at tag time:

- it reads the module list from `./gradlew -q projects`, so registering the module is enough;
- every module must have produced **exactly one** jar matching
  `<module>/build/libs/*-<version>.jar` after `./gradlew build`;
- it renames that jar to `stonyperms-java-<module>-<version>.jar` and writes `SHA256SUMS`;
- a module with no jar, or with two, fails the collection, and so does a `SNAPSHOT`.

So the version in the name has to come from `project.version`, which the root build already
sets for every subproject, and the module has to leave exactly one archive behind. `paper`
shades and therefore names both its artefacts the same and disables the plain jar:

```kotlin
base { archivesName.set("stonyperms-java-paper") }

tasks.shadowJar {
    archiveClassifier.set("")
}
tasks.jar { enabled = false }
```

```kotlin
base { archivesName.set("stonyperms-java-fabric") }
```

A plain `java-library` module such as `core` needs no `archivesName` at all: `core-0.4.0.jar`
already ends in `-0.4.0.jar`, and the `-sources.jar` beside it does not match the glob. What
matters is that the name ends with `-<version>.jar`, that there is one of them, and that the
version is `project.version` rather than a constant.

## Keep `core` platform-free

`core` compiles with no server on its classpath, and that is a property worth checking rather
than assuming:

```bash
grep -rn 'org.bukkit\|io.papermc\|net.minecraft\|net.fabricmc\|net.neoforged\|com.velocitypowered' core/src/main
```

That prints nothing today, and a pull request that makes it print something is asking for a
change in the wrong module. The shape of the answer is almost always the same: the concept
belongs on `CommandPlatform`, or behind a callback the platform supplies, and `core` keeps only
the interface. `Optional<OnlinePlayerRef>` exists for this reason — `core` cannot import a
`Player`, so the platform hands over a UUID, a name and a context map.

## What is anticipated

Two more modules are expected, and neither exists yet:

- **NeoForge.** Closest to `fabric` in shape: its own build plugin and repositories, a mod
  metadata file instead of `fabric.mod.json`, and Brigadier command registration. The
  `CommandPlatform` work is nearly the same, and the contexts are the same dimension
  identifiers, so it should be the easier of the two.
- **A proxy, Velocity most likely.** This one has a real caveat: **there is no `world` on a
  proxy.** A proxy has no levels, players are on backends, and `defaultContexts()` therefore
  cannot supply a world value. Do not invent one to make the map look uniform: a fabricated
  `world` makes every `world`-conditioned node match or fail for every player at once, which is
  worse than the key being absent, since an absent key is exactly what the engine's context
  matching is written to handle. Supply `server` and whatever else the proxy genuinely knows,
  and leave `world` out. `findOnlinePlayer` similarly sees only the proxy's own view of who is
  connected, and command names compete with Gate's, as `/sp` already shows.

When either lands, this document is what it is written against, the same way `paper` and
`fabric` were.
