package dev.stonyperms.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsBackend;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.cmd.CommandHandler;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import dev.stonyperms.core.local.VerboseCallerTracer;
import dev.stonyperms.core.server.StonyPermsHttpServer;
import dev.stonyperms.core.server.WebAssetProvider;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * StonyPerms Velocity proxy plugin.
 *
 * <p>In {@code standalone} mode (default), Velocity runs the full StonyPerms engine,
 * storage (JSON, SQLite, MySQL, MariaDB, PostgreSQL), and optionally hosts the full
 * Gate-compatible HTTP/SSE API and embedded StonyPermsWeb UI so Paper, Fabric, and
 * Pumpkin backends can bridge directly to Velocity without Gate.
 *
 * <p>In {@code bridge} mode, Velocity connects as an HTTP + SSE client to an upstream
 * Gate or Velocity hub.
 */
@Plugin(
        id = "stonyperms",
        name = "StonyPerms",
        version = BuildConstants.VERSION,
        description = "StonyPerms permissions engine, Gate-compatible HTTP/SSE hub, and embedded StonyPermsWeb UI for Velocity.",
        url = "https://github.com/andreisugu/stonyperms-java",
        authors = {"andreisugu"}
)
public final class StonyPermsVelocityPlugin {

    /**
     * Primary command and alias registered on Velocity. Velocity intentionally claims only
     * {@code /spv} and {@code /stonypermsvelocity} (matching LuckPerms' proxy alias separation)
     * so {@code /sp} and {@code /stonyperms} always pass through to backend game servers.
     */
    static final String VELOCITY_PRIMARY_COMMAND = "spv";
    static final String[] VELOCITY_COMMAND_ALIASES = {"stonypermsvelocity"};

    private static final List<String> CONFLICTING_PLUGIN_IDS = List.of(
            "luckperms", "bungeeperms", "ultrapermissions", "powerfulperms");

    private static volatile StonyPermsAPI activeApi;

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private final PermissionResolver resolver = new PermissionResolver();
    private final Set<String> observedPermissions = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String> activeServerNames = new ConcurrentHashMap<>();
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    private ExecutorService io;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> refreshTask;
    private volatile VelocityConfig config;
    private volatile StonyPermsBackend backend;
    private volatile LocalStonyPermsBackend localBackend;
    private volatile PermissionService service;
    private volatile DefaultStonyPermsAPI api;
    private volatile StonyPermsEventStream eventStream;
    private volatile StonyPermsHttpServer httpServer;
    private volatile CommandHandler commandHandler;
    private volatile String lastError = "";

