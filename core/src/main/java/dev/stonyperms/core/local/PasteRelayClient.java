package dev.stonyperms.core.local;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stonyperms.core.ApiException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HTTP client for the untrusted {@code SP1E} ephemeral paste relay ({@code spec/SPEC.md §11.3}).
 *
 * <p>Never follows HTTP redirects, enforces a true wall-clock deadline and bounded stream reads
 * before decryption, and never sends or logs encryption keys.
 */
public final class PasteRelayClient implements AutoCloseable {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration DEFAULT_DELETE_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_UPLOAD_RESPONSE_BYTES = 16 * 1024;

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Duration deleteTimeout;

    public record UploadedPaste(String id, String keyBase64Url) {
    }

    public PasteRelayClient() {
        this(DEFAULT_TIMEOUT, DEFAULT_DELETE_TIMEOUT);
    }

    public PasteRelayClient(Duration requestTimeout, Duration deleteTimeout) {
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        this.deleteTimeout = deleteTimeout == null ? DEFAULT_DELETE_TIMEOUT : deleteTimeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.requestTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Encrypts {@code plaintextJson} locally and uploads the raw {@code SP1E} envelope to {@code pasteUrl}. */
    public UploadedPaste upload(String pasteUrl, byte purpose, byte[] plaintextJson) throws IOException {
        String base = PasteE2E.normalizePasteUrl(pasteUrl);
        if (base.isEmpty()) {
            throw new IOException("paste relay is disabled");
        }
        PasteE2E.SealedPaste sealed = PasteE2E.seal(purpose, plaintextJson);
        URI target = URI.create(base + "/v1/pastes");

        HttpRequest req = HttpRequest.newBuilder(target)
                .timeout(requestTimeout)
                .header("Content-Type", "application/octet-stream")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(sealed.envelope()))
                .build();

        BoundedResult result = sendBounded(req, 201, MAX_UPLOAD_RESPONSE_BYTES);
        int status = result.status();
        if (status >= 300 && status < 400) {
            throw new ApiException(502, "paste_relay_error",
                    "paste relay redirect rejected (HTTP " + status + ")");
        }
        if (status != 201) {
            throw new ApiException(502, "paste_relay_error",
                    "paste relay upload failed (HTTP " + status + ")");
        }
        if (result.overflowed()) {
            throw new ApiException(502, "invalid_relay_response",
                    "paste relay upload response exceeded size limit");
        }
        String id = parsePasteId(result.body());
        if (!PasteE2E.isValidPasteId(id)) {
            throw new ApiException(502, "invalid_paste_id",
                    "paste relay returned invalid paste id");
        }
        return new UploadedPaste(id, sealed.keyBase64Url());
    }

    /**
     * Fetches the raw {@code SP1E} envelope for {@code id} from {@code pasteUrl} using a bounded read
     * capped at {@code MAX_CIPHERTEXT_BYTES} under a wall-clock deadline, then decrypts and verifies it.
     */
    public byte[] download(
            String pasteUrl, String id, byte[] key, byte expectedPurpose, int maxJsonBytes) throws IOException {
        String base = PasteE2E.normalizePasteUrl(pasteUrl);
        if (base.isEmpty()) {
            throw new ApiException(400, "paste_relay_disabled",
                    "web_paste_url is disabled; cannot fetch p1_ paste code");
        }
        if (!PasteE2E.isValidPasteId(id)) {
            throw new ApiException(400, "invalid_code", "invalid paste id");
        }
        URI target = URI.create(base + "/v1/pastes/" + id);

        HttpRequest req = HttpRequest.newBuilder(target)
                .timeout(requestTimeout)
                .header("Accept", "application/octet-stream")
                .GET()
                .build();

        BoundedResult result = sendBounded(req, 200, PasteE2E.MAX_CIPHERTEXT_BYTES);
        int status = result.status();
        if (status >= 300 && status < 400) {
            throw new ApiException(502, "paste_relay_error",
                    "paste relay redirect rejected (HTTP " + status + ")");
        }
        if (status == 404) {
            throw new ApiException(404, "paste_not_found",
                    "paste does not exist or has expired");
        }
        if (status != 200) {
            throw new ApiException(502, "paste_relay_error",
                    "paste relay fetch failed (HTTP " + status + ")");
        }
        if (result.overflowed()) {
            throw new ApiException(400, "payload_too_large",
                    "encrypted paste exceeds " + PasteE2E.MAX_CIPHERTEXT_BYTES + " bytes");
        }
        return PasteE2E.open(result.body(), key, expectedPurpose, maxJsonBytes);
    }

