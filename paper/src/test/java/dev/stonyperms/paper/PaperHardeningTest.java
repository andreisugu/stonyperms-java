package dev.stonyperms.paper;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperHardeningTest {

    @Test
    void quitListenerRunsAtMonitorSoOtherPluginsKeepPermissionsOnQuit() throws NoSuchMethodException {
        Method onQuit = StonyPermsPlugin.class.getMethod("onQuit", PlayerQuitEvent.class);
        EventHandler handler = onQuit.getAnnotation(EventHandler.class);
        assertNotNull(handler);
        assertEquals(EventPriority.MONITOR, handler.priority());
    }

    @Test
    void gameModeChangeListenerRefreshesContextsAtMonitor() throws NoSuchMethodException {
        Method onGameModeChange = StonyPermsPlugin.class.getMethod(
                "onGameModeChange", PlayerGameModeChangeEvent.class);
        EventHandler handler = onGameModeChange.getAnnotation(EventHandler.class);
        assertNotNull(handler);
        assertEquals(EventPriority.MONITOR, handler.priority());
        assertTrue(handler.ignoreCancelled());
    }

    @Test
    void pluginEnableListenerExistsForLateVaultAndPapiLoading() throws NoSuchMethodException {
        Method onPluginEnable = StonyPermsPlugin.class.getMethod("onPluginEnable", PluginEnableEvent.class);
        assertNotNull(onPluginEnable.getAnnotation(EventHandler.class));
    }

    @Test
    void detectsVaultAndVaultUnlockedProviders() {
        assertTrue(StonyPermsPlugin.providesPlugin("Vault", List.of(), "Vault"));
        assertTrue(StonyPermsPlugin.providesPlugin("VaultUnlocked", List.of("Vault"), "Vault"));
        assertTrue(StonyPermsPlugin.providesPlugin("VaultUnlocked", List.of("vault"), "Vault"));
        assertFalse(StonyPermsPlugin.providesPlugin("Essentials", List.of(), "Vault"));
    }

    @Test
    void detectsConflictingPermissionPluginsCaseInsensitively() {
        List<String> conflicts = StonyPermsPlugin.detectConflictingPlugins(
                List.of("Vault", "LuckPerms", "PlaceholderAPI", "PermissionsEx"));
        assertEquals(List.of("LuckPerms", "PermissionsEx"), conflicts);
        assertTrue(StonyPermsPlugin.detectConflictingPlugins(List.of("Vault", "PlaceholderAPI")).isEmpty());
    }
}
