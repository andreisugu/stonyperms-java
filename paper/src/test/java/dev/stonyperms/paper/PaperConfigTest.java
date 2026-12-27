package dev.stonyperms.paper;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperConfigTest {

    @TempDir
    Path dataFolder;

    @Test
    void bundledDefaultConfigBootsStandaloneWithWritesEnabledAndCleanBridgeSwitch() throws Exception {
        YamlConfiguration bundled;
        try (var in = PaperConfigTest.class.getClassLoader().getResourceAsStream("config.yml");
             var reader = new java.io.InputStreamReader(java.util.Objects.requireNonNull(in), java.nio.charset.StandardCharsets.UTF_8)) {
            bundled = YamlConfiguration.loadConfiguration(reader);
        }

        PaperConfig standalone = PaperConfig.from(bundled, dataFolder, null, null);
        assertTrue(standalone.isStandalone());
        assertTrue(standalone.writeEnabled());
        assertFalse(standalone.sseEnabled());
        assertEquals("https://paste.stonyperms.192015145.xyz", standalone.standalone().webPasteUrl());

        // Switching only mode to "bridge" + providing a read token must stay fail-closed on writes.
        bundled.set("mode", "bridge");
        bundled.set("bridge.token-file", "");
        bundled.set("api.token", "inline-token-0123456789");
        PaperConfig bridge = PaperConfig.from(bundled, dataFolder, null, null);
        assertFalse(bridge.isStandalone());
        assertFalse(bridge.writeEnabled());
        assertTrue(bridge.sseEnabled());
    }

    @Test
    void readsDefaultsAndInlineToken() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "bridge");
        config.set("api.token", "inline-token-0123456789");

        PaperConfig parsed = PaperConfig.from(config, dataFolder, null);

        assertEquals("http://127.0.0.1:8737", parsed.apiUrl().toString());
        assertEquals(30, parsed.refreshSeconds());
        assertEquals(300, parsed.staleGraceSeconds());
        assertTrue(parsed.failClosed());
        assertTrue(parsed.useStaleOnError());
        assertTrue(parsed.applyToOps());
        assertFalse(parsed.writeEnabled());
        assertTrue(parsed.sseEnabled());
        assertEquals(1000L, parsed.sseReconnectMinMs());
        assertEquals(30_000L, parsed.sseReconnectMaxMs());
        assertTrue(parsed.integrationsPlaceholderApi());
        assertTrue(parsed.integrationsVault());
        assertTrue(parsed.chatEnabled());
        assertEquals("{prefix}{name}{suffix}&r&7: &f{message}", parsed.chatFormat());
        assertTrue(parsed.tablistEnabled());
        assertFalse(parsed.isRemotePlainHttp());
    }

    @Test
    void envTokenWinsAndRemoteHttpIsFlagged() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "bridge");
        config.set("api.url", "http://perms.internal:8737");
        config.set("api.token", "inline-token-0123456789");

        PaperConfig parsed = PaperConfig.from(config, dataFolder, "env-token-0123456789");

        assertEquals("env-token-0123456789", parsed.token());
        assertTrue(parsed.isRemotePlainHttp());
    }

    @Test
    void readsTokenFileRelativeToDataFolder() throws Exception {
        Files.writeString(dataFolder.resolve("token"), "file-token-0123456789\n");
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "bridge");
        config.set("api.token-file", "token");

        PaperConfig parsed = PaperConfig.from(config, dataFolder, null);

        assertEquals("file-token-0123456789", parsed.token());
    }

    @Test
    void rejectsUrlWithoutHost() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "bridge");
        config.set("api.url", "http:/api");
        config.set("api.token", "inline-token-0123456789");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(config, dataFolder, null));
    }

    @Test
    void rejectsMissingShortAndInvalidConfig() {
        YamlConfiguration missing = new YamlConfiguration();
        missing.set("mode", "bridge");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(missing, dataFolder, null));

        YamlConfiguration shortToken = new YamlConfiguration();
        shortToken.set("mode", "bridge");
        shortToken.set("api.token", "short");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(shortToken, dataFolder, null));

        YamlConfiguration badScheme = new YamlConfiguration();
        badScheme.set("mode", "bridge");
        badScheme.set("api.url", "ftp://example.invalid");
        badScheme.set("api.token", "inline-token-0123456789");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badScheme, dataFolder, null));
    }

    @Test
    void writeEnabledRequiresValidWriteTokenAndParsesSseAndIntegrations() throws Exception {
        YamlConfiguration missingWrite = new YamlConfiguration();
        missingWrite.set("mode", "bridge");
        missingWrite.set("api.token", "inline-token-0123456789");
        missingWrite.set("write.enabled", true);
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(missingWrite, dataFolder, null, null));

        YamlConfiguration shortWrite = new YamlConfiguration();
        shortWrite.set("mode", "bridge");
        shortWrite.set("api.token", "inline-token-0123456789");
        shortWrite.set("write.enabled", true);
        shortWrite.set("api.write-token", "too-short");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(shortWrite, dataFolder, null, null));

        Files.writeString(dataFolder.resolve("write-token"), "file-write-token-0123456789\n");
        YamlConfiguration validFileWrite = new YamlConfiguration();
        validFileWrite.set("mode", "bridge");
        validFileWrite.set("api.token", "inline-token-0123456789");
        validFileWrite.set("api.write-token-file", "write-token");
        validFileWrite.set("server-name", "lobby");
        validFileWrite.set("write.enabled", true);
        validFileWrite.set("sse.enabled", false);
        validFileWrite.set("sse.reconnect-min-ms", 500);
        validFileWrite.set("sse.reconnect-max-ms", 5000);
        validFileWrite.set("integrations.placeholderapi", false);
        validFileWrite.set("integrations.vault", false);

        PaperConfig parsed = PaperConfig.from(validFileWrite, dataFolder, null, null);
        assertTrue(parsed.writeEnabled());
        assertEquals("file-write-token-0123456789", parsed.writeToken());
        assertEquals("paper:lobby", parsed.effectiveDefaultActor());
        assertFalse(parsed.sseEnabled());
        assertEquals(500L, parsed.sseReconnectMinMs());
        assertEquals(5000L, parsed.sseReconnectMaxMs());
        assertFalse(parsed.integrationsPlaceholderApi());
        assertFalse(parsed.integrationsVault());

        PaperConfig envOverrides = PaperConfig.from(
                validFileWrite, dataFolder, null, "env-write-token-0123456789");
        assertEquals("env-write-token-0123456789", envOverrides.writeToken());
    }

    @Test
    void parsesStandaloneModeWithoutApiOrTokens() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "standalone");
        config.set("standalone.storage-dir", "local-data");
        config.set("standalone.primary-group-calculation", "parents-by-weight");
        config.set("standalone.stack.prefix.enabled", true);
        config.set("standalone.stack.prefix.mid-spacer", "|");

        PaperConfig parsed = PaperConfig.from(config, dataFolder, null, null);

        assertTrue(parsed.isStandalone());
        assertEquals(PaperConfig.Mode.STANDALONE, parsed.mode());
        assertNull(parsed.apiUrl());
        assertTrue(parsed.writeEnabled());
        assertFalse(parsed.sseEnabled());
        assertFalse(parsed.isRemotePlainHttp());
        assertEquals(dataFolder.resolve("local-data"), parsed.standalone().storageDir());
        assertEquals("parents-by-weight", parsed.standalone().primaryGroupCalculation());
        assertTrue(parsed.standalone().stackConfig().prefixEnabled());
        assertEquals("|", parsed.standalone().stackConfig().prefixMidSpacer());
    }

    @Test
    void rejectsInvalidMode() {
        YamlConfiguration invalid = new YamlConfiguration();
        invalid.set("mode", "invalid");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(invalid, dataFolder, null, null));
    }

    @Test
    void parsesStandaloneDatabaseSettingsAndRejectsInvalidDbConfig() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("mode", "standalone");
        config.set("standalone.storage-type", "postgres");
        config.set("standalone.database.host", "pg.local");
        config.set("standalone.database.port", 5432);
        config.set("standalone.database.database", "permsdb");
        config.set("standalone.database.username", "sp");
        config.set("standalone.database.table-prefix", "sp_paper_");
        config.set("standalone.database.ssl-mode", "require");

        PaperConfig parsed = PaperConfig.from(config, dataFolder, null, null);
        assertEquals("postgresql", parsed.standalone().storageType());
        assertEquals("pg.local", parsed.standalone().database().host());
        assertEquals(5432, parsed.standalone().database().port());
        assertEquals("sp_paper_", parsed.standalone().database().tablePrefix());

        YamlConfiguration badType = new YamlConfiguration();
        badType.set("mode", "standalone");
        badType.set("standalone.storage-type", "bad_engine");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badType, dataFolder, null, null));

        YamlConfiguration badPrefix = new YamlConfiguration();
        badPrefix.set("mode", "standalone");
        badPrefix.set("standalone.storage-type", "sqlite");
        badPrefix.set("standalone.database.table-prefix", "bad-prefix!");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badPrefix, dataFolder, null, null));
    }

    @Test
    void supportsMultilineCommentedRotationTokenFilesAndRejectsScrewups() throws Exception {
        // Multi-line token file with # comments and rotation token must take first active token cleanly
        Files.writeString(dataFolder.resolve("token"),
                "# Gate read tokens\n\nread-token-0123456789abcdef\nsecond-rotation-token-0123456789\n");
        Files.writeString(dataFolder.resolve("write.token"),
                "# Gate write token\nwrite-token-fedcba9876543210\n");
        YamlConfiguration rotation = new YamlConfiguration();
        rotation.set("mode", "bridge");
        rotation.set("api.token-file", "token");
        rotation.set("api.write-token-file", "write.token");
        rotation.set("write.enabled", true);
        PaperConfig parsed = PaperConfig.from(rotation, dataFolder, null, null);
        assertEquals("read-token-0123456789abcdef", parsed.token());
        assertEquals("write-token-fedcba9876543210", parsed.writeToken());

        // Comment-only token file must be rejected
        Files.writeString(dataFolder.resolve("comments-only.token"), "# nothing here\n   \n");
        YamlConfiguration commentOnly = new YamlConfiguration();
        commentOnly.set("mode", "bridge");
        commentOnly.set("api.token-file", "comments-only.token");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(commentOnly, dataFolder, null, null));

        // Missing token file & directory as token file
        YamlConfiguration missingFile = new YamlConfiguration();
        missingFile.set("mode", "bridge");
        missingFile.set("api.token-file", "does-not-exist.token");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(missingFile, dataFolder, null, null));
        Files.createDirectories(dataFolder.resolve("dir-as-token"));
        YamlConfiguration dirToken = new YamlConfiguration();
        dirToken.set("mode", "bridge");
        dirToken.set("api.token-file", "dir-as-token");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(dirToken, dataFolder, null, null));

        // Overlapping read & write tokens must be rejected
        YamlConfiguration overlap = new YamlConfiguration();
        overlap.set("mode", "bridge");
        overlap.set("api.token", "same-token-0123456789abcdef");
        overlap.set("write.enabled", true);
        overlap.set("api.write-token", "same-token-0123456789abcdef");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(overlap, dataFolder, null, null));

        // Whitespace/CRLF inside inline token must be rejected
        YamlConfiguration badTokenChars = new YamlConfiguration();
        badTokenChars.set("mode", "bridge");
        badTokenChars.set("api.token", "bad-token-012345\r\nX-Inject: yes");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badTokenChars, dataFolder, null, null));
    }

    @Test
    void validatesEveryStandaloneOptionClampsBoundsAndRejectsBadValues() throws Exception {
        // Bad primary-group-calculation typo (underscores)
        YamlConfiguration badCalc = new YamlConfiguration();
        badCalc.set("mode", "standalone");
        badCalc.set("standalone.primary-group-calculation", "parents_by_weight");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badCalc, dataFolder, null, null));

        // Bad web-base-url (javascript XSS / query / non-URL)
        for (String badUrl : new String[]{"javascript:alert(1)", "https://example.com?leak=1", "not-a-url"}) {
            YamlConfiguration badWeb = new YamlConfiguration();
            badWeb.set("mode", "standalone");
            badWeb.set("standalone.web-base-url", badUrl);
            assertThrows(PaperConfig.PaperConfigException.class,
                    () -> PaperConfig.from(badWeb, dataFolder, null, null));
        }

        // web-paste-url default, custom, disabled, and invalid
        YamlConfiguration pasteDefault = new YamlConfiguration();
        pasteDefault.set("mode", "standalone");
        assertEquals("https://paste.stonyperms.192015145.xyz",
                PaperConfig.from(pasteDefault, dataFolder, null, null).standalone().webPasteUrl());

        YamlConfiguration pasteCustom = new YamlConfiguration();
        pasteCustom.set("mode", "standalone");
        pasteCustom.set("standalone.web-paste-url", "https://paste.example.com/");
        assertEquals("https://paste.example.com",
                PaperConfig.from(pasteCustom, dataFolder, null, null).standalone().webPasteUrl());

        for (String off : new String[]{"", "disabled", "none", "off"}) {
            YamlConfiguration pasteOff = new YamlConfiguration();
            pasteOff.set("mode", "standalone");
            pasteOff.set("standalone.web-paste-url", off);
            assertEquals("", PaperConfig.from(pasteOff, dataFolder, null, null).standalone().webPasteUrl());
        }

        // Blank/null YAML web-paste-url: is dropped by Bukkit's YamlConfiguration on load, so verify via config.yml on disk
        Path blankDir = dataFolder.resolve("blank-paste");
        Files.createDirectories(blankDir);
        Path blankFile = blankDir.resolve("config.yml");
        Files.writeString(blankFile, "mode: standalone\nstandalone:\n  web-paste-url:\n");
        YamlConfiguration blankKey = YamlConfiguration.loadConfiguration(blankFile.toFile());
        assertEquals("", PaperConfig.from(blankKey, blankDir, null, null).standalone().webPasteUrl());

        // Also verify explicit null with bundled defaults attached (matching Paper runtime reloadConfig())
        Files.writeString(blankFile, "mode: standalone\nstandalone:\n  web-paste-url: null\n");
        YamlConfiguration explicitNullKey = YamlConfiguration.loadConfiguration(blankFile.toFile());
        try (var in = PaperConfigTest.class.getClassLoader().getResourceAsStream("config.yml");
             var reader = new java.io.InputStreamReader(java.util.Objects.requireNonNull(in), java.nio.charset.StandardCharsets.UTF_8)) {
            explicitNullKey.setDefaults(YamlConfiguration.loadConfiguration(reader));
        }
        assertEquals("", PaperConfig.from(explicitNullKey, blankDir, null, null).standalone().webPasteUrl());

        // Omitting web-paste-url in config.yml still falls back to the default public relay
        Path omittedDir = dataFolder.resolve("omitted-paste");
        Files.createDirectories(omittedDir);
        Path omittedFile = omittedDir.resolve("config.yml");
        Files.writeString(omittedFile, "mode: standalone\nstandalone:\n  default-group: default\n");
        YamlConfiguration omittedKey = YamlConfiguration.loadConfiguration(omittedFile.toFile());
        assertEquals("https://paste.stonyperms.192015145.xyz",
                PaperConfig.from(omittedKey, omittedDir, null, null).standalone().webPasteUrl());

        YamlConfiguration badPaste = new YamlConfiguration();
        badPaste.set("mode", "standalone");
        badPaste.set("standalone.web-paste-url", "http://paste.example.com");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badPaste, dataFolder, null, null));

        YamlConfiguration controlPaste = new YamlConfiguration();
        controlPaste.set("mode", "standalone");
        controlPaste.set("standalone.web-paste-url", "\thttps://paste.example.com");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(controlPaste, dataFolder, null, null));

        // Database port out of range
        for (int badPort : new int[]{-1, 70000}) {
            YamlConfiguration badDbPort = new YamlConfiguration();
            badDbPort.set("mode", "standalone");
            badDbPort.set("standalone.database.port", badPort);
            assertThrows(PaperConfig.PaperConfigException.class,
                    () -> PaperConfig.from(badDbPort, dataFolder, null, null));
        }

        // API URL port out of range
        YamlConfiguration badApiPort = new YamlConfiguration();
        badApiPort.set("mode", "bridge");
        badApiPort.set("api.url", "http://127.0.0.1:99999");
        badApiPort.set("api.token", "inline-token-0123456789abcdef");
        assertThrows(PaperConfig.PaperConfigException.class,
                () -> PaperConfig.from(badApiPort, dataFolder, null, null));

        // Clamping & boolean toggles all respected
        YamlConfiguration toggles = new YamlConfiguration();
        toggles.set("mode", "bridge");
        toggles.set("api.url", "https://hub.example.com:8737");
        toggles.set("api.token", "inline-token-0123456789abcdef");
        toggles.set("refresh-seconds", -10);
        toggles.set("stale-grace-seconds", -5);
        toggles.set("sse.reconnect-min-ms", 5000);
        toggles.set("sse.reconnect-max-ms", 1000);
        toggles.set("fail-closed", false);
        toggles.set("use-stale-on-error", false);
        toggles.set("apply-to-ops", false);
        toggles.set("chat.enabled", false);
        toggles.set("chat.format", "<{name}> {message}");
        toggles.set("tablist.enabled", false);
        toggles.set("debug", true);
        toggles.set("write.default-actor", "custom-actor");
        PaperConfig parsed = PaperConfig.from(toggles, dataFolder, null, null);
        assertEquals(5, parsed.refreshSeconds());
        assertEquals(0, parsed.staleGraceSeconds());
        assertEquals(5000L, parsed.sseReconnectMinMs());
        assertEquals(5000L, parsed.sseReconnectMaxMs());
        assertFalse(parsed.failClosed());
        assertFalse(parsed.useStaleOnError());
        assertFalse(parsed.applyToOps());
        assertFalse(parsed.chatEnabled());
        assertEquals("<{name}> {message}", parsed.chatFormat());
        assertFalse(parsed.tablistEnabled());
        assertTrue(parsed.debug());
        assertEquals("custom-actor", parsed.effectiveDefaultActor());
        assertFalse(parsed.isRemotePlainHttp()); // https remote is NOT plain http
    }

    @Test
    void skipsWriteTokenFileWhenWriteDisabledAndChecksFullLoopbackRanges() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("mode", "bridge");
        cfg.set("bridge.url", "http://[::1]:8737");
        cfg.set("bridge.token", "inline-token-0123456789abcdef");
        cfg.set("bridge.write-enabled", false);
        cfg.set("bridge.write-token-file", "does-not-exist.token");
        PaperConfig parsed = PaperConfig.from(cfg, dataFolder, null, null);
        assertFalse(parsed.isRemotePlainHttp());
        assertEquals("", parsed.writeToken());

        for (String loopback : new String[]{"http://127.0.0.1:8737", "http://127.0.0.2:8737", "http://127.255.255.254:8737", "http://[::1]:8737", "http://localhost:8737"}) {
            YamlConfiguration lc = new YamlConfiguration();
            lc.set("mode", "bridge");
            lc.set("bridge.url", loopback);
            lc.set("bridge.token", "inline-token-0123456789abcdef");
            assertFalse(PaperConfig.from(lc, dataFolder, null, null).isRemotePlainHttp(), loopback);
        }
        YamlConfiguration remote = new YamlConfiguration();
        remote.set("mode", "bridge");
        remote.set("bridge.url", "http://192.168.1.50:8737");
        remote.set("bridge.token", "inline-token-0123456789abcdef");
        assertTrue(PaperConfig.from(remote, dataFolder, null, null).isRemotePlainHttp());
    }
}
