package dev.stonyperms.core.cmd;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Platform abstraction consumed by {@link CommandHandler}. */
public interface CommandPlatform {

    record OnlinePlayerRef(UUID uuid, String name, Map<String, String> contexts) {
    }

    boolean hasAdminPermission(Object sender);

    boolean hasWritePermission(Object sender);

    /** Gate-compatible command nodes; holding any one admits the root command tree. */
    List<String> COMMAND_PERMISSION_NODES = List.of(
            "stonyperms.write",
            "stonyperms.admin",
            "stonyperms.use",
            "stonyperms.info",
            "stonyperms.sync",
            "stonyperms.check",
            "stonyperms.verbose",
            "stonyperms.user",
            "stonyperms.group",
            "stonyperms.track",
            "stonyperms.log",
            "stonyperms.log.notify",
            "stonyperms.listgroups",
            "stonyperms.creategroup",
            "stonyperms.deletegroup",
            "stonyperms.listtracks",
            "stonyperms.createtrack",
            "stonyperms.deletetrack",
            "stonyperms.editor",
            "stonyperms.applyedits",
            "stonyperms.tree",
            "stonyperms.search",
            "stonyperms.bulkupdate",
            "stonyperms.export",
            "stonyperms.import");

    /** Maps a command literal to the node list accepted by Gate and the shared handler. */
    static List<String> requiredNodesFor(String literal, boolean writeOnly) {
        return switch (literal) {
            case "status", "info", "health", "refresh" -> List.of("stonyperms.info", "stonyperms.write");
            case "check" -> List.of("stonyperms.check", "stonyperms.write");
            case "help", "?" -> List.of("stonyperms.use", "stonyperms.write");
            case "reload", "reloadconfig", "sync", "networksync" -> List.of("stonyperms.sync");
            case "search" -> List.of("stonyperms.search", "stonyperms.write");
            case "creategroup" -> List.of("stonyperms.creategroup", "stonyperms.group", "stonyperms.write");
            case "deletegroup" -> List.of("stonyperms.deletegroup", "stonyperms.group", "stonyperms.write");
            case "listgroups", "groups" -> List.of("stonyperms.listgroups", "stonyperms.group", "stonyperms.write");
            case "createtrack" -> List.of("stonyperms.createtrack", "stonyperms.track", "stonyperms.write");
            case "deletetrack" -> List.of("stonyperms.deletetrack", "stonyperms.track", "stonyperms.write");
            case "listtracks", "tracks" -> List.of("stonyperms.listtracks", "stonyperms.track", "stonyperms.write");
            case "bulkupdate" -> List.of("stonyperms.bulkupdate", "stonyperms.write");
            case "user", "u" -> List.of("stonyperms.user", "stonyperms.write");
            case "group", "g" -> List.of("stonyperms.group", "stonyperms.write");
            case "track", "t" -> List.of("stonyperms.track", "stonyperms.write");
            case "log", "logs", "history" -> List.of("stonyperms.log");
            case "editor", "ed" -> List.of("stonyperms.editor", "stonyperms.write");
            case "applyedits", "applyedit" -> List.of("stonyperms.applyedits", "stonyperms.write");
            case "tree" -> List.of("stonyperms.tree", "stonyperms.write");
            case "verbose", "v" -> List.of("stonyperms.verbose", "stonyperms.write");
            case "export" -> List.of("stonyperms.export");
            case "import" -> List.of("stonyperms.import");
            default -> writeOnly
                    ? List.of("stonyperms.write")
                    : List.of("stonyperms.use", "stonyperms.write");
        };
    }

    /**
     * Returns whether the sender holds a specific permission node
     * (for example {@code stonyperms.info} or {@code stonyperms.check}).
     * Admin and {@code stonyperms.*} grants satisfy every node.
     */
    default boolean hasPermission(Object sender, String node) {
        if (node == null || node.isBlank()) {
            return false;
        }
        if ("stonyperms.admin".equals(node)) {
            return hasAdminPermission(sender);
        }
        if ("stonyperms.write".equals(node)
                || "stonyperms.admin".equals(node)) {
            return hasWritePermission(sender);
        }
        return hasAdminPermission(sender);
    }

    String actorName(Object sender);

