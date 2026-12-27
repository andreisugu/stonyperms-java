package dev.stonyperms.core.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.local.LocalPermissionManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages concurrent {@code GET /v1/events} Server-Sent Events subscribers,
 * fan-out broadcasting, keepalive frames, and clean shutdown.
 * Mirrors {@code stonyperms-gate/api/sse.go}.
 */
final class SseHub {

    private static final long DEFAULT_KEEPALIVE_MS = 25_000L;
    private static final int SUBSCRIBER_QUEUE_CAPACITY = 64;
    private static final ChangeEvent CLOSE_SENTINEL =
            new ChangeEvent(-1L, "__close__", "", "", "", "", "", 0L);

    private final LocalPermissionManager manager;
    private final boolean enabled;
    private final int maxClients;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger activeClients = new AtomicInteger(0);
    private final CopyOnWriteArraySet<BlockingQueue<ChangeEvent>> subscribers = new CopyOnWriteArraySet<>();
    private volatile long keepaliveMs = DEFAULT_KEEPALIVE_MS;

    SseHub(LocalPermissionManager manager, boolean enabled, int maxClients) {
        this.manager = manager;
        this.enabled = enabled;
        this.maxClients = Math.max(1, maxClients);
    }

    void setKeepaliveMs(long keepaliveMs) {
        if (keepaliveMs > 0) {
            this.keepaliveMs = keepaliveMs;
        }
    }

    int activeClientCount() {
        return activeClients.get();
    }

    void broadcast(ChangeEvent event) {
        if (event == null || closed.get() || subscribers.isEmpty()) {
            return;
        }
        for (BlockingQueue<ChangeEvent> queue : subscribers) {
            // Non-blocking offer: slow subscribers drop rather than stalling mutations.
            queue.offer(event);
        }
    }

    void closeAll() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (BlockingQueue<ChangeEvent> queue : subscribers) {
            queue.clear();
            queue.offer(CLOSE_SENTINEL);
        }
        subscribers.clear();
    }

    void handleStream(HttpExchange exchange) throws IOException {
        if (!enabled) {
            HttpCodec.sendError(exchange, 503, "sse_disabled", "SSE event stream is disabled");
            return;
        }
        if (closed.get()) {
            HttpCodec.sendError(exchange, 503, "sse_disabled", "SSE event stream is shutting down");
            return;
        }
        if (!acquireSlot()) {
            HttpCodec.sendError(exchange, 503, "sse_capacity_exceeded", "too many concurrent SSE clients");
            return;
        }
        BlockingQueue<ChangeEvent> queue = new LinkedBlockingQueue<>(SUBSCRIBER_QUEUE_CAPACITY);
        subscribers.add(queue);
        if (closed.get()) {
            subscribers.remove(queue);
            activeClients.decrementAndGet();
            HttpCodec.sendError(exchange, 503, "sse_disabled", "SSE event stream is shutting down");
            return;
        }
        try {
            Headers h = exchange.getResponseHeaders();
            h.set("Content-Type", "text/event-stream");
            h.set("Cache-Control", "no-cache");
            h.set("X-Accel-Buffering", "no");

            Map<String, Object> connected = new LinkedHashMap<>();
            connected.put("revision", manager.revision());
            connected.put("generation", manager.generation());
            byte[] initialFrame = ("event: connected\ndata: " + HttpCodec.GSON.toJson(connected) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write(initialFrame);
            out.flush();

            while (!closed.get()) {
                ChangeEvent ev;
                try {
                    ev = queue.poll(keepaliveMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (ev == CLOSE_SENTINEL) {
                    break;
                }
                byte[] frame = (ev == null)
                        ? ": keepalive\n\n".getBytes(StandardCharsets.UTF_8)
                        : ("event: " + ev.type() + "\ndata: " + HttpCodec.GSON.toJson(ev) + "\n\n")
                                .getBytes(StandardCharsets.UTF_8);
                out.write(frame);
                out.flush();
            }
        } catch (IOException ignored) {
            // Client disconnected.
        } finally {
            subscribers.remove(queue);
            activeClients.decrementAndGet();
        }
    }

    private boolean acquireSlot() {
        while (true) {
            int cur = activeClients.get();
            if (cur >= maxClients) {
                return false;
            }
            if (activeClients.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }
}