    @Inject
    public StonyPermsVelocityPlugin(
            ProxyServer proxy,
            Logger logger,
            @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    public static Optional<StonyPermsAPI> getApi() {
        return Optional.ofNullable(activeApi);
    }

    public Optional<StonyPermsHttpServer> httpServer() {
        return Optional.ofNullable(httpServer);
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        VerboseCallerTracer.registerPlatformOriginResolver(clazz -> {
            ClassLoader cl = clazz.getClassLoader();
            if (cl == null) {
                return null;
            }
            for (var container : proxy.getPluginManager().getPlugins()) {
                var instance = container.getInstance().orElse(null);
                if (instance != null && instance.getClass().getClassLoader() == cl) {
                    return container.getDescription().getId();
                }
            }
            return null;
        });
        this.io = Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "stonyperms-velocity-io");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "stonyperms-velocity-sched");
            t.setDaemon(true);
            return t;
        });

        if (!reloadPlugin()) {
            logger.error("StonyPerms Velocity failed to initialize; check config.toml");
            return;
        }

        CommandMeta meta = proxy.getCommandManager()
                .metaBuilder(VELOCITY_PRIMARY_COMMAND)
                .aliases(VELOCITY_COMMAND_ALIASES)
                .plugin(this)
                .build();
        proxy.getCommandManager().register(meta, new VelocityCommand(() -> this.commandHandler));

        var pluginManager = proxy.getPluginManager();
        if (pluginManager != null) {
            List<String> conflicts = detectConflictingPlugins(pluginManager::isLoaded);
            if (!conflicts.isEmpty()) {
                logger.warn("Detected other permissions plugin(s) loaded alongside StonyPerms on Velocity: {}. "
                        + "Running multiple permission providers on the same proxy causes unpredictable conflicts.",
                        String.join(", ", conflicts));
            }
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        activeApi = null;
        stopRefreshTask();
        stopHttpServer();
        stopEventStream();
        closeBackend();
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (io != null) {
            io.shutdownNow();
        }
    }

    @Subscribe
    public void onPermissionsSetup(PermissionsSetupEvent event) {
        VelocityConfig cfg = this.config;
        if (cfg != null && !cfg.applyProxyPermissions()) {
            return;
        }
        event.setProvider(new VelocityPermissionProvider(
                event.getProvider(),
                this::resolvePlayerPermission,
                this::recordObservedPermission));
    }

    @Subscribe
    public void onLogin(LoginEvent event) {
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        String name = player.getUsername();
        Map<String, String> contexts = contextsFor(player);
        LocalStonyPermsBackend local = this.localBackend;
        PermissionService svc = this.service;
        if (svc == null) {
            return;
        }
        try {
            if (local != null) {
                local.ensureOnlineUser(id, name, config != null ? config.effectiveDefaultActor() : "velocity");
            }
            svc.refresh(id, contexts);
            lastError = "";
            SnapshotCache.Lookup lookup = svc.lookup(id, contexts);
            DefaultStonyPermsAPI currentApi = this.api;
            if (lookup.present() && currentApi != null) {
                currentApi.notifyUserUpdated(id, lookup.snapshot());
            }
        } catch (Exception error) {
            recordFailure(error);
        }
    }

    @Subscribe(order = PostOrder.FIRST)
    public void onServerConnected(ServerConnectedEvent event) {
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        String serverName = event.getServer() != null && event.getServer().getServerInfo() != null
                ? event.getServer().getServerInfo().getName()
                : "";
        if (serverName != null && !serverName.isBlank()) {
            activeServerNames.put(player.getUniqueId(), serverName);
        } else {
            activeServerNames.remove(player.getUniqueId());
        }
        refreshPlayerAsync(player);
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        Player player = event.getPlayer();
        if (player != null) {
            activeServerNames.remove(player.getUniqueId());
        }
        PermissionService svc = this.service;
        if (player != null && svc != null) {
            svc.cache().invalidate(player.getUniqueId());
        }
    }

    static List<String> detectConflictingPlugins(Predicate<String> isLoaded) {
        if (isLoaded == null) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String id : CONFLICTING_PLUGIN_IDS) {
            if (isLoaded.test(id)) {
                found.add(id);
            }
        }
        return found;
    }

    synchronized boolean reloadPlugin() {
        VelocityConfig newConfig;
        try {
            newConfig = VelocityConfig.loadOrCreate(dataDirectory, BuildConstants.VERSION);
        } catch (VelocityConfig.ConfigException error) {
            logger.error("Invalid StonyPerms Velocity config: {}", error.getMessage());
            return false;
        }

        StonyPermsBackend newBackend;
        LocalStonyPermsBackend newLocal = null;
        StonyPermsHttpServer newHttp = null;

        if (newConfig.isStandalone()) {
            java.util.concurrent.atomic.AtomicBoolean listenerActive = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                newLocal = LocalStonyPermsBackend.create(newConfig.standalone(), event -> {
                    if (listenerActive.get()) {
                        handleChangeEvent(event);
                    }
                });
                newLocal.manager().setWebRuntimeHints(registeredServerNames(), collectKnownPermissions());
            } catch (IOException error) {
                logger.error("Failed to initialize StonyPerms standalone storage: {}", error.getMessage(), error);
                return false;
            }
            if (newConfig.httpApiEnabled()) {
                WebAssetProvider assets = WebAssetProvider.fromClassLoader(
                        StonyPermsVelocityPlugin.class.getClassLoader(), "stonyperms-web");
                newHttp = new StonyPermsHttpServer(newLocal.manager(), newConfig.httpServerConfig(), assets);
            }
            newBackend = newLocal;
            return finishReloadCutover(newConfig, newBackend, newLocal, newHttp, listenerActive);
        } else {
            newBackend = new StonyPermsClient(
                    newConfig.bridgeUrl(),
                    newConfig.bridgeReadTokens(),
                    newConfig.bridgeWriteTokens(),
                    Duration.ofMillis(newConfig.bridgeConnectTimeoutMs()),
                    Duration.ofMillis(newConfig.bridgeRequestTimeoutMs()));
            return finishReloadCutover(newConfig, newBackend, null, null, null);
        }
    }

    private boolean finishReloadCutover(
            VelocityConfig newConfig,
            StonyPermsBackend newBackend,
            LocalStonyPermsBackend newLocal,
            StonyPermsHttpServer newHttp,
            java.util.concurrent.atomic.AtomicBoolean listenerActive) {
        SnapshotCache cache = new SnapshotCache(newConfig.staleGraceSeconds() * 1000L);
        PermissionService newService = new PermissionService(
                newBackend, cache, resolver, newConfig.failClosed(), newConfig.useStaleOnError());
        if (newLocal != null) {
            LocalStonyPermsBackend capture = newLocal;
            newService.setVerboseObserver((uuid, perm, dec) ->
                    capture.recordResolvedCheck(uuid, perm, dec.value().name().toLowerCase(Locale.ROOT), dec.source()));
        }

        // Start the replacement HTTP hub before swapping live fields so a bind or TLS failure
        // never leaves the proxy pointing at a closed backend.
        StonyPermsHttpServer oldHttp = this.httpServer;
        VelocityConfig oldConfig = this.config;
        LocalStonyPermsBackend oldLocal = this.localBackend;
        boolean oldHttpStopped = false;

        if (newHttp != null) {
            try {
                newHttp.start();
            } catch (IOException error) {
                boolean samePortConflict = isBindConflict(error)
                        && oldHttp != null && oldConfig != null && oldConfig.httpApiEnabled()
                        && sameListenConfig(oldConfig.httpServerConfig(), newConfig.httpServerConfig());
                if (samePortConflict) {
                    closeQuietly(oldHttp);
                    oldHttpStopped = true;
                    try {
                        newHttp.start();
                    } catch (IOException retryError) {
                        logger.error("Failed to start StonyPerms HTTP/SSE/Web server on {}: {}",
                                newConfig.httpServerConfig().listen(), retryError.getMessage(), retryError);
                        restoreOldHttpServer(oldConfig, oldLocal);
                        newHttp.close();
                        newBackend.close();
                        return false;
                    }
                } else {
                    logger.error("Failed to start StonyPerms HTTP/SSE/Web server on {}: {}",
                            newConfig.httpServerConfig().listen(), error.getMessage(), error);
                    newHttp.close();
                    newBackend.close();
                    return false;
                }
            }
        }

        // Capture old runtime handles, atomically swap live fields first, activate new listener,
        // and only then tear down old components so no in-flight call or listener hits a closed backend.
        ScheduledFuture<?> oldRefreshTask = this.refreshTask;
        this.refreshTask = null;
        StonyPermsEventStream oldStream = this.eventStream;
        this.eventStream = null;
        StonyPermsBackend oldBackend = this.backend;

        boolean writeEnabled = newConfig.isStandalone() ? newConfig.standaloneWriteEnabled() : newConfig.bridgeWriteEnabled();
        DefaultStonyPermsAPI newApi = new DefaultStonyPermsAPI(
                newService,
                newBackend,
                io,
                writeEnabled,
                newConfig.effectiveDefaultActor(),
                this::refreshPlayerByUuid,
                this::refreshAllOnline);
        CommandHandler newCommandHandler = new CommandHandler(newApi, new VelocityCommandPlatform(proxy, this));

        this.config = newConfig;
        this.backend = newBackend;
        this.localBackend = newLocal;
        this.service = newService;
        this.httpServer = newHttp;
        this.api = newApi;
        activeApi = newApi;
        this.commandHandler = newCommandHandler;
        this.lastError = "";

        if (listenerActive != null) {
            listenerActive.set(true);
        }

        if (oldRefreshTask != null) {
            oldRefreshTask.cancel(false);
        }
        if (!oldHttpStopped) {
            closeQuietly(oldHttp);
        }
        closeQuietly(oldStream);
        closeQuietly(oldBackend);

        if (newConfig.isRemotePlainHttp()) {
            logger.warn("[bridge].url uses plain HTTP to a non-loopback host; prefer TLS or a private network");
        }

        if (!newConfig.isStandalone() && newConfig.bridgeSseEnabled()) {
            StonyPermsEventStream stream = new StonyPermsEventStream(
                    newConfig.bridgeUrl(),
                    newConfig.bridgeReadTokens(),
                    Duration.ofMillis(newConfig.bridgeConnectTimeoutMs()),
                    newConfig.bridgeSseReconnectMinMs(),
                    newConfig.bridgeSseReconnectMaxMs(),
                    this::handleChangeEvent);
            stream.setOnHandshake(handshake -> {
                cache.noteHubHandshake(handshake.generation(), handshake.revision());
                refreshAllOnline();
            });
            stream.setOnConnect(this::refreshAllOnline);
            this.eventStream = stream;
            stream.start();
        }

        if (!newConfig.isStandalone() && scheduler != null) {
            this.refreshTask = scheduler.scheduleWithFixedDelay(
                    this::refreshAllOnline,
                    newConfig.refreshSeconds(),
                    newConfig.refreshSeconds(),
                    TimeUnit.SECONDS);
        }

        refreshAllOnline();

        if (newConfig.isStandalone()) {
            String storageDesc = newLocal.manager().storage().describeTarget();
            if (newHttp != null) {
                logger.info("StonyPerms Velocity standalone hub enabled (storage={}, http={}, tls={}, write={}, sse={})",
                        storageDesc,
                        newHttp.publicBaseUrl(),
                        newConfig.httpServerConfig().tlsEnabled(),
                        newConfig.httpServerConfig().writeEnabled(),
                        newConfig.httpServerConfig().sseEnabled());
            } else {
                logger.info("StonyPerms Velocity standalone enabled (storage={}, http=disabled)", storageDesc);
            }
        } else {
            logger.info("StonyPerms Velocity bridge enabled for {} (write={}, sse={})",
                    newConfig.bridgeUrl(), newConfig.bridgeWriteEnabled(), newConfig.bridgeSseEnabled());
        }
        return true;
    }

    private Decision resolvePlayerPermission(Player player, String permission) {
        PermissionService svc = this.service;
        if (svc == null || player == null) {
            return null;
        }
        Map<String, String> contexts = contextsFor(player);
        LocalStonyPermsBackend local = this.localBackend;
        if (local != null) {
            // Standalone: keep cache warm for the current server context without network I/O.
            if (!svc.lookup(player.getUniqueId(), contexts).present()) {
                try {
                    svc.refresh(player.getUniqueId(), contexts);
                } catch (Exception ignored) {
                }
            }
        }
        return svc.resolve(player.getUniqueId(), contexts, permission);
    }

    Map<String, String> contextsFor(Player player) {
        VelocityConfig cfg = this.config;
        boolean applyServers = cfg == null || cfg.applyServerContexts();
        if (!applyServers || player == null) {
            return Map.of();
        }
        String tracked = activeServerNames.get(player.getUniqueId());
        if (tracked != null && !tracked.isBlank()) {
            return Map.of("server", tracked);
        }
        return VelocityPermissionProvider.contextsFor(player, true);
    }

    /** Reloads local storage or clears cached snapshots and pulls fresh hub data. */
    boolean reloadData(String actor) {
        LocalStonyPermsBackend local = localBackend;
        if (local != null) {
            try {
                local.manager().reload(actor);
            } catch (IOException error) {
                logger.error("Failed to reload StonyPerms data", error);
                return false;
            }
        }
        PermissionService current = service;
        if (current != null) {
            current.cache().clear();
        }
        refreshAllOnline();
        return true;
    }

    void refreshAllOnline() {
        if (proxy == null || service == null) {
            return;
        }
        LocalStonyPermsBackend local = this.localBackend;
        if (local != null) {
            local.manager().setWebRuntimeHints(registeredServerNames(), collectKnownPermissions());
        }
        for (Player player : proxy.getAllPlayers()) {
            refreshPlayerAsync(player);
        }
    }

    void refreshPlayerByUuid(UUID uuid) {
        if (uuid == null || proxy == null) {
            return;
        }
        proxy.getPlayer(uuid).ifPresent(this::refreshPlayerAsync);
    }

    private void refreshPlayerAsync(Player player) {
        if (player == null || io == null || service == null) {
            return;
        }
        UUID id = player.getUniqueId();
        Map<String, String> contexts = contextsFor(player);
        PermissionService svc = this.service;
        io.submit(() -> {
            try {
                svc.refresh(id, contexts);
                lastError = "";
                SnapshotCache.Lookup lookup = svc.lookup(id, contexts);
                DefaultStonyPermsAPI currentApi = this.api;
                if (lookup.present() && currentApi != null) {
                    currentApi.notifyUserUpdated(id, lookup.snapshot());
                }
            } catch (Exception error) {
                recordFailure(error);
            }
        });
    }

    private void handleChangeEvent(ChangeEvent event) {
        PermissionService svc = this.service;
        if (event == null || svc == null) {
            return;
        }
        DefaultStonyPermsAPI currentApi = this.api;
        if (currentApi != null) {
            currentApi.notifyChangeEvent(event);
        }
        if ("user_updated".equals(event.type()) || "user_deleted".equals(event.type())) {
            if (!event.uuid().isEmpty()) {
                try {
                    UUID id = UUID.fromString(event.uuid());
                    svc.cache().invalidate(id);
                    boolean online = proxy != null && proxy.getPlayer(id).isPresent();
                    if (online) {
                        refreshPlayerByUuid(id);
                    } else if (localBackend != null && io != null) {
                        io.submit(() -> {
                            try {
                                PermissionService current = this.service;
                                if (current == null) {
                                    return;
                                }
                                current.refresh(id, Map.of());
                                SnapshotCache.Lookup lookup = current.lookup(id, Map.of());
                                DefaultStonyPermsAPI listenerApi = this.api;
                                if (lookup.present() && listenerApi != null) {
                                    listenerApi.notifyUserUpdated(id, lookup.snapshot());
                                }
                            } catch (Exception error) {
                                recordFailure(error);
                            }
                        });
                    }
                    return;
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        svc.cache().clear();
        refreshAllOnline();
    }

    void recordObservedPermission(String permission) {
        if (permission == null) {
            return;
        }
        String clean = permission.trim();
        if (clean.isEmpty() || clean.length() > 256 || observedPermissions.size() >= 20_000) {
            return;
        }
        observedPermissions.add(clean);
    }

    List<String> collectKnownPermissions() {
        TreeSet<String> perms = new TreeSet<>(observedPermissions);
        perms.add("velocity.command.server");
        perms.add("velocity.command.glist");
        perms.add("velocity.command.send");
        perms.add("velocity.command.plugins");
        perms.add("velocity.command.reload");
        perms.add("velocity.command.shutdown");
        return List.copyOf(perms);
    }

    List<String> collectKnownPermissionsWithCatalog() {
        TreeSet<String> perms = new TreeSet<>(collectKnownPermissions());
        LocalStonyPermsBackend local = this.localBackend;
        if (local != null) {
            perms.addAll(local.manager().storedPermissionKeys());
            perms.addAll(local.manager().backendCatalogSnapshot().permissions());
        }
        return List.copyOf(perms);
    }

    /** Returns the standalone backend when running standalone, else null (non-blocking, for tab completion). */
    LocalStonyPermsBackend standaloneBackend() {
        return this.localBackend;
    }

    private List<String> registeredServerNames() {
        if (proxy == null) {
            return List.of();
        }
        return proxy.getAllServers().stream()
                .map(RegisteredServer::getServerInfo)
                .map(info -> info.getName())
                .filter(name -> name != null && !name.isBlank())
                .sorted()
                .toList();
    }

    String statusSummary() {
        VelocityConfig cfg = this.config;
        if (cfg == null) {
            return dev.stonyperms.core.cmd.CommandPlatform.PREFIX + "&cStonyPerms is not initialized.&r";
        }
        String version = BuildConstants.VERSION;
        int observed = observedPermissions.size();
        if (cfg.isStandalone()) {
            LocalStonyPermsBackend local = this.localBackend;
            StonyPermsHttpServer srv = this.httpServer;
            String storage = local != null ? local.manager().storage().describeTarget() : "unknown";
            StringBuilder sb = new StringBuilder();
            sb.append(dev.stonyperms.core.cmd.CommandPlatform.header("StonyPerms System Info")).append('\n');
            sb.append("&bVersion:&r &ev").append(version).append("&r &8| &bPlatform:&r &fVelocity&r\n");
            sb.append("&bMode:&r &estandalone&r &8| &bStorage:&r &f").append(storage).append("&r\n");
            if (local != null) {
                var mgr = local.manager();
                int[] stats = mgr.backendCatalogStats();
                sb.append("&bRevision:&r &e#").append(mgr.revision())
                        .append("&r &8(&e").append(mgr.usersCount()).append("&7 users, &e")
                        .append(mgr.groupsCount()).append("&7 groups, &e")
                        .append(mgr.tracksCount()).append("&7 tracks&8)&r\n");
                sb.append("&bObserved Perms:&r &e").append(observed)
                        .append("&r &8| &bBackend Catalogs:&r &e").append(stats[0]).append("&7 server(s), &e")
                        .append(stats[1]).append("&7 node(s)&r\n");
            } else {
                sb.append("&bObserved Perms:&r &e").append(observed).append("&r\n");
            }
            if (srv != null) {
                sb.append("&bHTTP Hub:&r &f").append(srv.publicBaseUrl())
                        .append("&r &8(&7write=").append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(cfg.httpServerConfig().writeEnabled()))
                        .append("&7, sse=").append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(cfg.httpServerConfig().sseEnabled()))
                        .append("&8)&r\n");
            } else {
                sb.append("&bHTTP Hub:&r &7disabled&r\n");
            }
            sb.append("&bOnline Players:&r &e").append(proxy != null ? proxy.getPlayerCount() : 0).append("&r\n");
            sb.append(dev.stonyperms.core.cmd.CommandPlatform.separator());
            return sb.toString();
        }
        StonyPermsEventStream stream = this.eventStream;
        String sse = stream == null ? "&7disabled&r" : (stream.connected() ? "&aconnected&r" : "&cdisconnected&r");
        StringBuilder sb = new StringBuilder();
        sb.append(dev.stonyperms.core.cmd.CommandPlatform.header("StonyPerms System Info")).append('\n');
        sb.append("&bVersion:&r &ev").append(version).append("&r &8| &bPlatform:&r &fVelocity&r\n");
        sb.append("&bMode:&r &ebridge&r &8| &bAPI:&r &f").append(cfg.bridgeUrl()).append("&r\n");
        sb.append("&bObserved Perms:&r &e").append(observed).append("&r &8| &bSSE:&r ").append(sse).append('\n');
        sb.append("&bWrite:&r ").append(dev.stonyperms.core.cmd.CommandPlatform.formatBool(cfg.bridgeWriteEnabled()));
        if (!lastError.isEmpty()) {
            sb.append("\n&cLast Error:&r &f").append(lastError).append("&r");
        }
        sb.append('\n').append(dev.stonyperms.core.cmd.CommandPlatform.separator());
        return sb.toString();
    }

    private void recordFailure(Exception error) {
        lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
        long now = System.currentTimeMillis();
        long prev = lastFailureLogAt.get();
        VelocityConfig cfg = this.config;
        if ((cfg != null && cfg.debug()) || (now - prev >= 30_000L && lastFailureLogAt.compareAndSet(prev, now))) {
            logger.warn("StonyPerms Velocity sync error: {}", lastError);
        }
    }

    private static boolean sameListenConfig(
            dev.stonyperms.core.server.HttpServerConfig a,
            dev.stonyperms.core.server.HttpServerConfig b) {
        if (a == null || b == null) {
            return false;
        }
        return a.listen().equalsIgnoreCase(b.listen())
                && a.tlsEnabled() == b.tlsEnabled();
    }

    private static boolean isBindConflict(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof BindException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("address already in use")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void restoreOldHttpServer(VelocityConfig oldConfig, LocalStonyPermsBackend oldLocal) {
        if (oldConfig == null || oldLocal == null || !oldConfig.httpApiEnabled()
                || oldConfig.httpServerConfig() == null) {
            return;
        }
        try {
            WebAssetProvider assets = WebAssetProvider.fromClassLoader(
                    StonyPermsVelocityPlugin.class.getClassLoader(), "stonyperms-web");
            StonyPermsHttpServer restored = new StonyPermsHttpServer(
                    oldLocal.manager(), oldConfig.httpServerConfig(), assets);
            restored.start();
            this.httpServer = restored;
            logger.warn("Restored previous StonyPerms HTTP hub on {}", restored.publicBaseUrl());
        } catch (Exception restoreError) {
            logger.error("Failed to restore previous StonyPerms HTTP hub: {}", restoreError.getMessage(), restoreError);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void stopRefreshTask() {
        ScheduledFuture<?> task = this.refreshTask;
        this.refreshTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private void stopHttpServer() {
        StonyPermsHttpServer srv = this.httpServer;
        this.httpServer = null;
        if (srv != null) {
            try {
                srv.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void stopEventStream() {
        StonyPermsEventStream stream = this.eventStream;
        this.eventStream = null;
        if (stream != null) {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void closeBackend() {
        this.localBackend = null;
        StonyPermsBackend b = this.backend;
        this.backend = null;
        if (b != null) {
            try {
                b.close();
            } catch (Exception ignored) {
            }
        }
    }
}
