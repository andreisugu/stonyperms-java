package dev.stonyperms.paper;

import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.local.DatabaseConfig;
import dev.stonyperms.core.local.PasteE2E;
import dev.stonyperms.core.local.StandaloneConfig;
import dev.stonyperms.core.server.HttpServerConfig;
import org.bukkit.configuration.file.FileConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public record PaperConfig(
        Mode mode,
        URI apiUrl,
        String token,
        String writeToken,
        String serverName,
        int refreshSeconds,
        int staleGraceSeconds,
        boolean failClosed,
        boolean useStaleOnError,
        boolean applyToOps,
        boolean writeEnabled,
        String defaultActor,
        boolean sseEnabled,
        long sseReconnectMinMs,
        long sseReconnectMaxMs,
        boolean integrationsPlaceholderApi,
        boolean integrationsVault,
        boolean chatEnabled,
        String chatFormat,
        boolean tablistEnabled,
        boolean debug,
        StandaloneConfig standalone,
        List<String> readTokens,
        List<String> writeTokens) {

    public PaperConfig {
        readTokens = normalizeTokenList(readTokens, token);
        writeTokens = normalizeTokenList(writeTokens, writeToken);
        token = readTokens.isEmpty() ? "" : readTokens.getFirst();
        writeToken = writeTokens.isEmpty() ? "" : writeTokens.getFirst();
    }

    /** Trims/blanks/dedupes a rotation list, falling back to the primary token. */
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
            }
        }
        if (out.isEmpty() && primary != null && !primary.isBlank()) {
            out.add(primary.trim());
        }
        return List.copyOf(out);
    }

    public enum Mode {
        BRIDGE,
        STANDALONE
    }

    public static final int MIN_TOKEN_LENGTH = 16;

    /** Backward-compatible 9-arg constructor (defaults to read-only bridge mode). */
    public PaperConfig(
            URI apiUrl,
            String token,
            String serverName,
            int refreshSeconds,
            int staleGraceSeconds,
            boolean failClosed,
            boolean useStaleOnError,
            boolean applyToOps,
            boolean debug) {
        this(Mode.BRIDGE, apiUrl, token, "", serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, applyToOps, false, "", true, 1000L, 30_000L, true, true,
                true, DisplayFormat.DEFAULT_CHAT_FORMAT, true, debug, null, null, null);
    }

    /** Backward-compatible 17-arg constructor. */
    public PaperConfig(
            URI apiUrl,
            String token,
            String writeToken,
            String serverName,
            int refreshSeconds,
            int staleGraceSeconds,
            boolean failClosed,
            boolean useStaleOnError,
            boolean applyToOps,
            boolean writeEnabled,
            String defaultActor,
            boolean sseEnabled,
            long sseReconnectMinMs,
            long sseReconnectMaxMs,
            boolean integrationsPlaceholderApi,
            boolean integrationsVault,
            boolean debug) {
        this(Mode.BRIDGE, apiUrl, token, writeToken, serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, applyToOps, writeEnabled, defaultActor, sseEnabled, sseReconnectMinMs,
                sseReconnectMaxMs, integrationsPlaceholderApi, integrationsVault,
                true, DisplayFormat.DEFAULT_CHAT_FORMAT, true, debug, null, null, null);
    }

    /** Backward-compatible 20-arg constructor. */
    public PaperConfig(
            URI apiUrl,
            String token,
            String writeToken,
            String serverName,
            int refreshSeconds,
            int staleGraceSeconds,
            boolean failClosed,
            boolean useStaleOnError,
            boolean applyToOps,
            boolean writeEnabled,
            String defaultActor,
            boolean sseEnabled,
            long sseReconnectMinMs,
            long sseReconnectMaxMs,
            boolean integrationsPlaceholderApi,
            boolean integrationsVault,
            boolean chatEnabled,
            String chatFormat,
            boolean tablistEnabled,
            boolean debug) {
        this(Mode.BRIDGE, apiUrl, token, writeToken, serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, applyToOps, writeEnabled, defaultActor, sseEnabled, sseReconnectMinMs,
                sseReconnectMaxMs, integrationsPlaceholderApi, integrationsVault,
                chatEnabled, chatFormat, tablistEnabled, debug, null, null, null);
    }

    public boolean isStandalone() {
        return mode == Mode.STANDALONE;
    }

    public static PaperConfig from(FileConfiguration config, Path dataFolder) throws PaperConfigException {
        return from(
                config,
                dataFolder,
                System.getenv("STONYPERMS_TOKEN"),
                System.getenv("STONYPERMS_WRITE_TOKEN"));
    }

    static PaperConfig from(FileConfiguration config, Path dataFolder, String envToken)
            throws PaperConfigException {
        return from(config, dataFolder, envToken, null);
    }

    static PaperConfig from(
            FileConfiguration config, Path dataFolder, String envToken, String envWriteToken)
            throws PaperConfigException {
        String rawMode = safeTrim(config.getString("mode", "standalone")).toLowerCase(Locale.ROOT);
        Mode mode;
        if (rawMode.isEmpty() || rawMode.equals("bridge")) {
            mode = Mode.BRIDGE;
        } else if (rawMode.equals("standalone")) {
            mode = Mode.STANDALONE;
        } else {
            throw new PaperConfigException("mode must be 'bridge' or 'standalone', got: " + rawMode);
        }

        URI apiUrl = null;
        String token = "";
        String writeToken = "";
        List<String> readTokens = List.of();
        List<String> writeTokens = List.of();
        boolean writeEnabled;
        boolean sseEnabled;
        StandaloneConfig standaloneCfg = null;

        if (mode == Mode.STANDALONE) {
            writeEnabled = firstBool(config, true, "standalone.write-enabled", "write.enabled");
            sseEnabled = false;
            String rawStorageDir = safeTrim(config.getString("standalone.storage-dir", "data"));
            if (rawStorageDir.isEmpty()) {
                rawStorageDir = "data";
            }
            Path storagePath = resolvePath(dataFolder, rawStorageDir, "standalone.storage-dir");
            String storageType;
            try {
                storageType = StandaloneConfig.normalizeStorageType(
                        config.getString("standalone.storage-type", "json"));
            } catch (IllegalArgumentException error) {
                throw new PaperConfigException(error.getMessage(), error);
            }
            String rawDbFile = safeTrim(config.getString("standalone.database.file", ""));
            if (!rawDbFile.isEmpty() && !":memory:".equals(rawDbFile) && !rawDbFile.startsWith("file:")) {
                rawDbFile = resolvePath(dataFolder, rawDbFile, "standalone.database.file").toString();
            }
            String rawPwFile = safeTrim(config.getString("standalone.database.password-file", ""));
            if (!rawPwFile.isEmpty()) {
                rawPwFile = resolvePath(dataFolder, rawPwFile, "standalone.database.password-file").toString();
            }
            DatabaseConfig dbCfg;
            try {
                dbCfg = new DatabaseConfig(
                        rawDbFile,
                        config.getString("standalone.database.host", "127.0.0.1"),
                        config.getInt("standalone.database.port", 0),
                        config.getString("standalone.database.database", "stonyperms"),
                        config.getString("standalone.database.username", "stonyperms"),
                        config.getString("standalone.database.password", ""),
                        rawPwFile,
                        config.getString("standalone.database.table-prefix", DatabaseConfig.DEFAULT_TABLE_PREFIX),
                        config.getString("standalone.database.ssl-mode", "prefer"),
                        config.getInt("standalone.database.max-pool-size", 10),
                        config.getInt("standalone.database.min-idle", 5),
                        config.getLong("standalone.database.max-lifetime-seconds", 1800L),
                        config.getInt("standalone.database.connect-timeout-seconds", 5));
            } catch (IllegalArgumentException error) {
                throw new PaperConfigException(error.getMessage(), error);
            }
            String defaultGroup = safeTrim(config.getString("standalone.default-group", "default"));
            String primaryCalc = safeTrim(config.getString("standalone.primary-group-calculation", "stored"));
            boolean auditLog = config.getBoolean("standalone.audit-log", true);
            String webBaseUrl = safeTrim(config.getString("standalone.web-base-url", StandaloneConfig.DEFAULT_WEB_URL));
            String webPasteUrl;
            if ((config.contains("standalone.web-paste-url") && config.get("standalone.web-paste-url") == null)
                    || (!config.isSet("standalone.web-paste-url") && hasExplicitNullWebPasteUrl(dataFolder))) {
                // Bukkit's YamlConfiguration drops keys with null/blank YAML values on load,
                // so also inspect config.yml directly to distinguish explicit opt-out from omission.
                webPasteUrl = "";
            } else {
                webPasteUrl = config.getString("standalone.web-paste-url", PasteE2E.DEFAULT_PUBLIC_PASTE_URL);
            }
            long expiryCleanupSeconds = Math.max(0L, config.getLong("standalone.expiry-cleanup-seconds", 60L));
            StandaloneConfig.StackConfig stack = new StandaloneConfig.StackConfig(
                    firstBool(config, false, "standalone.stack.prefix-enabled", "standalone.stack.prefix.enabled"),
                    firstString(config, "", "standalone.stack.prefix-start-spacer", "standalone.stack.prefix.start-spacer"),
                    firstString(config, " ", "standalone.stack.prefix-mid-spacer", "standalone.stack.prefix.mid-spacer"),
                    firstString(config, "", "standalone.stack.prefix-end-spacer", "standalone.stack.prefix.end-spacer"),
                    firstBool(config, false, "standalone.stack.suffix-enabled", "standalone.stack.suffix.enabled"),
                    firstString(config, "", "standalone.stack.suffix-start-spacer", "standalone.stack.suffix.start-spacer"),
                    firstString(config, " ", "standalone.stack.suffix-mid-spacer", "standalone.stack.suffix.mid-spacer"),
                    firstString(config, "", "standalone.stack.suffix-end-spacer", "standalone.stack.suffix.end-spacer"),
                    config.getBoolean("standalone.stack.deduplicate", true));
            try {
                standaloneCfg = new StandaloneConfig(
                        storageType, storagePath, dbCfg, defaultGroup, primaryCalc, stack,
                        auditLog, webBaseUrl, expiryCleanupSeconds, webPasteUrl);
            } catch (IllegalArgumentException error) {
                throw new PaperConfigException(error.getMessage(), error);
            }
        } else {
            String configuredUrl = firstNonBlankString(config, "http://127.0.0.1:8737", "bridge.url", "api.url");
            String url = configuredUrl == null ? "http://127.0.0.1:8737" : configuredUrl.trim();
            try {
                apiUrl = URI.create(url);
            } catch (IllegalArgumentException error) {
                throw new PaperConfigException("bridge.url is not a valid URI", error);
            }
            String scheme = apiUrl.getScheme() == null ? "" : apiUrl.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new PaperConfigException("bridge.url must use http or https");
            }
            if (apiUrl.getHost() == null || apiUrl.getHost().isBlank()) {
                throw new PaperConfigException("bridge.url must include a host");
            }
            if (apiUrl.getPort() > 65535) {
                throw new PaperConfigException("bridge.url port out of range: " + apiUrl.getPort());
            }

            String inlineToken = firstNonBlankString(config, "", "bridge.token", "api.token");
            String tokenFile = firstNonBlankString(config, "", "bridge.token-file", "api.token-file");
            readTokens = resolveRequiredTokens(
                    inlineToken,
                    tokenFile,
                    dataFolder,
                    envToken,
                    "STONYPERMS_TOKEN, bridge.token, or bridge.token-file");
            token = readTokens.getFirst();
            for (String readToken : readTokens) {
                validateTokenFormat(readToken, "API token");
            }

            writeEnabled = firstBool(config, false, "bridge.write-enabled", "write.enabled");
            if (writeEnabled) {
                String inlineWriteToken = firstNonBlankString(config, "", "bridge.write-token", "api.write-token");
                String writeTokenFile = firstNonBlankString(config, "", "bridge.write-token-file", "api.write-token-file");
                writeTokens = resolveOptionalTokens(
                        inlineWriteToken,
                        writeTokenFile,
                        dataFolder,
                        envWriteToken);
                if (writeTokens.isEmpty()) {
                    throw new PaperConfigException(
                            "bridge.write-enabled is true but no write token was found: set STONYPERMS_WRITE_TOKEN, bridge.write-token, or bridge.write-token-file");
                }
                writeToken = writeTokens.getFirst();
                for (String writeTok : writeTokens) {
                    validateTokenFormat(writeTok, "API write token");
                }
                boolean overlap = writeTokens.stream().anyMatch(readTokens::contains);
                if (overlap || HttpServerConfig.constantTimeEquals(token, writeToken)) {
                    throw new PaperConfigException("API read and write tokens must be distinct");
                }
            }
            sseEnabled = firstBool(config, true, "bridge.sse-enabled", "sse.enabled");
        }

        String serverName = safeTrim(config.getString("server-name", ""));
        String defaultActor = safeTrim(firstNonBlankString(
                config, "", "default-actor", "bridge.default-actor", "write.default-actor"));
        int refresh = Math.max(5, firstInt(config, 30, "bridge.refresh-seconds", "refresh-seconds"));
        int staleGrace = Math.max(0, firstInt(config, 300, "bridge.stale-grace-seconds", "stale-grace-seconds"));
        long sseMin = Math.max(100L, firstLong(config, 1000L, "bridge.sse-reconnect-min-ms", "sse.reconnect-min-ms"));
        long sseMax = Math.max(sseMin, firstLong(config, 30_000L, "bridge.sse-reconnect-max-ms", "sse.reconnect-max-ms"));
        boolean failClosed = firstBool(config, true, "bridge.fail-closed", "fail-closed");
        boolean useStaleOnError = firstBool(config, true, "bridge.use-stale-on-error", "use-stale-on-error");
        boolean displayEnabled = firstBool(config, true, "display.enabled", "tablist.enabled");

        return new PaperConfig(
                mode,
                apiUrl,
                token,
                writeToken,
                serverName,
                refresh,
                staleGrace,
                failClosed,
                useStaleOnError,
                config.getBoolean("apply-to-ops", true),
                writeEnabled,
                defaultActor,
                sseEnabled,
                sseMin,
                sseMax,
                config.getBoolean("integrations.placeholderapi", true),
                config.getBoolean("integrations.vault", true),
                config.getBoolean("chat.enabled", true),
                DisplayFormat.normalizeChatFormat(config.getString("chat.format", DisplayFormat.DEFAULT_CHAT_FORMAT)),
                displayEnabled,
                config.getBoolean("debug", false),
                standaloneCfg,
                readTokens,
                writeTokens);
    }

    private static boolean firstBool(FileConfiguration config, boolean fallback, String... paths) {
        for (String path : paths) {
            if (config.isSet(path)) {
                return config.getBoolean(path, fallback);
            }
        }
        return fallback;
    }

    private static int firstInt(FileConfiguration config, int fallback, String... paths) {
        for (String path : paths) {
            if (config.isSet(path)) {
                return config.getInt(path, fallback);
            }
        }
        return fallback;
    }

    private static long firstLong(FileConfiguration config, long fallback, String... paths) {
        for (String path : paths) {
            if (config.isSet(path)) {
                return config.getLong(path, fallback);
            }
        }
        return fallback;
    }

    private static String firstString(FileConfiguration config, String fallback, String... paths) {
        for (String path : paths) {
            if (config.isSet(path)) {
                String value = config.getString(path);
                if (value != null) {
                    return value;
                }
            }
        }
        return fallback;
    }

    private static String firstNonBlankString(FileConfiguration config, String fallback, String... paths) {
        for (String path : paths) {
            if (config.isSet(path)) {
                String value = config.getString(path);
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
        }
        return fallback;
    }

    public String effectiveDefaultActor() {
        if (!defaultActor.isEmpty()) {
            return defaultActor;
        }
        return serverName.isEmpty() ? "paper" : "paper:" + serverName;
    }

    private static List<String> resolveRequiredTokens(
            String inline, String tokenFile, Path dataFolder, String envToken, String hint)
            throws PaperConfigException {
        List<String> resolved = resolveOptionalTokens(inline, tokenFile, dataFolder, envToken);
        if (resolved.isEmpty()) {
            throw new PaperConfigException("no API token: set " + hint);
        }
        return resolved;
    }

    private static List<String> resolveOptionalTokens(
            String inline, String tokenFile, Path dataFolder, String envToken)
            throws PaperConfigException {
        if (envToken != null && !envToken.isBlank()) {
            return HttpServerConfig.parseTokenLines(envToken);
        }
        if (tokenFile != null && !tokenFile.isBlank()) {
            Path path = resolvePath(dataFolder, tokenFile.trim(), "token-file");
            if (!Files.isRegularFile(path)) {
                throw new PaperConfigException("token file not found or unreadable: " + path);
            }
            try {
                return HttpServerConfig.parseTokenLines(Files.readString(path, StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new PaperConfigException("cannot read token file: " + path, error);
            }
        }
        if (inline != null && !inline.isBlank()) {
            return List.of(inline.trim());
        }
        return List.of();
    }

    private static Path resolvePath(Path baseDir, String raw, String field) throws PaperConfigException {
        try {
            Path p = Path.of(raw.trim());
            return p.isAbsolute() ? p : baseDir.resolve(p);
        } catch (InvalidPathException error) {
            throw new PaperConfigException("invalid path for " + field + ": " + raw, error);
        }
    }

    private static void validateTokenFormat(String token, String label) throws PaperConfigException {
        if (token.length() < MIN_TOKEN_LENGTH) {
            throw new PaperConfigException(label + " must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new PaperConfigException(label + " must not contain whitespace or control characters");
            }
        }
    }

    private static boolean hasExplicitNullWebPasteUrl(Path dataFolder) {
        if (dataFolder == null) {
            return false;
        }
        Path configFile = dataFolder.resolve("config.yml");
        if (!Files.isRegularFile(configFile)) {
            return false;
        }
        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            Object loaded = new Yaml(new SafeConstructor(options)).load(reader);
            if (!(loaded instanceof Map<?, ?> root)) {
                return false;
            }
            if (root.containsKey("standalone.web-paste-url") && root.get("standalone.web-paste-url") == null) {
                return true;
            }
            Object standalone = root.get("standalone");
            if (standalone instanceof Map<?, ?> section) {
                return section.containsKey("web-paste-url") && section.get("web-paste-url") == null;
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    public boolean isRemotePlainHttp() {
        return !isStandalone() && HttpServerConfig.isRemotePlainHttp(apiUrl);
    }

    public static final class PaperConfigException extends Exception {
        public PaperConfigException(String message) {
            super(message);
        }

        public PaperConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
