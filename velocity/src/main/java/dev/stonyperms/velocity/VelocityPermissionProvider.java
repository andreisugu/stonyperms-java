package dev.stonyperms.velocity;

import com.velocitypowered.api.permission.PermissionFunction;
import com.velocitypowered.api.permission.PermissionProvider;
import com.velocitypowered.api.permission.PermissionSubject;
import com.velocitypowered.api.permission.Tristate;
import com.velocitypowered.api.proxy.Player;
import dev.stonyperms.core.Decision;
import dev.stonyperms.core.Tri;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Velocity {@link PermissionProvider} bridging on-demand {@link PermissionFunction}
 * checks directly into StonyPerms' live {@code PermissionService}.
 *
 * <p>Non-player subjects (such as Velocity's console) delegate cleanly to Velocity's
 * original provider so console administration always keeps full permissions.
 */
final class VelocityPermissionProvider implements PermissionProvider {

    @FunctionalInterface
    interface Resolver {
        Decision resolve(Player player, String permission);
    }

    private final PermissionProvider fallback;
    private final Resolver resolver;
    private final Consumer<String> permissionObserver;

    VelocityPermissionProvider(
            PermissionProvider fallback,
            Resolver resolver,
            Consumer<String> permissionObserver) {
        this.fallback = fallback;
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.permissionObserver = permissionObserver == null ? ignored -> {} : permissionObserver;
    }

    @Override
    public PermissionFunction createFunction(PermissionSubject subject) {
        if (!(subject instanceof Player player)) {
            return fallback != null ? fallback.createFunction(subject) : PermissionFunction.ALWAYS_TRUE;
        }
        return permission -> {
            if (permission == null || permission.isBlank()) {
                return Tristate.UNDEFINED;
            }
            permissionObserver.accept(permission);
            Decision decision = resolver.resolve(player, permission);
            if (decision == null) {
                return Tristate.UNDEFINED;
            }
            return mapTri(decision.value());
        };
    }

    static Tristate mapTri(Tri value) {
        if (value == null) {
            return Tristate.UNDEFINED;
        }
        return switch (value) {
            case TRUE -> Tristate.TRUE;
            case FALSE -> Tristate.FALSE;
            case UNDEFINED -> Tristate.UNDEFINED;
        };
    }

    static Map<String, String> contextsFor(Player player, boolean applyServerContexts) {
        if (!applyServerContexts || player == null) {
            return Map.of();
        }
        return player.getCurrentServer()
                .map(conn -> conn.getServerInfo().getName())
                .filter(name -> name != null && !name.isBlank())
                .map(name -> Map.of("server", name))
                .orElse(Map.of());
    }
}
