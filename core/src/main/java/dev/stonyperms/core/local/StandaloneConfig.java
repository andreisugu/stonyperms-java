package dev.stonyperms.core.local;

import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/** Configuration governing StonyPerms standalone local engine, storage backend, and web viewer URLs. */
public record StandaloneConfig(
        String storageType,
        Path storageDir,
        DatabaseConfig database,
        String defaultGroup,
        String primaryGroupCalculation,
        StackConfig stackConfig,
        boolean auditLogEnabled,
        String webBaseUrl,
        long expiryCleanupSeconds,
        String webPasteUrl) {

    public static final String DEFAULT_WEB_URL = "https://stonyperms.192015145.xyz";

    public record StackConfig(
            boolean prefixEnabled,
            String prefixStartSpacer,
            String prefixMidSpacer,
            String prefixEndSpacer,
            boolean suffixEnabled,
            String suffixStartSpacer,
            String suffixMidSpacer,
            String suffixEndSpacer,
            boolean deduplicate) {

        public StackConfig {
            prefixStartSpacer = prefixStartSpacer == null ? "" : prefixStartSpacer;
            prefixMidSpacer = prefixMidSpacer == null ? "" : prefixMidSpacer;
            prefixEndSpacer = prefixEndSpacer == null ? "" : prefixEndSpacer;
            suffixStartSpacer = suffixStartSpacer == null ? "" : suffixStartSpacer;
            suffixMidSpacer = suffixMidSpacer == null ? "" : suffixMidSpacer;
            suffixEndSpacer = suffixEndSpacer == null ? "" : suffixEndSpacer;
        }

        public static StackConfig defaults() {
            return new StackConfig(false, "", " ", "", false, "", " ", "", true);
        }
    }

    /** Backward-compatible 7-arg constructor defaulting to JSON storage and the public paste relay. */
    public StandaloneConfig(
            Path storageDir,
            String defaultGroup,
            String primaryGroupCalculation,
            StackConfig stackConfig,
            boolean auditLogEnabled,
            String webBaseUrl,
            long expiryCleanupSeconds) {
        this("json", storageDir, DatabaseConfig.defaults(), defaultGroup,
                primaryGroupCalculation, stackConfig, auditLogEnabled, webBaseUrl,
                expiryCleanupSeconds, PasteE2E.DEFAULT_PUBLIC_PASTE_URL);
    }

    /** Backward-compatible 9-arg constructor defaulting to the public paste relay. */
    public StandaloneConfig(
            String storageType,
            Path storageDir,
            DatabaseConfig database,
            String defaultGroup,
            String primaryGroupCalculation,
            StackConfig stackConfig,
            boolean auditLogEnabled,
            String webBaseUrl,
            long expiryCleanupSeconds) {
        this(storageType, storageDir, database, defaultGroup,
                primaryGroupCalculation, stackConfig, auditLogEnabled, webBaseUrl,
                expiryCleanupSeconds, PasteE2E.DEFAULT_PUBLIC_PASTE_URL);
    }

    public StandaloneConfig {
        storageType = normalizeStorageType(storageType);
        storageDir = Objects.requireNonNull(storageDir, "storageDir");
        database = database == null ? DatabaseConfig.defaults() : database;
        defaultGroup = (defaultGroup == null || defaultGroup.isBlank())
                ? "default" : defaultGroup.trim().toLowerCase(Locale.ROOT);
        String calc = primaryGroupCalculation == null ? "" : primaryGroupCalculation.trim().toLowerCase(Locale.ROOT);
        primaryGroupCalculation = switch (calc) {
            case "", "stored" -> "stored";
            case "parents-by-weight", "all-parents-by-weight" -> calc;
            default -> throw new IllegalArgumentException(
                    "Invalid primaryGroupCalculation '" + primaryGroupCalculation
                            + "' (expected stored, parents-by-weight, or all-parents-by-weight)");
        };
        stackConfig = stackConfig == null ? StackConfig.defaults() : stackConfig;
        webBaseUrl = normalizeWebUrl(webBaseUrl);
        expiryCleanupSeconds = Math.max(0L, expiryCleanupSeconds);
        webPasteUrl = PasteE2E.normalizePasteUrl(webPasteUrl);
    }

    public static StandaloneConfig defaults(Path storageDir) {
        return new StandaloneConfig(
                "json",
                storageDir,
                DatabaseConfig.defaults(),
                "default",
                "stored",
                StackConfig.defaults(),
                true,
                DEFAULT_WEB_URL,
                60L,
                PasteE2E.DEFAULT_PUBLIC_PASTE_URL);
    }

    public static String normalizeStorageType(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || clean.equals("json")) {
            return "json";
        }
        return switch (clean) {
            case "sqlite", "sqlite3" -> "sqlite";
            case "mysql" -> "mysql";
            case "mariadb" -> "mariadb";
            case "postgres", "postgresql" -> "postgresql";
            default -> throw new IllegalArgumentException(
                    "Unsupported standalone storage type '" + raw
                            + "' (expected json, sqlite, mysql, mariadb, or postgresql)");
        };
    }

    private static String normalizeWebUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_WEB_URL;
        }
        String trimmed = raw.trim();
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("webBaseUrl must be an absolute http(s) URL: " + raw, error);
        }
        String scheme = parsed.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("webBaseUrl must be an absolute http(s) URL: " + raw);
        }
        if (parsed.getPort() > 65535) {
            throw new IllegalArgumentException("webBaseUrl port out of range: " + raw);
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("webBaseUrl must not contain a query or fragment");
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? DEFAULT_WEB_URL : trimmed;
    }
}
