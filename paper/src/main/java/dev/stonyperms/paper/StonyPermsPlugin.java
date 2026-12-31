package dev.stonyperms.paper;

import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.Contexts;
import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.LegacyPathMigration;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.UserInfo;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsBackend;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import dev.stonyperms.core.local.VerboseCallerTracer;
import dev.stonyperms.core.cmd.CommandHandler;
import dev.stonyperms.core.cmd.CommandPlatform;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Paper adapter. Applies materialized StonyPerms snapshots as Bukkit
 * PermissionAttachments, connects to Gate SSE events, and exposes
 * {@link StonyPermsAPI} + optional Vault/PlaceholderAPI integrations.
 */
public final class StonyPermsPlugin extends JavaPlugin implements Listener, TabCompleter {

    /** Bukkit data folder name used before the project was renamed to StonyPerms Java. */
    static final String LEGACY_DATA_FOLDER = "StonyPermsBridge";

    private static final Set<String> CONFLICTING_PERMISSION_PLUGINS = Set.of(
            "luckperms",
            "permissionsex",
            "groupmanager",
            "ultrapermissions",
            "zpermissions",
            "bpermissions",
            "powerranks");

    private static volatile StonyPermsAPI activeApi;

    private final PermissionResolver resolver = new PermissionResolver();
    private final PaperPermissionApplier applier = new PaperPermissionApplier(this);
    private final Map<UUID, Boolean> refreshing = new ConcurrentHashMap<>();
    private final Set<UUID> bypassedOps = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Set<String>> managedKeys = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> reapplyTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Snapshot> appliedSnapshots = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, String>> cachedPlayerContexts = new ConcurrentHashMap<>();
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    private ExecutorService io;
    private PaperScheduler scheduler;
    private PaperConfig paperConfig;
    private StonyPermsBackend backend;
    private LocalStonyPermsBackend localBackend;
    private PermissionService service;
    private DefaultStonyPermsAPI api;
    private StonyPermsEventStream eventStream;
    private CommandHandler commandHandler;
    private PaperPermissionUniverse universe;
    private Runnable placeholderCleanup = () -> {};
    private Runnable vaultCleanup = () -> {};
    private volatile boolean placeholderRegistered;
    private volatile boolean vaultRegistered;
    private ScheduledTask refreshTask;
    private ScheduledTask catalogTask;
    private volatile Map<String, String> worldDimensions = Map.of();
    private volatile List<String> worldNames = List.of();
    private volatile String lastError = "";

    public static Optional<StonyPermsAPI> getApi() {
        return Optional.ofNullable(activeApi);
    }

    public static Optional<StonyPermsAPI> getService() {
        return Optional.ofNullable(activeApi);
    }

