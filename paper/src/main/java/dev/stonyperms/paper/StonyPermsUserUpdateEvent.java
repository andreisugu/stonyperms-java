package dev.stonyperms.paper;

import dev.stonyperms.core.Snapshot;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

/**
 * Bukkit event fired when a player's applied StonyPerms snapshot updates.
 *
 * <p>On Paper this is normally synchronous on the main thread. On Folia the update may be
 * applied from an entity region thread; the event therefore mirrors the current thread's
 * sync/async state so {@code PluginManager.callEvent} accepts it on both Paper and Folia.</p>
 */
public final class StonyPermsUserUpdateEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Snapshot snapshot;
    private final long previousRevision;

    public StonyPermsUserUpdateEvent(Player player, Snapshot snapshot, long previousRevision) {
        this(player, snapshot, previousRevision, !isCurrentThreadPrimary());
    }

    /** Explicit async-flag constructor for callers that already know their execution context. */
    public StonyPermsUserUpdateEvent(
            Player player, Snapshot snapshot, long previousRevision, boolean async) {
        super(async);
        this.player = Objects.requireNonNull(player, "player");
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.previousRevision = previousRevision;
    }

    public Player getPlayer() {
        return player;
    }

    public Snapshot getSnapshot() {
        return snapshot;
    }

    public long getPreviousRevision() {
        return previousRevision;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    private static boolean isCurrentThreadPrimary() {
        try {
            return Bukkit.isPrimaryThread();
        } catch (RuntimeException | LinkageError ignored) {
            // Bukkit is not initialized in unit tests; treat that as a primary/sync context.
            return true;
        }
    }
}
