package dev.stonyperms.paper;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Non-blocking player UUID and online-world/context lookup abstraction for Vault integration and tests. */
@FunctionalInterface
public interface VaultPlayerLookup {
    Optional<UUID> findUuidByName(String playerName);

    default Optional<String> onlineWorld(UUID uuid) {
        return Optional.empty();
    }

    default Optional<Map<String, String>> onlineContexts(UUID uuid) {
        return Optional.empty();
    }
}
