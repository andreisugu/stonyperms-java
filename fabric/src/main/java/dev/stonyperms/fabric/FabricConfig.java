package dev.stonyperms.fabric;

import dev.stonyperms.core.DisplayFormat;
import dev.stonyperms.core.LegacyPathMigration;
import dev.stonyperms.core.config.CanonicalAdapterConfig;
import dev.stonyperms.core.local.StandaloneConfig;
import dev.stonyperms.core.server.HttpServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;

public record FabricConfig(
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
        boolean displayEnabled,
        boolean chatEnabled,
        String chatFormat,
        boolean debug,
        int connectTimeoutMs,
        int requestTimeoutMs,
        StandaloneConfig standalone,
        List<String> readTokens,
        List<String> writeTokens) {
    public FabricConfig {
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

    public static final int MIN_TOKEN_LENGTH = CanonicalAdapterConfig.MIN_TOKEN_LENGTH;
    public static final String FILE_NAME = CanonicalAdapterConfig.FILE_NAME;
    public static final String LEGACY_JSON_FILE_NAME = CanonicalAdapterConfig.LEGACY_JSON_FILE_NAME;
    /** Config file name used before the project was renamed to StonyPerms Java. */
    public static final String LEGACY_FILE_NAME = "stonyperms-bridge.json";
    private static final Logger LOGGER = LoggerFactory.getLogger("stonyperms-java");

    /** Backward-compatible 10-arg constructor. */
    public FabricConfig(
            URI apiUrl,
            String token,
            String serverName,
            int refreshSeconds,
            int staleGraceSeconds,
            boolean failClosed,
            boolean useStaleOnError,
            boolean debug,
            int connectTimeoutMs,
            int requestTimeoutMs) {
        this(Mode.BRIDGE, apiUrl, token, "", serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, true, false, "", true, 1000L, 30_000L,
                true, true, DisplayFormat.DEFAULT_CHAT_FORMAT, debug, connectTimeoutMs, requestTimeoutMs, null, null, null);
    }

    /** Backward-compatible 17-arg constructor. */
    public FabricConfig(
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
            boolean debug,
            int connectTimeoutMs,
            int requestTimeoutMs) {
        this(Mode.BRIDGE, apiUrl, token, writeToken, serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, applyToOps, writeEnabled, defaultActor, sseEnabled, sseReconnectMinMs,
                sseReconnectMaxMs, true, true, DisplayFormat.DEFAULT_CHAT_FORMAT, debug,
                connectTimeoutMs, requestTimeoutMs, null, null, null);
    }

    /** Backward-compatible 20-arg constructor. */
    public FabricConfig(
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
            int requestTimeoutMs) {
        this(Mode.BRIDGE, apiUrl, token, writeToken, serverName, refreshSeconds, staleGraceSeconds, failClosed,
                useStaleOnError, applyToOps, writeEnabled, defaultActor, sseEnabled, sseReconnectMinMs,
                sseReconnectMaxMs, displayEnabled, chatEnabled, chatFormat, debug,
                connectTimeoutMs, requestTimeoutMs, null, null, null);
    }

    public boolean isStandalone() {
        return mode == Mode.STANDALONE;
    }

    /** Non-throwing check of existing config used during early Brigadier command registration. */
    public static boolean peekIsStandalone(Path configDir) {
        return CanonicalAdapterConfig.peekIsStandalone(configDir, LEGACY_JSON_FILE_NAME, LEGACY_FILE_NAME);
    }

    /**
     * Moves {@code stonyperms-bridge.json} to {@code stonyperms.json} once when neither
     * {@code stonyperms.toml} nor {@code stonyperms.json} exists, so installs created before the
     * StonyPermsBridge rename upgrade smoothly into the canonical TOML migration path.
     */
    static LegacyPathMigration.Result migrateLegacyFile(Path configDir) {
        if (Files.exists(configDir.resolve(FILE_NAME))) {
            return new LegacyPathMigration.Result(LegacyPathMigration.Outcome.CURRENT_ONLY, "");
        }
        return LegacyPathMigration.move(
                configDir.resolve(LEGACY_FILE_NAME),
                configDir.resolve(LEGACY_JSON_FILE_NAME),
                "config file");
    }

    public static FabricConfig load(Path configDir) throws ConfigException {
        return load(
                configDir,
                System.getenv("STONYPERMS_TOKEN"),
                System.getenv("STONYPERMS_WRITE_TOKEN"));
    }

    static FabricConfig load(Path configDir, String envToken) throws ConfigException {
        return load(configDir, envToken, null);
    }

    static FabricConfig load(Path configDir, String envToken, String envWriteToken) throws ConfigException {
        LegacyPathMigration.Result legacyResult = migrateLegacyFile(configDir);
        if (legacyResult.outcome() == LegacyPathMigration.Outcome.MIGRATED) {
            LOGGER.info(legacyResult.message());
        } else if (legacyResult.outcome() == LegacyPathMigration.Outcome.BOTH_PRESENT
                || legacyResult.outcome() == LegacyPathMigration.Outcome.FAILED) {
            LOGGER.warn(legacyResult.message());
        }
        try {
            CanonicalAdapterConfig.Loaded loaded = CanonicalAdapterConfig.load(
                    configDir, "Fabric / Quilt", envToken, envWriteToken, LOGGER,
                    LEGACY_JSON_FILE_NAME, LEGACY_FILE_NAME);
            return new FabricConfig(
                    loaded.standaloneMode() ? Mode.STANDALONE : Mode.BRIDGE,
                    loaded.apiUrl(),
                    loaded.token(),
                    loaded.writeToken(),
                    loaded.serverName(),
                    loaded.refreshSeconds(),
                    loaded.staleGraceSeconds(),
                    loaded.failClosed(),
                    loaded.useStaleOnError(),
                    loaded.applyToOps(),
                    loaded.writeEnabled(),
                    loaded.defaultActor(),
                    loaded.sseEnabled(),
                    loaded.sseReconnectMinMs(),
                    loaded.sseReconnectMaxMs(),
                    loaded.displayEnabled(),
                    loaded.chatEnabled(),
                    loaded.chatFormat(),
                    loaded.debug(),
                    loaded.connectTimeoutMs(),
                    loaded.requestTimeoutMs(),
                    loaded.standalone(),
                    loaded.readTokens(),
                    loaded.writeTokens());
        } catch (CanonicalAdapterConfig.ParseException error) {
            throw new ConfigException(error.getMessage(), error);
        }
    }

    public String effectiveDefaultActor() {
        if (!defaultActor.isEmpty()) {
            return defaultActor;
        }
        return serverName.isEmpty() ? "fabric" : "fabric:" + serverName;
    }

    public boolean isRemotePlainHttp() {
        return !isStandalone() && HttpServerConfig.isRemotePlainHttp(apiUrl);
    }

    public static final class ConfigException extends Exception {
        public ConfigException(String message) {
            super(message);
        }

        public ConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