    /**
     * Best-effort asynchronous {@code DELETE /v1/pastes/{id}} to consume applied {@code editor-apply} blobs
     * without blocking the caller after apply succeeds.
     */
    public void deleteApplyPasteBestEffort(String pasteUrl, String id) {
        try {
            String base = PasteE2E.normalizePasteUrl(pasteUrl);
            if (base.isEmpty() || !PasteE2E.isValidPasteId(id)) {
                return;
            }
            URI target = URI.create(base + "/v1/pastes/" + id);
            HttpRequest req = HttpRequest.newBuilder(target)
                    .timeout(deleteTimeout)
                    .DELETE()
                    .build();
            long timeoutMs = Math.max(1L, deleteTimeout.toMillis());
            httpClient.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ignored -> null);
        } catch (Exception ignored) {
            // Best-effort cleanup only.
        }
    }

    @Override
    public void close() {
        httpClient.close();
    }

    private record BoundedResult(int status, byte[] body, boolean overflowed) {
    }

    private BoundedResult sendBounded(HttpRequest req, int expectedBodyStatus, int maxBytes) throws IOException {
        long deadlineNanos = System.nanoTime() + requestTimeout.toNanos();
        AtomicReference<BoundedByteArraySubscriber> activeSub = new AtomicReference<>();
        HttpResponse.BodyHandler<byte[]> handler = info -> {
            if (info.statusCode() != expectedBodyStatus) {
                return new CancelImmediatelySubscriber();
            }
            BoundedByteArraySubscriber sub = new BoundedByteArraySubscriber(maxBytes);
            activeSub.set(sub);
            return sub;
        };

        CompletableFuture<HttpResponse<byte[]>> future = httpClient.sendAsync(req, handler);
        try {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                BoundedByteArraySubscriber sub = activeSub.get();
                if (sub != null) {
                    sub.cancel();
                }
                future.cancel(true);
                throw new ApiException(502, "paste_relay_error",
                        "paste relay request exceeded " + requestTimeout.toMillis() + " ms");
            }
            HttpResponse<byte[]> resp = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            BoundedByteArraySubscriber sub = activeSub.get();
            return new BoundedResult(resp.statusCode(), resp.body(), sub != null && sub.overflowed);
        } catch (TimeoutException timeout) {
            BoundedByteArraySubscriber sub = activeSub.get();
            if (sub != null) {
                sub.cancel();
            }
            future.cancel(true);
            throw new ApiException(502, "paste_relay_error",
                    "paste relay request exceeded " + requestTimeout.toMillis() + " ms");
        } catch (InterruptedException interrupted) {
            BoundedByteArraySubscriber sub = activeSub.get();
            if (sub != null) {
                sub.cancel();
            }
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("paste relay request interrupted", interrupted);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("paste relay request failed", cause);
        }
    }

    static final class CancelImmediatelySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
            result.complete(new byte[0]);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            // Cancelled on subscribe; ignore any buffered items.
        }

        @Override
        public void onError(Throwable throwable) {
            result.complete(new byte[0]);
        }

        @Override
        public void onComplete() {
            result.complete(new byte[0]);
        }
    }

    static final class BoundedByteArraySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream out;
        private volatile Flow.Subscription subscription;
        private int total;
        private volatile boolean overflowed;
        private volatile boolean cancelled;
        private boolean finished;

        BoundedByteArraySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
            this.out = new ByteArrayOutputStream(Math.min(Math.max(maxBytes, 64), 4096));
        }

        void cancel() {
            cancelled = true;
            Flow.Subscription sub = subscription;
            if (sub != null) {
                sub.cancel();
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (cancelled) {
                subscription.cancel();
                result.complete(new byte[0]);
                return;
            }
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (finished || cancelled) {
                return;
            }
            for (ByteBuffer buf : items) {
                int n = buf.remaining();
                if (n > maxBytes - total) {
                    overflowed = true;
                    finished = true;
                    cancel();
                    result.complete(new byte[0]);
                    return;
                }
                byte[] chunk = new byte[n];
                buf.get(chunk);
                out.write(chunk, 0, n);
                total += n;
            }
            if (cancelled) {
                return;
            }
            Flow.Subscription sub = subscription;
            if (sub != null) {
                sub.request(1);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!finished) {
                finished = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!finished) {
                finished = true;
                result.complete(out.toByteArray());
            }
        }
    }

    private static String parsePasteId(byte[] jsonBytes) throws ApiException {
        try {
            JsonElement parsed = JsonParser.parseString(new String(jsonBytes, StandardCharsets.UTF_8));
            if (parsed == null || !parsed.isJsonObject()) {
                throw new ApiException(502, "invalid_relay_response",
                        "paste relay upload response must be a JSON object");
            }
            JsonObject obj = parsed.getAsJsonObject();
            JsonElement idEl = obj.get("id");
            if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isString()) {
                throw new ApiException(502, "invalid_paste_id",
                        "paste relay upload response missing string id");
            }
            return idEl.getAsString();
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException error) {
            throw new ApiException(502, "invalid_relay_response",
                    "paste relay upload response is not valid JSON");
        }
    }
}
