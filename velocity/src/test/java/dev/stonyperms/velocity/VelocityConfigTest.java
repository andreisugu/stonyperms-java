package dev.stonyperms.velocity;

import dev.stonyperms.core.server.HttpServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityConfigTest {

    private static final String READ_TOKEN = "read-token-0123456789abcdef";
    private static final String WRITE_TOKEN = "write-token-fedcba9876543210";

    @TempDir
    Path dataDir;

    @Test
    void loadOrCreateWritesBundledDefaultAndParsesSafely() throws Exception {
        VelocityConfig cfg = VelocityConfig.loadOrCreate(dataDir, "0.5.0-test");

        assertTrue(Files.isRegularFile(dataDir.resolve("config.toml")));
        assertTrue(cfg.isStandalone());
        assertEquals("standalone", cfg.mode());
        assertTrue(cfg.applyProxyPermissions());
        assertTrue(cfg.applyServerContexts());
        assertFalse(cfg.httpApiEnabled());
        assertNull(cfg.httpServerConfig());
        assertEquals("velocity", cfg.effectiveDefaultActor());
        assertNotNull(cfg.standalone());
        assertEquals("json", cfg.standalone().storageType());
        assertEquals("default", cfg.standalone().defaultGroup());
        assertEquals("stored", cfg.standalone().primaryGroupCalculation());
        assertEquals("https://stonyperms-paste.192015145.xyz", cfg.standalone().webPasteUrl());
        assertTrue(cfg.standaloneWriteEnabled());
    }

    @Test
    void parsesAllStandaloneDatabaseStackAndHttpApiOptions() throws Exception {
        Files.writeString(dataDir.resolve("api.token"),
                "# primary + rotation token\n\n" + READ_TOKEN + "\nsecond-read-token-0123456789\n",
                StandardCharsets.UTF_8);
        Files.writeString(dataDir.resolve("api-write.token"),
                "# write tier\n" + WRITE_TOKEN + "\n",
                StandardCharsets.UTF_8);
        Files.writeString(dataDir.resolve("db.pass"), "super-secret-pw\n", StandardCharsets.UTF_8);

        String toml = """
                config_version = 1
                mode = "standalone"
                apply_proxy_permissions = false
                apply_server_contexts = false
                refresh_seconds = 15
                stale_grace_seconds = 60
                fail_closed = false
                use_stale_on_error = false
                default_actor = "proxy-hub-1"
                debug = true

                [standalone]
                storage_type = "postgres"
                storage_dir = "custom-data"
                default_group = "Member"
                primary_group_calculation = "all-parents-by-weight"
                write_enabled = false
                audit_log = false
                web_base_url = "https://perms.example.com/"
                expiry_cleanup_seconds = 120

                [standalone.database]
                host = "pg.internal"
                port = 5432
                database = "sp_prod"
                username = "sp_user"
                password_file = "db.pass"
                table_prefix = "sp_vel_"
                ssl_mode = "require"
                max_pool_size = 20
                min_idle = 4
                max_lifetime_seconds = 900
                connect_timeout_seconds = 10

                [standalone.stack]
                prefix_enabled = true
                prefix_start_spacer = "["
                prefix_mid_spacer = "|"
                prefix_end_spacer = "] "
                suffix_enabled = true
                suffix_start_spacer = " ("
                suffix_mid_spacer = ","
                suffix_end_spacer = ")"
                deduplicate = false

                [http_api]
                enabled = true
                listen = "0.0.0.0:8740"
                allow_remote = true
                token_file = "api.token"
                write_enabled = true
                write_token_file = "api-write.token"
                snapshot_ttl_seconds = 45
                rate_limit_per_sec = 100
                rate_limit_burst = 200
                write_rate_limit_per_sec = 25.5
                write_rate_limit_burst = 50
                sse_enabled = false
                sse_max_clients = 16
                editor_public_url = "https://editor.example.com///"
                """;

        VelocityConfig cfg = VelocityConfig.parse(toml, dataDir, "0.5.0-test");
        assertTrue(cfg.isStandalone());
        assertFalse(cfg.applyProxyPermissions());
        assertFalse(cfg.applyServerContexts());
        assertEquals(15, cfg.refreshSeconds());
        assertEquals(60, cfg.staleGraceSeconds());
        assertFalse(cfg.failClosed());
        assertFalse(cfg.useStaleOnError());
        assertEquals("proxy-hub-1", cfg.effectiveDefaultActor());
        assertTrue(cfg.debug());

        assertEquals("postgresql", cfg.standalone().storageType());
        assertEquals(dataDir.resolve("custom-data"), cfg.standalone().storageDir());
        assertEquals("member", cfg.standalone().defaultGroup());
        assertEquals("all-parents-by-weight", cfg.standalone().primaryGroupCalculation());
        assertFalse(cfg.standaloneWriteEnabled());
        assertFalse(cfg.standalone().auditLogEnabled());
        assertEquals("https://perms.example.com", cfg.standalone().webBaseUrl());
        assertEquals("https://stonyperms-paste.192015145.xyz", cfg.standalone().webPasteUrl());
        assertEquals(120L, cfg.standalone().expiryCleanupSeconds());
        assertEquals("super-secret-pw", cfg.standalone().database().resolvePassword(null, null));
        assertEquals(5432, cfg.standalone().database().port());
        assertEquals("sp_vel_", cfg.standalone().database().tablePrefix());
        assertEquals(20, cfg.standalone().database().maxPoolSize());
        assertEquals(4, cfg.standalone().database().minIdle());

        assertTrue(cfg.standalone().stackConfig().prefixEnabled());
        assertEquals("|", cfg.standalone().stackConfig().prefixMidSpacer());
        assertTrue(cfg.standalone().stackConfig().suffixEnabled());
        assertFalse(cfg.standalone().stackConfig().deduplicate());

        assertTrue(cfg.httpApiEnabled());
        HttpServerConfig http = cfg.httpServerConfig();
        assertNotNull(http);
        assertEquals("0.0.0.0:8740", http.listen());
        assertTrue(http.allowRemote());
        assertEquals(2, http.readTokens().size());
        assertEquals(READ_TOKEN, http.readTokens().getFirst());
        assertTrue(http.writeEnabled());
        assertEquals(1, http.writeTokens().size());
        assertEquals(WRITE_TOKEN, http.writeTokens().getFirst());
        assertEquals(45, http.snapshotTtlSeconds());
        assertEquals(100.0, http.rateLimitPerSec());
        assertEquals(200, http.rateLimitBurst());
        assertEquals(25.5, http.writeRateLimitPerSec());
        assertEquals(50, http.writeRateLimitBurst());
        assertFalse(http.sseEnabled());
        assertEquals(16, http.sseMaxClients());
        assertEquals("https://editor.example.com", http.editorPublicUrl());
    }

    @Test
    void parsesBridgeModeAndClampsNumericBounds() throws Exception {
        Files.writeString(dataDir.resolve("bridge-read.token"),
                "# rotation\n" + READ_TOKEN + "\nbackup-read-token-0123456789\n", StandardCharsets.UTF_8);
        Files.writeString(dataDir.resolve("bridge-write.token"),
                WRITE_TOKEN + "\n", StandardCharsets.UTF_8);

        String toml = """
                mode = "bridge"
                refresh_seconds = 1
                stale_grace_seconds = -50

                [bridge]
                url = "https://hub.internal:8737"
                token_file = "bridge-read.token"
                write_enabled = true
                write_token_file = "bridge-write.token"
                connect_timeout_ms = 10
                request_timeout_ms = 20
                sse_enabled = true
                sse_reconnect_min_ms = 5000
                sse_reconnect_max_ms = 1000
                """;

        VelocityConfig cfg = VelocityConfig.parse(toml, dataDir, "0.5.0-test");
        assertFalse(cfg.isStandalone());
        assertEquals("bridge", cfg.mode());
        assertEquals("https://hub.internal:8737", cfg.bridgeUrl().toString());
        assertEquals(READ_TOKEN, cfg.bridgeToken());
        assertTrue(cfg.bridgeWriteEnabled());
        assertEquals(WRITE_TOKEN, cfg.bridgeWriteToken());
        assertEquals(5, cfg.refreshSeconds());
        assertEquals(0, cfg.staleGraceSeconds());
        assertEquals(250, cfg.bridgeConnectTimeoutMs());
        assertEquals(500, cfg.bridgeRequestTimeoutMs());
        assertEquals(5000L, cfg.bridgeSseReconnectMinMs());
        assertEquals(5000L, cfg.bridgeSseReconnectMaxMs());
    }

    @Test
    void rejectsMalformedTomlAndWrongValueTypesCleanly() {
        // Broken TOML syntax
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("mode = \"standalone\n[broken", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("= invalid", dataDir, "0.5.0"));

        // Wrong value types (must throw ConfigException, never ClassCastException!)
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("mode = 123", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("apply_proxy_permissions = \"yes\"", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("refresh_seconds = \"30\"", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("standalone = \"not-a-table\"", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("http_api = [1, 2, 3]", dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("""
                        mode = "standalone"
                        [http_api]
                        enabled = true
                        token = "read-token-0123456789abcdef"
                        rate_limit_per_sec = "fast"
                        """, dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class,
                () -> VelocityConfig.parse("mode = \"cluster\"", dataDir, "0.5.0"));
    }

    @Test
    void rejectsScrewupsInStandaloneDatabaseAndWebUrl() throws Exception {
        // Invalid storage_type
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone]
                storage_type = "oracle"
                """, dataDir, "0.5.0"));

        // Typo in primary_group_calculation (underscores instead of hyphens)
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone]
                primary_group_calculation = "parents_by_weight"
                """, dataDir, "0.5.0"));

        // Invalid web_base_url (XSS scheme / query / non-URL)
        for (String badUrl : new String[]{"javascript:alert(1)", "ftp://example.com", "https://example.com?a=1", "not-a-url"}) {
            assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                    mode = "standalone"
                    [standalone]
                    web_base_url = "%s"
                    """.formatted(badUrl), dataDir, "0.5.0"), "Expected failure for web_base_url=" + badUrl);
        }

        // Valid / disabled / invalid web_paste_url
        assertEquals("https://paste.example.com", VelocityConfig.parse("""
                mode = "standalone"
                [standalone]
                web_paste_url = "https://paste.example.com/"
                """, dataDir, "0.5.0").standalone().webPasteUrl());
        assertEquals("", VelocityConfig.parse("""
                mode = "standalone"
                [standalone]
                web_paste_url = ""
                """, dataDir, "0.5.0").standalone().webPasteUrl());
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone]
                web_paste_url = "http://paste.example.com"
                """, dataDir, "0.5.0"));

        // Database port out of range & SQL injection table_prefix
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone.database]
                port = -1
                """, dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone.database]
                port = 70000
                """, dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [standalone.database]
                table_prefix = "sp_; DROP TABLE users;"
                """, dataDir, "0.5.0"));
    }

    @Test
    void rejectsScrewupsInHttpApiSecurityAndLimits() {
        // Non-loopback without allow_remote
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                listen = "0.0.0.0:8737"
                token = "%s"
                """.formatted(READ_TOKEN), dataDir, "0.5.0"));

        // Missing read token when http_api enabled
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                token_file = "does-not-exist.token"
                """, dataDir, "0.5.0"));

        // Overlapping read & write tokens
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                token = "%s"
                write_enabled = true
                write_token = "%s"
                """.formatted(READ_TOKEN, READ_TOKEN), dataDir, "0.5.0"));

        // Mismatched TLS cert without key
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                token = "%s"
                tls_cert = "cert.pem"
                """.formatted(READ_TOKEN), dataDir, "0.5.0"));

        // More than 4 tokens in a single tier
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                token = "tok1-0123456789abcdef\\ntok2-0123456789abcdef\\ntok3-0123456789abcdef\\ntok4-0123456789abcdef\\ntok5-0123456789abcdef"
                """, dataDir, "0.5.0"));

        // Invalid listen port / missing port
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                listen = "127.0.0.1"
                token = "%s"
                """.formatted(READ_TOKEN), dataDir, "0.5.0"));
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                listen = "127.0.0.1:99999"
                token = "%s"
                """.formatted(READ_TOKEN), dataDir, "0.5.0"));

        // Invalid editor_public_url
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "standalone"
                [http_api]
                enabled = true
                token = "%s"
                editor_public_url = "https://example.com?token=leak"
                """.formatted(READ_TOKEN), dataDir, "0.5.0"));

        // Non-finite rate limit via HttpServerConfig directly
        assertThrows(IllegalArgumentException.class, () -> new HttpServerConfig(
                "127.0.0.1:8737", false, java.util.List.of(READ_TOKEN), false, java.util.List.of(),
                null, null, 30, "default", Double.NaN, 10, 15.0, 30, true, 32, "", "0.5.0"));
        assertThrows(IllegalArgumentException.class, () -> new HttpServerConfig(
                "127.0.0.1:8737", false, java.util.List.of(READ_TOKEN), false, java.util.List.of(),
                null, null, 30, "default", Double.POSITIVE_INFINITY, 10, 15.0, 30, true, 32, "", "0.5.0"));
    }

    @Test
    void rejectsBridgeModeScrewups() {
        // Missing token
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token_file = "missing.token"
                """, dataDir, "0.5.0"));

        // Short read token
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = "short"
                """, dataDir, "0.5.0"));

        // Overlapping read & write tokens in bridge mode
        assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = "%s"
                write_enabled = true
                write_token = "%s"
                """.formatted(READ_TOKEN, READ_TOKEN), dataDir, "0.5.0"));

        // Invalid bridge URLs
        for (String bad : new String[]{"ftp://127.0.0.1:8737", "http://", "http://127.0.0.1:99999", "not a url"}) {
            assertThrows(VelocityConfig.ConfigException.class, () -> VelocityConfig.parse("""
                    mode = "bridge"
                    [bridge]
                    url = "%s"
                    token = "%s"
                    """.formatted(bad, READ_TOKEN), dataDir, "0.5.0"), "Expected failure for bridge.url=" + bad);
        }
    }

    @Test
    void parsesInlineBridgeTokenWithTrailingNewlineAndChecksLoopbackUrls() throws Exception {
        VelocityConfig cfg = VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://[::1]:8737"
                token = "%s\\n"
                """.formatted(READ_TOKEN), dataDir, "0.5.0");
        assertEquals(READ_TOKEN, cfg.bridgeToken());
        assertFalse(cfg.isRemotePlainHttp());

        VelocityConfig remote = VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://10.0.0.5:8737"
                token = "%s"
                """.formatted(READ_TOKEN), dataDir, "0.5.0");
        assertTrue(remote.isRemotePlainHttp());

        VelocityConfig loopRange = VelocityConfig.parse("""
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.42:8737"
                token = "%s"
                """.formatted(READ_TOKEN), dataDir, "0.5.0");
        assertFalse(loopRange.isRemotePlainHttp());
    }
}
