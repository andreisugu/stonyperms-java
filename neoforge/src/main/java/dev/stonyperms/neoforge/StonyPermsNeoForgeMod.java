package dev.stonyperms.neoforge;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.Tri;
import dev.stonyperms.core.UserInfo;
import dev.stonyperms.core.cmd.CommandHandler;
import dev.stonyperms.core.cmd.CommandPlatform;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSetSupplier;
import net.minecraft.server.players.NameAndId;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.config.NeoForgeSyncedConfig;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;
import net.neoforged.neoforge.server.permission.handler.DefaultPermissionHandler;
import net.neoforged.neoforge.server.permission.handler.NeoPermissionProviderCheck;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * NeoForge mod entrypoint for StonyPerms Java.
 *
 * <p>Registers {@link StonyPermsPermissionHandler} ({@code stonyperms:handler}), hooks server and
 * player lifecycle events, formats chat/tablist prefixes, and registers {@code /stonyperms} (plus
 * {@code /sp} in standalone mode).
 */
@Mod(StonyPermsNeoForgeMod.MOD_ID)
public final class StonyPermsNeoForgeMod {

    public static final String MOD_ID = "stonyperms";

    public static final PermissionNode<Boolean> PERM_ADMIN = new PermissionNode<>(
            MOD_ID,
            "admin",
            PermissionTypes.BOOLEAN,
            (target, uuid, context) -> {
                if (target == null) {
                    return false;
                }
                ServerPlayer player = target.player();
                if (player == null) {
                    return true;
                }
                MinecraftServer srv = currentServer();
                return srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()));
            });

    public static final PermissionNode<Boolean> PERM_WRITE = new PermissionNode<>(
            MOD_ID,
            "write",
            PermissionTypes.BOOLEAN,
            (target, uuid, context) -> {
                if (target == null) {
                    return false;
                }
                ServerPlayer player = target.player();
                if (player == null) {
                    return true;
                }
                MinecraftServer srv = currentServer();
                return srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()));
            });

    private static final List<String> CONFLICTING_MOD_IDS = List.of(
            "luckperms", "ftbranks", "permissionsex", "player-roles");

    private static final Logger LOGGER = LoggerFactory.getLogger("stonyperms-java");
    private static volatile NeoForgeRuntime runtime;

    public StonyPermsNeoForgeMod(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.addListener(this::onGatherPermissionHandlers);
        NeoForge.EVENT_BUS.addListener(this::onGatherPermissionNodes);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedIn);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedOut);
        NeoForge.EVENT_BUS.addListener(this::onPlayerChangedDimension);
        NeoForge.EVENT_BUS.addListener(this::onPlayerRespawn);
        NeoForge.EVENT_BUS.addListener(this::onPlayerChangeGameMode);
        NeoForge.EVENT_BUS.addListener(this::onServerChat);
        warnConflictingMods();
        LOGGER.info("StonyPerms Java initialized (NeoForge adapter, handler={})", StonyPermsPermissionHandler.IDENTIFIER);
    }

    public static Optional<StonyPermsAPI> api() {
        NeoForgeRuntime current = runtime;
        return current == null ? Optional.empty() : Optional.of(current.api());
    }

    static NeoForgeRuntime currentRuntime() {
        return runtime;
    }

    private static MinecraftServer currentServer() {
        NeoForgeRuntime current = runtime;
        return current == null ? null : current.server();
    }

    private void onGatherPermissionHandlers(PermissionGatherEvent.Handler event) {
        event.addPermissionHandler(StonyPermsPermissionHandler.IDENTIFIER, StonyPermsPermissionHandler::new);
        if (autoActivatePermissionHandler(NeoForgeSyncedConfig.INSTANCE.permissionHandler)) {
            LOGGER.info(
                    "Auto-activated NeoForge permission handler '{}' (replaced default '{}')",
                    StonyPermsPermissionHandler.IDENTIFIER,
                    DefaultPermissionHandler.IDENTIFIER);
        }
    }

    /**
     * Switches NeoForge's {@code permissionHandler} config value from the built-in default
     * ({@code neoforge:default_handler}) to {@code stonyperms:handler} automatically, while
     * leaving any explicitly configured third-party permission handler untouched.
     */
    static boolean autoActivatePermissionHandler(ModConfigSpec.ConfigValue<String> permissionHandler) {
        if (permissionHandler == null) {
            return false;
        }
        try {
            String current = permissionHandler.get();
            if (DefaultPermissionHandler.IDENTIFIER.toString().equals(current)) {
                permissionHandler.set(StonyPermsPermissionHandler.IDENTIFIER.toString());
                return true;
            }
        } catch (RuntimeException ignored) {
            // Config spec may not be loaded in non-standard lifecycles; onServerStarted warns if inactive.
        }
        return false;
    }

    private void onGatherPermissionNodes(PermissionGatherEvent.Nodes event) {
        event.addNodes(PERM_ADMIN, PERM_WRITE);
    }

    private void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        try {
            NeoForgeConfig config = NeoForgeConfig.load(FMLPaths.CONFIGDIR.get());
            NeoForgeRuntime fresh = new NeoForgeRuntime(
                    config, LOGGER, FMLPaths.CONFIGDIR.get().resolve("stonyperms/data"));
            fresh.setPluginVersion(resolveModVersion());
            seedRegisteredPermissionNodes(fresh);
            runtime = fresh;
            fresh.start(server);

            Identifier activeHandler = PermissionAPI.getActivePermissionHandler();
            if (!StonyPermsPermissionHandler.IDENTIFIER.equals(activeHandler)) {
                LOGGER.warn(
                        "NeoForge active permission handler is '{}' instead of '{}'. "
                                + "Set permissionHandler = \"{}\" in config/neoforge-synced.toml to route mod PermissionAPI checks through StonyPerms.",
                        activeHandler,
                        StonyPermsPermissionHandler.IDENTIFIER,
                        StonyPermsPermissionHandler.IDENTIFIER);
            }

            if (config.isStandalone()) {
                LOGGER.info("StonyPerms standalone (NeoForge) using {} (server context: {}, write={}, applyToOps={})",
                        fresh.localBackend() != null
                                ? fresh.localBackend().manager().storage().describeTarget()
                                : config.standalone().storageDir(),
                        config.serverName().isEmpty() ? "(none)" : config.serverName(),
                        fresh.api().isWriteEnabled(),
                        config.applyToOps());
            } else {
                LOGGER.info("StonyPerms Java (NeoForge) using {} (server context: {}, write={}, sse={}, applyToOps={})",
                        config.apiUrl(),
                        config.serverName().isEmpty() ? "(none)" : config.serverName(),
                        fresh.api().isWriteEnabled(),
                        config.sseEnabled(),
                        config.applyToOps());
            }
            if (config.isRemotePlainHttp()) {
                LOGGER.warn("api.url uses plain HTTP to a non-loopback host; prefer TLS or a private network");
            }
        } catch (Exception error) {
            runtime = null;
            LOGGER.error("StonyPerms Java (NeoForge) disabled: {}", error.getMessage());
        }
    }

    private static void seedRegisteredPermissionNodes(NeoForgeRuntime target) {
        try {
            List<String> names = new ArrayList<>();
            for (PermissionNode<?> node : PermissionAPI.getRegisteredNodes()) {
                if (node != null && node.getNodeName() != null) {
                    names.add(node.getNodeName());
                }
            }
            target.recordObservedPermissions(names);
        } catch (RuntimeException ignored) {
        }
    }

    private void onServerStopping(ServerStoppingEvent event) {
        shutdown();
    }

    private void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        NeoForgeRuntime current = runtime;
        if (current == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        MinecraftServer server = current.server();
        if (current.config().isStandalone()) {
            current.ensureAndRefreshSync(player);
            current.snapshot(player).ifPresentOrElse(
                    snap -> NeoForgeDisplayManager.apply(server, player, snap, current),
                    () -> {
                        if (current.isOpBypassed(server, player) || current.config().failClosed()) {
                            NeoForgeDisplayManager.clear(server, player.getScoreboardName());
                        }
                    });
        } else {
            current.snapshot(player).ifPresentOrElse(
                    snap -> NeoForgeDisplayManager.apply(server, player, snap, current),
                    () -> {
                        if (current.isOpBypassed(server, player) || current.config().failClosed()) {
                            NeoForgeDisplayManager.clear(server, player.getScoreboardName());
                        }
                    });
            current.refreshAsync(player);
        }
    }

    private void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        NeoForgeRuntime current = runtime;
        if (current == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        MinecraftServer srv = current.server();
        if (srv != null && !srv.isStopped()) {
            NeoForgeDisplayManager.clear(srv, player.getScoreboardName());
        }
    }

    private void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        NeoForgeRuntime current = runtime;
        if (current == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        refreshPlayerContextChange(current, player, null);
    }

    private void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        NeoForgeRuntime current = runtime;
        if (current == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        refreshPlayerContextChange(current, player, null);
    }

    private void onPlayerChangeGameMode(PlayerEvent.PlayerChangeGameModeEvent event) {
        if (event.isCanceled()) {
            return;
        }
        NeoForgeRuntime current = runtime;
        if (current == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        String nextMode = event.getNewGameMode() != null ? event.getNewGameMode().getName() : null;
        refreshPlayerContextChange(current, player, nextMode);
    }

    private static void refreshPlayerContextChange(
            NeoForgeRuntime current, ServerPlayer player, String gameModeOverride) {
        MinecraftServer srv = current.server();
        if (srv == null || srv.isStopped()) {
            return;
        }
        Map<String, String> ctx = current.contexts(player, gameModeOverride);
        if (current.config().isStandalone()) {
            current.ensureAndRefreshSync(player, ctx);
            current.snapshot(player).ifPresent(
                    snap -> NeoForgeDisplayManager.apply(srv, player, snap, current));
        } else {
            current.refreshAsync(player.getUUID(), ctx);
        }
    }

    static List<String> detectConflictingMods(java.util.function.Predicate<String> isLoaded) {
        if (isLoaded == null) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String modId : CONFLICTING_MOD_IDS) {
            if (isLoaded.test(modId)) {
                found.add(modId);
            }
        }
        return found;
    }

    private static String resolveModVersion() {
        try {
            ModList modList = ModList.get();
            if (modList != null) {
                return modList.getModContainerById("stonyperms")
                        .map(c -> c.getModInfo().getVersion().toString())
                        .orElse("dev");
            }
        } catch (Throwable ignored) {
        }
        return "dev";
    }

    private static void warnConflictingMods() {
        try {
            ModList modList = ModList.get();
            if (modList == null) {
                return;
            }
            List<String> conflicts = detectConflictingMods(modList::isLoaded);
            if (!conflicts.isEmpty()) {
                LOGGER.warn("Detected other permissions mod(s) loaded alongside StonyPerms: {}. "
                        + "Ensure only one NeoForge PermissionAPI handler is active.",
                        String.join(", ", conflicts));
            }
        } catch (Throwable ignored) {
        }
    }

    private void onServerChat(ServerChatEvent event) {
        NeoForgeRuntime current = runtime;
        ServerPlayer sender = event.getPlayer();
        if (sender == null || current == null || !current.config().chatEnabled()) {
            return;
        }
        MinecraftServer srv = current.server();
        if (srv == null || current.isOpBypassed(srv, sender)) {
            return;
        }
        UserInfo user = current.snapshot(sender).map(Snapshot::user).orElse(null);
        Component formatted = NeoForgeDisplayManager.formatChatMessage(
                current.config().chatFormat(),
                user,
                sender.getScoreboardName(),
                event.getRawText());
        event.setCanceled(true);
        srv.getPlayerList().broadcastSystemMessage(formatted, false);
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        // Game servers register both /stonyperms and /sp in standalone and bridge modes;
        // Gate uses /spg and Velocity uses /spv so proxy commands never shadow backends.
        event.getDispatcher().register(buildCommandTree("stonyperms"));
        event.getDispatcher().register(buildCommandTree("sp"));
    }

    private static final NeoPermissionProviderCheck<CommandSourceStack> REQUIRE_ANY_COMMAND =
            new NeoPermissionProviderCheck<>(StonyPermsNeoForgeMod::hasAnyCommandPermission);

    static List<String> requiredNodesFor(String literal, boolean writeOnly) {
        return CommandPlatform.requiredNodesFor(literal, writeOnly);
    }

    private static NeoPermissionProviderCheck<CommandSourceStack> requirementFor(
            String literal, boolean writeOnly) {
        List<String> nodes = requiredNodesFor(literal, writeOnly);
        return new NeoPermissionProviderCheck<>(target -> hasAnyNodePermission(target, nodes));
    }

    private static boolean hasAnyCommandPermission(PermissionSetSupplier target) {
        return hasAnyNodePermission(target, CommandPlatform.COMMAND_PERMISSION_NODES);
    }

    private static boolean hasAnyNodePermission(PermissionSetSupplier target, List<String> nodes) {
        if (target == null) {
            return false;
        }
        ServerPlayer player = target.player();
        if (player == null) {
            return true;
        }
        MinecraftServer srv = target instanceof CommandSourceStack stack ? stack.getServer() : currentServer();
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
            for (String node : nodes) {
                if (isGranted(current.resolve(player, node))) {
                    return true;
                }
            }
        }
        try {
            if (Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN))) {
                return true;
            }
            return nodes.contains("stonyperms.write")
                    && Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_WRITE));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static LiteralArgumentBuilder<CommandSourceStack> buildCommandTree(String cmdLabel) {
        return Commands.literal(cmdLabel)
                .requires(REQUIRE_ANY_COMMAND)
                .executes(context -> {
                    NeoForgeRuntime current = runtime;
                    if (current == null) {
                        send(context.getSource(), "StonyPerms Java is not running");
                        return 0;
                    }
                    current.commandHandler(context.getSource().getServer())
                            .execute(context.getSource(), cmdLabel, new String[0]);
                    return 1;
                })
                .then(Commands.literal("status")
                        .requires(requirementFor("info", false))
                        .executes(context -> dispatchShared(context, cmdLabel, "status", "")))
                .then(Commands.literal("info")
                        .requires(requirementFor("info", false))
                        .executes(context -> dispatchShared(context, cmdLabel, "info", "")))
                .then(sharedSubtree(cmdLabel, "health", false))
                .then(Commands.literal("refresh")
                        .requires(requirementFor("info", false))
                        .executes(context -> {
                            NeoForgeRuntime current = runtime;
                            if (current == null) {
                                send(context.getSource(), "StonyPerms Java is not running");
                                return 0;
                            }
                            current.refreshAll(context.getSource().getServer());
                            send(context.getSource(), "Refresh requested for all online players");
                            return 1;
                        })
                        .then(Commands.argument("player", EntityArgument.player())
                                .executes(context -> {
                                    NeoForgeRuntime current = runtime;
                                    if (current == null) {
                                        send(context.getSource(), "StonyPerms Java is not running");
                                        return 0;
                                    }
                                    ServerPlayer target = EntityArgument.getPlayer(context, "player");
                                    current.refreshAsync(target);
                                    send(context.getSource(), "Refresh requested for " + target.getName().getString());
                                    return 1;
                                })))
                .then(Commands.literal("check")
                        .requires(requirementFor("check", false))
                        .then(Commands.argument("player", EntityArgument.player())
                                .then(Commands.argument("permission", StringArgument.greedyString())
                                        .executes(context -> {
                                            NeoForgeRuntime current = runtime;
                                            if (current == null) {
                                                send(context.getSource(), "StonyPerms Java is not running");
                                                return 0;
                                            }
                                            ServerPlayer target = EntityArgument.getPlayer(context, "player");
                                            String permission = StringArgument.getString(context, "permission");
                                            current.authoritativeCheck(target, permission).whenComplete((result, error) -> {
                                                String message = error != null
                                                        ? "check failed: " + rootCause(error).getClass().getSimpleName()
                                                        : permission + " = " + result.value() + " (" + result.source() + ")";
                                                context.getSource().getServer().execute(
                                                        () -> send(context.getSource(), message));
                                            });
                                            return 1;
                                        }))))
                .then(sharedSubtree(cmdLabel, "reload", false))
                .then(sharedSubtree(cmdLabel, "help", false))
                .then(sharedSubtree(cmdLabel, "?", false))
                .then(sharedSubtree(cmdLabel, "search", false))
                .then(sharedSubtree(cmdLabel, "reloadconfig", false))
                .then(sharedSubtree(cmdLabel, "sync", false))
                .then(sharedSubtree(cmdLabel, "networksync", false))
                .then(sharedSubtree(cmdLabel, "creategroup", true))
                .then(sharedSubtree(cmdLabel, "deletegroup", true))
                .then(sharedSubtree(cmdLabel, "listgroups", false))
                .then(sharedSubtree(cmdLabel, "groups", false))
                .then(sharedSubtree(cmdLabel, "createtrack", true))
                .then(sharedSubtree(cmdLabel, "deletetrack", true))
                .then(sharedSubtree(cmdLabel, "listtracks", false))
                .then(sharedSubtree(cmdLabel, "tracks", false))
                .then(sharedSubtree(cmdLabel, "bulkupdate", true))
                .then(sharedSubtree(cmdLabel, "user", false))
                .then(sharedSubtree(cmdLabel, "u", false))
                .then(sharedSubtree(cmdLabel, "group", false))
                .then(sharedSubtree(cmdLabel, "g", false))
                .then(sharedSubtree(cmdLabel, "track", false))
                .then(sharedSubtree(cmdLabel, "t", false))
                // Admin/diagnostic subtrees delegate to CommandHandler so scoped write-only
                // callers receive clean permission denials instead of Brigadier syntax errors.
                .then(sharedSubtree(cmdLabel, "log", false))
                .then(sharedSubtree(cmdLabel, "logs", false))
                .then(sharedSubtree(cmdLabel, "history", false))
                .then(sharedSubtree(cmdLabel, "editor", true))
                .then(sharedSubtree(cmdLabel, "ed", true))
                .then(sharedSubtree(cmdLabel, "applyedits", true))
                .then(sharedSubtree(cmdLabel, "applyedit", true))
                .then(sharedSubtree(cmdLabel, "tree", false))
                .then(sharedSubtree(cmdLabel, "verbose", false))
                .then(sharedSubtree(cmdLabel, "v", false))
                .then(sharedSubtree(cmdLabel, "export", false))
                .then(sharedSubtree(cmdLabel, "import", false));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> sharedSubtree(
            String cmdLabel, String literal, boolean writeOnly) {
        var builder = Commands.literal(literal);
        builder.requires(requirementFor(literal, writeOnly));
        return builder
                .executes(context -> dispatchShared(context, cmdLabel, literal, ""))
                .then(Commands.argument("args", StringArgument.greedyString())
                        .suggests(suggestFor(literal))
                        .executes(context -> dispatchShared(
                                context, cmdLabel, literal, StringArgument.getString(context, "args"))));
    }

    private static int dispatchShared(
            CommandContext<CommandSourceStack> context, String cmdLabel, String root, String rawTail) {
        NeoForgeRuntime current = runtime;
        if (current == null) {
            send(context.getSource(), "StonyPerms Java is not running");
            return 0;
        }
        String[] args = combineRootAndTail(root, rawTail, false);
        CommandHandler handler = current.commandHandler(context.getSource().getServer());
        handler.execute(context.getSource(), cmdLabel, args);
        return 1;
    }

    private static SuggestionProvider<CommandSourceStack> suggestFor(String root) {
        ServerOnlyCustomSuggestion suggestion = (server, context, builder) -> {
            NeoForgeRuntime current = runtime;
            if (current == null) {
                return builder.buildFuture();
            }
            String remaining = builder.getRemaining();
            String[] args = combineRootAndTail(root, remaining, true);
            CommandHandler handler = current.commandHandler(server);
            List<String> suggestions = handler.tabComplete(context.getSource(), args);

            int lastSpace = remaining.lastIndexOf(' ');
            int offset = builder.getStart() + (lastSpace >= 0 ? lastSpace + 1 : 0);
            var offsetBuilder = builder.createOffset(offset);
            for (String candidate : suggestions) {
                offsetBuilder.suggest(candidate);
            }
            return offsetBuilder.buildFuture();
        };
        return suggestion.toBrigadier();
    }

    static String[] combineRootAndTail(String root, String tail, boolean preserveTrailingEmpty) {
        List<String> parts = new ArrayList<>();
        parts.add(root);
        if (tail != null && !tail.isEmpty()) {
            String trimmedLeading = tail.stripLeading();
            if (!trimmedLeading.isEmpty()) {
                for (String tok : trimmedLeading.split("\\s+")) {
                    if (!tok.isEmpty()) {
                        parts.add(tok);
                    }
                }
            }
            if (preserveTrailingEmpty && tail.endsWith(" ")) {
                parts.add("");
            }
        } else if (preserveTrailingEmpty) {
            parts.add("");
        }
        return parts.toArray(String[]::new);
    }

    static boolean hasAdminPermission(PermissionSetSupplier target) {
        if (target == null) {
            return false;
        }
        ServerPlayer player = target.player();
        if (player == null) {
            return true;
        }
        MinecraftServer srv = target instanceof CommandSourceStack stack ? stack.getServer() : currentServer();
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
        }
        try {
            return Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasAdminPermission(ServerPlayer player) {
        return hasAdminPermission(currentServer(), player);
    }

    static boolean hasAdminPermission(MinecraftServer srv, ServerPlayer player) {
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
        }
        try {
            return Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasWritePermission(PermissionSetSupplier target) {
        if (target == null) {
            return false;
        }
        ServerPlayer player = target.player();
        if (player == null) {
            return true;
        }
        MinecraftServer srv = target instanceof CommandSourceStack stack ? stack.getServer() : currentServer();
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, "stonyperms.write"))
                    || isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
        }
        try {
            return Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_WRITE))
                    || Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasWritePermission(ServerPlayer player) {
        return hasWritePermission(currentServer(), player);
    }

    static boolean hasWritePermission(MinecraftServer srv, ServerPlayer player) {
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, "stonyperms.write"))
                    || isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
        }
        try {
            return Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_WRITE))
                    || Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean hasNodePermission(PermissionSetSupplier target, String node) {
        if (target == null) {
            return false;
        }
        ServerPlayer player = target.player();
        if (player == null) {
            return true;
        }
        MinecraftServer srv = target instanceof CommandSourceStack stack ? stack.getServer() : currentServer();
        return hasNodePermission(srv, player, node);
    }

    static boolean hasNodePermission(ServerPlayer player, String node) {
        return hasNodePermission(currentServer(), player, node);
    }

    static boolean hasNodePermission(MinecraftServer srv, ServerPlayer player, String node) {
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        NeoForgeRuntime current = runtime;
        if (current != null) {
            if (isGranted(current.resolve(player, node))
                    || isGranted(current.resolve(player, "stonyperms.admin"))
                    || isGranted(current.resolve(player, "stonyperms.*"))) {
                return true;
            }
        }
        try {
            return Boolean.TRUE.equals(PermissionAPI.getPermission(player, PERM_ADMIN));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isGranted(Decision decision) {
        return decision != null && decision.defined() && decision.value() == Tri.TRUE;
    }

    private static boolean reload(MinecraftServer server) {
        NeoForgeRuntime old = runtime;
        try {
            NeoForgeConfig config = NeoForgeConfig.load(FMLPaths.CONFIGDIR.get());
            NeoForgeRuntime fresh = new NeoForgeRuntime(
                    config, LOGGER, FMLPaths.CONFIGDIR.get().resolve("stonyperms/data"));
            fresh.setPluginVersion(resolveModVersion());
            seedRegisteredPermissionNodes(fresh);
            fresh.start(server);
            runtime = fresh;
            if (old != null) {
                old.close();
            }
            if (config.isRemotePlainHttp()) {
                LOGGER.warn("bridge.url uses plain HTTP to a non-loopback host; prefer TLS or a private network");
            }
            return true;
        } catch (Exception error) {
            LOGGER.error("StonyPerms Java (NeoForge) reload failed: {}", error.getMessage());
            return false;
        }
    }

    private static void shutdown() {
        NeoForgeRuntime current = runtime;
        runtime = null;
        if (current != null) {
            current.close();
        }
    }

    private static void send(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }

    private static MutableComponent legacyToComponent(String legacyText) {
        MutableComponent root = Component.empty();
        for (CommandPlatform.LegacySegment seg : CommandPlatform.parseLegacySegments(legacyText)) {
            Style style = Style.EMPTY;
            ChatFormatting color = seg.colorCode() != '\0' ? ChatFormatting.getByCode(seg.colorCode()) : null;
            if (color != null) {
                style = style.withColor(color);
            }
            if (seg.bold()) style = style.withBold(true);
            if (seg.italic()) style = style.withItalic(true);
            if (seg.underlined()) style = style.withUnderlined(true);
            if (seg.strikethrough()) style = style.withStrikethrough(true);
            if (seg.obfuscated()) style = style.withObfuscated(true);
            root.append(Component.literal(seg.text()).setStyle(style));
        }
        return root;
    }

    private static void sendFormatted(CommandSourceStack source, String legacyText) {
        if (source.isPlayer()) {
            source.sendSuccess(() -> legacyToComponent(legacyText), false);
        } else {
            source.sendSuccess(() -> Component.literal(CommandPlatform.stripLegacyCodes(legacyText)), false);
        }
    }

    private static void sendClickableUrl(CommandSourceStack source, String prefix, String buttonLabel, String url, String hoverHint) {
        String safePrefix = prefix == null ? "" : prefix;
        String safeUrl = url == null ? "" : url;
        if (!source.isPlayer()) {
            String plainPrefix = CommandPlatform.stripLegacyCodes(safePrefix);
            send(source, plainPrefix.isEmpty() ? safeUrl : plainPrefix + " " + safeUrl);
            return;
        }
        try {
            URI uri = URI.create(safeUrl);
            boolean compact = CommandPlatform.isCompactUrl(safeUrl);
            String label = compact
                    ? "[" + ((buttonLabel == null || buttonLabel.isBlank()) ? "Open Link" : buttonLabel) + "]"
                    : safeUrl;
            String hint = (hoverHint == null || hoverHint.isBlank()) ? "Click to open in browser" : hoverHint;
            Style linkStyle = Style.EMPTY
                    .withColor(ChatFormatting.AQUA)
                    .withUnderlined(true)
                    .withClickEvent(new ClickEvent.OpenUrl(uri))
                    .withHoverEvent(new HoverEvent.ShowText(Component.literal(hint + "\n" + CommandPlatform.urlHoverPreview(safeUrl))));
            Style copyStyle = Style.EMPTY
                    .withColor(compact ? ChatFormatting.YELLOW : ChatFormatting.GRAY)
                    .withClickEvent(new ClickEvent.CopyToClipboard(safeUrl))
                    .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy the full URL to your clipboard")));
            MutableComponent msg = Component.empty();
            if (!safePrefix.isEmpty()) {
                msg.append(legacyToComponent(safePrefix)).append(Component.literal(" "));
            }
            msg.append(Component.literal(label).setStyle(linkStyle));
            msg.append(Component.literal(" "));
            msg.append(Component.literal(compact ? "[Copy URL]" : "[Copy]").setStyle(copyStyle));
            source.sendSuccess(() -> msg, false);
        } catch (RuntimeException ignored) {
            String plainPrefix = CommandPlatform.stripLegacyCodes(safePrefix);
            send(source, plainPrefix.isEmpty() ? safeUrl : plainPrefix + " " + safeUrl);
        }
    }

    private static void sendCommandLineComponent(
            CommandSourceStack source, String displaySyntax, String command, String description,
            boolean executeOnClick) {
        String safeSyntax = displaySyntax == null ? "" : displaySyntax;
        String safeCommand = command == null ? "" : command;
        String safeDescription = description == null ? "" : description;
        try {
            String hover = (executeOnClick ? "Click to run" : "Click to insert") + "\n" + safeCommand
                    + (safeDescription.isBlank() ? "" : "\n" + safeDescription);
            Style style = Style.EMPTY
                    .withColor(ChatFormatting.AQUA)
                    .withClickEvent(executeOnClick
                            ? new ClickEvent.RunCommand(safeCommand)
                            : new ClickEvent.SuggestCommand(safeCommand))
                    .withHoverEvent(new HoverEvent.ShowText(Component.literal(hover)));
            MutableComponent msg;
            if (safeSyntax.startsWith("Try: ")) {
                msg = Component.literal("  ")
                        .append(Component.literal("Try: ").setStyle(Style.EMPTY.withColor(ChatFormatting.GRAY)))
                        .append(Component.literal(safeSyntax.substring(5)).setStyle(style));
            } else {
                msg = Component.literal("  ").append(Component.literal(safeSyntax).setStyle(style));
            }
            if (!safeDescription.isBlank()) {
                msg.append(Component.literal(" - " + safeDescription).setStyle(Style.EMPTY.withColor(ChatFormatting.GRAY)));
            }
            source.sendSuccess(() -> msg, false);
        } catch (RuntimeException ignored) {
            send(source, safeDescription.isBlank() ? "  " + safeSyntax : "  " + safeSyntax + " - " + safeDescription);
        }
    }

    private static void sendButtonRowComponent(
            CommandSourceStack source, String prefix, List<CommandPlatform.ChatButton> buttons,
            String consoleFallback) {
        String safePrefix = prefix == null ? "" : prefix;
        try {
            MutableComponent msg = Component.empty();
            if (!safePrefix.isEmpty()) {
                msg.append(legacyToComponent(safePrefix)).append(Component.literal(" "));
            }
            for (int i = 0; i < buttons.size(); i++) {
                if (i > 0) {
                    msg.append(Component.literal(" "));
                }
                msg.append(buildChatButtonComponent(buttons.get(i)));
            }
            source.sendSuccess(() -> msg, false);
        } catch (RuntimeException ignored) {
            String plain = (consoleFallback != null && !consoleFallback.isBlank()) ? consoleFallback : safePrefix;
            send(source, CommandPlatform.stripLegacyCodes(plain));
        }
    }

    private static MutableComponent buildChatButtonComponent(CommandPlatform.ChatButton button) {
        String label = button.label() == null ? "" : button.label();
        if (button.active()) {
            return Component.literal(label).setStyle(Style.EMPTY
                    .withColor(ChatFormatting.YELLOW)
                    .withBold(true));
        }
        if (button.command() == null || button.command().isBlank()) {
            return Component.literal(label).setStyle(Style.EMPTY.withColor(ChatFormatting.DARK_GRAY));
        }
        String hover = button.hoverText() == null || button.hoverText().isBlank() ? label : button.hoverText();
        return Component.literal(label).setStyle(Style.EMPTY
                .withColor(ChatFormatting.AQUA)
                .withClickEvent(button.executeOnClick()
                        ? new ClickEvent.RunCommand(button.command())
                        : new ClickEvent.SuggestCommand(button.command()))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(hover))));
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    static record NeoForgeCommandPlatform(MinecraftServer server, NeoForgeRuntime runtime)
            implements CommandPlatform {

        @Override
        public boolean hasAdminPermission(Object sender) {
            if (sender instanceof PermissionSetSupplier supplier) {
                return StonyPermsNeoForgeMod.hasAdminPermission(supplier);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return StonyPermsNeoForgeMod.hasAdminPermission(server, player);
                }
                return ctx.entity() == null;
            }
            return false;
        }

        @Override
        public boolean hasWritePermission(Object sender) {
            if (sender instanceof PermissionSetSupplier supplier) {
                return StonyPermsNeoForgeMod.hasWritePermission(supplier);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return StonyPermsNeoForgeMod.hasWritePermission(server, player);
                }
                return ctx.entity() == null;
            }
            return false;
        }

        @Override
        public boolean hasPermission(Object sender, String node) {
            if (sender instanceof PermissionSetSupplier supplier) {
                return StonyPermsNeoForgeMod.hasNodePermission(supplier, node);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return StonyPermsNeoForgeMod.hasNodePermission(server, player, node);
                }
                return ctx.entity() == null;
            }
            return false;
        }

        @Override
        public String actorName(Object sender) {
            if (sender instanceof CommandSourceStack stack) {
                ServerPlayer player = stack.getPlayer();
                if (player != null) {
                    return player.getName().getString();
                }
                String textName = stack.getTextName();
                return (textName == null || textName.isBlank()) ? runtime.config().effectiveDefaultActor() : textName;
            }
            return runtime.config().effectiveDefaultActor();
        }

        @Override
        public void sendMessage(Object sender, String message) {
            if (!(sender instanceof CommandSourceStack stack)) {
                return;
            }
            if (server.isSameThread()) {
                send(stack, message);
            } else {
                server.execute(() -> send(stack, message));
            }
        }

        @Override
        public void sendFormatted(Object sender, String legacyFormatted) {
            if (!(sender instanceof CommandSourceStack stack) || legacyFormatted == null) {
                return;
            }
            if (server.isSameThread()) {
                StonyPermsNeoForgeMod.sendFormatted(stack, legacyFormatted);
            } else {
                server.execute(() -> StonyPermsNeoForgeMod.sendFormatted(stack, legacyFormatted));
            }
        }

        @Override
        public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
            sendUrlMessage(sender, prefix, "Open Link", url, hoverHint);
        }

        @Override
        public void sendUrlMessage(Object sender, String prefix, String buttonLabel, String url, String hoverHint) {
            if (!(sender instanceof CommandSourceStack stack)) {
                return;
            }
            if (server.isSameThread()) {
                sendClickableUrl(stack, prefix, buttonLabel, url, hoverHint);
            } else {
                server.execute(() -> sendClickableUrl(stack, prefix, buttonLabel, url, hoverHint));
            }
        }

        @Override
        public List<String> onlinePlayerNames() {
            List<String> names = new ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                names.add(p.getName().getString());
            }
            return names;
        }

        @Override
        public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
            if (nameOrUuid == null || nameOrUuid.isBlank()) {
                return Optional.empty();
            }
            ServerPlayer player = server.getPlayerList().getPlayerByName(nameOrUuid.trim());
            if (player == null) {
                try {
                    UUID uuid = UUID.fromString(nameOrUuid.trim());
                    player = server.getPlayerList().getPlayer(uuid);
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (player == null) {
                return Optional.empty();
            }
            return Optional.of(new OnlinePlayerRef(
                    player.getUUID(), player.getName().getString(), runtime.contexts(player)));
        }

        @Override
        public void requestRefreshAll() {
            runtime.refreshServerAll();
        }

        @Override
        public void requestRefreshPlayer(UUID uuid) {
            runtime.refreshByUuid(uuid);
        }

        @Override
        public boolean reload() {
            return StonyPermsNeoForgeMod.reload(server);
        }

        @Override
        public boolean reloadData(String actor) {
            return runtime.reloadData(actor);
        }

        @Override
        public String statusSummary() {
            return runtime.status();
        }

        @Override
        public Map<String, String> defaultContexts() {
            return runtime.defaultContexts();
        }

        @Override
        public List<String> collectKnownPermissions() {
            TreeSet<String> perms = new TreeSet<>(runtime.knownPermissions());
            try {
                for (PermissionNode<?> node : PermissionAPI.getRegisteredNodes()) {
                    if (node != null && node.getNodeName() != null && !node.getNodeName().isBlank()) {
                        perms.add(node.getNodeName());
                    }
                }
            } catch (RuntimeException ignored) {
            }
            return List.copyOf(perms);
        }

        @Override
        public Map<String, List<String>> collectExtraContexts() {
            Map<String, List<String>> out = new LinkedHashMap<>();
            Map<String, String> def = runtime.defaultContexts();
            if (def.containsKey("server")) {
                out.put("server", List.of(def.get("server")));
            }
            List<String> worlds = new ArrayList<>();
            for (var lvl : server.getAllLevels()) {
                worlds.add(lvl.dimension().identifier().toString());
            }
            if (!worlds.isEmpty()) {
                out.put("world", worlds);
            }
            return out;
        }

        @Override
        public boolean isPlayer(Object sender) {
            return sender instanceof CommandSourceStack stack && stack.isPlayer();
        }

        @Override
        public void sendCommandLine(
                Object sender, String displaySyntax, String command, String description, boolean executeOnClick) {
            if (!(sender instanceof CommandSourceStack stack)) {
                return;
            }
            if (!isPlayer(sender) || command == null || command.isBlank()) {
                CommandPlatform.super.sendCommandLine(sender, displaySyntax, command, description, executeOnClick);
                return;
            }
            if (server.isSameThread()) {
                sendCommandLineComponent(stack, displaySyntax, command, description, executeOnClick);
            } else {
                server.execute(() -> sendCommandLineComponent(
                        stack, displaySyntax, command, description, executeOnClick));
            }
        }

        @Override
        public void sendButtonRow(
                Object sender, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
            if (!(sender instanceof CommandSourceStack stack)) {
                return;
            }
            if (!isPlayer(sender)) {
                CommandPlatform.super.sendButtonRow(sender, prefix, buttons, consoleFallback);
                return;
            }
            if (server.isSameThread()) {
                sendButtonRowComponent(stack, prefix, buttons, consoleFallback);
            } else {
                server.execute(() -> sendButtonRowComponent(stack, prefix, buttons, consoleFallback));
            }
        }

        @Override
        public List<String> knownGroupNames() {
            LocalStonyPermsBackend local = runtime.localBackend();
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
            LocalStonyPermsBackend local = runtime.localBackend();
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
}
