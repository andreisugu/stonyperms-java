package dev.stonyperms.core.local;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Relational database connection and pool settings for standalone mode. */
public record DatabaseConfig(
        String file,
        String host,
        int port,
        String database,
        String username,
        String password,
        String passwordFile,
        String tablePrefix,
        String sslMode,
        int maxPoolSize,
        int minIdle,
        long maxLifetimeSeconds,
        int connectTimeoutSeconds) {

    public static final Pattern TABLE_PREFIX_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{0,32}$");
    public static final String DEFAULT_TABLE_PREFIX = "stonyperms_";

    public DatabaseConfig {
        file = file == null ? "" : file.trim();
        host = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        validateHost(host);
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid database port (must be 0..65535): " + port);
        }
        database = (database == null || database.isBlank()) ? "stonyperms" : database.trim();
        username = (username == null || username.isBlank()) ? "stonyperms" : username.trim();
        password = password == null ? "" : password;
        passwordFile = passwordFile == null ? "" : passwordFile.trim();
        tablePrefix = (tablePrefix == null || tablePrefix.isEmpty()) ? DEFAULT_TABLE_PREFIX : tablePrefix;
        validateTablePrefix(tablePrefix);
        sslMode = (sslMode == null || sslMode.isBlank()) ? "prefer" : sslMode.trim();
        String sslNorm = sslMode.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of(
                "disable", "false", "none",
                "prefer", "preferred", "allow",
                "trust", "skip-verify",
                "require", "true", "verify-ca", "verify-full").contains(sslNorm)) {
            throw new IllegalArgumentException(
                    "Unsupported database ssl_mode '" + sslMode + "' "
                            + "(expected disable, prefer, allow, trust, skip-verify, require, verify-ca, or verify-full)");
        }
        maxPoolSize = maxPoolSize <= 0 ? 10 : maxPoolSize;
        minIdle = minIdle <= 0 ? Math.min(5, maxPoolSize) : Math.min(minIdle, maxPoolSize);
        maxLifetimeSeconds = maxLifetimeSeconds <= 0 ? 1800L : maxLifetimeSeconds;
        connectTimeoutSeconds = connectTimeoutSeconds <= 0 ? 5 : connectTimeoutSeconds;
    }

    /** Convenience constructor without passwordFile. */
    public DatabaseConfig(
            String file,
            String host,
            int port,
            String database,
            String username,
            String password,
            String tablePrefix,
            String sslMode,
            int maxPoolSize,
            int minIdle,
            long maxLifetimeSeconds,
            int connectTimeoutSeconds) {
        this(file, host, port, database, username, password, "", tablePrefix, sslMode,
                maxPoolSize, minIdle, maxLifetimeSeconds, connectTimeoutSeconds);
    }

    public static DatabaseConfig defaults() {
        return new DatabaseConfig(
                "", "127.0.0.1", 0, "stonyperms", "stonyperms", "", "",
                DEFAULT_TABLE_PREFIX, "prefer", 10, 5, 1800L, 5);
    }

    /** Validates host syntax so it can be safely embedded in JDBC connection URLs. */
    public static void validateHost(String host) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Invalid database host: host cannot be empty");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '?' || c == '&' || c == '/' || c == '#' || c == '\\'
                    || c == '@' || c <= 0x20 || c >= 0x7f) {
                throw new IllegalArgumentException(
                        "Invalid database host: contains forbidden character '" + c + "'");
            }
        }
        if (host.contains("://")) {
            throw new IllegalArgumentException("Invalid database host: must not include a URL scheme");
        }
    }

    public static void validateTablePrefix(String prefix) {
        if (prefix == null || !TABLE_PREFIX_PATTERN.matcher(prefix).matches()) {
            throw new IllegalArgumentException(
                    "Invalid database table prefix (must match ^[a-zA-Z0-9_]{0,32}$): " + prefix);
        }
    }

    /**
     * Resolves DB password in priority order: STONYPERMS_DB_PASSWORD env var,
     * STONYPERMS_DB_PASSWORD env var, inline password, then passwordFile.
     */
    public String resolvePassword() throws IOException {
        return resolvePassword(
                System.getenv("STONYPERMS_DB_PASSWORD"),
                System.getenv("STONYPERMS_DB_PASSWORD"));
    }

    public String resolvePassword(String primaryEnv, String globalEnv) throws IOException {
        if (primaryEnv != null && !primaryEnv.isEmpty()) {
            return trimTrailingNewlines(primaryEnv);
        }
        if (globalEnv != null && !globalEnv.isEmpty()) {
            return trimTrailingNewlines(globalEnv);
        }
        if (!password.isEmpty()) {
            return password;
        }
        if (!passwordFile.isEmpty()) {
            String raw = Files.readString(Path.of(passwordFile), StandardCharsets.UTF_8);
            return trimTrailingNewlines(raw);
        }
        return "";
    }

    private static String trimTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }
}
