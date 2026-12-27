package dev.stonyperms.paper;

import dev.stonyperms.api.StonyPermsAPI;
import net.milkbowl.vault.chat.Chat;
import net.milkbowl.vault.permission.Permission;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Isolated registrar so StonyPermsPlugin never imports Vault classes directly. */
final class VaultRegistrar {

    private VaultRegistrar() {
    }

    static Runnable register(
            Plugin plugin,
            StonyPermsAPI api,
            Function<Player, Map<String, String>> playerContexts,
            Function<String, Map<String, String>> worldContexts) {
        return register(plugin, api, playerContexts, worldContexts, uuid -> Optional.empty());
    }

    static Runnable register(
            Plugin plugin,
            StonyPermsAPI api,
            Function<Player, Map<String, String>> playerContexts,
            Function<String, Map<String, String>> worldContexts,
            Function<UUID, Optional<String>> onlineWorldLookup) {
        return register(plugin, api, playerContexts, worldContexts, onlineWorldLookup, uuid -> Optional.empty());
    }

    static Runnable register(
            Plugin plugin,
            StonyPermsAPI api,
            Function<Player, Map<String, String>> playerContexts,
            Function<String, Map<String, String>> worldContexts,
            Function<UUID, Optional<String>> onlineWorldLookup,
            Function<UUID, Optional<Map<String, String>>> onlineContextsLookup) {
        VaultPlayerLookup lookup = new VaultPlayerLookup() {
            @Override
            public Optional<UUID> findUuidByName(String name) {
                if (name == null || name.isBlank()) {
                    return Optional.empty();
                }
                Player exact = plugin.getServer().getPlayerExact(name);
                if (exact != null) {
                    return Optional.of(exact.getUniqueId());
                }
                try {
                    UUID parsed = UUID.fromString(name.trim());
                    return Optional.of(parsed);
                } catch (IllegalArgumentException ignored) {
                }
                OfflinePlayer cached = plugin.getServer().getOfflinePlayerIfCached(name);
                return cached == null ? Optional.empty() : Optional.of(cached.getUniqueId());
            }

            @Override
            public Optional<String> onlineWorld(UUID uuid) {
                return onlineWorldLookup.apply(uuid);
            }

            @Override
            public Optional<Map<String, String>> onlineContexts(UUID uuid) {
                return onlineContextsLookup.apply(uuid);
            }
        };

        StonyPermsVaultPermission perms = new StonyPermsVaultPermission(
                plugin, api, lookup, playerContexts, worldContexts);
        StonyPermsVaultChat chat = new StonyPermsVaultChat(
                perms, api, lookup, worldContexts);

        ServicesManager services = plugin.getServer().getServicesManager();
        services.register(Permission.class, perms, plugin, ServicePriority.High);
        services.register(Chat.class, chat, plugin, ServicePriority.High);

        api.fetchAllGroups().thenAccept(perms::updateGroupsCache).exceptionally(ignored -> null);
        AutoCloseable sub = api.onChangeEvent(event -> {
            String type = event.type();
            if ("group_updated".equals(type) || "group_deleted".equals(type) || "reload".equals(type)) {
                api.fetchAllGroups().thenAccept(perms::updateGroupsCache).exceptionally(ignored -> null);
            }
        });

        plugin.getLogger().info("Registered Vault Permission and Chat services");
        return () -> {
            try {
                sub.close();
            } catch (Exception ignored) {
            }
            try {
                services.unregister(Permission.class, perms);
                services.unregister(Chat.class, chat);
            } catch (RuntimeException | NoClassDefFoundError ignored) {
            }
        };
    }
}
