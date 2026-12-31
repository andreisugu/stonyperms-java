package dev.stonyperms.neoforge;

import dev.stonyperms.core.config.CanonicalAdapterConfig;
import dev.stonyperms.core.local.StandaloneConfig;
import dev.stonyperms.core.server.HttpServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.nio.file.Path;

public record NeoForgeConfig(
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
    public NeoForgeConfig {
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
    private static final Logger LOGGER = LoggerFactory.getLogger("stonyperms-java");

    public boolean isStandalone() {
        return mode == Mode.STANDALONE;
    }

    /** Non-throwing check of existing config used during early Brigadier command registration. */
    public static boolean peekIsStandalone(Path configDir) {
        return CanonicalAdapterConfig.peekIsStandalone(configDir, LEGACY_JSON_FILE_NAME);
    }

    public static NeoForgeConfig load(Path configDir) throws ConfigException {
        return load(
                configDir,
                System.getenv("STONYPERMS_TOKEN"),
                System.getenv("STONYPERMS_WRITE_TOKEN"));
    }

    static NeoForgeConfig load(Path configDir, String envToken) throws ConfigException {
        return load(configDir, envToken, null);
    }

    static NeoForgeConfig load(Path configDir, String envToken, String envWriteToken) throws ConfigException {
        try {
            CanonicalAdapterConfig.Loaded loaded = CanonicalAdapterConfig.load(
                    configDir, "NeoForge", envToken, envWriteToken, LOGGER, LEGACY_JSON_FILE_NAME);
            return new NeoForgeConfig(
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
        return serverName.isEmpty() ? "neoforge" : "neoforge:" + serverName;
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
