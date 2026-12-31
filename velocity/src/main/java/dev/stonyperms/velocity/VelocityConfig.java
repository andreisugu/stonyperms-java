package dev.stonyperms.velocity;

import com.moandjiezana.toml.Toml;
import dev.stonyperms.core.local.DatabaseConfig;
import dev.stonyperms.core.local.PasteE2E;
import dev.stonyperms.core.local.StandaloneConfig;
import dev.stonyperms.core.server.HttpServerConfig;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Loads and validates {@code config.toml} for the StonyPerms Velocity plugin.
 * Supports standalone hub mode (with optional embedded HTTP/SSE/Web UI server)
 * and bridge client mode.
 */
public final class VelocityConfig {

    public static final int CURRENT_CONFIG_VERSION = 2;

    public static final class ConfigException extends Exception {
        public ConfigException(String message) {
            super(message);
        }

        public ConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final int configVersion;
    private final String mode;
    private final boolean applyProxyPermissions;
    private final boolean applyServerContexts;
    private final int refreshSeconds;
    private final int staleGraceSeconds;
    private final boolean failClosed;
    private final boolean useStaleOnError;
    private final String defaultActor;
    private final boolean debug;

    private final StandaloneConfig standalone;
    private final boolean standaloneWriteEnabled;
    private final boolean httpApiEnabled;
    private final HttpServerConfig httpServerConfig;

    private final URI bridgeUrl;
    private final String bridgeToken;
    private final List<String> bridgeReadTokens;
    private final String bridgeWriteToken;
    private final List<String> bridgeWriteTokens;
    private final boolean bridgeWriteEnabled;
    private final int bridgeConnectTimeoutMs;
    private final int bridgeRequestTimeoutMs;
    private final boolean bridgeSseEnabled;
    private final long bridgeSseReconnectMinMs;
    private final long bridgeSseReconnectMaxMs;

    private VelocityConfig(
            int configVersion,
            String mode,
            boolean applyProxyPermissions,
            boolean applyServerContexts,
            int refreshSeconds,
            int staleGraceSeconds,
            boolean failClosed,
            boolean useStaleOnError,
            String defaultActor,
            boolean debug,
            StandaloneConfig standalone,
            boolean standaloneWriteEnabled,
            boolean httpApiEnabled,
            HttpServerConfig httpServerConfig,
            URI bridgeUrl,
            String bridgeToken,
            List<String> bridgeReadTokens,
            String bridgeWriteToken,
            List<String> bridgeWriteTokens,
            boolean bridgeWriteEnabled,
            int bridgeConnectTimeoutMs,
            int bridgeRequestTimeoutMs,
            boolean bridgeSseEnabled,
            long bridgeSseReconnectMinMs,
            long bridgeSseReconnectMaxMs) {
        this.configVersion = configVersion;
        this.mode = mode;
        this.applyProxyPermissions = applyProxyPermissions;
        this.applyServerContexts = applyServerContexts;
        this.refreshSeconds = refreshSeconds;
        this.staleGraceSeconds = staleGraceSeconds;
        this.failClosed = failClosed;
        this.useStaleOnError = useStaleOnError;
        this.defaultActor = defaultActor;
        this.debug = debug;
        this.standalone = standalone;
        this.standaloneWriteEnabled = standaloneWriteEnabled;
        this.httpApiEnabled = httpApiEnabled;
        this.httpServerConfig = httpServerConfig;
        this.bridgeUrl = bridgeUrl;
        this.bridgeReadTokens = normalizeTokenList(bridgeReadTokens, bridgeToken);
        this.bridgeToken = this.bridgeReadTokens.isEmpty() ? "" : this.bridgeReadTokens.getFirst();
        this.bridgeWriteTokens = normalizeTokenList(bridgeWriteTokens, bridgeWriteToken);
        this.bridgeWriteToken =
                this.bridgeWriteTokens.isEmpty() ? "" : this.bridgeWriteTokens.getFirst();
        this.bridgeWriteEnabled = bridgeWriteEnabled;
        this.bridgeConnectTimeoutMs = bridgeConnectTimeoutMs;
        this.bridgeRequestTimeoutMs = bridgeRequestTimeoutMs;
        this.bridgeSseEnabled = bridgeSseEnabled;
        this.bridgeSseReconnectMinMs = bridgeSseReconnectMinMs;
        this.bridgeSseReconnectMaxMs = bridgeSseReconnectMaxMs;
    }

