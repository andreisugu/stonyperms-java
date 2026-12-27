package dev.stonyperms.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FabricConfigTest {

    @TempDir
    Path configDir;

    @Test
    void createsDefaultCommentedTomlConfigInStandaloneModeWithWritesEnabled() throws Exception {
        assertTrue(FabricConfig.peekIsStandalone(configDir));

        FabricConfig config = FabricConfig.load(configDir, null);

        Path tomlFile = configDir.resolve(FabricConfig.FILE_NAME);
        assertEquals("stonyperms.toml", FabricConfig.FILE_NAME);
        assertTrue(Files.exists(tomlFile));
        String raw = Files.readString(tomlFile);
        assertTrue(raw.contains("config_version = 3"));
        assertTrue(raw.contains("web_paste_url = \"https://stonyperms-paste.192015145.xyz\""));
        assertTrue(raw.contains("[standalone.database]"));
        assertTrue(raw.contains("[bridge]"));

        assertTrue(config.isStandalone());
        assertEquals("https://stonyperms-paste.192015145.xyz", config.standalone().webPasteUrl());
        assertEquals(FabricConfig.Mode.STANDALONE, config.mode());
        assertNull(config.apiUrl());
        assertTrue(config.writeEnabled());
        assertFalse(config.sseEnabled());
        assertEquals(30, config.refreshSeconds());
        assertTrue(config.failClosed());
        assertTrue(config.useStaleOnError());
        assertTrue(config.applyToOps());
        assertTrue(config.displayEnabled());
        assertTrue(config.chatEnabled());
        assertEquals("{prefix}{name}{suffix}&r&7: &f{message}", config.chatFormat());
        assertFalse(config.isRemotePlainHttp());
    }

    @Test
    void readsCanonicalBridgeTomlAndTokenFile() throws Exception {
        Files.writeString(configDir.resolve("token"), "file-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "http://127.0.0.1:8737"
                token_file = "token"
                """);
        assertFalse(FabricConfig.peekIsStandalone(configDir));

        FabricConfig config = FabricConfig.load(configDir, null);

        assertFalse(config.isStandalone());
        assertEquals("file-token-0123456789", config.token());
        assertEquals(30, config.refreshSeconds());
        assertTrue(config.failClosed());
        assertTrue(config.useStaleOnError());
        assertTrue(config.applyToOps());
        assertFalse(config.writeEnabled());
        assertTrue(config.sseEnabled());
        assertTrue(config.displayEnabled());
        assertTrue(config.chatEnabled());
        assertEquals("{prefix}{name}{suffix}&r&7: &f{message}", config.chatFormat());
        assertFalse(config.isRemotePlainHttp());
    }

    @Test
    void migratesLegacyV01JsonToCanonicalTomlWithBackup() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.LEGACY_JSON_FILE_NAME), """
                {
                  "api": {"url": "http://perms.internal:8737", "token": "inline-token-0123456789"},
                  "serverName": "survival",
                  "refreshSeconds": 10,
                  "staleGraceSeconds": 60,
                  "failClosed": false,
                  "useStaleOnError": false,
                  "debug": true
                }
                """);
        assertFalse(FabricConfig.peekIsStandalone(configDir));

        FabricConfig config = FabricConfig.load(configDir, "env-token-0123456789");

        assertTrue(Files.exists(configDir.resolve(FabricConfig.FILE_NAME)));
        assertFalse(Files.exists(configDir.resolve(FabricConfig.LEGACY_JSON_FILE_NAME)));
        try (var stream = Files.list(configDir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("stonyperms.json.bak-json-")));
        }

        assertFalse(config.isStandalone());
        assertEquals("env-token-0123456789", config.token());
        assertEquals("survival", config.serverName());
        assertEquals(10, config.refreshSeconds());
        assertEquals(60, config.staleGraceSeconds());
        assertFalse(config.failClosed());
        assertFalse(config.useStaleOnError());
        assertTrue(config.applyToOps());
        assertFalse(config.writeEnabled());
        assertTrue(config.sseEnabled());
        assertTrue(config.debug());
        assertTrue(config.isRemotePlainHttp());
    }

    @Test
    void parsesWriteSseAndApplyToOpsAndRejectsMissingWriteToken() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "http://127.0.0.1:8737"
                token = "inline-token-0123456789"
                write_enabled = true
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve("write-token"), "file-write-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                server_name = "clankers"
                apply_to_ops = false
                default_actor = ""

                [bridge]
                url = "http://127.0.0.1:8737"
                token = "inline-token-0123456789"
                write_enabled = true
                write_token_file = "write-token"
                sse_enabled = false
                sse_reconnect_min_ms = 500
                sse_reconnect_max_ms = 5000
                """);

        FabricConfig config = FabricConfig.load(configDir, null, null);
        assertFalse(config.applyToOps());
        assertTrue(config.writeEnabled());
        assertEquals("file-write-token-0123456789", config.writeToken());
        assertEquals("fabric:clankers", config.effectiveDefaultActor());
        assertFalse(config.sseEnabled());
        assertEquals(500L, config.sseReconnectMinMs());
        assertEquals(5000L, config.sseReconnectMaxMs());

        FabricConfig envOverride = FabricConfig.load(configDir, null, "env-write-token-0123456789");
        assertEquals("env-write-token-0123456789", envOverride.writeToken());
    }

    @Test
    void rejectsUrlWithoutHostAndMissingTokenInBridgeMode() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "bridge"
                [bridge]
                url = "http:/api"
                token = "inline-token-0123456789"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null));
    }

    @Test
    void parsesStandaloneModeWithoutApiOrTokensAndSupportsPeek() throws Exception {
        assertTrue(FabricConfig.peekIsStandalone(configDir));
        Files.writeString(configDir.resolve(FabricConfig.LEGACY_FILE_NAME), """
                {"api": {"url": "http://127.0.0.1:8737", "token": "legacy-token-0123456789"}}
                """);
        assertFalse(FabricConfig.peekIsStandalone(configDir));
        Files.delete(configDir.resolve(FabricConfig.LEGACY_FILE_NAME));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "standalone"

                [standalone]
                storage_dir = "local-sp-data"
                primary_group_calculation = "all-parents-by-weight"

                [standalone.stack]
                prefix_enabled = true
                prefix_mid_spacer = "|"
                """);
        assertTrue(FabricConfig.peekIsStandalone(configDir));
        FabricConfig config = FabricConfig.load(configDir, null, null);
        assertTrue(config.isStandalone());
        assertEquals(FabricConfig.Mode.STANDALONE, config.mode());
        assertNull(config.apiUrl());
        assertTrue(config.writeEnabled());
        assertFalse(config.sseEnabled());
        assertFalse(config.isRemotePlainHttp());
        assertEquals(configDir.resolve("local-sp-data"), config.standalone().storageDir());
        assertEquals("all-parents-by-weight", config.standalone().primaryGroupCalculation());
        assertTrue(config.standalone().stackConfig().prefixEnabled());
        assertEquals("|", config.standalone().stackConfig().prefixMidSpacer());
    }

    @Test
    void parsesStandaloneDatabaseConfigAndValidates() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "standalone"

                [standalone]
                storage_type = "mariadb"

                [standalone.database]
                host = "db.internal"
                port = 3307
                database = "fabric_perms"
                username = "sp"
                table_prefix = "sp_fab_"
                ssl_mode = "skip-verify"
                """);
        FabricConfig cfg = FabricConfig.load(configDir, null, null);
        assertEquals("mariadb", cfg.standalone().storageType());
        assertEquals("db.internal", cfg.standalone().database().host());
        assertEquals(3307, cfg.standalone().database().port());
        assertEquals("sp_fab_", cfg.standalone().database().tablePrefix());

        // "trust" is rejected per SPEC.md §10.2 (use "skip-verify" instead)
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "standalone"
                [standalone]
                storage_type = "mariadb"
                [standalone.database]
                ssl_mode = "trust"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "standalone"
                [standalone]
                storage_type = "sqlite"
                [standalone.database]
                table_prefix = "bad-prefix!"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));
    }

    @Test
    void rejectsMalformedTomlWrongTypesAndSecurityScrewups() throws Exception {
        for (String badToml : new String[]{"", "   ", "mode = \"unterminated", "[broken", "mode = \"bogus\""}) {
            Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), badToml);
            assertFalse(FabricConfig.peekIsStandalone(configDir));
            assertThrows(FabricConfig.ConfigException.class,
                    () -> FabricConfig.load(configDir, "env-token-0123456789abcdef", null),
                    "Expected failure for TOML: " + badToml);
        }

        // Wrong section / primitive types
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                bridge = "http://127.0.0.1:8737"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, "env-token-0123456789abcdef", null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                [bridge]
                refresh_seconds = "thirty"
                url = "http://127.0.0.1:8737"
                token = "inline-token-0123456789abcdef"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Overlapping read & write tokens
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = "same-token-0123456789abcdef"
                write_enabled = true
                write_token = "same-token-0123456789abcdef"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // CRLF in inline token & out-of-range URL port
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:8737"
                token = "bad-token-012345\\r\\nInject"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "bridge"
                [bridge]
                url = "http://127.0.0.1:99999"
                token = "inline-token-0123456789abcdef"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Typo in primary_group_calculation, bad web_base_url, out-of-range DB port
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "standalone"
                [standalone]
                primary_group_calculation = "parents_by_weight"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "standalone"
                [standalone]
                web_base_url = "javascript:alert(1)"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "standalone"
                [standalone]
                web_paste_url = "\\thttps://paste.example.com"
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                mode = "standalone"
                [standalone.database]
                port = 70000
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));
    }

    @Test
    void supportsRotationTokenFilesAndClampsAllRuntimeOptions() throws Exception {
        Files.writeString(configDir.resolve("token"),
                "# rotation file\n\nfirst-read-token-0123456789\nsecond-read-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "https://perms.example.com:8737"
                token_file = "token"
                connect_timeout_ms = 50
                request_timeout_ms = 100
                refresh_seconds = 0
                stale_grace_seconds = -10
                sse_enabled = true
                sse_reconnect_min_ms = 4000
                sse_reconnect_max_ms = 1000

                [display]
                enabled = false

                [chat]
                enabled = false
                format = "[{name}] {message}"
                """);

        FabricConfig cfg = FabricConfig.load(configDir, null, null);
        assertEquals("first-read-token-0123456789", cfg.token());
        assertEquals(5, cfg.refreshSeconds());
        assertEquals(0, cfg.staleGraceSeconds());
        assertEquals(250, cfg.connectTimeoutMs());
        assertEquals(500, cfg.requestTimeoutMs());
        assertEquals(4000L, cfg.sseReconnectMinMs());
        assertEquals(4000L, cfg.sseReconnectMaxMs());
        assertFalse(cfg.displayEnabled());
        assertFalse(cfg.chatEnabled());
        assertEquals("[{name}] {message}", cfg.chatFormat());
        assertFalse(cfg.isRemotePlainHttp());
    }
}
