package dev.stonyperms.neoforge;

import com.mojang.authlib.GameProfile;
import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.Contexts;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.RefreshGate;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsBackend;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import dev.stonyperms.core.cmd.CommandHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Owns the HTTP client, SSE stream, API, snapshot cache, and refresh scheduler for one NeoForge server. */
public final class NeoForgeRuntime implements AutoCloseable {

    private final NeoForgeConfig config;
    private final Logger logger;
    private final StonyPermsBackend backend;
    private final LocalStonyPermsBackend localBackend;
    private final SnapshotCache cache;
    private final PermissionService service;
    private final DefaultStonyPermsAPI api;
    private final ExecutorService io;
    private final ExecutorService checks;
    private final ScheduledExecutorService scheduler;
    private final RefreshGate refreshGate = new RefreshGate(256);
    private final Map<UUID, LastSnapshot> lastSnapshots = new ConcurrentHashMap<>();
    private final Set<String> observedPermissions = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFailureLogAt = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean catalogDirty = new AtomicBoolean(false);
    private volatile String pluginVersion = "dev";
    private volatile MinecraftServer server;
    private volatile StonyPermsEventStream eventStream;
    private volatile String lastError = "";
    private volatile CommandHandler commandHandler;

    public NeoForgeRuntime(NeoForgeConfig config, Logger logger) {
        this(config, logger, null);
    }

