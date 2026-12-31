package dev.stonyperms.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Long-lived SSE subscriber for GET /v1/events with exponential backoff and
 * clean cancellation. Never applies a request timeout to the stream itself.
 */
public final class StonyPermsEventStream implements AutoCloseable {

    private static final String USER_AGENT = "stonyperms-java/0.2";
    private static final long DEFAULT_IDLE_TIMEOUT_MS = 60_000L;
    /** Bound on a single SSE line/frame to prevent an unbounded hub stream from exhausting heap. */
    static final int MAX_SSE_LINE_CHARS = 1024 * 1024;
    static final int MAX_SSE_FRAME_CHARS = 1024 * 1024;

    /** Parsed payload of the hub's initial {@code connected} SSE event. */
    public record ConnectedHandshake(String generation, long revision) {
        public ConnectedHandshake {
            generation = generation == null ? "" : generation;
        }
    }

    private final URI eventsUri;
    private final List<String> readTokens;
    private int tokenIndex;
    private final long reconnectMinMs;
    private final long reconnectMaxMs;
    private final Consumer<ChangeEvent> onEvent;
    private volatile Runnable onConnect = () -> {};
    private final HttpClient http;
    private final Gson gson = new GsonBuilder().create();
    private final Object sleepLock = new Object();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicLong lastEventAtMillis = new AtomicLong(0L);
    private final List<Consumer<ConnectedHandshake>> handshakeListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread t = new Thread(runnable, "stonyperms-sse-watchdog");
        t.setDaemon(true);
        return t;
    });
    private volatile String hubGeneration = "";
    private volatile long hubRevision = -1L;
    private volatile long idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS;
    private volatile String lastError = "";
    private volatile Thread worker;
    private volatile CompletableFuture<HttpResponse<InputStream>> activeFuture;
    private volatile InputStream activeStream;

    public StonyPermsEventStream(
            URI baseUri,
            String readToken,
            Duration connectTimeout,
            long reconnectMinMs,
            long reconnectMaxMs,
            Consumer<ChangeEvent> onEvent) {
        this(baseUri, readToken == null ? List.of() : List.of(readToken),
                connectTimeout, reconnectMinMs, reconnectMaxMs, onEvent);
    }

    public StonyPermsEventStream(
            URI baseUri,
            List<String> readTokens,
            Duration connectTimeout,
            long reconnectMinMs,
            long reconnectMaxMs,
            Consumer<ChangeEvent> onEvent) {
        if (baseUri == null) {
            throw new IllegalArgumentException("baseUri is required");
        }
        List<String> normalizedTokens = new ArrayList<>();
        if (readTokens != null) {
            for (String candidate : readTokens) {
                if (candidate != null && !candidate.isBlank()) {
                    String trimmed = candidate.trim();
                    if (!normalizedTokens.contains(trimmed)) {
                        normalizedTokens.add(trimmed);
                    }
                }
            }
        }
        if (normalizedTokens.isEmpty()) {
            throw new IllegalArgumentException("readToken is required");
        }
        String base = baseUri.toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        this.eventsUri = URI.create(base + "/v1/events");
        this.readTokens = List.copyOf(normalizedTokens);
        this.reconnectMinMs = Math.max(50L, reconnectMinMs);
        this.reconnectMaxMs = Math.max(this.reconnectMinMs, reconnectMaxMs);
        this.onEvent = Objects.requireNonNull(onEvent, "onEvent");
        this.http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(this::runLoop, "stonyperms-sse");
        thread.setDaemon(true);
        this.worker = thread;
        thread.start();
    }

    /** Runs after every successful SSE (re)connect. */
    public void setOnConnect(Runnable onConnect) {
        this.onConnect = onConnect == null ? () -> {} : onConnect;
    }

    /** Registers a listener invoked with the parsed {@code connected} handshake payload. */
    public void setOnHandshake(Consumer<ConnectedHandshake> listener) {
        handshakeListeners.clear();
        if (listener != null) {
            handshakeListeners.add(listener);
        }
    }

    /** Adds a listener invoked with the parsed {@code connected} handshake payload. */
    public void addHandshakeListener(Consumer<ConnectedHandshake> listener) {
        if (listener != null) {
            handshakeListeners.add(listener);
        }
    }

    /** Alias for {@link #setOnHandshake(Consumer)}. */
    public void setOnConnected(Consumer<ConnectedHandshake> listener) {
        setOnHandshake(listener);
    }

    public String lastGeneration() {
        return hubGeneration;
    }

    public long lastRevision() {
        return hubRevision;
    }

    /** Idle/keepalive watchdog timeout; a socket with no bytes for this long is torn down. */
    public void setIdleTimeoutMs(long idleTimeoutMs) {
        if (idleTimeoutMs > 0) {
            this.idleTimeoutMs = idleTimeoutMs;
        }
    }

    public long idleTimeoutMs() {
        return idleTimeoutMs;
    }

    public String generation() {
        return hubGeneration;
    }

    public String hubGeneration() {
        return hubGeneration;
    }

    public long revision() {
        return hubRevision;
    }

    public long hubRevision() {
        return hubRevision;
    }

    public boolean connected() {
        return connected.get();
    }

    public long lastEventAtMillis() {
        return lastEventAtMillis.get();
    }

    public String lastError() {
        return lastError;
    }

    private void runLoop() {
        long backoffMs = reconnectMinMs;
        while (!closed.get()) {
            boolean wasConnected = false;
            try {
                wasConnected = streamOnce(() -> {
                    connected.set(true);
                    lastError = "";
                    try {
                        onConnect.run();
                    } catch (RuntimeException ignored) {
                    }
                });
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception error) {
                if (!closed.get()) {
                    lastError = safeMessage(error);
                }
            } finally {
                connected.set(false);
                closeActiveStream();
            }

            if (closed.get()) {
                break;
            }
            if (wasConnected) {
                backoffMs = reconnectMinMs;
            }
            long waitMs = jitter(backoffMs);
            backoffMs = Math.min(reconnectMaxMs, Math.max(reconnectMinMs, backoffMs * 2));
            waitForReconnect(waitMs);
        }
    }

    private boolean streamOnce(Runnable onConnected) throws Exception {
        HttpResponse<InputStream> response = null;
        for (int attempt = 0; attempt < readTokens.size(); attempt++) {
            String token = readTokens.get(tokenIndex);
            HttpRequest request = HttpRequest.newBuilder(eventsUri)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .header("Authorization", "Bearer " + token)
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();

            CompletableFuture<HttpResponse<InputStream>> future =
                    http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            this.activeFuture = future;
            try {
                response = future.get(Math.max(100L, idleTimeoutMs), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                future.cancel(true);
                activeFuture = null;
                throw new HttpTimeoutException("SSE response headers timed out");
            }
            InputStream attemptStream = response.body();
            this.activeStream = attemptStream;
            if (response.statusCode() == 401 && attempt + 1 < readTokens.size()) {
                if (attemptStream != null) {
                    try {
                        attemptStream.close();
                    } catch (IOException ignored) {
                    }
                }
                closeActiveStream();
                tokenIndex = (tokenIndex + 1) % readTokens.size();
                response = null;
                continue;
            }
            break;
        }
        if (response == null) {
            throw new IOException("SSE stream could not open with any configured token");
        }
        InputStream stream = response.body();
        this.activeStream = stream;

        if (response.statusCode() != 200) {
            String errorBody = "";
            if (stream != null) {
                byte[] buf = stream.readNBytes(4096);
                errorBody = new String(buf, StandardCharsets.UTF_8);
            }
            String code = ApiException.parseSafeErrorCode(errorBody);
            lastError = "HTTP " + response.statusCode() + (code != null ? " (" + code + ")" : "");
            return false;
        }

        lastEventAtMillis.set(System.currentTimeMillis());
        long checkMs = Math.max(50L, Math.min(1000L, idleTimeoutMs / 4L));
        ScheduledFuture<?> watch = watchdog.scheduleAtFixedRate(() -> {
            if (closed.get()) {
                return;
            }
            long last = lastEventAtMillis.get();
            if (last > 0L && System.currentTimeMillis() - last > idleTimeoutMs) {
                lastError = "SSE keepalive timeout";
                closeActiveStream();
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS);

        boolean sawConnected = false;
        try {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String eventName = null;
            StringBuilder data = new StringBuilder();
            String line;
            while (!closed.get() && (line = readLineBounded(reader, MAX_SSE_LINE_CHARS)) != null) {
                lastEventAtMillis.set(System.currentTimeMillis());
                if (line.isEmpty()) {
                    if (eventName != null || data.length() > 0) {
                        if (dispatchFrame(eventName, data.toString(), onConnected)) {
                            sawConnected = true;
                        }
                        eventName = null;
                        data.setLength(0);
                    }
                    continue;
                }
                if (line.startsWith(":")) {
                    lastEventAtMillis.set(System.currentTimeMillis());
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = stripFieldPrefix(line, "event:");
                } else if (line.startsWith("data:")) {
                    String value = stripFieldPrefix(line, "data:");
                    long nextLength = (long) data.length() + (data.length() > 0 ? 1L : 0L) + value.length();
                    if (nextLength > MAX_SSE_FRAME_CHARS) {
                        throw new IOException("SSE frame exceeds " + MAX_SSE_FRAME_CHARS + " character limit");
                    }
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(value);
                }
            }
            }
        } finally {
            watch.cancel(false);
        }
        return sawConnected;
    }

    private ConnectedHandshake parseConnected(String payload) {
        try {
            if (payload == null || payload.isBlank()) {
                return new ConnectedHandshake("", -1L);
            }
            JsonElement parsed = JsonParser.parseString(payload);
            if (parsed == null || !parsed.isJsonObject()) {
                return new ConnectedHandshake("", -1L);
            }
            JsonObject obj = parsed.getAsJsonObject();
            String gen = "";
            JsonElement genEl = obj.get("generation");
            if (genEl != null && !genEl.isJsonNull() && genEl.isJsonPrimitive()) {
                gen = genEl.getAsString();
            }
            long rev = -1L;
            JsonElement revEl = obj.get("revision");
            if (revEl != null && !revEl.isJsonNull() && revEl.isJsonPrimitive()
                    && revEl.getAsJsonPrimitive().isNumber()) {
                rev = revEl.getAsLong();
            }
            return new ConnectedHandshake(gen, rev);
        } catch (RuntimeException ignored) {
            return new ConnectedHandshake("", -1L);
        }
    }

    private boolean dispatchFrame(String eventName, String payload, Runnable onConnected) {
        lastEventAtMillis.set(System.currentTimeMillis());
        if ("connected".equals(eventName)) {
            ConnectedHandshake handshake = parseConnected(payload);
            hubGeneration = handshake.generation();
            if (handshake.revision() >= 0L) {
                hubRevision = handshake.revision();
            }
            onConnected.run();
            for (Consumer<ConnectedHandshake> listener : handshakeListeners) {
                try {
                    listener.accept(handshake);
                } catch (RuntimeException ignored) {
                }
            }
            return true;
        }
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            ChangeEvent parsed = gson.fromJson(payload, ChangeEvent.class);
            if (parsed == null) {
                return false;
            }
            ChangeEvent event = (parsed.type().isEmpty() && eventName != null && !eventName.isEmpty())
                    ? new ChangeEvent(
                            parsed.revision(),
                            eventName,
                            parsed.uuid(),
                            parsed.username(),
                            parsed.group(),
                            parsed.track(),
                            parsed.actor(),
                            parsed.timestamp())
                    : parsed;
            onEvent.accept(event);
        } catch (RuntimeException ignored) {
            // Ignore malformed SSE payloads rather than tearing down the stream.
        }
        return false;
    }

    private static String stripFieldPrefix(String line, String prefix) {
        String rest = line.substring(prefix.length());
        return rest.startsWith(" ") ? rest.substring(1) : rest;
    }

    private static String readLineBounded(BufferedReader reader, int maxChars) throws IOException {
        StringBuilder line = new StringBuilder(128);
        boolean sawAny = false;
        while (true) {
            int ch = reader.read();
            if (ch == -1) {
                return sawAny ? line.toString() : null;
            }
            sawAny = true;
            if (ch == '\n') {
                return line.toString();
            }
            if (ch == '\r') {
                reader.mark(1);
                int next = reader.read();
                if (next != '\n' && next != -1) {
                    reader.reset();
                }
                return line.toString();
            }
            if (line.length() >= maxChars) {
                throw new IOException("SSE line exceeds " + maxChars + " character limit");
            }
            line.append((char) ch);
        }
    }

    private long jitter(long delayMs) {
        long spread = Math.max(1L, delayMs / 5L);
        long delta = ThreadLocalRandom.current().nextLong(-spread, spread + 1L);
        return Math.max(50L, delayMs + delta);
    }

    private void waitForReconnect(long waitMs) {
        synchronized (sleepLock) {
            if (closed.get()) {
                return;
            }
            try {
                sleepLock.wait(waitMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void closeActiveStream() {
        CompletableFuture<HttpResponse<InputStream>> future = this.activeFuture;
        this.activeFuture = null;
        if (future != null) {
            future.cancel(true);
        }
        InputStream stream = this.activeStream;
        this.activeStream = null;
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String safeMessage(Exception error) {
        Throwable cause = error.getCause() != null ? error.getCause() : error;
        return cause.getClass().getSimpleName();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        connected.set(false);
        closeActiveStream();
        synchronized (sleepLock) {
            sleepLock.notifyAll();
        }
        Thread thread = this.worker;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        http.shutdownNow();
        watchdog.shutdownNow();
    }
}
