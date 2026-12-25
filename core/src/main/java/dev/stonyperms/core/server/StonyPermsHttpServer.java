package dev.stonyperms.core.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.BatchOp;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.GroupMember;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.MutationResult;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.UsersPage;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.local.JsonLocalStorage;
import dev.stonyperms.core.local.LocalPermissionManager;
import dev.stonyperms.core.local.PortableWebCodec;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Full Gate-compatible HTTP/HTTPS JSON API, SSE event stream ({@code GET /v1/events}),
 * and embedded StonyPermsWeb server backed by {@link LocalPermissionManager}.
 *
 * <p>Implements the exact wire contract of {@code stonyperms-gate/api} so existing Paper,
 * Fabric, and Pumpkin bridge adapters as well as StonyPermsWeb work transparently against
 * a Velocity (or standalone Java) proxy hub.
 */
public final class StonyPermsHttpServer implements AutoCloseable {

    public static final int SCHEMA_VERSION = 1;

    private static final int MAX_REQUEST_BODY_BYTES = 64 << 10;
    private static final int MAX_SESSION_CREATE_BODY_BYTES = 512 << 10;
    private static final int MAX_EDITOR_SAVE_BODY_BYTES = 2 << 20;
    private static final int MAX_CONTEXT_ENTRIES = 16;
    private static final int MAX_CONTEXT_KEY_LEN = 32;
    private static final int MAX_CONTEXT_VALUE_BYTES = 128;
    private static final int MAX_PERMISSION_LEN = 256;
    private static final int MAX_BATCH_PLAYERS = 100;
    private static final int DEFAULT_USERS_LIMIT = 50;
    private static final int MAX_USERS_LIMIT = 200;
    private static final int MAX_ACTOR_LEN = 64;
    private static final int MAX_BATCH_OPERATIONS = 32;
    private static final long SSE_KEEPALIVE_MS = 25_000L;
    private static final UUID NIL_UUID = new UUID(0L, 0L);

