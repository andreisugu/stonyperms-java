package dev.stonyperms.core.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Configuration for the embedded StonyPerms HTTP/HTTPS API, SSE event stream, and Web UI server.
 * Matches {@code stonyperms-gate/api.Options} validation and security defaults.
 */
public record HttpServerConfig(
        String listen,
        boolean allowRemote,
        List<String> readTokens,
        boolean writeEnabled,
        List<String> writeTokens,
        Path tlsCertFile,
        Path tlsKeyFile,
        int snapshotTtlSeconds,
        String defaultGroup,
        double rateLimitPerSec,
        int rateLimitBurst,
        double writeRateLimitPerSec,
        int writeRateLimitBurst,
        boolean sseEnabled,
        int sseMaxClients,
        String editorPublicUrl,
        String pluginVersion) {

    public static final int MIN_TOKEN_LENGTH = 16;
    public static final int MAX_TOKENS_PER_TIER = 4;
    public static final String DEFAULT_LISTEN = "127.0.0.1:8737";
    public static final int DEFAULT_SNAPSHOT_TTL_SECONDS = 30;
    public static final double DEFAULT_RATE_LIMIT_RPS = 60.0;
    public static final int DEFAULT_RATE_LIMIT_BURST = 120;
    public static final double DEFAULT_WRITE_RATE_LIMIT_RPS = 15.0;
    public static final int DEFAULT_WRITE_RATE_LIMIT_BURST = 30;
    public static final int DEFAULT_SSE_MAX_CLIENTS = 32;

    public HttpServerConfig {
        listen = (listen == null || listen.isBlank()) ? DEFAULT_LISTEN : listen.trim();
        HostPort hp = parseHostPort(listen);
        validateListen(hp.host(), listen, allowRemote);

        readTokens = normalizeTokens(readTokens, "read");
        if (writeEnabled) {
            writeTokens = normalizeTokens(writeTokens, "write");
            if (tokensOverlap(readTokens, writeTokens)) {
                throw new IllegalArgumentException("api: write tokens must be distinct from read tokens");
            }
        } else {
            writeTokens = List.of();
        }

        if ((tlsCertFile == null) != (tlsKeyFile == null)) {
            throw new IllegalArgumentException("api: TLS cert and key must be configured together");
        }
        snapshotTtlSeconds = snapshotTtlSeconds <= 0 ? DEFAULT_SNAPSHOT_TTL_SECONDS : snapshotTtlSeconds;
        defaultGroup = (defaultGroup == null || defaultGroup.isBlank())
                ? "default" : defaultGroup.trim().toLowerCase(Locale.ROOT);
        if (!Double.isFinite(rateLimitPerSec)) {
            throw new IllegalArgumentException("api: rate_limit_per_sec must be a finite number");
        }
        if (!Double.isFinite(writeRateLimitPerSec)) {
            throw new IllegalArgumentException("api: write_rate_limit_per_sec must be a finite number");
        }
        if (rateLimitPerSec == 0.0) {
            rateLimitPerSec = DEFAULT_RATE_LIMIT_RPS;
        }
        if (rateLimitBurst == 0) {
            rateLimitBurst = DEFAULT_RATE_LIMIT_BURST;
        }
        if (writeRateLimitPerSec == 0.0) {
            writeRateLimitPerSec = DEFAULT_WRITE_RATE_LIMIT_RPS;
        }
        if (writeRateLimitBurst == 0) {
            writeRateLimitBurst = DEFAULT_WRITE_RATE_LIMIT_BURST;
        }
        sseMaxClients = sseMaxClients <= 0 ? DEFAULT_SSE_MAX_CLIENTS : sseMaxClients;
        editorPublicUrl = normalizeEditorPublicUrl(editorPublicUrl);
        pluginVersion = pluginVersion == null ? "" : pluginVersion.trim();
    }

    public boolean tlsEnabled() {
        return tlsCertFile != null && tlsKeyFile != null;
    }

    public HostPort listenHostPort() {
        return parseHostPort(listen);
    }

    /** Derives the public base URL used for /editor, /verbose, and /tree links. */
    public String resolvedPublicBaseUrl(int boundPort) {
        if (!editorPublicUrl.isEmpty()) {
            return editorPublicUrl;
        }
        HostPort hp = parseHostPort(listen);
        String scheme = tlsEnabled() ? "https" : "http";
        String host = hp.host();
        if (host.isEmpty() || "0.0.0.0".equals(host) || "::".equals(host)) {
            host = "127.0.0.1";
        }
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int port = boundPort > 0 ? boundPort : hp.port();
        return scheme + "://" + host + ":" + port;
    }

    public record HostPort(String host, int port) {
    }

    public static HostPort parseHostPort(String listen) {
        if (listen == null || listen.isBlank()) {
            throw new IllegalArgumentException("api: listen address is required");
        }
        String trimmed = listen.trim();
        String host;
        String portStr;
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close < 0 || close + 1 >= trimmed.length() || trimmed.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("api: invalid listen address \"" + listen + "\"");
            }
            host = trimmed.substring(1, close);
            portStr = trimmed.substring(close + 2);
        } else {
            int colon = trimmed.lastIndexOf(':');
            if (colon < 0) {
                throw new IllegalArgumentException("api: invalid listen address \"" + listen + "\" (missing port)");
            }
            host = trimmed.substring(0, colon);
            portStr = trimmed.substring(colon + 1);
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("api: invalid port in listen address \"" + listen + "\"");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("api: port out of range in listen address \"" + listen + "\"");
        }
        return new HostPort(host, port);
    }

    private static void validateListen(String host, String listen, boolean allowRemote) {
        if (allowRemote) {
            return;
        }
        if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host)) {
            return;
        }
        try {
            if (!host.isEmpty()) {
                InetAddress addr = InetAddress.getByName(host);
                if (addr.isLoopbackAddress()) {
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        throw new IllegalArgumentException(
                "api: refusing non-loopback listen address \"" + listen + "\" without allow_remote");
    }

    /**
     * Resolves tokens in canonical precedence order: environment variable, then token file,
     * then inline value. An explicitly configured token file must exist and be readable.
     */
    public static List<String> loadTokens(String envVar, String inlineValue, Path tokenFile) throws IOException {
        List<String> out = new ArrayList<>();
        if (envVar != null && !envVar.isBlank()) {
            String fromEnv = System.getenv(envVar);
            if (fromEnv != null && !fromEnv.isBlank()) {
                splitTokenLines(fromEnv, out);
                return out;
            }
        }
        if (tokenFile != null) {
            if (!Files.isRegularFile(tokenFile)) {
                throw new IOException("token file not found or unreadable: " + tokenFile);
            }
            splitTokenLines(Files.readString(tokenFile, StandardCharsets.UTF_8), out);
            return out;
        }
        if (inlineValue != null && !inlineValue.isBlank()) {
            splitTokenLines(inlineValue, out);
            return out;
        }
        return out;
    }

    private static void splitTokenLines(String raw, List<String> dest) {
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                dest.add(trimmed);
            }
        }
    }

    private static List<String> normalizeTokens(List<String> rawTokens, String tier) {
        Set<String> seen = new LinkedHashSet<>();
        if (rawTokens != null) {
            for (String raw : rawTokens) {
                if (raw == null) {
                    continue;
                }
                String tok = raw.trim();
                if (tok.isEmpty()) {
                    continue;
                }
                if (tok.length() < MIN_TOKEN_LENGTH) {
                    throw new IllegalArgumentException(
                            "api: " + tier + " token must be at least " + MIN_TOKEN_LENGTH + " characters");
                }
                if (hasControlChars(tok)) {
                    throw new IllegalArgumentException(
                            "api: " + tier + " token must not contain whitespace or control characters");
                }
                if (seen.add(tok) && seen.size() > MAX_TOKENS_PER_TIER) {
                    throw new IllegalArgumentException(
                            "api: at most " + MAX_TOKENS_PER_TIER + " " + tier + " tokens are allowed");
                }
            }
        }
        if (seen.isEmpty()) {
            throw new IllegalArgumentException(
                    "api: at least one " + tier + " token (>= " + MIN_TOKEN_LENGTH + " characters) is required");
        }
        return List.copyOf(seen);
    }

    private static boolean hasControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses a token file or inline value into its rotation list: every
     * non-blank, non-comment line in order, de-duplicated and capped at
     * {@code MAX_TOKENS_PER_TIER} like the hub-side {@code LoadTokens}.
     * Supports Gate-compatible multi-line rotation files with {@code #} comments.
     */
    public static List<String> parseTokenLines(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> split = new ArrayList<>();
        splitTokenLines(raw, split);
        List<String> out = new ArrayList<>();
        for (String token : split) {
            if (!out.contains(token)) {
                out.add(token);
            }
            if (out.size() >= MAX_TOKENS_PER_TIER) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /**
     * Extracts the first non-blank, non-comment token line from a token file or inline value.
     * Supports Gate-compatible multi-line rotation files with {@code #} comments.
     */
    public static String parseFirstTokenLine(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        List<String> out = new ArrayList<>();
        splitTokenLines(raw, out);
        return out.isEmpty() ? "" : out.getFirst();
    }

    /** Constant-time equality check for secret tokens. */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean tokensOverlap(List<String> a, List<String> b) {
        boolean overlap = false;
        for (String x : a) {
            byte[] xb = x.getBytes(StandardCharsets.UTF_8);
            for (String y : b) {
                byte[] yb = y.getBytes(StandardCharsets.UTF_8);
                if (MessageDigest.isEqual(xb, yb)) {
                    overlap = true;
                }
            }
        }
        return overlap;
    }

    public static boolean isRemotePlainHttp(URI apiUrl) {
        if (apiUrl == null) {
            return false;
        }
        String scheme = apiUrl.getScheme();
        if (scheme == null || !scheme.equalsIgnoreCase("http")) {
            return false;
        }
        String host = apiUrl.getHost();
        if (host == null || host.isBlank()) {
            return true;
        }
        return !isLoopbackHost(host);
    }

    public static boolean isLoopbackHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return false;
        }
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if ("localhost".equals(host) || "::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host)) {
            return true;
        }
        // Parse dotted-quad IPv4 literally so 127.0.0.0/8 never triggers DNS resolution.
        String[] parts = host.split("\\.", -1);
        if (parts.length == 4) {
            try {
                int first = Integer.parseInt(parts[0]);
                if (first != 127) {
                    return false;
                }
                for (int i = 1; i < 4; i++) {
                    int octet = Integer.parseInt(parts[i]);
                    if (octet < 0 || octet > 255) {
                        return false;
                    }
                }
                return true;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    public static String normalizeEditorPublicUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("api_editor_public_url must be an absolute http(s) URL");
        }
        String scheme = parsed.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("api_editor_public_url must be an absolute http(s) URL");
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("api_editor_public_url must not contain a query or fragment");
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