    public static VelocityConfig loadOrCreate(Path dataDir, String pluginVersion) throws ConfigException {
        try {
            Files.createDirectories(dataDir);
            Path configFile = dataDir.resolve("config.toml");
            if (Files.notExists(configFile)) {
                try (InputStream in = VelocityConfig.class.getClassLoader().getResourceAsStream("config.toml")) {
                    if (in == null) {
                        throw new ConfigException("Missing bundled default config.toml resource");
                    }
                    Files.copy(in, configFile);
                }
            }
            return parse(Files.readString(configFile, StandardCharsets.UTF_8), dataDir, pluginVersion);
        } catch (ConfigException e) {
            throw e;
        } catch (IOException e) {
            throw new ConfigException("Failed reading config.toml: " + e.getMessage(), e);
        }
    }

    public static VelocityConfig parse(String tomlText, Path dataDir, String pluginVersion) throws ConfigException {
        Toml root;
        try {
            root = new Toml().read(tomlText == null ? "" : tomlText);
        } catch (RuntimeException error) {
            throw new ConfigException("Invalid TOML syntax in config.toml: " + error.getMessage(), error);
        }

        int configVersion = integer(root, "config_version", CURRENT_CONFIG_VERSION);
        String rawMode = str(root, "mode", "standalone").trim().toLowerCase(Locale.ROOT);
        if (!"standalone".equals(rawMode) && !"bridge".equals(rawMode)) {
            throw new ConfigException("mode must be 'standalone' or 'bridge', got: " + rawMode);
        }
        Toml proxySec = table(root, "proxy");
        Toml bridgeSec = table(root, "bridge");
        boolean applyProxyPermissions = proxySec.contains("apply_proxy_permissions")
                ? bool(proxySec, "apply_proxy_permissions", true)
                : bool(root, "apply_proxy_permissions", true);
        boolean applyServerContexts = proxySec.contains("apply_server_contexts")
                ? bool(proxySec, "apply_server_contexts", true)
                : bool(root, "apply_server_contexts", true);
        int refreshSeconds = Math.max(5, bridgeSec.contains("refresh_seconds")
                ? integer(bridgeSec, "refresh_seconds", 30)
                : integer(root, "refresh_seconds", 30));
        int staleGraceSeconds = Math.max(0, bridgeSec.contains("stale_grace_seconds")
                ? integer(bridgeSec, "stale_grace_seconds", 300)
                : integer(root, "stale_grace_seconds", 300));
        boolean failClosed = bridgeSec.contains("fail_closed")
                ? bool(bridgeSec, "fail_closed", true)
                : bool(root, "fail_closed", true);
        boolean useStaleOnError = bridgeSec.contains("use_stale_on_error")
                ? bool(bridgeSec, "use_stale_on_error", true)
                : bool(root, "use_stale_on_error", true);
        String defaultActor = root.contains("default_actor")
                ? str(root, "default_actor", "").trim()
                : str(bridgeSec, "default_actor", "").trim();
        boolean debug = bool(root, "debug", false);

        if ("standalone".equals(rawMode)) {
            Toml st = table(root, "standalone");
            Toml db = table(st, "database");
            Toml stack = table(st, "stack");

            String storageType = str(st, "storage_type", "json");
            Path storageDir = resolvePath(dataDir, str(st, "storage_dir", "data"));
            String dbFileRaw = str(db, "file", "").trim();
            String dbFile = dbFileRaw.isEmpty() ? "" : resolvePath(dataDir, dbFileRaw).toString();
            String dbPassFileRaw = str(db, "password_file", "").trim();
            String dbPassFile = dbPassFileRaw.isEmpty() ? "" : resolvePath(dataDir, dbPassFileRaw).toString();

            DatabaseConfig databaseConfig;
            try {
                databaseConfig = new DatabaseConfig(
                        dbFile,
                        str(db, "host", "127.0.0.1"),
                        integer(db, "port", 0),
                        str(db, "database", "stonyperms"),
                        str(db, "username", "stonyperms"),
                        str(db, "password", ""),
                        dbPassFile,
                        str(db, "table_prefix", DatabaseConfig.DEFAULT_TABLE_PREFIX),
                        str(db, "ssl_mode", "prefer"),
                        integer(db, "max_pool_size", 10),
                        integer(db, "min_idle", 5),
                        longVal(db, "max_lifetime_seconds", 1800L),
                        integer(db, "connect_timeout_seconds", 5));
            } catch (IllegalArgumentException error) {
                throw new ConfigException("Invalid [standalone.database] config: " + error.getMessage(), error);
            }

            StandaloneConfig.StackConfig stackConfig = new StandaloneConfig.StackConfig(
                    bool(stack, "prefix_enabled", false),
                    str(stack, "prefix_start_spacer", ""),
                    str(stack, "prefix_mid_spacer", " "),
                    str(stack, "prefix_end_spacer", ""),
                    bool(stack, "suffix_enabled", false),
                    str(stack, "suffix_start_spacer", ""),
                    str(stack, "suffix_mid_spacer", " "),
                    str(stack, "suffix_end_spacer", ""),
                    bool(stack, "deduplicate", true));

            boolean standaloneWriteEnabled = bool(st, "write_enabled", true);

            StandaloneConfig standaloneConfig;
            try {
                standaloneConfig = new StandaloneConfig(
                        storageType,
                        storageDir,
                        databaseConfig,
                        str(st, "default_group", "default"),
                        str(st, "primary_group_calculation", "stored"),
                        stackConfig,
                        bool(st, "audit_log", true),
                        str(st, "web_base_url", StandaloneConfig.DEFAULT_WEB_URL),
                        longVal(st, "expiry_cleanup_seconds", 60L),
                        str(st, "web_paste_url", PasteE2E.DEFAULT_PUBLIC_PASTE_URL));
            } catch (IllegalArgumentException error) {
                throw new ConfigException("Invalid [standalone] config: " + error.getMessage(), error);
            }

            Toml api = table(root, "http_api");
            boolean httpEnabled = bool(api, "enabled", false);
            HttpServerConfig httpCfg = null;
            if (httpEnabled) {
                httpCfg = parseHttpServerConfig(api, dataDir, standaloneConfig.defaultGroup(), pluginVersion);
            }

            return new VelocityConfig(
                    configVersion,
                    "standalone",
                    applyProxyPermissions,
                    applyServerContexts,
                    refreshSeconds,
                    staleGraceSeconds,
                    failClosed,
                    useStaleOnError,
                    defaultActor,
                    debug,
                    standaloneConfig,
                    standaloneWriteEnabled,
                    httpEnabled,
                    httpCfg,
                    null,
                    "",
                    List.of(),
                    "",
                    List.of(),
                    true,
                    1500,
                    2500,
                    false,
                    1000L,
                    30_000L);
        }

        // Bridge mode
        Toml br = table(root, "bridge");
        URI bridgeUri;
        String rawUrl = str(br, "url", "http://127.0.0.1:8737").trim();
        try {
            bridgeUri = URI.create(rawUrl);
        } catch (IllegalArgumentException error) {
            throw new ConfigException("Invalid [bridge].url: " + rawUrl, error);
        }
        String scheme = bridgeUri.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || bridgeUri.getHost() == null || bridgeUri.getHost().isBlank()) {
            throw new ConfigException("[bridge].url must be an absolute http(s) URL");
        }
        if (bridgeUri.getPort() > 65535) {
            throw new ConfigException("[bridge].url port out of range: " + rawUrl);
        }
        Path bridgeTokenFile = br.contains("token_file")
                ? resolveOptionalPath(dataDir, str(br, "token_file", ""))
                : null;
        List<String> readTokens = resolveBridgeTokens(
                "STONYPERMS_TOKEN", str(br, "token", ""), bridgeTokenFile, "Bridge read token");
        if (readTokens.isEmpty()) {
            throw new ConfigException("Bridge mode requires a read token via STONYPERMS_TOKEN, bridge.token, or bridge.token_file");
        }
        String readToken = readTokens.getFirst();
        if (readToken.length() < HttpServerConfig.MIN_TOKEN_LENGTH) {
            throw new ConfigException("Bridge read token must be at least " + HttpServerConfig.MIN_TOKEN_LENGTH + " characters");
        }
        for (String token : readTokens) {
            validateTokenFormat(token, "Bridge read token");
        }
        boolean writeEnabled = bool(br, "write_enabled", false);
        String writeToken = "";
        List<String> writeTokens = List.of();
        if (writeEnabled) {
            writeTokens = resolveBridgeTokens("STONYPERMS_WRITE_TOKEN", str(br, "write_token", ""),
                    resolveOptionalPath(dataDir, str(br, "write_token_file", "")), "Bridge write token");
            if (writeTokens.isEmpty()) {
                throw new ConfigException(
                        "bridge.write_enabled is true but no write token was found via STONYPERMS_WRITE_TOKEN, bridge.write_token, or bridge.write_token_file");
            }
            writeToken = writeTokens.getFirst();
            if (writeToken.length() < HttpServerConfig.MIN_TOKEN_LENGTH) {
                throw new ConfigException("Bridge write token must be at least " + HttpServerConfig.MIN_TOKEN_LENGTH + " characters");
            }
            for (String token : writeTokens) {
                validateTokenFormat(token, "Bridge write token");
            }
            boolean overlap = writeTokens.stream().anyMatch(readTokens::contains);
            if (overlap || HttpServerConfig.constantTimeEquals(readToken, writeToken)) {
                throw new ConfigException("Bridge read and write tokens must be distinct");
            }
        }
        int connectTimeoutMs = Math.max(250, integer(br, "connect_timeout_ms", 1500));
        int requestTimeoutMs = Math.max(500, integer(br, "request_timeout_ms", 2500));
        boolean sseEnabled = bool(br, "sse_enabled", true);
        long sseMinMs = Math.max(250L, longVal(br, "sse_reconnect_min_ms", 1000L));
        long sseMaxMs = Math.max(sseMinMs, longVal(br, "sse_reconnect_max_ms", 30_000L));

