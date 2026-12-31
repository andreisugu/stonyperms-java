package dev.stonyperms.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.cmd.CommandPlatform;
import dev.stonyperms.core.local.LocalStonyPermsBackend;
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
    public boolean hasPermission(Object sender, String node) {
        if (!(sender instanceof CommandSource source)) {
            return false;
        }
        if (source instanceof ConsoleCommandSource) {
            return true;
        }
        return source.hasPermission(node)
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
            source.sendMessage(Component.text(message));
        }
    }

    @Override
    public void sendFormatted(Object sender, String legacyFormatted) {
        if (sender instanceof CommandSource source && legacyFormatted != null) {
            Component comp = (source instanceof Player)
                    ? LEGACY.deserialize(legacyFormatted)
                    : Component.text(CommandPlatform.stripLegacyCodes(legacyFormatted));
            source.sendMessage(comp);
        }
    }

    @Override
    public void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
        sendUrlMessage(sender, prefix, "Open Link", url, hoverHint);
    }

    @Override
    public void sendUrlMessage(Object sender, String prefix, String buttonLabel, String url, String hoverHint) {
        if (!(sender instanceof CommandSource source)) {
            return;
        }
        source.sendMessage(buildUrlComponent(source instanceof Player, prefix, buttonLabel, url, hoverHint));
    }

    static Component buildUrlComponent(boolean isPlayer, String prefix, String buttonLabel, String url, String hoverHint) {
        String safePrefix = prefix == null ? "" : prefix;
        String safeUrl = url == null ? "" : url;
        if (!isPlayer) {
            String plainPrefix = CommandPlatform.stripLegacyCodes(safePrefix);
            return Component.text(plainPrefix.isEmpty() ? safeUrl : plainPrefix + " " + safeUrl);
        }
        Component base = LEGACY.deserialize(safePrefix);
        String hint = (hoverHint == null || hoverHint.isBlank()) ? "Click to open in browser" : hoverHint;
        boolean compact = CommandPlatform.isCompactUrl(safeUrl);
        String label = compact
                ? "[" + ((buttonLabel == null || buttonLabel.isBlank()) ? "Open Link" : buttonLabel) + "]"
                : safeUrl;
        Component openHover = Component.text(hint, NamedTextColor.YELLOW)
                .append(Component.newline())
                .append(Component.text(CommandPlatform.urlHoverPreview(safeUrl), NamedTextColor.GRAY));
        Component link = Component.text(label, NamedTextColor.AQUA, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(safeUrl))
                .hoverEvent(HoverEvent.showText(openHover));
        Component copyBtn = Component.text(compact ? "[Copy URL]" : "[Copy]",
                        compact ? NamedTextColor.YELLOW : NamedTextColor.GRAY)
                .clickEvent(ClickEvent.copyToClipboard(safeUrl))
                .hoverEvent(HoverEvent.showText(Component.text("Click to copy the full URL to your clipboard", NamedTextColor.GRAY)));
        return base.append(Component.space()).append(link).append(Component.space()).append(copyBtn);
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
    public boolean reloadData(String actor) {
        return plugin.reloadData(actor);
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
        return plugin.collectKnownPermissionsWithCatalog();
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

    @Override
    public boolean isPlayer(Object sender) {
        return sender instanceof Player;
    }

    @Override
    public void sendCommandLine(
            Object sender, String displaySyntax, String command, String description, boolean executeOnClick) {
        if (!(sender instanceof CommandSource source)) {
            return;
        }
        if (!isPlayer(sender) || command == null || command.isBlank()) {
            String safeSyntax = displaySyntax == null ? "" : displaySyntax;
            String plain = (description == null || description.isBlank())
                    ? "  " + safeSyntax
                    : "  " + safeSyntax + " - " + description;
            source.sendMessage(Component.text(plain));
            return;
        }
        source.sendMessage(buildCommandLineComponent(true, displaySyntax, command, description, executeOnClick));
    }

    @Override
    public void sendButtonRow(
            Object sender, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
        if (!(sender instanceof CommandSource source)) {
            return;
        }
        if (!isPlayer(sender)) {
            String plain = (consoleFallback != null && !consoleFallback.isBlank())
                    ? consoleFallback
                    : (prefix == null ? "" : prefix);
            String stripped = CommandPlatform.stripLegacyCodes(plain);
            if (!stripped.isBlank()) {
                source.sendMessage(Component.text(stripped));
            }
            return;
        }
        source.sendMessage(buildButtonRowComponent(true, prefix, buttons, consoleFallback));
    }

    /**
     * Builds a clickable help/example line for players; plain text for console. Syntax and
     * description are built with {@link Component#text} plus explicit colors (never legacy
     * deserialization) so literal {@code &a}/{@code &e}/{@code &6} codes inside command examples
     * (e.g. {@code setprefix 100 "&a[VIP] "}) are never eaten on either path.
     */
    static Component buildCommandLineComponent(
            boolean isPlayer, String displaySyntax, String command, String description, boolean executeOnClick) {
        String safeSyntax = displaySyntax == null ? "" : displaySyntax;
        String safeCommand = command == null ? "" : command;
        String safeDescription = description == null ? "" : description;
        if (!isPlayer || safeCommand.isBlank()) {
            String plain = safeDescription.isBlank() ? safeSyntax : safeSyntax + " - " + safeDescription;
            return Component.text(plain);
        }
        Component hover = Component.text(executeOnClick ? "Click to run" : "Click to insert", NamedTextColor.YELLOW)
                .append(Component.newline())
                .append(Component.text(safeCommand, NamedTextColor.GRAY));
        if (!safeDescription.isBlank()) {
            hover = hover.append(Component.newline()).append(Component.text(safeDescription, NamedTextColor.GRAY));
        }
        Component line;
        if (safeSyntax.startsWith("Try: ")) {
            line = Component.text("  ")
                    .append(Component.text("Try: ", NamedTextColor.GRAY))
                    .append(Component.text(safeSyntax.substring(5), NamedTextColor.AQUA)
                            .clickEvent(executeOnClick ? ClickEvent.runCommand(safeCommand) : ClickEvent.suggestCommand(safeCommand))
                            .hoverEvent(HoverEvent.showText(hover)));
        } else {
            line = Component.text("  ").append(Component.text(safeSyntax, NamedTextColor.AQUA)
                    .clickEvent(executeOnClick ? ClickEvent.runCommand(safeCommand) : ClickEvent.suggestCommand(safeCommand))
                    .hoverEvent(HoverEvent.showText(hover)));
        }
        if (safeDescription.isBlank()) {
            return line;
        }
        return line.append(Component.text(" - " + safeDescription, NamedTextColor.GRAY));
    }

    /** Builds an inline button row (topic strip, pagination, confirm bar) for players; plain text for console. */
    static Component buildButtonRowComponent(
            boolean isPlayer, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
        String safePrefix = prefix == null ? "" : prefix;
        if (!isPlayer || buttons == null || buttons.isEmpty()) {
            String plain = (consoleFallback != null && !consoleFallback.isBlank()) ? consoleFallback : safePrefix;
            return Component.text(CommandPlatform.stripLegacyCodes(plain));
        }
        Component row = safePrefix.isBlank()
                ? Component.empty()
                : LEGACY.deserialize(safePrefix).append(Component.space());
        for (int i = 0; i < buttons.size(); i++) {
            if (i > 0) {
                row = row.append(Component.space());
            }
            row = row.append(buildChatButtonComponent(buttons.get(i)));
        }
        return row;
    }

    private static Component buildChatButtonComponent(CommandPlatform.ChatButton button) {
        String label = button.label() == null ? "" : button.label();
        if (button.active()) {
            return LEGACY.deserialize(label)
                    .colorIfAbsent(NamedTextColor.YELLOW)
                    .decoration(TextDecoration.BOLD, true);
        }
        if (button.command() == null || button.command().isBlank()) {
            return LEGACY.deserialize(label).colorIfAbsent(NamedTextColor.DARK_GRAY);
        }
        String hover = button.hoverText() == null || button.hoverText().isBlank() ? label : button.hoverText();
        return LEGACY.deserialize(label)
                .colorIfAbsent(NamedTextColor.AQUA)
                .clickEvent(button.executeOnClick()
                        ? ClickEvent.runCommand(button.command())
                        : ClickEvent.suggestCommand(button.command()))
                .hoverEvent(HoverEvent.showText(Component.text(hover, NamedTextColor.GRAY)));
    }

    @Override
    public List<String> knownGroupNames() {
        LocalStonyPermsBackend local = plugin.standaloneBackend();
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
        LocalStonyPermsBackend local = plugin.standaloneBackend();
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
