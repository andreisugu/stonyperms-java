package dev.stonyperms.core.local;

import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.UserRecord;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Persistence contract implemented by both flat-file JSON storage and
 * relational SQL backends (SQLite, MySQL/MariaDB, PostgreSQL).
 */
public interface LocalStorage extends AutoCloseable {

    String type();

    /** Returns a redacted storage target descriptor safe for logs and /sp status. */
    String describeTarget();

    JsonLocalStorage.DataBundle loadAll() throws IOException;

    void saveUser(UserRecord user) throws IOException;

    void deleteUser(UUID id) throws IOException;

    void saveGroup(GroupRecord group) throws IOException;

    void deleteGroup(String name) throws IOException;

    void saveTrack(TrackRecord track) throws IOException;

    void deleteTrack(String name) throws IOException;

    void appendLog(LogEntry entry) throws IOException;

    List<LogEntry> getLogs(int limit) throws IOException;

    /**
     * Ordered set of entity mutations persisted as one unit. SQL backends execute the
     * whole batch inside a single transaction; JSON backends write each entity atomically.
     */
    final class Batch {
        public enum Kind {
            SAVE_USER, DELETE_USER, SAVE_GROUP, DELETE_GROUP, SAVE_TRACK, DELETE_TRACK
        }

        public record Entry(Kind kind, Object payload) {
        }

        private final List<Entry> entries = new ArrayList<>();

        public Batch saveUser(UserRecord user) {
            entries.add(new Entry(Kind.SAVE_USER, user));
            return this;
        }

        public Batch deleteUser(UUID id) {
            entries.add(new Entry(Kind.DELETE_USER, id));
            return this;
        }

        public Batch saveGroup(GroupRecord group) {
            entries.add(new Entry(Kind.SAVE_GROUP, group));
            return this;
        }

        public Batch deleteGroup(String name) {
            entries.add(new Entry(Kind.DELETE_GROUP, name));
            return this;
        }

        public Batch saveTrack(TrackRecord track) {
            entries.add(new Entry(Kind.SAVE_TRACK, track));
            return this;
        }

        public Batch deleteTrack(String name) {
            entries.add(new Entry(Kind.DELETE_TRACK, name));
            return this;
        }

        public List<Entry> entries() {
            return List.copyOf(entries);
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }

    /** Applies a multi-entity batch; default falls back to the individual methods. */
    default void applyBatch(Batch batch) throws IOException {
        if (batch == null) {
            return;
        }
        for (Batch.Entry entry : batch.entries()) {
            switch (entry.kind()) {
                case SAVE_USER -> saveUser((UserRecord) entry.payload());
                case DELETE_USER -> deleteUser((UUID) entry.payload());
                case SAVE_GROUP -> saveGroup((GroupRecord) entry.payload());
                case DELETE_GROUP -> deleteGroup((String) entry.payload());
                case SAVE_TRACK -> saveTrack((TrackRecord) entry.payload());
                case DELETE_TRACK -> deleteTrack((String) entry.payload());
            }
        }
    }

    @Override
    void close() throws IOException;
}
