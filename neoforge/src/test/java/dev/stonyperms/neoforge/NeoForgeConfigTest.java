package dev.stonyperms.neoforge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NeoForgeConfigTest {

    private static final String VALID_TOKEN = "0123456789abcdef0123456789abcdef";
    private static final String WRITE_TOKEN = "fedcba9876543210fedcba9876543210";

    @Test
    void createsDefaultCommentedTomlConfigInStandaloneModeWithWritesEnabled(@TempDir Path dir) throws Exception {
        assertTrue(NeoForgeConfig.peekIsStandalone(dir));

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);

        assertEquals("stonyperms.toml", NeoForgeConfig.FILE_NAME);
        assertTrue(Files.isRegularFile(dir.resolve(NeoForgeConfig.FILE_NAME)));
        assertTrue(cfg.isStandalone());
        assertEquals("https://paste.stonyperms.192015145.xyz", cfg.standalone().webPasteUrl());
        assertTrue(cfg.writeEnabled());
        assertFalse(cfg.sseEnabled());
        assertTrue(cfg.failClosed());
        assertTrue(cfg.applyToOps());
        assertTrue(cfg.displayEnabled());
        assertTrue(cfg.chatEnabled());
        assertEquals("neoforge", cfg.effectiveDefaultActor());
        assertFalse(cfg.isRemotePlainHttp());
    }

    @Test
    void loadsBridgeTomlConfigFromEnvToken(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                """, StandardCharsets.UTF_8);
        assertFalse(NeoForgeConfig.peekIsStandalone(dir));

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, VALID_TOKEN, null);

        assertFalse(cfg.isStandalone());
        assertEquals(VALID_TOKEN, cfg.token());
        assertEquals("http://127.0.0.1:8737", cfg.apiUrl().toString());
        assertTrue(cfg.failClosed());
        assertTrue(cfg.applyToOps());
        assertFalse(cfg.writeEnabled());
        assertTrue(cfg.sseEnabled());
        assertTrue(cfg.displayEnabled());
        assertTrue(cfg.chatEnabled());
        assertEquals("neoforge", cfg.effectiveDefaultActor());
        assertFalse(cfg.isRemotePlainHttp());
    }

    @Test
    void loadsStandaloneSqliteTomlConfig(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "standalone"
                server_name = "modded"

                [standalone]
                storage_type = "sqlite"
                storage_dir = "sp-data"
                """, StandardCharsets.UTF_8);

        assertTrue(NeoForgeConfig.peekIsStandalone(dir));
        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isStandalone());
        assertEquals("https://paste.stonyperms.192015145.xyz", cfg.standalone().webPasteUrl());
        assertTrue(cfg.writeEnabled());
        assertFalse(cfg.sseEnabled());
        assertNotNull(cfg.standalone());
        assertEquals("sqlite", cfg.standalone().storageType());
        assertEquals(dir.resolve("sp-data"), cfg.standalone().storageDir());
        assertEquals("neoforge:modded", cfg.effectiveDefaultActor());
    }

    @Test
    void rejectsBridgeWithoutTokenAndWriteEnabledWithoutWriteToken(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"
                """, StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "http://127.0.0.1:8737"
                token = "%s"
                write_enabled = true
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));
        NeoForgeConfig ok = NeoForgeConfig.load(dir, null, WRITE_TOKEN);
        assertTrue(ok.writeEnabled());
        assertEquals(WRITE_TOKEN, ok.writeToken());
    }

    @Test
    void migratesLegacyJsonConfigsToCanonicalTomlWithBackup(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.LEGACY_JSON_FILE_NAME), """
                {
                  "mode": "standalone",
                  "serverName": "forge1"
                }
                """, StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isStandalone());
        assertEquals("https://paste.stonyperms.192015145.xyz", cfg.standalone().webPasteUrl());
        assertTrue(cfg.writeEnabled());
        assertEquals("forge1", cfg.serverName());
        assertTrue(Files.exists(dir.resolve(NeoForgeConfig.FILE_NAME)));
        assertFalse(Files.exists(dir.resolve(NeoForgeConfig.LEGACY_JSON_FILE_NAME)));
        String saved = Files.readString(dir.resolve(NeoForgeConfig.FILE_NAME), StandardCharsets.UTF_8);
        assertTrue(saved.contains("config_version = 3"));
        assertTrue(saved.contains("server_name = \"forge1\""));
    }

    @Test
    void migratesLegacyV0JsonWithoutModeAsBridge(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.LEGACY_JSON_FILE_NAME), """
                {
                  "api": { "url": "http://127.0.0.1:8737", "token": "%s" },
                  "serverName": "legacy-forge"
                }
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertFalse(cfg.isStandalone());
        assertFalse(cfg.writeEnabled());
        String saved = Files.readString(dir.resolve(NeoForgeConfig.FILE_NAME), StandardCharsets.UTF_8);
        assertTrue(saved.contains("mode = \"bridge\""));
    }

    @Test
    void detectsRemotePlainHttp(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "http://10.0.0.5:8737"
                token = "%s"
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isRemotePlainHttp());
    }

    @Test
    void rejectsMalformedTomlOverlappingTokensAndInvalidStandaloneOptions(@TempDir Path dir) throws Exception {
        for (String badToml : new String[]{"", "mode = \"broken", "[bad", "mode = \"cluster\""}) {
            Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), badToml, StandardCharsets.UTF_8);
            assertFalse(NeoForgeConfig.peekIsStandalone(dir));
            assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, VALID_TOKEN, null));
        }

        // Overlapping read & write tokens
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "http://127.0.0.1:8737"
                token = "%s"
                write_enabled = true
                write_token = "%s"
                """.formatted(VALID_TOKEN, VALID_TOKEN), StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        // Typo in primary_group_calculation, bad web_base_url, out-of-range DB port, bad API port
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "mode = \"standalone\"\n[standalone]\nprimary_group_calculation = \"parents_by_weight\"\n",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "mode = \"standalone\"\n[standalone]\nweb_base_url = \"javascript:alert(1)\"\n",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "mode = \"standalone\"\n[standalone.database]\nport = 99999\n",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "mode = \"bridge\"\n[bridge]\nurl = \"http://127.0.0.1:99999\"\ntoken = \"" + VALID_TOKEN + "\"\n",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));
    }

    @Test
    void supportsCommentedRotationTokenFileAndClampsOptions(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("token"), "# comment\n\n" + VALID_TOKEN + "\nsecond-token-0123456789abcdef\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                config_version = 3
                mode = "bridge"

                [bridge]
                url = "https://hub.example.com"
                token_file = "token"
                connect_timeout_ms = 10
                request_timeout_ms = 10
                refresh_seconds = 0
                stale_grace_seconds = -1
                sse_enabled = false
                sse_reconnect_min_ms = 3000
                sse_reconnect_max_ms = 500

                [display]
                enabled = false

                [chat]
                enabled = false
                format = "{name}: {message}"
                """, StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertEquals(VALID_TOKEN, cfg.token());
        assertEquals(5, cfg.refreshSeconds());
        assertEquals(0, cfg.staleGraceSeconds());
        assertEquals(250, cfg.connectTimeoutMs());
        assertEquals(500, cfg.requestTimeoutMs());
        assertFalse(cfg.sseEnabled());
        assertEquals(3000L, cfg.sseReconnectMinMs());
        assertEquals(3000L, cfg.sseReconnectMaxMs());
        assertFalse(cfg.displayEnabled());
        assertFalse(cfg.chatEnabled());
        assertEquals("{name}: {message}", cfg.chatFormat());
        assertFalse(cfg.isRemotePlainHttp());
    }
}
