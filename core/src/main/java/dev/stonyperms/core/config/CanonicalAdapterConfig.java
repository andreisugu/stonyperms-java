package dev.stonyperms.core.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.local.DatabaseConfig;
import dev.stonyperms.core.local.PasteE2E;
import dev.stonyperms.core.local.StandaloneConfig;
import dev.stonyperms.core.server.HttpServerConfig;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared canonical TOML configuration loader and legacy-JSON migrator for server adapters
 * ({@code :fabric} and {@code :neoforge}).
 *
 * <p>Uses the unified StonyPerms family TOML schema ({@code config_version = 3}) matching
 * Gate, Velocity, and Pumpkin:
 * {@code [standalone]}, {@code [standalone.database]}, {@code [standalone.stack]},
 * {@code [bridge]}, {@code [chat]}, and {@code [display]}.
 */
public final class CanonicalAdapterConfig {

    public static final int CURRENT_CONFIG_VERSION = 3;
    public static final int MIN_TOKEN_LENGTH = 16;
    public static final String FILE_NAME = "stonyperms.toml";
    public static final String LEGACY_JSON_FILE_NAME = "stonyperms.json";

    private CanonicalAdapterConfig() {
    }

    public static final class ParseException extends Exception {
        public ParseException(String message) {
            super(message);
        }

