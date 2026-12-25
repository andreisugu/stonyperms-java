package dev.stonyperms.neoforge;

import dev.stonyperms.core.Decision;
import dev.stonyperms.core.Tri;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSetSupplier;
import net.neoforged.neoforge.server.permission.handler.IPermissionHandler;
import net.neoforged.neoforge.server.permission.nodes.PermissionDynamicContext;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionType;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * NeoForge {@link IPermissionHandler} backed by StonyPerms snapshots.
 *
 * <p>Activated by setting {@code permissionHandler = "stonyperms:handler"} in NeoForge's server
 * configuration ({@code config/neoforge-synced.toml}). Supports {@code BOOLEAN}, {@code STRING},
 * {@code INTEGER}, and {@code COMPONENT} permission nodes, dynamic contexts, OP bypass, and
 * clean fallback to each node's default resolver when StonyPerms evaluates {@code UNDEFINED}.
 */
public final class StonyPermsPermissionHandler implements IPermissionHandler {

    public static final Identifier IDENTIFIER = Identifier.fromNamespaceAndPath("stonyperms", "handler");

    private final Set<PermissionNode<?>> registeredNodes;
    private final Supplier<NeoForgeRuntime> runtimeSupplier;

    public StonyPermsPermissionHandler(Collection<PermissionNode<?>> permissions) {
        this(permissions, StonyPermsNeoForgeMod::currentRuntime);
    }

    StonyPermsPermissionHandler(
            Collection<PermissionNode<?>> permissions,
            Supplier<NeoForgeRuntime> runtimeSupplier) {
        Set<PermissionNode<?>> copy = new LinkedHashSet<>();
        if (permissions != null) {
            copy.addAll(permissions);
        }
        this.registeredNodes = Collections.unmodifiableSet(copy);
        this.runtimeSupplier = runtimeSupplier;
    }

    @Override
    public Identifier getIdentifier() {
        return IDENTIFIER;
    }

    @Override
    public Set<PermissionNode<?>> getRegisteredNodes() {
        return registeredNodes;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getPermission(
            PermissionSetSupplier target,
            PermissionNode<T> node,
            PermissionDynamicContext<?>... context) {
        ServerPlayer player = target == null ? null : target.player();
        NeoForgeRuntime current = runtimeSupplier.get();
        if (current == null || player == null || node == null) {
            return defaultResolve(target, player != null ? player.getUUID() : null, node, context);
        }

        MinecraftServer srv = current.server();
        if (srv != null && current.isOpBypassed(srv, player)) {
            return defaultResolve(target, player.getUUID(), node, context);
        }

        String nodeName = node.getNodeName();
        current.recordObservedPermission(nodeName);
        Map<String, String> dynamicContexts = extractDynamicContexts(context);

        PermissionType<T> type = node.getType();
        if (type == PermissionTypes.BOOLEAN) {
            Decision decision = current.resolve(player, nodeName, dynamicContexts);
            if (decision.defined()) {
                return (T) Boolean.valueOf(decision.value() == Tri.TRUE);
            }
            return defaultResolve(target, player.getUUID(), node, context);
        }

        Optional<String> option = current.option(player, nodeName, dynamicContexts);
        if (option.isPresent()) {
            T parsed = parseOption(type, option.get());
            if (parsed != null) {
                return parsed;
            }
        }
        return defaultResolve(target, player.getUUID(), node, context);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getOfflinePermission(
            UUID player,
            PermissionNode<T> node,
            PermissionDynamicContext<?>... context) {
        NeoForgeRuntime current = runtimeSupplier.get();
        if (current == null || player == null || node == null) {
            return defaultResolve(null, player, node, context);
        }

        String nodeName = node.getNodeName();
        current.recordObservedPermission(nodeName);
        Map<String, String> dynamicContexts = extractDynamicContexts(context);

        PermissionType<T> type = node.getType();
        if (type == PermissionTypes.BOOLEAN) {
            Decision decision = current.resolveOffline(player, nodeName, dynamicContexts);
            if (decision.defined()) {
                return (T) Boolean.valueOf(decision.value() == Tri.TRUE);
            }
            return defaultResolve(null, player, node, context);
        }

        Optional<String> option = current.optionOffline(player, nodeName, dynamicContexts);
        if (option.isPresent()) {
            T parsed = parseOption(type, option.get());
            if (parsed != null) {
                return parsed;
            }
        }
        return defaultResolve(null, player, node, context);
    }

    @SuppressWarnings("unchecked")
    static <T> T parseOption(PermissionType<T> type, String raw) {
        if (raw == null) {
            return null;
        }
        if (type == PermissionTypes.STRING) {
            return (T) raw;
        }
        if (type == PermissionTypes.INTEGER) {
            try {
                return (T) Integer.valueOf(raw.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (type == PermissionTypes.COMPONENT) {
            Component component = NeoForgeLegacyText.parse(raw);
            return (T) component;
        }
        return null;
    }

    static Map<String, String> extractDynamicContexts(PermissionDynamicContext<?>... contexts) {
        if (contexts == null || contexts.length == 0) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (PermissionDynamicContext<?> ctx : contexts) {
            if (ctx == null || ctx.getDynamic() == null) {
                continue;
            }
            String key = ctx.getDynamic().name();
            String value = ctx.getSerializedValue();
            if (key != null && !key.isBlank() && value != null && !value.isBlank()) {
                out.put(key, value);
            }
        }
        return out;
    }

    private static <T> T defaultResolve(
            PermissionSetSupplier target,
            UUID uuid,
            PermissionNode<T> node,
            PermissionDynamicContext<?>... context) {
        return node.getDefaultResolver().resolve(target, uuid, context);
    }
}
