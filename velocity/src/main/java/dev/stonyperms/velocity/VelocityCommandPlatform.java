package dev.stonyperms.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.stonyperms.core.cmd.CommandPlatform;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * {@link CommandPlatform} implementation wiring {@code CommandHandler} into Velocity's
 * {@link ProxyServer} and Adventure components.
 */
final class VelocityCommandPlatform implements CommandPlatform {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final ProxyServer proxy;
    private final StonyPermsVelocityPlugin plugin;

    VelocityCommandPlatform(ProxyServer proxy, StonyPermsVelocityPlugin plugin) {
        this.proxy = proxy;
        this.plugin = plugin;
    }

    @Override
    public boolean hasAdminPermission(Object sender) {
        if (!(sender instanceof CommandSource source)) {
            return false;
        }
        if (source instanceof ConsoleCommandSource) {
            return true;
        }
        return source.hasPermission("stonyperms.admin") || source.hasPermission("stonyperms.*");
    }

    @Override
    public boolean hasWritePermission(Object sender) {
        if (!(sender instanceof CommandSource source)) {
            return false;
        }
        if (source instanceof ConsoleCommandSource) {
            return true;
        }
        return source.hasPermission("stonyperms.write")
                || source.hasPermission("stonyperms.admin")
                || source.hasPermission("stonyperms.*");
    }

    @Override
    public String actorName(Object sender) {
        if (sender instanceof Player player) {
            return player.getUsername();
        }
        return "Console";
    }

    @Override
    public void sendMessage(Object sender, String message) {
        if (sender instanceof CommandSource source && message != null) {
            source.sendMessage(LEGACY.deserialize(message));
        }
    }

    @Override
    public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
        if (!(sender instanceof CommandSource source)) {
            return;
        }
        Component base = LEGACY.deserialize(prefix == null ? "" : prefix);
        Component link = Component.text(url, NamedTextColor.AQUA, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text(
                        hoverHint == null || hoverHint.isBlank() ? "Click to open in browser" : hoverHint,
                        NamedTextColor.GRAY)));
        source.sendMessage(base.append(Component.space()).append(link));
    }

    @Override
    public List<String> onlinePlayerNames() {
        return proxy.getAllPlayers().stream()
                .map(Player::getUsername)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    @Override
    public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
        if (nameOrUuid == null || nameOrUuid.isBlank()) {
            return Optional.empty();
        }
        String trimmed = nameOrUuid.trim();
        Optional<Player> found;
        try {
            found = proxy.getPlayer(UUID.fromString(trimmed));
        } catch (IllegalArgumentException ignored) {
            found = proxy.getPlayer(trimmed);
        }
        return found.map(p -> new OnlinePlayerRef(
                p.getUniqueId(),
                p.getUsername(),
                plugin.contextsFor(p)));
    }

    @Override
    public void requestRefreshAll() {
        plugin.refreshAllOnline();
    }

    @Override
    public void requestRefreshPlayer(UUID uuid) {
        plugin.refreshPlayerByUuid(uuid);
    }

    @Override
    public boolean reload() {
        return plugin.reloadPlugin();
    }

    @Override
    public String statusSummary() {
        return plugin.statusSummary();
    }

    @Override
    public Map<String, String> defaultContexts() {
        return Map.of();
    }

    @Override
    public List<String> collectKnownPermissions() {
        return plugin.collectKnownPermissions();
    }

    @Override
    public Map<String, List<String>> collectExtraContexts() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        TreeSet<String> servers = new TreeSet<>();
        for (RegisteredServer server : proxy.getAllServers()) {
            String name = server.getServerInfo().getName();
            if (name != null && !name.isBlank()) {
                servers.add(name);
            }
        }
        if (!servers.isEmpty()) {
            out.put("server", List.copyOf(servers));
        }
        return out;
    }
}
