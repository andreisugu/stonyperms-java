package dev.stonyperms.core.server;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Per-IP token-bucket rate limiter matching {@code stonyperms-gate/api/ratelimit.go}.
 */
final class IpRateLimiter {

    private static final int MAX_IPS = 4096;
    private static final long STALE_TTL_NANOS = 5L * 60L * 1_000_000_000L;
    private static final long SWEEP_TICK_NANOS = 60L * 1_000_000_000L;

    private static final class Bucket {
        double tokens;
        long lastSeenNanos;

        Bucket(double tokens, long lastSeenNanos) {
            this.tokens = tokens;
            this.lastSeenNanos = lastSeenNanos;
        }
    }

    private final double rps;
    private final double burst;
    private final LongSupplier clockNanos;
    private final Map<String, Bucket> buckets = new HashMap<>();
    private long lastSweepNanos;

    IpRateLimiter(double rps, int burst) {
        this(rps, burst, System::nanoTime);
    }

    IpRateLimiter(double rps, int burst, LongSupplier clockNanos) {
        this.rps = rps;
        this.burst = burst;
        this.clockNanos = clockNanos;
        this.lastSweepNanos = clockNanos.getAsLong();
    }

    static IpRateLimiter createOrNull(double rps, int burst) {
        if (rps <= 0.0 || burst <= 0) {
            return null;
        }
        return new IpRateLimiter(rps, burst);
    }

    synchronized boolean allow(String ip) {
        long now = clockNanos.getAsLong();
        if (now - lastSweepNanos >= SWEEP_TICK_NANOS || buckets.size() >= MAX_IPS) {
            evictStale(now);
        }
        Bucket b = buckets.get(ip);
        if (b == null) {
            if (buckets.size() >= MAX_IPS) {
                evictOldest();
            }
            buckets.put(ip, new Bucket(burst - 1.0, now));
            return true;
        }
        double dtSeconds = (now - b.lastSeenNanos) / 1_000_000_000.0;
        if (dtSeconds > 0.0) {
            b.tokens = Math.min(burst, b.tokens + dtSeconds * rps);
        }
        b.lastSeenNanos = now;
        if (b.tokens < 1.0) {
            return false;
        }
        b.tokens -= 1.0;
        return true;
    }

    private void evictStale(long now) {
        lastSweepNanos = now;
        Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().lastSeenNanos > STALE_TTL_NANOS) {
                it.remove();
            }
        }
    }

    private void evictOldest() {
        String oldestIp = null;
        long oldestTime = Long.MAX_VALUE;
        for (Map.Entry<String, Bucket> e : buckets.entrySet()) {
            if (e.getValue().lastSeenNanos < oldestTime) {
                oldestTime = e.getValue().lastSeenNanos;
                oldestIp = e.getKey();
            }
        }
        if (oldestIp != null) {
            buckets.remove(oldestIp);
        }
    }
}
