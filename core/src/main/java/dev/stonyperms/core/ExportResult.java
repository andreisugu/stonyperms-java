package dev.stonyperms.core;

/** Result of exporting permissions data to a portable JSON or gzipped JSON bundle. */
public record ExportResult(
        String filename,
        int groups,
        int tracks,
        int users) {
}