    public NeoForgeRuntime(NeoForgeConfig config, Logger logger, java.nio.file.Path dataDir) {
        this.config = config;
        this.logger = logger;
        if (config.isStandalone()) {
            try {
                this.localBackend = LocalStonyPermsBackend.create(config.standalone(), this::handleSseEvent);
            } catch (IOException error) {
                throw new IllegalStateException(
                        "Failed to initialize standalone StonyPerms storage: " + error.getMessage(), error);
            }
            this.backend = this.localBackend;
        } else {
            this.localBackend = null;
            this.backend = new StonyPermsClient(
                    config.apiUrl(),
                    config.readTokens(),
                    config.writeTokens(),
                    Duration.ofMillis(config.connectTimeoutMs()),
                    Duration.ofMillis(config.requestTimeoutMs()),
                    dataDir);
        }
        this.cache = new SnapshotCache(config.staleGraceSeconds() * 1000L);
        this.service = new PermissionService(
                backend, cache, new PermissionResolver(), config.failClosed(), config.useStaleOnError());
        if (this.localBackend != null) {
            LocalStonyPermsBackend capture = this.localBackend;
            this.service.setVerboseObserver((uuid, perm, dec) ->
                    capture.recordResolvedCheck(uuid, perm, dec.value().name().toLowerCase(Locale.ROOT), dec.source()));
        }
        this.io = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-neoforge-http");
            thread.setDaemon(true);
            return thread;
        });
        this.checks = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-neoforge-check");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-neoforge-refresh");
            thread.setDaemon(true);
            return thread;
        });
        this.api = new DefaultStonyPermsAPI(
                service,
                backend,
                io,
                config.writeEnabled(),
                config.effectiveDefaultActor(),
                this::refreshByUuid,
                this::refreshServerAll);
    }

    public StonyPermsAPI api() {
        return api;
    }

    CommandHandler commandHandler(MinecraftServer srv) {
        CommandHandler existing = this.commandHandler;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (this.commandHandler == null) {
                this.commandHandler = new CommandHandler(
                        api, new StonyPermsNeoForgeMod.NeoForgeCommandPlatform(srv, this));
            }
            return this.commandHandler;
        }
    }

    public MinecraftServer server() {
        return server;
    }

    public Optional<Snapshot> snapshot(ServerPlayer player) {
        if (player == null) {
            return Optional.empty();
        }
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), contexts(player), player);
        if (!lookup.present() || (lookup.state() == SnapshotCache.State.STALE && !config.useStaleOnError())) {
            return Optional.empty();
        }
        return Optional.of(lookup.snapshot());
    }

    private SnapshotCache.Lookup lookupWithContextFallback(UUID id, Map<String, String> contexts, ServerPlayer player) {
        SnapshotCache.Lookup lookup = service.lookup(id, contexts);
        boolean lookupUsable = lookup.present()
                && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError());
        if (lookupUsable) {
            return lookup;
        }
        long now = System.currentTimeMillis();
        SnapshotCache.Lookup fallback = cache.lookupIgnoringKey(id, Contexts.key(contexts), "gamemode", now);
        boolean fallbackUsable = fallback.present()
                && (fallback.state() != SnapshotCache.State.STALE || config.useStaleOnError());
        if (!fallbackUsable) {
            fallback = cache.lookupMostRecent(id, now);
            fallbackUsable = fallback.present()
                    && (fallback.state() != SnapshotCache.State.STALE || config.useStaleOnError());
        }
        if (!fallbackUsable) {
            return lookup;
        }
        if (player != null) {
            refreshAsync(player);
        }
        return fallback;
    }

    public void start(MinecraftServer server) {
        this.server = server;
        if (!config.isStandalone() && config.sseEnabled()) {
            StonyPermsEventStream stream = new StonyPermsEventStream(
                    config.apiUrl(),
                    config.readTokens(),
                    Duration.ofMillis(config.connectTimeoutMs()),
                    config.sseReconnectMinMs(),
                    config.sseReconnectMaxMs(),
                    this::handleSseEvent);
            stream.setOnHandshake(handshake -> cache.noteHubHandshake(handshake.generation(), handshake.revision()));
            stream.setOnConnect(() -> {
                MinecraftServer srv = this.server;
                if (srv != null && !closed.get()) {
                    srv.execute(() -> {
                        if (!closed.get()) {
                            reportCatalog();
                            refreshAll(srv);
                        }
                    });
                }
            });
            this.eventStream = stream;
            stream.start();
        }
        scheduler.scheduleAtFixedRate(
                () -> {
                    if (server != null && !closed.get()) {
                        server.execute(() -> refreshAll(server));
                    }
                },
                0,
                config.refreshSeconds(),
                TimeUnit.SECONDS);
        if (!config.isStandalone()) {
            scheduler.scheduleWithFixedDelay(
                    () -> {
                        MinecraftServer srv = this.server;
                        if (srv != null && !closed.get()) {
                            srv.execute(this::reportCatalog);
                        }
                    },
                    5,
                    300,
                    TimeUnit.SECONDS);
            scheduler.scheduleWithFixedDelay(
                    () -> {
                        MinecraftServer srv = this.server;
                        if (srv != null && !closed.get() && catalogDirty.compareAndSet(true, false)) {
                            srv.execute(this::reportCatalog);
                        }
                    },
                    30,
                    30,
                    TimeUnit.SECONDS);
        }
    }

    /** Sets the mod version displayed in /sp info and /sp status. */
    public void setPluginVersion(String version) {
        if (version != null && !version.isBlank()) {
            this.pluginVersion = version.trim();
        }
    }

    /** Records permission nodes observed or registered by NeoForge mods for the backend catalog. */
    public void recordObservedPermission(String permission) {
        if (permission == null) {
            return;
        }
        String clean = permission.trim();
        if (clean.isEmpty() || clean.length() > 256 || observedPermissions.size() >= 20000) {
            return;
        }
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return;
            }
        }
        if (observedPermissions.add(clean)) {
            catalogDirty.set(true);
        }
    }

    public void recordObservedPermissions(Collection<String> permissions) {
        if (permissions == null) {
            return;
        }
        for (String perm : permissions) {
            recordObservedPermission(perm);
        }
    }

    public List<String> knownPermissions() {
        return List.copyOf(new TreeSet<>(observedPermissions));
    }

    private void reportCatalog() {
        MinecraftServer srv = this.server;
        if (!(backend instanceof StonyPermsClient client) || srv == null || closed.get()) {
            return;
        }
        TreeSet<String> permissions = new TreeSet<>(observedPermissions);
        TreeSet<String> worldSet = new TreeSet<>();
        TreeSet<String> dimensionSet = new TreeSet<>();
        for (var level : srv.getAllLevels()) {
            worldSet.add(level.dimension().identifier().toString());
            dimensionSet.add(level.dimension().identifier().getPath());
        }
        List<String> worlds = List.copyOf(worldSet);
        List<String> dimensions = List.copyOf(dimensionSet);
        Map<String, List<String>> contexts = new LinkedHashMap<>();
        String serverName = config.serverName();
        if (serverName != null && !serverName.isBlank()) {
            contexts.put("server", List.of(serverName));
        } else {
            serverName = "neoforge";
        }
        contexts.put("world", worlds);
        contexts.put("dimension-type", dimensions);
        contexts.put("gamemode", List.of("survival", "creative", "adventure", "spectator"));
        String catalogServer = serverName;
        io.submit(() -> {
            try {
                client.reportCatalog(catalogServer, permissions, contexts);
            } catch (Exception error) {
                catalogDirty.set(true);
                if (config.debug()) {
                    logger.debug("Backend catalog push failed: {}", error.getMessage());
                }
            }
        });
    }

    public boolean shouldBypassForOp(boolean isOp) {
        return isOp && !config.applyToOps();
    }

    public boolean isOpBypassed(MinecraftServer srv, ServerPlayer player) {
        if (config.applyToOps() || srv == null || player == null) {
            return false;
        }
        return isOpBypassed(srv, player.getGameProfile());
    }

    public boolean isOpBypassed(MinecraftServer srv, GameProfile profile) {
        if (config.applyToOps() || srv == null || profile == null) {
            return false;
        }
        return srv.getPlayerList().isOp(new NameAndId(profile));
    }

    public void refreshAll(MinecraftServer server) {
        if (server == null || closed.get()) {
            return;
        }
        cache.evictExpired(System.currentTimeMillis());
        pruneOfflineLastSnapshots(server);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            refreshAsync(player);
        }
    }

    private void pruneOfflineLastSnapshots(MinecraftServer server) {
        if (lastSnapshots.size() <= 1024) {
            return;
        }
        lastSnapshots.entrySet().removeIf(entry ->
                server.getPlayerList().getPlayer(entry.getKey()) == null
                        && !service.lookup(entry.getKey(), entry.getValue().contexts()).present());
    }

    public void refreshByUuid(UUID uuid) {
        MinecraftServer srv = this.server;
        if (uuid == null || srv == null || closed.get()) {
            return;
        }
        srv.execute(() -> {
            if (closed.get()) {
                return;
            }
            ServerPlayer player = srv.getPlayerList().getPlayer(uuid);
            if (player != null) {
                refreshAsync(player);
            }
        });
    }

    public void refreshServerAll() {
        MinecraftServer srv = this.server;
        if (srv == null || closed.get()) {
            return;
        }
        srv.execute(() -> refreshAll(srv));
    }

    /** Reloads local storage or clears cached snapshots and pulls fresh hub data. */
    public boolean reloadData(String actor) {
        if (closed.get()) {
            return false;
        }
        if (localBackend != null) {
            try {
                localBackend.manager().reload(actor);
            } catch (IOException error) {
                logger.error("Failed to reload StonyPerms data", error);
                return false;
            }
        }
        service.cache().clear();
        refreshServerAll();
        return true;
    }

    public void ensureAndRefreshSync(ServerPlayer player) {
        ensureAndRefreshSync(player, contexts(player));
    }

    public void ensureAndRefreshSync(ServerPlayer player, Map<String, String> contexts) {
        if (player == null || closed.get()) {
            return;
        }
        UUID id = player.getUUID();
        Map<String, String> effectiveContexts = contexts != null ? contexts : defaultContexts();
        try {
            if (localBackend != null) {
                localBackend.ensureOnlineUser(id, player.getName().getString(), config.effectiveDefaultActor());
            }
            service.refresh(id, effectiveContexts);
            SnapshotCache.Lookup lookup = service.lookup(id, effectiveContexts);
            if (lookup.present()) {
                recordSnapshotUpdate(id, lookup.snapshot(), effectiveContexts);
            }
            lastError = "";
        } catch (Exception error) {
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
    }

    public void refreshAsync(ServerPlayer player) {
        if (player == null) {
            return;
        }
        refreshAsync(player.getUUID(), contexts(player));
    }

    void refreshAsync(UUID id, Map<String, String> contexts) {
        String key = id + "|" + Contexts.key(contexts);
        if (!refreshGate.tryBegin(key)) {
            return;
        }
        try {
            io.submit(() -> {
                boolean retryNeeded = false;
                try {
                    service.refresh(id, contexts);
                    SnapshotCache.Lookup lookup = service.lookup(id, contexts);
                    if (lookup.present()) {
                        recordSnapshotUpdate(id, lookup.snapshot(), contexts);
                    }
                    lastError = "";
                } catch (Exception error) {
                    lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
                    noteFailure();
                } finally {
                    retryNeeded = refreshGate.endAndShouldRetry(key);
                }
                if (retryNeeded && !closed.get()) {
                    refreshAsync(id, contexts);
                }
            });
        } catch (RuntimeException error) {
            refreshGate.end(key);
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
    }

    void recordSnapshotUpdate(UUID id, Snapshot snapshot, Map<String, String> contexts) {
        LastSnapshot previous = lastSnapshots.put(id, new LastSnapshot(snapshot, contexts));
        if (previous == null
                || previous.snapshot().revision() != snapshot.revision()
                || !previous.snapshot().equals(snapshot)) {
            long prevRev = previous == null ? -1L : previous.snapshot().revision();
            api.notifyUserUpdated(id, snapshot);
            MinecraftServer srv = this.server;
            if (srv != null && !closed.get()) {
                srv.execute(() -> {
                    NeoForgeEvents.postUserUpdated(id, snapshot, prevRev);
                    ServerPlayer online = srv.getPlayerList().getPlayer(id);
                    if (online != null) {
                        NeoForgeDisplayManager.apply(srv, online, snapshot, this);
                    }
                    resendCommandTree(srv, id);
                });
            } else {
                NeoForgeEvents.postUserUpdated(id, snapshot, prevRev);
            }
        }
    }

    private void resendCommandTree(MinecraftServer srv, UUID id) {
        if (srv == null || id == null || closed.get() || srv.isStopped()) {
            return;
        }
        ServerPlayer player = srv.getPlayerList().getPlayer(id);
        if (player == null) {
            return;
        }
        try {
            srv.getCommands().sendCommands(player);
            logger.debug("Resent command tree to {} after snapshot refresh", player.getScoreboardName());
        } catch (RuntimeException error) {
            logger.warn("Failed to resend command tree to {}: {}", player.getScoreboardName(), error.getMessage());
        }
    }

    void handleSseEvent(ChangeEvent event) {
        if (event == null || closed.get()) {
            return;
        }
        api.notifyChangeEvent(event);
        MinecraftServer srv = this.server;
        if (srv != null) {
            srv.execute(() -> {
                if (closed.get()) {
                    return;
                }
                NeoForgeEvents.postChangeReceived(event);
                dispatchSseRefresh(srv, event);
            });
        } else {
            NeoForgeEvents.postChangeReceived(event);
        }
    }

    private void dispatchSseRefresh(MinecraftServer srv, ChangeEvent event) {
        String type = event.type();
        if ("user_updated".equals(type) || "user_deleted".equals(type)) {
            ServerPlayer target = null;
            if (!event.uuid().isEmpty()) {
                try {
                    target = srv.getPlayerList().getPlayer(UUID.fromString(event.uuid()));
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (target == null && !event.username().isEmpty()) {
                target = srv.getPlayerList().getPlayerByName(event.username());
            }
            if (target != null) {
                if ("user_deleted".equals(type)) {
                    cache.invalidate(target.getUUID());
                }
                refreshAsync(target);
            }
        } else if ("group_updated".equals(type)
                || "group_deleted".equals(type)
                || "reload".equals(type)
                || "expiry_cleanup".equals(type)) {
            refreshAll(srv);
        }
    }

    public Decision resolve(ServerPlayer player, String permission) {
        Map<String, String> ctx = contexts(player);
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), ctx, player);
        if (lookup.present() && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError())) {
            return new PermissionResolver().resolve(lookup.snapshot(), permission, ctx);
        }
        return service.resolve(player.getUUID(), ctx, permission);
    }

    public Decision resolve(ServerPlayer player, String permission, Map<String, String> extraContexts) {
        Map<String, String> base = contexts(player);
        Map<String, String> merged = mergeContexts(base, extraContexts);
        if (config.isStandalone() && localBackend != null && !extraContexts.isEmpty()) {
            ensureStandaloneCached(player.getUUID(), merged);
            return service.resolve(player.getUUID(), merged, permission);
        }
        if (!extraContexts.isEmpty() && !service.lookup(player.getUUID(), merged).present()) {
            return resolve(player, permission);
        }
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), merged, player);
        if (lookup.present() && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError())) {
            return new PermissionResolver().resolve(lookup.snapshot(), permission, merged);
        }
        return service.resolve(player.getUUID(), merged, permission);
    }

    public Optional<String> option(ServerPlayer player, String key) {
        Map<String, String> ctx = contexts(player);
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), ctx, player);
        if (lookup.present() && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError())) {
            Snapshot snapshot = lookup.snapshot();
            String value = switch (key == null ? "" : key) {
                case "prefix" -> snapshot.user().prefix();
                case "suffix" -> snapshot.user().suffix();
                default -> key == null ? null : snapshot.user().meta().get(key);
            };
            return value == null || value.isEmpty() ? Optional.empty() : Optional.of(value);
        }
        return service.option(player.getUUID(), ctx, key);
    }

    public Optional<String> option(ServerPlayer player, String key, Map<String, String> extraContexts) {
        Map<String, String> base = contexts(player);
        Map<String, String> merged = mergeContexts(base, extraContexts);
        if (config.isStandalone() && localBackend != null && !extraContexts.isEmpty()) {
            ensureStandaloneCached(player.getUUID(), merged);
            return service.option(player.getUUID(), merged, key);
        }
        if (!extraContexts.isEmpty() && !service.lookup(player.getUUID(), merged).present()) {
            return option(player, key);
        }
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), merged, player);
        if (lookup.present() && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError())) {
            Snapshot snapshot = lookup.snapshot();
            String value = switch (key == null ? "" : key) {
                case "prefix" -> snapshot.user().prefix();
                case "suffix" -> snapshot.user().suffix();
                default -> key == null ? null : snapshot.user().meta().get(key);
            };
            return value == null || value.isEmpty() ? Optional.empty() : Optional.of(value);
        }
        return service.option(player.getUUID(), merged, key);
    }

    public Decision resolveOffline(UUID uuid, String permission) {
        return resolveOffline(uuid, permission, Map.of());
    }

    public Decision resolveOffline(UUID uuid, String permission, Map<String, String> extraContexts) {
        Map<String, String> contexts = ensureOfflineContextsAndRefresh(uuid, extraContexts);
        return service.resolve(uuid, contexts, permission);
    }

    public Optional<String> optionOffline(UUID uuid, String key) {
        return optionOffline(uuid, key, Map.of());
    }

    public Optional<String> optionOffline(UUID uuid, String key, Map<String, String> extraContexts) {
        Map<String, String> contexts = ensureOfflineContextsAndRefresh(uuid, extraContexts);
        return service.option(uuid, contexts, key);
    }

    private static Map<String, String> mergeContexts(Map<String, String> base, Map<String, String> extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        Map<String, String> merged = new LinkedHashMap<>(base);
        merged.putAll(extra);
        return merged;
    }

    private void ensureStandaloneCached(UUID uuid, Map<String, String> contexts) {
        if (!config.isStandalone() || localBackend == null || uuid == null) {
            return;
        }
        SnapshotCache.Lookup lookup = service.lookup(uuid, contexts);
        if (!lookup.present()) {
            try {
                service.refresh(uuid, contexts);
            } catch (Exception error) {
                lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            }
        }
    }

    private Map<String, String> ensureOfflineContextsAndRefresh(UUID uuid, Map<String, String> extraContexts) {
        LastSnapshot last = lastSnapshots.get(uuid);
        Map<String, String> base = last == null
                ? (config.isStandalone() ? defaultContexts() : Map.of())
                : last.contexts();
        Map<String, String> contexts = mergeContexts(base, extraContexts);
        ensureStandaloneCached(uuid, contexts);
        if (!config.isStandalone()
                && extraContexts != null && !extraContexts.isEmpty()
                && !service.lookup(uuid, contexts).present()) {
            return base;
        }
        return contexts;
    }

    public CompletableFuture<CheckResult> authoritativeCheck(ServerPlayer player, String permission) {
        Map<String, String> contexts = contexts(player);
        UUID id = player.getUUID();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return service.authoritativeCheck(id, permission, contexts);
            } catch (Exception error) {
                throw new java.util.concurrent.CompletionException(error);
            }
        }, checks);
    }

    public String status() {
        if (config.isStandalone() && localBackend != null) {
            var mgr = localBackend.manager();
            StringBuilder sb = new StringBuilder();
            sb.append(dev.stonyperms.core.cmd.CommandPlatform.header("StonyPerms System Info")).append('\n');
            sb.append("&bVersion:&r &ev").append(pluginVersion).append("&r &8| &bPlatform:&r &fNeoForge&r\n");
            sb.append("&bMode:&r &estandalone&r &8| &bStorage:&r &f").append(mgr.storage().describeTarget()).append("&r\n");
            sb.append("&bRevision:&r &e#").append(mgr.revision())
                    .append("&r &8(&e").append(mgr.usersCount()).append("&7 users, &e")
                    .append(mgr.groupsCount()).append("&7 groups, &e")
                    .append(mgr.tracksCount()).append("&7 tracks&8)&r\n");
            sb.append("&bObserved Perms:&r &e").append(observedPermissions.size())
                    .append("&r &8| &bServer:&r &f")
                    .append(config.serverName().isEmpty() ? "(none)" : config.serverName()).append("&r\n");
            sb.append("&bCache:&r &e").append(cache.size()).append("&7 snapshot(s)&r &8| &bFail-Closed:&r ")
                    .append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(config.failClosed())).append('\n');
            sb.append("&bApply to Ops:&r ").append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(config.applyToOps()))
                    .append(" &8| &bWrite:&r ").append(api.isWriteEnabled() ? "&aenabled&r" : "&cdisabled&r");
            if (!lastError.isEmpty()) {
                sb.append("\n&cLast Error:&r &f").append(lastError).append("&r");
            }
            sb.append('\n').append(dev.stonyperms.core.cmd.CommandPlatform.separator());
            return sb.toString();
        }
        String sseState;
        StonyPermsEventStream stream = eventStream;
        if (!config.sseEnabled() || stream == null) {
            sseState = "&7disabled&r";
        } else if (stream.connected()) {
            sseState = "&aconnected&r";
        } else if (!stream.lastError().isEmpty()) {
            sseState = "&cdisconnected (" + stream.lastError() + ")&r";
        } else {
            sseState = "&econnecting&r";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(dev.stonyperms.core.cmd.CommandPlatform.header("StonyPerms System Info")).append('\n');
        sb.append("&bVersion:&r &ev").append(pluginVersion).append("&r &8| &bPlatform:&r &fNeoForge&r\n");
        sb.append("&bMode:&r &ebridge&r &8| &bAPI:&r &f").append(config.apiUrl()).append("&r\n");
        sb.append("&bObserved Perms:&r &e").append(observedPermissions.size())
                .append("&r &8| &bServer:&r &f")
                .append(config.serverName().isEmpty() ? "(none)" : config.serverName()).append("&r\n");
        sb.append("&bCache:&r &e").append(cache.size()).append("&7 snapshot(s)&r &8| &bFail-Closed:&r ")
                .append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(config.failClosed()))
                .append(" &8| &bStale Grace:&r &e").append(config.staleGraceSeconds()).append("s&r\n");
        sb.append("&bWrite:&r ").append(api.isWriteEnabled() ? "&aenabled&r" : "&cdisabled&r")
                .append(" &8| &bSSE:&r ").append(sseState);
        if (!lastError.isEmpty()) {
            sb.append("\n&cLast Error:&r &f").append(lastError).append("&r");
        }
        sb.append('\n').append(dev.stonyperms.core.cmd.CommandPlatform.separator());
        return sb.toString();
    }

    public LocalStonyPermsBackend localBackend() {
        return localBackend;
    }

    public NeoForgeConfig config() {
        return config;
    }

    public Map<String, String> contexts(ServerPlayer player) {
        return contexts(player, null);
    }

    public Map<String, String> contexts(ServerPlayer player, String gameModeOverride) {
        if (player == null) {
            return defaultContexts();
        }
        String world = null;
        String dimensionType = null;
        var level = player.level();
        if (level != null && level.dimension() != null && level.dimension().identifier() != null) {
            world = level.dimension().identifier().toString();
            dimensionType = level.dimension().identifier().getPath();
        }
        String gameMode = gameModeOverride != null
                ? gameModeOverride
                : (player.gameMode() != null ? player.gameMode().getName() : null);
        return buildContexts(config.serverName(), world, dimensionType, gameMode);
    }

    static Map<String, String> buildContexts(
            String serverName, String world, String dimensionType, String gameMode) {
        Map<String, String> contexts = new LinkedHashMap<>(NeoForgeContext.of(serverName, world));
        if (dimensionType != null && !dimensionType.isBlank()) {
            contexts.put("dimension-type", dimensionType);
        }
        if (gameMode != null && !gameMode.isBlank()) {
            contexts.put("gamemode", gameMode.toLowerCase(Locale.ROOT));
        }
        return contexts;
    }

    public Map<String, String> defaultContexts() {
        return config.serverName().isEmpty() ? Map.of() : Map.of("server", config.serverName());
    }

    private void noteFailure() {
        long now = System.currentTimeMillis();
        long previous = lastFailureLogAt.get();
        if (config.debug() || now - previous > 300_000) {
            lastFailureLogAt.set(now);
            logger.warn("StonyPerms API refresh failed: {}", lastError);
        }
    }

    @Override
    public void close() {
        closed.set(true);
        StonyPermsEventStream stream = eventStream;
        eventStream = null;
        if (stream != null) {
            stream.close();
        }
        scheduler.shutdownNow();
        io.shutdownNow();
        checks.shutdownNow();
        try {
            backend.close();
        } catch (Exception ignored) {
        }
    }

    private record LastSnapshot(Snapshot snapshot, Map<String, String> contexts) {
    }
}
