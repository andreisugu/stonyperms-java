package dev.stonyperms.core;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe cache of resolved snapshots. Entries are fresh for the TTL
 * returned by the API and may be served stale for an operator-configured grace
 * period while the API is unavailable.
 */
public final class SnapshotCache {

    public record Key(UUID uuid, String contextKey) {
    }

    public record Entry(Snapshot snapshot, String etag, long fetchedAtMillis) {
    }

    public enum State {
        FRESH,
        STALE,
        MISSING
    }

    public record Lookup(State state, Snapshot snapshot, String etag) {
        public static Lookup missing() {
            return new Lookup(State.MISSING, null, null);
        }

        public boolean present() {
            return snapshot != null;
        }
    }

    public static final int DEFAULT_MAX_ENTRIES = 4096;

    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
    private final long staleGraceMillis;
    private final int maxEntries;
    private final Object generationLock = new Object();
    private String lastHubGeneration = "";
    private long lastHubRevision = -1L;

    public SnapshotCache(long staleGraceMillis) {
        this(staleGraceMillis, DEFAULT_MAX_ENTRIES);
    }

    public SnapshotCache(long staleGraceMillis, int maxEntries) {
        this.staleGraceMillis = Math.max(0, staleGraceMillis);
        this.maxEntries = maxEntries <= 0 ? DEFAULT_MAX_ENTRIES : maxEntries;
    }

    public int maxEntries() {
        return maxEntries;
    }

    /**
     * Records a hub SSE {@code connected} handshake. If the hub process generation changed
     * or its revision regressed, clears cached entries so the reset revision floor cannot
     * block refreshed snapshots from the restarted hub.
     *
     * @return {@code true} if the cache was reset due to a hub restart or revision regression
     */
    public boolean noteHubHandshake(String generation, long revision) {
        String cleanGen = generation == null ? "" : generation.trim();
        synchronized (generationLock) {
            boolean genChanged = !cleanGen.isEmpty() && !lastHubGeneration.isEmpty()
                    && !cleanGen.equals(lastHubGeneration);
            boolean revRegressed = revision >= 0L && lastHubRevision >= 0L && revision < lastHubRevision;
            if (genChanged || revRegressed) {
                entries.clear();
                lastHubGeneration = cleanGen;
                lastHubRevision = revision;
                return true;
            }
            if (!cleanGen.isEmpty()) {
                lastHubGeneration = cleanGen;
            }
            if (revision >= 0L) {
                lastHubRevision = Math.max(lastHubRevision, revision);
            }
            return false;
        }
    }

