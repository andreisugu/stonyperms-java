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
}
