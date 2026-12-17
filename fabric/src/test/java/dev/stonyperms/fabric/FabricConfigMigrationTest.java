package dev.stonyperms.fabric;

import dev.stonyperms.core.LegacyPathMigration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Fabric mod id changed with the rename, so the config file name changed
 * with it. All four states are exercised, because a config left behind under the
 * old name silently starts the server on defaults.
 */
class FabricConfigMigrationTest {

    @TempDir
    Path configDir;

    private Path current() {
        return configDir.resolve(FabricConfig.FILE_NAME);
    }

    private Path legacy() {
        return configDir.resolve(FabricConfig.LEGACY_FILE_NAME);
    }

    @Test
    void legacyFileNameIsTheOldModId() {
        assertEquals("stonyperms.json", FabricConfig.FILE_NAME);
        assertEquals("stonyperms-bridge.json", FabricConfig.LEGACY_FILE_NAME);
    }

    @Test
    void legacyOnlyIsMovedToTheNewName() throws IOException {
        Files.writeString(legacy(), "{\"mode\": \"standalone\"}\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.MIGRATED, result.outcome());
        assertFalse(Files.exists(legacy()));
        assertEquals("{\"mode\": \"standalone\"}\n", Files.readString(current()));
        assertTrue(result.message().contains(legacy().toString()));
        assertTrue(result.message().contains(current().toString()));
    }

    @Test
    void newFileOnlyIsLeftAlone() throws IOException {
        Files.writeString(current(), "{\"mode\": \"bridge\"}\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY, result.outcome());
        assertEquals("{\"mode\": \"bridge\"}\n", Files.readString(current()));
        assertFalse(Files.exists(legacy()));
    }

    @Test
    void bothPresentWarnsAndTouchesNeither() throws IOException {
        Files.writeString(legacy(), "{\"mode\": \"standalone\"}\n");
        Files.writeString(current(), "{\"mode\": \"bridge\"}\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.BOTH_PRESENT, result.outcome());
        assertEquals("{\"mode\": \"standalone\"}\n", Files.readString(legacy()));
        assertEquals("{\"mode\": \"bridge\"}\n", Files.readString(current()));
        assertTrue(result.message().startsWith("Both"));
    }

    @Test
    void neitherPresentDoesNothing() {
        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.NEITHER, result.outcome());
        assertFalse(Files.exists(legacy()));
        assertFalse(Files.exists(current()));
    }

    @Test
    void secondRunAfterMigrationIsANoOp() throws IOException {
        Files.writeString(legacy(), "{\"mode\": \"bridge\"}\n");

        assertEquals(LegacyPathMigration.Outcome.MIGRATED,
                FabricConfig.migrateLegacyFile(configDir).outcome());
        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY,
                FabricConfig.migrateLegacyFile(configDir).outcome());
        assertEquals("{\"mode\": \"bridge\"}\n", Files.readString(current()));
    }

    @Test
    void loadKeepsSettingsThatWereStoredUnderTheOldName() throws Exception {
        Files.writeString(legacy(), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": {"url": "http://10.1.2.3:9999", "token": "inline-token-0123456789"}
                }
                """);

        FabricConfig config = FabricConfig.load(configDir, null);

        assertEquals("http://10.1.2.3:9999", config.apiUrl().toString(),
                "settings from the legacy file must survive the rename");
        assertFalse(Files.exists(legacy()));
        assertTrue(Files.exists(current()));
    }
}
