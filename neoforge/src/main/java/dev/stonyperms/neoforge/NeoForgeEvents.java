package dev.stonyperms.neoforge;

import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.Snapshot;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;

import java.util.UUID;

/** NeoForge events posted on {@link NeoForge#EVENT_BUS} when StonyPerms snapshots or SSE frames arrive. */
public final class NeoForgeEvents {

    private NeoForgeEvents() {
    }

    public static final class UserUpdatedEvent extends Event {
        private final UUID uuid;
        private final Snapshot snapshot;
        private final long previousRevision;

        public UserUpdatedEvent(UUID uuid, Snapshot snapshot, long previousRevision) {
            this.uuid = uuid;
            this.snapshot = snapshot;
            this.previousRevision = previousRevision;
        }

        public UUID uuid() {
            return uuid;
        }

        public Snapshot snapshot() {
            return snapshot;
        }

        public long previousRevision() {
            return previousRevision;
        }
    }

    public static final class ChangeReceivedEvent extends Event {
        private final ChangeEvent event;

        public ChangeReceivedEvent(ChangeEvent event) {
            this.event = event;
        }

        public ChangeEvent event() {
            return event;
        }
    }

    static void postUserUpdated(UUID uuid, Snapshot snapshot, long previousRevision) {
        NeoForge.EVENT_BUS.post(new UserUpdatedEvent(uuid, snapshot, previousRevision));
    }

    static void postChangeReceived(ChangeEvent event) {
        NeoForge.EVENT_BUS.post(new ChangeReceivedEvent(event));
    }
}
