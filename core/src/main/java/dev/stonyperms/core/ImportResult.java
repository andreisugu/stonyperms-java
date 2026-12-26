package dev.stonyperms.core;

/** Result of importing a StonyPerms or LuckPerms export bundle into standalone storage. */
public record ImportResult(
        String filename,
        String format,
        int groups,
        int tracks,
        int users,
        boolean replaced,
        long revision) {
}
