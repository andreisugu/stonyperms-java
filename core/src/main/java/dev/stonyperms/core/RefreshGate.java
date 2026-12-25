package dev.stonyperms.core;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coalesces duplicate refreshes for the same player/context and bounds the
 * number of queued or running HTTP refreshes.
 *
 * <p>When a refresh arrives while the same key is already in flight, the key is
 * marked dirty so {@link #endAndShouldRetry(String)} signals the completing
 * worker to trigger one coalesced follow-up refresh rather than silently
 * dropping back-to-back mutations.</p>
 */
public final class RefreshGate {

    private enum State {
        IN_FLIGHT,
        RETRY_REQUESTED
    }

    private final ConcurrentHashMap<String, State> inFlight = new ConcurrentHashMap<>();
    private final Semaphore permits;

    public RefreshGate(int maxConcurrent) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be positive");
        }
        this.permits = new Semaphore(maxConcurrent);
    }

    /**
     * Returns true only when the caller acquired the right to submit work.
     * If {@code key} is already in flight, records a pending retry request and
     * returns false.
     */
    public boolean tryBegin(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        AtomicBoolean alreadyInFlight = new AtomicBoolean(false);
        inFlight.computeIfPresent(key, (k, state) -> {
            alreadyInFlight.set(true);
            return State.RETRY_REQUESTED;
        });
        if (alreadyInFlight.get()) {
            return false;
        }
        if (!permits.tryAcquire()) {
            return false;
        }
        if (inFlight.putIfAbsent(key, State.IN_FLIGHT) != null) {
            permits.release();
            inFlight.computeIfPresent(key, (k, state) -> State.RETRY_REQUESTED);
            return false;
        }
        return true;
    }

    /** Must be called exactly once for every successful tryBegin. */
    public void end(String key) {
        endAndShouldRetry(key);
    }

    /**
     * Releases the in-flight slot for {@code key} and returns {@code true} if at
     * least one coalesced refresh arrived while this refresh was running.
     */
    public boolean endAndShouldRetry(String key) {
        if (key == null) {
            return false;
        }
        AtomicBoolean removed = new AtomicBoolean(false);
        AtomicBoolean retry = new AtomicBoolean(false);
        inFlight.computeIfPresent(key, (k, state) -> {
            removed.set(true);
            if (state == State.RETRY_REQUESTED) {
                retry.set(true);
            }
            return null;
        });
        if (removed.get()) {
            permits.release();
        }
        return retry.get();
    }

    public int inFlight() {
        return inFlight.size();
    }
}
