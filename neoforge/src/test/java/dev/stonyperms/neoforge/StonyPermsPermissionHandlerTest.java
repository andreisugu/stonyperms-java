package dev.stonyperms.neoforge;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.server.permission.nodes.PermissionDynamicContextKey;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StonyPermsPermissionHandlerTest {

    @Test
    void identifierMatchesExpectedNamespaceAndPath() {
        assertEquals(Identifier.fromNamespaceAndPath("stonyperms", "handler"), StonyPermsPermissionHandler.IDENTIFIER);
    }

    @Test
    void resolvesOfflineBooleanStringIntegerComponentAndDynamicContexts(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "standalone",
                  "serverName": "modded",
                  "failClosed": false,
                  "standalone": {
                    "storageType": "json",
                    "storageDir": "data"
                  }
                }
                """, StandardCharsets.UTF_8);

        NeoForgeConfig config = NeoForgeConfig.load(dir, null, null);
        try (NeoForgeRuntime runtime = new NeoForgeRuntime(config, LoggerFactory.getLogger("test"))) {
            UUID playerId = UUID.randomUUID();
            String idStr = playerId.toString();
            var backend = runtime.localBackend();
            backend.ensureOnlineUser(playerId, "Steve", "test");
            backend.setPermission(idStr, "example.fly", true, 0L, 0L, Map.of(), null, "test", null);
            backend.setPermission(idStr, "example.nuke", false, 0L, 0L, Map.of(), null, "test", null);
            backend.setPermission(idStr, "example.region_build", true, 0L, 0L, Map.of("region", "spawn"), null, "test", null);
            backend.setMeta(idStr, "example.title", "&6Builder", 0L, 0L, Map.of(), null, "test", null);
            backend.setMeta(idStr, "example.homes", "5", 0L, 0L, Map.of(), null, "test", null);

            PermissionDynamicContextKey<String> regionKey =
                    new PermissionDynamicContextKey<>(String.class, "region", s -> s);

            PermissionNode<Boolean> flyNode = new PermissionNode<>(
                    "example", "fly", PermissionTypes.BOOLEAN, (t, u, c) -> false);
            PermissionNode<Boolean> nukeNode = new PermissionNode<>(
                    "example", "nuke", PermissionTypes.BOOLEAN, (t, u, c) -> true);
            PermissionNode<Boolean> fallbackNode = new PermissionNode<>(
                    "example", "unset", PermissionTypes.BOOLEAN, (t, u, c) -> true);
            PermissionNode<Boolean> regionNode = new PermissionNode<>(
                    "example", "region_build", PermissionTypes.BOOLEAN, (t, u, c) -> false, regionKey);
            PermissionNode<String> titleNode = new PermissionNode<>(
                    "example", "title", PermissionTypes.STRING, (t, u, c) -> "Default");
            PermissionNode<Integer> homesNode = new PermissionNode<>(
                    "example", "homes", PermissionTypes.INTEGER, (t, u, c) -> 1);
            PermissionNode<Component> titleCompNode = new PermissionNode<>(
                    "example", "title", PermissionTypes.COMPONENT, (t, u, c) -> Component.literal("Fallback"));

            StonyPermsPermissionHandler handler = new StonyPermsPermissionHandler(
                    List.of(flyNode, nukeNode, fallbackNode, regionNode, titleNode, homesNode, titleCompNode),
                    () -> runtime);

            assertEquals(7, handler.getRegisteredNodes().size());
            assertTrue(handler.getOfflinePermission(playerId, flyNode));
            assertFalse(handler.getOfflinePermission(playerId, nukeNode));
            assertTrue(handler.getOfflinePermission(playerId, fallbackNode));
            assertTrue(handler.getOfflinePermission(playerId, regionNode, regionKey.createContext("spawn")));
            assertFalse(handler.getOfflinePermission(playerId, regionNode, regionKey.createContext("wild")));
            assertEquals("&6Builder", handler.getOfflinePermission(playerId, titleNode));
            assertEquals(5, handler.getOfflinePermission(playerId, homesNode));
            assertEquals("Builder", handler.getOfflinePermission(playerId, titleCompNode).getString());
            assertTrue(runtime.knownPermissions().contains("example.fly"));
        }
    }

    @Test
    void delegatesToDefaultResolverWhenRuntimeIsUnavailable() {
        PermissionNode<Boolean> node = new PermissionNode<>(
                "example", "default_true", PermissionTypes.BOOLEAN, (t, u, c) -> true);
        StonyPermsPermissionHandler handler = new StonyPermsPermissionHandler(List.of(node), () -> null);

        assertTrue(handler.getOfflinePermission(UUID.randomUUID(), node));
        assertTrue(handler.getPermission(null, node));
    }
}