    public Lookup lookup(Key key, long nowMillis) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return Lookup.missing();
        }

        long ttlMillis = entry.snapshot().effectiveTtlSeconds() * 1000L;
        long age = Math.max(0, nowMillis - entry.fetchedAtMillis());
        if (age <= ttlMillis) {
            return new Lookup(State.FRESH, entry.snapshot(), entry.etag());
        }
        if (age <= ttlMillis + staleGraceMillis) {
            return new Lookup(State.STALE, entry.snapshot(), entry.etag());
        }

        entries.remove(key, entry);
        return Lookup.missing();
    }

    /**
     * Looks up a cached snapshot for {@code uuid} whose context key matches {@code contextKey}
     * except for one ignored context key (for example {@code gamemode}). Returns the most
     * recently fetched matching entry.
     */
    public Lookup lookupIgnoringKey(UUID uuid, String contextKey, String ignoredKey, long nowMillis) {
        if (uuid == null || ignoredKey == null || ignoredKey.isEmpty()) {
            return Lookup.missing();
        }
        String desired = stripSegment(contextKey, ignoredKey);
        Key bestKey = null;
        Entry bestEntry = null;
        for (var mapEntry : entries.entrySet()) {
            Key key = mapEntry.getKey();
            if (!uuid.equals(key.uuid())) {
                continue;
            }
            if (!stripSegment(key.contextKey(), ignoredKey).equals(desired)) {
                continue;
            }
            Entry entry = mapEntry.getValue();
            if (bestEntry == null || entry.fetchedAtMillis() > bestEntry.fetchedAtMillis()) {
                bestKey = key;
                bestEntry = entry;
            }
        }
        if (bestEntry == null) {
            return Lookup.missing();
        }
        return lookup(bestKey, nowMillis);
    }

    /**
     * Returns the most recently fetched cached snapshot for {@code uuid} regardless of contexts,
     * used for brief continuity across transient context switches while a refresh runs.
     */
    public Lookup lookupMostRecent(UUID uuid, long nowMillis) {
        if (uuid == null) {
            return Lookup.missing();
        }
        Key bestKey = null;
        Entry bestEntry = null;
        for (var mapEntry : entries.entrySet()) {
            if (!uuid.equals(mapEntry.getKey().uuid())) {
                continue;
            }
            Entry entry = mapEntry.getValue();
            if (bestEntry == null || entry.fetchedAtMillis() > bestEntry.fetchedAtMillis()) {
                bestKey = mapEntry.getKey();
                bestEntry = entry;
            }
        }
        if (bestEntry == null) {
            return Lookup.missing();
        }
        return lookup(bestKey, nowMillis);
    }

    private static String stripSegment(String contextKey, String keyName) {
        if (contextKey == null || contextKey.isEmpty()) {
            return "";
        }
        String prefix = keyName + "=";
        StringBuilder out = new StringBuilder(contextKey.length());
        for (String segment : contextKey.split("&")) {
            if (segment.isEmpty() || segment.startsWith(prefix)) {
                continue;
            }
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(segment);
        }
        return out.toString();
    }

    public Entry entry(Key key) {
        return entries.get(key);
    }

    /**
     * Stores a snapshot unless a newer revision from the same hub generation is already cached.
     * When the hub restarts, its ETag generation token changes ({@code "sp-<generation>-..."}),
     * allowing a restarted hub with a reset revision counter to replace stale pre-restart entries.
     */
    public void put(Key key, Snapshot snapshot, String etag, long nowMillis) {
        if (snapshot == null) {
            return;
        }
        if (!entries.containsKey(key) && entries.size() >= maxEntries) {
            evictToCapacity(nowMillis);
        }
        String incomingGen = etagGeneration(etag);
        entries.compute(key, (ignored, existing) -> {
            if (existing != null && existing.snapshot().revision() > snapshot.revision()) {
                String existingGen = etagGeneration(existing.etag());
                boolean hubRestarted = existingGen != null && incomingGen != null
                        && !existingGen.equals(incomingGen);
                if (!hubRestarted) {
                    return existing;
                }
            }
            return new Entry(snapshot, etag, nowMillis);
        });
    }

    private synchronized void evictToCapacity(long nowMillis) {
        if (entries.size() < maxEntries) {
            return;
        }
        evictExpired(nowMillis);
        while (entries.size() >= maxEntries) {
            Key oldestKey = null;
            Entry oldestEntry = null;
            for (var mapEntry : entries.entrySet()) {
                Entry entry = mapEntry.getValue();
                if (oldestEntry == null || entry.fetchedAtMillis() < oldestEntry.fetchedAtMillis()) {
                    oldestKey = mapEntry.getKey();
                    oldestEntry = entry;
                }
            }
            if (oldestKey == null) {
                break;
            }
            entries.remove(oldestKey, oldestEntry);
        }
    }

    /** Extracts the process generation token from a {@code "sp-<gen>-<rev>..."} ETag, or null. */
    static String etagGeneration(String etag) {
        if (etag == null || etag.isBlank()) {
            return null;
        }
        String clean = etag.trim();
        if (clean.startsWith("W/")) {
            clean = clean.substring(2).trim();
        }
        if (clean.length() >= 2 && clean.startsWith("\"") && clean.endsWith("\"")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        if (!clean.startsWith("sp-")) {
            return null;
        }
        int nextDash = clean.indexOf('-', 3);
        if (nextDash <= 3) {
            return null;
        }
        return clean.substring(3, nextDash);
    }

    /** Marks an entry as just validated, e.g. after an HTTP 304. */
    public void touch(Key key, long nowMillis) {
        entries.computeIfPresent(key, (ignored, existing) ->
                new Entry(existing.snapshot(), existing.etag(), nowMillis));
    }

    public void invalidate(UUID uuid) {
        entries.keySet().removeIf(key -> key.uuid().equals(uuid));
    }

    public void clear() {
        entries.clear();
    }

    /** Removes entries whose TTL plus stale-grace window have elapsed. */
    public int evictExpired(long nowMillis) {
        int removed = 0;
        for (var it = entries.entrySet().iterator(); it.hasNext(); ) {
            var mapEntry = it.next();
            Entry entry = mapEntry.getValue();
            long maxAge = entry.snapshot().effectiveTtlSeconds() * 1000L + staleGraceMillis;
            if (Math.max(0L, nowMillis - entry.fetchedAtMillis()) > maxAge
                    && entries.remove(mapEntry.getKey(), entry)) {
                removed++;
            }
        }
        return removed;
    }

    public int size() {
        return entries.size();
    }
}
