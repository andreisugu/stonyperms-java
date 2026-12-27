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

    String actorName(Object sender);

    /** Sends a message to the sender, dispatching to the main thread if needed. */
    void sendMessage(Object sender, String message);

    List<String> onlinePlayerNames();

    Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid);

    void requestRefreshAll();

    void requestRefreshPlayer(UUID uuid);

    boolean reload();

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
