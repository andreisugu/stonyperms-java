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
 * Verifies legacy filename migration ({@code stonyperms-bridge.json} -> {@code stonyperms.json} ->
 * canonical {@code stonyperms.toml}) so older installs upgrade cleanly without losing settings.
 */
class FabricConfigMigrationTest {

    @TempDir
    Path configDir;

    private Path toml() {
        return configDir.resolve(FabricConfig.FILE_NAME);
    }

    private Path legacyJson() {
        return configDir.resolve(FabricConfig.LEGACY_JSON_FILE_NAME);
    }

    private Path legacyBridge() {
        return configDir.resolve(FabricConfig.LEGACY_FILE_NAME);
    }

    @Test
    void fileNamesReflectCanonicalTomlAndLegacyJsonNames() {
        assertEquals("stonyperms.toml", FabricConfig.FILE_NAME);
        assertEquals("stonyperms.json", FabricConfig.LEGACY_JSON_FILE_NAME);
        assertEquals("stonyperms-bridge.json", FabricConfig.LEGACY_FILE_NAME);
    }

    @Test
    void legacyBridgeJsonOnlyIsMovedToJsonBeforeTomlUpgrade() throws IOException {
        Files.writeString(legacyBridge(), "{\"mode\": \"standalone\"}\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.MIGRATED, result.outcome());
        assertFalse(Files.exists(legacyBridge()));
        assertEquals("{\"mode\": \"standalone\"}\n", Files.readString(legacyJson()));
        assertTrue(result.message().contains(legacyBridge().toString()));
        assertTrue(result.message().contains(legacyJson().toString()));
    }

    @Test
    void existingTomlSkipsLegacyMove() throws IOException {
        Files.writeString(toml(), "mode = \"standalone\"\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY, result.outcome());
        assertFalse(Files.exists(legacyBridge()));
    }

    @Test
    void bothLegacyJsonFilesWarnAndTouchNeither() throws IOException {
        Files.writeString(legacyBridge(), "{\"mode\": \"standalone\"}\n");
        Files.writeString(legacyJson(), "{\"mode\": \"bridge\"}\n");

        LegacyPathMigration.Result result = FabricConfig.migrateLegacyFile(configDir);

        assertEquals(LegacyPathMigration.Outcome.BOTH_PRESENT, result.outcome());
        assertEquals("{\"mode\": \"standalone\"}\n", Files.readString(legacyBridge()));
        assertEquals("{\"mode\": \"bridge\"}\n", Files.readString(legacyJson()));
        assertTrue(result.message().startsWith("Both"));
    }

    @Test
    void loadMigratesLegacyBridgeJsonAllTheWayToCanonicalToml() throws Exception {
        Files.writeString(legacyBridge(), """
                {
                  "configVersion": 2,
                  "mode": "bridge",
                  "api": {"url": "http://10.1.2.3:9999", "token": "inline-token-0123456789"}
                }
                """);

        FabricConfig config = FabricConfig.load(configDir, null);

        assertEquals("http://10.1.2.3:9999", config.apiUrl().toString(),
                "settings from the legacy file must survive migration to canonical TOML");
        assertFalse(Files.exists(legacyBridge()));
        assertFalse(Files.exists(legacyJson()));
        assertTrue(Files.exists(toml()));
    }
}