        public ParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record Loaded(
            boolean standaloneMode,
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
            boolean displayEnabled,
            boolean chatEnabled,
            String chatFormat,
            boolean debug,
            int connectTimeoutMs,
            int requestTimeoutMs,
            StandaloneConfig standalone,
            List<String> readTokens,
            List<String> writeTokens) {

        public Loaded {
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
    }

    public static String defaultTemplate(String platformTitle) {
        return """
                # =============================================================================
                #                          StonyPerms Java (%s)
                #       Standalone Permissions Engine & Live HTTP/SSE Bridge Adapter
                # =============================================================================

                # Schema version used by automatic config migration.
                config_version = 3

                # Mode:
                #   "standalone" (default) - self-contained local JSON/SQL permissions store + /sp.
                #   "bridge"               - syncs live over HTTP + SSE with a Gate or Velocity hub.
                mode = "standalone"

                # Must match the hub backend server name used by StonyPerms contexts (server=<name>).
                # Leave empty to send no server context.
                server_name = ""

                # Apply StonyPerms checks and display formatting to operators too. Set false to leave ops vanilla.
                apply_to_ops = true

                # Optional override for the audit log actor name (defaults to "<platform>" or "<platform>:<server_name>").
                default_actor = ""

                # Verbose refresh failure logging. Tokens are never logged.
                debug = false

                # =============================================================================
                # Standalone Engine & Storage (used when mode = "standalone")
                # =============================================================================
                [standalone]
                # Storage backend: "json" (default), "sqlite", "mysql", "mariadb", or "postgresql".
                storage_type = "json"
                # Relative paths resolve inside config/.
                storage_dir = "stonyperms/data"
                default_group = "default"
                # Primary group calculation: "stored", "parents-by-weight", or "all-parents-by-weight".
                primary_group_calculation = "stored"
                audit_log = true
                web_base_url = "https://stonyperms.192015145.xyz"
                # Zero-knowledge E2E-encrypted ephemeral paste relay (SP1E) for short /sp editor,
                # /sp tree, /sp verbose paste links and /sp applyedits p1_... codes.
                # Set to "" or "disabled" to skip external requests and always use inline #data=sp1_... links.
                web_paste_url = "https://stonyperms-paste.192015145.xyz"
                expiry_cleanup_seconds = 60
                # Set write_enabled = false to make standalone mode read-only.
                write_enabled = true

                [standalone.database]
                file = ""                  # Optional sqlite path override (relative resolves under config/)
                host = "127.0.0.1"
                port = 0                   # 0 uses engine default (3306 for mysql/mariadb, 5432 for postgresql)
                database = "stonyperms"
                username = "stonyperms"
                password = ""
                password_file = ""
                table_prefix = "stonyperms_"
                ssl_mode = "prefer"        # disable | prefer | skip-verify | require | verify-ca | verify-full
                max_pool_size = 10
                min_idle = 5
                max_lifetime_seconds = 1800
                connect_timeout_seconds = 5

                [standalone.stack]
                prefix_enabled = false
                prefix_start_spacer = ""
                prefix_mid_spacer = " "
                prefix_end_spacer = ""
                suffix_enabled = false
                suffix_start_spacer = ""
                suffix_mid_spacer = " "
                suffix_end_spacer = ""
                deduplicate = true

                # =============================================================================
                # Bridge Mode (used when mode = "bridge")
                # =============================================================================
                [bridge]
                # Hub API URL (Gate or Velocity). Prefer loopback or a private network + HTTPS.
                url = "http://127.0.0.1:8737"
                # Read token resolution order: STONYPERMS_TOKEN env var, bridge.token_file, bridge.token.
                # Token files may list up to 4 rotation tokens (one per line); the client retries the next on 401.
                token = ""
                token_file = "token"
                # Write-tier mutations (fail-closed by default in bridge mode; requires a distinct write token).
                write_enabled = false
                # Write token resolution order: STONYPERMS_WRITE_TOKEN env var, bridge.write_token_file, bridge.write_token.
                write_token = ""
                write_token_file = ""
                connect_timeout_ms = 1500
                request_timeout_ms = 2500
                refresh_seconds = 30
                stale_grace_seconds = 300
                fail_closed = true
                use_stale_on_error = true
                sse_enabled = true
                sse_reconnect_min_ms = 1000
                sse_reconnect_max_ms = 30000

                # =============================================================================
                # Chat & Display Formatting
                # =============================================================================
                [chat]
                enabled = true
                format = "{prefix}{name}{suffix}&r&7: &f{message}"

                [display]
                enabled = true
                """.formatted(platformTitle);
    }

    /** Non-throwing check of existing config used during early Brigadier command registration. */
    public static boolean peekIsStandalone(Path configDir, String... legacyJsonNames) {
        if (configDir == null) {
            return false;
        }
        Path tomlFile = configDir.resolve(FILE_NAME);
        if (Files.isRegularFile(tomlFile)) {
            try {
                String rawToml = Files.readString(tomlFile, StandardCharsets.UTF_8);
                if (rawToml.trim().isEmpty()) {
                    return false;
                }
                SimpleToml.Table root = SimpleToml.parse(rawToml);
                String rawMode = root.string("mode", "standalone").trim().toLowerCase(Locale.ROOT);
                return "standalone".equals(rawMode);
            } catch (IOException | SimpleToml.TomlException | RuntimeException ignored) {
                return false;
            }
        }
        if (legacyJsonNames != null) {
            for (String legacyName : legacyJsonNames) {
                Path jsonFile = configDir.resolve(legacyName);
                if (Files.isRegularFile(jsonFile)) {
                    return peekJsonIsStandalone(jsonFile);
                }
            }
        }
        // Fresh installs generate defaultTemplate which defaults to standalone mode.
        return true;
    }

    private static boolean peekJsonIsStandalone(Path jsonFile) {
        try {
            JsonObject root = JsonParser.parseString(Files.readString(jsonFile, StandardCharsets.UTF_8)).getAsJsonObject();
            String rawMode = jsonString(root, "mode", "bridge").trim().toLowerCase(Locale.ROOT);
            return "standalone".equals(rawMode);
        } catch (IOException | ParseException | RuntimeException ignored) {
            return false;
        }
    }

    public static Loaded load(
            Path configDir,
            String platformTitle,
            String envToken,
            String envWriteToken,
            Logger logger,
            String... legacyJsonNames) throws ParseException {
        Path tomlFile = configDir.resolve(FILE_NAME);
        try {
            Files.createDirectories(configDir);
            if (Files.notExists(tomlFile)) {
                Path legacyJson = findFirstExisting(configDir, legacyJsonNames);
                if (legacyJson != null) {
                    migrateLegacyJsonToToml(legacyJson, tomlFile, platformTitle, logger);
                } else {
                    Files.writeString(tomlFile, defaultTemplate(platformTitle), StandardCharsets.UTF_8);
                }
            }
            String rawToml = Files.readString(tomlFile, StandardCharsets.UTF_8);
            if (rawToml.trim().isEmpty()) {
                throw new ParseException(FILE_NAME + " is empty");
            }
            SimpleToml.Table root = SimpleToml.parse(rawToml);
            return parseToml(root, configDir, envToken, envWriteToken);
        } catch (ParseException error) {
            throw error;
        } catch (SimpleToml.TomlException error) {
            throw new ParseException("Invalid TOML in " + tomlFile + ": " + error.getMessage(), error);
        } catch (IOException error) {
            throw new ParseException("Failed reading " + tomlFile + ": " + error.getMessage(), error);
        }
    }

    private static Path findFirstExisting(Path dir, String... names) {
        if (names == null) {
            return null;
        }
        for (String name : names) {
            if (name == null || name.isBlank()) {
                continue;
            }
            Path candidate = dir.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static void migrateLegacyJsonToToml(
            Path jsonFile, Path tomlFile, String platformTitle, Logger logger) throws ParseException, IOException {
        String raw = Files.readString(jsonFile, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (RuntimeException error) {
            throw new ParseException("Invalid JSON in legacy " + jsonFile + ": " + error.getMessage(), error);
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new ParseException("Invalid JSON root in legacy " + jsonFile + ": expected object");
        }
        JsonObject root = parsed.getAsJsonObject();

        // Validate section types up front so malformed legacy JSON fails loudly rather than silently resetting.
        JsonObject api = jsonObject(root, "api");
        JsonObject standalone = jsonObject(root, "standalone");
        JsonObject db = jsonObject(standalone, "database");
        JsonObject stack = jsonObject(standalone, "stack");
        JsonObject write = jsonObject(root, "write");
        JsonObject sse = jsonObject(root, "sse");
        JsonObject chat = jsonObject(root, "chat");
        JsonObject display = jsonObject(root, "display");

        // Legacy v0/v1 JSON files without "mode" predate standalone mode: keep "bridge".
        boolean hasMode = root.has("mode") && root.get("mode").isJsonPrimitive();
        String mode = hasMode ? jsonString(root, "mode", "bridge").trim().toLowerCase(Locale.ROOT) : "bridge";
        if (mode.isEmpty()) {
            mode = "bridge";
        }
        boolean isStandalone = "standalone".equals(mode);

        boolean standaloneWriteEnabled = write.has("enabled")
                ? jsonBool(write, "enabled", true)
                : true;
        boolean bridgeWriteEnabled = write.has("enabled")
                ? jsonBool(write, "enabled", false)
                : false;

        StringBuilder out = new StringBuilder();
        out.append("# =============================================================================\n");
        out.append("#                          StonyPerms Java (").append(platformTitle).append(")\n");
        out.append("#  Migrated automatically from ").append(jsonFile.getFileName()).append(" to canonical TOML v")
                .append(CURRENT_CONFIG_VERSION).append("\n");
        out.append("# =============================================================================\n\n");

        out.append("config_version = ").append(CURRENT_CONFIG_VERSION).append('\n');
        out.append("mode = ").append(SimpleToml.quote(mode)).append('\n');
        out.append("server_name = ").append(SimpleToml.quote(jsonString(root, "serverName", ""))).append('\n');
        out.append("apply_to_ops = ").append(jsonBool(root, "applyToOps", true)).append('\n');
        out.append("default_actor = ").append(SimpleToml.quote(jsonString(write, "defaultActor", ""))).append('\n');
        out.append("debug = ").append(jsonBool(root, "debug", false)).append("\n\n");

        out.append("[standalone]\n");
        out.append("storage_type = ").append(SimpleToml.quote(jsonString(standalone, "storageType", "json"))).append('\n');
        out.append("storage_dir = ").append(SimpleToml.quote(jsonString(standalone, "storageDir", "stonyperms/data"))).append('\n');
        out.append("default_group = ").append(SimpleToml.quote(jsonString(standalone, "defaultGroup", "default"))).append('\n');
        out.append("primary_group_calculation = ").append(SimpleToml.quote(jsonString(standalone, "primaryGroupCalculation", "stored"))).append('\n');
        out.append("audit_log = ").append(jsonBool(standalone, "auditLog", true)).append('\n');
        out.append("web_base_url = ").append(SimpleToml.quote(jsonString(standalone, "webBaseUrl", StandaloneConfig.DEFAULT_WEB_URL))).append('\n');
        out.append("web_paste_url = ").append(SimpleToml.quote(jsonString(standalone, "webPasteUrl", PasteE2E.DEFAULT_PUBLIC_PASTE_URL))).append('\n');
        out.append("expiry_cleanup_seconds = ").append(jsonLong(standalone, "expiryCleanupSeconds", 60L)).append('\n');
        out.append("write_enabled = ").append(isStandalone ? standaloneWriteEnabled : true).append("\n\n");

        out.append("[standalone.database]\n");
        out.append("file = ").append(SimpleToml.quote(jsonString(db, "file", ""))).append('\n');
        out.append("host = ").append(SimpleToml.quote(jsonString(db, "host", "127.0.0.1"))).append('\n');
        out.append("port = ").append(jsonInt(db, "port", 0)).append('\n');
        out.append("database = ").append(SimpleToml.quote(jsonString(db, "database", "stonyperms"))).append('\n');
        out.append("username = ").append(SimpleToml.quote(jsonString(db, "username", "stonyperms"))).append('\n');
        out.append("password = ").append(SimpleToml.quote(jsonString(db, "password", ""))).append('\n');
        out.append("password_file = ").append(SimpleToml.quote(jsonString(db, "passwordFile", ""))).append('\n');
        out.append("table_prefix = ").append(SimpleToml.quote(jsonString(db, "tablePrefix", DatabaseConfig.DEFAULT_TABLE_PREFIX))).append('\n');
        out.append("ssl_mode = ").append(SimpleToml.quote(jsonString(db, "sslMode", "prefer"))).append('\n');
        out.append("max_pool_size = ").append(jsonInt(db, "maxPoolSize", 10)).append('\n');
        out.append("min_idle = ").append(jsonInt(db, "minIdle", 5)).append('\n');
        out.append("max_lifetime_seconds = ").append(jsonLong(db, "maxLifetimeSeconds", 1800L)).append('\n');
        out.append("connect_timeout_seconds = ").append(jsonInt(db, "connectTimeoutSeconds", 5)).append("\n\n");

        out.append("[standalone.stack]\n");
        out.append("prefix_enabled = ").append(jsonBool(stack, "prefixEnabled", false)).append('\n');
        out.append("prefix_start_spacer = ").append(SimpleToml.quote(jsonString(stack, "prefixStartSpacer", ""))).append('\n');
        out.append("prefix_mid_spacer = ").append(SimpleToml.quote(jsonString(stack, "prefixMidSpacer", " "))).append('\n');
        out.append("prefix_end_spacer = ").append(SimpleToml.quote(jsonString(stack, "prefixEndSpacer", ""))).append('\n');
        out.append("suffix_enabled = ").append(jsonBool(stack, "suffixEnabled", false)).append('\n');
        out.append("suffix_start_spacer = ").append(SimpleToml.quote(jsonString(stack, "suffixStartSpacer", ""))).append('\n');
        out.append("suffix_mid_spacer = ").append(SimpleToml.quote(jsonString(stack, "suffixMidSpacer", " "))).append('\n');
        out.append("suffix_end_spacer = ").append(SimpleToml.quote(jsonString(stack, "suffixEndSpacer", ""))).append('\n');
        out.append("deduplicate = ").append(jsonBool(stack, "deduplicate", true)).append("\n\n");

        out.append("[bridge]\n");
        out.append("url = ").append(SimpleToml.quote(jsonString(api, "url", "http://127.0.0.1:8737"))).append('\n');
        String migratedInlineToken = jsonString(api, "token", "");
        out.append("token = ").append(SimpleToml.quote(migratedInlineToken)).append('\n');
        out.append("token_file = ").append(SimpleToml.quote(
                jsonString(api, "tokenFile", migratedInlineToken.isBlank() ? "token" : ""))).append('\n');
        out.append("write_enabled = ").append(isStandalone ? false : bridgeWriteEnabled).append('\n');
        out.append("write_token = ").append(SimpleToml.quote(jsonString(api, "writeToken", ""))).append('\n');
        out.append("write_token_file = ").append(SimpleToml.quote(jsonString(api, "writeTokenFile", ""))).append('\n');
        out.append("connect_timeout_ms = ").append(jsonInt(api, "connectTimeoutMs", 1500)).append('\n');
        out.append("request_timeout_ms = ").append(jsonInt(api, "requestTimeoutMs", 2500)).append('\n');
        out.append("refresh_seconds = ").append(jsonInt(root, "refreshSeconds", 30)).append('\n');
        out.append("stale_grace_seconds = ").append(jsonInt(root, "staleGraceSeconds", 300)).append('\n');
        out.append("fail_closed = ").append(jsonBool(root, "failClosed", true)).append('\n');
        out.append("use_stale_on_error = ").append(jsonBool(root, "useStaleOnError", true)).append('\n');
        out.append("sse_enabled = ").append(jsonBool(sse, "enabled", true)).append('\n');
        out.append("sse_reconnect_min_ms = ").append(jsonLong(sse, "reconnectMinMs", 1000L)).append('\n');
        out.append("sse_reconnect_max_ms = ").append(jsonLong(sse, "reconnectMaxMs", 30_000L)).append("\n\n");

        out.append("[chat]\n");
        out.append("enabled = ").append(jsonBool(chat, "enabled", true)).append('\n');
        out.append("format = ").append(SimpleToml.quote(jsonString(chat, "format", DisplayFormat.DEFAULT_CHAT_FORMAT))).append("\n\n");

        out.append("[display]\n");
        out.append("enabled = ").append(jsonBool(display, "enabled", true)).append('\n');

        Path backup = jsonFile.resolveSibling(jsonFile.getFileName() + ".bak-json-" + System.currentTimeMillis());
        Files.copy(jsonFile, backup, StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(tomlFile, out.toString(), StandardCharsets.UTF_8);
        Files.deleteIfExists(jsonFile);
        if (logger != null) {
            logger.info("Migrated {} -> {} (backup: {})",
                    jsonFile.getFileName(), tomlFile.getFileName(), backup.getFileName());
        }
    }

    private static Loaded parseToml(
            SimpleToml.Table root,
            Path configDir,
            String envToken,
            String envWriteToken) throws ParseException, SimpleToml.TomlException {
        SimpleToml.Table standalone = root.table("standalone");
        SimpleToml.Table bridge = root.table("bridge");
        SimpleToml.Table legacyApi = root.table("api");
        SimpleToml.Table legacySse = root.table("sse");
        SimpleToml.Table legacyWrite = root.table("write");
        SimpleToml.Table chat = root.table("chat");
        SimpleToml.Table display = root.table("display");

        String rawMode = root.string("mode", "standalone").trim().toLowerCase(Locale.ROOT);
        boolean isStandalone;
        if (rawMode.isEmpty() || "bridge".equals(rawMode)) {
            isStandalone = false;
        } else if ("standalone".equals(rawMode)) {
            isStandalone = true;
        } else {
            throw new ParseException("mode must be 'bridge' or 'standalone', got: " + rawMode);
        }

        URI apiUrl = null;
        String token = "";
        String writeToken = "";
        List<String> readTokens = List.of();
        List<String> writeTokens = List.of();
        boolean writeEnabled;
        boolean sseEnabled;
        StandaloneConfig standaloneCfg = null;

        if (isStandalone) {
            writeEnabled = standalone.has("write_enabled")
                    ? standalone.bool("write_enabled", true)
                    : legacyWrite.bool("enabled", true);
            sseEnabled = false;
            String rawStorage = standalone.string("storage_dir", "stonyperms/data").trim();
            if (rawStorage.isEmpty()) {
                rawStorage = "stonyperms/data";
            }
            Path storagePath = resolvePath(configDir, rawStorage, "standalone.storage_dir");
            String storageType;
            try {
                storageType = StandaloneConfig.normalizeStorageType(
                        standalone.string("storage_type", "json"));
            } catch (IllegalArgumentException error) {
                throw new ParseException(error.getMessage(), error);
            }
            SimpleToml.Table db = standalone.table("database");
            String rawDbFile = db.string("file", "").trim();
            if (!rawDbFile.isEmpty() && !":memory:".equals(rawDbFile) && !rawDbFile.startsWith("file:")) {
                rawDbFile = resolvePath(configDir, rawDbFile, "standalone.database.file").toString();
            }
            String rawPwFile = db.string("password_file", "").trim();
            if (!rawPwFile.isEmpty()) {
                rawPwFile = resolvePath(configDir, rawPwFile, "standalone.database.password_file").toString();
            }
            DatabaseConfig dbCfg;
            try {
                dbCfg = new DatabaseConfig(
                        rawDbFile,
                        db.string("host", "127.0.0.1"),
                        db.integer("port", 0),
                        db.string("database", "stonyperms"),
                        db.string("username", "stonyperms"),
                        db.string("password", ""),
                        rawPwFile,
                        db.string("table_prefix", DatabaseConfig.DEFAULT_TABLE_PREFIX),
                        db.string("ssl_mode", "prefer"),
                        db.integer("max_pool_size", 10),
                        db.integer("min_idle", 5),
                        db.longVal("max_lifetime_seconds", 1800L),
                        db.integer("connect_timeout_seconds", 5));
            } catch (IllegalArgumentException error) {
                throw new ParseException(error.getMessage(), error);
            }

            SimpleToml.Table stack = standalone.table("stack");
            StandaloneConfig.StackConfig stackCfg = new StandaloneConfig.StackConfig(
                    stack.bool("prefix_enabled", false),
                    stack.string("prefix_start_spacer", ""),
                    stack.string("prefix_mid_spacer", " "),
                    stack.string("prefix_end_spacer", ""),
                    stack.bool("suffix_enabled", false),
                    stack.string("suffix_start_spacer", ""),
                    stack.string("suffix_mid_spacer", " "),
                    stack.string("suffix_end_spacer", ""),
                    stack.bool("deduplicate", true));
            try {
                standaloneCfg = new StandaloneConfig(
                        storageType,
                        storagePath,
                        dbCfg,
                        standalone.string("default_group", "default").trim(),
                        standalone.string("primary_group_calculation", "stored").trim(),
                        stackCfg,
                        standalone.bool("audit_log", true),
                        standalone.string("web_base_url", StandaloneConfig.DEFAULT_WEB_URL).trim(),
                        Math.max(0L, standalone.longVal("expiry_cleanup_seconds", 60L)),
                        standalone.string("web_paste_url", PasteE2E.DEFAULT_PUBLIC_PASTE_URL));
            } catch (IllegalArgumentException error) {
                throw new ParseException(error.getMessage(), error);
            }
        } else {
            String rawUrl = bridge.has("url")
                    ? bridge.string("url", "http://127.0.0.1:8737")
                    : legacyApi.string("url", "http://127.0.0.1:8737");
            rawUrl = rawUrl.trim();
            try {
                apiUrl = URI.create(rawUrl);
            } catch (IllegalArgumentException error) {
                throw new ParseException("bridge.url is not a valid URI: " + rawUrl, error);
            }
            String scheme = apiUrl.getScheme() == null ? "" : apiUrl.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new ParseException("bridge.url must use http or https");
            }
            if (apiUrl.getHost() == null || apiUrl.getHost().isBlank()) {
                throw new ParseException("bridge.url must include a host");
            }
            if (apiUrl.getPort() > 65535) {
                throw new ParseException("bridge.url port out of range: " + apiUrl.getPort());
            }

            String inlineToken = bridge.has("token") ? bridge.string("token", "") : legacyApi.string("token", "");
            String tokenFile = bridge.has("token_file")
                    ? bridge.string("token_file", "")
                    : legacyApi.string("token_file", "");
            readTokens = resolveTokens(inlineToken, tokenFile, configDir, envToken);
            if (readTokens.isEmpty()) {
                throw new ParseException("no API token: set STONYPERMS_TOKEN, bridge.token, or bridge.token_file");
            }
            token = readTokens.getFirst();
            for (String readToken : readTokens) {
                validateTokenFormat(readToken, "API token");
            }

            writeEnabled = bridge.has("write_enabled")
                    ? bridge.bool("write_enabled", false)
                    : legacyWrite.bool("enabled", false);
            if (writeEnabled) {
                String inlineWrite = bridge.has("write_token")
                        ? bridge.string("write_token", "")
                        : legacyApi.string("write_token", "");
                String writeFile = bridge.has("write_token_file")
                        ? bridge.string("write_token_file", "")
                        : legacyApi.string("write_token_file", "");
                writeTokens = resolveTokens(inlineWrite, writeFile, configDir, envWriteToken);
                if (writeTokens.isEmpty()) {
                    throw new ParseException(
                            "bridge.write_enabled is true but no write token was found: "
                                    + "set STONYPERMS_WRITE_TOKEN, bridge.write_token, or bridge.write_token_file");
                }
                writeToken = writeTokens.getFirst();
                for (String writeTok : writeTokens) {
                    validateTokenFormat(writeTok, "API write token");
                }
                boolean overlap = writeTokens.stream().anyMatch(readTokens::contains);
                if (overlap || HttpServerConfig.constantTimeEquals(token, writeToken)) {
                    throw new ParseException("API read and write tokens must be distinct");
                }
            }
            sseEnabled = bridge.has("sse_enabled")
                    ? bridge.bool("sse_enabled", true)
                    : legacySse.bool("enabled", true);
        }

        int connectTimeout = Math.max(250, bridge.has("connect_timeout_ms")
                ? bridge.integer("connect_timeout_ms", 1500)
                : legacyApi.integer("connect_timeout_ms", 1500));
        int requestTimeout = Math.max(500, bridge.has("request_timeout_ms")
                ? bridge.integer("request_timeout_ms", 2500)
                : legacyApi.integer("request_timeout_ms", 2500));
        int refreshSeconds = Math.max(5, bridge.has("refresh_seconds")
                ? bridge.integer("refresh_seconds", 30)
                : root.integer("refresh_seconds", 30));
        int staleGraceSeconds = Math.max(0, bridge.has("stale_grace_seconds")
                ? bridge.integer("stale_grace_seconds", 300)
                : root.integer("stale_grace_seconds", 300));
        boolean failClosed = bridge.has("fail_closed")
                ? bridge.bool("fail_closed", true)
                : root.bool("fail_closed", true);
        boolean useStaleOnError = bridge.has("use_stale_on_error")
                ? bridge.bool("use_stale_on_error", true)
                : root.bool("use_stale_on_error", true);
        long sseMin = Math.max(100L, bridge.has("sse_reconnect_min_ms")
                ? bridge.longVal("sse_reconnect_min_ms", 1000L)
                : legacySse.longVal("reconnect_min_ms", 1000L));
        long sseMax = Math.max(sseMin, bridge.has("sse_reconnect_max_ms")
                ? bridge.longVal("sse_reconnect_max_ms", 30_000L)
                : legacySse.longVal("reconnect_max_ms", 30_000L));
        String defaultActor = root.has("default_actor")
                ? root.string("default_actor", "").trim()
                : (bridge.has("default_actor")
                        ? bridge.string("default_actor", "").trim()
                        : legacyWrite.string("default_actor", "").trim());

        return new Loaded(
                isStandalone,
                apiUrl,
                token,
                writeToken,
                root.string("server_name", "").trim(),
                refreshSeconds,
                staleGraceSeconds,
                failClosed,
                useStaleOnError,
                root.bool("apply_to_ops", true),
                writeEnabled,
                defaultActor,
                sseEnabled,
                sseMin,
                sseMax,
                display.bool("enabled", true),
                chat.bool("enabled", true),
                DisplayFormat.normalizeChatFormat(chat.string("format", DisplayFormat.DEFAULT_CHAT_FORMAT)),
                root.bool("debug", false),
                connectTimeout,
                requestTimeout,
                standaloneCfg,
                readTokens,
                writeTokens);
    }

    private static List<String> resolveTokens(String inline, String tokenFile, Path configDir, String envToken)
            throws ParseException {
        if (envToken != null && !envToken.isBlank()) {
            return HttpServerConfig.parseTokenLines(envToken);
        }
        if (tokenFile != null && !tokenFile.isBlank()) {
            Path path = resolvePath(configDir, tokenFile.trim(), "token_file");
            if (!Files.isRegularFile(path)) {
                throw new ParseException("token file not found or unreadable: " + path);
            }
            try {
                return HttpServerConfig.parseTokenLines(Files.readString(path, StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new ParseException("cannot read token file: " + path, error);
            }
        }
        if (inline != null && !inline.isBlank()) {
            return List.of(inline.trim());
        }
        return List.of();
    }

    private static Path resolvePath(Path baseDir, String raw, String field) throws ParseException {
        try {
            Path path = Path.of(raw.trim());
            return path.isAbsolute() ? path : baseDir.resolve(path);
        } catch (InvalidPathException error) {
            throw new ParseException("invalid path for " + field + ": " + raw, error);
        }
    }

    private static void validateTokenFormat(String token, String label) throws ParseException {
        if (token.length() < MIN_TOKEN_LENGTH) {
            throw new ParseException(label + " must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new ParseException(label + " must not contain whitespace or control characters");
            }
        }
    }

    private static JsonObject jsonObject(JsonObject parent, String key) throws ParseException {
        if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) {
            return new JsonObject();
        }
        JsonElement el = parent.get(key);
        if (!el.isJsonObject()) {
            throw new ParseException("Invalid JSON field '" + key + "': expected object");
        }
        return el.getAsJsonObject();
    }

    private static String jsonString(JsonObject parent, String key, String fallback) throws ParseException {
        if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = parent.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new ParseException("Invalid JSON field '" + key + "': expected string");
        }
        return el.getAsString();
    }

    private static boolean jsonBool(JsonObject parent, String key, boolean fallback) throws ParseException {
        if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = parent.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new ParseException("Invalid JSON field '" + key + "': expected boolean");
        }
        return el.getAsBoolean();
    }

    private static int jsonInt(JsonObject parent, String key, int fallback) throws ParseException {
        if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = parent.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new ParseException("Invalid JSON field '" + key + "': expected integer");
        }
        return el.getAsInt();
    }

    private static long jsonLong(JsonObject parent, String key, long fallback) throws ParseException {
        if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = parent.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new ParseException("Invalid JSON field '" + key + "': expected integer");
        }
        return el.getAsLong();
    }
}
