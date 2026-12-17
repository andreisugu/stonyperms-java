package dev.stonyperms.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyPathMigrationTest {

    @TempDir
    Path root;

    private Path legacy() {
        return root.resolve("StonyPermsBridge");
    }

    private Path current() {
        return root.resolve("StonyPerms");
    }

    @Test
    void neitherPresentDoesNothing() {
        LegacyPathMigration.Result result = LegacyPathMigration.move(legacy(), current(), "data folder");

        assertEquals(LegacyPathMigration.Outcome.NEITHER, result.outcome());
        assertEquals("", result.message());
        assertFalse(Files.exists(legacy()));
        assertFalse(Files.exists(current()));
    }

    @Test
    void currentOnlyIsLeftAlone() throws IOException {
        Files.createDirectories(current());
        Files.writeString(current().resolve("config.yml"), "mode: \"bridge\"\n");

        LegacyPathMigration.Result result = LegacyPathMigration.move(legacy(), current(), "data folder");

        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY, result.outcome());
        assertFalse(result.migrated());
        assertEquals("", result.message());
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
        assertFalse(Files.exists(legacy()));
    }

    @Test
    void legacyOnlyIsMovedWithItsContents() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"standalone\"\n");
        Files.createDirectories(legacy().resolve("data"));
        Files.writeString(legacy().resolve("data/users.json"), "{}\n");

        LegacyPathMigration.Result result = LegacyPathMigration.move(legacy(), current(), "data folder");

        assertEquals(LegacyPathMigration.Outcome.MIGRATED, result.outcome());
        assertTrue(result.migrated());
        assertFalse(Files.exists(legacy()), "legacy folder must be gone after the move");
        assertEquals("mode: \"standalone\"\n", Files.readString(current().resolve("config.yml")));
        assertEquals("{}\n", Files.readString(current().resolve("data/users.json")));
        assertTrue(result.message().contains(legacy().toString()), "message must name where it came from");
        assertTrue(result.message().contains(current().toString()), "message must name where it went");
    }

    @Test
    void bothPresentWarnsAndTouchesNeither() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"standalone\"\n");
        Files.createDirectories(current());
        Files.writeString(current().resolve("config.yml"), "mode: \"bridge\"\n");

        LegacyPathMigration.Result result = LegacyPathMigration.move(legacy(), current(), "data folder");

        assertEquals(LegacyPathMigration.Outcome.BOTH_PRESENT, result.outcome());
        assertFalse(result.migrated());
        assertEquals("mode: \"standalone\"\n", Files.readString(legacy().resolve("config.yml")));
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
        assertTrue(result.message().contains("Both"));
    }

    @Test
    void repeatedRunsAreIdempotent() throws IOException {
        Files.createDirectories(legacy());
        Files.writeString(legacy().resolve("config.yml"), "mode: \"bridge\"\n");

        assertEquals(LegacyPathMigration.Outcome.MIGRATED,
                LegacyPathMigration.move(legacy(), current(), "data folder").outcome());
        assertEquals(LegacyPathMigration.Outcome.CURRENT_ONLY,
                LegacyPathMigration.move(legacy(), current(), "data folder").outcome());
        assertEquals("mode: \"bridge\"\n", Files.readString(current().resolve("config.yml")));
    }

    @Test
    void nullPathsAreTreatedAsAbsent() {
        assertEquals(LegacyPathMigration.Outcome.NEITHER,
                LegacyPathMigration.move(null, current(), "data folder").outcome());
    }
}
