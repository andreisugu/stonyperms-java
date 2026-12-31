package dev.stonyperms.fabric;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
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
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionNode;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import me.lucko.fabric.api.permissions.v0.OfflineOptionRequestEvent;
import me.lucko.fabric.api.permissions.v0.OfflinePermissionCheckEvent;
import me.lucko.fabric.api.permissions.v0.OptionRequestEvent;
import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.util.TriState;
import net.fabricmc.loader.api.FabricLoader;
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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Fabric provider for fabric-permissions-api. Permission checks are answered
 * from a cached StonyPerms snapshot, so the server thread never performs
 * network I/O.
 */
public final class StonyPermsFabricMod implements ModInitializer {

    private static final List<String> CONFLICTING_MOD_IDS = List.of(
            "luckperms", "ftbranks", "permissionsex", "player-roles");

    private static final Logger LOGGER = LoggerFactory.getLogger("stonyperms-java");
    private static volatile FabricRuntime runtime;
    private static volatile String loaderName = FabricRuntime.LOADER_FABRIC;

    public static Optional<StonyPermsAPI> api() {
        FabricRuntime current = runtime;
        return current == null ? Optional.empty() : Optional.of(current.api());
    }

    @Override
    public void onInitialize() {
        FabricLoader loader = FabricLoader.getInstance();
        loaderName = FabricRuntime.detectLoaderName(loader);
        List<String> conflicts = detectConflictingMods(loader);
        if (!conflicts.isEmpty()) {
            LOGGER.warn("Detected other permissions mod(s) loaded alongside StonyPerms: {}. "
                    + "Running multiple fabric-permissions-api providers causes unpredictable permission conflicts.",
                    String.join(", ", conflicts));
        }
        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> shutdown());

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            FabricRuntime current = runtime;
            if (current != null) {
                ServerPlayer player = handler.getPlayer();
                if (current.config().isStandalone()) {
                    current.ensureAndRefreshSync(player);
                    current.snapshot(player).ifPresentOrElse(
                            snap -> FabricDisplayManager.apply(server, player, snap, current),
                            () -> {
                                if (current.isOpBypassed(server, player) || current.config().failClosed()) {
                                    FabricDisplayManager.clear(server, player.getScoreboardName());
                                }
                            });
                } else {
                    current.snapshot(player).ifPresentOrElse(
                            snap -> FabricDisplayManager.apply(server, player, snap, current),
                            () -> {
                                if (current.isOpBypassed(server, player) || current.config().failClosed()) {
                                    FabricDisplayManager.clear(server, player.getScoreboardName());
                                }
                            });
                    current.refreshAsync(player);
                }
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (server != null && !server.isStopped() && handler != null && handler.getPlayer() != null) {
                FabricDisplayManager.clear(server, handler.getPlayer().getScoreboardName());
            }
        });

        ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL.register((player, origin, destination) ->
                refreshPlayerContextChange(player));

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) ->
                refreshPlayerContextChange(newPlayer));

        StonyPermsEvents.USER_UPDATED.register((uuid, snapshot, previousRevision) -> {
            FabricRuntime current = runtime;
            if (current == null) {
                return;
            }
            MinecraftServer srv = current.server();
            if (srv == null) {
                return;
            }
            ServerPlayer online = srv.getPlayerList().getPlayer(uuid);
            if (online != null) {
                FabricDisplayManager.apply(srv, online, snapshot, current);
            }
        });

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
            FabricRuntime current = runtime;
            if (sender == null || current == null || !current.config().chatEnabled()) {
                return true;
            }
            MinecraftServer srv = current.server();
            if (srv == null || current.isOpBypassed(srv, sender)) {
                return true;
            }
            UserInfo user = current.snapshot(sender).map(Snapshot::user).orElse(null);
            Component formatted = FabricDisplayManager.formatChatMessage(
                    current.config().chatFormat(),
                    user,
                    sender.getScoreboardName(),
                    message.signedContent());
            srv.getPlayerList().broadcastSystemMessage(formatted, false);
            return false;
        });

        PermissionCheckEvent.EVENT.register((source, permission) -> {
            ServerPlayer player = player(source);
            FabricRuntime current = runtime;
            if (player == null || current == null) {
                return TriState.DEFAULT;
            }
            MinecraftServer srv = source.getServer();
            if (current.isOpBypassed(srv, player)) {
                return TriState.DEFAULT;
            }
            current.recordObservedPermission(permission);
            return FabricPermissionMapper.map(current.resolve(player, permission));
        });

        OptionRequestEvent.EVENT.register((source, key) -> {
            ServerPlayer player = player(source);
            FabricRuntime current = runtime;
            if (player == null || current == null) {
                return Optional.empty();
            }
            return current.option(player, key);
        });

        OfflinePermissionCheckEvent.EVENT.register((uuid, permission) -> {
            FabricRuntime current = runtime;
            if (current == null) {
                return CompletableFuture.completedFuture(TriState.DEFAULT);
            }
            current.recordObservedPermission(permission);
            return CompletableFuture.completedFuture(
                    FabricPermissionMapper.map(current.resolveOffline(uuid, permission)));
        });

        OfflineOptionRequestEvent.EVENT.register((uuid, key) -> {
            FabricRuntime current = runtime;
            if (current == null) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return CompletableFuture.completedFuture(current.optionOffline(uuid, key));
        });

        PermissionEvents.ON_REQUEST.register(new PermissionEvents.OnRequest() {
            @Override
            public <T> T handlePermissionRequest(PermissionContext context, PermissionNode<T> node) {
                FabricRuntime current = runtime;
                if (current == null || context == null || node == null) {
                    return null;
                }
                MinecraftServer srv = context.get(PermissionContext.SERVER);
                if (srv == null) {
                    srv = current.server();
                }
                ServerPlayer player = resolvePlayer(context, srv);
                if (player != null && current.isOpBypassed(srv, player)) {
                    return null;
                }
                return resolveFabricPermissionV1(current, context, player, node);
            }
        });

        registerCommands();
        LOGGER.info("StonyPerms Java initialized on {} (fabric-permissions-api provider)", loaderName);
    }

    /**
     * Builds candidate StonyPerms permission/meta keys for a Fabric Permission API v1 identifier.
     *
     * <p>Fabric {@code Identifier} paths commonly use {@code /} (e.g. {@code mymod:command/fly}
     * -&gt; {@code mymod.command.fly}) or {@code _}; we check slash-normalized first (matching
     * LuckPerms #4310), then slash+underscore-normalized, then raw.
     */
    static List<String> fabricV1CandidateKeys(String namespace, String path) {
        List<String> keys = new ArrayList<>(3);
        String slashNorm = namespace + "." + path.replace('/', '.');
        keys.add(slashNorm);
        String fullNorm = namespace + "." + path.replace('/', '.').replace('_', '.');
        if (!keys.contains(fullNorm)) {
            keys.add(fullNorm);
        }
        String raw = namespace + "." + path;
        if (!keys.contains(raw)) {
            keys.add(raw);
        }
        return keys;
    }

    static <T> T resolveFabricPermissionV1(
            FabricRuntime current,
            PermissionContext context,
            ServerPlayer player,
            PermissionNode<T> node) {
        List<String> candidates = fabricV1CandidateKeys(node.key().getNamespace(), node.key().getPath());
        for (String candidate : candidates) {
            current.recordObservedPermission(candidate);
        }

        Codec<T> codec = node.codec();
        if (Codec.BOOL.equals(codec)) {
            for (String candidate : candidates) {
                Decision decision = player != null
                        ? current.resolve(player, candidate)
                        : current.resolveOffline(context.uuid(), candidate);
                if (decision.defined()) {
                    try {
                        return node.cast(decision.value() == Tri.TRUE);
                    } catch (RuntimeException ignored) {
                        return null;
                    }
                }
            }
            return null;
        }

        // Non-boolean typed PermissionNode<T> (e.g. STRING, INT, custom Codec): decode from StonyPerms meta/options.
        for (String candidate : candidates) {
            Optional<String> opt = player != null
                    ? current.option(player, candidate)
                    : current.optionOffline(context.uuid(), candidate);
            if (opt.isPresent()) {
                T decoded = decodeFabricV1Meta(codec, opt.get());
                if (decoded != null) {
                    return decoded;
                }
            }
        }
        return null;
    }

    static <T> T decodeFabricV1Meta(Codec<T> codec, String rawValue) {
        if (codec == null || rawValue == null) {
            return null;
        }
        if (Codec.STRING.equals(codec)) {
            return codec.parse(JsonOps.INSTANCE, new JsonPrimitive(rawValue)).result().orElse(null);
        }
        try {
            JsonElement parsed = JsonParser.parseString(rawValue);
            Optional<T> decoded = codec.parse(JsonOps.INSTANCE, parsed).result();
            if (decoded.isPresent()) {
                return decoded.get();
            }
        } catch (RuntimeException ignored) {
            // Fall through to string primitive decode
        }
        return codec.parse(JsonOps.INSTANCE, new JsonPrimitive(rawValue)).result().orElse(null);
    }

    static List<String> detectConflictingMods(FabricLoader loader) {
        if (loader == null) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (String modId : CONFLICTING_MOD_IDS) {
            if (loader.isModLoaded(modId)) {
                found.add(modId);
            }
        }
        return found;
    }

    private static void refreshPlayerContextChange(ServerPlayer player) {
        FabricRuntime current = runtime;
        if (current == null || player == null) {
            return;
        }
        MinecraftServer srv = current.server();
        if (srv == null || srv.isStopped()) {
            return;
        }
        if (current.config().isStandalone()) {
            current.ensureAndRefreshSync(player);
            current.snapshot(player).ifPresent(
                    snap -> FabricDisplayManager.apply(srv, player, snap, current));
        } else {
            current.refreshAsync(player);
        }
    }

    private void onServerStarted(MinecraftServer server) {
        try {
            FabricConfig config = FabricConfig.load(FabricLoader.getInstance().getConfigDir());
            FabricRuntime fresh = new FabricRuntime(
                    config, LOGGER, loaderName, FabricLoader.getInstance().getConfigDir().resolve("stonyperms/data"));
            fresh.setPluginVersion(resolveModVersion());
            runtime = fresh;
            fresh.start(server);
            if (config.isStandalone()) {
                LOGGER.info("StonyPerms standalone on {} using {} (server context: {}, write={}, applyToOps={})",
                        loaderName,
                        fresh.localBackend() != null ? fresh.localBackend().manager().storage().describeTarget() : config.standalone().storageDir(),
                        config.serverName().isEmpty() ? "(none)" : config.serverName(),
                        fresh.api().isWriteEnabled(),
                        config.applyToOps());
            } else {
                LOGGER.info("StonyPerms Java on {} using {} (server context: {}, write={}, sse={}, applyToOps={})",
                        loaderName,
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
            LOGGER.error("StonyPerms Java disabled: {}", error.getMessage());
        }
    }

    private void shutdown() {
        FabricRuntime current = runtime;
        runtime = null;
        if (current != null) {
            current.close();
        }
    }

    private static void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            // Game servers register both /stonyperms and /sp in standalone and bridge modes;
            // Gate uses /spg and Velocity uses /spv so proxy commands never shadow backends.
            dispatcher.register(buildCommandTree("stonyperms"));
            dispatcher.register(buildCommandTree("sp"));
        });
    }

    private static final java.util.function.Predicate<CommandSourceStack> REQUIRE_ANY_COMMAND =
            PermissionPredicates.custom(StonyPermsFabricMod::hasAnyCommandPermission, true);

    static List<String> requiredNodesFor(String literal, boolean writeOnly) {
        return CommandPlatform.requiredNodesFor(literal, writeOnly);
    }

    private static java.util.function.Predicate<CommandSourceStack> requirementFor(
            String literal, boolean writeOnly) {
        List<String> nodes = requiredNodesFor(literal, writeOnly);
        return PermissionPredicates.custom(ctx -> hasAnyNodePermission(ctx, nodes), true);
    }

    private static boolean hasAnyCommandPermission(PermissionContext ctx) {
        return hasAnyNodePermission(ctx, CommandPlatform.COMMAND_PERMISSION_NODES);
    }

    private static boolean hasAnyNodePermission(PermissionContext ctx, List<String> nodes) {
        if (ctx == null || ctx.type() != PermissionContext.Type.PLAYER) {
            return true;
        }
        FabricRuntime current = runtime;
        MinecraftServer srv = ctx.get(PermissionContext.SERVER);
        if (srv == null && current != null) {
            srv = current.server();
        }
        ServerPlayer player = resolvePlayer(ctx, srv);
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        if (Permissions.check(player, "stonyperms.admin", false)
                || Permissions.check(player, "stonyperms.*", false)) {
            return true;
        }
        for (String node : nodes) {
            if (Permissions.check(player, node, false)) {
                return true;
            }
        }
        return false;
    }

    static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> buildCommandTree(
            String cmdLabel) {
        return Commands.literal(cmdLabel)
                .requires(REQUIRE_ANY_COMMAND)
                .executes(context -> {
                    FabricRuntime current = runtime;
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
                            FabricRuntime current = runtime;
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
                                    FabricRuntime current = runtime;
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
                                            FabricRuntime current = runtime;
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

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> sharedSubtree(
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
        FabricRuntime current = runtime;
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
            FabricRuntime current = runtime;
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

    private static String resolveModVersion() {
        return FabricLoader.getInstance().getModContainer("stonyperms")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("dev");
    }

    private static ServerPlayer resolvePlayer(PermissionContext ctx, MinecraftServer srv) {
        if (ctx.get(PermissionContext.ENTITY) instanceof ServerPlayer entityPlayer) {
            return entityPlayer;
        }
        return srv == null ? null : srv.getPlayerList().getPlayer(ctx.uuid());
    }

    private static boolean hasAdminPermission(PermissionContext ctx) {
        if (ctx == null || ctx.type() != PermissionContext.Type.PLAYER) {
            return true;
        }
        FabricRuntime current = runtime;
        MinecraftServer srv = ctx.get(PermissionContext.SERVER);
        if (srv == null && current != null) {
            srv = current.server();
        }
        ServerPlayer player = resolvePlayer(ctx, srv);
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        return Permissions.check(player, "stonyperms.admin", false)
                || Permissions.check(player, "stonyperms.*", false);
    }

    private static boolean hasWritePermission(PermissionContext ctx) {
        if (ctx == null || ctx.type() != PermissionContext.Type.PLAYER) {
            return true;
        }
        FabricRuntime current = runtime;
        MinecraftServer srv = ctx.get(PermissionContext.SERVER);
        if (srv == null && current != null) {
            srv = current.server();
        }
        ServerPlayer player = resolvePlayer(ctx, srv);
        if (player == null) {
            return false;
        }
        if (srv != null && srv.getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        return Permissions.check(player, "stonyperms.write", false)
                || Permissions.check(player, "stonyperms.admin", false)
                || Permissions.check(player, "stonyperms.*", false);
    }

    private static boolean hasAdminPermission(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return true;
        }
        if (source.getServer().getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        return Permissions.check(source, "stonyperms.admin", false)
                || Permissions.check(source, "stonyperms.*", false);
    }

    private static boolean hasWritePermission(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return true;
        }
        if (source.getServer().getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        return Permissions.check(source, "stonyperms.write", false)
                || Permissions.check(source, "stonyperms.admin", false)
                || Permissions.check(source, "stonyperms.*", false);
    }

    private static boolean hasNodePermission(CommandSourceStack source, String node) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return true;
        }
        if (source.getServer().getPlayerList().isOp(new NameAndId(player.getGameProfile()))) {
            return true;
        }
        return Permissions.check(source, node, false)
                || Permissions.check(source, "stonyperms.admin", false)
                || Permissions.check(source, "stonyperms.*", false);
    }

    private static boolean reload(MinecraftServer server) {
        FabricRuntime old = runtime;
        try {
            FabricConfig config = FabricConfig.load(FabricLoader.getInstance().getConfigDir());
            FabricRuntime fresh = new FabricRuntime(
                    config, LOGGER, loaderName, FabricLoader.getInstance().getConfigDir().resolve("stonyperms/data"));
            fresh.setPluginVersion(resolveModVersion());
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
            LOGGER.error("StonyPerms Java reload failed: {}", error.getMessage());
            return false;
        }
    }

    private static ServerPlayer player(CommandSourceStack source) {
        return source.getPlayer();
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
            java.net.URI uri = java.net.URI.create(safeUrl);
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

    static record FabricCommandPlatform(MinecraftServer server, FabricRuntime runtime)
            implements CommandPlatform {

        @Override
        public boolean hasAdminPermission(Object sender) {
            if (sender instanceof CommandSourceStack stack) {
                return StonyPermsFabricMod.hasAdminPermission(stack);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return server.getPlayerList().isOp(new NameAndId(player.getGameProfile()))
                            || Permissions.check(player, "stonyperms.admin", false)
                            || Permissions.check(player, "stonyperms.*", false);
                }
                return true;
            }
            return false;
        }

        @Override
        public boolean hasWritePermission(Object sender) {
            if (sender instanceof CommandSourceStack stack) {
                return StonyPermsFabricMod.hasWritePermission(stack);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return server.getPlayerList().isOp(new NameAndId(player.getGameProfile()))
                            || Permissions.check(player, "stonyperms.write", false)
                            || Permissions.check(player, "stonyperms.admin", false)
                            || Permissions.check(player, "stonyperms.*", false);
                }
                return true;
            }
            return false;
        }

        @Override
        public boolean hasPermission(Object sender, String node) {
            if (sender instanceof CommandSourceStack stack) {
                return StonyPermsFabricMod.hasNodePermission(stack, node);
            }
            if (sender instanceof SuggestionContext ctx) {
                if (ctx.entity() instanceof ServerPlayer player) {
                    return server.getPlayerList().isOp(new NameAndId(player.getGameProfile()))
                            || Permissions.check(player, node, false)
                            || Permissions.check(player, "stonyperms.admin", false)
                            || Permissions.check(player, "stonyperms.*", false);
                }
                return true;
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
                StonyPermsFabricMod.sendFormatted(stack, legacyFormatted);
            } else {
                server.execute(() -> StonyPermsFabricMod.sendFormatted(stack, legacyFormatted));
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
            return StonyPermsFabricMod.reload(server);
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
        public java.util.Map<String, String> defaultContexts() {
            return runtime.defaultContexts();
        }

        @Override
        public List<String> collectKnownPermissions() {
            return runtime.knownPermissions();
        }

        @Override
        public java.util.Map<String, List<String>> collectExtraContexts() {
            java.util.Map<String, List<String>> out = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> def = runtime.defaultContexts();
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
