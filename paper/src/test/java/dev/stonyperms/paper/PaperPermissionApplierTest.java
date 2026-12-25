package dev.stonyperms.paper;

import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaperPermissionApplierTest {

    @Test
    void setsMaterializedValuesOnOneAttachment() {
        Plugin plugin = mock(Plugin.class);
        Player player = mock(Player.class);
        PermissionAttachment attachment = mock(PermissionAttachment.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.addAttachment(plugin)).thenReturn(attachment);

        PaperPermissionApplier applier = new PaperPermissionApplier(plugin);
        applier.apply(player, Map.of("Example.Perm", true, "blocked.node", false));

        verify(attachment).setPermission("example.perm", true);
        verify(attachment).setPermission("blocked.node", false);
        verify(player).recalculatePermissions();
    }

    @Test
    void replacingASnapshotRemovesTheOldAttachment() {
        Plugin plugin = mock(Plugin.class);
        Player player = mock(Player.class);
        PermissionAttachment first = mock(PermissionAttachment.class);
        PermissionAttachment second = mock(PermissionAttachment.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.addAttachment(plugin)).thenReturn(first, second);

        PaperPermissionApplier applier = new PaperPermissionApplier(plugin);
        applier.apply(player, Map.of("a", true));
        applier.apply(player, Map.of("b", true));

        verify(first).remove();
        verify(second).setPermission("b", true);
    }

    @Test
    void emptySnapshotRemovesGrantsWithoutAddingAttachment() {
        Plugin plugin = mock(Plugin.class);
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());

        PaperPermissionApplier applier = new PaperPermissionApplier(plugin);
        applier.apply(player, Map.of());

        verify(player, never()).addAttachment(plugin);
        verify(player).recalculatePermissions();
    }

    @Test
    void realAttachmentBulkApplyRecalculatesOnlyOnceForThousandsOfNodes() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getDescription()).thenReturn(
                new PluginDescriptionFile("StonyPerms", "0.5.0", "dev.stonyperms.paper.StonyPermsPlugin"));
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        PermissionAttachment realAttachment = new PermissionAttachment(plugin, player);
        when(player.addAttachment(plugin)).thenReturn(realAttachment);

        Map<String, Boolean> bulk = new LinkedHashMap<>();
        for (int i = 0; i < 2000; i++) {
            bulk.put("Plugin.Node." + i, (i % 2) == 0);
        }

        PaperPermissionApplier applier = new PaperPermissionApplier(plugin);
        applier.apply(player, bulk);

        // Must populate all 2000 lowercased keys in one pass and recalculate ONCE (not 2000x!)
        assertEquals(2000, realAttachment.getPermissions().size());
        assertEquals(Boolean.TRUE, realAttachment.getPermissions().get("plugin.node.0"));
        assertEquals(Boolean.FALSE, realAttachment.getPermissions().get("plugin.node.1"));
        verify(player, times(1)).recalculatePermissions();
    }
}
