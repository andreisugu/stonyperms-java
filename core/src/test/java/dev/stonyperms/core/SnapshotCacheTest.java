package dev.stonyperms.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class SnapshotCacheTest {

    private static final UUID ID = UUID.randomUUID();
    private static final SnapshotCache.Key KEY = new SnapshotCache.Key(ID, "");

    @Test
    void freshThenStaleThenMissing() {
        SnapshotCache cache = new SnapshotCache(5_000);
        Snapshot snapshot = snapshot(2);
        cache.put(KEY, snapshot, "\"etag\"", 1_000);

        assertEquals(SnapshotCache.State.FRESH, cache.lookup(KEY, 1_000).state());
        assertEquals(SnapshotCache.State.FRESH, cache.lookup(KEY, 31_000).state());
        assertEquals(SnapshotCache.State.STALE, cache.lookup(KEY, 31_001).state());
        assertEquals(SnapshotCache.State.STALE, cache.lookup(KEY, 36_000).state());
        assertEquals(SnapshotCache.State.MISSING, cache.lookup(KEY, 36_001).state());
        assertEquals(0, cache.size());
    }

    @Test
    void olderRevisionDoesNotOverwriteNewer() {
        SnapshotCache cache = new SnapshotCache(5_000);
        Snapshot newer = snapshot(9);
        cache.put(KEY, newer, "new", 1_000);
        cache.put(KEY, snapshot(3), "old", 2_000);

        assertSame(newer, cache.lookup(KEY, 2_000).snapshot());
        assertEquals("new", cache.lookup(KEY, 2_000).etag());
    }

    @Test
    void hubRestartWithNewGenerationReplacesHigherPreRestartRevision() {
        SnapshotCache cache = new SnapshotCache(300_000);
        Snapshot preRestart = snapshot(65);
        Snapshot postRestart = snapshot(3);
        cache.put(KEY, preRestart, "\"sp-genA-65-deadbeef\"", 1_000);
        cache.put(KEY, postRestart, "\"sp-genB-3-cafebabe\"", 2_000);

        SnapshotCache.Lookup lookup = cache.lookup(KEY, 2_000);
        assertSame(postRestart, lookup.snapshot());
        assertEquals("\"sp-genB-3-cafebabe\"", lookup.etag());
    }

    @Test
    void sameGenerationStillRejectsOlderRevision() {
        SnapshotCache cache = new SnapshotCache(300_000);
        Snapshot newer = snapshot(65);
        Snapshot older = snapshot(3);
        cache.put(KEY, newer, "\"sp-genA-65-deadbeef\"", 1_000);
        cache.put(KEY, older, "\"sp-genA-3-cafebabe\"", 2_000);

        assertSame(newer, cache.lookup(KEY, 2_000).snapshot());
    }

    @Test
    void touchKeepsSnapshotAndExtendsFreshness() {
        SnapshotCache cache = new SnapshotCache(5_000);
        Snapshot snapshot = snapshot(1);
        cache.put(KEY, snapshot, "etag", 1_000);
        cache.touch(KEY, 40_000);

        SnapshotCache.Lookup lookup = cache.lookup(KEY, 40_000);
        assertEquals(SnapshotCache.State.FRESH, lookup.state());
        assertSame(snapshot, lookup.snapshot());
    }

    @Test
    void invalidateRemovesAllContextsForPlayer() {
        SnapshotCache cache = new SnapshotCache(5_000);
        cache.put(new SnapshotCache.Key(ID, "server=lobby"), snapshot(1), null, 1_000);
        cache.put(new SnapshotCache.Key(UUID.randomUUID(), ""), snapshot(1), null, 1_000);
        cache.invalidate(ID);

        assertFalse(cache.lookup(new SnapshotCache.Key(ID, "server=lobby"), 1_000).present());
        assertEquals(1, cache.size());
    }

    @Test
    void evictExpiredPrunesOnlyPastGraceEntries() {
        SnapshotCache cache = new SnapshotCache(5_000);
        SnapshotCache.Key oldKey = new SnapshotCache.Key(ID, "old");
        SnapshotCache.Key freshKey = new SnapshotCache.Key(UUID.randomUUID(), "fresh");
        cache.put(oldKey, snapshot(1), null, 1_000);
        cache.put(freshKey, snapshot(2), null, 30_000);

        int evicted = cache.evictExpired(37_000);

        assertEquals(1, evicted);
        assertEquals(1, cache.size());
        assertFalse(cache.lookup(oldKey, 37_000).present());
        assertEquals(SnapshotCache.State.FRESH, cache.lookup(freshKey, 37_000).state());
    }

    @Test
    void enforcesMaxCapacityEvictingExpiredThenOldest() {
        SnapshotCache cache = new SnapshotCache(5_000, 3);
        SnapshotCache.Key k1 = new SnapshotCache.Key(UUID.randomUUID(), "1");
        SnapshotCache.Key k2 = new SnapshotCache.Key(UUID.randomUUID(), "2");
        SnapshotCache.Key k3 = new SnapshotCache.Key(UUID.randomUUID(), "3");
        SnapshotCache.Key k4 = new SnapshotCache.Key(UUID.randomUUID(), "4");
        cache.put(k1, snapshot(1), null, 1_000);
        cache.put(k2, snapshot(2), null, 2_000);
        cache.put(k3, snapshot(3), null, 3_000);
        cache.put(k4, snapshot(4), null, 4_000);

        assertEquals(3, cache.size());
        assertFalse(cache.lookup(k1, 4_000).present());
        assertEquals(SnapshotCache.State.FRESH, cache.lookup(k4, 4_000).state());

        // When one entry is expired, capacity eviction removes the expired entry first.
        SnapshotCache.Key k5 = new SnapshotCache.Key(UUID.randomUUID(), "5");
        cache.put(k2, snapshot(2), null, 30_000); // fresh at 40_000
        cache.put(k4, snapshot(4), null, 30_000); // fresh at 40_000
        cache.put(k5, snapshot(5), null, 40_000); // triggers eviction of expired k3 (fetched at 3_000)
        assertEquals(3, cache.size());
        assertFalse(cache.lookup(k3, 40_000).present());
        assertEquals(SnapshotCache.State.FRESH, cache.lookup(k2, 40_000).state());
        assertEquals(SnapshotCache.State.FRESH, cache.lookup(k4, 40_000).state());
    }

    @Test
    void noteHubHandshakeClearsCacheOnGenerationChangeOrRevisionRegression() {
        SnapshotCache cache = new SnapshotCache(60_000);
        cache.put(KEY, snapshot(50), "\"sp-gen1-50-abc\"", 1_000);
        assertFalse(cache.noteHubHandshake("gen1", 50));
        assertEquals(1, cache.size());

        // Generation change resets cache and revision floor.
        org.junit.jupiter.api.Assertions.assertTrue(cache.noteHubHandshake("gen2", 2));
        assertEquals(0, cache.size());

        cache.put(KEY, snapshot(10), "\"sp-gen2-10-def\"", 2_000);
        assertFalse(cache.noteHubHandshake("gen2", 12));
        assertEquals(1, cache.size());

        // Revision regression even without a new generation resets cache.
        org.junit.jupiter.api.Assertions.assertTrue(cache.noteHubHandshake("", 3));
        assertEquals(0, cache.size());
    }

    @Test
    void lookupMostRecentReturnsNewestEntryForTransientContextFallback() {
        SnapshotCache cache = new SnapshotCache(60_000);
        Snapshot oldSnap = snapshot(1);
        Snapshot newSnap = snapshot(2);
        cache.put(new SnapshotCache.Key(ID, "server=lobby&world=overworld&gamemode=survival"), oldSnap, null, 1_000);
        cache.put(new SnapshotCache.Key(ID, "server=lobby&world=nether&gamemode=creative"), newSnap, null, 5_000);

        SnapshotCache.Lookup fallback = cache.lookupMostRecent(ID, 6_000);
        assertSame(newSnap, fallback.snapshot());
    }

    private static Snapshot snapshot(long revision) {
        return new Snapshot(1, revision, "", 30,
                new UserInfo(ID.toString(), "Steve", "default", false, Map.of(), "", ""),
                List.of(), List.of());
    }
}