        return new VelocityConfig(
                configVersion,
                "bridge",
                applyProxyPermissions,
                applyServerContexts,
                refreshSeconds,
                staleGraceSeconds,
                failClosed,
                useStaleOnError,
                defaultActor,
                debug,
                null,
                false,
                false,
                null,
                bridgeUri,
                readToken,
                readTokens,
                writeToken,
                writeTokens,
                writeEnabled,
                connectTimeoutMs,
                requestTimeoutMs,
                sseEnabled,
                sseMinMs,
                sseMaxMs);
    }

    private static HttpServerConfig parseHttpServerConfig(
            Toml api, Path dataDir, String defaultGroup, String pluginVersion) throws ConfigException {
        try {
            String listen = str(api, "listen", HttpServerConfig.DEFAULT_LISTEN);
            boolean allowRemote = bool(api, "allow_remote", false);
            Path readTokenFile = api.contains("token_file")
                    ? resolveOptionalPath(dataDir, str(api, "token_file", ""))
                    : null;
            List<String> readTokens = HttpServerConfig.loadTokens("STONYPERMS_API_TOKEN", str(api, "token", ""), readTokenFile);
            boolean writeEnabled = bool(api, "write_enabled", false);
            List<String> writeTokens = List.of();
            if (writeEnabled) {
                Path writeTokenFile = resolveOptionalPath(dataDir, str(api, "write_token_file", ""));
                writeTokens = HttpServerConfig.loadTokens(
                        "STONYPERMS_API_WRITE_TOKEN", str(api, "write_token", ""), writeTokenFile);
            }
            Path tlsCert = resolveOptionalPath(dataDir, str(api, "tls_cert", ""));
            Path tlsKey = resolveOptionalPath(dataDir, str(api, "tls_key", ""));
            return new HttpServerConfig(
                    listen,
                    allowRemote,
                    readTokens,
                    writeEnabled,
                    writeTokens,
                    tlsCert,
                    tlsKey,
                    integer(api, "snapshot_ttl_seconds", HttpServerConfig.DEFAULT_SNAPSHOT_TTL_SECONDS),
                    defaultGroup,
                    dbl(api, "rate_limit_per_sec", HttpServerConfig.DEFAULT_RATE_LIMIT_RPS),
                    integer(api, "rate_limit_burst", HttpServerConfig.DEFAULT_RATE_LIMIT_BURST),
                    dbl(api, "write_rate_limit_per_sec", HttpServerConfig.DEFAULT_WRITE_RATE_LIMIT_RPS),
                    integer(api, "write_rate_limit_burst", HttpServerConfig.DEFAULT_WRITE_RATE_LIMIT_BURST),
                    bool(api, "sse_enabled", true),
                    integer(api, "sse_max_clients", HttpServerConfig.DEFAULT_SSE_MAX_CLIENTS),
                    str(api, "editor_public_url", ""),
                    pluginVersion);
        } catch (IOException | IllegalArgumentException error) {
            throw new ConfigException("Invalid [http_api] configuration: " + error.getMessage(), error);
        }
    }

