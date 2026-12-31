package dev.stonyperms.fabric;

import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.Contexts;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.RefreshGate;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsBackend;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import dev.stonyperms.core.cmd.CommandHandler;
import com.mojang.authlib.GameProfile;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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

/** Owns the HTTP client, SSE stream, API, snapshot cache, and refresh scheduler for one server. */
public final class FabricRuntime implements AutoCloseable {

    public static final String LOADER_FABRIC = "Fabric";
    public static final String LOADER_QUILT = "Quilt";
    static final String QUILT_LOADER_MOD_ID = "quilt_loader";

    private final FabricConfig config;
    private final Logger logger;
    private final String loaderName;
    private final StonyPermsBackend backend;
    private final LocalStonyPermsBackend localBackend;
    private final SnapshotCache cache;
    private final PermissionResolver resolver;
    private final PermissionService service;
    private final DefaultStonyPermsAPI api;
    private final ExecutorService io;
    private final ExecutorService checks;
    private final ScheduledExecutorService scheduler;
    private final RefreshGate refreshGate = new RefreshGate(256);
    private final Map<UUID, LastSnapshot> lastSnapshots = new ConcurrentHashMap<>();
    private final java.util.Set<String> observedPermissions = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFailureLogAt = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean catalogDirty = new AtomicBoolean(false);
    private volatile String pluginVersion = "dev";
    private volatile MinecraftServer server;
    private volatile StonyPermsEventStream eventStream;
    private volatile String lastError = "";
    private volatile CommandHandler commandHandler;

    public FabricRuntime(FabricConfig config, Logger logger) {
        this(config, logger, LOADER_FABRIC);
    }

    FabricRuntime(FabricConfig config, Logger logger, String loaderName) {
        this(config, logger, loaderName, null);
    }