    /** Canonical brand prefix matching Gate and Pumpkin single-line messages. */
    String PREFIX = "&6[SP]&r ";

    /** Horizontal divider matching Gate and Pumpkin card layouts. */
    static String separator() {
        return "&8----------------------------------------&r";
    }

    /** Centered header bar matching Gate's ~48-char Minecraft chat width. */
    static String header(String title) {
        String safe = title == null ? "" : title;
        int visible = stripLegacyCodes(safe).length();
        int pad = Math.clamp((48 - visible - 2) / 2, 3, 8);
        String bars = "=".repeat(pad);
        return "&b" + bars + " &e&l" + safe + " &b" + bars + "&r";
    }

    /** Subsection header matching Gate's card chrome. */
    static String subHeader(String title) {
        return "&3> &b&l" + (title == null ? "" : title) + ":&r";
    }

    /** Colored boolean value matching Gate's palette. */
    static String formatBool(boolean value) {
        return value ? "&atrue&r" : "&cfalse&r";
    }

    /** Strips legacy {@code &x} / {@code §x} formatting codes for plain console & test output. */
    static String stripLegacyCodes(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if ((ch == '&' || ch == '\u00A7') && i + 1 < input.length()) {
                char code = Character.toLowerCase(input.charAt(i + 1));
                if ((code >= '0' && code <= '9')
                        || (code >= 'a' && code <= 'f')
                        || (code >= 'k' && code <= 'o')
                        || code == 'r') {
                    i++;
                    continue;
                }
            }
            sb.append(ch);
        }
        return sb.toString();
    }

    /** One contiguous styled run produced by {@link #parseLegacySegments(String)}. */
    record LegacySegment(
            String text,
            char colorCode,
            boolean bold,
            boolean italic,
            boolean underlined,
            boolean strikethrough,
            boolean obfuscated) {
    }

    /** Parses legacy {@code &x} codes into styled text runs for vanilla Component builders. */
    static List<LegacySegment> parseLegacySegments(String input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<LegacySegment> out = new java.util.ArrayList<>();
        StringBuilder buf = new StringBuilder();
        char color = '\0';
        boolean bold = false;
        boolean italic = false;
        boolean underlined = false;
        boolean strikethrough = false;
        boolean obfuscated = false;

        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if ((ch == '&' || ch == '\u00A7') && i + 1 < input.length()) {
                char code = Character.toLowerCase(input.charAt(i + 1));
                boolean isColor = (code >= '0' && code <= '9') || (code >= 'a' && code <= 'f');
                boolean isFmt = (code >= 'k' && code <= 'o') || code == 'r';
                if (isColor || isFmt) {
                    if (!buf.isEmpty()) {
                        out.add(new LegacySegment(buf.toString(), color, bold, italic, underlined, strikethrough, obfuscated));
                        buf.setLength(0);
                    }
                    if (isColor) {
                        color = code;
                        bold = italic = underlined = strikethrough = obfuscated = false;
                    } else if (code == 'r') {
                        color = '\0';
                        bold = italic = underlined = strikethrough = obfuscated = false;
                    } else {
                        switch (code) {
                            case 'k' -> obfuscated = true;
                            case 'l' -> bold = true;
                            case 'm' -> strikethrough = true;
                            case 'n' -> underlined = true;
                            case 'o' -> italic = true;
                            default -> {
                            }
                        }
                    }
                    i++;
                    continue;
                }
            }
            buf.append(ch);
        }
        if (!buf.isEmpty()) {
            out.add(new LegacySegment(buf.toString(), color, bold, italic, underlined, strikethrough, obfuscated));
        }
        return out;
    }

    /** Sends a message to the sender, dispatching to the main thread if needed. */
    void sendMessage(Object sender, String message);

    /**
     * Sends a legacy {@code &}-formatted line: rendered as rich colored chat for in-game players
     * and stripped to clean plain text for console senders (preventing ANSI bleed and raw codes).
     */
    default void sendFormatted(Object sender, String legacyFormatted) {
        sendMessage(sender, stripLegacyCodes(legacyFormatted));
    }

    List<String> onlinePlayerNames();

    Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid);

    void requestRefreshAll();

    void requestRefreshPlayer(UUID uuid);

    boolean reload();

    /**
     * Reloads permission data without re-reading platform configuration or
     * requiring write credentials. Standalone implementations reload local
     * storage; bridge implementations clear snapshots and pull fresh ones
     * from the configured hub.
     */
    default boolean reloadData(String actor) {
        requestRefreshAll();
        return true;
    }

    String statusSummary();

    Map<String, String> defaultContexts();

    /** Returns registered plugin/platform permission keys for Web Editor autocomplete and Tree Viewer. */
    default List<String> collectKnownPermissions() {
        return List.of();
    }

    /** Returns backend context suggestions such as world names and server name. */
    default Map<String, List<String>> collectExtraContexts() {
        return Map.of();
    }

    /** Returns whether a URL carries an inline portable payload or is long enough to wrap awkwardly in chat. */
    static boolean isCompactUrl(String url) {
        return url != null && (url.contains("#data=") || url.length() > 120);
    }

    /** Returns a compact single-line preview of a URL suitable for chat hover tooltips. */
    static String urlHoverPreview(String url) {
        if (url == null || url.length() <= 120) {
            return url == null ? "" : url;
        }
        return url.substring(0, 116) + "... (" + url.length() + " chars)";
    }

    /** Sends a clickable URL message on platforms that support rich text components. */
    default void sendUrlMessage(Object sender, String prefix, String url, String hoverHint) {
        sendMessage(sender, prefix + " " + url);
    }

    /**
     * Sends a clickable URL message with an explicit compact button label (used for long
     * portable {@code #data=sp1_...} URLs when sent to in-game players).
     */
    default void sendUrlMessage(Object sender, String prefix, String buttonLabel, String url, String hoverHint) {
        sendUrlMessage(sender, prefix, url, hoverHint);
    }

    /** Returns true when {@code sender} is an in-game player capable of clicking chat components. */
    default boolean isPlayer(Object sender) {
        return false;
    }

    /**
     * Sends a command help/example line. Players receive a clickable command (run immediately when
     * {@code executeOnClick} is true, otherwise suggested into the chat box) with a hover tooltip;
     * console and non-player senders receive clean plain text without bracketed button labels.
     */
    default void sendCommandLine(
            Object sender,
            String displaySyntax,
            String command,
            String description,
            boolean executeOnClick) {
        String safeSyntax = displaySyntax == null ? "" : displaySyntax;
        if (description == null || description.isBlank()) {
            sendMessage(sender, "  " + safeSyntax);
        } else {
            sendMessage(sender, "  " + safeSyntax + " - " + description);
        }
    }

    /**
     * Describes one clickable button in a horizontal bar (topic strip, pagination footer, action
     * chip such as {@code [Confirm]}, or error help chip). When {@code command} is null or blank
     * the button renders as disabled; {@code active} marks the current page or topic.
     */
    record ChatButton(String label, String command, String hoverText, boolean executeOnClick, boolean active) {
        public static ChatButton run(String label, String command, String hoverText) {
            return new ChatButton(label, command, hoverText, true, false);
        }

        public static ChatButton suggest(String label, String command, String hoverText) {
            return new ChatButton(label, command, hoverText, false, false);
        }

        public static ChatButton disabled(String label, boolean active) {
            return new ChatButton(label, null, "", false, active);
        }
    }

    /**
     * Sends an optional prefix followed by an inline row of buttons (pagination footers, topic
     * strips, confirmation bars, or error help chips). The default fallback emits {@code
     * consoleFallback} when present, otherwise the prefix, so console output stays plain.
     */
    default void sendButtonRow(
            Object sender, String prefix, List<ChatButton> buttons, String consoleFallback) {
        if (consoleFallback != null && !consoleFallback.isBlank()) {
            sendMessage(sender, consoleFallback);
        } else if (prefix != null && !prefix.isBlank()) {
            sendMessage(sender, prefix);
        }
    }

    /** Optional cached group names for non-blocking tab completion (never perform network I/O). */
    default List<String> knownGroupNames() {
        return List.of();
    }

    /** Optional cached track names for non-blocking tab completion (never perform network I/O). */
    default List<String> knownTrackNames() {
        return List.of();
    }
}