    private static void validateTokenFormat(String token, String label) throws ConfigException {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new ConfigException(label + " must not contain whitespace or control characters");
            }
        }
    }

    private static List<String> resolveBridgeTokens(
            String envVar, String inline, Path file, String label) throws ConfigException {
        String fromEnv = System.getenv(envVar);
        if (fromEnv != null && !fromEnv.isBlank()) {
            List<String> tokens = HttpServerConfig.parseTokenLines(fromEnv);
            for (String token : tokens) {
                validateTokenFormat(token, label);
            }
            return tokens;
        }
        if (file != null) {
            try {
                List<String> loaded = HttpServerConfig.loadTokens(envVar, "", file);
                List<String> tokens = normalizeTokenList(loaded, "");
                for (String token : tokens) {
                    validateTokenFormat(token, label);
                }
                return tokens;
            } catch (IOException error) {
                throw new ConfigException("Failed reading token file: " + error.getMessage(), error);
            }
        }
        if (inline != null && !inline.isBlank()) {
            List<String> tokens = HttpServerConfig.parseTokenLines(inline);
            for (String token : tokens) {
                validateTokenFormat(token, label);
            }
            return tokens;
        }
        return List.of();
    }

    /** Trims/blanks/dedupes a rotation list, capping at the hub's per-tier token limit. */
    private static List<String> normalizeTokenList(List<String> tokens, String primary) {
        List<String> out = new ArrayList<>();
        if (tokens != null) {
            for (String raw : tokens) {
                if (raw == null) {
                    continue;
                }
                String token = raw.trim();
                if (!token.isEmpty() && !out.contains(token)) {
                    out.add(token);
                }
                if (out.size() >= 4) {
                    break;
                }
            }
        }
        if (out.isEmpty() && primary != null && !primary.isBlank()) {
            out.add(primary.trim());
        }
        return List.copyOf(out);
    }

    private static Path resolvePath(Path baseDir, String raw) throws ConfigException {
        try {
            Path p = Path.of(raw.trim());
            return p.isAbsolute() ? p : baseDir.resolve(p).normalize();
        } catch (InvalidPathException error) {
            throw new ConfigException("Invalid path in config.toml: " + raw, error);
        }
    }

    private static Path resolveOptionalPath(Path baseDir, String raw) throws ConfigException {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return resolvePath(baseDir, raw);
    }

    private static Toml table(Toml parent, String key) throws ConfigException {
        if (parent == null) {
            return new Toml();
        }
        try {
            Toml child = parent.getTable(key);
            return child == null ? new Toml() : child;
        } catch (ClassCastException error) {
            throw new ConfigException("Expected table for [" + key + "] in config.toml", error);
        }
    }

    private static String str(Toml t, String key, String def) throws ConfigException {
        if (t == null) return def;
        try {
            String v = t.getString(key);
            return v == null ? def : v;
        } catch (ClassCastException error) {
            throw new ConfigException("Expected string for '" + key + "' in config.toml", error);
        }
    }

    private static boolean bool(Toml t, String key, boolean def) throws ConfigException {
        if (t == null) return def;
        try {
            Boolean v = t.getBoolean(key);
            return v == null ? def : v;
        } catch (ClassCastException error) {
            throw new ConfigException("Expected boolean for '" + key + "' in config.toml", error);
        }
    }

    private static int integer(Toml t, String key, int def) throws ConfigException {
        if (t == null) return def;
        try {
            Long v = t.getLong(key);
            if (v == null) return def;
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                throw new ConfigException("Integer out of range for '" + key + "' in config.toml: " + v);
            }
            return v.intValue();
        } catch (ClassCastException error) {
            throw new ConfigException("Expected integer for '" + key + "' in config.toml", error);
        }
    }

    private static long longVal(Toml t, String key, long def) throws ConfigException {
        if (t == null) return def;
        try {
            Long v = t.getLong(key);
            return v == null ? def : v;
        } catch (ClassCastException error) {
            throw new ConfigException("Expected integer for '" + key + "' in config.toml", error);
        }
    }

    private static double dbl(Toml t, String key, double def) throws ConfigException {
        if (t == null) return def;
        try {
            Double v = t.getDouble(key);
            if (v != null) return v;
        } catch (ClassCastException ignored) {
            // Fall through to integer check (TOML integers like `60` are valid numbers for float fields)
        }
        try {
            Long lv = t.getLong(key);
            return lv == null ? def : lv.doubleValue();
        } catch (ClassCastException error) {
            throw new ConfigException("Expected number for '" + key + "' in config.toml", error);
        }
    }

    public int configVersion() {
        return configVersion;
    }

    public boolean isStandalone() {
        return "standalone".equals(mode);
    }

    public String mode() {
        return mode;
    }

    public boolean applyProxyPermissions() {
        return applyProxyPermissions;
    }

    public boolean applyServerContexts() {
        return applyServerContexts;
    }

    public int refreshSeconds() {
        return refreshSeconds;
    }

    public int staleGraceSeconds() {
        return staleGraceSeconds;
    }

    public boolean failClosed() {
        return failClosed;
    }

    public boolean useStaleOnError() {
        return useStaleOnError;
    }

    public String effectiveDefaultActor() {
        return defaultActor.isEmpty() ? "velocity" : defaultActor;
    }

    public boolean debug() {
        return debug;
    }

    public StandaloneConfig standalone() {
        return standalone;
    }

    public boolean standaloneWriteEnabled() {
        return standaloneWriteEnabled;
    }

    public boolean httpApiEnabled() {
        return httpApiEnabled;
    }

    public HttpServerConfig httpServerConfig() {
        return httpServerConfig;
    }

    public boolean isRemotePlainHttp() {
        return !isStandalone() && HttpServerConfig.isRemotePlainHttp(bridgeUrl);
    }

    public URI bridgeUrl() {
        return bridgeUrl;
    }

    public String bridgeToken() {
        return bridgeToken;
    }

    public List<String> bridgeReadTokens() {
        return bridgeReadTokens;
    }

    public String bridgeWriteToken() {
        return bridgeWriteToken;
    }

    public List<String> bridgeWriteTokens() {
        return bridgeWriteTokens;
    }

    public boolean bridgeWriteEnabled() {
        return bridgeWriteEnabled;
    }

    public int bridgeConnectTimeoutMs() {
        return bridgeConnectTimeoutMs;
    }

    public int bridgeRequestTimeoutMs() {
        return bridgeRequestTimeoutMs;
    }

    public boolean bridgeSseEnabled() {
        return bridgeSseEnabled;
    }

    public long bridgeSseReconnectMinMs() {
        return bridgeSseReconnectMinMs;
    }

    public long bridgeSseReconnectMaxMs() {
        return bridgeSseReconnectMaxMs;
    }
}
