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
    void loadsBridgeConfigFromEnvToken(@TempDir Path dir) throws Exception {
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
        assertTrue(Files.isRegularFile(dir.resolve(NeoForgeConfig.FILE_NAME)));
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
    void rejectsBridgeWithoutToken(@TempDir Path dir) {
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
}