    private static final Pattern CONTEXT_KEY_PATTERN = Pattern.compile("^[a-z0-9_-]{1,32}$");
    private static final Pattern ENTITY_NAME_PATTERN = Pattern.compile("^[a-z0-9_+-]{1,64}$");
    private static final Pattern META_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9._:-]{1,64}$");

    private static final Map<String, String> WEB_STATIC_ASSETS = Map.ofEntries(
            Map.entry("/favicon.svg", "favicon.svg|image/svg+xml"),
            Map.entry("/assets/gem-gate.svg", "assets/gem-gate.svg|image/svg+xml"),
            Map.entry("/assets/gem-java.svg", "assets/gem-java.svg|image/svg+xml"),
            Map.entry("/assets/gem-pumpkin.svg", "assets/gem-pumpkin.svg|image/svg+xml"),
            Map.entry("/styles.css", "styles.css|text/css; charset=utf-8"),
            Map.entry("/app.js", "app.js|application/javascript; charset=utf-8"),
            Map.entry("/demo-data.js", "demo-data.js|application/javascript; charset=utf-8"),
            Map.entry("/wiki-data.js", "wiki-data.js|application/javascript; charset=utf-8"));

    private final LocalPermissionManager manager;
    private final HttpServerConfig config;
    private final WebAssetProvider webAssets;
    private final List<byte[]> readTokenBytes;
    private final List<byte[]> writeTokenBytes;
    private final IpRateLimiter readLimiter;
    private final IpRateLimiter writeLimiter;
    private final IdempotencyCache idempotencyCache = new IdempotencyCache();
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger activeSseClients = new AtomicInteger(0);
    private final CopyOnWriteArraySet<BlockingQueue<ChangeEvent>> sseSubscribers = new CopyOnWriteArraySet<>();
    private final Consumer<ChangeEvent> managerEventListener = this::broadcastEvent;

    private volatile long sseKeepaliveMs = SSE_KEEPALIVE_MS;
    private volatile HttpServer httpServer;
    private volatile ExecutorService executor;
    private volatile int boundPort = -1;

    public StonyPermsHttpServer(
            LocalPermissionManager manager,
            HttpServerConfig config,
            WebAssetProvider webAssets) {
        this.manager = Objects.requireNonNull(manager, "manager");
        this.config = Objects.requireNonNull(config, "config");
        this.webAssets = webAssets == null ? WebAssetProvider.empty() : webAssets;
        this.readTokenBytes = config.readTokens().stream()
                .map(t -> t.getBytes(StandardCharsets.UTF_8))
                .toList();
        this.writeTokenBytes = config.writeTokens().stream()
                .map(t -> t.getBytes(StandardCharsets.UTF_8))
                .toList();
        this.readLimiter = IpRateLimiter.createOrNull(config.rateLimitPerSec(), config.rateLimitBurst());
        this.writeLimiter = IpRateLimiter.createOrNull(config.writeRateLimitPerSec(), config.writeRateLimitBurst());
    }

    /** Adjusts SSE keepalive cadence (primarily for unit tests). */
    public void setSseKeepaliveMs(long keepaliveMs) {
        if (keepaliveMs > 0) {
            this.sseKeepaliveMs = keepaliveMs;
        }
    }

    public HttpServerConfig config() {
        return config;
    }

    public int boundPort() {
        return boundPort;
    }

    public String publicBaseUrl() {
        return config.resolvedPublicBaseUrl(boundPort);
    }

    public void start() throws IOException {
        if (closed.get() || !running.compareAndSet(false, true)) {
            return;
        }
        HttpServerConfig.HostPort hp = config.listenHostPort();
        InetSocketAddress addr = hp.host().isEmpty()
                ? new InetSocketAddress(hp.port())
                : new InetSocketAddress(hp.host(), hp.port());

        HttpServer server;
        if (config.tlsEnabled()) {
            SSLContext ssl = PemTlsLoader.load(config.tlsCertFile(), config.tlsKeyFile());
            HttpsServer https = HttpsServer.create(addr, 128);
            https.setHttpsConfigurator(new HttpsConfigurator(ssl) {
                @Override
                public void configure(HttpsParameters params) {
                    SSLParameters sslParams = getSSLContext().getDefaultSSLParameters();
                    sslParams.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                    params.setSSLParameters(sslParams);
                }
            });
            server = https;
        } else {
            server = HttpServer.create(addr, 128);
        }

        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(exec);
        server.createContext("/", this::handleExchange);
        server.start();

        this.httpServer = server;
        this.executor = exec;
        this.boundPort = server.getAddress().getPort();
        this.manager.addEventListener(managerEventListener);
        this.manager.setWebRuntimeConfig(publicBaseUrl(), true, config.pluginVersion());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        manager.removeEventListener(managerEventListener);
        manager.setWebRuntimeConfig(null, false, config.pluginVersion());

        for (BlockingQueue<ChangeEvent> q : sseSubscribers) {
            q.offer(SSE_CLOSE_SENTINEL);
        }
        sseSubscribers.clear();

        HttpServer server = this.httpServer;
        this.httpServer = null;
        if (server != null) {
            server.stop(1);
        }
        ExecutorService exec = this.executor;
        this.executor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    private static final ChangeEvent SSE_CLOSE_SENTINEL =
            new ChangeEvent(-1L, "__close__", "", "", "", "", "", 0L);

    private void broadcastEvent(ChangeEvent event) {
        if (event == null || sseSubscribers.isEmpty()) {
            return;
        }
        for (BlockingQueue<ChangeEvent> q : sseSubscribers) {
            // Non-blocking offer: slow subscribers drop rather than blocking mutations (matching Gate's buffered channel).
            q.offer(event);
        }
    }

    // -------------------------------------------------------------------------
    // Top-level Request Dispatch
    // -------------------------------------------------------------------------

    private void handleExchange(HttpExchange exchange) {
        try {
            applySecurityHeaders(exchange);
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }

            if ("GET".equals(method) && "/healthz".equals(rawPath)) {
                sendJson(exchange, 200, Map.of("status", "ok"));
                return;
            }

            // Embedded Web UI SPA & static assets
            if ("GET".equals(method)) {
                if ("/".equals(rawPath) || "/editor".equals(rawPath) || "/verbose".equals(rawPath)
                        || "/tree".equals(rawPath) || "/wiki".equals(rawPath)) {
                    handleWebHtml(exchange);
                    return;
                }
                String staticSpec = WEB_STATIC_ASSETS.get(rawPath);
                if (staticSpec != null) {
                    int bar = staticSpec.indexOf('|');
                    handleStaticAsset(exchange, staticSpec.substring(0, bar), staticSpec.substring(bar + 1));
                    return;
                }
            }

            if (!rawPath.startsWith("/v1/")) {
                sendError(exchange, 404, "not_found", "endpoint not found");
                return;
            }

            List<String> segs = splitPathSegments(rawPath);
            if (segs.size() < 2) {
                sendError(exchange, 404, "not_found", "endpoint not found");
                return;
            }

            // Ephemeral Web UI session routes (token-authenticated + CORS, no bearer header)
            if (handleWebSessionCorsRoutes(exchange, method, segs)) {
                return;
            }

            // SSE stream (special streaming response)
            if ("GET".equals(method) && segs.size() == 2 && "events".equals(segs.get(1))) {
                if (!checkRateLimit(exchange, readLimiter) || !requireReadAuth(exchange)) {
                    return;
                }
                handleEventsSse(exchange);
                return;
            }

            // Dispatch read vs write routes
            dispatchApiRoute(exchange, method, segs);
        } catch (ApiException error) {
            safeSendError(exchange, error.status(),
                    error.errorCode() != null ? error.errorCode() : "api_error",
                    error.getMessage());
        } catch (IllegalArgumentException error) {
            safeSendError(exchange, 400, "invalid_request", error.getMessage());
        } catch (Exception error) {
            safeSendError(exchange, 500, "internal_error", "internal server error");
        } finally {
            exchange.close();
        }
    }

    private boolean handleWebSessionCorsRoutes(HttpExchange exchange, String method, List<String> segs)
            throws IOException {
        // /v1/editor/sessions/{token} [GET, OPTIONS]
        // /v1/editor/sessions/{token}/save [POST, OPTIONS]
        // /v1/verbose/sessions/{token} [GET, OPTIONS]
        // /v1/tree/sessions/{token} [GET, OPTIONS]
        if (segs.size() >= 4 && "sessions".equals(segs.get(2))) {
            String kind = segs.get(1);
            if ("editor".equals(kind) || "verbose".equals(kind) || "tree".equals(kind)) {
                boolean isSave = "editor".equals(kind) && segs.size() == 5 && "save".equals(segs.get(4));
                boolean isGet = segs.size() == 4;
                if (isGet || isSave) {
                    if ("OPTIONS".equals(method)) {
                        setWebCorsHeaders(exchange);
                        exchange.sendResponseHeaders(204, -1);
                        return true;
                    }
                    if (isGet && "GET".equals(method)) {
                        if (!checkRateLimit(exchange, readLimiter)) return true;
                        setWebCorsHeaders(exchange);
                        String token = segs.get(3).trim();
                        switch (kind) {
                            case "editor" -> {
                                Optional<PortableWebCodec.EditorSessionData> s = manager.getEditorSession(token);
                                if (s.isEmpty()) {
                                    sendError(exchange, 404, "session_not_found", "editor session does not exist or has expired");
                                } else {
                                    sendJson(exchange, 200, s.get());
                                }
                            }
                            case "verbose" -> {
                                Optional<PortableWebCodec.VerboseSessionData> s = manager.getVerboseSession(token);
                                if (s.isEmpty()) {
                                    sendError(exchange, 404, "session_not_found", "verbose session does not exist or has expired");
                                } else {
                                    sendJson(exchange, 200, s.get());
                                }
                            }
                            case "tree" -> {
                                Optional<PortableWebCodec.TreeSessionData> s = manager.getTreeSession(token);
                                if (s.isEmpty()) {
                                    sendError(exchange, 404, "session_not_found", "tree session does not exist or has expired");
                                } else {
                                    sendJson(exchange, 200, s.get());
                                }
                            }
                            default -> sendError(exchange, 404, "not_found", "endpoint not found");
                        }
                        return true;
                    }
                    if (isSave && "POST".equals(method)) {
                        if (!checkRateLimit(exchange, writeLimiter)) return true;
                        setWebCorsHeaders(exchange);
                        String token = segs.get(3).trim();
                        byte[] raw = readBodyBounded(exchange, MAX_EDITOR_SAVE_BODY_BYTES);
                        PortableWebCodec.EditorSavePayload payload = parseJsonStrict(raw, PortableWebCodec.EditorSavePayload.class);
                        LocalPermissionManager.EditorSaveResult result = manager.saveEditorSession(token, payload);
                        Map<String, Object> resp = editorApplyMap(result.summary());
                        if (result.applyCode() != null && !result.applyCode().isEmpty()) {
                            resp.put("applyCode", result.applyCode());
                        }
                        sendJson(exchange, 200, resp);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void dispatchApiRoute(HttpExchange exchange, String method, List<String> segs) throws IOException {
        String resource = segs.get(1);
        switch (resource) {
            case "health" -> {
                if ("GET".equals(method) && segs.size() == 2) {
                    runRead(exchange, this::handleHealth);
                    return;
                }
            }
            case "revision" -> {
                if ("GET".equals(method) && segs.size() == 2) {
                    runRead(exchange, this::handleRevision);
                    return;
                }
            }
            case "players" -> {
                if ("GET".equals(method) && segs.size() == 3) {
                    runRead(exchange, ex -> handlePlayer(ex, segs.get(2)));
                    return;
                }
                if ("POST".equals(method) && segs.size() == 3 && "batch".equals(segs.get(2))) {
                    runRead(exchange, this::handlePlayersBatch);
                    return;
                }
            }
            case "check" -> {
                if ("POST".equals(method) && segs.size() == 2) {
                    runRead(exchange, this::handleCheck);
                    return;
                }
            }
            case "search" -> {
                if ("GET".equals(method) && segs.size() == 2) {
                    runRead(exchange, this::handleSearch);
                    return;
                }
            }
            case "backends" -> {
                if ("POST".equals(method) && segs.size() == 3 && "catalog".equals(segs.get(2))) {
                    runRead(exchange, this::handleBackendCatalog);
                    return;
                }
            }
            case "users" -> {
                if (dispatchUsersRoute(exchange, method, segs)) return;
            }
            case "groups" -> {
                if (dispatchGroupsRoute(exchange, method, segs)) return;
            }
            case "tracks" -> {
                if (dispatchTracksRoute(exchange, method, segs)) return;
            }
            case "logs" -> {
                if ("GET".equals(method) && segs.size() == 2) {
                    runWrite(exchange, false, (ex, body) -> handleLogs(ex));
                    return;
                }
            }
            case "reload" -> {
                if ("POST".equals(method) && segs.size() == 2) {
                    runWrite(exchange, true, (ex, body) -> handleReload(ex));
                    return;
                }
            }
            case "bulkupdate" -> {
                if ("POST".equals(method) && segs.size() == 2) {
                    runWrite(exchange, true, this::handleBulkUpdate);
                    return;
                }
            }
            case "editor" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, this::handleCreateEditorSession);
                    return;
                }
                if ("POST".equals(method) && segs.size() == 3 && "applyedits".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, this::handleApplyEdits);
                    return;
                }
            }
            case "verbose" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, this::handleCreateVerboseSession);
                    return;
                }
            }
            case "tree" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, this::handleCreateTreeSession);
                    return;
                }
            }
            default -> {
            }
        }
        sendError(exchange, 404, "not_found", "endpoint not found");
    }

    private boolean dispatchUsersRoute(HttpExchange exchange, String method, List<String> segs) throws IOException {
        if (segs.size() == 2) {
            if ("GET".equals(method)) {
                runRead(exchange, this::handleUsers);
                return true;
            }
            if ("POST".equals(method)) {
                runWrite(exchange, true, this::handleEnsureUser);
                return true;
            }
            return false;
        }
        if (segs.size() == 4 && "by-name".equals(segs.get(2)) && "GET".equals(method)) {
            runRead(exchange, ex -> handleUserByName(ex, segs.get(3)));
            return true;
        }
        String id = segs.get(2);
        if (segs.size() == 3) {
            if ("GET".equals(method)) {
                runRead(exchange, ex -> handleUser(ex, id));
                return true;
            }
            if ("DELETE".equals(method)) {
                runWrite(exchange, true, (ex, body) -> handleDeleteUser(ex, id));
                return true;
            }
            return false;
        }
        String sub = segs.get(3);
        if (segs.size() == 4) {
            return switch (sub) {
                case "parents" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserAddParent(ex, id, body));
                        yield true;
                    }
                    yield false;
                }
                case "primary-group" -> {
                    if ("PUT".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserPrimaryGroup(ex, id, body));
                        yield true;
                    }
                    yield false;
                }
                case "permissions" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetPermission(ex, true, id, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeletePermission(ex, true, id, body));
                        yield true;
                    }
                    yield false;
                }
                case "prefixes" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetAffix(ex, true, true, id, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, true, true, id, null, body));
                        yield true;
                    }
                    yield false;
                }
                case "suffixes" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetAffix(ex, true, false, id, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, true, false, id, null, body));
                        yield true;
                    }
                    yield false;
                }
                case "promote" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserTrackAction(ex, id, true, body));
                        yield true;
                    }
                    yield false;
                }
                case "demote" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserTrackAction(ex, id, false, body));
                        yield true;
                    }
                    yield false;
                }
                case "clear" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserClear(ex, id, body));
                        yield true;
                    }
                    yield false;
                }
                case "batch" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserBatch(ex, id, body));
                        yield true;
                    }
                    yield false;
                }
                default -> false;
            };
        }
        if (segs.size() == 5) {
            String param = segs.get(4);
            return switch (sub) {
                case "parents" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserRemoveParent(ex, id, param));
                        yield true;
                    }
                    yield false;
                }
                case "meta" -> {
                    if ("PUT".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetMeta(ex, true, id, param, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteMeta(ex, true, id, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "prefixes" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, true, true, id, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "suffixes" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, true, false, id, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "tracks" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserTrackSet(ex, id, param, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleUserTrackClear(ex, id, param));
                        yield true;
                    }
                    yield false;
                }
                default -> false;
            };
        }
        return false;
    }

    private boolean dispatchGroupsRoute(HttpExchange exchange, String method, List<String> segs) throws IOException {
        if (segs.size() == 2) {
            if ("GET".equals(method)) {
                runRead(exchange, this::handleGroups);
                return true;
            }
            if ("POST".equals(method)) {
                runWrite(exchange, true, this::handleCreateGroup);
                return true;
            }
            return false;
        }
        String name = segs.get(2);
        if (segs.size() == 3) {
            if ("GET".equals(method)) {
                runRead(exchange, ex -> handleGroup(ex, name));
                return true;
            }
            if ("PATCH".equals(method)) {
                runWrite(exchange, true, (ex, body) -> handlePatchGroup(ex, name, body));
                return true;
            }
            if ("DELETE".equals(method)) {
                runWrite(exchange, true, (ex, body) -> handleDeleteGroup(ex, name));
                return true;
            }
            return false;
        }
        String sub = segs.get(3);
        if (segs.size() == 4) {
            return switch (sub) {
                case "members" -> {
                    if ("GET".equals(method)) {
                        runRead(exchange, ex -> handleGroupMembers(ex, name));
                        yield true;
                    }
                    yield false;
                }
                case "permissions" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetPermission(ex, false, name, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeletePermission(ex, false, name, body));
                        yield true;
                    }
                    yield false;
                }
                case "parents" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleGroupAddParent(ex, name, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleGroupRemoveParent(ex, name, null, body));
                        yield true;
                    }
                    yield false;
                }
                case "prefixes" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetAffix(ex, false, true, name, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, false, true, name, null, body));
                        yield true;
                    }
                    yield false;
                }
                case "suffixes" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetAffix(ex, false, false, name, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, false, false, name, null, body));
                        yield true;
                    }
                    yield false;
                }
                default -> false;
            };
        }
        if (segs.size() == 5) {
            String param = segs.get(4);
            return switch (sub) {
                case "parents" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleGroupRemoveParent(ex, name, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "meta" -> {
                    if ("PUT".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectSetMeta(ex, false, name, param, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteMeta(ex, false, name, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "prefixes" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, false, true, name, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "suffixes" -> {
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleSubjectDeleteAffix(ex, false, false, name, param, body));
                        yield true;
                    }
                    yield false;
                }
                case "tracks" -> {
                    if ("POST".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleGroupTrackSet(ex, name, param, body));
                        yield true;
                    }
                    if ("DELETE".equals(method)) {
                        runWrite(exchange, true, (ex, body) -> handleGroupTrackClear(ex, name, param));
                        yield true;
                    }
                    yield false;
                }
                default -> false;
            };
        }
        return false;
    }

    private boolean dispatchTracksRoute(HttpExchange exchange, String method, List<String> segs) throws IOException {
        if (segs.size() == 2) {
            if ("GET".equals(method)) {
                runRead(exchange, this::handleTracks);
                return true;
            }
            if ("POST".equals(method)) {
                runWrite(exchange, true, this::handleCreateTrack);
                return true;
            }
            return false;
        }
        if (segs.size() == 3) {
            String name = segs.get(2);
            if ("GET".equals(method)) {
                runRead(exchange, ex -> handleTrack(ex, name));
                return true;
            }
            if ("PUT".equals(method)) {
                runWrite(exchange, true, (ex, body) -> handlePutTrack(ex, name, body));
                return true;
            }
            if ("DELETE".equals(method)) {
                runWrite(exchange, true, (ex, body) -> handleDeleteTrack(ex, name));
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Middleware: Security Headers, Auth, Rate Limit, Idempotency
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface ReadAction {
        void handle(HttpExchange exchange) throws IOException;
    }

    @FunctionalInterface
    private interface WriteAction {
        ResponsePayload handle(HttpExchange exchange, byte[] body) throws IOException;
    }

    private record ResponsePayload(int status, Map<String, String> headers, byte[] body) {
    }

    private void runRead(HttpExchange exchange, ReadAction action) throws IOException {
        if (!checkRateLimit(exchange, readLimiter) || !requireReadAuth(exchange)) {
            return;
        }
        action.handle(exchange);
    }

    private void runWrite(HttpExchange exchange, boolean idempotent, WriteAction action) throws IOException {
        runWrite(exchange, idempotent, MAX_REQUEST_BODY_BYTES, action);
    }

    private void runWrite(HttpExchange exchange, boolean idempotent, int maxBodyBytes, WriteAction action)
            throws IOException {
        if (!checkRateLimit(exchange, writeLimiter) || !requireWriteAuth(exchange)) {
            return;
        }
        String idempKey = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if (!idempotent || idempKey == null) {
            byte[] body = readBodyBounded(exchange, maxBodyBytes);
            ResponsePayload res = action.handle(exchange, body);
            writeResponsePayload(exchange, res, false);
            return;
        }
        if (!IdempotencyCache.isValidKey(idempKey)) {
            sendError(exchange, 400, "invalid_idempotency_key",
                    "Idempotency-Key must be 1-128 printable ASCII characters");
            return;
        }
        byte[] body = readBodyBounded(exchange, maxBodyBytes);
        byte[] digest = IdempotencyCache.requestDigest(exchange.getRequestURI().getRawQuery(), body);
        String cacheKey = exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath() + "\0" + idempKey;

        while (true) {
            IdempotencyCache.AcquireResult ar = idempotencyCache.acquire(cacheKey, digest);
            if (ar.conflict()) {
                sendError(exchange, 409, "idempotency_conflict",
                        "Idempotency-Key was reused with different request parameters or body");
                return;
            }
            if (ar.cached() != null) {
                writeCapturedResponse(exchange, ar.cached(), true);
                return;
            }
            if (ar.waitFuture() != null) {
                try {
                    ar.waitFuture().get(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    sendError(exchange, 503, "idempotency_timeout", "concurrent idempotent request timed out");
                    return;
                }
                continue;
            }

            IdempotencyCache.Entry entry = ar.acquired();
            boolean completed = false;
            try {
                ResponsePayload res;
                try {
                    res = action.handle(exchange, body);
                } catch (ApiException apiErr) {
                    res = errorPayload(apiErr.status(),
                            apiErr.errorCode() != null ? apiErr.errorCode() : "api_error",
                            apiErr.getMessage());
                } catch (IllegalArgumentException argErr) {
                    res = errorPayload(400, "invalid_request", argErr.getMessage());
                }
                if (res.status() < 500) {
                    Map<String, List<String>> hdrs = new LinkedHashMap<>();
                    for (Map.Entry<String, String> h : res.headers().entrySet()) {
                        hdrs.put(h.getKey(), List.of(h.getValue()));
                    }
                    idempotencyCache.complete(entry, new IdempotencyCache.CapturedResponse(res.status(), hdrs, res.body()));
                } else {
                    idempotencyCache.abort(entry);
                }
                completed = true;
                writeResponsePayload(exchange, res, false);
                return;
            } finally {
                if (!completed) {
                    idempotencyCache.abort(entry);
                }
            }
        }
    }

    private boolean checkRateLimit(HttpExchange exchange, IpRateLimiter limiter) throws IOException {
        if (limiter == null) {
            return true;
        }
        String ip = clientIp(exchange);
        if (!limiter.allow(ip)) {
            exchange.getResponseHeaders().set("Retry-After", "1");
            sendError(exchange, 429, "rate_limited", "rate limit exceeded; retry shortly");
            return false;
        }
        return true;
    }

    private boolean requireReadAuth(HttpExchange exchange) throws IOException {
        byte[] got = extractBearerToken(exchange);
        boolean isRead = matchesAnyToken(got, readTokenBytes);
        boolean isWrite = config.writeEnabled() && matchesAnyToken(got, writeTokenBytes);
        if (!isRead && !isWrite) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"stonyperms\"");
            sendError(exchange, 401, "unauthorized", "a valid bearer token is required");
            return false;
        }
        return true;
    }

    private boolean requireWriteAuth(HttpExchange exchange) throws IOException {
        byte[] got = extractBearerToken(exchange);
        boolean isRead = matchesAnyToken(got, readTokenBytes);
        boolean isWrite = config.writeEnabled() && matchesAnyToken(got, writeTokenBytes);
        if (!isRead && !isWrite) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"stonyperms\"");
            sendError(exchange, 401, "unauthorized", "a valid bearer token is required");
            return false;
        }
        if (!config.writeEnabled()) {
            sendError(exchange, 403, "writes_disabled", "HTTP API write endpoints are disabled");
            return false;
        }
        if (!isWrite) {
            sendError(exchange, 403, "insufficient_scope", "a write-tier bearer token is required");
            return false;
        }
        return true;
    }

    private static byte[] extractBearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || header.length() <= 7) {
            return null;
        }
        if (!header.regionMatches(true, 0, "bearer ", 0, 7)) {
            return null;
        }
        String trimmed = header.substring(7).trim();
        return trimmed.isEmpty() ? null : trimmed.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean matchesAnyToken(byte[] got, List<byte[]> valid) {
        if (got == null || got.length == 0 || valid.isEmpty()) {
            return false;
        }
        boolean matched = false;
        for (byte[] candidate : valid) {
            if (MessageDigest.isEqual(got, candidate)) {
                matched = true;
            }
        }
        return matched;
    }

    private static void applySecurityHeaders(HttpExchange exchange) {
        Headers h = exchange.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Cache-Control", "no-store");
    }

    private static void setWebCorsHeaders(HttpExchange exchange) {
        Headers h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");
        h.set("Access-Control-Max-Age", "600");
    }

    // -------------------------------------------------------------------------
    // Embedded Web UI Handlers
    // -------------------------------------------------------------------------

    private void handleWebHtml(HttpExchange exchange) throws IOException {
        byte[] page = webAssets.load("index.html");
        if (page == null) {
            sendError(exchange, 404, "asset_not_found", "requested web asset does not exist");
            return;
        }
        byte[] body = WebAssetProvider.injectWebVersion(page, config.pluginVersion());
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void handleStaticAsset(HttpExchange exchange, String filename, String contentType) throws IOException {
        byte[] data = webAssets.load(filename);
        if (data == null) {
            sendError(exchange, 404, "asset_not_found", "requested web asset does not exist");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "public, max-age=300");
        exchange.sendResponseHeaders(200, data.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(data);
        }
    }

    // -------------------------------------------------------------------------
    // SSE Handler (GET /v1/events)
    // -------------------------------------------------------------------------

    private void handleEventsSse(HttpExchange exchange) throws IOException {
        if (!config.sseEnabled()) {
            sendError(exchange, 503, "sse_disabled", "SSE event stream is disabled");
            return;
        }
        if (!acquireSseSlot()) {
            sendError(exchange, 503, "sse_capacity_exceeded", "too many concurrent SSE clients");
            return;
        }
        BlockingQueue<ChangeEvent> queue = new LinkedBlockingQueue<>(64);
        sseSubscribers.add(queue);
        try {
            Headers h = exchange.getResponseHeaders();
            h.set("Content-Type", "text/event-stream");
            h.set("Cache-Control", "no-cache");
            h.set("X-Accel-Buffering", "no");

            Map<String, Object> connected = new LinkedHashMap<>();
            connected.put("revision", manager.revision());
            connected.put("generation", manager.generation());
            byte[] initialFrame = ("event: connected\ndata: " + gson.toJson(connected) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write(initialFrame);
            out.flush();

            while (running.get() && !closed.get()) {
                ChangeEvent ev;
                try {
                    ev = queue.poll(sseKeepaliveMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (ev == SSE_CLOSE_SENTINEL) {
                    break;
                }
                byte[] frame;
                if (ev == null) {
                    frame = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
                } else {
                    frame = ("event: " + ev.type() + "\ndata: " + gson.toJson(ev) + "\n\n")
                            .getBytes(StandardCharsets.UTF_8);
                }
                out.write(frame);
                out.flush();
            }
        } catch (IOException ignored) {
            // Client disconnected.
        } finally {
            sseSubscribers.remove(queue);
            activeSseClients.decrementAndGet();
        }
    }

    private boolean acquireSseSlot() {
        int max = config.sseMaxClients();
        while (true) {
            int cur = activeSseClients.get();
            if (cur >= max) {
                return false;
            }
            if (activeSseClients.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Read-Tier Handlers
    // -------------------------------------------------------------------------

    private void handleHealth(HttpExchange exchange) throws IOException {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "ok");
        resp.put("schemaVersion", SCHEMA_VERSION);
        resp.put("revision", manager.revision());
        resp.put("writeEnabled", config.writeEnabled());
        resp.put("sseEnabled", config.sseEnabled());
        sendJson(exchange, 200, resp);
    }

    private void handleRevision(HttpExchange exchange) throws IOException {
        sendJson(exchange, 200, Map.of("revision", manager.revision()));
    }

    private void handlePlayer(HttpExchange exchange, String rawUuid) throws IOException {
        UUID id = parseUuid(rawUuid);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        writePlayerSnapshot(exchange, id, contexts);
    }

    private void writePlayerSnapshot(HttpExchange exchange, UUID id, Map<String, String> contexts) throws IOException {
        Snapshot raw = manager.effectiveSnapshot(id, contexts);
        Snapshot snap = withConfiguredTtl(raw);
        String etag = computeSnapshotETag(manager.generation(), snap);

        Headers h = exchange.getResponseHeaders();
        h.set("ETag", etag);
        h.set("X-StonyPerms-Revision", Long.toString(snap.revision()));
        h.set("Cache-Control", "private, max-age=0, must-revalidate");

        String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
        if (etagMatches(ifNoneMatch, etag)) {
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendJson(exchange, 200, snap);
    }

    private void handlePlayersBatch(HttpExchange exchange) throws IOException {
        JsonObject obj = parseJsonObject(readBodyBounded(exchange, MAX_REQUEST_BODY_BYTES));
        JsonArray uuidsArr = obj.has("uuids") && obj.get("uuids").isJsonArray() ? obj.getAsJsonArray("uuids") : new JsonArray();
        if (uuidsArr.size() > MAX_BATCH_PLAYERS) {
            throw new ApiException(400, "invalid_batch", "at most 100 uuids are allowed per batch");
        }
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        List<UUID> ids = new ArrayList<>(uuidsArr.size());
        for (JsonElement el : uuidsArr) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new ApiException(400, "invalid_uuid", "every entry in uuids must be a valid non-nil UUID");
            }
            UUID parsed = parseUuid(el.getAsString());
            if (NIL_UUID.equals(parsed)) {
                throw new ApiException(400, "invalid_uuid", "every entry in uuids must be a valid non-nil UUID");
            }
            ids.add(parsed);
        }

        Map<String, Snapshot> players = new LinkedHashMap<>(ids.size());
        long rev = manager.revision();
        for (UUID id : ids) {
            Snapshot s = withConfiguredTtl(manager.effectiveSnapshot(id, contexts));
            rev = s.revision();
            players.put(id.toString(), s);
        }
        exchange.getResponseHeaders().set("X-StonyPerms-Revision", Long.toString(rev));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("schemaVersion", SCHEMA_VERSION);
        resp.put("revision", rev);
        resp.put("players", players);
        sendJson(exchange, 200, resp);
    }

    private void handleCheck(HttpExchange exchange) throws IOException {
        JsonObject obj = parseJsonObject(readBodyBounded(exchange, MAX_REQUEST_BODY_BYTES));
        UUID id = parseUuid(getString(obj, "uuid"));
        String permission = getString(obj, "permission").trim();
        if (permission.isEmpty() || permission.length() > MAX_PERMISSION_LEN) {
            throw new ApiException(400, "invalid_permission", "permission must be 1-256 characters");
        }
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        CheckResult res = manager.check(id, permission, contexts);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("value", res.value());
        resp.put("source", res.source());
        resp.put("revision", res.revision());
        sendJson(exchange, 200, resp);
    }

    private void handleUsers(HttpExchange exchange) throws IOException {
        Map<String, String> q = parseQueryParams(exchange);
        String groupFilter = q.getOrDefault("group", "").trim();
        int limit = DEFAULT_USERS_LIMIT;
        String rawLimit = q.getOrDefault("limit", "").trim();
        if (!rawLimit.isEmpty()) {
            int parsed = parseIntOrThrow(rawLimit, "invalid_query", "limit must be a positive integer");
            if (parsed <= 0) {
                throw new ApiException(400, "invalid_query", "limit must be a positive integer");
            }
            limit = Math.min(parsed, MAX_USERS_LIMIT);
        }
        int offset = 0;
        String rawOffset = q.getOrDefault("offset", "").trim();
        if (!rawOffset.isEmpty()) {
            int parsed = parseIntOrThrow(rawOffset, "invalid_query", "offset must be a non-negative integer");
            if (parsed < 0) {
                throw new ApiException(400, "invalid_query", "offset must be a non-negative integer");
            }
            offset = parsed;
        }
        UsersPage page = manager.listUsers(groupFilter, offset, limit);
        sendJson(exchange, 200, page);
    }

    private void handleUserByName(HttpExchange exchange, String rawUsername) throws IOException {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (username.isEmpty()) {
            throw new ApiException(400, "invalid_username", "username cannot be empty");
        }
        UserRecord user = manager.resolveUserByName(username)
                .orElseThrow(() -> new ApiException(404, "user_not_found", "user does not exist"));
        Map<String, String> q = parseQueryParams(exchange);
        if ("true".equalsIgnoreCase(q.getOrDefault("effective", "").trim())) {
            q.remove("effective");
            Map<String, String> contexts = parseContextsFromQuery(q);
            writePlayerSnapshot(exchange, user.uuid(), contexts);
            return;
        }
        sendJson(exchange, 200, userRecordMap(manager.revision(), user));
    }

    private void handleUser(HttpExchange exchange, String rawId) throws IOException {
        String id = rawId == null ? "" : rawId.trim();
        if (id.isEmpty()) {
            throw new ApiException(400, "invalid_user", "user identifier cannot be empty");
        }
        UserRecord user = manager.fetchUser(id);
        sendJson(exchange, 200, userRecordMap(manager.revision(), user));
    }

    private void handleGroups(HttpExchange exchange) throws IOException {
        List<JsonLocalStorage.StoredGroup> groups = manager.fetchGroups().stream()
                .map(JsonLocalStorage::toStoredGroup)
                .toList();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("revision", manager.revision());
        resp.put("groups", groups);
        sendJson(exchange, 200, resp);
    }

    private void handleGroup(HttpExchange exchange, String rawName) throws IOException {
        GroupRecord g = manager.fetchGroup(rawName);
        sendJson(exchange, 200, groupRecordMap(manager.revision(), g));
    }

    private void handleGroupMembers(HttpExchange exchange, String rawName) throws IOException {
        String name = rawName == null ? "" : rawName.trim().toLowerCase(Locale.ROOT);
        List<GroupMember> members = manager.fetchGroupMembers(name);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("revision", manager.revision());
        resp.put("group", name);
        resp.put("members", members);
        sendJson(exchange, 200, resp);
    }

    private void handleTracks(HttpExchange exchange) throws IOException {
        List<JsonLocalStorage.StoredTrack> tracks = manager.fetchTracks().stream()
                .map(JsonLocalStorage::toStoredTrack)
                .toList();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("revision", manager.revision());
        resp.put("tracks", tracks);
        sendJson(exchange, 200, resp);
    }

    private void handleTrack(HttpExchange exchange, String rawName) throws IOException {
        TrackRecord tr = manager.fetchTrack(rawName);
        sendJson(exchange, 200, trackRecordMap(manager.revision(), tr));
    }

    private void handleSearch(HttpExchange exchange) throws IOException {
        Map<String, String> q = parseQueryParams(exchange);
        String query = q.getOrDefault("q", "").trim();
        if (query.isEmpty()) {
            query = q.getOrDefault("query", "").trim();
        }
        if (query.isEmpty()) {
            throw new ApiException(400, "invalid_query", "query parameter q is required");
        }
        SearchResultRecord res = manager.search(query);
        sendJson(exchange, 200, res);
    }

    private void handleBackendCatalog(HttpExchange exchange) throws IOException {
        byte[] raw = readBodyBounded(exchange, MAX_EDITOR_SAVE_BODY_BYTES);
        JsonObject obj = parseJsonObject(raw);
        String server = getString(obj, "server").trim();
        if (server.isEmpty()) {
            throw new ApiException(400, "invalid_server", "server is required");
        }
        List<String> perms = getStringList(obj, "permissions");
        Map<String, List<String>> contexts = getStringListMap(obj, "contexts");
        int[] counts = manager.registerBackendCatalog(server, perms, contexts);
        LocalPermissionManager.BackendCatalogSnapshot snap = manager.backendCatalogSnapshot();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("server", server);
        resp.put("permissions", counts[0]);
        if (!snap.contexts().isEmpty()) {
            resp.put("contexts", snap.contexts());
        }
        sendJson(exchange, 200, resp);
    }

    // -------------------------------------------------------------------------
    // Write-Tier User Handlers
    // -------------------------------------------------------------------------

    private ResponsePayload handleEnsureUser(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String rawUuid = getString(obj, "uuid").trim();
        String username = getString(obj, "username").trim();
        String primaryGroup = getString(obj, "primaryGroup").trim();
        boolean createOffline = getBoolean(obj, "createOffline", false);

        UUID uuid = rawUuid.isEmpty() ? null : parseNonNilUuid(rawUuid);
        MutationResult res = manager.resolveOrCreateUser(uuid, username, primaryGroup, createOffline, actor);
        if (!primaryGroup.isEmpty() && !res.created() && res.user() != null
                && !res.user().primaryGroup().equalsIgnoreCase(primaryGroup)) {
            res = manager.setPrimaryGroup(res.user().uuid().toString(), primaryGroup, actor);
        }
        int status = res.created() ? 201 : 200;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("created", res.created());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(status, res.revision(), payload);
    }

    private ResponsePayload handleDeleteUser(HttpExchange exchange, String id) throws IOException {
        String actor = parseActorHeader(exchange);
        StonyPermsClient.DeleteUserOutcome outcome = manager.deleteUser(id, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", outcome.mutation().revision());
        payload.put("deleted", true);
        payload.put("uuid", outcome.deletedUuid().toString());
        return jsonPayload(200, outcome.mutation().revision(), payload);
    }

    private ResponsePayload handleUserAddParent(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        String rawMode = getString(obj, "mode").trim().toLowerCase(Locale.ROOT);
        String rawMod = getString(obj, "modifier").trim().toLowerCase(Locale.ROOT);
        ParentMode mode = parseParentMode(rawMode, rawMod);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, mode == ParentMode.ACCUMULATE);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        boolean setPrimary = getBoolean(obj, "setPrimary", false);
        MutationResult res = manager.setParent(id, group, mode, duration, expiry, contexts, setPrimary, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    private ResponsePayload handleUserRemoveParent(HttpExchange exchange, String id, String group) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> q = parseQueryParams(exchange);
        boolean tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
        Map<String, String> contexts = parseContextsFromQuery(q);
        long revBefore = manager.revision();
        MutationResult res = manager.removeParent(id, group, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    private ResponsePayload handleUserPrimaryGroup(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        MutationResult res = manager.setPrimaryGroup(id, group, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    private ResponsePayload handleSubjectSetPermission(HttpExchange exchange, boolean isUser, String subject, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        String key = getString(obj, "key");
        boolean val = getBoolean(obj, "value", true);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setPermission(subject, key, val, duration, expiry, contexts, modifier, actor)
                : manager.setGroupPermission(subject, key, val, duration, expiry, contexts, modifier, actor);
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleSubjectDeletePermission(
            HttpExchange exchange, boolean isUser, String subject, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        String key;
        Map<String, String> contexts;
        boolean tempOnly;
        if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            key = getString(obj, "key");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            key = q.remove("key");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.unsetPermission(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupPermission(subject, key, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "node_not_found", "permission node does not exist");
        }
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleSubjectSetMeta(
            HttpExchange exchange, boolean isUser, String subject, String key, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        if (!META_KEY_PATTERN.matcher(key == null ? "" : key).matches()) {
            throw new ApiException(400, "invalid_meta_key", "meta key must match ^[a-zA-Z0-9._:-]{1,64}$");
        }
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        String val = getString(obj, "value");
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        String modifier = parseTempModifier(getString(obj, "modifier"));
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setMeta(subject, key, val, duration, expiry, contexts, modifier, actor)
                : manager.setGroupMeta(subject, key, val, duration, expiry, contexts, modifier, actor);
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleSubjectDeleteMeta(
            HttpExchange exchange, boolean isUser, String subject, String key, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        if (!META_KEY_PATTERN.matcher(key == null ? "" : key).matches()) {
            throw new ApiException(400, "invalid_meta_key", "meta key must match ^[a-zA-Z0-9._:-]{1,64}$");
        }
        Map<String, String> contexts;
        boolean tempOnly;
        if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.unsetMeta(subject, key, contexts, tempOnly, actor)
                : manager.unsetGroupMeta(subject, key, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "meta_not_found", "meta key does not exist");
        }
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleSubjectSetAffix(
            HttpExchange exchange, boolean isUser, boolean isPrefix, String subject, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        if (isUser) {
            ensureWriteUser(subject, actor);
        }
        JsonObject obj = parseJsonObject(body);
        int priority = getInt(obj, "priority", 0);
        String value = getString(obj, "value");
        String mode = getString(obj, "mode").trim().toLowerCase(Locale.ROOT);
        if (!mode.isEmpty() && !mode.equals("add") && !mode.equals("set")) {
            throw new ApiException(400, "invalid_mode", "mode must be add or set");
        }
        String modifier = parseTempModifier(getString(obj, "modifier"));
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, false);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = isUser
                ? manager.setAffix(subject, isPrefix, priority, value, duration, expiry, contexts, mode, modifier, actor)
                : manager.setGroupAffix(subject, isPrefix, priority, value, duration, expiry, contexts, mode, modifier, actor);
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleSubjectDeleteAffix(
            HttpExchange exchange, boolean isUser, boolean isPrefix, String subject, String pathPriority, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> q = parseQueryParams(exchange);
        int priority;
        String value = "";
        Map<String, String> contexts;
        boolean tempOnly;

        if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            if (pathPriority != null && !pathPriority.isBlank()) {
                priority = parseIntOrThrow(pathPriority, "invalid_priority", "priority must be an integer");
            } else if (obj.has("priority") && !obj.get("priority").isJsonNull()) {
                priority = obj.get("priority").getAsInt();
            } else {
                throw new ApiException(400, "invalid_priority", "priority is required");
            }
            value = getString(obj, "value");
            contexts = parseContextsObject(obj.get("contexts"));
            tempOnly = getBoolean(obj, "tempOnly", false);
        } else {
            if (pathPriority != null && !pathPriority.isBlank()) {
                priority = parseIntOrThrow(pathPriority, "invalid_priority", "priority must be an integer");
            } else if (q.containsKey("priority")) {
                priority = parseIntOrThrow(q.get("priority"), "invalid_priority", "priority must be an integer");
            } else {
                throw new ApiException(400, "invalid_priority", "priority is required");
            }
            value = q.getOrDefault("value", "");
            tempOnly = "true".equalsIgnoreCase(q.getOrDefault("tempOnly", ""));
            q.remove("priority");
            q.remove("value");
            q.remove("tempOnly");
            contexts = parseContextsFromQuery(q);
        }

        long revBefore = manager.revision();
        MutationResult res = isUser
                ? manager.removeAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor)
                : manager.removeGroupAffix(subject, isPrefix, priority, value, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404,
                    isPrefix ? "prefix_not_found" : "suffix_not_found",
                    (isPrefix ? "prefix" : "suffix") + " priority does not exist");
        }
        return isUser
                ? jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()))
                : jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleUserTrackAction(HttpExchange exchange, String id, boolean promote, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        if (promote) {
            ensureWriteUser(id, actor);
        }
        JsonObject obj = parseJsonObject(body);
        String track = getString(obj, "track");
        TrackActionResult res = manager.stepUserTrack(id, track, promote, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("fromGroup", res.fromGroup());
        payload.put("toGroup", res.toGroup());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleUserClear(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        String scope = "all";
        if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            String s = getString(obj, "scope").trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) {
                scope = s;
            }
        }
        MutationResult res = manager.clearUser(id, scope, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    private ResponsePayload handleUserBatch(HttpExchange exchange, String id, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        JsonArray arr = obj.has("operations") && obj.get("operations").isJsonArray()
                ? obj.getAsJsonArray("operations") : null;
        if (arr == null || arr.isEmpty() || arr.size() > MAX_BATCH_OPERATIONS) {
            throw new ApiException(400, "invalid_batch", "operations must contain 1-32 items");
        }
        List<BatchOp> ops = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) {
                throw new ApiException(400, "invalid_batch", "each batch operation must be an object");
            }
            JsonObject o = el.getAsJsonObject();
            String op = getString(o, "op");
            String group = o.has("group") && !o.get("group").isJsonNull() ? o.get("group").getAsString() : null;
            String key = o.has("key") && !o.get("key").isJsonNull() ? o.get("key").getAsString() : null;
            Object val = null;
            if (o.has("value") && !o.get("value").isJsonNull()) {
                JsonElement ve = o.get("value");
                if (ve.isJsonPrimitive()) {
                    var prim = ve.getAsJsonPrimitive();
                    if (prim.isBoolean()) val = prim.getAsBoolean();
                    else if (prim.isString()) val = prim.getAsString();
                    else if (prim.isNumber()) val = prim.getAsNumber();
                }
            }
            Integer priority = o.has("priority") && !o.get("priority").isJsonNull() ? o.get("priority").getAsInt() : null;
            Long duration = o.has("durationSeconds") && !o.get("durationSeconds").isJsonNull()
                    ? o.get("durationSeconds").getAsLong() : null;
            Long expiry = o.has("expiry") && !o.get("expiry").isJsonNull() ? o.get("expiry").getAsLong() : null;
            Map<String, String> contexts = parseContextsObject(o.get("contexts"));
            Boolean setPrimary = o.has("setPrimary") && !o.get("setPrimary").isJsonNull()
                    ? o.get("setPrimary").getAsBoolean() : null;
            ops.add(new BatchOp(op, group, key, val, priority, duration, expiry, contexts, setPrimary));
        }
        MutationResult res = manager.batchUser(id, ops, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("applied", ops.size());
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleUserTrackSet(HttpExchange exchange, String id, String track, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        ensureWriteUser(id, actor);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = manager.setUserTrack(id, track, group, contexts, actor);
        return jsonPayload(200, res.revision(), userRecordMap(res.revision(), res.user()));
    }

    private ResponsePayload handleUserTrackClear(HttpExchange exchange, String id, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        long revBefore = manager.revision();
        MutationResult res = manager.clearUserTrack(id, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.revision() != revBefore);
        payload.put("user", JsonLocalStorage.toStoredUser(res.user()));
        return jsonPayload(200, res.revision(), payload);
    }

    // -------------------------------------------------------------------------
    // Write-Tier Group, Track, Admin & Session Handlers
    // -------------------------------------------------------------------------

    private ResponsePayload handleCreateGroup(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String name = getString(obj, "name");
        int weight = getInt(obj, "weight", 0);
        String displayName = getString(obj, "displayName");
        MutationResult res = manager.createGroup(name, weight, displayName, actor);
        return jsonPayload(201, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handlePatchGroup(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        Integer weight = obj.has("weight") && !obj.get("weight").isJsonNull() ? obj.get("weight").getAsInt() : null;
        String displayName = obj.has("displayName") && !obj.get("displayName").isJsonNull()
                ? obj.get("displayName").getAsString() : null;
        if (weight == null && displayName == null) {
            throw new ApiException(400, "invalid_body", "at least one of weight or displayName must be provided");
        }
        MutationResult res = manager.patchGroup(name, weight, displayName, actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleDeleteGroup(HttpExchange exchange, String name) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.deleteGroup(name, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("deleted", true);
        payload.put("group", name.trim().toLowerCase(Locale.ROOT));
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleGroupAddParent(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        String rawMode = getString(obj, "mode").trim().toLowerCase(Locale.ROOT);
        String rawMod = getString(obj, "modifier").trim().toLowerCase(Locale.ROOT);
        ParentMode mode = parseParentMode(rawMode, rawMod);
        long duration = getLong(obj, "durationSeconds", 0L);
        long expiry = getLong(obj, "expiry", 0L);
        validateExpiryArgs(duration, expiry, mode == ParentMode.ACCUMULATE);
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = manager.addGroupParent(name, group, mode, duration, expiry, contexts, actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleGroupRemoveParent(
            HttpExchange exchange, String name, String pathParent, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        String parent;
        Map<String, String> contexts;
        boolean tempOnly;
        if (pathParent != null && !pathParent.isBlank()) {
            parent = pathParent;
            Map<String, String> q = parseQueryParams(exchange);
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        } else if (hasBody(body)) {
            JsonObject obj = parseJsonObject(body);
            parent = getString(obj, "group");
            tempOnly = getBoolean(obj, "tempOnly", false);
            contexts = parseContextsObject(obj.get("contexts"));
        } else {
            Map<String, String> q = parseQueryParams(exchange);
            parent = q.remove("group");
            tempOnly = "true".equalsIgnoreCase(q.remove("tempOnly"));
            contexts = parseContextsFromQuery(q);
        }
        long revBefore = manager.revision();
        MutationResult res = manager.removeGroupParent(name, parent, contexts, tempOnly, actor);
        if (res.revision() == revBefore) {
            throw new ApiException(404, "parent_not_found", "parent group link does not exist");
        }
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleGroupTrackSet(HttpExchange exchange, String name, String track, byte[] body)
            throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String group = getString(obj, "group");
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        MutationResult res = manager.setGroupTrack(name, track, group, contexts, actor);
        return jsonPayload(200, res.revision(), groupRecordMap(res.revision(), res.group()));
    }

    private ResponsePayload handleGroupTrackClear(HttpExchange exchange, String name, String track) throws IOException {
        String actor = parseActorHeader(exchange);
        Map<String, String> contexts = parseContextsFromQuery(parseQueryParams(exchange));
        long revBefore = manager.revision();
        MutationResult res = manager.clearGroupTrack(name, track, contexts, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("removed", res.revision() != revBefore);
        payload.put("group", JsonLocalStorage.toStoredGroup(res.group()));
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleCreateTrack(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String name = getString(obj, "name");
        List<String> groups = getStringList(obj, "groups");
        MutationResult res = manager.createTrack(name, groups, actor);
        return jsonPayload(201, res.revision(), trackRecordMap(res.revision(), res.track()));
    }

    private ResponsePayload handlePutTrack(HttpExchange exchange, String name, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        List<String> groups = getStringList(obj, "groups");
        MutationResult res = manager.putTrack(name, groups, actor);
        return jsonPayload(200, res.revision(), trackRecordMap(res.revision(), res.track()));
    }

    private ResponsePayload handleDeleteTrack(HttpExchange exchange, String name) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.deleteTrack(name, actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("deleted", true);
        payload.put("track", name.trim().toLowerCase(Locale.ROOT));
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleLogs(HttpExchange exchange) throws IOException {
        Map<String, String> q = parseQueryParams(exchange);
        int limit = 50;
        String rawLimit = q.getOrDefault("limit", "").trim();
        if (!rawLimit.isEmpty()) {
            int parsed = parseIntOrThrow(rawLimit, "invalid_query", "limit must be a positive integer");
            if (parsed <= 0) {
                throw new IllegalArgumentException("limit must be a positive integer");
            }
            limit = Math.min(parsed, 1000);
        }
        List<LogEntry> entries = manager.queryLogs(
                limit,
                q.getOrDefault("targetType", ""),
                q.getOrDefault("target", ""),
                q.getOrDefault("actor", ""));
        long rev = manager.revision();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", rev);
        payload.put("logs", entries);
        return jsonPayload(200, rev, payload);
    }

    private ResponsePayload handleReload(HttpExchange exchange) throws IOException {
        String actor = parseActorHeader(exchange);
        MutationResult res = manager.reload(actor);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", res.revision());
        payload.put("reloaded", true);
        return jsonPayload(200, res.revision(), payload);
    }

    private ResponsePayload handleBulkUpdate(HttpExchange exchange, byte[] body) throws IOException {
        String actor = parseActorHeader(exchange);
        JsonObject obj = parseJsonObject(body);
        String scope = getString(obj, "scope");
        String action = getString(obj, "action");
        String field = getString(obj, "field");
        String value = getString(obj, "value");
        boolean dryRun = getBoolean(obj, "dryRun", false);
        List<BulkConstraintRecord> constraints = new ArrayList<>();
        if (obj.has("constraints") && obj.get("constraints").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("constraints")) {
                if (el.isJsonObject()) {
                    JsonObject co = el.getAsJsonObject();
                    constraints.add(new BulkConstraintRecord(
                            getString(co, "field"), getString(co, "operator"), getString(co, "pattern")));
                }
            }
        }
        BulkUpdateSummaryRecord summary = manager.bulkUpdate(scope, action, field, value, constraints, dryRun, actor);
        return jsonPayload(200, summary.revision(), summary);
    }

    private ResponsePayload handleCreateEditorSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
        EditorSessionResult created = manager.createEditorSession(
                getString(obj, "actor"),
                getString(obj, "commandAlias"),
                getString(obj, "targetType"),
                getString(obj, "target"),
                getString(obj, "filter"),
                getStringList(obj, "extraPermissions"),
                getStringListMap(obj, "extraContexts"));
        return jsonPayload(201, -1L, created);
    }

    private ResponsePayload handleApplyEdits(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = parseJsonObject(body);
        String code = getString(obj, "code").trim();
        if (code.isEmpty()) {
            throw new ApiException(400, "invalid_code", "code is required");
        }
        String actor = getString(obj, "actor");
        EditorApplyResult summary = manager.applyEditorCode(code, actor);
        return jsonPayload(200, summary.revision(), editorApplyMap(summary));
    }

    private ResponsePayload handleCreateVerboseSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
        VerboseSessionResult created = manager.createVerboseSessionStoppingRecording(
                getString(obj, "actor"),
                getString(obj, "commandAlias"));
        return jsonPayload(201, -1L, created);
    }

    private ResponsePayload handleCreateTreeSession(HttpExchange exchange, byte[] body) throws IOException {
        JsonObject obj = hasBody(body) ? parseJsonObject(body) : new JsonObject();
        TreeSessionResult created = manager.createTreeSession(
                getString(obj, "root"),
                getString(obj, "actor"),
                getString(obj, "commandAlias"),
                getStringList(obj, "extraPermissions"));
        return jsonPayload(201, -1L, created);
    }

    // -------------------------------------------------------------------------
    // Helpers: Serialization, Validation, Parsing
    // -------------------------------------------------------------------------

    private void ensureWriteUser(String idOrName, String actor) throws IOException {
        String clean = idOrName == null ? "" : idOrName.trim();
        if (clean.isEmpty()) {
            throw new ApiException(400, "invalid_user", "user identifier cannot be empty");
        }
        try {
            UUID parsed = UUID.fromString(clean);
            if (NIL_UUID.equals(parsed)) {
                throw new ApiException(400, "invalid_uuid", "uuid cannot be nil");
            }
            manager.ensureUserIfUuidMissing(parsed, actor);
        } catch (IllegalArgumentException ignored) {
            // Username path: let LocalPermissionManager resolve or throw 404.
        }
    }

    private Snapshot withConfiguredTtl(Snapshot raw) {
        return new Snapshot(
                SCHEMA_VERSION,
                raw.revision(),
                raw.generatedAt(),
                config.snapshotTtlSeconds(),
                raw.user(),
                raw.groups(),
                raw.nodes());
    }

    private String computeSnapshotETag(String generation, Snapshot snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user", snapshot.user());
        payload.put("groups", snapshot.groups());
        payload.put("nodes", snapshot.nodes());
        byte[] data = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            String shortHash = HexFormat.of().formatHex(digest, 0, 8);
            return "\"sp-" + generation + "-" + snapshot.revision() + "-" + shortHash + "\"";
        } catch (NoSuchAlgorithmException e) {
            return "\"sp-" + generation + "-" + snapshot.revision() + "\"";
        }
    }

    private static boolean etagMatches(String header, String etag) {
        if (header == null || header.isBlank()) {
            return false;
        }
        for (String candidate : header.split(",")) {
            String c = candidate.trim();
            if (c.startsWith("W/")) {
                c = c.substring(2);
            }
            if ("*".equals(c) || etag.equals(c)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> userRecordMap(long revision, UserRecord user) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("user", JsonLocalStorage.toStoredUser(user));
        return m;
    }

    private static Map<String, Object> groupRecordMap(long revision, GroupRecord group) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("group", JsonLocalStorage.toStoredGroup(group));
        return m;
    }

    private static Map<String, Object> trackRecordMap(long revision, TrackRecord track) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revision", revision);
        m.put("track", JsonLocalStorage.toStoredTrack(track));
        return m;
    }

    private static Map<String, Object> editorApplyMap(EditorApplyResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("applied", r.applied());
        m.put("revision", r.revision());
        m.put("groupsUpdated", r.groupsUpdated());
        m.put("groupsDeleted", r.groupsDeleted());
        m.put("tracksUpdated", r.tracksUpdated());
        m.put("tracksDeleted", r.tracksDeleted());
        m.put("usersUpdated", r.usersUpdated());
        m.put("usersDeleted", r.usersDeleted());
        return m;
    }

    private ResponsePayload jsonPayload(int status, long revision, Object bodyObj) {
        byte[] bytes = gson.toJson(bodyObj).getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        if (revision >= 0) {
            headers.put("X-StonyPerms-Revision", Long.toString(revision));
        }
        return new ResponsePayload(status, headers, bytes);
    }

    private ResponsePayload errorPayload(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        byte[] bytes = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
        return new ResponsePayload(status, Map.of("Content-Type", "application/json; charset=utf-8"), bytes);
    }

    private void writeResponsePayload(HttpExchange exchange, ResponsePayload res, boolean replayed) throws IOException {
        Headers h = exchange.getResponseHeaders();
        for (Map.Entry<String, String> e : res.headers().entrySet()) {
            h.set(e.getKey(), e.getValue());
        }
        if (replayed) {
            h.set("X-Idempotency-Replayed", "true");
        }
        exchange.sendResponseHeaders(res.status(), res.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(res.body());
        }
    }

    private void writeCapturedResponse(HttpExchange exchange, IdempotencyCache.CapturedResponse cap, boolean replayed)
            throws IOException {
        Headers h = exchange.getResponseHeaders();
        for (Map.Entry<String, List<String>> e : cap.headers().entrySet()) {
            h.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        if (replayed) {
            h.set("X-Idempotency-Replayed", "true");
        }
        exchange.sendResponseHeaders(cap.status(), cap.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(cap.body());
        }
    }

    private void sendJson(HttpExchange exchange, int status, Object bodyObj) throws IOException {
        byte[] bytes = gson.toJson(bodyObj).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendError(HttpExchange exchange, int status, String code, String message) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        sendJson(exchange, status, body);
    }

    private void safeSendError(HttpExchange exchange, int status, String code, String message) {
        try {
            if (exchange.getResponseCode() == -1) {
                sendError(exchange, status, code, message);
            }
        } catch (IOException ignored) {
        }
    }

    private static String parseActorHeader(HttpExchange exchange) throws ApiException {
        List<String> vals = exchange.getRequestHeaders().get("X-StonyPerms-Actor");
        if (vals == null || vals.isEmpty()) {
            return "api";
        }
        String actor = vals.getFirst();
        if (actor == null || actor.isBlank() || actor.length() > MAX_ACTOR_LEN || !isPrintableAscii(actor, true)) {
            throw new ApiException(400, "invalid_actor", "X-StonyPerms-Actor must be 1-64 printable ASCII characters");
        }
        return actor;
    }

    private static boolean isPrintableAscii(String s, boolean allowSpace) {
        int min = allowSpace ? 0x20 : 0x21;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < min || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readBodyBounded(HttpExchange exchange, int maxBytes) throws IOException {
        try (InputStream in = exchange.getRequestBody();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new ApiException(400, "invalid_body", "request body exceeds size limit");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static boolean hasBody(byte[] body) {
        if (body == null || body.length == 0) {
            return false;
        }
        for (byte b : body) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return true;
            }
        }
        return false;
    }

    private JsonObject parseJsonObject(byte[] raw) throws ApiException {
        if (!hasBody(raw)) {
            throw new ApiException(400, "invalid_body", "request body must be a JSON object");
        }
        try {
            JsonElement el = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
            if (el == null || !el.isJsonObject()) {
                throw new ApiException(400, "invalid_body", "request body must be a JSON object");
            }
            return el.getAsJsonObject();
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException error) {
            throw new ApiException(400, "invalid_body", "request body contains invalid JSON");
        }
    }

    private <T> T parseJsonStrict(byte[] raw, Class<T> type) throws ApiException {
        if (!hasBody(raw)) {
            throw new ApiException(400, "invalid_body", "request body is required");
        }
        try {
            T parsed = gson.fromJson(new String(raw, StandardCharsets.UTF_8), type);
            if (parsed == null) {
                throw new ApiException(400, "invalid_body", "request body must be valid JSON");
            }
            return parsed;
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException error) {
            throw new ApiException(400, "invalid_body", "request body contains invalid JSON");
        }
    }

    private static List<String> splitPathSegments(String rawPath) {
        List<String> out = new ArrayList<>();
        for (String seg : rawPath.split("/")) {
            if (!seg.isEmpty()) {
                out.add(URLDecoder.decode(seg, StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static Map<String, String> parseQueryParams(HttpExchange exchange) {
        Map<String, String> out = new LinkedHashMap<>();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return out;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.putIfAbsent(k, v);
        }
        return out;
    }

    private static Map<String, String> parseContextsFromQuery(Map<String, String> q) throws ApiException {
        validateContexts(q);
        return q;
    }

    private static Map<String, String> parseContextsObject(JsonElement el) throws ApiException {
        if (el == null || el.isJsonNull()) {
            return Map.of();
        }
        if (!el.isJsonObject()) {
            throw new ApiException(400, "invalid_context", "contexts must be a JSON object");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
            if (!e.getValue().isJsonPrimitive() || !e.getValue().getAsJsonPrimitive().isString()) {
                throw new ApiException(400, "invalid_context", "context value for " + e.getKey() + " must be a string");
            }
            out.put(e.getKey(), e.getValue().getAsString());
        }
        validateContexts(out);
        return out;
    }

    private static void validateContexts(Map<String, String> contexts) throws ApiException {
        if (contexts == null || contexts.isEmpty()) {
            return;
        }
        if (contexts.size() > MAX_CONTEXT_ENTRIES) {
            throw new ApiException(400, "invalid_context", "at most " + MAX_CONTEXT_ENTRIES + " contexts are allowed");
        }
        for (Map.Entry<String, String> e : contexts.entrySet()) {
            String key = e.getKey();
            String val = e.getValue() == null ? "" : e.getValue();
            if (key == null || key.length() > MAX_CONTEXT_KEY_LEN || !CONTEXT_KEY_PATTERN.matcher(key).matches()) {
                throw new ApiException(400, "invalid_context", "invalid context key \"" + key + "\"");
            }
            if (val.getBytes(StandardCharsets.UTF_8).length > MAX_CONTEXT_VALUE_BYTES) {
                throw new ApiException(400, "invalid_context", "context \"" + key + "\" is too long");
            }
            for (int i = 0; i < val.length(); i++) {
                char c = val.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    throw new ApiException(400, "invalid_context", "context \"" + key + "\" contains control characters");
                }
            }
        }
    }

    private static UUID parseUuid(String raw) throws ApiException {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "invalid_uuid", "uuid must be a standard UUID");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, "invalid_uuid", "uuid must be a standard UUID");
        }
    }

    private static UUID parseNonNilUuid(String raw) throws ApiException {
        UUID parsed = parseUuid(raw);
        if (NIL_UUID.equals(parsed)) {
            throw new ApiException(400, "invalid_uuid", "uuid cannot be nil");
        }
        return parsed;
    }

    private static ParentMode parseParentMode(String rawMode, String rawMod) throws ApiException {
        String m = rawMode == null || rawMode.isEmpty() ? "add" : rawMode;
        return switch (m) {
            case "add" -> {
                if (rawMod == null || rawMod.isEmpty() || rawMod.equals("replace")) yield ParentMode.ADD;
                if (rawMod.equals("accumulate")) yield ParentMode.ACCUMULATE;
                if (rawMod.equals("deny")) yield ParentMode.DENY;
                throw new ApiException(400, "invalid_modifier", "modifier must be accumulate, replace, or deny");
            }
            case "set" -> ParentMode.SET;
            case "accumulate" -> ParentMode.ACCUMULATE;
            case "replace" -> ParentMode.REPLACE;
            case "deny" -> ParentMode.DENY;
            default -> throw new ApiException(400, "invalid_mode", "mode must be add, set, accumulate, replace, or deny");
        };
    }

    private static String parseTempModifier(String raw) throws ApiException {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return "replace";
        }
        return switch (clean) {
            case "accumulate", "replace", "deny" -> clean;
            default -> throw new ApiException(400, "invalid_modifier", "modifier must be accumulate, replace, or deny");
        };
    }

    private static void validateExpiryArgs(long durationSeconds, long expiry, boolean accumulate) throws ApiException {
        if (durationSeconds < 0 || durationSeconds > 315_360_000L) {
            throw new ApiException(400, "invalid_expiry", "durationSeconds must be between 0 and 315360000");
        }
        if (expiry < 0) {
            throw new ApiException(400, "invalid_expiry", "expiry must not be negative");
        }
        if (durationSeconds > 0 && expiry > 0) {
            throw new ApiException(400, "invalid_expiry", "cannot specify both durationSeconds and expiry");
        }
        if (accumulate && expiry > 0) {
            throw new ApiException(400, "invalid_expiry", "accumulate mode requires durationSeconds rather than explicit expiry");
        }
    }

    private static int parseIntOrThrow(String raw, String code, String msg) throws ApiException {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException error) {
            throw new ApiException(400, code, msg);
        }
    }

    private static String getString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return "";
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : "";
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : def;
    }

    private static int getInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsInt() : def;
    }

    private static long getLong(JsonObject obj, String key, long def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsLong() : def;
    }

    private static List<String> getStringList(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonElement el : obj.getAsJsonArray(key)) {
            if (el.isJsonPrimitive()) {
                out.add(el.getAsString());
            }
        }
        return out;
    }

    private static Map<String, List<String>> getStringListMap(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonObject()) {
            return Map.of();
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> e : obj.getAsJsonObject(key).entrySet()) {
            if (e.getValue().isJsonArray()) {
                List<String> vals = new ArrayList<>();
                for (JsonElement v : e.getValue().getAsJsonArray()) {
                    if (v.isJsonPrimitive()) {
                        vals.add(v.getAsString());
                    }
                }
                out.put(e.getKey(), vals);
            }
        }
        return out;
    }

    private static String clientIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "unknown";
        }
        return remote.getAddress().getHostAddress();
    }
}
