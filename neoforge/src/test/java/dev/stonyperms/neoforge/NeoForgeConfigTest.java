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
    void createsDefaultConfigInStandaloneModeWithWritesEnabled(@TempDir Path dir) throws Exception {
        assertTrue(NeoForgeConfig.peekIsStandalone(dir));

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);

        assertTrue(cfg.isStandalone());
        assertTrue(cfg.writeEnabled());
        assertFalse(cfg.sseEnabled());
        assertTrue(cfg.failClosed());
        assertTrue(cfg.applyToOps());
        assertTrue(cfg.displayEnabled());
        assertTrue(cfg.chatEnabled());
        assertEquals("neoforge", cfg.effectiveDefaultActor());
        assertFalse(cfg.isRemotePlainHttp());
        assertTrue(Files.isRegularFile(dir.resolve(NeoForgeConfig.FILE_NAME)));
    }

    @Test
    void loadsBridgeConfigFromEnvToken(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge"
                }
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
    void loadsStandaloneSqliteConfig(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "standalone",
                  "serverName": "modded",
                  "standalone": {
                    "storageType": "sqlite",
                    "storageDir": "sp-data"
                  }
                }
                """, StandardCharsets.UTF_8);

        assertTrue(NeoForgeConfig.peekIsStandalone(dir));
        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isStandalone());
        assertTrue(cfg.writeEnabled());
        assertFalse(cfg.sseEnabled());
        assertNotNull(cfg.standalone());
        assertEquals("sqlite", cfg.standalone().storageType());
        assertEquals(dir.resolve("sp-data"), cfg.standalone().storageDir());
        assertEquals("neoforge:modded", cfg.effectiveDefaultActor());
    }

    @Test
    void rejectsBridgeWithoutToken(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "bridge"}
                """, StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));
    }

    @Test
    void rejectsWriteEnabledWithoutWriteToken(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": { "url": "http://127.0.0.1:8737", "token": "%s" },
                  "write": { "enabled": true }
                }
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));
        NeoForgeConfig ok = NeoForgeConfig.load(dir, null, WRITE_TOKEN);
        assertTrue(ok.writeEnabled());
        assertEquals(WRITE_TOKEN, ok.writeToken());
    }

    @Test
    void migratesVersionZeroConfigToV2(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "mode": "standalone",
                  "serverName": "forge1"
                }
                """, StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isStandalone());
        assertTrue(cfg.writeEnabled());
        String saved = Files.readString(dir.resolve(NeoForgeConfig.FILE_NAME), StandardCharsets.UTF_8);
        assertTrue(saved.contains("\"configVersion\": 2"));
    }

    @Test
    void migratesLegacyV0ConfigWithoutModeAsBridge(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "api": { "url": "http://127.0.0.1:8737", "token": "%s" },
                  "serverName": "legacy-forge"
                }
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertFalse(cfg.isStandalone());
        assertFalse(cfg.writeEnabled());
        String saved = Files.readString(dir.resolve(NeoForgeConfig.FILE_NAME), StandardCharsets.UTF_8);
        assertTrue(saved.contains("\"mode\": \"bridge\""));
    }

    @Test
    void detectsRemotePlainHttp(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": { "url": "http://10.0.0.5:8737", "token": "%s" }
                }
                """.formatted(VALID_TOKEN), StandardCharsets.UTF_8);

        NeoForgeConfig cfg = NeoForgeConfig.load(dir, null, null);
        assertTrue(cfg.isRemotePlainHttp());
    }

    @Test
    void rejectsMalformedJsonOverlappingTokensAndInvalidStandaloneOptions(@TempDir Path dir) throws Exception {
        for (String badJson : new String[]{"", "{broken", "[]", "null"}) {
            Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), badJson, StandardCharsets.UTF_8);
            assertFalse(NeoForgeConfig.peekIsStandalone(dir));
            assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, VALID_TOKEN, null));
        }

        // Non-object section
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "{\"configVersion\": 2, \"api\": \"http://127.0.0.1:8737\"}", StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, VALID_TOKEN, null));

        // Overlapping read & write tokens
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": { "url": "http://127.0.0.1:8737", "token": "%s", "writeToken": "%s" },
                  "write": { "enabled": true }
                }
                """.formatted(VALID_TOKEN, VALID_TOKEN), StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        // Typo in primaryGroupCalculation, bad webBaseUrl, out-of-range DB port, bad API port
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "{\"configVersion\": 2, \"mode\": \"standalone\", \"standalone\": {\"primaryGroupCalculation\": \"parents_by_weight\"}}",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "{\"configVersion\": 2, \"mode\": \"standalone\", \"standalone\": {\"webBaseUrl\": \"javascript:alert(1)\"}}",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "{\"configVersion\": 2, \"mode\": \"standalone\", \"standalone\": {\"database\": {\"port\": 99999}}}",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));

        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME),
                "{\"configVersion\": 2, \"api\": {\"url\": \"http://127.0.0.1:99999\", \"token\": \"" + VALID_TOKEN + "\"}}",
                StandardCharsets.UTF_8);
        assertThrows(NeoForgeConfig.ConfigException.class, () -> NeoForgeConfig.load(dir, null, null));
    }

    @Test
    void supportsCommentedRotationTokenFileAndClampsOptions(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("token"), "# comment\n\n" + VALID_TOKEN + "\nsecond-token-0123456789abcdef\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(NeoForgeConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": { "url": "https://hub.example.com", "tokenFile": "token", "connectTimeoutMs": 10, "requestTimeoutMs": 10 },
                  "refreshSeconds": 0,
                  "staleGraceSeconds": -1,
                  "sse": { "enabled": false, "reconnectMinMs": 3000, "reconnectMaxMs": 500 },
                  "display": { "enabled": false },
                  "chat": { "enabled": false, "format": "{name}: {message}" }
                }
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
