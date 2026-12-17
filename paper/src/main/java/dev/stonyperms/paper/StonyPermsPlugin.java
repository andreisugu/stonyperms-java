package dev.stonyperms.paper;

import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.Contexts;
import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.LegacyPathMigration;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.UserInfo;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsBackend;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.StonyPermsEventStream;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import dev.stonyperms.core.cmd.CommandHandler;
import dev.stonyperms.core.cmd.CommandPlatform;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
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

    private static volatile StonyPermsAPI activeApi;

    private final PermissionResolver resolver = new PermissionResolver();
    private final PaperPermissionApplier applier = new PaperPermissionApplier(this);
    private final Set<UUID> refreshing = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Set<String>> managedKeys = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> reapplyTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Snapshot> appliedSnapshots = new ConcurrentHashMap<>();
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    private ExecutorService io;
    private PaperConfig paperConfig;
    private StonyPermsBackend backend;
    private LocalStonyPermsBackend localBackend;
    private PermissionService service;
    private DefaultStonyPermsAPI api;
    private StonyPermsEventStream eventStream;
    private CommandHandler commandHandler;
    private Command standaloneCommand;
    private PaperPermissionUniverse universe;
    private Runnable placeholderCleanup = () -> {};
    private Runnable vaultCleanup = () -> {};
    private int refreshTaskId = -1;
    private BukkitTask catalogTask;
    private volatile String lastError = "";

    public static Optional<StonyPermsAPI> getApi() {
        return Optional.ofNullable(activeApi);
    }

    public static Optional<StonyPermsAPI> getService() {
        return Optional.ofNullable(activeApi);
    }

    @Override
    public void onEnable() {
        migrateLegacyDataFolder(getDataFolder().toPath(), getLogger());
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
        unregisterStandaloneCommand();
        runCleanups();
        getServer().getServicesManager().unregisterAll(this);
        for (BukkitTask task : reapplyTasks.values()) {
            task.cancel();
        }
        reapplyTasks.clear();
        managedKeys.clear();
        appliedSnapshots.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            applier.clear(player);
            clearPlayerDisplay(player);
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

        Duration connectTimeout = Duration.ofMillis(Math.max(250, getConfig().getInt("api.connect-timeout-ms", 1500)));
        Duration requestTimeout = Duration.ofMillis(Math.max(500, getConfig().getInt("api.request-timeout-ms", 2500)));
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
                    newConfig.token(),
                    newConfig.writeToken(),
                    connectTimeout,
                    requestTimeout);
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
        unregisterStandaloneCommand();
        runCleanups();
        getServer().getServicesManager().unregisterAll(this);
        for (BukkitTask task : reapplyTasks.values()) {
            task.cancel();
        }
        reapplyTasks.clear();
        managedKeys.clear();
        appliedSnapshots.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            applier.clear(player);
            clearPlayerDisplay(player);
        }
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

        if (newConfig.integrationsPlaceholderApi()
                && getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            placeholderCleanup = PlaceholderApiRegistrar.register(
                    this, newApi, this::contexts, defaultContexts());
        }
        if (newConfig.integrationsVault()
                && getServer().getPluginManager().isPluginEnabled("Vault")) {
            vaultCleanup = VaultRegistrar.register(
                    this, newApi, this::contexts, this::worldContexts);
        }

        if (newConfig.isRemotePlainHttp()) {
            getLogger().warning("api.url uses plain HTTP to a non-loopback host; prefer TLS or a private network");
        }

        if (newConfig.isStandalone()) {
            registerStandaloneCommand();
            for (Player player : Bukkit.getOnlinePlayers()) {
                refreshSyncStandalone(player, true);
            }
        } else if (newConfig.sseEnabled()) {
            StonyPermsEventStream stream = new StonyPermsEventStream(
                    newConfig.apiUrl(),
                    newConfig.token(),
                    connectTimeout,
                    newConfig.sseReconnectMinMs(),
                    newConfig.sseReconnectMaxMs(),
                    this::handleChangeEvent);
            stream.setOnConnect(this::reportCatalog);
            eventStream = stream;
            stream.start();
        }

        startScheduler();
        return true;
    }

    private void registerStandaloneCommand() {
        unregisterStandaloneCommand();
        // Standalone-only short code. plugin.yml owns /stonyperms in both modes, so this command
        // deliberately carries no alias: aliasing it would shadow the plugin command and drop it
        // from the command map on the next reload back to bridge mode.
        Command cmd = new Command(
                "sp",
                "StonyPerms standalone permission administration",
                "/sp <status|info|refresh|check|search|reload|user|group|track|log|editor|applyedits|tree|verbose>",
                List.of()) {
            @Override
            public boolean execute(CommandSender sender, String commandLabel, String[] args) {
                return StonyPermsPlugin.this.onCommand(sender, this, commandLabel, args);
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                return StonyPermsPlugin.this.onTabComplete(sender, this, alias, args);
            }
        };
        if (Bukkit.getCommandMap().register("stonyperms", cmd)) {
            standaloneCommand = cmd;
        }
    }

    private void unregisterStandaloneCommand() {
        Command cmd = standaloneCommand;
        standaloneCommand = null;
        if (cmd == null) {
            return;
        }
        try {
            var commandMap = Bukkit.getCommandMap();
            cmd.unregister(commandMap);
            commandMap.getKnownCommands().entrySet().removeIf(entry -> entry.getValue() == cmd);
        } catch (RuntimeException ignored) {
        }
    }

    private void runCleanups() {
        try {
            placeholderCleanup.run();
        } catch (RuntimeException ignored) {
        }
        placeholderCleanup = () -> {};
        try {
            vaultCleanup.run();
        } catch (RuntimeException ignored) {
        }
        vaultCleanup = () -> {};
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
            getServer().getScheduler().runTask(this, () -> {
                if (!isEnabled()) {
                    return;
                }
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
                if (target != null && target.isOnline()) {
                    if ("user_deleted".equals(type) && service != null) {
                        service.cache().invalidate(target.getUniqueId());
                    }
                    refreshAsync(target);
                }
            });
        } else if ("group_updated".equals(type)
                || "group_deleted".equals(type)
                || "reload".equals(type)
                || "expiry_cleanup".equals(type)) {
            getServer().getScheduler().runTask(this, () -> {
                if (isEnabled()) {
                    refreshAllOnline();
                }
            });
        }
    }

    private void startScheduler() {
        long ticks = 20L * paperConfig.refreshSeconds();
        refreshTaskId = getServer().getScheduler().runTaskTimer(
                this, this::refreshAllOnline, ticks, ticks).getTaskId();
        if (!paperConfig.isStandalone() && backend instanceof StonyPermsClient) {
            catalogTask = getServer().getScheduler().runTaskTimerAsynchronously(
                    this, this::reportCatalog, 100L, 20L * 300L);
        }
    }

    private void stopScheduler() {
        if (refreshTaskId != -1) {
            getServer().getScheduler().cancelTask(refreshTaskId);
            refreshTaskId = -1;
        }
        if (catalogTask != null) {
            catalogTask.cancel();
            catalogTask = null;
        }
    }

    private void reportCatalog() {
        if (!(backend instanceof StonyPermsClient client) || paperConfig == null) {
            return;
        }
        try {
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
            contexts.put("world", Bukkit.getWorlds().stream().map(World::getName).sorted().toList());
            contexts.put("dimension-type", List.of("overworld", "the_nether", "the_end"));
            contexts.put("gamemode", List.of("survival", "creative", "adventure", "spectator"));
            client.reportCatalog(serverName, permissions, contexts);
        } catch (Exception error) {
            if (paperConfig.debug()) {
                getLogger().log(Level.FINE, "Backend catalog push failed: " + error.getMessage(), error);
            }
        }
    }

    private void refreshAllOnline() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            refreshAsync(player);
        }
    }

    private void refreshAllAsync() {
        if (!isEnabled()) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            refreshAllOnline();
        } else {
            getServer().getScheduler().runTask(this, this::refreshAllOnline);
        }
    }

    private void refreshByUuid(UUID uuid) {
        if (uuid == null || !isEnabled()) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null && online.isOnline()) {
                refreshAsync(online);
            }
        } else {
            getServer().getScheduler().runTask(this, () -> {
                if (!isEnabled()) {
                    return;
                }
                Player online = Bukkit.getPlayer(uuid);
                if (online != null && online.isOnline()) {
                    refreshAsync(online);
                }
            });
        }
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

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        cancelReapply(id);
        managedKeys.remove(id);
        appliedSnapshots.remove(id);
        applier.clear(event.getPlayer());
        clearPlayerDisplay(event.getPlayer());
        refreshing.remove(id);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAsyncChat(AsyncChatEvent event) {
        PaperConfig config = paperConfig;
        if (config == null || !config.chatEnabled()) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isOp() && !config.applyToOps()) {
            return;
        }
        Snapshot snap = appliedSnapshots.get(player.getUniqueId());
        UserInfo user = snap != null ? snap.user() : null;
        event.renderer((source, sourceDisplayName, message, viewer) ->
                renderChatMessage(config.chatFormat(), user, source.getName(), message));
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
            currentService.refresh(player.getUniqueId(), contexts(player));
            lastError = "";
        } catch (Exception error) {
            lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
            noteFailure();
        }
        applyPlayer(player);
    }

    private void refreshAsync(Player player) {
        UUID id = player.getUniqueId();
        if (!refreshing.add(id)) {
            return;
        }
        Map<String, String> contexts = contexts(player);
        io.submit(() -> {
            try {
                service.refresh(id, contexts);
                lastError = "";
            } catch (Exception error) {
                lastError = error.getClass().getSimpleName() + ": " + error.getMessage();
                noteFailure();
            } finally {
                refreshing.remove(id);
            }
            getServer().getScheduler().runTask(this, () -> {
                if (!isEnabled()) {
                    return;
                }
                Player online = Bukkit.getPlayer(id);
                if (online != null && online.isOnline()) {
                    applyPlayer(online);
                }
            });
        });
    }

    private void applyPlayer(Player player) {
        UUID id = player.getUniqueId();
        if (player.isOp() && !paperConfig.applyToOps()) {
            cancelReapply(id);
            appliedSnapshots.remove(id);
            applier.clear(player);
            clearPlayerDisplay(player);
            return;
        }
        Map<String, String> contexts = contexts(player);
        SnapshotCache.Key key = new SnapshotCache.Key(id, Contexts.key(contexts));
        SnapshotCache.Lookup lookup = service.lookup(id, contexts);
        if (!lookup.present() || (lookup.state() == SnapshotCache.State.STALE && !paperConfig.useStaleOnError())) {
            cancelReapply(id);
            appliedSnapshots.remove(id);
            applyUnavailable(player);
            return;
        }

        Snapshot snapshot = lookup.snapshot();
        Set<String> permissions = PaperMaterialization.permissions(snapshot, universe.collect());
        service.materialize(id, contexts, permissions).ifPresentOrElse(values -> {
            Map<String, Boolean> safe = PaperMaterialization.withoutConflictingParents(
                    values, universe.registered());
            managedKeys.put(id, Set.copyOf(values.keySet()));
            applier.apply(player, safe);
            applyPlayerDisplay(player, snapshot.user());
            scheduleReapply(player, key, snapshot);

            Snapshot prev = appliedSnapshots.put(id, snapshot);
            if (prev == null || prev.revision() != snapshot.revision() || !prev.equals(snapshot)) {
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
            return;
        }
        Set<String> permissions = new java.util.HashSet<>(universe.collect());
        permissions.addAll(managedKeys.getOrDefault(id, Set.of()));
        applier.apply(player, PaperMaterialization.failClosedValues(permissions));
        clearPlayerDisplay(player);
    }

    private void applyPlayerDisplay(Player player, UserInfo user) {
        PaperConfig config = paperConfig;
        if (config == null || !config.tablistEnabled()) {
            return;
        }
        String formatted = DisplayFormat.translateAlternateColorCodes(
                DisplayFormat.formatDisplayName(user, player.getName()));
        Component display = LegacyComponentSerializer.legacySection().deserialize(formatted);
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
        LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
        Component before = legacy.deserialize(DisplayFormat.translateAlternateColorCodes(parts.beforeMessage()));
        Component after = parts.afterMessage().isEmpty()
                ? Component.empty()
                : legacy.deserialize(DisplayFormat.translateAlternateColorCodes(parts.afterMessage()));
        NamedTextColor msgColor = namedColorForCode(DisplayFormat.trailingColorCode(parts.beforeMessage()));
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
        BukkitTask task = getServer().getScheduler().runTaskLater(this, () -> {
            reapplyTasks.remove(id);
            if (!isEnabled()) {
                return;
            }
            Player online = Bukkit.getPlayer(id);
            if (online != null && online.isOnline()) {
                applyPlayer(online);
            }
        }, ticks);
        reapplyTasks.put(id, task);
    }

    private void cancelReapply(UUID id) {
        BukkitTask old = reapplyTasks.remove(id);
        if (old != null) {
            old.cancel();
        }
    }

    private Map<String, String> contexts(Player player) {
        Map<String, String> contexts = new LinkedHashMap<>();
        if (!paperConfig.serverName().isEmpty()) {
            contexts.put("server", paperConfig.serverName());
        }
        contexts.put("world", player.getWorld().getName());
        contexts.put("dimension-type", dimensionType(player.getWorld()));
        contexts.put("gamemode", player.getGameMode().name().toLowerCase(Locale.ROOT));
        return contexts;
    }

    private Map<String, String> worldContexts(String worldName) {
        Map<String, String> contexts = new LinkedHashMap<>();
        if (!paperConfig.serverName().isEmpty()) {
            contexts.put("server", paperConfig.serverName());
        }
        if (worldName != null && !worldName.isBlank()) {
            contexts.put("world", worldName);
            World world = Bukkit.getWorld(worldName);
            if (world != null) {
                contexts.put("dimension-type", dimensionType(world));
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
            if (Bukkit.isPrimaryThread() || !isEnabled()) {
                cs.sendMessage(message);
            } else {
                getServer().getScheduler().runTask(StonyPermsPlugin.this, () -> cs.sendMessage(message));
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
            return Optional.of(new OnlinePlayerRef(player.getUniqueId(), player.getName(), contexts(player)));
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
        public String statusSummary() {
            if (paperConfig.isStandalone() && localBackend != null) {
                var mgr = localBackend.manager();
                StringBuilder sb = new StringBuilder();
                sb.append("StonyPerms standalone\n");
                sb.append("  mode: standalone\n");
                sb.append("  storage: ").append(mgr.storage().describeTarget()).append('\n');
                sb.append("  revision: ").append(mgr.revision())
                        .append(" (users=").append(mgr.usersCount())
                        .append(", groups=").append(mgr.groupsCount())
                        .append(", tracks=").append(mgr.tracksCount()).append(")\n");
                sb.append("  server context: ")
                        .append(paperConfig.serverName().isEmpty() ? "(none)" : paperConfig.serverName()).append('\n');
                sb.append("  cached snapshots: ").append(service.cache().size()).append('\n');
                sb.append("  attachments: ").append(applier.size()).append('\n');
                sb.append("  fail-closed: ").append(paperConfig.failClosed()).append('\n');
                sb.append("  write: ").append(api.isWriteEnabled()
                        ? "enabled (actor=" + paperConfig.effectiveDefaultActor() + ")"
                        : "disabled");
                if (!lastError.isEmpty()) {
                    sb.append("\n  last error: ").append(lastError);
                }
                return sb.toString();
            }
            String sseState;
            StonyPermsEventStream stream = eventStream;
            if (!paperConfig.sseEnabled() || stream == null) {
                sseState = "disabled";
            } else if (stream.connected()) {
                sseState = "connected";
            } else if (!stream.lastError().isEmpty()) {
                sseState = "disconnected (" + stream.lastError() + ")";
            } else {
                sseState = "connecting";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("StonyPerms Java\n");
            sb.append("  api: ").append(paperConfig.apiUrl()).append('\n');
            sb.append("  server context: ")
                    .append(paperConfig.serverName().isEmpty() ? "(none)" : paperConfig.serverName()).append('\n');
            sb.append("  cached snapshots: ").append(service.cache().size()).append('\n');
            sb.append("  attachments: ").append(applier.size()).append('\n');
            sb.append("  fail-closed: ").append(paperConfig.failClosed())
                    .append(", stale grace: ").append(paperConfig.staleGraceSeconds()).append("s\n");
            sb.append("  write: ").append(api.isWriteEnabled() ? "enabled (actor=" + paperConfig.effectiveDefaultActor() + ")" : "disabled")
                    .append('\n');
            sb.append("  sse: ").append(sseState);
            if (!lastError.isEmpty()) {
                sb.append("\n  last error: ").append(lastError);
            }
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
            if (!paperConfig.serverName().isEmpty()) {
                out.put("server", List.of(paperConfig.serverName()));
            }
            List<String> worlds = Bukkit.getWorlds().stream().map(org.bukkit.World::getName).sorted().toList();
            if (!worlds.isEmpty()) {
                out.put("world", worlds);
            }
            return out;
        }

        @Override
        public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
            if (!(sender instanceof CommandSender cs)) {
                return;
            }
            Component comp = Component.text(prefix + " ", NamedTextColor.GREEN)
                    .append(Component.text(url, NamedTextColor.AQUA, TextDecoration.UNDERLINED)
                            .clickEvent(ClickEvent.openUrl(url))
                            .hoverEvent(HoverEvent.showText(Component.text(hoverHint, NamedTextColor.YELLOW))));
            if (Bukkit.isPrimaryThread() || !isEnabled()) {
                cs.sendMessage(comp);
            } else {
                getServer().getScheduler().runTask(StonyPermsPlugin.this, () -> cs.sendMessage(comp));
            }
        }
    }
}
