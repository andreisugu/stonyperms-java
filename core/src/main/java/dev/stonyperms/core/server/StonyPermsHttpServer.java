package dev.stonyperms.core.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.ChangeEvent;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.GroupMember;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.UsersPage;
import dev.stonyperms.core.local.JsonLocalStorage;
import dev.stonyperms.core.local.LocalPermissionManager;
import dev.stonyperms.core.local.PortableWebCodec;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static dev.stonyperms.core.server.HttpCodec.*;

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

    static final Map<String, String> WEB_STATIC_ASSETS = Map.ofEntries(
            Map.entry("/favicon.svg", "favicon.svg|image/svg+xml"),
            Map.entry("/assets/gem-gate.svg", "assets/gem-gate.svg|image/svg+xml"),
            Map.entry("/assets/gem-java.svg", "assets/gem-java.svg|image/svg+xml"),
            Map.entry("/assets/gem-pumpkin.svg", "assets/gem-pumpkin.svg|image/svg+xml"),
            Map.entry("/styles.css", "styles.css|text/css; charset=utf-8"),
            Map.entry("/app.js", "app.js|application/javascript; charset=utf-8"),
            Map.entry("/demo-data.js", "demo-data.js|application/javascript; charset=utf-8"),
            Map.entry("/wiki-data.js", "wiki-data.js|application/javascript; charset=utf-8"));

    /** Returns every relative web asset filename served by this server (including {@code index.html}). */
    public static Set<String> requiredWebAssetPaths() {
        TreeSet<String> paths = new TreeSet<>();
        paths.add("index.html");
        for (String spec : WEB_STATIC_ASSETS.values()) {
            paths.add(spec.substring(0, spec.indexOf('|')));
        }
        return Set.copyOf(paths);
    }

    private final LocalPermissionManager manager;
    private final HttpServerConfig config;
    private final WebAssetProvider webAssets;
    private final WriteHandlers writeHandlers;
    private final SseHub sseHub;
    private final List<byte[]> readTokenBytes;
    private final List<byte[]> writeTokenBytes;
    private final IpRateLimiter readLimiter;
    private final IpRateLimiter writeLimiter;
    private final IdempotencyCache idempotencyCache = new IdempotencyCache();

    private static final long MAX_REQUEST_HEADER_BYTES = 64L * 1024L;
    private static final int MAX_REQUEST_HEADER_COUNT = 128;

    static {
        // JDK HttpServer has no per-request timeout API; configure request/idle timers only.
        // Do NOT set sun.net.httpserver.maxRspTime because it kills long-lived chunked
        // GET /v1/events SSE connections before the 25s keepalive fires.
        setDefaultSystemProperty("sun.net.httpserver.maxReqTime", "10");
        setDefaultSystemProperty("sun.net.httpserver.idleInterval", "30");
    }

    private static void setDefaultSystemProperty(String key, String value) {
        if (System.getProperty(key) == null || System.getProperty(key).isBlank()) {
            System.setProperty(key, value);
        }
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Consumer<ChangeEvent> managerEventListener;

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
        this.writeHandlers = new WriteHandlers(manager);
        this.sseHub = new SseHub(manager, config.sseEnabled(), config.sseMaxClients());
        this.managerEventListener = this.sseHub::broadcast;
        this.readTokenBytes = config.readTokens().stream()
                .map(t -> t.getBytes(StandardCharsets.UTF_8))
                .toList();
        this.writeTokenBytes = config.writeTokens().stream()
                .map(t -> t.getBytes(StandardCharsets.UTF_8))
                .toList();
        this.readLimiter = IpRateLimiter.createOrNull(config.rateLimitPerSec(), config.rateLimitBurst());
        this.writeLimiter = IpRateLimiter.createOrNull(config.writeRateLimitPerSec(), config.writeRateLimitBurst());
    }

    /** Adjusts SSE keepalive cadence (primarily for tests). */
    public void setSseKeepaliveMs(long keepaliveMs) {
        sseHub.setKeepaliveMs(keepaliveMs);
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
        HttpServer server = null;
        ExecutorService exec = null;
        try {
            HttpServerConfig.HostPort hp = config.listenHostPort();
            InetSocketAddress addr = hp.host().isEmpty()
                    ? new InetSocketAddress(hp.port())
                    : new InetSocketAddress(hp.host(), hp.port());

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

            exec = Executors.newVirtualThreadPerTaskExecutor();
            server.setExecutor(exec);
            server.createContext("/", this::handleExchange);
            server.start();

            this.httpServer = server;
            this.executor = exec;
            this.boundPort = server.getAddress().getPort();
            this.manager.addEventListener(managerEventListener);
            this.manager.setWebRuntimeConfig(publicBaseUrl(), true, config.pluginVersion());
        } catch (IOException | RuntimeException error) {
            if (server != null) {
                try {
                    server.stop(0);
                } catch (RuntimeException ignored) {
                }
            }
            if (exec != null) {
                exec.shutdownNow();
            }
            running.set(false);
            throw error;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        manager.removeEventListener(managerEventListener);
        manager.setWebRuntimeConfig(null, false, config.pluginVersion());
        sseHub.closeAll();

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

    // -------------------------------------------------------------------------
    // Top-level Request Dispatch
    // -------------------------------------------------------------------------

    private void handleExchange(HttpExchange exchange) {
        try {
            applySecurityHeaders(exchange);
            if (requestHeadersTooLarge(exchange.getRequestHeaders())) {
                sendError(exchange, 431, "request_header_fields_too_large", "request headers exceed server limits");
                return;
            }
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }

            if ("GET".equals(method) && "/healthz".equals(rawPath)) {
                sendJson(exchange, 200, Map.of("status", "ok"));
                return;
            }

            if ("GET".equals(method)) {
                if (isWebSpaRoute(rawPath)) {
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

            if (handleWebSessionCorsRoutes(exchange, method, segs)) {
                return;
            }

            if ("GET".equals(method) && segs.size() == 2 && "events".equals(segs.get(1))) {
                if (!checkRateLimit(exchange, readLimiter) || !requireReadAuth(exchange)) {
                    return;
                }
                sseHub.handleStream(exchange);
                return;
            }

            dispatchApiRoute(exchange, method, segs);
        } catch (ApiException error) {
            safeSendError(exchange, error.status(),
                    error.errorCode() != null ? error.errorCode() : "api_error",
                    error.getMessage());
        } catch (IllegalArgumentException error) {
            safeSendError(exchange, 400, "invalid_request", error.getMessage());
        } catch (StackOverflowError error) {
            safeSendError(exchange, 400, "invalid_body", "request body is too deeply nested");
        } catch (Exception error) {
            safeSendError(exchange, 500, "internal_error", "internal server error");
        } finally {
            exchange.close();
        }
    }

    private static boolean requestHeadersTooLarge(Headers headers) {
        if (headers == null) {
            return false;
        }
        int count = 0;
        long bytes = 0;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            count++;
            if (entry.getKey() != null) {
                bytes += entry.getKey().length();
            }
            if (entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    if (value != null) {
                        bytes += value.length();
                    }
                }
            }
            if (count > MAX_REQUEST_HEADER_COUNT || bytes > MAX_REQUEST_HEADER_BYTES) {
                return true;
            }
        }
        return false;
    }

    private boolean handleWebSessionCorsRoutes(HttpExchange exchange, String method, List<String> segs)
            throws IOException {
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
        switch (segs.get(1)) {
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
                    runWrite(exchange, false, (ex, body) -> writeHandlers.handleLogs(ex));
                    return;
                }
            }
            case "reload" -> {
                if ("POST".equals(method) && segs.size() == 2) {
                    runWrite(exchange, true, (ex, body) -> writeHandlers.handleReload(ex));
                    return;
                }
            }
            case "bulkupdate" -> {
                if ("POST".equals(method) && segs.size() == 2) {
                    runWrite(exchange, true, writeHandlers::handleBulkUpdate);
                    return;
                }
            }
            case "editor" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, writeHandlers::handleCreateEditorSession);
                    return;
                }
                if ("POST".equals(method) && segs.size() == 3 && "applyedits".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, writeHandlers::handleApplyEdits);
                    return;
                }
            }
            case "verbose" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, writeHandlers::handleCreateVerboseSession);
                    return;
                }
            }
            case "tree" -> {
                if ("POST".equals(method) && segs.size() == 3 && "sessions".equals(segs.get(2))) {
                    runWrite(exchange, false, MAX_SESSION_CREATE_BODY_BYTES, writeHandlers::handleCreateTreeSession);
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
                runWrite(exchange, true, writeHandlers::handleEnsureUser);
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
                runWrite(exchange, true, (ex, body) -> writeHandlers.handleDeleteUser(ex, id));
                return true;
            }
            return false;
        }
        String sub = segs.get(3);
        if (segs.size() == 4) {
            return switch (sub) {
                case "parents" -> "POST".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserAddParent(ex, id, b));
                case "primary-group" -> "PUT".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserPrimaryGroup(ex, id, b));
                case "permissions" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetPermission(ex, true, id, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeletePermission(ex, true, id, b));
                    default -> false;
                };
                case "prefixes" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetAffix(ex, true, true, id, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, true, true, id, null, b));
                    default -> false;
                };
                case "suffixes" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetAffix(ex, true, false, id, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, true, false, id, null, b));
                    default -> false;
                };
                case "promote" -> "POST".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserTrackAction(ex, id, true, b));
                case "demote" -> "POST".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserTrackAction(ex, id, false, b));
                case "clear" -> "POST".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserClear(ex, id, b));
                case "batch" -> "POST".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserBatch(ex, id, b));
                default -> false;
            };
        }
        if (segs.size() == 5) {
            String param = segs.get(4);
            return switch (sub) {
                case "parents" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleUserRemoveParent(ex, id, param));
                case "meta" -> switch (method) {
                    case "PUT" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetMeta(ex, true, id, param, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteMeta(ex, true, id, param, b));
                    default -> false;
                };
                case "prefixes" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, true, true, id, param, b));
                case "suffixes" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, true, false, id, param, b));
                case "tracks" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleUserTrackSet(ex, id, param, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleUserTrackClear(ex, id, param));
                    default -> false;
                };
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
                runWrite(exchange, true, writeHandlers::handleCreateGroup);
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
                runWrite(exchange, true, (ex, body) -> writeHandlers.handlePatchGroup(ex, name, body));
                return true;
            }
            if ("DELETE".equals(method)) {
                runWrite(exchange, true, (ex, body) -> writeHandlers.handleDeleteGroup(ex, name));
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
                case "permissions" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetPermission(ex, false, name, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeletePermission(ex, false, name, b));
                    default -> false;
                };
                case "parents" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleGroupAddParent(ex, name, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleGroupRemoveParent(ex, name, null, b));
                    default -> false;
                };
                case "prefixes" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetAffix(ex, false, true, name, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, false, true, name, null, b));
                    default -> false;
                };
                case "suffixes" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetAffix(ex, false, false, name, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, false, false, name, null, b));
                    default -> false;
                };
                default -> false;
            };
        }
        if (segs.size() == 5) {
            String param = segs.get(4);
            return switch (sub) {
                case "parents" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleGroupRemoveParent(ex, name, param, b));
                case "meta" -> switch (method) {
                    case "PUT" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectSetMeta(ex, false, name, param, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteMeta(ex, false, name, param, b));
                    default -> false;
                };
                case "prefixes" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, false, true, name, param, b));
                case "suffixes" -> "DELETE".equals(method) && write(exchange, (ex, b) -> writeHandlers.handleSubjectDeleteAffix(ex, false, false, name, param, b));
                case "tracks" -> switch (method) {
                    case "POST" -> write(exchange, (ex, b) -> writeHandlers.handleGroupTrackSet(ex, name, param, b));
                    case "DELETE" -> write(exchange, (ex, b) -> writeHandlers.handleGroupTrackClear(ex, name, param));
                    default -> false;
                };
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
                runWrite(exchange, true, writeHandlers::handleCreateTrack);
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
                return write(exchange, (ex, b) -> writeHandlers.handlePutTrack(ex, name, b));
            }
            if ("DELETE".equals(method)) {
                return write(exchange, (ex, b) -> writeHandlers.handleDeleteTrack(ex, name));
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

    private boolean write(HttpExchange exchange, WriteAction action) throws IOException {
        runWrite(exchange, true, action);
        return true;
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
        if (!limiter.allow(clientIp(exchange))) {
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
        if (header == null || header.length() <= 7 || !header.regionMatches(true, 0, "bearer ", 0, 7)) {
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

    private static boolean isWebSpaRoute(String rawPath) {
        if ("/".equals(rawPath)
                || "/editor".equals(rawPath) || "/editor/".equals(rawPath)
                || "/verbose".equals(rawPath) || "/verbose/".equals(rawPath)
                || "/tree".equals(rawPath) || "/tree/".equals(rawPath)
                || "/wiki".equals(rawPath) || "/wiki/".equals(rawPath)) {
            return true;
        }
        if (rawPath.startsWith("/wiki/")) {
            String rest = rawPath.substring("/wiki/".length());
            if (rest.endsWith("/")) {
                rest = rest.substring(0, rest.length() - 1);
            }
            return !rest.isEmpty() && !rest.contains("/") && !rest.contains(".");
        }
        return false;
    }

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
        Snapshot snap = withConfiguredTtl(manager.effectiveSnapshot(id, contexts));
        String etag = computeSnapshotETag(manager.generation(), snap);

        Headers h = exchange.getResponseHeaders();
        h.set("ETag", etag);
        h.set("X-StonyPerms-Revision", Long.toString(snap.revision()));
        h.set("Cache-Control", "private, max-age=0, must-revalidate");

        if (etagMatches(exchange.getRequestHeaders().getFirst("If-None-Match"), etag)) {
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendJson(exchange, 200, snap);
    }

    private void handlePlayersBatch(HttpExchange exchange) throws IOException {
        JsonObject obj = parseJsonObjectStrict(
                readBodyBounded(exchange, MAX_REQUEST_BODY_BYTES), "uuids", "contexts");
        JsonArray uuidsArr = obj.has("uuids") && obj.get("uuids").isJsonArray()
                ? obj.getAsJsonArray("uuids") : new JsonArray();
        if (uuidsArr.size() > MAX_BATCH_PLAYERS) {
            throw new ApiException(400, "invalid_batch", "at most 100 uuids are allowed per batch");
        }
        Map<String, String> contexts = parseContextsObject(obj.get("contexts"));
        List<UUID> ids = new ArrayList<>(uuidsArr.size());
        for (JsonElement el : uuidsArr) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new ApiException(400, "invalid_uuid", "every entry in uuids must be a valid non-nil UUID");
            }
            ids.add(parseNonNilUuid(el.getAsString()));
        }

        record BatchResult(long revision, Map<String, Snapshot> players) {
        }
        BatchResult batch = manager.underReadLock(() -> {
            long rev = manager.revision();
            Map<String, Snapshot> players = new LinkedHashMap<>(ids.size());
            for (UUID id : ids) {
                players.put(id.toString(), withConfiguredTtl(manager.effectiveSnapshot(id, contexts)));
            }
            return new BatchResult(rev, players);
        });
        long rev = batch.revision();
        String generation = manager.generation();
        Headers headers = exchange.getResponseHeaders();
        headers.set("X-StonyPerms-Revision", Long.toString(rev));
        if (generation != null && !generation.isEmpty()) {
            headers.set("X-StonyPerms-Generation", generation);
            headers.set("ETag", "\"sp-" + generation + "-" + rev + "-batch\"");
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("schemaVersion", SCHEMA_VERSION);
        resp.put("revision", rev);
        resp.put("players", batch.players());
        sendJson(exchange, 200, resp);
    }

    private void handleCheck(HttpExchange exchange) throws IOException {
        JsonObject obj = parseJsonObjectStrict(
                readBodyBounded(exchange, MAX_REQUEST_BODY_BYTES), "uuid", "permission", "contexts");
        UUID id = parseUuid(getString(obj, "uuid"));
        String permission = getString(obj, "permission").trim();
        if (permission.isEmpty() || permission.length() > MAX_PERMISSION_LEN) {
            throw new ApiException(400, "invalid_permission", "permission must be 1-256 characters");
        }
        CheckResult res = manager.check(id, permission, parseContextsObject(obj.get("contexts")));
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
        Map<String, String> q = parseQueryParams(exchange);
        if ("true".equalsIgnoreCase(q.getOrDefault("effective", "").trim())) {
            q.remove("effective");
            UserRecord user = manager.resolveUserByName(username)
                    .orElseThrow(() -> new ApiException(404, "user_not_found", "user does not exist"));
            writePlayerSnapshot(exchange, user.uuid(), parseContextsFromQuery(q));
            return;
        }
        Map<String, Object> resp = manager.underReadLock(() -> {
            UserRecord user = manager.resolveUserByName(username)
                    .orElseThrow(() -> new ApiException(404, "user_not_found", "user does not exist"));
            return userRecordMap(manager.revision(), user);
        });
        sendJson(exchange, 200, resp);
    }

    private void handleUser(HttpExchange exchange, String rawId) throws IOException {
        String id = rawId == null ? "" : rawId.trim();
        if (id.isEmpty()) {
            throw new ApiException(400, "invalid_user", "user identifier cannot be empty");
        }
        Map<String, Object> resp = manager.underReadLock(() ->
                userRecordMap(manager.revision(), manager.fetchUser(id)));
        sendJson(exchange, 200, resp);
    }

    private void handleGroups(HttpExchange exchange) throws IOException {
        Map<String, Object> resp = manager.underReadLock(() -> {
            List<JsonLocalStorage.StoredGroup> groups = manager.fetchGroups().stream()
                    .map(JsonLocalStorage::toStoredGroup)
                    .toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("revision", manager.revision());
            out.put("groups", groups);
            return out;
        });
        sendJson(exchange, 200, resp);
    }

    private void handleGroup(HttpExchange exchange, String rawName) throws IOException {
        Map<String, Object> resp = manager.underReadLock(() -> {
            GroupRecord g = manager.fetchGroup(rawName);
            return groupRecordMap(manager.revision(), g);
        });
        sendJson(exchange, 200, resp);
    }

    private void handleGroupMembers(HttpExchange exchange, String rawName) throws IOException {
        String name = rawName == null ? "" : rawName.trim().toLowerCase(Locale.ROOT);
        Map<String, Object> resp = manager.underReadLock(() -> {
            List<GroupMember> members = manager.fetchGroupMembers(name);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("revision", manager.revision());
            out.put("group", name);
            out.put("members", members);
            return out;
        });
        sendJson(exchange, 200, resp);
    }

    private void handleTracks(HttpExchange exchange) throws IOException {
        Map<String, Object> resp = manager.underReadLock(() -> {
            List<JsonLocalStorage.StoredTrack> tracks = manager.fetchTracks().stream()
                    .map(JsonLocalStorage::toStoredTrack)
                    .toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("revision", manager.revision());
            out.put("tracks", tracks);
            return out;
        });
        sendJson(exchange, 200, resp);
    }

    private void handleTrack(HttpExchange exchange, String rawName) throws IOException {
        Map<String, Object> resp = manager.underReadLock(() -> {
            TrackRecord tr = manager.fetchTrack(rawName);
            return trackRecordMap(manager.revision(), tr);
        });
        sendJson(exchange, 200, resp);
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
        JsonObject obj = parseJsonObjectStrict(
                readBodyBounded(exchange, MAX_EDITOR_SAVE_BODY_BYTES), "server", "permissions", "contexts");
        String server = getString(obj, "server").trim();
        if (server.isEmpty()) {
            throw new ApiException(400, "invalid_server", "server is required");
        }
        int[] counts = manager.registerBackendCatalog(
                server, getStringList(obj, "permissions"), getStringListMap(obj, "contexts"));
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
}