    FabricRuntime(FabricConfig config, Logger logger, String loaderName, java.nio.file.Path dataDir) {
        this.config = config;
        this.logger = logger;
        this.loaderName = loaderName == null || loaderName.isBlank() ? LOADER_FABRIC : loaderName;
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
        this.resolver = new PermissionResolver();
        this.service = new PermissionService(
                backend, cache, resolver, config.failClosed(), config.useStaleOnError());
        if (this.localBackend != null) {
            LocalStonyPermsBackend capture = this.localBackend;
            this.service.setVerboseObserver((uuid, perm, dec) ->
                    capture.recordResolvedCheck(uuid, perm, dec.value().name().toLowerCase(Locale.ROOT), dec.source()));
        }
        this.io = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-java-http");
            thread.setDaemon(true);
            return thread;
        });
        this.checks = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-java-check");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-java-refresh");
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

    /** Identifies Quilt Loader through its public Fabric compatibility layer, otherwise Fabric. */
    static String detectLoaderName(FabricLoader loader) {
        if (loader == null) {
            return LOADER_FABRIC;
        }
        return loader.isModLoaded(QUILT_LOADER_MOD_ID) ? LOADER_QUILT : LOADER_FABRIC;
    }

    public String loaderName() {
        return loaderName;
    }

    public StonyPermsAPI api() {
        return api;
    }

    public MinecraftServer server() {
        return server;
    }

    public Optional<Snapshot> snapshot(ServerPlayer player) {
        if (player == null) {
            return Optional.empty();
        }
        Map<String, String> ctx = contexts(player);
        SnapshotCache.Lookup lookup = lookupWithContextFallback(player.getUUID(), ctx, player);
        if (!lookup.present() || (lookup.state() == SnapshotCache.State.STALE && !config.useStaleOnError())) {
            return Optional.empty();
        }
        return Optional.of(lookup.snapshot());
    }

    CommandHandler commandHandler(MinecraftServer srv) {
        CommandHandler existing = this.commandHandler;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (this.commandHandler == null) {
                this.commandHandler = new CommandHandler(
                        api, new StonyPermsFabricMod.FabricCommandPlatform(srv, this));
            }
            return this.commandHandler;
        }
    }

    /**
     * Returns a cached snapshot for the exact context key, or falls back to the previous
     * cached snapshot for the same player when a context such as {@code gamemode} just changed,
     * while scheduling an async refresh for the new key.
     */
    private SnapshotCache.Lookup lookupWithContextFallback(UUID id, Map<String, String> contexts, ServerPlayer player) {
        SnapshotCache.Lookup lookup = service.lookup(id, contexts);
        boolean lookupUsable = lookup.present()
                && (lookup.state() != SnapshotCache.State.STALE || config.useStaleOnError());
        if (lookupUsable) {
            return lookup;
        }
        long now = System.currentTimeMillis();
        SnapshotCache.Lookup fallback = cache.lookupIgnoringKey(
                id, Contexts.key(contexts), "gamemode", now);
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

    /** Records permission nodes observed from mods for the backend catalog. */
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

    public List<String> knownPermissions() {
        return List.copyOf(new TreeSet<>(observedPermissions));
    }

    private void reportCatalog() {
        MinecraftServer srv = this.server;
        if (!(backend instanceof StonyPermsClient client) || srv == null || closed.get()) {
            return;
        }
        TreeSet<String> permissions = new TreeSet<>(knownPermissions());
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
            serverName = "fabric";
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
        if (player == null || closed.get()) {
            return;
        }
        UUID id = player.getUUID();
        Map<String, String> contexts = contexts(player);
        try {
            if (localBackend != null) {
                localBackend.ensureOnlineUser(id, player.getName().getString(), config.effectiveDefaultActor());
            }
            service.refresh(id, contexts);
            SnapshotCache.Lookup lookup = service.lookup(id, contexts);
            if (lookup.present()) {
                recordSnapshotUpdate(id, lookup.snapshot(), contexts);
            }
            lastError = "";
        } catch (Exception error) {
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
    }

    public void refreshAsync(ServerPlayer player) {
        UUID id = player.getUUID();
        Map<String, String> contexts = contexts(player);
        refreshAsync(id, contexts);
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
                    StonyPermsEvents.USER_UPDATED.invoker().onUserUpdated(id, snapshot, prevRev);
                    resendCommandTree(srv, id);
                });
            } else {
                StonyPermsEvents.USER_UPDATED.invoker().onUserUpdated(id, snapshot, prevRev);
            }
        }
    }

    /**
     * Vanilla builds each player's command tree at join time. When the first snapshot for a
     * session arrives after that, commands gated by permissions are already marked restricted
     * on the client, so they execute but never autocomplete. Resending the tree after the
     * snapshot lands makes the full command set available without a reconnect.
     */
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
                StonyPermsEvents.CHANGE_RECEIVED.invoker().onChangeReceived(event);
                dispatchSseRefresh(srv, event);
            });
        } else {
            StonyPermsEvents.CHANGE_RECEIVED.invoker().onChangeReceived(event);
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
            return resolver.resolve(lookup.snapshot(), permission, ctx);
        }
        return service.resolve(player.getUUID(), ctx, permission);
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

    public Decision resolveOffline(UUID uuid, String permission) {
        Map<String, String> contexts = ensureOfflineContextsAndRefresh(uuid);
        return service.resolve(uuid, contexts, permission);
    }

    public Optional<String> optionOffline(UUID uuid, String key) {
        Map<String, String> contexts = ensureOfflineContextsAndRefresh(uuid);
        return service.option(uuid, contexts, key);
    }

    private Map<String, String> ensureOfflineContextsAndRefresh(UUID uuid) {
        LastSnapshot last = lastSnapshots.get(uuid);
        Map<String, String> contexts = last == null
                ? (config.isStandalone() ? defaultContexts() : Map.of())
                : last.contexts();
        if (config.isStandalone() && localBackend != null && uuid != null) {
            SnapshotCache.Lookup lookup = service.lookup(uuid, contexts);
            if (!lookup.present()) {
                try {
                    service.refresh(uuid, contexts);
                } catch (Exception error) {
                    lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
                }
            }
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
            sb.append("&bVersion:&r &ev").append(pluginVersion).append("&r &8| &bPlatform:&r &f").append(loaderName).append("&r\n");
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
        sb.append("&bVersion:&r &ev").append(pluginVersion).append("&r &8| &bPlatform:&r &f").append(loaderName).append("&r\n");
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

    public FabricConfig config() {
        return config;
    }

    public Map<String, String> contexts(ServerPlayer player) {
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
        String gameMode = player.gameMode() != null ? player.gameMode().getName() : null;
        return buildContexts(config.serverName(), world, dimensionType, gameMode);
    }

    static Map<String, String> buildContexts(
            String serverName, String world, String dimensionType, String gameMode) {
        Map<String, String> contexts = new LinkedHashMap<>(FabricContext.of(serverName, world));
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
