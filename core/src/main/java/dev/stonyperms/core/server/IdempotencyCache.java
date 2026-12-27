package dev.stonyperms.core.server;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * Bounded Idempotency-Key response cache with in-flight coalescing and conflict detection,
 * matching {@code stonyperms-gate/api/idempotency.go}.
 */
final class IdempotencyCache {

    static final int MAX_ENTRIES = 4096;
    static final long TTL_MS = 15L * 60L * 1000L;
    static final int MAX_KEY_LENGTH = 128;

    record CapturedResponse(int status, Map<String, List<String>> headers, byte[] body) {
    }

    static final class Entry {
        final String key;
        final byte[] bodyHash;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile boolean inFlight = true;
        volatile CapturedResponse response;
        volatile long expiresAtMs;

        Entry(String key, byte[] bodyHash) {
            this.key = key;
            this.bodyHash = bodyHash;
        }
    }

    record AcquireResult(CapturedResponse cached, boolean conflict, CompletableFuture<Void> waitFuture, Entry acquired) {
    }

    private final int maxEntries;
    private final long ttlMs;
    private final LongSupplier clockMs;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);

    IdempotencyCache() {
        this(MAX_ENTRIES, TTL_MS, System::currentTimeMillis);
    }

    IdempotencyCache(int maxEntries, long ttlMs, LongSupplier clockMs) {
        this.maxEntries = maxEntries <= 0 ? MAX_ENTRIES : maxEntries;
        this.ttlMs = ttlMs <= 0 ? TTL_MS : ttlMs;
        this.clockMs = clockMs;
    }

    static boolean isValidKey(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH || key.isBlank()) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    static byte[] requestDigest(String rawQuery, byte[] rawBody) {
        String canonical = canonicalizeQuery(rawQuery);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(canonical.getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            if (rawBody != null && rawBody.length > 0) {
                md.update(rawBody);
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String canonicalizeQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        TreeMap<String, List<String>> sorted = new TreeMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            String decodedKey = decodeQueryPart(k);
            String decodedValue = decodeQueryPart(v);
            sorted.computeIfAbsent(decodedKey, ignored -> new java.util.ArrayList<>()).add(decodedValue);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : sorted.entrySet()) {
            String encodedKey = encodeQueryPart(e.getKey());
            for (String value : e.getValue()) {
                if (sb.length() > 0) {
                    sb.append('&');
                }
                sb.append(encodedKey).append('=').append(encodeQueryPart(value));
            }
        }
        return sb.toString();
    }

    private static String decodeQueryPart(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            return raw;
        }
    }

    private static String encodeQueryPart(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    synchronized AcquireResult acquire(String cacheKey, byte[] bodyHash) {
        long now = clockMs.getAsLong();
        evictExpired(now);

        Entry existing = entries.get(cacheKey);
        if (existing != null) {
            if (!Arrays.equals(existing.bodyHash, bodyHash)) {
                return new AcquireResult(null, true, null, null);
            }
            if (existing.inFlight) {
                return new AcquireResult(null, false, existing.done, null);
            }
            return new AcquireResult(existing.response, false, null, null);
        }

        while (entries.size() >= maxEntries) {
            if (!evictOldestCompleted()) {
                break;
            }
        }
        Entry created = new Entry(cacheKey, bodyHash);
        entries.put(cacheKey, created);
        return new AcquireResult(null, false, null, created);
    }

    synchronized void complete(Entry entry, CapturedResponse response) {
        Entry current = entries.get(entry.key);
        if (current == entry) {
            entry.response = response;
            entry.expiresAtMs = clockMs.getAsLong() + ttlMs;
            entry.inFlight = false;
        }
        entry.done.complete(null);
    }

    synchronized void abort(Entry entry) {
        Entry current = entries.get(entry.key);
        if (current == entry) {
            entries.remove(entry.key);
        }
        entry.done.complete(null);
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (!e.inFlight && now > e.expiresAtMs) {
                it.remove();
            }
        }
    }

    private boolean evictOldestCompleted() {
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (!e.inFlight) {
                it.remove();
                return true;
            }
        }
        return false;
    }
}
