package dev.stonyperms.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Carries a renamed data location forward, so installs created while the
 * project was still called StonyPermsBridge keep their configuration instead of
 * silently starting over with defaults.
 *
 * <p>Idempotent: once the move has happened, or on a fresh install, running it
 * again does nothing. When both the legacy and the current location exist both
 * are left untouched, because merging two configurations automatically is never
 * safe.
 */
public final class LegacyPathMigration {

    /** What {@link #move} did, so callers can log or assert on it. */
    public enum Outcome {
        /** Neither location exists. */
        NEITHER,
        /** Only the current location exists: a fresh install, or already migrated. */
        CURRENT_ONLY,
        /** Only the legacy location existed; it was moved into place. */
        MIGRATED,
        /** Both locations exist; nothing was touched. */
        BOTH_PRESENT,
        /** The move failed; nothing was touched. */
        FAILED
    }

    /**
     * @param outcome what happened
     * @param message human-readable explanation naming both paths, empty when there is nothing to report
     */
    public record Result(Outcome outcome, String message) {

        public boolean migrated() {
            return outcome == Outcome.MIGRATED;
        }
    }

    private LegacyPathMigration() {
    }

    /**
     * Moves {@code legacy} to {@code current} when only the legacy path exists.
     *
     * @param legacy  location used before the rename
     * @param current location in use now
     * @param subject short description used in the returned message, for example {@code "data folder"}
     */
    public static Result move(Path legacy, Path current, String subject) {
        if (legacy == null || current == null) {
            return new Result(Outcome.NEITHER, "");
        }
        if (!Files.exists(legacy)) {
            return new Result(
                    Files.exists(current) ? Outcome.CURRENT_ONLY : Outcome.NEITHER, "");
        }
        if (Files.exists(current)) {
            return new Result(Outcome.BOTH_PRESENT,
                    "Both " + legacy + " and " + current + " exist. Leaving both untouched so no "
                            + "configuration is merged automatically; copy anything you still need from "
                            + legacy + " into " + current + " by hand, then delete " + legacy + ".");
        }
        try {
            Files.move(legacy, current);
        } catch (IOException error) {
            return new Result(Outcome.FAILED,
                    "Could not move " + subject + " from " + legacy + " to " + current + ": "
                            + error.getMessage());
        }
        return new Result(Outcome.MIGRATED,
                "Moved " + subject + " from " + legacy + " (pre-rename location) to " + current + ".");
    }
}
