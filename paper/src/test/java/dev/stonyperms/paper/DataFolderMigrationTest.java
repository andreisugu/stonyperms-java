package dev.stonyperms.paper;

import dev.stonyperms.core.LegacyPathMigration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The data folder name comes from plugin.yml, so renaming the plugin orphans
 * {@code plugins/StonyPermsBridge}. Every one of the four states is exercised
 * here rather than only the happy path.
 */
class DataFolderMigrationTest {

    @TempDir
    Path pluginsDir;

    private Path current() {
        return pluginsDir.resolve("StonyPerms");
    }

    private Path legacy() {
        return pluginsDir.resolve(StonyPermsPlugin.LEGACY_DATA_FOLDER);
    }

    private final RecordingHandler records = new RecordingHandler();
    private final Logger logger = quietLogger(records);

    @Test
    void legacyOnlyIsMovedAndLoggedWithItsOldPath() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"standalone\"\n");

        LegacyPathMigration.Result result = StonyPermsPlugin.migrateLegacyDataFolder(current(), logger);

        assertEquals(LegacyPathMigration.Outcome.MIGRATED, result.outcome());
        assertFalse(Files.exists(legacy()));
        assertEquals("mode: \"standalone\"\n", Files.readString(current().resolve("config.yml")));
        assertEquals(1, records.info.size());
        assertTrue(records.info.get(0).contains(legacy().toString()));
        assertTrue(records.info.get(0).contains(current().toString()));
        assertTrue(records.warnings.isEmpty());
    }

    @Test
    void legacyFolderConstantMatchesTheOldPluginName() {
        assertEquals("StonyPermsBridge", StonyPermsPlugin.LEGACY_DATA_FOLDER);
    }

    @Test
    void newFolderOnlyIsLeftAloneAndSilent() throws IOException {
        Files.createDirectories(current());
        Files.writeString(current().resolve("config.yml"), "mode: \"bridge\"\n");

        LegacyPathMigration.Result result = StonyPermsPlugin.migrateLegacyDataFolder(current(), logger);

        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY, result.outcome());
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
        assertTrue(records.info.isEmpty());
        assertTrue(records.warnings.isEmpty());
    }

    @Test
    void bothPresentWarnsAndTouchesNeither() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"standalone\"\n");
        Files.createDirectories(current());
        Files.writeString(current().resolve("config.yml"), "mode: \"bridge\"\n");

        LegacyPathMigration.Result result = StonyPermsPlugin.migrateLegacyDataFolder(current(), logger);

        assertEquals(LegacyPathMigration.Outcome.BOTH_PRESENT, result.outcome());
        assertEquals("mode: \"standalone\"\n", Files.readString(legacy().resolve("config.yml")));
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
        assertEquals(1, records.warnings.size());
        assertTrue(records.warnings.get(0).contains(legacy().toString()));
        assertTrue(records.info.isEmpty());
    }

    @Test
    void neitherPresentIsSilent() {
        LegacyPathMigration.Result result = StonyPermsPlugin.migrateLegacyDataFolder(current(), logger);

        assertEquals(LegacyPathMigration.Outcome.NEITHER, result.outcome());
        assertFalse(Files.exists(legacy()));
        assertFalse(Files.exists(current()));
        assertTrue(records.info.isEmpty());
        assertTrue(records.warnings.isEmpty());
    }

    @Test
    void secondRunAfterMigrationIsANoOp() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"bridge\"\n");

        assertEquals(LegacyPathMigration.Outcome.MIGRATED,
                StonyPermsPlugin.migrateLegacyDataFolder(current(), logger).outcome());
        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY,
                StonyPermsPlugin.migrateLegacyDataFolder(current(), logger).outcome());
        assertEquals(1, records.info.size(), "only the first run may log a move");
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
    }

    private static Logger quietLogger(Handler handler) {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        return logger;
    }

    private static final class RecordingHandler extends Handler {

        private final List<String> info = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();

        @Override
        public void publish(LogRecord record) {
            (record.getLevel().intValue() >= Level.WARNING.intValue() ? warnings : info)
                    .add(record.getMessage());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
