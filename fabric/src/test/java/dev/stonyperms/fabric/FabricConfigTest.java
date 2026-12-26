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
    void createsDefaultConfigInStandaloneModeWithWritesEnabled() throws Exception {
        assertTrue(FabricConfig.peekIsStandalone(configDir));

        FabricConfig config = FabricConfig.load(configDir, null);

        assertTrue(Files.exists(configDir.resolve(FabricConfig.FILE_NAME)));
        assertTrue(config.isStandalone());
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
    void readsBridgeConfigAndTokenFile() throws Exception {
        Files.writeString(configDir.resolve("token"), "file-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": {"url": "http://127.0.0.1:8737", "tokenFile": "token"}
                }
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
    void backwardCompatibleV01JsonDefaultsSafely() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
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

        FabricConfig config = FabricConfig.load(configDir, "env-token-0123456789");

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
                {
                  "api": {"url": "http://127.0.0.1:8737", "token": "inline-token-0123456789"},
                  "write": {"enabled": true}
                }
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve("write-token"), "file-write-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {
                  "api": {
                    "url": "http://127.0.0.1:8737",
                    "token": "inline-token-0123456789",
                    "writeTokenFile": "write-token"
                  },
                  "serverName": "clankers",
                  "applyToOps": false,
                  "write": {"enabled": true, "defaultActor": ""},
                  "sse": {"enabled": false, "reconnectMinMs": 500, "reconnectMaxMs": 5000}
                }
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
    void rejectsUrlWithoutHost() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"api": {"url": "http:/api", "token": "inline-token-0123456789"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null));
    }

    @Test
    void missingTokenIsRejectedInBridgeMode() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "bridge"}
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
                {
                  "mode": "standalone",
                  "standalone": {
                    "storageDir": "local-sp-data",
                    "primaryGroupCalculation": "all-parents-by-weight",
                    "stack": {
                      "prefixEnabled": true,
                      "prefixMidSpacer": "|"
                    }
                  }
                }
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
    void rejectsInvalidMode() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"mode": "bogus"}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null));
    }

    @Test
    void parsesStandaloneDatabaseConfigAndValidates() throws Exception {
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {
                  "mode": "standalone",
                  "standalone": {
                    "storageType": "mariadb",
                    "database": {
                      "host": "db.internal",
                      "port": 3307,
                      "database": "fabric_perms",
                      "username": "sp",
                      "tablePrefix": "sp_fab_",
                      "sslMode": "trust"
                    }
                  }
                }
                """);
        FabricConfig cfg = FabricConfig.load(configDir, null, null);
        assertEquals("mariadb", cfg.standalone().storageType());
        assertEquals("db.internal", cfg.standalone().database().host());
        assertEquals(3307, cfg.standalone().database().port());
        assertEquals("sp_fab_", cfg.standalone().database().tablePrefix());

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"mode": "standalone", "standalone": {"storageType": "sqlite", "database": {"tablePrefix": "bad-prefix!"}}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));
    }

    @Test
    void rejectsMalformedJsonWrongTypesAndSecurityScrewups() throws Exception {
        // Broken JSON, empty file, non-object roots
        for (String badJson : new String[]{"", "   ", "{broken", "[]", "\"hello\"", "42", "null"}) {
            Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), badJson);
            assertFalse(FabricConfig.peekIsStandalone(configDir));
            assertThrows(FabricConfig.ConfigException.class,
                    () -> FabricConfig.load(configDir, "env-token-0123456789abcdef", null),
                    "Expected failure for JSON: " + badJson);
        }

        // Non-object sections (common admin mistake: "api": "http://..." instead of object)
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "bridge", "api": "http://127.0.0.1:8737"}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, "env-token-0123456789abcdef", null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "standalone", "standalone": []}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Wrong primitive types
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "bridge", "refreshSeconds": "thirty", "api": {"url": "http://127.0.0.1:8737", "token": "inline-token-0123456789abcdef"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Overlapping read & write tokens
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": {
                    "url": "http://127.0.0.1:8737",
                    "token": "same-token-0123456789abcdef",
                    "writeToken": "same-token-0123456789abcdef"
                  },
                  "write": {"enabled": true}
                }
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Whitespace/CRLF in inline token & out-of-range URL port
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "api": {"url": "http://127.0.0.1:8737", "token": "bad-token-012345\\r\\nInject"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "api": {"url": "http://127.0.0.1:99999", "token": "inline-token-0123456789abcdef"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        // Typo in primaryGroupCalculation, bad webBaseUrl, out-of-range DB port
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "standalone", "standalone": {"primaryGroupCalculation": "parents_by_weight"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "standalone", "standalone": {"webBaseUrl": "javascript:alert(1)"}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));

        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {"configVersion": 2, "mode": "standalone", "standalone": {"database": {"port": 70000}}}
                """);
        assertThrows(FabricConfig.ConfigException.class,
                () -> FabricConfig.load(configDir, null, null));
    }

    @Test
    void supportsRotationTokenFilesAndClampsAllRuntimeOptions() throws Exception {
        Files.writeString(configDir.resolve("token"),
                "# rotation file\n\nfirst-read-token-0123456789\nsecond-read-token-0123456789\n");
        Files.writeString(configDir.resolve(FabricConfig.FILE_NAME), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": {
                    "url": "https://perms.example.com:8737",
                    "tokenFile": "token",
                    "connectTimeoutMs": 50,
                    "requestTimeoutMs": 100
                  },
                  "refreshSeconds": 0,
                  "staleGraceSeconds": -10,
                  "sse": {"enabled": true, "reconnectMinMs": 4000, "reconnectMaxMs": 1000},
                  "display": {"enabled": false},
                  "chat": {"enabled": false, "format": "[{name}] {message}"}
                }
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
