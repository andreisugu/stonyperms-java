package dev.stonyperms.paper;

import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Field;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Owns one PermissionAttachment per player. Materialized concrete values are
 * used instead of wildcard strings because Bukkit does not expand wildcards.
 *
 * <p>Bukkit's {@link PermissionAttachment#setPermission(String, boolean)} triggers a full
 * {@code permissible.recalculatePermissions()} rebuild on every single key, which is O(N^2)
 * when large plugins (EssentialsX, WorldEdit, WorldGuard, etc.) register thousands of nodes.
 * On real attachments we populate the backing map in one O(N) pass and call
 * {@code player.recalculatePermissions()} once at the end, falling back to
 * {@code setPermission} when the backing field is unavailable (e.g. Mockito mocks).</p>
 */
public final class PaperPermissionApplier {

    private static final Field ATTACHMENT_PERMISSIONS_FIELD = resolvePermissionsField();

    private final Plugin plugin;
    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();

    public PaperPermissionApplier(Plugin plugin) {
        this.plugin = plugin;
    }

    public void apply(Player player, Map<String, Boolean> values) {
        clear(player);
        if (values == null || values.isEmpty()) {
            player.recalculatePermissions();
            return;
        }

        PermissionAttachment attachment = player.addAttachment(plugin);
        if (attachment == null) {
            return;
        }
        Map<String, Boolean> backing = backingPermissionsMap(attachment);
        if (backing != null) {
            for (Map.Entry<String, Boolean> entry : values.entrySet()) {
                backing.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
            }
        } else {
            for (Map.Entry<String, Boolean> entry : values.entrySet()) {
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                attachment.setPermission(key, entry.getValue());
            }
        }
        attachments.put(player.getUniqueId(), attachment);
        player.recalculatePermissions();
    }

    public void clear(Player player) {
        PermissionAttachment old = attachments.remove(player.getUniqueId());
        if (old == null) {
            return;
        }
        try {
            old.remove();
        } catch (RuntimeException ignored) {
            // The attachment may already have been removed by the server.
        }
        player.recalculatePermissions();
    }

    public void clearAll() {
        attachments.clear();
    }

    public int size() {
        return attachments.size();
    }

    private static Field resolvePermissionsField() {
        try {
            Field field = PermissionAttachment.class.getDeclaredField("permissions");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Boolean> backingPermissionsMap(PermissionAttachment attachment) {
        if (ATTACHMENT_PERMISSIONS_FIELD == null) {
            return null;
        }
        try {
            Object raw = ATTACHMENT_PERMISSIONS_FIELD.get(attachment);
            if (raw instanceof Map<?, ?>) {
                return (Map<String, Boolean>) raw;
            }
        } catch (IllegalAccessException | RuntimeException ignored) {
        }
        return null;
    }
}