    @Override
    public void onEnable() {
        VerboseCallerTracer.registerPlatformOriginResolver(clazz -> {
            try {
                return JavaPlugin.getProvidingPlugin(clazz).getName();
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                return null;
            }
        });
        migrateLegacyDataFolder(getDataFolder().toPath(), getLogger());
        scheduler = new PaperScheduler(this);
        io = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "stonyperms-java");
            thread.setDaemon(true);
            return thread;
        });
        saveDefaultConfig();
        migrateConfigFile();
        reloadConfig();

        if (!reload()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        warnConflictingPlugins();
        if (getCommand("stonyperms") != null) {
            getCommand("stonyperms").setExecutor(this);
            getCommand("stonyperms").setTabCompleter(this);
        }
        if (paperConfig.isStandalone()) {
            String targetDesc = localBackend != null ? localBackend.manager().storage().describeTarget() : paperConfig.standalone().storageDir().toString();
            getLogger().info("StonyPerms standalone enabled (storage=" + targetDesc + ", write=" + api.isWriteEnabled() + ")");
        } else {
            getLogger().info("StonyPerms Java enabled for " + paperConfig.apiUrl()
                    + " (write=" + api.isWriteEnabled() + ", sse=" + paperConfig.sseEnabled() + ")");
        }
    }

    @Override
    public void onDisable() {
        activeApi = null;
        stopScheduler();
        stopEventStream();
        runCleanups();
        getServer().getServicesManager().unregisterAll(this);
        for (ScheduledTask task : reapplyTasks.values()) {
            cancelScheduled(task);
        }
        reapplyTasks.clear();
        if (scheduler != null) {
            scheduler.cancelAll();
        }
        managedKeys.clear();
        appliedSnapshots.clear();
        cachedPlayerContexts.clear();
        bypassedOps.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                applier.clear(player);
                clearPlayerDisplay(player);
            } catch (RuntimeException ignored) {
                // On Folia, players may belong to another region or already be disconnecting during shutdown.
            }
        }
        localBackend = null;
        if (backend != null) {
            try {
                backend.close();
            } catch (Exception ignored) {
            }
            backend = null;
        }
        if (io != null) {
            io.shutdownNow();
        }
    }

    /**
     * Moves {@code plugins/StonyPermsBridge} to {@code plugins/StonyPerms} once, so installs created
     * before the rename keep their config. Runs before {@code saveDefaultConfig()} writes anything,
     * never merges two folders, and is a no-op after the first successful run.
     */
    static LegacyPathMigration.Result migrateLegacyDataFolder(Path dataFolder, Logger logger) {
        LegacyPathMigration.Result result = LegacyPathMigration.move(
                dataFolder.resolveSibling(LEGACY_DATA_FOLDER), dataFolder, "data folder");
        switch (result.outcome()) {
            case MIGRATED -> logger.info(result.message());
            case BOTH_PRESENT, FAILED -> logger.warning(result.message());
            default -> {
            }
        }
        return result;
    }

    private void migrateConfigFile() {
        Path file = new File(getDataFolder(), "config.yml").toPath();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int version = configVersion(text);
            if (version >= 2) {
                return;
            }
            Path backup = file.resolveSibling("config.yml.bak-v" + version + "-" + System.currentTimeMillis());
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            text = text.replaceAll("(?m)^config-version:.*\\R?", "");
            StringBuilder prefix = new StringBuilder("config-version: 2\n");
            if (!text.startsWith("mode:") && !text.contains("\nmode:")) {
                prefix.append("mode: \"bridge\"\n");
            }
            Files.writeString(file, prefix + text, StandardCharsets.UTF_8);
            getLogger().info("Migrated config.yml v" + version + " -> v2 (backup: " + backup.getFileName() + ")");
        } catch (IOException error) {
            getLogger().log(Level.WARNING, "Could not migrate config.yml: " + error.getMessage(), error);
        }
    }

    private static int configVersion(String text) {
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("config-version:")) {
                try {
                    return Integer.parseInt(trimmed.substring("config-version:".length()).trim());
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private boolean reload() {
        PaperConfig newConfig;
        try {
            newConfig = PaperConfig.from(getConfig(), getDataFolder().toPath());
        } catch (PaperConfig.PaperConfigException error) {
            getLogger().severe("Invalid StonyPerms Java config: " + error.getMessage());
            return false;
        }

        int connectMs = getConfig().isSet("bridge.connect-timeout-ms")
                ? getConfig().getInt("bridge.connect-timeout-ms", 1500)
                : getConfig().getInt("api.connect-timeout-ms", 1500);
        int requestMs = getConfig().isSet("bridge.request-timeout-ms")
                ? getConfig().getInt("bridge.request-timeout-ms", 2500)
                : getConfig().getInt("api.request-timeout-ms", 2500);
        Duration connectTimeout = Duration.ofMillis(Math.max(250, connectMs));
        Duration requestTimeout = Duration.ofMillis(Math.max(500, requestMs));
        StonyPermsBackend newBackend;
        LocalStonyPermsBackend newLocalBackend = null;
        if (newConfig.isStandalone()) {
            try {
                newLocalBackend = LocalStonyPermsBackend.create(newConfig.standalone(), this::handleChangeEvent);
            } catch (IOException error) {
                getLogger().log(Level.SEVERE,
                        "Failed to initialize StonyPerms standalone storage: " + error.getMessage(), error);
                return false;
            }
            newBackend = newLocalBackend;
        } else {
            newBackend = new StonyPermsClient(
                    newConfig.apiUrl(),
                    newConfig.readTokens(),
                    newConfig.writeTokens(),
                    connectTimeout,
                    requestTimeout,
                    getDataFolder().toPath().resolve("data"));
        }
        SnapshotCache cache = new SnapshotCache(newConfig.staleGraceSeconds() * 1000L);
        PermissionService newService = new PermissionService(
                newBackend, cache, resolver, newConfig.failClosed(), newConfig.useStaleOnError());
        if (newLocalBackend != null) {
            LocalStonyPermsBackend capture = newLocalBackend;
            newService.setVerboseObserver((uuid, perm, dec) ->
                    capture.recordResolvedCheck(uuid, perm, dec.value().name().toLowerCase(Locale.ROOT), dec.source()));
        }

        stopScheduler();
        stopEventStream();
        runCleanups();
        getServer().getServicesManager().unregisterAll(this);
        for (ScheduledTask task : reapplyTasks.values()) {
            cancelScheduled(task);
        }
        reapplyTasks.clear();
        managedKeys.clear();
        appliedSnapshots.clear();
        bypassedOps.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            runForPlayer(player, () -> {
                applier.clear(player);
                clearPlayerDisplay(player);
            });
        }
        cachedPlayerContexts.clear();
        localBackend = null;
        if (backend != null) {
            try {
                backend.close();
            } catch (Exception ignored) {
            }
            backend = null;
        }

        paperConfig = newConfig;
        backend = newBackend;
        localBackend = newLocalBackend;
        service = newService;
        universe = new PaperPermissionUniverse(getServer().getPluginManager());
        lastError = "";

        DefaultStonyPermsAPI newApi = new DefaultStonyPermsAPI(
                newService,
                newBackend,
                io,
                newConfig.writeEnabled(),
                newConfig.effectiveDefaultActor(),
                this::refreshByUuid,
                this::refreshAllAsync);
        api = newApi;
        activeApi = newApi;
        commandHandler = new CommandHandler(newApi, new PaperCommandPlatform());

        getServer().getServicesManager().register(
                StonyPermsAPI.class, newApi, this, ServicePriority.Normal);

        tryRegisterIntegrations(newConfig, newApi);

        if (newConfig.isRemotePlainHttp()) {
            getLogger().warning("api.url uses plain HTTP to a non-loopback host; prefer TLS or a private network");
        }

        if (newConfig.isStandalone()) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                runForPlayer(player, () -> {
                    if (isEnabled() && player.isOnline()) {
                        refreshSyncStandalone(player, true);
                    }
                });
            }
        } else if (newConfig.sseEnabled()) {
            StonyPermsEventStream stream = new StonyPermsEventStream(
                    newConfig.apiUrl(),
                    newConfig.readTokens(),
                    connectTimeout,
                    newConfig.sseReconnectMinMs(),
                    newConfig.sseReconnectMaxMs(),
                    this::handleChangeEvent);
            stream.setOnHandshake(handshake -> cache.noteHubHandshake(handshake.generation(), handshake.revision()));
            stream.setOnConnect(() -> {
                reportCatalog();
                refreshAllAsync();
            });
            eventStream = stream;
            stream.start();
        }

        startScheduler();
        return true;
    }

    private void runCleanups() {
        try {
            placeholderCleanup.run();
        } catch (RuntimeException ignored) {
        }
        placeholderCleanup = () -> {};
        placeholderRegistered = false;
        try {
            vaultCleanup.run();
        } catch (RuntimeException ignored) {
        }
        vaultCleanup = () -> {};
        vaultRegistered = false;
    }

    private void tryRegisterIntegrations(PaperConfig cfg, DefaultStonyPermsAPI targetApi) {
        if (cfg == null || targetApi == null) {
            return;
        }
        if (!placeholderRegistered
                && cfg.integrationsPlaceholderApi()
                && isPluginOrProviderEnabled("PlaceholderAPI")) {
            placeholderCleanup = PlaceholderApiRegistrar.register(
                    this, targetApi, this::safePlayerContexts, defaultContexts());
            placeholderRegistered = true;
        }
        if (!vaultRegistered
                && cfg.integrationsVault()
                && isPluginOrProviderEnabled("Vault")) {
            vaultCleanup = VaultRegistrar.register(
                    this, targetApi, this::safePlayerContexts, this::worldContexts,
                    this::cachedOnlineWorld, this::cachedOnlineContexts);
            vaultRegistered = true;
        }
    }

    private boolean isPluginOrProviderEnabled(String targetName) {
        if (getServer().getPluginManager().isPluginEnabled(targetName)) {
            return true;
        }
        for (Plugin plugin : getServer().getPluginManager().getPlugins()) {
            if (plugin != null && plugin.isEnabled() && providesPlugin(plugin, targetName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean providesPlugin(Plugin plugin, String targetName) {
        if (plugin == null || targetName == null || targetName.isBlank()) {
            return false;
        }
        Collection<String> provides = List.of();
        try {
            provides = plugin.getPluginMeta().getProvidedPlugins();
        } catch (Throwable ignored) {
        }
        return providesPlugin(plugin.getName(), provides, targetName);
    }

    static boolean providesPlugin(String pluginName, Collection<String> provides, String targetName) {
        if (targetName == null || targetName.isBlank()) {
            return false;
        }
        if (pluginName != null && pluginName.equalsIgnoreCase(targetName)) {
            return true;
        }
        if (provides != null) {
            for (String provided : provides) {
                if (provided != null && provided.equalsIgnoreCase(targetName)) {
                    return true;
                }
            }
        }
        return false;
    }

    static List<String> detectConflictingPlugins(Collection<String> enabledPluginNames) {
        if (enabledPluginNames == null || enabledPluginNames.isEmpty()) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String name : enabledPluginNames) {
            if (name != null && CONFLICTING_PERMISSION_PLUGINS.contains(name.toLowerCase(Locale.ROOT))) {
                found.add(name);
            }
        }
        return found;
    }

    private void warnConflictingPlugins() {
        List<String> names = new ArrayList<>();
        for (Plugin plugin : getServer().getPluginManager().getPlugins()) {
            if (plugin != null && plugin.isEnabled()) {
                names.add(plugin.getName());
            }
        }
        List<String> conflicts = detectConflictingPlugins(names);
        if (!conflicts.isEmpty()) {
            getLogger().warning("Detected other permissions plugin(s) installed alongside StonyPerms: "
                    + String.join(", ", conflicts)
                    + ". Running multiple permissions plugins on the same server causes conflicting permission checks and Vault hooks.");
        }
    }

    private void stopEventStream() {
        StonyPermsEventStream current = eventStream;
        eventStream = null;
        if (current != null) {
            current.close();
        }
    }

    private void handleChangeEvent(ChangeEvent event) {
        DefaultStonyPermsAPI currentApi = api;
        if (currentApi != null) {
            currentApi.notifyChangeEvent(event);
        }
        if (!isEnabled()) {
            return;
        }
        String type = event.type();
        if ("user_updated".equals(type) || "user_deleted".equals(type)) {
            runGlobal(() -> {
                if (!isEnabled()) {
                    return;
                }
                Player target = findPlayerForChangeEvent(event);
                if (target == null) {
                    return;
                }
                runForPlayer(target, () -> {
                    if (!isEnabled() || !target.isOnline()) {
                        return;
                    }
                    if ("user_deleted".equals(type) && service != null) {
                        service.cache().invalidate(target.getUniqueId());
                    }
                    refreshAsync(target);
                });
            });
        } else if ("group_updated".equals(type)
                || "group_deleted".equals(type)
                || "reload".equals(type)
                || "expiry_cleanup".equals(type)) {
            runGlobal(() -> {
                if (isEnabled()) {
                    refreshAllOnline();
                }
            });
        }
    }

    private static Player findPlayerForChangeEvent(ChangeEvent event) {
        Player target = null;
        if (!event.uuid().isEmpty()) {
            try {
                target = Bukkit.getPlayer(UUID.fromString(event.uuid()));
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (target == null && !event.username().isEmpty()) {
            target = Bukkit.getPlayerExact(event.username());
        }
        return target;
    }

    private void startScheduler() {
        PaperScheduler currentScheduler = scheduler;
        if (currentScheduler == null) {
            return;
        }
        currentScheduler.runGlobal(this::refreshWorldCache);
        long ticks = 20L * paperConfig.refreshSeconds();
        refreshTask = currentScheduler.runGlobalTimer(this::refreshAllOnline, ticks, ticks);
        if (!paperConfig.isStandalone() && backend instanceof StonyPermsClient) {
            catalogTask = currentScheduler.runAsyncTimer(this::reportCatalog, 5L, 300L);
        }
    }

    private void stopScheduler() {
        if (refreshTask != null) {
            cancelScheduled(refreshTask);
            refreshTask = null;
        }
        if (catalogTask != null) {
            cancelScheduled(catalogTask);
            catalogTask = null;
        }
    }

    private void cancelScheduled(ScheduledTask task) {
        if (task == null) {
            return;
        }
        if (scheduler != null) {
            scheduler.cancel(task);
        } else {
            task.cancel();
        }
    }

    private void runGlobal(Runnable task) {
        if (scheduler != null) {
            scheduler.runGlobal(task);
        } else {
            task.run();
        }
    }

    private void runForPlayer(Player player, Runnable task) {
        if (scheduler != null) {
            scheduler.runForPlayer(player, task);
        } else {
            task.run();
        }
    }

    private void reportCatalog() {
        if (!isEnabled() || paperConfig == null || !(backend instanceof StonyPermsClient)) {
            return;
        }
        PaperScheduler currentScheduler = scheduler;
        if (currentScheduler == null) {
            CatalogSnapshot catalog = collectCatalog();
            if (catalog != null) {
                sendCatalog(catalog);
            }
            return;
        }
        currentScheduler.runGlobal(() -> {
            if (!isEnabled()) {
                return;
            }
            CatalogSnapshot catalog = collectCatalog();
            if (catalog == null) {
                return;
            }
            currentScheduler.runAsync(() -> sendCatalog(catalog));
        });
    }

    private CatalogSnapshot collectCatalog() {
        if (!(backend instanceof StonyPermsClient) || paperConfig == null) {
            return null;
        }
        try {
            refreshWorldCache();
            TreeSet<String> permissions = new TreeSet<>();
            getServer().getPluginManager().getPermissions().forEach(permission -> {
                if (permission != null && permission.getName() != null && !permission.getName().isBlank()) {
                    permissions.add(permission.getName());
                }
            });
            Map<String, List<String>> contexts = new LinkedHashMap<>();
            String serverName = paperConfig.serverName();
            if (serverName == null || serverName.isBlank()) {
                serverName = "paper";
            } else {
                contexts.put("server", List.of(serverName));
            }
            contexts.put("world", worldNames);
            contexts.put("dimension-type", List.of("overworld", "the_nether", "the_end"));
            contexts.put("gamemode", List.of("survival", "creative", "adventure", "spectator"));
            return new CatalogSnapshot(serverName, permissions, contexts);
        } catch (Exception error) {
            if (paperConfig.debug()) {
                getLogger().log(Level.FINE, "Backend catalog push failed: " + error.getMessage(), error);
            }
            return null;
        }
    }

    private void sendCatalog(CatalogSnapshot catalog) {
        if (!isEnabled() || paperConfig == null || !(backend instanceof StonyPermsClient client)) {
            return;
        }
        try {
            client.reportCatalog(catalog.serverName(), catalog.permissions(), catalog.contexts());
        } catch (Exception error) {
            if (paperConfig.debug()) {
                getLogger().log(Level.FINE, "Backend catalog push failed: " + error.getMessage(), error);
            }
        }
    }

    private void refreshWorldCache() {
        Map<String, String> dimensions = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            names.add(world.getName());
            dimensions.put(world.getName(), dimensionType(world));
        }
        names.sort(String::compareTo);
        worldNames = List.copyOf(names);
        worldDimensions = Map.copyOf(dimensions);
    }

    private record CatalogSnapshot(
            String serverName, TreeSet<String> permissions, Map<String, List<String>> contexts) {
    }

    private void refreshAllOnline() {
        PermissionService currentService = service;
        if (currentService != null) {
            currentService.cache().evictExpired(System.currentTimeMillis());
        }
        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        for (Player player : players) {
            runForPlayer(player, () -> {
                if (!isEnabled() || !player.isOnline()) {
                    return;
                }
                refreshAsync(player);
            });
        }
    }

    private void refreshAllAsync() {
        if (!isEnabled()) {
            return;
        }
        runGlobal(this::refreshAllOnline);
    }

    private void refreshByUuid(UUID uuid) {
        if (uuid == null || !isEnabled()) {
            return;
        }
        runGlobal(() -> {
            if (!isEnabled()) {
                return;
            }
            Player online = Bukkit.getPlayer(uuid);
            if (online == null) {
                return;
            }
            runForPlayer(online, () -> {
                if (isEnabled() && online.isOnline()) {
                    refreshAsync(online);
                }
            });
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (paperConfig != null && paperConfig.isStandalone() && localBackend != null) {
            refreshSyncStandalone(player, true);
            return;
        }
        applyPlayer(player);
        refreshAsync(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        cancelReapply(id);
        managedKeys.remove(id);
        appliedSnapshots.remove(id);
        cachedPlayerContexts.remove(id);
        bypassedOps.remove(id);
        applier.clear(player);
        clearPlayerDisplay(player);
        refreshing.remove(id);
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        Plugin enabled = event.getPlugin();
        if (enabled == null || enabled == this) {
            return;
        }
        if (providesPlugin(enabled, "Vault") || providesPlugin(enabled, "PlaceholderAPI")) {
            tryRegisterIntegrations(paperConfig, api);
        }
        List<String> conflicts = detectConflictingPlugins(List.of(enabled.getName()));
        if (!conflicts.isEmpty()) {
            getLogger().warning("Detected conflicting permissions plugin enabled alongside StonyPerms: "
                    + enabled.getName()
                    + ". Running multiple permissions plugins causes conflicting permission checks and Vault hooks.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        GameMode nextMode = event.getNewGameMode();
        if (paperConfig != null && paperConfig.isStandalone() && localBackend != null) {
            refreshSyncStandalone(player, false, nextMode);
            return;
        }
        applyPlayer(player, nextMode);
        refreshAsync(player, nextMode);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAsyncChat(AsyncChatEvent event) {
        PaperConfig config = paperConfig;
        if (config == null || !config.chatEnabled()) {
            return;
        }
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (!config.applyToOps() && bypassedOps.contains(id)) {
            return;
        }
        Snapshot snap = appliedSnapshots.get(id);
        UserInfo user = snap != null ? snap.user() : null;
        String playerName = player.getName();
        event.renderer((source, sourceDisplayName, message, viewer) ->
                renderChatMessage(config.chatFormat(), user, playerName, message));
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        if (paperConfig != null && paperConfig.isStandalone() && localBackend != null) {
            refreshSyncStandalone(player, false);
            return;
        }
        applyPlayer(player);
        refreshAsync(player);
    }

    private void refreshSyncStandalone(Player player, boolean ensureUser) {
        refreshSyncStandalone(player, ensureUser, player.getGameMode());
    }

    private void refreshSyncStandalone(Player player, boolean ensureUser, GameMode gameModeOverride) {
        LocalStonyPermsBackend local = localBackend;
        PermissionService currentService = service;
        if (local == null || currentService == null) {
            return;
        }
        try {
            if (ensureUser) {
                local.ensureOnlineUser(
                        player.getUniqueId(), player.getName(), paperConfig.effectiveDefaultActor());
            }
            currentService.refresh(player.getUniqueId(), contexts(player, gameModeOverride));
            lastError = "";
        } catch (Exception error) {
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
        applyPlayer(player, gameModeOverride);
    }

    private void refreshAsync(Player player) {
        refreshAsync(player, player.getGameMode());
    }

    private void refreshAsync(Player player, GameMode gameModeOverride) {
        UUID id = player.getUniqueId();
        java.util.concurrent.atomic.AtomicBoolean alreadyInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
        refreshing.computeIfPresent(id, (k, retry) -> {
            alreadyInFlight.set(true);
            return Boolean.TRUE;
        });
        if (alreadyInFlight.get()) {
            return;
        }
        if (refreshing.putIfAbsent(id, Boolean.FALSE) != null) {
            refreshing.computeIfPresent(id, (k, retry) -> Boolean.TRUE);
            return;
        }
        Map<String, String> contexts = contexts(player, gameModeOverride);
        try {
            io.submit(() -> {
                boolean retryNeeded = false;
                try {
                    service.refresh(id, contexts);
                    lastError = "";
                } catch (Exception error) {
                    lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
                    noteFailure();
                } finally {
                    Boolean flag = refreshing.remove(id);
                    retryNeeded = Boolean.TRUE.equals(flag);
                }
                final boolean shouldRetry = retryNeeded;
                runGlobal(() -> {
                    if (!isEnabled()) {
                        return;
                    }
                    Player online = Bukkit.getPlayer(id);
                    if (online == null) {
                        return;
                    }
                    runForPlayer(online, () -> {
                        if (isEnabled() && online.isOnline()) {
                            applyPlayer(online);
                            if (shouldRetry) {
                                refreshAsync(online);
                            }
                        }
                    });
                });
            });
        } catch (RuntimeException error) {
            refreshing.remove(id);
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
    }

    private void applyPlayer(Player player) {
        applyPlayer(player, player.getGameMode());
    }

    private void applyPlayer(Player player, GameMode gameModeOverride) {
        UUID id = player.getUniqueId();
        if (player.isOp() && !paperConfig.applyToOps()) {
            bypassedOps.add(id);
            cancelReapply(id);
            appliedSnapshots.remove(id);
            applier.clear(player);
            clearPlayerDisplay(player);
            return;
        }
        bypassedOps.remove(id);
        Map<String, String> contexts = contexts(player, gameModeOverride);
        SnapshotCache.Key key = new SnapshotCache.Key(id, Contexts.key(contexts));
        SnapshotCache.Lookup lookup = service.lookup(id, contexts);
        boolean exactUsable = lookup.present()
                && (lookup.state() != SnapshotCache.State.STALE || paperConfig.useStaleOnError());
        SnapshotCache.Lookup effectiveLookup = lookup;
        boolean usingFallback = false;
        if (!exactUsable && !paperConfig.isStandalone()) {
            long now = System.currentTimeMillis();
            SnapshotCache.Lookup fallback = service.cache().lookupMostRecent(id, now);
            boolean fallbackUsable = fallback.present()
                    && (fallback.state() != SnapshotCache.State.STALE || paperConfig.useStaleOnError());
            if (fallbackUsable) {
                effectiveLookup = fallback;
                usingFallback = true;
            }
        }
        if (!effectiveLookup.present() || (effectiveLookup.state() == SnapshotCache.State.STALE && !paperConfig.useStaleOnError())) {
            cancelReapply(id);
            appliedSnapshots.remove(id);
            applyUnavailable(player);
            return;
        }

        if (usingFallback) {
            refreshAsync(player, gameModeOverride);
        }
        Snapshot snapshot = effectiveLookup.snapshot();
        Set<String> permissions = PaperMaterialization.permissions(snapshot, universe.collect());
        java.util.Optional<Map<String, Boolean>> materialized = usingFallback
                ? java.util.Optional.of(resolver.materialize(snapshot, permissions, contexts))
                : service.materialize(id, contexts, permissions);
        materialized.ifPresentOrElse(values -> {
            Map<String, Boolean> safe = PaperMaterialization.withoutConflictingParents(
                    values, universe.registered());
            managedKeys.put(id, Set.copyOf(values.keySet()));
            applier.apply(player, safe);
            applyPlayerDisplay(player, snapshot.user());
            scheduleReapply(player, key, snapshot);

            Snapshot prev = appliedSnapshots.put(id, snapshot);
            if (prev == null || prev.revision() != snapshot.revision() || !prev.equals(snapshot)) {
                player.updateCommands();
                long prevRev = prev == null ? -1L : prev.revision();
                if (api != null) {
                    api.notifyUserUpdated(id, snapshot);
                }
                getServer().getPluginManager().callEvent(new StonyPermsUserUpdateEvent(player, snapshot, prevRev));
            }
        }, () -> {
            cancelReapply(id);
            appliedSnapshots.remove(id);
            applyUnavailable(player);
        });
    }

    private void applyUnavailable(Player player) {
        UUID id = player.getUniqueId();
        if (!paperConfig.failClosed()) {
            applier.apply(player, Map.of());
            player.updateCommands();
            return;
        }
        Set<String> permissions = new java.util.HashSet<>(universe.collect());
        permissions.addAll(managedKeys.getOrDefault(id, Set.of()));
        applier.apply(player, PaperMaterialization.failClosedValues(permissions));
        clearPlayerDisplay(player);
        player.updateCommands();
    }

    private static final LegacyComponentSerializer LEGACY_HEX_SERIALIZER = LegacyComponentSerializer.builder()
            .character('\u00a7')
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private void applyPlayerDisplay(Player player, UserInfo user) {
        PaperConfig config = paperConfig;
        if (config == null || !config.tablistEnabled()) {
            return;
        }
        String formatted = DisplayFormat.translateAlternateColorCodes(
                DisplayFormat.formatDisplayName(user, player.getName()));
        Component display = LEGACY_HEX_SERIALIZER.deserialize(formatted);
        player.displayName(display);
        player.playerListName(display);
    }

    private void clearPlayerDisplay(Player player) {
        PaperConfig config = paperConfig;
        if (config == null || !config.tablistEnabled()) {
            return;
        }
        player.displayName(null);
        player.playerListName(null);
    }

    static Component renderChatMessage(String format, UserInfo user, String username, Component message) {
        DisplayFormat.ChatParts parts = DisplayFormat.formatChatParts(format, user, username);
        Component before = LEGACY_HEX_SERIALIZER.deserialize(
                DisplayFormat.translateAlternateColorCodes(parts.beforeMessage()));
        Component after = parts.afterMessage().isEmpty()
                ? Component.empty()
                : LEGACY_HEX_SERIALIZER.deserialize(DisplayFormat.translateAlternateColorCodes(parts.afterMessage()));
        String trailingHex = DisplayFormat.trailingHexColor(parts.beforeMessage());
        net.kyori.adventure.text.format.TextColor msgColor = trailingHex != null
                ? net.kyori.adventure.text.format.TextColor.fromHexString(trailingHex)
                : namedColorForCode(DisplayFormat.trailingColorCode(parts.beforeMessage()));
        Component msgPart = msgColor == null ? message : message.colorIfAbsent(msgColor);
        return Component.text().append(before).append(msgPart).append(after).build();
    }

    static NamedTextColor namedColorForCode(char code) {
        return switch (Character.toLowerCase(code)) {
            case '0' -> NamedTextColor.BLACK;
            case '1' -> NamedTextColor.DARK_BLUE;
            case '2' -> NamedTextColor.DARK_GREEN;
            case '3' -> NamedTextColor.DARK_AQUA;
            case '4' -> NamedTextColor.DARK_RED;
            case '5' -> NamedTextColor.DARK_PURPLE;
            case '6' -> NamedTextColor.GOLD;
            case '7' -> NamedTextColor.GRAY;
            case '8' -> NamedTextColor.DARK_GRAY;
            case '9' -> NamedTextColor.BLUE;
            case 'a' -> NamedTextColor.GREEN;
            case 'b' -> NamedTextColor.AQUA;
            case 'c' -> NamedTextColor.RED;
            case 'd' -> NamedTextColor.LIGHT_PURPLE;
            case 'e' -> NamedTextColor.YELLOW;
            case 'f' -> NamedTextColor.WHITE;
            default -> null;
        };
    }

    private void scheduleReapply(Player player, SnapshotCache.Key key, Snapshot snapshot) {
        UUID id = player.getUniqueId();
        cancelReapply(id);
        SnapshotCache.Entry entry = service.cache().entry(key);
        long delayMillis = PaperReapply.nextDelayMillis(
                entry,
                snapshot,
                System.currentTimeMillis(),
                paperConfig.staleGraceSeconds() * 1000L,
                paperConfig.useStaleOnError(),
                5 * 60 * 1000L);
        long ticks = Math.max(1L, Math.min(delayMillis, 5 * 60 * 1000L) / 50L);
        PaperScheduler currentScheduler = scheduler;
        ScheduledTask task = null;
        if (currentScheduler != null) {
            task = currentScheduler.runForPlayerLater(player, () -> {
                reapplyTasks.remove(id);
                if (!isEnabled() || !player.isOnline()) {
                    return;
                }
                applyPlayer(player);
            }, ticks);
        } else {
            reapplyTasks.remove(id);
            if (isEnabled() && player.isOnline()) {
                applyPlayer(player);
            }
        }
        if (task != null) {
            reapplyTasks.put(id, task);
        }
    }

    private void cancelReapply(UUID id) {
        ScheduledTask old = reapplyTasks.remove(id);
        if (old != null) {
            cancelScheduled(old);
        }
    }

    private Map<String, String> contexts(Player player) {
        return contexts(player, player.getGameMode());
    }

    private Map<String, String> contexts(Player player, GameMode gameModeOverride) {
        Map<String, String> contexts = new LinkedHashMap<>();
        if (!paperConfig.serverName().isEmpty()) {
            contexts.put("server", paperConfig.serverName());
        }
        World world = player.getWorld();
        if (world != null) {
            String worldName = world.getName();
            if (worldName != null && !worldName.isBlank()) {
                contexts.put("world", worldName);
            }
            contexts.put("dimension-type", dimensionType(world));
        }
        GameMode mode = gameModeOverride != null ? gameModeOverride : player.getGameMode();
        if (mode != null) {
            contexts.put("gamemode", mode.name().toLowerCase(Locale.ROOT));
        }
        Map<String, String> snapshot = Map.copyOf(contexts);
        cachedPlayerContexts.put(player.getUniqueId(), snapshot);
        return snapshot;
    }

    private Map<String, String> safePlayerContexts(Player player) {
        if (player == null) {
            return defaultContexts();
        }
        Map<String, String> cached = cachedPlayerContexts.get(player.getUniqueId());
        if (cached != null) {
            return cached;
        }
        return defaultContexts();
    }

    private Optional<Map<String, String>> cachedOnlineContexts(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(cachedPlayerContexts.get(uuid));
    }

    private Optional<String> cachedOnlineWorld(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        Map<String, String> cached = cachedPlayerContexts.get(uuid);
        if (cached == null) {
            return Optional.empty();
        }
        String world = cached.get("world");
        return world == null || world.isBlank() ? Optional.empty() : Optional.of(world);
    }

    private Map<String, String> worldContexts(String worldName) {
        Map<String, String> contexts = new LinkedHashMap<>();
        if (paperConfig != null && !paperConfig.serverName().isEmpty()) {
            contexts.put("server", paperConfig.serverName());
        }
        if (worldName != null && !worldName.isBlank()) {
            contexts.put("world", worldName);
            String dimension = worldDimensions.get(worldName);
            if (dimension == null && !PaperScheduler.isFolia()) {
                World world = Bukkit.getWorld(worldName);
                if (world != null) {
                    dimension = dimensionType(world);
                }
            }
            if (dimension != null) {
                contexts.put("dimension-type", dimension);
            }
        }
        return contexts;
    }

    private static String dimensionType(World world) {
        if (world == null) {
            return "overworld";
        }
        return switch (world.getEnvironment()) {
            case NETHER -> "the_nether";
            case THE_END -> "the_end";
            default -> "overworld";
        };
    }

    private Map<String, String> defaultContexts() {
        return paperConfig.serverName().isEmpty()
                ? Map.of()
                : Map.of("server", paperConfig.serverName());
    }

    private void noteFailure() {
        long now = System.currentTimeMillis();
        long previous = lastFailureLogAt.get();
        if (paperConfig.debug() || now - previous > 300_000) {
            lastFailureLogAt.set(now);
            getLogger().warning("StonyPerms API refresh failed: " + lastError);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        CommandHandler handler = commandHandler;
        if (handler == null) {
            sender.sendMessage("StonyPerms Java is not initialized");
            return true;
        }
        return handler.execute(sender, label, args);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        CommandHandler handler = commandHandler;
        return handler == null ? List.of() : handler.tabComplete(sender, args);
    }

    private final class PaperCommandPlatform implements CommandPlatform {

        @Override
        public boolean hasAdminPermission(Object sender) {
            return sender instanceof CommandSender cs
                    && (cs.hasPermission("stonyperms.admin")
                    || cs.hasPermission("stonyperms.*"));
        }

        @Override
        public boolean hasWritePermission(Object sender) {
            return sender instanceof CommandSender cs
                    && (cs.hasPermission("stonyperms.write")
                    || cs.hasPermission("stonyperms.admin")
                    || cs.hasPermission("stonyperms.*"));
        }

        @Override
        public boolean hasPermission(Object sender, String node) {
            return sender instanceof CommandSender cs
                    && (cs.hasPermission(node)
                    || cs.hasPermission("stonyperms.admin")
                    || cs.hasPermission("stonyperms.*"));
        }

        @Override
        public String actorName(Object sender) {
            if (sender instanceof Player player) {
                return player.getName();
            }
            if (sender instanceof CommandSender cs) {
                String name = cs.getName();
                return (name == null || name.isBlank()) ? paperConfig.effectiveDefaultActor() : name;
            }
            return paperConfig.effectiveDefaultActor();
        }

        @Override
        public void sendMessage(Object sender, String message) {
            if (!(sender instanceof CommandSender cs)) {
                return;
            }
            if (!isEnabled() || scheduler == null) {
                cs.sendMessage(message);
            } else if (cs instanceof Player player) {
                scheduler.runForPlayer(player, () -> player.sendMessage(message));
            } else {
                scheduler.runGlobal(() -> cs.sendMessage(message));
            }
        }

        @Override
        public void sendFormatted(Object sender, String legacyFormatted) {
            if (!(sender instanceof CommandSender cs) || legacyFormatted == null) {
                return;
            }
            Component comp = (cs instanceof Player)
                    ? LEGACY_AMPERSAND.deserialize(legacyFormatted)
                    : Component.text(CommandPlatform.stripLegacyCodes(legacyFormatted));
            if (!isEnabled() || scheduler == null) {
                cs.sendMessage(comp);
            } else if (cs instanceof Player player) {
                scheduler.runForPlayer(player, () -> player.sendMessage(comp));
            } else {
                scheduler.runGlobal(() -> cs.sendMessage(comp));
            }
        }

        @Override
        public List<String> onlinePlayerNames() {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return names;
        }

        @Override
        public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
            if (nameOrUuid == null || nameOrUuid.isBlank()) {
                return Optional.empty();
            }
            Player player = Bukkit.getPlayerExact(nameOrUuid.trim());
            if (player == null) {
                try {
                    UUID uuid = UUID.fromString(nameOrUuid.trim());
                    player = Bukkit.getPlayer(uuid);
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (player == null || !player.isOnline()) {
                return Optional.empty();
            }
            return Optional.of(new OnlinePlayerRef(
                    player.getUniqueId(), player.getName(), safePlayerContexts(player)));
        }

        @Override
        public void requestRefreshAll() {
            refreshAllAsync();
        }

        @Override
        public void requestRefreshPlayer(UUID uuid) {
            refreshByUuid(uuid);
        }

        @Override
        public boolean reload() {
            reloadConfig();
            return StonyPermsPlugin.this.reload();
        }

        @Override
        public boolean reloadData(String actor) {
            if (localBackend != null) {
                try {
                    localBackend.manager().reload(actor);
                } catch (IOException error) {
                    getLogger().log(Level.SEVERE, "Failed to reload StonyPerms data", error);
                    return false;
                }
            }
            PermissionService current = service;
            if (current != null) {
                current.cache().clear();
            }
            refreshAllAsync();
            return true;
        }

        @Override
        public String statusSummary() {
            String platformName = PaperScheduler.isFolia() ? "Folia" : "Paper";
            String version = getPluginMeta().getVersion();
            if (paperConfig.isStandalone() && localBackend != null) {
                var mgr = localBackend.manager();
                StringBuilder sb = new StringBuilder();
                sb.append(CommandPlatform.header("StonyPerms System Info")).append('\n');
                sb.append("&bVersion:&r &ev").append(version).append("&r &8| &bPlatform:&r &f").append(platformName).append("&r\n");
                sb.append("&bMode:&r &estandalone&r &8| &bStorage:&r &f").append(mgr.storage().describeTarget()).append("&r\n");
                sb.append("&bRevision:&r &e#").append(mgr.revision())
                        .append("&r &8(&e").append(mgr.usersCount()).append("&7 users, &e")
                        .append(mgr.groupsCount()).append("&7 groups, &e")
                        .append(mgr.tracksCount()).append("&7 tracks&8)&r\n");
                sb.append("&bDeclared Perms:&r &e").append(getServer().getPluginManager().getPermissions().size())
                        .append("&r &8| &bServer:&r &f")
                        .append(paperConfig.serverName().isEmpty() ? "(none)" : paperConfig.serverName()).append("&r\n");
                sb.append("&bCache:&r &e").append(service.cache().size()).append("&7 snapshot(s)&r &8| &bAttachments:&r &e")
                        .append(applier.size()).append("&r\n");
                sb.append("&bFail-Closed:&r ").append(CommandPlatform.formatBool(paperConfig.failClosed()))
                        .append(" &8| &bWrite:&r ").append(api.isWriteEnabled()
                                ? "&aenabled&r &7(actor=" + paperConfig.effectiveDefaultActor() + ")&r"
                                : "&cdisabled&r");
                if (!lastError.isEmpty()) {
                    sb.append("\n&cLast Error:&r &f").append(lastError).append("&r");
                }
                sb.append('\n').append(CommandPlatform.separator());
                return sb.toString();
            }
            String sseState;
            StonyPermsEventStream stream = eventStream;
            if (!paperConfig.sseEnabled() || stream == null) {
                sseState = "&7disabled&r";
            } else if (stream.connected()) {
                sseState = "&aconnected&r";
            } else if (!stream.lastError().isEmpty()) {
                sseState = "&cdisconnected (" + stream.lastError() + ")&r";
            } else {
                sseState = "&econnecting&r";
            }
            StringBuilder sb = new StringBuilder();
            sb.append(CommandPlatform.header("StonyPerms System Info")).append('\n');
            sb.append("&bVersion:&r &ev").append(version).append("&r &8| &bPlatform:&r &f").append(platformName).append("&r\n");
            sb.append("&bMode:&r &ebridge&r &8| &bAPI:&r &f").append(paperConfig.apiUrl()).append("&r\n");
            sb.append("&bDeclared Perms:&r &e").append(getServer().getPluginManager().getPermissions().size())
                    .append("&r &8| &bServer:&r &f")
                    .append(paperConfig.serverName().isEmpty() ? "(none)" : paperConfig.serverName()).append("&r\n");
            sb.append("&bCache:&r &e").append(service.cache().size()).append("&7 snapshot(s)&r &8| &bAttachments:&r &e")
                    .append(applier.size()).append("&r\n");
            sb.append("&bFail-Closed:&r ").append(CommandPlatform.formatBool(paperConfig.failClosed()))
                    .append(" &8| &bStale Grace:&r &e").append(paperConfig.staleGraceSeconds()).append("s&r\n");
            sb.append("&bWrite:&r ").append(api.isWriteEnabled()
                            ? "&aenabled&r &7(actor=" + paperConfig.effectiveDefaultActor() + ")&r"
                            : "&cdisabled&r")
                    .append(" &8| &bSSE:&r ").append(sseState);
            if (!lastError.isEmpty()) {
                sb.append("\n&cLast Error:&r &f").append(lastError).append("&r");
            }
            sb.append('\n').append(CommandPlatform.separator());
            return sb.toString();
        }

        @Override
        public Map<String, String> defaultContexts() {
            return StonyPermsPlugin.this.defaultContexts();
        }

        @Override
        public List<String> collectKnownPermissions() {
            return universe == null ? List.of() : universe.collect().stream().sorted().toList();
        }

        @Override
        public Map<String, List<String>> collectExtraContexts() {
            Map<String, List<String>> out = new java.util.LinkedHashMap<>();
            if (paperConfig != null && !paperConfig.serverName().isEmpty()) {
                out.put("server", List.of(paperConfig.serverName()));
            }
            List<String> worlds = PaperScheduler.isFolia()
                    ? worldNames
                    : Bukkit.getWorlds().stream().map(org.bukkit.World::getName).sorted().toList();
            if (!worlds.isEmpty()) {
                out.put("world", worlds);
            }
            return out;
        }

        @Override
        public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
            sendUrlMessage(sender, prefix, "Open Link", url, hoverHint);
        }

        @Override
        public void sendUrlMessage(Object sender, String prefix, String buttonLabel, String url, String hoverHint) {
            if (!(sender instanceof CommandSender cs)) {
                return;
            }
            Component comp = buildPaperUrlComponent(cs instanceof Player, prefix, buttonLabel, url, hoverHint);
            if (!isEnabled() || scheduler == null) {
                cs.sendMessage(comp);
            } else if (cs instanceof Player player) {
                scheduler.runForPlayer(player, () -> player.sendMessage(comp));
            } else {
                scheduler.runGlobal(() -> cs.sendMessage(comp));
            }
        }

        @Override
        public boolean isPlayer(Object sender) {
            return sender instanceof Player;
        }

        @Override
        public void sendCommandLine(
                Object sender, String displaySyntax, String command, String description, boolean executeOnClick) {
            if (!(sender instanceof CommandSender cs)) {
                return;
            }
            if (!isPlayer(sender) || command == null || command.isBlank()) {
                CommandPlatform.super.sendCommandLine(sender, displaySyntax, command, description, executeOnClick);
                return;
            }
            Component comp = buildPaperCommandLineComponent(true, displaySyntax, command, description, executeOnClick);
            if (!isEnabled() || scheduler == null) {
                cs.sendMessage(comp);
            } else if (cs instanceof Player player) {
                scheduler.runForPlayer(player, () -> player.sendMessage(comp));
            } else {
                scheduler.runGlobal(() -> cs.sendMessage(comp));
            }
        }

        @Override
        public void sendButtonRow(
                Object sender, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
            if (!(sender instanceof CommandSender cs)) {
                return;
            }
            if (!isPlayer(sender)) {
                CommandPlatform.super.sendButtonRow(sender, prefix, buttons, consoleFallback);
                return;
            }
            Component comp = buildPaperButtonRowComponent(true, prefix, buttons, consoleFallback);
            if (!isEnabled() || scheduler == null) {
                cs.sendMessage(comp);
            } else if (cs instanceof Player player) {
                scheduler.runForPlayer(player, () -> player.sendMessage(comp));
            } else {
                scheduler.runGlobal(() -> cs.sendMessage(comp));
            }
        }

        @Override
        public List<String> knownGroupNames() {
            LocalStonyPermsBackend local = localBackend;
            if (local == null) {
                return List.of();
            }
            try {
                return local.manager().fetchGroups().stream()
                        .map(GroupRecord::name)
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList();
            } catch (RuntimeException ignored) {
                return List.of();
            }
        }

        @Override
        public List<String> knownTrackNames() {
            LocalStonyPermsBackend local = localBackend;
            if (local == null) {
                return List.of();
            }
            try {
                return local.manager().fetchTracks().stream()
                        .map(TrackRecord::name)
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList();
            } catch (RuntimeException ignored) {
                return List.of();
            }
        }
    }

    static Component buildPaperUrlComponent(boolean isPlayer, String prefix, String buttonLabel, String url, String hoverHint) {
        String safePrefix = prefix == null ? "" : prefix;
        String safeUrl = url == null ? "" : url;
        if (!isPlayer) {
            String plainPrefix = CommandPlatform.stripLegacyCodes(safePrefix);
            return Component.text(plainPrefix.isEmpty() ? safeUrl : plainPrefix + " " + safeUrl);
        }
        String hint = (hoverHint == null || hoverHint.isBlank()) ? "Click to open in browser" : hoverHint;
        boolean compact = CommandPlatform.isCompactUrl(safeUrl);
        String label = compact
                ? "[" + ((buttonLabel == null || buttonLabel.isBlank()) ? "Open Link" : buttonLabel) + "]"
                : safeUrl;
        Component openHover = Component.text(hint, NamedTextColor.YELLOW)
                .append(Component.newline())
                .append(Component.text(CommandPlatform.urlHoverPreview(safeUrl), NamedTextColor.GRAY));
        Component link = Component.text(label, NamedTextColor.AQUA, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(safeUrl))
                .hoverEvent(HoverEvent.showText(openHover));
        Component copyBtn = Component.text(compact ? "[Copy URL]" : "[Copy]",
                        compact ? NamedTextColor.YELLOW : NamedTextColor.GRAY)
                .clickEvent(ClickEvent.copyToClipboard(safeUrl))
                .hoverEvent(HoverEvent.showText(Component.text("Click to copy the full URL to your clipboard", NamedTextColor.GRAY)));
        Component prefixComp = safePrefix.contains("&")
                ? LEGACY_AMPERSAND.deserialize(safePrefix)
                : Component.text(safePrefix, NamedTextColor.GREEN);
        return prefixComp
                .append(Component.space())
                .append(link)
                .append(Component.space())
                .append(copyBtn);
    }

    private static final LegacyComponentSerializer LEGACY_AMPERSAND = LegacyComponentSerializer.legacyAmpersand();

    /**
     * Builds a clickable help/example line for players; plain text for console. Syntax and
     * description are built with {@link Component#text} plus explicit colors (never legacy
     * deserialization) so literal {@code &a}/{@code &e}/{@code &6} codes inside command examples
     * (e.g. {@code setprefix 100 "&a[VIP] "}) are never eaten on either path.
     */
    static Component buildPaperCommandLineComponent(
            boolean isPlayer, String displaySyntax, String command, String description, boolean executeOnClick) {
        String safeSyntax = displaySyntax == null ? "" : displaySyntax;
        String safeCommand = command == null ? "" : command;
        String safeDescription = description == null ? "" : description;
        if (!isPlayer || safeCommand.isBlank()) {
            String plain = safeDescription.isBlank() ? safeSyntax : safeSyntax + " - " + safeDescription;
            return Component.text(plain);
        }
        Component hover = Component.text(executeOnClick ? "Click to run" : "Click to insert", NamedTextColor.YELLOW)
                .append(Component.newline())
                .append(Component.text(safeCommand, NamedTextColor.GRAY));
        if (!safeDescription.isBlank()) {
            hover = hover.append(Component.newline()).append(Component.text(safeDescription, NamedTextColor.GRAY));
        }
        Component line;
        if (safeSyntax.startsWith("Try: ")) {
            line = Component.text("  ")
                    .append(Component.text("Try: ", NamedTextColor.GRAY))
                    .append(Component.text(safeSyntax.substring(5), NamedTextColor.AQUA)
                            .clickEvent(executeOnClick ? ClickEvent.runCommand(safeCommand) : ClickEvent.suggestCommand(safeCommand))
                            .hoverEvent(HoverEvent.showText(hover)));
        } else {
            line = Component.text("  ").append(Component.text(safeSyntax, NamedTextColor.AQUA)
                    .clickEvent(executeOnClick ? ClickEvent.runCommand(safeCommand) : ClickEvent.suggestCommand(safeCommand))
                    .hoverEvent(HoverEvent.showText(hover)));
        }
        if (safeDescription.isBlank()) {
            return line;
        }
        return line.append(Component.text(" - " + safeDescription, NamedTextColor.GRAY));
    }

    /** Builds an inline button row (topic strip, pagination, confirm bar) for players; plain text for console. */
    static Component buildPaperButtonRowComponent(
            boolean isPlayer, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
        String safePrefix = prefix == null ? "" : prefix;
        if (!isPlayer || buttons == null || buttons.isEmpty()) {
            String plain = (consoleFallback != null && !consoleFallback.isBlank()) ? consoleFallback : safePrefix;
            return Component.text(CommandPlatform.stripLegacyCodes(plain));
        }
        Component row = safePrefix.isBlank()
                ? Component.empty()
                : LEGACY_AMPERSAND.deserialize(safePrefix).append(Component.space());
        for (int i = 0; i < buttons.size(); i++) {
            if (i > 0) {
                row = row.append(Component.space());
            }
            row = row.append(buildPaperChatButtonComponent(buttons.get(i)));
        }
        return row;
    }

    private static Component buildPaperChatButtonComponent(CommandPlatform.ChatButton button) {
        String label = button.label() == null ? "" : button.label();
        if (button.active()) {
            return LEGACY_AMPERSAND.deserialize(label)
                    .colorIfAbsent(NamedTextColor.YELLOW)
                    .decoration(TextDecoration.BOLD, true);
        }
        if (button.command() == null || button.command().isBlank()) {
            return LEGACY_AMPERSAND.deserialize(label).colorIfAbsent(NamedTextColor.DARK_GRAY);
        }
        String hover = button.hoverText() == null || button.hoverText().isBlank() ? label : button.hoverText();
        return LEGACY_AMPERSAND.deserialize(label)
                .colorIfAbsent(NamedTextColor.AQUA)
                .clickEvent(button.executeOnClick()
                        ? ClickEvent.runCommand(button.command())
                        : ClickEvent.suggestCommand(button.command()))
                .hoverEvent(HoverEvent.showText(Component.text(hover, NamedTextColor.GRAY)));
    }
}
