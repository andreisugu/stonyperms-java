package dev.stonyperms.core.cmd;

import dev.stonyperms.api.StonyPermsAPI;
import dev.stonyperms.core.ApiException;
import dev.stonyperms.core.BulkConstraintRecord;
import dev.stonyperms.core.BulkUpdateSummaryRecord;
import dev.stonyperms.core.CheckResult;
import dev.stonyperms.core.ContextParser;
import dev.stonyperms.core.DurationParser;
import dev.stonyperms.core.EditorApplyResult;
import dev.stonyperms.core.EditorSessionResult;
import dev.stonyperms.core.ExportResult;
import dev.stonyperms.core.GroupMember;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.ImportResult;
import dev.stonyperms.core.LogEntry;
import dev.stonyperms.core.MetaEntry;
import dev.stonyperms.core.MutationResult;
import dev.stonyperms.core.Node;
import dev.stonyperms.core.ParentEntry;
import dev.stonyperms.core.ParentMode;
import dev.stonyperms.core.PriorityMeta;
import dev.stonyperms.core.SearchHitRecord;
import dev.stonyperms.core.SearchResultRecord;
import dev.stonyperms.core.TrackActionResult;
import dev.stonyperms.core.TrackRecord;
import dev.stonyperms.core.TreeSessionResult;
import dev.stonyperms.core.UserRecord;
import dev.stonyperms.core.VerboseSessionResult;
import dev.stonyperms.core.local.LocalPermissionEngine;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Shared execution and tab-completion engine for /stonyperms across Paper and Fabric.
 */
public final class CommandHandler {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final long BULK_CONFIRM_TTL_MS = 60_000L;
    private static final int MAX_PENDING_BULK_UPDATES = 256;
    private static final int INFO_PER_PAGE = 15;
    private static final Set<String> MODIFIERS = Set.of("accumulate", "replace", "deny");
    private static final Set<String> BULK_OPERATORS = Set.of("==", "!=", "~~", "!~");
    private static final List<String> META_COMMON_KEYS = List.of("prefix", "suffix", "display-name", "color");
    private static final List<String> PRIORITY_HINTS = List.of("10", "50", "100", "500");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StonyPermsAPI api;
    private final CommandPlatform platform;
    private final ConcurrentHashMap<String, PendingBulk> pendingBulkUpdates = new ConcurrentHashMap<>();

    public CommandHandler(StonyPermsAPI api, CommandPlatform platform) {
        this.api = Objects.requireNonNull(api, "api");
        this.platform = Objects.requireNonNull(platform, "platform");
    }

    public boolean execute(Object sender, String label, String[] rawArgs) {
        List<String> args = normalizeQuotedArgs(rawArgs);
        if (args.isEmpty()) {
            if (!hasAnyNode(sender, "stonyperms.use", "stonyperms.write")) {
                sendErr(sender, "You do not have permission to use /" + label + ".");
                return true;
            }
            sendHelp(sender, label, List.of());
            return true;
        }

        String root = args.getFirst().toLowerCase(Locale.ROOT);
        switch (root) {
            case "help", "?" -> {
                if (!requireNode(sender, "stonyperms.use", "stonyperms.write")) {
                    return true;
                }
                sendHelp(sender, label, args);
                return true;
            }
            case "status", "info" -> {
                if (!requireNode(sender, "stonyperms.info", "stonyperms.write")) return true;
                for (String line : platform.statusSummary().split("\n")) {
                    sendFmt(sender, line);
                }
                return true;
            }
            case "health" -> {
                if (!requireNode(sender, "stonyperms.info", "stonyperms.write")) return true;
                handleHealth(sender);
                return true;
            }
            case "refresh" -> {
                if (!requireNode(sender, "stonyperms.info", "stonyperms.write")) return true;
                handleRefresh(sender, args);
                return true;
            }
            case "check" -> {
                if (!requireNode(sender, "stonyperms.check", "stonyperms.write")) return true;
                handleCheck(sender, label, args);
                return true;
            }
            case "search" -> {
                if (!requireNode(sender, "stonyperms.search", "stonyperms.write")) return true;
                handleSearch(sender, label, args);
                return true;
            }
            case "reload" -> {
                handleReload(sender, label, args, false);
                return true;
            }
            case "reloadconfig" -> {
                handleReload(sender, label, args, true);
                return true;
            }
            case "sync", "networksync" -> {
                if (!requireNode(sender, "stonyperms.sync")) return true;
                handleSync(sender);
                return true;
            }
            case "bulkupdate" -> {
                if (!requireWriteNode(sender, "stonyperms.bulkupdate", "stonyperms.write")) return true;
                handleBulkUpdate(sender, label, args);
                return true;
            }
            case "creategroup" -> {
                if (!requireWriteNode(sender, "stonyperms.creategroup", "stonyperms.group", "stonyperms.write")) return true;
                handleCreateGroupShortcut(sender, label, args);
                return true;
            }
            case "deletegroup" -> {
                if (!requireWriteNode(sender, "stonyperms.deletegroup", "stonyperms.group", "stonyperms.write")) return true;
                handleDeleteGroupShortcut(sender, label, args);
                return true;
            }
            case "listgroups", "groups" -> {
                if (!requireNode(sender, "stonyperms.listgroups", "stonyperms.group", "stonyperms.write")) return true;
                handleListGroups(sender, label);
                return true;
            }
            case "createtrack" -> {
                if (!requireWriteNode(sender, "stonyperms.createtrack", "stonyperms.track", "stonyperms.write")) return true;
                handleCreateTrackShortcut(sender, label, args);
                return true;
            }
            case "deletetrack" -> {
                if (!requireWriteNode(sender, "stonyperms.deletetrack", "stonyperms.track", "stonyperms.write")) return true;
                handleDeleteTrackShortcut(sender, label, args);
                return true;
            }
            case "listtracks", "tracks" -> {
                if (!requireNode(sender, "stonyperms.listtracks", "stonyperms.track", "stonyperms.write")) return true;
                handleListTracks(sender, label);
                return true;
            }
            case "user", "u" -> {
                handleUser(sender, label, args);
                return true;
            }
            case "group", "g" -> {
                handleGroup(sender, label, args);
                return true;
            }
            case "track", "t" -> {
                handleTrack(sender, label, args);
                return true;
            }
            case "log", "logs", "history" -> {
                if (!requireNode(sender, "stonyperms.log")) return true;
                handleLog(sender, label, args);
                return true;
            }
            case "editor", "ed" -> {
                if (!requireWriteNode(sender, "stonyperms.editor", "stonyperms.write")) return true;
                handleEditor(sender, label, "all", "", args.size() >= 2 ? joinArgs(args, 1) : "");
                return true;
            }
            case "applyedits", "applyedit" -> {
                if (!requireWriteNode(sender, "stonyperms.applyedits", "stonyperms.write")) return true;
                handleApplyEdits(sender, label, args);
                return true;
            }
            case "tree" -> {
                if (!requireNode(sender, "stonyperms.tree", "stonyperms.write")) return true;
                handleTree(sender, label, args);
                return true;
            }
            case "verbose", "v" -> {
                if (!requireNode(sender, "stonyperms.verbose", "stonyperms.write")) return true;
                handleVerbose(sender, label, args);
                return true;
            }
            case "export" -> {
                if (!requireNode(sender, "stonyperms.export")) return true;
                handleExport(sender, label, args);
                return true;
            }
            case "import" -> {
                if (!requireWriteNode(sender, "stonyperms.import")) return true;
                handleImport(sender, label, args);
                return true;
            }
            default -> {
                if (!hasAnyNode(sender, "stonyperms.use", "stonyperms.write")) {
                    sendErr(sender, "You do not have permission to use /" + label + ".");
                } else {
                    sendHelp(sender, label, List.of());
                }
                return true;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Basic diagnostics & network operations
    // -------------------------------------------------------------------------

    private void handleHealth(Object sender) {
        api.fetchHealth().whenComplete((health, error) -> {
            if (error != null) {
                sendErr(sender, "Health failed: " + formatError(error));
                return;
            }
            String label = api.isStandalone() ? "Standalone health" : "Hub health";
            if (api.isStandalone()) {
                sendFmt(sender, CommandPlatform.PREFIX + "&a" + label + ": &f" + health.status()
                        + " &7| schema &f" + health.schemaVersion()
                        + " &7| revision &f" + health.revision()
                        + " &7| write &f" + health.writeEnabled() + "&r");
            } else {
                sendFmt(sender, CommandPlatform.PREFIX + "&a" + label + ": &f" + health.status()
                        + " &7| schema &f" + health.schemaVersion()
                        + " &7| revision &f" + health.revision()
                        + " &7| write &f" + health.writeEnabled()
                        + " &7| sse &f" + health.sseEnabled() + "&r");
            }
        });
    }

    private void handleRefresh(Object sender, List<String> args) {
        if (args.size() >= 2) {
            Optional<CommandPlatform.OnlinePlayerRef> player = platform.findOnlinePlayer(args.get(1));
            if (player.isEmpty()) {
                sendErr(sender, "Player not found: " + args.get(1));
                return;
            }
            platform.requestRefreshPlayer(player.get().uuid());
            sendOk(sender, "Refresh requested for &e" + player.get().name() + "&a");
        } else {
            platform.requestRefreshAll();
            sendOk(sender, "Refresh requested for all online players");
        }
    }

    private void handleCheck(Object sender, String label, List<String> args) {
        if (args.size() < 3) {
            sendErr(sender, "Usage: /" + label + " check <player> <permission>");
            return;
        }
        Optional<CommandPlatform.OnlinePlayerRef> targetOpt = platform.findOnlinePlayer(args.get(1));
        if (targetOpt.isEmpty()) {
            sendErr(sender, "Player not found: " + args.get(1));
            return;
        }
        CommandPlatform.OnlinePlayerRef target = targetOpt.get();
        String permission = args.get(2);
        Map<String, String> contexts = target.contexts().isEmpty() ? platform.defaultContexts() : target.contexts();
        api.checkAuthoritative(target.uuid(), permission, contexts).whenComplete((CheckResult result, Throwable error) -> {
            if (error != null) {
                sendErr(sender, "Check failed: " + formatError(error));
            } else {
                sendCheckLine(sender, permission, result.value(), result.source());
            }
        });
    }

    private void handleReload(Object sender, String label, List<String> args, boolean reloadConfig) {
        if (args.size() >= 2 && args.get(1).equalsIgnoreCase("remote")) {
            if (reloadConfig) {
                sendErr(sender, "Usage: /" + label + " reloadconfig (local configuration only)");
                return;
            }
            if (!requireNode(sender, "stonyperms.sync")) return;
            if (!api.isWriteEnabled()) {
                sendErr(sender, writeDisabledMessage());
                return;
            }
            String actor = platform.actorName(sender);
            api.triggerRemoteReload(actor, null).whenComplete((result, error) -> {
                if (error != null) {
                    sendErr(sender, "Remote reload failed: " + formatError(error));
                } else {
                    sendOk(sender, "Remote StonyPerms reload triggered &7(revision " + result.revision() + ")&r");
                }
            });
            return;
        }
        if (!requireNode(sender, "stonyperms.sync")) return;
        boolean reloaded = reloadConfig
                ? platform.reload()
                : platform.reloadData(platform.actorName(sender));
        if (reloaded) {
            if (reloadConfig) {
                platform.requestRefreshAll();
            }
            sendOk(sender, reloadConfig
                    ? "StonyPerms Java configuration and permission data reloaded"
                    : "StonyPerms Java permission data reloaded");
        } else {
            sendErr(sender, "Reload failed; see console");
        }
    }

    private void handleSync(Object sender) {
        String actor = platform.actorName(sender);
        api.triggerRemoteReload(actor, null).whenComplete((result, error) -> {
            if (error != null) {
                sendErr(sender, "Sync failed: " + formatError(error));
            } else {
                platform.requestRefreshAll();
                String msg = api.isStandalone()
                        ? "Reloaded StonyPerms standalone storage from disk &7(revision " + result.revision() + ")&r"
                        : "Synced StonyPerms proxy & local cache &7(revision " + result.revision() + ")&r";
                sendOk(sender, msg);
            }
        });
    }

    private void handleSearch(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " search <permission|group.<group>> [page]");
            return;
        }
        int requestedPage = 1;
        String query;
        if (args.size() >= 3) {
            int parsed = parsePositiveInt(args.getLast(), -1);
            if (parsed > 0) {
                requestedPage = parsed;
                query = joinArgs(args.subList(0, args.size() - 1), 1);
            } else {
                query = joinArgs(args, 1);
            }
        } else {
            query = args.get(1);
        }
        int pageNum = requestedPage;
        api.search(query).whenComplete((SearchResultRecord result, Throwable error) -> {
            if (error != null) {
                sendErr(sender, "Search failed: " + formatError(error));
                return;
            }
            List<SearchHitRecord> hits = new ArrayList<>(result.groupHits().size() + result.userHits().size());
            hits.addAll(result.groupHits());
            hits.addAll(result.userHits());
            int total = hits.size();
            int totalPages = Math.max(1, (total + INFO_PER_PAGE - 1) / INFO_PER_PAGE);
            int page = Math.min(pageNum, totalPages);
            sendFmt(sender, CommandPlatform.header("Search '" + result.query() + "' (Page " + page + "/" + totalPages + " - " + total + " hits)"));
            if (total == 0) {
                sendFmt(sender, "  &7(no matching permissions or parents found)&r");
                sendFmt(sender, CommandPlatform.separator());
                return;
            }
            int start = (page - 1) * INFO_PER_PAGE;
            int end = Math.min(total, start + INFO_PER_PAGE);
            long nowEpoch = Instant.now().getEpochSecond();
            for (int i = start; i < end; i++) {
                SearchHitRecord h = hits.get(i);
                String tag = "user".equalsIgnoreCase(h.targetType())
                        ? "&b[U]&r &e" + h.target() + "&r"
                        : "&6[G]&r &e" + h.target() + "&r";
                String sign = h.value() ? "&a+" : "&c-";
                String exp = formatExpirySuffix(h.expiry(), nowEpoch);
                String ctx = h.contexts().isEmpty() ? "" : " &8" + h.contexts() + "&r";
                sendFmt(sender, "  &6• " + tag + " &7-> " + sign + "&f" + h.nodeKey() + "&r"
                        + (exp.isEmpty() ? "" : "&e" + exp + "&r") + ctx);
            }
            sendFmt(sender, CommandPlatform.separator());
            sendPagination(sender, "/" + label + " search " + result.query(), page, totalPages);
        });
    }

    private void handleBulkUpdate(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendBulkUsage(sender, label);
            return;
        }
        String actor = platform.actorName(sender);
        if (args.get(1).equalsIgnoreCase("confirm")) {
            if (args.size() < 3) {
                sendErrorWithHint(sender, label, "Usage: /" + label + " bulkupdate confirm <code>",
                        "bulkupdate", BULK_EXAMPLES);
                return;
            }
            PendingBulk entry = takePendingBulk(args.get(2), actor);
            if (entry == null) {
                sendErr(sender, "Invalid or expired confirmation code (codes expire after 60s).");
                return;
            }
            api.bulkUpdate(entry.scope(), entry.action(), entry.field(), entry.value(), entry.constraints(), false, actor, null)
                    .whenComplete((summary, error) -> reportBulkSummary(sender, summary, error));
            return;
        }

        if (args.size() < 3) {
            sendBulkUsage(sender, label);
            return;
        }
        String scope = args.get(1).toLowerCase(Locale.ROOT);
        if (!scope.equals("all") && !scope.equals("users") && !scope.equals("groups")) {
            sendErrorWithHint(sender, label, "Invalid scope '" + args.get(1) + "'. Expected all|users|groups",
                    "bulkupdate", BULK_EXAMPLES);
            return;
        }
        String action = args.get(2).toLowerCase(Locale.ROOT);
        if (!action.equals("update") && !action.equals("delete")) {
            sendErrorWithHint(sender, label, "Invalid action '" + args.get(2) + "'. Expected update|delete",
                    "bulkupdate", BULK_EXAMPLES);
            return;
        }

        boolean confirmNow = false;
        List<String> filtered = new ArrayList<>();
        for (int i = 3; i < args.size(); i++) {
            String tok = args.get(i);
            if (tok.equalsIgnoreCase("--confirm")) {
                confirmNow = true;
            } else {
                filtered.add(tok);
            }
        }

        String field = "";
        String value = "";
        int constraintStart = 0;
        if (action.equals("update")) {
            if (filtered.size() < 2) {
                sendErrorWithHint(sender, label,
                        "Usage: /" + label + " bulkupdate <all|users|groups> update <field> <value> [where <constraints...>] [--confirm]",
                        "bulkupdate", BULK_EXAMPLES);
                return;
            }
            field = filtered.get(0);
            value = filtered.get(1);
            constraintStart = 2;
        }

        List<BulkConstraintRecord> constraints;
        try {
            constraints = parseBulkConstraints(filtered.subList(constraintStart, filtered.size()));
        } catch (IllegalArgumentException error) {
            sendErrorWithHint(sender, label, "Invalid bulkupdate constraint: " + error.getMessage(),
                    "bulkupdate", BULK_EXAMPLES);
            return;
        }

        if (confirmNow) {
            api.bulkUpdate(scope, action, field, value, constraints, false, actor, null)
                    .whenComplete((summary, error) -> reportBulkSummary(sender, summary, error));
            return;
        }

        String finalField = field;
        String finalValue = value;
        api.bulkUpdate(scope, action, field, value, constraints, true, actor, null)
                .whenComplete((preview, error) -> {
                    if (error != null) {
                        sendErr(sender, "Bulk update preview failed: " + formatError(error));
                        return;
                    }
                    if (preview.nodesAffected() == 0) {
                        sendWarn(sender, "Bulk update preview: 0 matching nodes found; nothing to change.");
                        return;
                    }
                    String code = storePendingBulk(scope, action, finalField, finalValue, constraints, actor);
                    sendWarn(sender, String.format(
                            "Bulk update preview (expires in 60s): &f%d groups, %d users, %d nodes matched.&r",
                            preview.groupsChanged(), preview.usersChanged(), preview.nodesAffected()));
                    String confirmCommand = "/" + label + " bulkupdate confirm " + code;
                    platform.sendButtonRow(sender, "&7Confirm:&r",
                            List.of(CommandPlatform.ChatButton.run(
                                    "[Confirm Bulk Update]", confirmCommand,
                                    "Run " + confirmCommand + " within 60s to apply.")),
                            "Run " + confirmCommand + " to apply.");
                });
    }

    private void reportBulkSummary(Object sender, BulkUpdateSummaryRecord summary, Throwable error) {
        if (error != null) {
            sendErr(sender, "Bulk update failed: " + formatError(error));
            return;
        }
        sendOk(sender, String.format(
                "Bulk update complete &7(rev #%d)&a: &f%d groups, %d users, %d nodes updated&r",
                summary.revision(), summary.groupsChanged(), summary.usersChanged(), summary.nodesAffected()));
    }

    private void sendBulkUsage(Object sender, String label) {
        sendErrorWithHint(sender, label,
                "Usage: /" + label + " bulkupdate <all|users|groups> <update <field> <value>|delete> [where <field> <==|!=|~~|!~> <pattern>...] [--confirm] | confirm <code>",
                "bulkupdate", BULK_EXAMPLES);
    }

    private String storePendingBulk(
            String scope,
            String action,
            String field,
            String value,
            List<BulkConstraintRecord> constraints,
            String actor) {
        long nowMs = System.currentTimeMillis();
        pruneExpiredBulk(nowMs);
        while (pendingBulkUpdates.size() >= MAX_PENDING_BULK_UPDATES) {
            String oldestKey = null;
            long oldestExpiry = Long.MAX_VALUE;
            for (Map.Entry<String, PendingBulk> e : pendingBulkUpdates.entrySet()) {
                long exp = e.getValue().expiresAtMillis();
                if (exp < oldestExpiry) {
                    oldestExpiry = exp;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            pendingBulkUpdates.remove(oldestKey);
        }
        String code;
        do {
            byte[] bytes = new byte[4];
            RANDOM.nextBytes(bytes);
            code = HexFormat.of().formatHex(bytes);
        } while (pendingBulkUpdates.containsKey(code));
        pendingBulkUpdates.put(code, new PendingBulk(
                scope, action, field, value, constraints, actorKey(actor), nowMs + BULK_CONFIRM_TTL_MS));
        return code;
    }

    private PendingBulk takePendingBulk(String code, String actor) {
        String key = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
        long nowMs = System.currentTimeMillis();
        pruneExpiredBulk(nowMs);
        PendingBulk entry = pendingBulkUpdates.get(key);
        if (entry == null || nowMs >= entry.expiresAtMillis()) {
            pendingBulkUpdates.remove(key);
            return null;
        }
        if (!entry.actor().equalsIgnoreCase(actorKey(actor))) {
            return null;
        }
        if (!pendingBulkUpdates.remove(key, entry)) {
            return null;
        }
        return entry;
    }

    private static String actorKey(String actor) {
        return actor == null ? "" : actor.trim().toLowerCase(Locale.ROOT);
    }

    private void pruneExpiredBulk(long nowMs) {
        pendingBulkUpdates.entrySet().removeIf(e -> nowMs >= e.getValue().expiresAtMillis());
    }

    private static List<BulkConstraintRecord> parseBulkConstraints(List<String> tokens) {
        List<BulkConstraintRecord> out = new ArrayList<>();
        int i = 0;
        if (i < tokens.size() && tokens.get(i).equalsIgnoreCase("where")) {
            i++;
        }
        while (i < tokens.size()) {
            String tok = tokens.get(i).trim();
            if (tok.equalsIgnoreCase("and")) {
                i++;
                continue;
            }
            String[] parts = tok.split("\\s+");
            if (parts.length == 3) {
                validateConstraintOp(parts[1]);
                out.add(new BulkConstraintRecord(parts[0], parts[1], parts[2]));
                i++;
            } else if (parts.length == 1 && i + 2 < tokens.size()) {
                validateConstraintOp(tokens.get(i + 1));
                out.add(new BulkConstraintRecord(tokens.get(i), tokens.get(i + 1), tokens.get(i + 2)));
                i += 3;
            } else {
                throw new IllegalArgumentException(
                        "Expected '<field> <==|!=|~~|!~> <pattern>' near '" + tokens.get(i) + "'");
            }
        }
        return out;
    }

    private static void validateConstraintOp(String op) {
        if (!BULK_OPERATORS.contains(op)) {
            throw new IllegalArgumentException("Unsupported operator '" + op + "' (expected ==|!=|~~|!~)");
        }
    }

    // -------------------------------------------------------------------------
    // /stonyperms user <target> ...
    // -------------------------------------------------------------------------

    private void handleUser(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            if (platform.hasAdminPermission(sender) || platform.hasWritePermission(sender)) {
                sendErr(sender, "Usage: /" + label + " user <player> <info|parent|group|permission|meta|promote|demote|clear|primarygroup>");
            } else {
                sendErr(sender, "You do not have permission.");
            }
            return;
        }
        String target = args.get(1);
        String action = args.size() >= 3 ? args.get(2).toLowerCase(Locale.ROOT) : "info";

        if (action.equals("info")) {
            if (!requireNode(sender, "stonyperms.user", "stonyperms.write")) return;
            api.fetchUserRecord(target).whenComplete((user, error) -> {
                if (error != null) {
                    sendErr(sender, "User lookup failed: " + formatError(error));
                } else {
                    sendUserInfo(sender, user);
                }
            });
            return;
        }

        switch (action) {
            case "parent", "parents", "group", "groups" -> {
                handleParentAction(sender, label, true, target, args);
                return;
            }
            case "permission", "perm", "permissions", "perms", "p" -> {
                handlePermissionAction(sender, label, true, target, args);
                return;
            }
            case "meta", "m" -> {
                handleMetaAction(sender, label, true, target, args);
                return;
            }
            case "showtracks" -> {
                if (!requireNode(sender, "stonyperms.user", "stonyperms.write")) return;
                handleUserShowTracks(sender, target);
                return;
            }
            default -> {
            }
        }

        if (!requireWriteNode(sender, "stonyperms.user", "stonyperms.write")) return;
        String actor = platform.actorName(sender);

        switch (action) {
            case "editor", "ed" -> {
                handleEditor(sender, label, "user", target, "");
                return;
            }
            case "primarygroup", "setprimarygroup" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " user " + target + " primarygroup <group>");
                    return;
                }
                String group = args.get(3);
                withOnlineAutoEnsure(target, actor, id -> api.setPrimaryGroup(id, group, actor, null))
                        .whenComplete((res, err) -> reportUserMutation(sender, target, "Set primary group to '" + group + "'", res, err));
            }
            case "promote" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " user " + target + " promote <track>");
                    return;
                }
                String track = args.get(3);
                withOnlineAutoEnsure(target, actor, id -> api.promote(id, track, actor, null))
                        .whenComplete((TrackActionResult res, Throwable err) -> {
                            if (err != null) {
                                sendErr(sender, "Promote failed: " + formatError(err));
                            } else {
                                sendOk(sender, "Promoted &e" + target + "&a on track '&e" + track + "&a': &f"
                                        + res.fromGroup() + " &7-> &e" + res.toGroup() + " &7(rev " + res.revision() + ")&r");
                            }
                        });
            }
            case "demote" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " user " + target + " demote <track>");
                    return;
                }
                String track = args.get(3);
                withOnlineAutoEnsure(target, actor, id -> api.demote(id, track, actor, null))
                        .whenComplete((TrackActionResult res, Throwable err) -> {
                            if (err != null) {
                                sendErr(sender, "Demote failed: " + formatError(err));
                            } else {
                                sendOk(sender, "Demoted &e" + target + "&a on track '&e" + track + "&a': &f"
                                        + res.fromGroup() + " &7-> &e" + res.toGroup() + " &7(rev " + res.revision() + ")&r");
                            }
                        });
            }
            case "clear" -> {
                String scope = args.size() >= 4 ? args.get(3).toLowerCase(Locale.ROOT) : "all";
                withOnlineAutoEnsure(target, actor, id -> api.clearUser(id, scope, actor, null))
                        .whenComplete((res, err) -> reportUserMutation(sender, target, "Cleared user (" + scope + ")", res, err));
            }
            case "clone" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " user " + target + " clone <targetUser>");
                    return;
                }
                handleUserClone(sender, target, args.get(3), actor);
            }
            default -> sendErr(sender,
                    "Usage: /" + label + " user <player> <info|permission|parent|meta|promote|demote|showtracks|editor|clear|clone|primarygroup>");
        }
    }

    // -------------------------------------------------------------------------
    // /stonyperms group <list | <name> ...>
    // -------------------------------------------------------------------------

    private void handleGroup(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " group <list|<name> <info|members|create|delete|rename|setweight|setdisplayname|permission|parent|meta|prefix|suffix>>");
            return;
        }
        String first = args.get(1);
        if (first.equalsIgnoreCase("list")) {
            if (!requireNode(sender, "stonyperms.group", "stonyperms.write")) return;
            handleListGroups(sender, label);
            return;
        }

        String group = first;
        String action = args.size() >= 3 ? args.get(2).toLowerCase(Locale.ROOT) : "info";
        if (action.equals("info")) {
            if (!requireNode(sender, "stonyperms.group", "stonyperms.write")) return;
            api.fetchGroup(group).whenComplete((g, error) -> {
                if (error != null) {
                    sendErr(sender, "Group lookup failed: " + formatError(error));
                } else {
                    sendGroupInfo(sender, g);
                }
            });
            return;
        }
        if (action.equals("members") || action.equals("listmembers")) {
            if (!requireNode(sender, "stonyperms.group", "stonyperms.write")) return;
            api.fetchGroupMembers(group).whenComplete((members, error) -> {
                if (error != null) {
                    sendErr(sender, "Group members lookup failed: " + formatError(error));
                    return;
                }
                sendFmt(sender, CommandPlatform.header("Members of '" + group + "' (" + members.size() + ")"));
                if (members.isEmpty()) {
                    sendFmt(sender, "  &7(none)&r");
                }
                for (GroupMember m : members) {
                    String name = m.username().isEmpty() ? m.uuid().toString() : m.username();
                    String dur = m.permanent() ? "permanent" : DurationParser.formatRemaining(m.expiry());
                    sendFmt(sender, "  &6• &e" + name + " &7[" + dur + "]&r"
                            + (m.contexts().isEmpty() ? "" : " &8" + m.contexts() + "&r"));
                }
                sendFmt(sender, CommandPlatform.separator());
            });
            return;
        }
        if (action.equals("showtracks")) {
            if (!requireNode(sender, "stonyperms.group", "stonyperms.write")) return;
            handleGroupShowTracks(sender, group);
            return;
        }

        switch (action) {
            case "permission", "perm", "permissions", "perms", "p" -> {
                handlePermissionAction(sender, label, false, group, args);
                return;
            }
            case "parent", "parents" -> {
                handleParentAction(sender, label, false, group, args);
                return;
            }
            case "meta", "m" -> {
                handleMetaAction(sender, label, false, group, args);
                return;
            }
            default -> {
            }
        }

        if (!requireWriteNode(sender, "stonyperms.group", "stonyperms.write")) return;
        String actor = platform.actorName(sender);

        try {
            switch (action) {
                case "create" -> {
                    int weight = args.size() >= 4 ? Integer.parseInt(args.get(3)) : 0;
                    String displayName = args.size() >= 5 ? joinArgs(args, 4) : "";
                    api.createGroup(group, weight, displayName, actor, null)
                            .whenComplete((res, err) -> reportMutation(sender, "Created group '" + group + "'", res, err));
                }
                case "delete" -> api.deleteGroup(group, actor, null)
                        .whenComplete((res, err) -> reportMutation(sender, "Deleted group '" + group + "'", res, err));
                case "rename" -> {
                    if (args.size() < 4) {
                        sendErr(sender, "Usage: /" + label + " group " + group + " rename <newName>");
                        return;
                    }
                    String newName = args.get(3);
                    api.renameGroup(group, newName, actor, null)
                            .whenComplete((res, err) -> reportMutation(sender, "Renamed group '" + group + "' to '" + newName + "'", res, err));
                }
                case "clone" -> {
                    if (args.size() < 4) {
                        sendErr(sender, "Usage: /" + label + " group " + group + " clone <newName>");
                        return;
                    }
                    handleGroupClone(sender, group, args.get(3).toLowerCase(Locale.ROOT), actor);
                }
                case "clear" -> {
                    String scope = args.size() >= 4 ? args.get(3).toLowerCase(Locale.ROOT) : "all";
                    handleGroupClear(sender, group, scope, actor);
                }
                case "setweight", "weight" -> {
                    if (args.size() < 4) {
                        sendErr(sender, "Usage: /" + label + " group " + group + " setweight <weight>");
                        return;
                    }
                    int weight = Integer.parseInt(args.get(3));
                    api.patchGroup(group, weight, null, actor, null)
                            .whenComplete((res, err) -> reportMutation(sender, "Updated weight for '" + group + "' to " + weight, res, err));
                }
                case "setdisplayname", "displayname" -> {
                    if (args.size() < 4) {
                        sendErr(sender, "Usage: /" + label + " group " + group + " setdisplayname <name>");
                        return;
                    }
                    String displayName = joinArgs(args, 3);
                    api.patchGroup(group, null, displayName, actor, null)
                            .whenComplete((res, err) -> reportMutation(sender, "Updated displayName for '" + group + "'", res, err));
                }
                case "editor", "ed" -> handleEditor(sender, label, "group", group, "");
                case "prefix", "suffix" -> handleGroupAffix(sender, label, group, action.equals("prefix"), actor, args);
                default -> sendErr(sender,
                        "Unknown group action '" + action + "'. Expected info|listmembers|showtracks|create|delete|rename|clone|clear|setweight|setdisplayname|permission|parent|meta|prefix|suffix|editor");
            }
        } catch (NumberFormatException error) {
            sendErr(sender, "Expected an integer argument");
        } catch (IllegalArgumentException error) {
            sendErr(sender, formatInvalidArgument(error));
        }
    }

    // -------------------------------------------------------------------------
    // Shared permission / parent / meta / affix handlers for users & groups
    // -------------------------------------------------------------------------

    private void handlePermissionAction(
            Object sender, String label, boolean isUser, String target, List<String> args) {
        String kind = isUser ? "user " : "group ";
        if (args.size() < 4) {
            sendErr(sender,
                    "Usage: /" + label + " " + kind + target + " permission <info [page]|set|settemp|unset|unsettemp> ...");
            return;
        }
        String sub = args.get(3).toLowerCase(Locale.ROOT);
        if (sub.equals("info")) {
            if (!requireNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            int page = args.size() >= 5 ? parsePositiveInt(args.get(4), 1) : 1;
            if (isUser) {
                api.fetchUserRecord(target).whenComplete((user, err) -> {
                    if (err != null) {
                        sendErr(sender, "User lookup failed: " + formatError(err));
                    } else {
                        sendPermissionInfo(sender, "/" + label + " user " + target + " permission info",
                                "User '" + user.username() + "'", user.nodes(), page);
                    }
                });
            } else {
                api.fetchGroup(target).whenComplete((group, err) -> {
                    if (err != null) {
                        sendErr(sender, "Group lookup failed: " + formatError(err));
                    } else {
                        sendPermissionInfo(sender, "/" + label + " group " + target + " permission info",
                                "Group '" + group.name() + "'", group.nodes(), page);
                    }
                });
            }
            return;
        }

        if (sub.equals("check")) {
            if (!requireNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            if (args.size() < 5) {
                sendErr(sender, "Usage: /" + label + " " + kind + target + " permission check <permission>");
                return;
            }
            String perm = args.get(4);
            if (isUser) {
                Optional<CommandPlatform.OnlinePlayerRef> online = platform.findOnlinePlayer(target);
                if (online.isPresent()) {
                    CommandPlatform.OnlinePlayerRef ref = online.get();
                    Map<String, String> ctx = ref.contexts().isEmpty() ? platform.defaultContexts() : ref.contexts();
                    api.checkAuthoritative(ref.uuid(), perm, ctx).whenComplete((res, err) -> {
                        if (err != null) {
                            sendErr(sender, "Check failed: " + formatError(err));
                        } else {
                            sendCheckLine(sender, perm, res.value(), res.source());
                        }
                    });
                } else {
                    api.fetchUserRecord(target).whenComplete((user, err) -> {
                        if (err != null) {
                            sendErr(sender, "User lookup failed: " + formatError(err));
                            return;
                        }
                        api.checkAuthoritative(user.uuid(), perm, platform.defaultContexts()).whenComplete((res, cerr) -> {
                            if (cerr != null) {
                                sendErr(sender, "Check failed: " + formatError(cerr));
                            } else {
                                sendCheckLine(sender, perm, res.value(), res.source());
                            }
                        });
                    });
                }
            } else {
                CompletableFuture<Map<String, GroupRecord>> groupsFuture = api.fetchAllGroups()
                        .thenApply(all -> {
                            Map<String, GroupRecord> byName = new java.util.LinkedHashMap<>();
                            if (all != null) {
                                for (GroupRecord candidate : all) {
                                    byName.put(candidate.name().toLowerCase(Locale.ROOT), candidate);
                                }
                            }
                            return byName;
                        })
                        .exceptionally(error -> Map.of());
                groupsFuture.thenCompose(byName -> {
                    GroupRecord found = byName.get(target.trim().toLowerCase(Locale.ROOT));
                    if (found != null) {
                        return CompletableFuture.completedFuture(Map.entry(found, byName));
                    }
                    return api.fetchGroup(target).thenApply(single -> {
                        Map<String, GroupRecord> merged = new java.util.LinkedHashMap<>(byName);
                        merged.put(single.name().toLowerCase(Locale.ROOT), single);
                        return Map.entry(single, merged);
                    });
                }).whenComplete((entry, err) -> {
                    if (err != null) {
                        sendErr(sender, "Group lookup failed: " + formatError(err));
                        return;
                    }
                    GroupRecord group = entry.getKey();
                    Map<String, GroupRecord> byName = entry.getValue();
                    LocalPermissionEngine engine = new LocalPermissionEngine();
                    LocalPermissionEngine.EngineCheckResult res = engine.groupPermissionValue(
                            group, byName, perm, platform.defaultContexts());
                    sendCheckLine(sender, perm, res.result().wireName(), res.source());
                });
            }
            return;
        }
        if (sub.equals("clear")) {
            if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            String actor = platform.actorName(sender);
            if (isUser) {
                withOnlineAutoEnsure(target, actor, id -> api.clearUser(id, "permissions", actor, null))
                        .whenComplete((res, err) -> reportUserMutation(sender, target, "Cleared user permissions", res, err));
            } else {
                handleGroupClear(sender, target, "permissions", actor);
            }
            return;
        }

        if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
        if (args.size() < 5) {
            String usage = switch (sub) {
                case "set" -> "Usage: /" + label + " " + kind + target
                        + " permission set <node> [true|false] [duration] [contexts...]";
                case "settemp" -> "Usage: /" + label + " " + kind + target
                        + " permission settemp <node> [true|false] <duration> [contexts...]";
                case "unset", "unsettemp" -> "Usage: /" + label + " " + kind + target
                        + " permission " + sub + " <node> [contexts...]";
                default -> "Usage: /" + label + " " + kind + target
                        + " permission <info|check|set|settemp|unset|unsettemp|clear> ...";
            };
            sendErr(sender, usage);
            return;
        }
        String actor = platform.actorName(sender);
        String key = args.get(4);
        try {
            switch (sub) {
                case "set", "settemp" -> {
                    boolean requireDuration = sub.equals("settemp");
                    PermArgs parsed = parsePermArgs(args, 5, requireDuration);
                    if (isUser) {
                        String durSuffix = parsed.durationSeconds > 0
                                ? " for " + DurationParser.formatDuration(parsed.durationSeconds)
                                : "";
                        withOnlineAutoEnsure(target, actor, id -> api.setPermission(
                                id, key, parsed.value, parsed.durationSeconds, 0L, parsed.contexts, parsed.modifier, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target,
                                        "Set permission '" + key + "' = " + parsed.value + durSuffix,
                                        res, err));
                    } else {
                        api.setGroupPermission(
                                target, key, parsed.value, parsed.durationSeconds, 0L, parsed.contexts, parsed.modifier, actor, null)
                                .whenComplete((res, err) -> reportMutation(sender,
                                        "Set group '" + target + "' permission '" + key + "' = " + parsed.value, res, err));
                    }
                }
                case "unset", "unsettemp" -> {
                    boolean tempOnly = sub.equals("unsettemp");
                    Map<String, String> contexts = ContextParser.parseTrailing(args, 5);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.unsetPermission(id, key, contexts, tempOnly, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target,
                                        (tempOnly ? "Unset temporary" : "Unset") + " permission '" + key + "'", res, err));
                    } else {
                        api.unsetGroupPermission(target, key, contexts, tempOnly, actor, null)
                                .whenComplete((res, err) -> reportMutation(sender,
                                        (tempOnly ? "Unset temporary group '" : "Unset group '") + target + "' permission '" + key + "'",
                                        res, err));
                    }
                }
                default -> sendErr(sender,
                        "Unknown permission action '" + sub + "'. Expected info|set|settemp|unset|unsettemp");
            }
        } catch (IllegalArgumentException error) {
            sendErrorWithHint(sender, label, formatInvalidArgument(error),
                    "contexts", PERM_EXAMPLES);
        }
    }

    private void handleParentAction(
            Object sender, String label, boolean isUser, String target, List<String> args) {
        String kind = isUser ? "user " : "group ";
        if (args.size() < 4) {
            sendErr(sender,
                    "Usage: /" + label + " " + kind + target + " parent <info|add|addtemp|accumulate|replace|deny|set|remove|removetemp|settrack|cleartrack"
                            + (isUser ? "|switchprimarygroup" : "") + "> ...");
            return;
        }
        String sub = args.get(3).toLowerCase(Locale.ROOT);
        if (sub.equals("info")) {
            if (!requireNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            if (isUser) {
                api.fetchUserRecord(target).whenComplete((user, err) -> {
                    if (err != null) {
                        sendErr(sender, "User lookup failed: " + formatError(err));
                    } else {
                        sendParentInfo(sender, "User '" + user.username() + "' (primaryGroup=" + user.primaryGroup() + ")", user.parents());
                    }
                });
            } else {
                api.fetchGroup(target).whenComplete((group, err) -> {
                    if (err != null) {
                        sendErr(sender, "Group lookup failed: " + formatError(err));
                    } else {
                        sendParentInfo(sender, "Group '" + group.name() + "'", group.parents());
                    }
                });
            }
            return;
        }

        if (sub.equals("clear")) {
            if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            String actor = platform.actorName(sender);
            if (isUser) {
                withOnlineAutoEnsure(target, actor, id -> api.clearUser(id, "parents", actor, null))
                        .whenComplete((res, err) -> reportUserMutation(sender, target, "Cleared user parents", res, err));
            } else {
                handleGroupClear(sender, target, "parents", actor);
            }
            return;
        }

        if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
        if (args.size() < 5) {
            boolean trackSub = sub.equals("settrack") || sub.equals("cleartrack");
            sendErrorWithHint(sender, label,
                    "Usage: /" + label + " " + kind + target + " parent " + sub + " <group|track> ...",
                    trackSub ? "track" : "contexts", trackSub ? TRACK_EXAMPLES : PARENT_EXAMPLES);
            return;
        }
        String actor = platform.actorName(sender);
        String firstArg = args.get(4);
        try {
            switch (sub) {
                case "switchprimarygroup", "setprimary" -> {
                    if (!isUser) {
                        sendErr(sender, "Unknown group parent action '" + sub + "'");
                        return;
                    }
                    withOnlineAutoEnsure(target, actor, id -> api.setPrimaryGroup(id, firstArg, actor, null))
                            .whenComplete((res, err) -> reportUserMutation(sender, target, "Primary group set to '" + firstArg + "'", res, err));
                }
                case "settrack" -> {
                    if (args.size() < 6) {
                        sendErrorWithHint(sender, label,
                                "Usage: /" + label + " " + kind + target + " parent settrack <track> <group> [contexts...]",
                                "track", TRACK_EXAMPLES);
                        return;
                    }
                    String track = firstArg;
                    String group = args.get(5);
                    Map<String, String> contexts = ContextParser.parseTrailing(args, 6);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.setUserTrack(id, track, group, contexts, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target, "Set track '" + track + "' group to '" + group + "'", res, err));
                    } else {
                        api.setGroupTrack(target, track, group, contexts, actor, null)
                                .whenComplete((res, err) -> reportMutation(
                                        sender, "Set group '" + target + "' track '" + track + "' to '" + group + "'", res, err));
                    }
                }
                case "cleartrack" -> {
                    String track = firstArg;
                    Map<String, String> contexts = ContextParser.parseTrailing(args, 5);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.clearUserTrack(id, track, contexts, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target, "Cleared track '" + track + "'", res, err));
                    } else {
                        api.clearGroupTrack(target, track, contexts, actor, null)
                                .whenComplete((res, err) -> reportMutation(
                                        sender, "Cleared track '" + track + "' from group '" + target + "'", res, err));
                    }
                }
                case "remove", "removetemp" -> {
                    boolean tempOnly = sub.equals("removetemp");
                    Map<String, String> contexts = ContextParser.parseTrailing(args, 5);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.removeParent(id, firstArg, contexts, tempOnly, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target,
                                        (tempOnly ? "Removed temporary" : "Removed") + " group '" + firstArg + "'", res, err));
                    } else {
                        api.removeGroupParent(target, firstArg, contexts, tempOnly, actor, null)
                                .whenComplete((res, err) -> reportMutation(
                                        sender,
                                        (tempOnly ? "Removed temporary parent '" : "Removed parent '") + firstArg + "' from group '" + target + "'",
                                        res, err));
                    }
                }
                case "add", "addtemp", "accumulate", "replace", "deny", "set" -> {
                    boolean requireDuration = sub.equals("addtemp") || sub.equals("accumulate")
                            || sub.equals("replace") || sub.equals("deny");
                    DurationModifierContexts dc = parseDurationModifierContexts(args, 5, requireDuration);
                    ParentMode mode = resolveParentMode(sub, dc.modifier);
                    if (isUser) {
                        boolean setPrimary = sub.equals("set") && dc.contexts.isEmpty();
                        withOnlineAutoEnsure(target, actor, id -> api.addParent(
                                id, firstArg, mode, dc.durationSeconds, 0L, dc.contexts, setPrimary, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target,
                                        "Updated group '" + firstArg + "' (" + mode.wireName() + ", "
                                                + DurationParser.formatDuration(dc.durationSeconds) + ")",
                                        res, err));
                    } else {
                        api.addGroupParent(target, firstArg, mode, dc.durationSeconds, 0L, dc.contexts, actor, null)
                                .whenComplete((res, err) -> reportMutation(sender,
                                        "Added parent '" + firstArg + "' to group '" + target + "'", res, err));
                    }
                }
                default -> sendErr(sender,
                        "Unknown parent action '" + sub + "'. Expected info|add|addtemp|accumulate|replace|deny|set|remove|removetemp|settrack|cleartrack");
            }
        } catch (IllegalArgumentException error) {
            sendErrorWithHint(sender, label, formatInvalidArgument(error),
                    "contexts", PARENT_EXAMPLES);
        }
    }

    private void handleMetaAction(
            Object sender, String label, boolean isUser, String target, List<String> args) {
        String kind = isUser ? "user " : "group ";
        if (args.size() < 4) {
            sendErr(sender,
                    "Usage: /" + label + " " + kind + target + " meta <info|set|settemp|unset|unsettemp|setprefix|addprefix|settempprefix|addtempprefix|removeprefix|removetempprefix|setsuffix|addsuffix|settempsuffix|addtempsuffix|removesuffix|removetempsuffix|clear> ...");
            return;
        }
        String sub = args.get(3).toLowerCase(Locale.ROOT);
        if (sub.equals("info")) {
            if (!requireNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            if (isUser) {
                api.fetchUserRecord(target).whenComplete((user, err) -> {
                    if (err != null) {
                        sendErr(sender, "User lookup failed: " + formatError(err));
                    } else {
                        sendMetaInfo(sender, "User '" + user.username() + "'", user.prefixes(), user.suffixes(), user.meta(), user.metaEntries());
                    }
                });
            } else {
                api.fetchGroup(target).whenComplete((group, err) -> {
                    if (err != null) {
                        sendErr(sender, "Group lookup failed: " + formatError(err));
                    } else {
                        sendMetaInfo(sender, "Group '" + group.name() + "'", group.prefixes(), group.suffixes(), group.meta(), group.metaEntries());
                    }
                });
            }
            return;
        }
        if (sub.equals("clear")) {
            if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
            String actor = platform.actorName(sender);
            String scope = args.size() >= 5 ? args.get(4).toLowerCase(Locale.ROOT) : "meta";
            String normalizedScope = switch (scope) {
                case "prefix", "prefixes" -> "prefixes";
                case "suffix", "suffixes" -> "suffixes";
                default -> "meta";
            };
            if (isUser) {
                if (!normalizedScope.equals("meta")) {
                    boolean clearPrefixes = normalizedScope.equals("prefixes");
                    api.fetchUserRecord(target).thenCompose(user -> {
                        String targetId = user.uuid().toString();
                        CompletableFuture<MutationResult> chain = CompletableFuture.completedFuture(
                                new MutationResult(0L, true, null, null, null, false, false, false));
                        if (clearPrefixes) {
                            for (PriorityMeta p : user.prefixes()) {
                                chain = chain.thenCompose(ignored -> api.removePrefix(
                                        targetId, p.priority(), p.value(), p.contexts(), false, actor, null));
                            }
                        } else {
                            for (PriorityMeta sfx : user.suffixes()) {
                                chain = chain.thenCompose(ignored -> api.removeSuffix(
                                        targetId, sfx.priority(), sfx.value(), sfx.contexts(), false, actor, null));
                            }
                        }
                        return chain;
                    }).whenComplete((res, err) -> reportUserMutation(
                            sender, target,
                            clearPrefixes ? "Cleared user prefixes" : "Cleared user suffixes", res, err));
                } else {
                    withOnlineAutoEnsure(target, actor, id -> api.clearUser(id, "meta", actor, null))
                            .whenComplete((res, err) -> reportUserMutation(sender, target, "Cleared user meta", res, err));
                }
            } else {
                handleGroupClear(sender, target, normalizedScope, actor);
            }
            return;
        }
        if (!requireWriteNode(sender, isUser ? "stonyperms.user" : "stonyperms.group", "stonyperms.write")) return;
        if (args.size() < 5) {
            sendErr(sender,
                    "Usage: /" + label + " " + kind + target + " meta <info|set|settemp|unset|unsettemp|setprefix|addprefix|settempprefix|addtempprefix|removeprefix|removetempprefix|setsuffix|addsuffix|settempsuffix|addtempsuffix|removesuffix|removetempsuffix|clear> ...");
            return;
        }
        String actor = platform.actorName(sender);
        try {
            switch (sub) {
                case "set" -> {
                    if (args.size() < 6) {
                        sendErr(sender, "Usage: /" + label + " " + kind + target + " meta set <key> <value> [contexts...]");
                        return;
                    }
                    MetaSetArgs parsed = parseMetaSetArgs(args, 4);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.setMeta(
                                id, parsed.key, parsed.value, 0L, 0L, parsed.contexts, null, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(sender, target, "Set meta '" + parsed.key + "'", res, err));
                    } else {
                        api.setGroupMeta(target, parsed.key, parsed.value, 0L, 0L, parsed.contexts, null, actor, null)
                                .whenComplete((res, err) -> reportMutation(sender, "Set group '" + target + "' meta '" + parsed.key + "'", res, err));
                    }
                }
                case "settemp" -> {
                    if (args.size() < 7) {
                        sendErr(sender, "Usage: /" + label + " " + kind + target + " meta settemp <key> <value> <duration> [accumulate|replace|deny] [contexts...]");
                        return;
                    }
                    String key = args.get(4);
                    String val = args.get(5);
                    DurationModifierContexts dc = parseDurationModifierContexts(args, 6, true);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.setMeta(
                                id, key, val, dc.durationSeconds, 0L, dc.contexts, dc.modifier, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(sender, target, "Set temporary meta '" + key + "'", res, err));
                    } else {
                        api.setGroupMeta(target, key, val, dc.durationSeconds, 0L, dc.contexts, dc.modifier, actor, null)
                                .whenComplete((res, err) -> reportMutation(sender, "Set temporary group '" + target + "' meta '" + key + "'", res, err));
                    }
                }
                case "unset", "unsettemp" -> {
                    boolean tempOnly = sub.equals("unsettemp");
                    String key = args.get(4);
                    Map<String, String> contexts = ContextParser.parseTrailing(args, 5);
                    if (isUser) {
                        withOnlineAutoEnsure(target, actor, id -> api.unsetMeta(id, key, contexts, tempOnly, actor, null))
                                .whenComplete((res, err) -> reportUserMutation(
                                        sender, target, (tempOnly ? "Unset temporary" : "Unset") + " meta '" + key + "'", res, err));
                    } else {
                        api.unsetGroupMeta(target, key, contexts, tempOnly, actor, null)
                                .whenComplete((res, err) -> reportMutation(
                                        sender, (tempOnly ? "Unset temporary group '" : "Unset group '") + target + "' meta '" + key + "'", res, err));
                    }
                }
                case "setprefix", "addprefix", "settempprefix", "addtempprefix",
                        "setsuffix", "addsuffix", "settempsuffix", "addtempsuffix" -> {
                    if (args.size() < 6) {
                        sendErrorWithHint(sender, label,
                                "Usage: /" + label + " " + kind + target + " meta " + sub
                                        + " <priority> <value> [duration] [accumulate|replace|deny] [contexts...]",
                                "meta", META_EXAMPLES);
                        return;
                    }
                    boolean isPrefix = sub.contains("prefix");
                    String mode = sub.startsWith("add") ? "add" : "set";
                    boolean requireDuration = sub.contains("temp");
                    applyAffixSet(sender, isUser, target, actor, isPrefix, mode, requireDuration, args, 4);
                }
                case "removeprefix", "removetempprefix", "removesuffix", "removetempsuffix" -> {
                    boolean isPrefix = sub.contains("prefix");
                    boolean tempOnly = sub.contains("temp");
                    applyAffixRemove(sender, isUser, target, actor, isPrefix, tempOnly, args, 4);
                }
                default -> sendErr(sender,
                        "Unknown meta action '" + sub + "'. Expected set|settemp|unset|unsettemp|setprefix|addprefix|settempprefix|addtempprefix|removeprefix|removetempprefix|setsuffix|addsuffix|settempsuffix|addtempsuffix|removesuffix|removetempsuffix");
            }
        } catch (NumberFormatException error) {
            sendErrorWithHint(sender, label, "Priority must be an integer", "meta", META_EXAMPLES);
        } catch (IllegalArgumentException error) {
            sendErrorWithHint(sender, label, formatInvalidArgument(error), "meta", META_EXAMPLES);
        }
    }

    private void handleGroupAffix(
            Object sender, String label, String group, boolean isPrefix, String actor, List<String> args) {
        String noun = isPrefix ? "prefix" : "suffix";
        if (args.size() < 5) {
            sendErrorWithHint(sender, label, "Usage: /" + label + " group " + group + " "
                    + noun + " <set|add|settemp|addtemp|remove|removetemp> <priority> ...", "meta", META_EXAMPLES);
            return;
        }
        String sub = args.get(3).toLowerCase(Locale.ROOT);
        switch (sub) {
            case "set", "add", "settemp", "addtemp" -> {
                if (args.size() < 6) {
                    sendErrorWithHint(sender, label, "Usage: /" + label + " group " + group + " "
                            + noun + " " + sub + " <priority> <value> [duration] [accumulate|replace|deny] [contexts...]",
                            "meta", META_EXAMPLES);
                    return;
                }
                String mode = sub.startsWith("add") ? "add" : "set";
                boolean requireDuration = sub.contains("temp");
                applyAffixSet(sender, false, group, actor, isPrefix, mode, requireDuration, args, 4);
            }
            case "remove", "removetemp" -> applyAffixRemove(sender, false, group, actor, isPrefix, sub.equals("removetemp"), args, 4);
            default -> sendErr(sender, "Unknown affix action '" + sub + "'");
        }
    }

    private void applyAffixSet(
            Object sender,
            boolean isUser,
            String target,
            String actor,
            boolean isPrefix,
            String mode,
            boolean requireDuration,
            List<String> args,
            int priorityIdx) {
        int priority = Integer.parseInt(args.get(priorityIdx));
        String value = args.get(priorityIdx + 1);
        DurationModifierContexts dc = parseDurationModifierContexts(args, priorityIdx + 2, requireDuration);
        String noun = isPrefix ? "prefix" : "suffix";
        if (isUser) {
            withOnlineAutoEnsure(target, actor, id -> isPrefix
                    ? api.setPrefix(id, priority, value, dc.durationSeconds, 0L, dc.contexts, mode, dc.modifier, actor, null)
                    : api.setSuffix(id, priority, value, dc.durationSeconds, 0L, dc.contexts, mode, dc.modifier, actor, null))
                    .whenComplete((res, err) -> reportUserMutation(
                            sender, target, "Set " + noun + " (priority " + priority + ")", res, err));
        } else {
            CompletableFuture<MutationResult> fut = isPrefix
                    ? api.setGroupPrefix(target, priority, value, dc.durationSeconds, 0L, dc.contexts, mode, dc.modifier, actor, null)
                    : api.setGroupSuffix(target, priority, value, dc.durationSeconds, 0L, dc.contexts, mode, dc.modifier, actor, null);
            fut.whenComplete((res, err) -> reportMutation(
                    sender, "Set group '" + target + "' " + noun + " (priority " + priority + ")", res, err));
        }
    }

    private void applyAffixRemove(
            Object sender,
            boolean isUser,
            String target,
            String actor,
            boolean isPrefix,
            boolean tempOnly,
            List<String> args,
            int priorityIdx) {
        int priority = Integer.parseInt(args.get(priorityIdx));
        String value = null;
        int ctxIdx = priorityIdx + 1;
        if (ctxIdx < args.size() && !ContextParser.isContextToken(args.get(ctxIdx))) {
            value = args.get(ctxIdx);
            ctxIdx++;
        }
        Map<String, String> contexts = ContextParser.parseTrailing(args, ctxIdx);
        String finalValue = value;
        String noun = isPrefix ? "prefix" : "suffix";
        if (isUser) {
            withOnlineAutoEnsure(target, actor, id -> isPrefix
                    ? api.removePrefix(id, priority, finalValue, contexts, tempOnly, actor, null)
                    : api.removeSuffix(id, priority, finalValue, contexts, tempOnly, actor, null))
                    .whenComplete((res, err) -> reportUserMutation(
                            sender, target,
                            (tempOnly ? "Removed temporary " : "Removed ") + noun + " (priority " + priority + ")",
                            res, err));
        } else {
            CompletableFuture<MutationResult> fut = isPrefix
                    ? api.removeGroupPrefix(target, priority, finalValue, contexts, tempOnly, actor, null)
                    : api.removeGroupSuffix(target, priority, finalValue, contexts, tempOnly, actor, null);
            fut.whenComplete((res, err) -> reportMutation(
                    sender,
                    (tempOnly ? "Removed temporary group '" : "Removed group '") + target + "' " + noun + " (priority " + priority + ")",
                    res, err));
        }
    }

    // -------------------------------------------------------------------------
    // /stonyperms track <list | <name> ...>
    // -------------------------------------------------------------------------

    private void handleTrack(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " track <list|<name> <info|create|delete|rename|set|append|remove|clone>>");
            return;
        }
        String first = args.get(1);
        if (first.equalsIgnoreCase("list")) {
            if (!requireNode(sender, "stonyperms.track", "stonyperms.write")) return;
            handleListTracks(sender, label);
            return;
        }

        String track = first;
        String action = args.size() >= 3 ? args.get(2).toLowerCase(Locale.ROOT) : "info";
        if (action.equals("info")) {
            if (!requireNode(sender, "stonyperms.track", "stonyperms.write")) return;
            api.fetchTrack(track).whenComplete((t, error) -> {
                if (error != null) {
                    sendErr(sender, "Track lookup failed: " + formatError(error));
                } else {
                    sendFmt(sender, CommandPlatform.header("Track Info: " + t.name()));
                    if (t.groups().isEmpty()) {
                        sendFmt(sender, "  &7(empty)&r");
                    } else {
                        sendFmt(sender, "  &bGroups:&r &e" + String.join(" &7-> &e", t.groups()) + "&r");
                    }
                    sendFmt(sender, CommandPlatform.separator());
                }
            });
            return;
        }

        if (!requireWriteNode(sender, "stonyperms.track", "stonyperms.write")) return;
        String actor = platform.actorName(sender);

        switch (action) {
            case "create" -> {
                List<String> groups = args.subList(3, args.size());
                api.createTrack(track, groups, actor, null)
                        .whenComplete((res, err) -> reportMutation(sender, "Created track '" + track + "'", res, err));
            }
            case "delete" -> api.deleteTrack(track, actor, null)
                    .whenComplete((res, err) -> reportMutation(sender, "Deleted track '" + track + "'", res, err));
            case "rename" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " rename <newName>");
                    return;
                }
                String newName = args.get(3);
                api.renameTrack(track, newName, actor, null)
                        .whenComplete((res, err) -> reportMutation(sender, "Renamed track '" + track + "' to '" + newName + "'", res, err));
            }
            case "set" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " set <group1> [group2 ...]");
                    return;
                }
                List<String> groups = args.subList(3, args.size());
                api.putTrack(track, groups, actor, null)
                        .whenComplete((res, err) -> reportMutation(sender, "Updated track '" + track + "'", res, err));
            }
            case "append", "add" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " append <group>");
                    return;
                }
                String group = args.get(3).toLowerCase(Locale.ROOT);
                api.fetchTrack(track).thenCompose(existing -> {
                    List<String> next = new ArrayList<>(existing.groups());
                    if (next.stream().anyMatch(g -> g.equalsIgnoreCase(group))) {
                        throw new IllegalArgumentException("Group '" + group + "' is already on track '" + track + "'");
                    }
                    next.add(group);
                    return api.putTrack(track, next, actor, null);
                }).whenComplete((res, err) -> reportMutation(sender, "Appended '" + group + "' to track '" + track + "'", res, err));
            }
            case "insert" -> {
                if (args.size() < 5) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " insert <group> <position>");
                    return;
                }
                String group = args.get(3).toLowerCase(Locale.ROOT);
                int pos;
                try {
                    pos = Integer.parseInt(args.get(4));
                } catch (NumberFormatException error) {
                    sendErr(sender, "Position must be a 1-based integer");
                    return;
                }
                if (pos < 1) {
                    sendErr(sender, "Position must be >= 1");
                    return;
                }
                api.fetchTrack(track).thenCompose(existing -> {
                    List<String> next = new ArrayList<>(existing.groups());
                    if (next.stream().anyMatch(g -> g.equalsIgnoreCase(group))) {
                        throw new IllegalArgumentException("Group '" + group + "' is already on track '" + track + "'");
                    }
                    int idx = Math.min(pos - 1, next.size());
                    next.add(idx, group);
                    return api.putTrack(track, next, actor, null);
                }).whenComplete((res, err) -> reportMutation(sender, "Inserted '" + group + "' into track '" + track + "' at #" + pos, res, err));
            }
            case "remove" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " remove <group>");
                    return;
                }
                String group = args.get(3).toLowerCase(Locale.ROOT);
                api.fetchTrack(track).thenCompose(existing -> {
                    List<String> next = new ArrayList<>();
                    boolean removed = false;
                    for (String g : existing.groups()) {
                        if (g.equalsIgnoreCase(group)) {
                            removed = true;
                        } else {
                            next.add(g);
                        }
                    }
                    if (!removed) {
                        throw new IllegalArgumentException("Group '" + group + "' is not on track '" + track + "'");
                    }
                    return api.putTrack(track, next, actor, null);
                }).whenComplete((res, err) -> reportMutation(sender, "Removed '" + group + "' from track '" + track + "'", res, err));
            }
            case "clear" -> api.putTrack(track, List.of(), actor, null)
                    .whenComplete((res, err) -> reportMutation(sender, "Cleared track '" + track + "'", res, err));
            case "clone" -> {
                if (args.size() < 4) {
                    sendErr(sender, "Usage: /" + label + " track " + track + " clone <newName>");
                    return;
                }
                String newName = args.get(3).toLowerCase(Locale.ROOT);
                api.fetchTrack(track)
                        .thenCompose(existing -> api.createTrack(newName, existing.groups(), actor, null))
                        .whenComplete((res, err) -> reportMutation(
                                sender, "Cloned track '" + track + "' to '" + newName + "'", res, err));
            }
            case "editor", "ed" -> handleEditor(sender, label, "track", track, "");
            default -> sendErr(sender, "Unknown track action '" + action + "'");
        }
    }

    // -------------------------------------------------------------------------
    // /stonyperms log <recent|search|userhistory|grouphistory|trackhistory|notify|filters...>
    // -------------------------------------------------------------------------

    private void handleLog(Object sender, String label, List<String> args) {
        int limit = 20;
        String targetType = null;
        String target = null;
        String actorFilter = null;
        String searchQuery = null;

        if (args.size() >= 2) {
            String sub = args.get(1).toLowerCase(Locale.ROOT);
            switch (sub) {
                case "recent" -> {
                    if (args.size() >= 3) {
                        limit = parsePositiveInt(args.get(2), 20);
                    }
                }
                case "search" -> {
                    if (args.size() < 3) {
                        sendErr(sender, "Usage: /" + label + " log search <query> [limit]");
                        return;
                    }
                    searchQuery = args.get(2).toLowerCase(Locale.ROOT);
                    if (args.size() >= 4) {
                        limit = parsePositiveInt(args.get(3), 20);
                    }
                }
                case "userhistory", "user" -> {
                    if (args.size() < 3) {
                        sendErr(sender, "Usage: /" + label + " log userhistory <user> [limit]");
                        return;
                    }
                    targetType = "user";
                    target = args.get(2);
                    if (args.size() >= 4) {
                        limit = parsePositiveInt(args.get(3), 20);
                    }
                }
                case "grouphistory", "group" -> {
                    if (args.size() < 3) {
                        sendErr(sender, "Usage: /" + label + " log grouphistory <group> [limit]");
                        return;
                    }
                    targetType = "group";
                    target = args.get(2);
                    if (args.size() >= 4) {
                        limit = parsePositiveInt(args.get(3), 20);
                    }
                }
                case "trackhistory", "track" -> {
                    if (args.size() < 3) {
                        sendErr(sender, "Usage: /" + label + " log trackhistory <track> [limit]");
                        return;
                    }
                    targetType = "track";
                    target = args.get(2);
                    if (args.size() >= 4) {
                        limit = parsePositiveInt(args.get(3), 20);
                    }
                }
                case "notify" -> {
                    String mode = args.size() >= 3 ? args.get(2).toLowerCase(Locale.ROOT) : "status";
                    sendOk(sender, "Audit log notify mode acknowledged (" + mode + ").");
                    return;
                }
                default -> {
                    for (int i = 1; i < args.size(); i++) {
                        String token = args.get(i);
                        int eq = token.indexOf('=');
                        if (eq > 0) {
                            String k = token.substring(0, eq).toLowerCase(Locale.ROOT);
                            String v = token.substring(eq + 1);
                            switch (k) {
                                case "type", "targettype" -> targetType = v;
                                case "target" -> target = v;
                                case "actor" -> actorFilter = v;
                                case "limit" -> limit = parsePositiveInt(v, 20);
                                default -> {
                                    sendErr(sender, "Unknown log filter '" + k + "'");
                                    return;
                                }
                            }
                        } else {
                            try {
                                limit = Math.max(1, Integer.parseInt(token));
                            } catch (NumberFormatException error) {
                                if (target == null) {
                                    target = token;
                                } else {
                                    sendErr(sender, "Invalid log argument: " + token);
                                    return;
                                }
                            }
                        }
                    }
                }
            }
        }

        int fetchLimit = searchQuery != null ? Math.max(limit * 5, 200) : limit;
        String finalQuery = searchQuery;
        int finalLimit = limit;
        api.fetchLogs(fetchLimit, targetType, target, actorFilter).whenComplete((List<LogEntry> entries, Throwable error) -> {
            if (error != null) {
                sendErr(sender, "Failed to fetch logs: " + formatError(error));
                return;
            }
            List<LogEntry> shown = entries;
            if (finalQuery != null) {
                shown = entries.stream()
                        .filter(e -> (e.actor() + " " + e.targetType() + " " + e.target() + " " + e.action())
                                .toLowerCase(Locale.ROOT).contains(finalQuery))
                        .limit(finalLimit)
                        .toList();
            }
            sendFmt(sender, CommandPlatform.header("Audit Logs (" + shown.size() + ")"));
            if (shown.isEmpty()) {
                sendFmt(sender, "  &7(no matching log entries)&r");
            }
            for (LogEntry entry : shown) {
                String ts = TS_FMT.format(Instant.ofEpochSecond(entry.timestamp()));
                sendFmt(sender, "  &6• &8[" + ts + "] &e" + entry.actor()
                        + " &7-> &b" + entry.targetType() + ":" + entry.target() + " &8| &f" + entry.action() + "&r");
            }
            sendFmt(sender, CommandPlatform.separator());
        });
    }

    // -------------------------------------------------------------------------
    // Top-level LuckPerms shortcuts & entity helpers (clone, clear, showtracks, meta info)
    // -------------------------------------------------------------------------

    private void handleListGroups(Object sender, String label) {
        api.fetchAllGroups().whenComplete((groups, error) -> {
            if (error != null) {
                sendErr(sender, "Failed to list groups: " + formatError(error));
                return;
            }
            sendFmt(sender, CommandPlatform.header("Groups (" + groups.size() + ")"));
            if (groups.isEmpty()) {
                sendFmt(sender, "  &7(none)&r");
            }
            groups.stream()
                    .sorted((a, b) -> Integer.compare(b.weight(), a.weight()))
                    .forEach(g -> {
                        String playerPrefix = "  &6• &e" + g.name()
                                + " &7(weight: &b" + g.weight()
                                + "&7, nodes: &a" + g.nodes().size() + "&7)&r";
                        String consoleLine = "  " + g.name()
                                + " (weight=" + g.weight()
                                + ", display=" + CommandPlatform.stripLegacyCodes(g.effectiveDisplayName()) + ")";
                        platform.sendButtonRow(sender, playerPrefix, List.of(
                                CommandPlatform.ChatButton.run("[Info]",
                                        "/" + label + " group " + g.name() + " info",
                                        "View info for group '" + g.name() + "'"),
                                CommandPlatform.ChatButton.run("[Members]",
                                        "/" + label + " group " + g.name() + " listmembers",
                                        "View members of group '" + g.name() + "'")), consoleLine);
                    });
            sendFmt(sender, CommandPlatform.separator());
        });
    }

    private void handleCreateGroupShortcut(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " creategroup <name> [weight] [displayName]");
            return;
        }
        String name = args.get(1).toLowerCase(Locale.ROOT);
        int weight = 0;
        String displayName = "";
        if (args.size() >= 3) {
            try {
                weight = Integer.parseInt(args.get(2));
                if (args.size() >= 4) {
                    displayName = joinArgs(args, 3);
                }
            } catch (NumberFormatException ignored) {
                displayName = joinArgs(args, 2);
            }
        }
        String actor = platform.actorName(sender);
        api.createGroup(name, weight, displayName, actor, null)
                .whenComplete((res, err) -> reportMutation(sender, "Created group '" + name + "'", res, err));
    }

    private void handleDeleteGroupShortcut(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " deletegroup <name>");
            return;
        }
        String name = args.get(1).toLowerCase(Locale.ROOT);
        api.deleteGroup(name, platform.actorName(sender), null)
                .whenComplete((res, err) -> reportMutation(sender, "Deleted group '" + name + "'", res, err));
    }

    private void handleListTracks(Object sender, String label) {
        api.fetchTracks().whenComplete((tracks, error) -> {
            if (error != null) {
                sendErr(sender, "Failed to list tracks: " + formatError(error));
                return;
            }
            sendFmt(sender, CommandPlatform.header("Tracks (" + tracks.size() + ")"));
            if (tracks.isEmpty()) {
                sendFmt(sender, "  &7(none)&r");
            }
            for (TrackRecord t : tracks) {
                String chain = t.groups().isEmpty() ? "(empty)" : String.join(" -> ", t.groups());
                platform.sendCommandLine(sender, t.name(),
                        "/" + label + " track " + t.name() + " info", chain, true);
            }
            sendFmt(sender, CommandPlatform.separator());
        });
    }

    private void handleCreateTrackShortcut(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " createtrack <name> [group1 group2 ...]");
            return;
        }
        String name = args.get(1).toLowerCase(Locale.ROOT);
        List<String> groups = args.size() > 2 ? args.subList(2, args.size()) : List.of();
        api.createTrack(name, groups, platform.actorName(sender), null)
                .whenComplete((res, err) -> reportMutation(sender, "Created track '" + name + "'", res, err));
    }

    private void handleDeleteTrackShortcut(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " deletetrack <name>");
            return;
        }
        String name = args.get(1).toLowerCase(Locale.ROOT);
        api.deleteTrack(name, platform.actorName(sender), null)
                .whenComplete((res, err) -> reportMutation(sender, "Deleted track '" + name + "'", res, err));
    }

    private void handleUserShowTracks(Object sender, String target) {
        api.fetchUserRecord(target).thenCombine(api.fetchTracks(), (user, tracks) -> {
            Set<String> memberGroups = new LinkedHashSet<>();
            memberGroups.add(user.primaryGroup().toLowerCase(Locale.ROOT));
            for (ParentEntry p : user.parents()) {
                memberGroups.add(p.group().toLowerCase(Locale.ROOT));
            }
            List<String> lines = new ArrayList<>();
            for (TrackRecord t : tracks) {
                boolean onTrack = t.groups().stream().anyMatch(g -> memberGroups.contains(g.toLowerCase(Locale.ROOT)));
                if (onTrack) {
                    String rendered = t.groups().stream()
                            .map(g -> memberGroups.contains(g.toLowerCase(Locale.ROOT)) ? "&a[" + g + "]&r" : "&7" + g + "&r")
                            .reduce((a, b) -> a + " &8-> " + b)
                            .orElse("&7(empty)&r");
                    lines.add("  &6• &b" + t.name() + "&7: " + rendered);
                }
            }
            return Map.entry(user.username(), lines);
        }).whenComplete((res, err) -> {
            if (err != null) {
                sendErr(sender, "Showtracks failed: " + formatError(err));
                return;
            }
            List<String> lines = res.getValue();
            if (lines.isEmpty()) {
                sendWarn(sender, "User '&e" + res.getKey() + "&e' is not on any tracks.");
                return;
            }
            sendFmt(sender, CommandPlatform.header("Tracks for '" + res.getKey() + "' (" + lines.size() + ")"));
            for (String line : lines) {
                sendFmt(sender, line);
            }
            sendFmt(sender, CommandPlatform.separator());
        });
    }

    private void handleGroupShowTracks(Object sender, String group) {
        String lower = group.toLowerCase(Locale.ROOT);
        api.fetchTracks().whenComplete((tracks, err) -> {
            if (err != null) {
                sendErr(sender, "Showtracks failed: " + formatError(err));
                return;
            }
            List<String> lines = new ArrayList<>();
            for (TrackRecord t : tracks) {
                if (t.groups().stream().anyMatch(g -> g.equalsIgnoreCase(lower))) {
                    String rendered = t.groups().stream()
                            .map(g -> g.equalsIgnoreCase(lower) ? "&a[" + g + "]&r" : "&7" + g + "&r")
                            .reduce((a, b) -> a + " &8-> " + b)
                            .orElse("&7(empty)&r");
                    lines.add("  &6• &b" + t.name() + "&7: " + rendered);
                }
            }
            if (lines.isEmpty()) {
                sendWarn(sender, "Group '&e" + group + "&e' is not on any tracks.");
                return;
            }
            sendFmt(sender, CommandPlatform.header("Tracks for group '" + group + "' (" + lines.size() + ")"));
            for (String line : lines) {
                sendFmt(sender, line);
            }
            sendFmt(sender, CommandPlatform.separator());
        });
    }

    private void sendMetaInfo(
            Object sender,
            String title,
            List<PriorityMeta> prefixes,
            List<PriorityMeta> suffixes,
            Map<String, String> meta,
            List<MetaEntry> metaEntries) {
        sendFmt(sender, CommandPlatform.header(title + " Metadata"));
        sendFmt(sender, CommandPlatform.subHeader("Prefixes (" + prefixes.size() + ")"));
        if (prefixes.isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            for (PriorityMeta p : prefixes) {
                sendFmt(sender, "  &6• &b(priority " + p.priority() + ")&r '&f" + p.value() + "&r'"
                        + (p.contexts().isEmpty() ? "" : " &8" + p.contexts() + "&r"));
            }
        }
        sendFmt(sender, CommandPlatform.subHeader("Suffixes (" + suffixes.size() + ")"));
        if (suffixes.isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            for (PriorityMeta s : suffixes) {
                sendFmt(sender, "  &6• &b(priority " + s.priority() + ")&r '&f" + s.value() + "&r'"
                        + (s.contexts().isEmpty() ? "" : " &8" + s.contexts() + "&r"));
            }
        }
        if (!metaEntries.isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Meta Entries (" + metaEntries.size() + ")"));
            for (MetaEntry e : metaEntries) {
                sendFmt(sender, "  &6• &b" + e.key() + " &7= &f" + e.value() + "&r"
                        + (e.contexts().isEmpty() ? "" : " &8" + e.contexts() + "&r"));
            }
        }
        if (!meta.isEmpty() || metaEntries.isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Meta (" + meta.size() + ")"));
            if (meta.isEmpty()) {
                sendFmt(sender, "  &7(none)&r");
            } else {
                for (Map.Entry<String, String> e : meta.entrySet()) {
                    sendFmt(sender, "  &6• &b" + e.getKey() + " &7= &f" + e.getValue() + "&r");
                }
            }
        }
        sendFmt(sender, CommandPlatform.separator());
    }

    private void handleUserClone(Object sender, String sourceUser, String targetUser, String actor) {
        if (sourceUser == null || sourceUser.isBlank() || targetUser == null || targetUser.isBlank()) {
            sendErr(sender, "Invalid clone source or target user.");
            return;
        }
        if (sourceUser.trim().equalsIgnoreCase(targetUser.trim())) {
            sendErr(sender, "Source and target user cannot be the same.");
            return;
        }
        api.fetchUserRecord(sourceUser).thenCompose(src ->
                resolveCloneTargetUuid(targetUser, actor).thenCompose(targetId -> {
                    if (src.uuid().equals(targetId)) {
                        return CompletableFuture.failedFuture(
                                new IllegalArgumentException("Source and target user cannot be the same"));
                    }
                    String targetRef = targetId.toString();
                    CompletableFuture<MutationResult> chain = api.clearUser(targetRef, "all", actor, null);
                    for (ParentEntry p : src.parents()) {
                        chain = chain.thenCompose(ignored -> api.addParent(
                                targetRef, p.group(), ParentMode.ADD, 0L, p.expiry(), p.contexts(), false, actor, null));
                    }
                    if (src.primaryGroup() != null && !src.primaryGroup().isBlank()) {
                        chain = chain.thenCompose(ignored -> api.setPrimaryGroup(targetRef, src.primaryGroup(), actor, null));
                    }
                    for (Node n : src.nodes()) {
                        chain = chain.thenCompose(ignored -> api.setPermission(
                                targetRef, n.key(), n.value(), 0L, n.expiry(), n.contexts(), actor, null));
                    }
                    Set<String> clonedGlobalMetaKeys = new HashSet<>();
                    for (MetaEntry m : src.metaEntries()) {
                        if (m.contexts().isEmpty()) {
                            clonedGlobalMetaKeys.add(m.key().toLowerCase(Locale.ROOT));
                        }
                        chain = chain.thenCompose(ignored -> api.setMeta(
                                targetRef, m.key(), m.value(), 0L, m.expiry(), m.contexts(), null, actor, null));
                    }
                    for (Map.Entry<String, String> e : src.meta().entrySet()) {
                        if (clonedGlobalMetaKeys.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                            continue;
                        }
                        chain = chain.thenCompose(ignored -> api.setMeta(targetRef, e.getKey(), e.getValue(), actor, null));
                    }
                    for (PriorityMeta p : src.prefixes()) {
                        chain = chain.thenCompose(ignored -> api.setPrefix(
                                targetRef, p.priority(), p.value(), 0L, p.expiry(), p.contexts(), actor, null));
                    }
                    for (PriorityMeta s : src.suffixes()) {
                        chain = chain.thenCompose(ignored -> api.setSuffix(
                                targetRef, s.priority(), s.value(), 0L, s.expiry(), s.contexts(), actor, null));
                    }
                    return chain;
                })
        ).whenComplete((res, err) -> reportUserMutation(sender, targetUser, "Cloned user '" + sourceUser + "' to '" + targetUser + "'", res, err));
    }

    private CompletableFuture<UUID> resolveCloneTargetUuid(String targetUser, String actor) {
        return api.fetchUserRecord(targetUser)
                .thenApply(UserRecord::uuid)
                .exceptionallyCompose(err -> {
                    Optional<CommandPlatform.OnlinePlayerRef> online = platform.findOnlinePlayer(targetUser);
                    if (online.isPresent()) {
                        CommandPlatform.OnlinePlayerRef ref = online.get();
                        return api.ensureUser(ref.uuid(), ref.name(), null, false, actor, null)
                                .thenApply(ignored -> ref.uuid());
                    }
                    try {
                        UUID parsed = UUID.fromString(targetUser.trim());
                        return api.ensureUser(parsed, "", null, false, actor, null)
                                .thenApply(ignored -> parsed);
                    } catch (IllegalArgumentException ignored) {
                    }
                    return CompletableFuture.failedFuture(err);
                });
    }

    private void handleGroupClone(Object sender, String sourceGroup, String newName, String actor) {
        api.fetchGroup(sourceGroup).thenCompose(src -> {
            CompletableFuture<MutationResult> chain = api.createGroup(newName, src.weight(), src.displayName(), actor, null);
            for (ParentEntry p : src.parents()) {
                chain = chain.thenCompose(ignored -> api.addGroupParent(
                        newName, p.group(), ParentMode.ADD, 0L, p.expiry(), p.contexts(), actor, null));
            }
            for (Node n : src.nodes()) {
                chain = chain.thenCompose(ignored -> api.setGroupPermission(
                        newName, n.key(), n.value(), 0L, n.expiry(), n.contexts(), actor, null));
            }
            Set<String> clonedGlobalMetaKeys = new HashSet<>();
            for (MetaEntry m : src.metaEntries()) {
                if (m.contexts().isEmpty()) {
                    clonedGlobalMetaKeys.add(m.key().toLowerCase(Locale.ROOT));
                }
                chain = chain.thenCompose(ignored -> api.setGroupMeta(
                        newName, m.key(), m.value(), 0L, m.expiry(), m.contexts(), null, actor, null));
            }
            for (Map.Entry<String, String> e : src.meta().entrySet()) {
                if (clonedGlobalMetaKeys.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                chain = chain.thenCompose(ignored -> api.setGroupMeta(newName, e.getKey(), e.getValue(), actor, null));
            }
            for (PriorityMeta p : src.prefixes()) {
                chain = chain.thenCompose(ignored -> api.setGroupPrefix(
                        newName, p.priority(), p.value(), 0L, p.expiry(), p.contexts(), actor, null));
            }
            for (PriorityMeta s : src.suffixes()) {
                chain = chain.thenCompose(ignored -> api.setGroupSuffix(
                        newName, s.priority(), s.value(), 0L, s.expiry(), s.contexts(), actor, null));
            }
            return chain;
        }).whenComplete((res, err) -> reportMutation(sender, "Cloned group '" + sourceGroup + "' to '" + newName + "'", res, err));
    }

    private void handleGroupClear(Object sender, String group, String scope, String actor) {
        boolean all = scope.equals("all");
        boolean clearPerms = all || scope.equals("permissions") || scope.equals("perms");
        boolean clearParents = all || scope.equals("parents");
        boolean clearMeta = all || scope.equals("meta");
        boolean clearPrefixes = all || clearMeta || scope.equals("prefixes");
        boolean clearSuffixes = all || clearMeta || scope.equals("suffixes");
        api.fetchGroup(group).thenCompose(src -> {
            CompletableFuture<MutationResult> chain = CompletableFuture.completedFuture(
                    new MutationResult(0L, true, null, null, null, false, false, false));
            if (clearPerms) {
                for (Node n : src.nodes()) {
                    chain = chain.thenCompose(ignored -> api.unsetGroupPermission(group, n.key(), n.contexts(), false, actor, null));
                }
            }
            if (clearParents) {
                for (ParentEntry p : src.parents()) {
                    chain = chain.thenCompose(ignored -> api.removeGroupParent(group, p.group(), p.contexts(), false, actor, null));
                }
            }
            if (clearMeta) {
                Set<String> clearedKeys = new HashSet<>();
                for (String k : src.meta().keySet()) {
                    clearedKeys.add(k.toLowerCase(Locale.ROOT));
                    chain = chain.thenCompose(ignored -> api.unsetGroupMeta(group, k, actor, null));
                }
                for (MetaEntry m : src.metaEntries()) {
                    if (clearedKeys.contains(m.key().toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    chain = chain.thenCompose(ignored -> api.unsetGroupMeta(group, m.key(), m.contexts(), false, actor, null));
                }
            }
            if (clearPrefixes) {
                for (PriorityMeta p : src.prefixes()) {
                    chain = chain.thenCompose(ignored -> api.removeGroupPrefix(group, p.priority(), p.value(), p.contexts(), false, actor, null));
                }
            }
            if (clearSuffixes) {
                for (PriorityMeta s : src.suffixes()) {
                    chain = chain.thenCompose(ignored -> api.removeGroupSuffix(group, s.priority(), s.value(), s.contexts(), false, actor, null));
                }
            }
            return chain;
        }).whenComplete((res, err) -> reportMutation(sender, "Cleared group '" + group + "' (" + scope + ")", res, err));
    }

    // -------------------------------------------------------------------------
    // Tab completion
    // -------------------------------------------------------------------------

    public List<String> tabComplete(Object sender, String[] rawArgs) {
        boolean writeTier = api.isWriteEnabled();
        boolean canUse = hasAnyNode(sender, "stonyperms.use", "stonyperms.write");
        boolean canInfo = hasAnyNode(sender, "stonyperms.info", "stonyperms.write");
        boolean canCheck = hasAnyNode(sender, "stonyperms.check", "stonyperms.write");
        boolean canSearch = hasAnyNode(sender, "stonyperms.search", "stonyperms.write");
        boolean canSync = hasAnyNode(sender, "stonyperms.sync");
        boolean canLog = hasAnyNode(sender, "stonyperms.log");
        boolean canTree = hasAnyNode(sender, "stonyperms.tree", "stonyperms.write");
        boolean canVerbose = hasAnyNode(sender, "stonyperms.verbose", "stonyperms.write");
        boolean canExport = hasAnyNode(sender, "stonyperms.export");
        boolean canUser = hasAnyNode(sender, "stonyperms.user", "stonyperms.write");
        boolean canGroup = hasAnyNode(sender, "stonyperms.group", "stonyperms.write");
        boolean canTrack = hasAnyNode(sender, "stonyperms.track", "stonyperms.write");
        boolean canUserWrite = writeTier && canUser;
        boolean canGroupWrite = writeTier && canGroup;
        boolean canTrackWrite = writeTier && canTrack;
        boolean canBulk = writeTier && hasAnyNode(sender, "stonyperms.bulkupdate", "stonyperms.write");
        boolean canEditor = writeTier && hasAnyNode(sender, "stonyperms.editor", "stonyperms.write");
        boolean canApply = writeTier && hasAnyNode(sender, "stonyperms.applyedits", "stonyperms.write");
        boolean canImport = writeTier && hasAnyNode(sender, "stonyperms.import");
        boolean canCreateGroup = writeTier && hasAnyNode(sender, "stonyperms.creategroup", "stonyperms.group", "stonyperms.write");
        boolean canDeleteGroup = writeTier && hasAnyNode(sender, "stonyperms.deletegroup", "stonyperms.group", "stonyperms.write");
        boolean canCreateTrack = writeTier && hasAnyNode(sender, "stonyperms.createtrack", "stonyperms.track", "stonyperms.write");
        boolean canDeleteTrack = writeTier && hasAnyNode(sender, "stonyperms.deletetrack", "stonyperms.track", "stonyperms.write");
        boolean canListGroups = hasAnyNode(sender, "stonyperms.listgroups", "stonyperms.group", "stonyperms.write");
        boolean canListTracks = hasAnyNode(sender, "stonyperms.listtracks", "stonyperms.track", "stonyperms.write");

        List<String> args = normalizeTabArgs(rawArgs);
        if (args.size() <= 1) {
            String prefix = args.isEmpty() ? "" : args.getFirst();
            List<String> top = new ArrayList<>();
            if (canUse) top.add("help");
            if (canInfo) top.addAll(List.of("status", "info", "health", "refresh"));
            if (canCheck) top.add("check");
            if (canSearch) top.add("search");
            if (canListGroups) top.add("listgroups");
            if (canListTracks) top.add("listtracks");
            if (canUser) top.add("user");
            if (canGroup) top.add("group");
            if (canTrack) top.add("track");
            if (canSync) {
                top.add("reload");
                top.add("reloadconfig");
                if (writeTier) {
                    top.addAll(List.of("sync", "networksync"));
                }
            }
            if (canLog) top.add("log");
            if (canTree) top.add("tree");
            if (canVerbose) top.add("verbose");
            if (canExport && api.isStandalone()) top.add("export");
            if (canImport && api.isStandalone()) top.add("import");
            if (canCreateGroup) top.add("creategroup");
            if (canDeleteGroup) top.add("deletegroup");
            if (canCreateTrack) top.add("createtrack");
            if (canDeleteTrack) top.add("deletetrack");
            if (canBulk) top.add("bulkupdate");
            if (canEditor) top.add("editor");
            if (canApply) top.add("applyedits");
            return filter(top, prefix);
        }

        String root = args.getFirst().toLowerCase(Locale.ROOT);
        String current = args.getLast();
        int idx = args.size() - 1;

        if ((root.equals("help") || root.equals("?")) && idx >= 1) {
            return canUse ? filter(HELP_SUGGESTIONS, current) : List.of();
        }
        if (root.equals("refresh") && idx == 1 && canInfo) {
            return filter(platform.onlinePlayerNames(), current);
        }
        if (root.equals("check") && canCheck) {
            if (idx == 1) {
                return filter(platform.onlinePlayerNames(), current);
            }
            if (idx == 2) {
                return filter(platform.collectKnownPermissions(), current);
            }
        }
        if (root.equals("reload") && idx == 1 && canSync && writeTier) {
            return filter(List.of("remote"), current);
        }
        if (root.equals("bulkupdate") && canBulk) {
            return tabCompleteBulkUpdate(args, idx, current);
        }
        if (root.equals("deletegroup") && canDeleteGroup && idx == 1) {
            return filter(platform.knownGroupNames(), current);
        }
        if (root.equals("deletetrack") && canDeleteTrack && idx == 1) {
            return filter(platform.knownTrackNames(), current);
        }
        if (root.equals("user") || root.equals("u")) {
            if (!canUser) {
                return List.of();
            }
            if (idx == 1) {
                return filter(platform.onlinePlayerNames(), current);
            }
            if (idx == 2) {
                List<String> subs = new ArrayList<>(List.of("info", "permission", "parent", "group", "meta", "showtracks"));
                if (canUserWrite) subs.addAll(List.of("promote", "demote", "clear", "clone", "primarygroup"));
                if (canUserWrite && canEditor) subs.add("editor");
                return filter(subs, current);
            }
            if (idx == 3) {
                return tabCompleteEntitySub(true, args.get(2).toLowerCase(Locale.ROOT), canUser, canUserWrite, current);
            }
            if (canUserWrite && idx >= 4) {
                return tabCompleteEntityArgs(args, idx, current);
            }
        }
        if (root.equals("group") || root.equals("g")) {
            if (!canGroup) {
                return List.of();
            }
            if (idx == 1) {
                List<String> opts = new ArrayList<>(List.of("list"));
                opts.addAll(platform.knownGroupNames());
                return filter(opts, current);
            }
            if (idx == 2 && !args.get(1).equalsIgnoreCase("list")) {
                List<String> subs = new ArrayList<>(List.of("info", "listmembers", "members", "showtracks", "permission", "parent", "meta"));
                if (canGroupWrite) subs.addAll(List.of("create", "delete", "rename", "clone", "clear", "setweight", "setdisplayname", "prefix", "suffix"));
                if (canGroupWrite && canEditor) subs.add("editor");
                return filter(subs, current);
            }
            if (idx == 3) {
                return tabCompleteEntitySub(false, args.get(2).toLowerCase(Locale.ROOT), canGroup, canGroupWrite, current);
            }
            if (canGroupWrite && idx >= 4) {
                return tabCompleteEntityArgs(args, idx, current);
            }
        }
        if (root.equals("track") || root.equals("t")) {
            if (!canTrack) {
                return List.of();
            }
            if (idx == 1) {
                List<String> opts = new ArrayList<>(List.of("list"));
                opts.addAll(platform.knownTrackNames());
                return filter(opts, current);
            }
            if (idx == 2 && !args.get(1).equalsIgnoreCase("list")) {
                List<String> subs = new ArrayList<>(List.of("info"));
                if (canTrackWrite) subs.addAll(List.of("create", "delete", "rename", "set", "append", "insert", "remove", "clear", "clone"));
                if (canTrackWrite && canEditor) subs.add("editor");
                return filter(subs, current);
            }
        }
        if (root.equals("log") || root.equals("logs") || root.equals("history")) {
            if (canLog && idx == 1) {
                return filter(List.of("recent", "search", "userhistory", "grouphistory", "trackhistory", "notify",
                        "10", "20", "50", "targetType=user", "targetType=group"), current);
            }
            if (canLog && idx >= 2) {
                return tabCompleteLogArgs(args, idx, current);
            }
        }
        if (root.equals("tree") && canTree) {
            if (idx == 1) {
                return filter(List.of(".", "bukkit", "minecraft", "stonyperms", "gate"), current);
            }
            if (idx == 2) {
                return filter(platform.onlinePlayerNames(), current);
            }
        }
        if (root.equals("export") && canExport && idx == 1) {
            return filter(List.of("backup.json", "backup.json.gz"), current);
        }
        if (root.equals("import") && canImport) {
            if (idx == 1) {
                return filter(List.of("luckperms"), current);
            }
            if (idx == 2 || idx == 3) {
                return filter(List.of("--replace"), current);
            }
        }
        if (root.equals("verbose") && canVerbose) {
            if (idx == 1) {
                List<String> opts = api.isStandalone()
                        ? List.of("record", "stop", "paste", "upload", "on", "off")
                        : List.of("paste", "upload");
                return filter(opts, current);
            }
            if (idx == 2 && args.get(1).equalsIgnoreCase("record")) {
                return filter(platform.onlinePlayerNames(), current);
            }
        }
        return List.of();
    }

    private List<String> tabCompleteBulkUpdate(List<String> args, int idx, String current) {
        if (idx == 1) {
            return filter(List.of("all", "users", "groups", "confirm"), current);
        }
        if (args.get(1).equalsIgnoreCase("confirm")) {
            return List.of();
        }
        if (idx == 2) {
            return filter(List.of("update", "delete"), current);
        }
        String action = args.get(2).toLowerCase(Locale.ROOT);
        if (!action.equals("update") && !action.equals("delete")) {
            return List.of();
        }
        int constraintStart;
        if (action.equals("update")) {
            if (idx == 3) {
                return filter(List.of("permission", "server", "world"), current);
            }
            if (idx == 4) {
                String field = args.get(3).toLowerCase(Locale.ROOT);
                if (field.equals("server") || field.equals("world")) {
                    List<String> values = platform.collectExtraContexts().get(field);
                    return values == null ? List.of() : filter(values, current);
                }
                return List.of();
            }
            constraintStart = 5;
        } else {
            constraintStart = 3;
        }
        if (idx < constraintStart) {
            return List.of();
        }
        List<String> done = new ArrayList<>();
        for (int i = constraintStart; i < idx; i++) {
            String tok = args.get(i);
            if (!tok.equalsIgnoreCase("--confirm")) {
                done.add(tok);
            }
        }
        if (done.isEmpty()) {
            return filter(List.of("where", "--confirm"), current);
        }
        String last = done.getLast().toLowerCase(Locale.ROOT);
        if (last.equals("where") || last.equals("and")) {
            return filter(List.of("permission", "value", "server", "world"), current);
        }
        int sinceKeyword = 0;
        for (int i = done.size() - 1; i >= 0; i--) {
            String tok = done.get(i).toLowerCase(Locale.ROOT);
            if (tok.equals("where") || tok.equals("and")) {
                break;
            }
            sinceKeyword++;
        }
        return switch (sinceKeyword) {
            case 1 -> filter(List.of("==", "!=", "~~", "!~"), current);
            case 2 -> List.of();
            default -> filter(List.of("and", "permission", "value", "server", "world", "--confirm"), current);
        };
    }

    private List<String> tabCompleteLogArgs(List<String> args, int idx, String current) {
        String sub = args.get(1).toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "userhistory", "user" -> idx == 2
                    ? filter(platform.onlinePlayerNames(), current)
                    : filter(List.of("10", "20", "50"), current);
            case "grouphistory", "group" -> idx == 2
                    ? filter(platform.knownGroupNames(), current)
                    : filter(List.of("10", "20", "50"), current);
            case "trackhistory", "track" -> idx == 2
                    ? filter(platform.knownTrackNames(), current)
                    : filter(List.of("10", "20", "50"), current);
            case "notify" -> filter(List.of("on", "off", "status"), current);
            case "recent" -> filter(List.of("10", "20", "50"), current);
            case "search" -> List.of();
            default -> filter(List.of("20", "50", "targetType=user", "targetType=group", "target=", "actor="), current);
        };
    }

    private List<String> tabCompleteEntitySub(
            boolean isUser, String sub2, boolean canAdmin, boolean canWrite, String current) {
        List<String> out = new ArrayList<>();
        switch (sub2) {
            case "group", "groups", "parent", "parents" -> {
                if (canAdmin) out.add("info");
                if (canWrite) {
                    out.addAll(List.of("add", "addtemp", "accumulate", "replace", "deny",
                            "set", "remove", "removetemp", "settrack", "cleartrack", "clear"));
                    if (isUser) out.add("switchprimarygroup");
                }
            }
            case "permission", "perm", "permissions", "perms", "p" -> {
                if (canAdmin) out.addAll(List.of("info", "check"));
                if (canWrite) out.addAll(List.of("set", "settemp", "unset", "unsettemp", "clear"));
            }
            case "meta", "m" -> {
                if (canAdmin) out.add("info");
                if (canWrite) {
                    out.addAll(List.of("set", "settemp", "unset", "unsettemp",
                            "setprefix", "addprefix", "settempprefix", "addtempprefix", "removeprefix", "removetempprefix",
                            "setsuffix", "addsuffix", "settempsuffix", "addtempsuffix", "removesuffix", "removetempsuffix", "clear"));
                }
            }
            case "prefix", "suffix" -> {
                if (!isUser && canWrite) {
                    out.addAll(List.of("set", "add", "settemp", "addtemp", "remove", "removetemp"));
                }
            }
            case "clear" -> {
                if (canWrite) {
                    out.addAll(List.of("all", "permissions", "parents", "meta"));
                }
            }
            case "promote", "demote" -> {
                if (canWrite) {
                    return filter(platform.knownTrackNames(), current);
                }
            }
            case "clone" -> {
                if (canWrite) {
                    return filter(isUser ? platform.onlinePlayerNames() : platform.knownGroupNames(), current);
                }
            }
            default -> {
            }
        }
        return filter(out, current);
    }

    private List<String> tabCompleteEntityArgs(List<String> args, int idx, String current) {
        String sub2 = args.get(2).toLowerCase(Locale.ROOT);
        String sub3 = args.get(3).toLowerCase(Locale.ROOT);
        boolean isPerm = sub2.equals("permission") || sub2.equals("perm") || sub2.equals("permissions")
                || sub2.equals("perms") || sub2.equals("p");
        boolean isParent = sub2.equals("group") || sub2.equals("groups")
                || sub2.equals("parent") || sub2.equals("parents");
        boolean isMeta = sub2.equals("meta") || sub2.equals("m");
        boolean isAffixShorthand = sub2.equals("prefix") || sub2.equals("suffix");
        boolean isTempMeta = isMeta
                && (sub3.equals("settemp") || sub3.contains("tempprefix") || sub3.contains("tempsuffix"));
        boolean isTempAffixShorthand = isAffixShorthand
                && (sub3.equals("settemp") || sub3.equals("addtemp"));

        if (idx == 4) {
            if (isParent && (sub3.equals("add") || sub3.equals("addtemp") || sub3.equals("accumulate")
                    || sub3.equals("replace") || sub3.equals("deny") || sub3.equals("set")
                    || sub3.equals("remove") || sub3.equals("removetemp") || sub3.equals("switchprimarygroup"))) {
                return filter(platform.knownGroupNames(), current);
            }
            if (isParent && (sub3.equals("settrack") || sub3.equals("cleartrack"))) {
                return filter(platform.knownTrackNames(), current);
            }
            if (isPerm && (sub3.equals("set") || sub3.equals("settemp") || sub3.equals("check")
                    || sub3.equals("unset") || sub3.equals("unsettemp"))) {
                return filter(platform.collectKnownPermissions(), current);
            }
            if (isMeta && (sub3.equals("set") || sub3.equals("settemp")
                    || sub3.equals("unset") || sub3.equals("unsettemp"))) {
                return filter(META_COMMON_KEYS, current);
            }
            boolean affixVerb = (isMeta && (sub3.startsWith("setprefix") || sub3.startsWith("addprefix")
                    || sub3.startsWith("setsuffix") || sub3.startsWith("addsuffix")
                    || sub3.startsWith("removeprefix") || sub3.startsWith("removesuffix")))
                    || (isAffixShorthand && !sub3.equals("info"));
            if (affixVerb) {
                return filter(PRIORITY_HINTS, current);
            }
            return List.of();
        }
        if (idx == 5) {
            if (isParent && sub3.equals("settrack")) {
                return filter(platform.knownGroupNames(), current);
            }
            if (isParent && (sub3.equals("addtemp") || sub3.equals("accumulate")
                    || sub3.equals("replace") || sub3.equals("deny"))) {
                return filter(List.of("30d", "7d", "24h", "1h", "permanent"), current);
            }
            if (isParent && (sub3.equals("add") || sub3.equals("remove")
                    || sub3.equals("removetemp") || sub3.equals("cleartrack"))) {
                return filter(contextKeyHints(), current);
            }
            if (isPerm && (sub3.equals("set") || sub3.equals("settemp"))) {
                return filter(List.of("true", "false"), current);
            }
            if (isPerm && (sub3.equals("unset") || sub3.equals("unsettemp"))) {
                return filter(contextKeyHints(), current);
            }
            if (isTempMeta || isTempAffixShorthand) {
                return filter(List.of("30d", "7d", "24h", "1h"), current);
            }
            return List.of();
        }
        if (idx == 6) {
            if (isParent && (sub3.equals("addtemp") || sub3.equals("accumulate")
                    || sub3.equals("replace") || sub3.equals("deny"))) {
                return filter(List.of("accumulate", "replace", "deny"), current);
            }
            if (isPerm && sub3.equals("settemp")) {
                String tok5 = args.get(5).toLowerCase(Locale.ROOT);
                return (tok5.equals("true") || tok5.equals("false"))
                        ? filter(List.of("30d", "7d", "24h", "1h"), current)
                        : filter(List.of("accumulate", "replace", "deny"), current);
            }
            if (isTempMeta || isTempAffixShorthand) {
                return filter(List.of("30d", "7d", "24h", "1h"), current);
            }
            return List.of();
        }
        if (idx == 7) {
            if (isPerm && sub3.equals("settemp")) {
                return filter(List.of("accumulate", "replace", "deny"), current);
            }
            if (isTempMeta || isTempAffixShorthand) {
                return filter(List.of("accumulate", "replace", "deny"), current);
            }
            return List.of();
        }
        return List.of();
    }

    private List<String> contextKeyHints() {
        List<String> hints = new ArrayList<>();
        platform.collectExtraContexts().forEach((key, values) -> hints.add(key + "="));
        return hints;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private <T> CompletableFuture<T> withOnlineAutoEnsure(
            String target, String actor, Function<String, CompletableFuture<T>> action) {
        return action.apply(target).handle((result, throwable) -> {
            if (throwable == null) {
                return CompletableFuture.completedFuture(result);
            }
            Throwable cause = unwrap(throwable);
            if (cause instanceof ApiException apiEx
                    && apiEx.status() == 404
                    && "user_not_found".equals(apiEx.errorCode())) {
                Optional<CommandPlatform.OnlinePlayerRef> online = platform.findOnlinePlayer(target);
                if (online.isPresent()) {
                    CommandPlatform.OnlinePlayerRef ref = online.get();
                    return api.ensureUser(ref.uuid(), ref.name(), null, false, actor, null)
                            .thenCompose(ignored -> action.apply(ref.uuid().toString()));
                }
            }
            return CompletableFuture.<T>failedFuture(cause);
        }).thenCompose(Function.identity());
    }

    private void sendFmt(Object sender, String legacyText) {
        platform.sendFormatted(sender, legacyText);
    }

    private void sendOk(Object sender, String message) {
        platform.sendFormatted(sender, CommandPlatform.PREFIX + "&a" + message + "&r");
    }

    private void sendWarn(Object sender, String message) {
        platform.sendFormatted(sender, CommandPlatform.PREFIX + "&e" + message + "&r");
    }

    private void sendErr(Object sender, String message) {
        platform.sendFormatted(sender, CommandPlatform.PREFIX + "&c" + message + "&r");
    }

    private void sendCheckLine(Object sender, String permission, String value, String source) {
        String coloredVal = "true".equalsIgnoreCase(value)
                ? "&atrue&r"
                : ("false".equalsIgnoreCase(value) ? "&cfalse&r" : "&7" + value + "&r");
        sendFmt(sender, CommandPlatform.PREFIX + "&f" + permission + " &7= " + coloredVal + " &8(" + source + ")&r");
    }

    private void reportUserMutation(
            Object sender, String target, String summary, MutationResult result, Throwable error) {
        if (error != null) {
            sendErr(sender, "Operation failed for " + target + ": " + formatError(error));
        } else {
            sendOk(sender, summary + " for &e" + target + " &7(rev " + result.revision() + ")&r");
        }
    }

    private void reportMutation(Object sender, String summary, MutationResult result, Throwable error) {
        if (error != null) {
            sendErr(sender, "Operation failed: " + formatError(error));
        } else {
            sendOk(sender, summary + " &7(rev " + result.revision() + ")&r");
        }
    }

    private void sendPermissionInfo(Object sender, String baseCmd, String subject, List<Node> nodes, int requestedPage) {
        int total = nodes.size();
        int totalPages = Math.max(1, (total + INFO_PER_PAGE - 1) / INFO_PER_PAGE);
        int page = Math.min(requestedPage, totalPages);
        sendFmt(sender, CommandPlatform.header(subject + " Permissions (Page " + page + "/" + totalPages + " - " + total + " total)"));
        if (total == 0) {
            sendFmt(sender, "  &7(none)&r");
            sendFmt(sender, CommandPlatform.separator());
            return;
        }
        int start = (page - 1) * INFO_PER_PAGE;
        int end = Math.min(total, start + INFO_PER_PAGE);
        long nowEpoch = Instant.now().getEpochSecond();
        for (int i = start; i < end; i++) {
            Node n = nodes.get(i);
            String sign = n.value() ? "&a+" : "&c-";
            String exp = formatExpirySuffix(n.expiry(), nowEpoch);
            String ctx = n.contexts().isEmpty() ? "" : " &8" + n.contexts() + "&r";
            sendFmt(sender, "  &6• " + sign + " &f" + n.key() + "&r &7= " + CommandPlatform.formatBool(n.value())
                    + (exp.isEmpty() ? "" : "&e" + exp + "&r") + ctx);
        }
        sendFmt(sender, CommandPlatform.separator());
        sendPagination(sender, baseCmd, page, totalPages);
    }

    private void sendParentInfo(Object sender, String subject, List<ParentEntry> parents) {
        sendFmt(sender, CommandPlatform.header(subject + " Parents (" + parents.size() + ")"));
        if (parents.isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
            sendFmt(sender, CommandPlatform.separator());
            return;
        }
        long nowEpoch = Instant.now().getEpochSecond();
        for (ParentEntry p : parents) {
            String exp = p.permanent() ? " &7(permanent)&r" : "&e" + formatExpirySuffix(p.expiry(), nowEpoch) + "&r";
            String ctx = p.contexts().isEmpty() ? "" : " &8" + p.contexts() + "&r";
            sendFmt(sender, "  &6• &e" + p.group() + "&r" + exp + ctx);
        }
        sendFmt(sender, CommandPlatform.separator());
    }

    private void sendUserInfo(Object sender, UserRecord user) {
        long nowEpoch = Instant.now().getEpochSecond();
        sendFmt(sender, CommandPlatform.header("User Info: " + user.username()));
        sendFmt(sender, "&bUUID:&r &7" + user.uuid() + "&r");
        sendFmt(sender, "&bPrimary Group:&r &e" + user.primaryGroup() + "&r");
        sendFmt(sender, CommandPlatform.separator());
        sendFmt(sender, CommandPlatform.subHeader("Parents (" + user.parents().size() + ")"));
        if (user.parents().isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            for (ParentEntry p : user.parents()) {
                String exp = p.permanent() ? "" : "&e" + formatExpirySuffix(p.expiry(), nowEpoch) + "&r";
                String ctx = p.contexts().isEmpty() ? "" : " &8" + p.contexts() + "&r";
                sendFmt(sender, "  &6• &e" + p.group() + "&r" + exp + ctx);
            }
        }
        sendFmt(sender, CommandPlatform.subHeader("Direct Nodes (" + user.nodes().size() + ")"));
        if (user.nodes().isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            int limit = Math.min(user.nodes().size(), 15);
            for (int i = 0; i < limit; i++) {
                Node n = user.nodes().get(i);
                String sign = n.value() ? "&a+" : "&c-";
                String exp = n.expiry() > 0 ? "&e" + formatExpirySuffix(n.expiry(), nowEpoch) + "&r" : "";
                String ctx = n.contexts().isEmpty() ? "" : " &8" + n.contexts() + "&r";
                sendFmt(sender, "  &6• " + sign + " &f" + n.key() + "&r" + exp + ctx);
            }
            if (user.nodes().size() > limit) {
                sendFmt(sender, "  &7... +" + (user.nodes().size() - limit) + " more&r");
            }
        }
        if (!user.prefixes().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Prefixes (" + user.prefixes().size() + ")"));
            for (PriorityMeta pm : user.prefixes()) {
                sendFmt(sender, "  &6• &b(priority " + pm.priority() + ")&r '&f" + pm.value() + "&r'");
            }
        }
        if (!user.suffixes().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Suffixes (" + user.suffixes().size() + ")"));
            for (PriorityMeta pm : user.suffixes()) {
                sendFmt(sender, "  &6• &b(priority " + pm.priority() + ")&r '&f" + pm.value() + "&r'");
            }
        }
        if (!user.meta().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Meta (" + user.meta().size() + ")"));
            for (Map.Entry<String, String> e : user.meta().entrySet()) {
                sendFmt(sender, "  &6• &b" + e.getKey() + " &7= &f" + e.getValue() + "&r");
            }
        }
        sendFmt(sender, CommandPlatform.separator());
    }

    private void sendGroupInfo(Object sender, GroupRecord group) {
        long nowEpoch = Instant.now().getEpochSecond();
        sendFmt(sender, CommandPlatform.header("Group Info: " + group.name()));
        sendFmt(sender, "&bDisplay Name:&r &f" + group.effectiveDisplayName() + "&r");
        sendFmt(sender, "&bWeight:&r &e" + group.weight() + "&r");
        sendFmt(sender, CommandPlatform.separator());
        sendFmt(sender, CommandPlatform.subHeader("Parents (" + group.parents().size() + ")"));
        if (group.parents().isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            for (ParentEntry p : group.parents()) {
                String exp = p.permanent() ? "" : "&e" + formatExpirySuffix(p.expiry(), nowEpoch) + "&r";
                String ctx = p.contexts().isEmpty() ? "" : " &8" + p.contexts() + "&r";
                sendFmt(sender, "  &6• &e" + p.group() + "&r" + exp + ctx);
            }
        }
        sendFmt(sender, CommandPlatform.subHeader("Direct Nodes (" + group.nodes().size() + ")"));
        if (group.nodes().isEmpty()) {
            sendFmt(sender, "  &7(none)&r");
        } else {
            int limit = Math.min(group.nodes().size(), 15);
            for (int i = 0; i < limit; i++) {
                Node n = group.nodes().get(i);
                String sign = n.value() ? "&a+" : "&c-";
                String exp = n.expiry() > 0 ? "&e" + formatExpirySuffix(n.expiry(), nowEpoch) + "&r" : "";
                String ctx = n.contexts().isEmpty() ? "" : " &8" + n.contexts() + "&r";
                sendFmt(sender, "  &6• " + sign + " &f" + n.key() + "&r" + exp + ctx);
            }
            if (group.nodes().size() > limit) {
                sendFmt(sender, "  &7... +" + (group.nodes().size() - limit) + " more&r");
            }
        }
        if (!group.prefixes().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Prefixes (" + group.prefixes().size() + ")"));
            for (PriorityMeta pm : group.prefixes()) {
                sendFmt(sender, "  &6• &b(priority " + pm.priority() + ")&r '&f" + pm.value() + "&r'");
            }
        }
        if (!group.suffixes().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Suffixes (" + group.suffixes().size() + ")"));
            for (PriorityMeta pm : group.suffixes()) {
                sendFmt(sender, "  &6• &b(priority " + pm.priority() + ")&r '&f" + pm.value() + "&r'");
            }
        }
        if (!group.meta().isEmpty()) {
            sendFmt(sender, CommandPlatform.subHeader("Meta (" + group.meta().size() + ")"));
            for (Map.Entry<String, String> e : group.meta().entrySet()) {
                sendFmt(sender, "  &6• &b" + e.getKey() + " &7= &f" + e.getValue() + "&r");
            }
        }
        sendFmt(sender, CommandPlatform.separator());
    }

    private static String formatParents(List<ParentEntry> parents) {
        if (parents.isEmpty()) {
            return "(none)";
        }
        StringJoiner joiner = new StringJoiner(", ");
        for (ParentEntry p : parents) {
            StringBuilder sb = new StringBuilder(p.group());
            if (!p.permanent()) sb.append(" (").append(DurationParser.formatRemaining(p.expiry())).append(")");
            if (!p.contexts().isEmpty()) sb.append(p.contexts());
            joiner.add(sb.toString());
        }
        return joiner.toString();
    }

    private static String formatNodes(List<Node> nodes) {
        if (nodes.isEmpty()) {
            return "(none)";
        }
        StringJoiner joiner = new StringJoiner(", ");
        int limit = Math.min(nodes.size(), 15);
        for (int i = 0; i < limit; i++) {
            Node n = nodes.get(i);
            StringBuilder sb = new StringBuilder(n.key()).append("=").append(n.value());
            if (n.expiry() > 0) sb.append(" (").append(DurationParser.formatRemaining(n.expiry())).append(")");
            if (!n.contexts().isEmpty()) sb.append(n.contexts());
            joiner.add(sb.toString());
        }
        if (nodes.size() > limit) {
            joiner.add("... +" + (nodes.size() - limit) + " more");
        }
        return joiner.toString();
    }

    private static String formatAffixes(List<PriorityMeta> affixes) {
        StringJoiner joiner = new StringJoiner(", ");
        for (PriorityMeta pm : affixes) {
            joiner.add("[" + pm.priority() + "]='" + pm.value() + "'");
        }
        return joiner.toString();
    }

    private static String formatExpirySuffix(long expiry, long nowEpoch) {
        if (expiry <= 0) {
            return "";
        }
        long rem = expiry - nowEpoch;
        return rem > 0 ? " (expires in " + DurationParser.formatDuration(rem) + ")" : " (expired)";
    }

    /** True when sender holds admin or any of the listed permission nodes. */
    private boolean hasAnyNode(Object sender, String... nodes) {
        if (platform.hasAdminPermission(sender)) {
            return true;
        }
        for (String node : nodes) {
            if ("stonyperms.write".equals(node)) {
                if (platform.hasWritePermission(sender)) {
                    return true;
                }
            } else if (platform.hasPermission(sender, node)) {
                return true;
            }
        }
        return false;
    }

    private boolean requireNode(Object sender, String... nodes) {
        if (hasAnyNode(sender, nodes)) {
            return true;
        }
        sendErr(sender, "You do not have permission (requires " + String.join(" or ", nodes) + ").");
        return false;
    }

    /** Permission-node check for mutating commands: node/admin must pass and write tier must be enabled. */
    private boolean requireWriteNode(Object sender, String... nodes) {
        if (!requireNode(sender, nodes)) {
            return false;
        }
        if (!api.isWriteEnabled()) {
            sendErr(sender, writeDisabledMessage());
            return false;
        }
        return true;
    }

    private boolean requireWrite(Object sender) {
        if (!platform.hasWritePermission(sender)) {
            sendErr(sender, "You do not have permission (requires stonyperms.write).");
            return false;
        }
        if (!api.isWriteEnabled()) {
            sendErr(sender, writeDisabledMessage());
            return false;
        }
        return true;
    }

    private String writeDisabledMessage() {
        if (!api.isStandalone()) {
            return "StonyPerms writes are disabled on this server (write.enabled=false). "
                    + "Run /spg (Gate) or /spv (Velocity) on your proxy, or enable write_enabled.";
        }
        return "StonyPerms writes are disabled on this server (write.enabled=false).";
    }

    private void handleEditor(Object sender, String label, String targetType, String target, String filter) {
        if (!requireWriteNode(sender, "stonyperms.editor", "stonyperms.write")) {
            return;
        }
        String actor = platform.actorName(sender);
        List<String> known = platform.collectKnownPermissions();
        Map<String, List<String>> extraContexts = platform.collectExtraContexts();
        api.createEditorSession(actor, label, targetType, target, filter, known, extraContexts)
                .whenComplete((EditorSessionResult res, Throwable err) -> {
                    if (err != null) {
                        sendErr(sender, "Failed to open web editor: " + formatError(err));
                        return;
                    }
                    platform.sendUrlMessage(sender, CommandPlatform.PREFIX + "&aWeb Editor link:&r", "Open Web Editor", res.url(),
                            "Click to open StonyPermsWeb in your browser");
                    if (!res.liveSave()) {
                        sendFmt(sender, "&7After saving in the browser, run &b/" + label + " applyedits <code>&r");
                    }
                });
    }

    private void handleApplyEdits(Object sender, String label, List<String> args) {
        if (args.size() < 2) {
            sendErr(sender, "Usage: /" + label + " applyedits <code|file <name>>");
            return;
        }
        boolean fromFile = "file".equalsIgnoreCase(args.get(1));
        if (fromFile && args.size() < 3) {
            sendErr(sender, "Usage: /" + label + " applyedits file <name>");
            return;
        }
        String actor = platform.actorName(sender);
        CompletionStage<EditorApplyResult> pending = fromFile
                ? api.applyEditorEditFile(args.get(2), actor)
                : api.applyEditorEdits(args.get(1), actor);
        pending.whenComplete((EditorApplyResult res, Throwable err) -> {
            if (err != null) {
                sendErr(sender, "Failed to apply edits: " + formatError(err));
                return;
            }
            sendOk(sender, String.format(
                    "Applied web edits &7(rev #%d)&a: &f%d groups (-%d), %d tracks (-%d), %d users (-%d)&r",
                    res.revision(), res.groupsUpdated(), res.groupsDeleted(),
                    res.tracksUpdated(), res.tracksDeleted(), res.usersUpdated(), res.usersDeleted()));
        });
    }

    private void handleTree(Object sender, String label, List<String> args) {
        String rootPrefix = args.size() >= 2 ? args.get(1) : ".";
        String targetPlayer = args.size() >= 3 ? args.get(2) : null;
        Map<String, String> contexts = Map.of();
        if (targetPlayer != null && !targetPlayer.isBlank()) {
            Optional<CommandPlatform.OnlinePlayerRef> online = platform.findOnlinePlayer(targetPlayer);
            contexts = online.map(ref -> ref.contexts().isEmpty() ? platform.defaultContexts() : ref.contexts())
                    .orElseGet(platform::defaultContexts);
        }
        String actor = platform.actorName(sender);
        api.createTreeSession(rootPrefix, actor, label, platform.collectKnownPermissions(), targetPlayer, contexts)
                .whenComplete((TreeSessionResult res, Throwable err) -> {
                    if (err != null) {
                        sendErr(sender, "Failed to generate permission tree: " + formatError(err));
                        return;
                    }
                    String targetNote = (targetPlayer != null && !targetPlayer.isBlank()) ? " for &e" + targetPlayer + "&a" : "";
                    platform.sendUrlMessage(sender,
                            CommandPlatform.PREFIX + "&aPermission tree" + targetNote + " (&e" + res.count() + "&a nodes):&r",
                            "Open Permission Tree",
                            res.url(),
                            "Click to open Permission Tree Viewer");
                });
    }

    private void handleVerbose(Object sender, String label, List<String> args) {
        String sub = args.size() >= 2 ? args.get(1).toLowerCase(Locale.ROOT) : "paste";
        String actor = platform.actorName(sender);
        if (api.isStandalone()) {
            if (sub.equals("record") || sub.equals("on") || sub.equals("start")) {
                String targetFilter = null;
                String queryFilter = null;
                if (args.size() >= 4) {
                    targetFilter = args.get(2);
                    queryFilter = joinArgs(args, 3);
                } else if (args.size() == 3) {
                    String single = args.get(2);
                    if (single.indexOf('.') >= 0 || single.indexOf('*') >= 0
                            || single.indexOf('{') >= 0 || single.startsWith("r=")) {
                        queryFilter = single;
                    } else {
                        targetFilter = single;
                    }
                }
                String tf = targetFilter;
                String qf = queryFilter;
                api.startVerboseRecording(actor, tf, qf).whenComplete((v, err) -> {
                    if (err != null) {
                        sendErr(sender, "Failed to start verbose recording: " + formatError(err));
                    } else {
                        sendOk(sender, "Started verbose check recording"
                                + (tf != null ? " for &e" + tf + "&a" : "")
                                + (qf != null ? " &7(filter=" + qf + ")&a" : "") + ".");
                    }
                });
                return;
            }
            if (sub.equals("stop") || sub.equals("off")) {
                api.stopVerboseRecording().whenComplete((count, err) -> {
                    if (err != null) {
                        sendErr(sender, "Failed to stop verbose recording: " + formatError(err));
                    } else {
                        sendOk(sender, "Stopped verbose recording (&e" + count
                                + "&a checks captured). Run &b/" + label + " verbose paste&a to inspect online.");
                    }
                });
                return;
            }
        }
        if (!sub.equals("paste") && !sub.equals("upload")) {
            sendErrorWithHint(sender, label, api.isStandalone()
                            ? "Usage: /" + label + " verbose <record [player] [filter]|stop|paste>"
                            : "Usage: /" + label + " verbose paste (start Gate verbose capture via /sp verbose record on the proxy)",
                    "general", VERBOSE_EXAMPLES);
            return;
        }
        api.createVerboseSession(actor, label).whenComplete((VerboseSessionResult res, Throwable err) -> {
            if (err != null) {
                sendErr(sender, "Failed to upload verbose log: " + formatError(err));
                return;
            }
            platform.sendUrlMessage(sender,
                    CommandPlatform.PREFIX + "&aVerbose log (&e" + res.count() + "&a checks):&r",
                    "Open Verbose Viewer",
                    res.url(),
                    "Click to inspect verbose checks in StonyPermsWeb");
        });
    }

    private void handleExport(Object sender, String label, List<String> args) {
        if (!api.isStandalone()) {
            sendErr(sender, "Export requires standalone mode (bridge mode stores data on Gate/Velocity).");
            return;
        }
        if (args.size() < 2) {
            sendErrorWithHint(sender, label, "Usage: /" + label + " export <filename.json|filename.json.gz>",
                    "editor", EXPORT_EXAMPLES);
            return;
        }
        String actor = platform.actorName(sender);
        api.exportToFile(args.get(1), actor).whenComplete((ExportResult res, Throwable err) -> {
            if (err != null) {
                sendErr(sender, "Export failed: " + formatError(err));
                return;
            }
            sendOk(sender, String.format(
                    "Exported &e%d&a groups, &e%d&a tracks, &e%d&a users to &f%s&a.",
                    res.groups(), res.tracks(), res.users(), res.filename()));
        });
    }

    private void handleImport(Object sender, String label, List<String> args) {
        if (!api.isStandalone()) {
            sendErr(sender, "Import requires standalone mode (bridge mode stores data on Gate/Velocity).");
            return;
        }
        if (args.size() < 2) {
            sendErrorWithHint(sender, label, "Usage: /" + label + " import [luckperms] <filename> [--replace]",
                    "editor", IMPORT_EXAMPLES);
            return;
        }
        boolean replace = false;
        String forcedFormat = "";
        String filename = "";
        for (int i = 1; i < args.size(); i++) {
            String tok = args.get(i);
            if ("--replace".equalsIgnoreCase(tok)) {
                replace = true;
            } else if (filename.isEmpty() && forcedFormat.isEmpty()
                    && ("luckperms".equalsIgnoreCase(tok) || "lp".equalsIgnoreCase(tok))) {
                forcedFormat = "luckperms";
            } else if (filename.isEmpty()) {
                filename = tok;
            }
        }
        if (filename.isEmpty()) {
            sendErrorWithHint(sender, label, "Usage: /" + label + " import [luckperms] <filename> [--replace]",
                    "editor", IMPORT_EXAMPLES);
            return;
        }
        String actor = platform.actorName(sender);
        api.importFromFile(filename, forcedFormat, replace, actor).whenComplete((ImportResult res, Throwable err) -> {
            if (err != null) {
                sendErr(sender, "Import failed: " + formatError(err));
                return;
            }
            String fmt = (res.format() != null && !res.format().isEmpty() && !"stonyperms".equals(res.format()))
                    ? "format=" + res.format() + ", " : "";
            sendOk(sender, String.format(
                    "Imported &e%d&a groups, &e%d&a tracks, &e%d&a users from &f%s&a &7(%sreplace=%s, rev=%d)&r.",
                    res.groups(), res.tracks(), res.users(), res.filename(), fmt, res.replaced(), res.revision()));
        });
    }

    // -------------------------------------------------------------------------
    // Rich help system (pages 1..4 + 9 named topics), pagination, error hints
    // -------------------------------------------------------------------------

    private static final List<String> HELP_TOPIC_KEYS =
            List.of("general", "user", "group", "track", "meta", "bulkupdate", "editor", "log", "contexts");

    private static final List<String> HELP_SUGGESTIONS = List.of(
            "1", "2", "3", "4", "general", "user", "group", "track", "meta", "bulkupdate", "editor", "log", "contexts");

    private static final List<String> BULK_EXAMPLES = List.of(
            "bulkupdate groups update server survival where server == lobby",
            "bulkupdate all delete where permission ~~ oldplugin.*");

    private static final List<String> PERM_EXAMPLES = List.of(
            "user Steve permission settemp fly.use true 1h",
            "group vip permission settemp kit.vip true 7d accumulate server=survival");

    private static final List<String> PARENT_EXAMPLES = List.of(
            "user Steve parent addtemp vip 30d",
            "user Steve parent addtemp vip 7d accumulate server=lobby");

    private static final List<String> TRACK_EXAMPLES = List.of(
            "user Steve parent settrack staff mod",
            "user Steve parent settrack donors vip server=survival");

    private static final List<String> META_EXAMPLES = List.of(
            "group vip meta setprefix 100 \"&a[VIP] \"",
            "user Steve meta addtempprefix 200 \"&e[EVENT] \" 2h replace");

    private static final List<String> EXPORT_EXAMPLES = List.of(
            "export backup.json",
            "export backup.json.gz");

    private static final List<String> IMPORT_EXAMPLES = List.of(
            "import luckperms lp-export.json.gz --replace",
            "import backup.json");

    private static final List<String> VERBOSE_EXAMPLES = List.of(
            "verbose record Steve fly.*",
            "verbose paste");

    /** One help entry line: display syntax, click/insert command, description, and run-on-click flag. */
    private record HelpEntry(String syntax, String command, String description, boolean executeOnClick) {
    }

    /** Rendered help content for one page or topic. */
    private record HelpContent(String title, int page, List<HelpEntry> entries, List<String> tips, List<String> examples) {
    }

    /** Resolves a raw help argument to a canonical topic key, or null when unknown. */
    private static String resolveHelpTopic(String raw) {
        String topic = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (topic) {
            case "", "1", "general", "gen", "overview" -> "general";
            case "2", "user", "users", "u" -> "user";
            case "3", "group", "groups", "g" -> "group";
            case "4", "track", "tracks", "t" -> "track";
            case "meta", "affix", "affixes", "prefix", "suffix", "m" -> "meta";
            case "bulkupdate", "bulk", "bu" -> "bulkupdate";
            case "editor", "ed", "web", "applyedits", "tree" -> "editor";
            case "log", "logs", "history", "audit" -> "log";
            case "contexts", "context", "ctx", "duration", "temp" -> "contexts";
            default -> null;
        };
    }

    private static String helpTopicChipLabel(String key) {
        return switch (key) {
            case "bulkupdate" -> "bulk";
            case "contexts" -> "ctx";
            default -> key;
        };
    }

    /**
     * Sends the rich help system: numeric pages 1..4 (general/user/group/track) plus the named
     * topics meta, bulkupdate, editor, log, and contexts. Players receive clickable command lines,
     * a topic chip strip, and a pagination footer; console receives clean bracket-free plain text
     * through the {@link CommandPlatform} plain-text fallbacks.
     */
    void sendHelp(Object sender, String label, List<String> args) {
        String raw = args.size() >= 2 ? args.get(1) : "";
        String topic = resolveHelpTopic(raw);
        if (topic == null) {
            String trimmed = raw == null ? "" : raw.trim();
            sendErr(sender, "Unknown help topic '" + trimmed + "'. Valid topics: "
                    + String.join(", ", HELP_TOPIC_KEYS) + " (or pages 1-4).");
            platform.sendButtonRow(sender, "",
                    List.of(CommandPlatform.ChatButton.run(
                            "[Help Index]", "/" + label + " help", "Open the help index")),
                    "See: /" + label + " help");
            return;
        }
        HelpContent content = helpContent(label, topic);
        String headerTitle = content.page() > 0
                ? "StonyPerms Help: " + content.title() + " (Page " + content.page() + "/4)"
                : "StonyPerms Help: " + content.title();
        sendFmt(sender, CommandPlatform.header(headerTitle));
        for (HelpEntry entry : content.entries()) {
            platform.sendCommandLine(sender, entry.syntax(), entry.command(), entry.description(), entry.executeOnClick());
        }
        if (!content.tips().isEmpty()) {
            sendFmt(sender, CommandPlatform.separator());
            for (String tip : content.tips()) {
                sendFmt(sender, "  &7" + tip + "&r");
            }
        }
        if (!content.examples().isEmpty()) {
            sendFmt(sender, CommandPlatform.separator());
            sendFmt(sender, CommandPlatform.subHeader("Examples"));
            for (String example : content.examples()) {
                String command = "/" + label + " " + example;
                platform.sendCommandLine(sender, command, command, "", false);
            }
        }
        sendFmt(sender, CommandPlatform.separator());
        sendTopicStrip(sender, label, topic);
        if (content.page() > 0) {
            String baseCmd = "/" + label + " help";
            platform.sendButtonRow(sender, "",
                    buildPaginationButtons(baseCmd, content.page(), 4),
                    paginationFallback(baseCmd, content.page(), 4));
        }
    }

    private void sendTopicStrip(Object sender, String label, String currentTopic) {
        List<CommandPlatform.ChatButton> chips = new ArrayList<>(HELP_TOPIC_KEYS.size());
        for (String key : HELP_TOPIC_KEYS) {
            String chipLabel = "[" + helpTopicChipLabel(key) + "]";
            if (key.equals(currentTopic)) {
                chips.add(CommandPlatform.ChatButton.disabled(chipLabel, true));
            } else {
                chips.add(CommandPlatform.ChatButton.run(
                        chipLabel, "/" + label + " help " + key, "Open help topic '" + key + "'"));
            }
        }
        platform.sendButtonRow(sender, "&7Topics:&r", chips, "Topics: " + String.join(", ", HELP_TOPIC_KEYS));
    }

    /** Builds the pagination footer buttons; uses a compact window when {@code totalPages > 7}. */
    static List<CommandPlatform.ChatButton> buildPaginationButtons(String baseCmd, int page, int totalPages) {
        int safeTotal = Math.max(1, totalPages);
        int safePage = Math.min(Math.max(1, page), safeTotal);
        List<CommandPlatform.ChatButton> buttons = new ArrayList<>();
        buttons.add(safePage > 1
                ? CommandPlatform.ChatButton.run("[◀ Prev]", baseCmd + " " + (safePage - 1), "Go to page " + (safePage - 1))
                : CommandPlatform.ChatButton.disabled("[◀ Prev]", false));
        if (safeTotal <= 7) {
            for (int p = 1; p <= safeTotal; p++) {
                buttons.add(paginationPageButton(baseCmd, p, safePage));
            }
        } else {
            buttons.add(paginationPageButton(baseCmd, 1, safePage));
            if (safePage > 3) {
                buttons.add(CommandPlatform.ChatButton.disabled("...", false));
            }
            int start = Math.max(2, safePage - 1);
            int end = Math.min(safeTotal - 1, safePage + 1);
            for (int p = start; p <= end; p++) {
                buttons.add(paginationPageButton(baseCmd, p, safePage));
            }
            if (safePage < safeTotal - 2) {
                buttons.add(CommandPlatform.ChatButton.disabled("...", false));
            }
            buttons.add(paginationPageButton(baseCmd, safeTotal, safePage));
        }
        buttons.add(safePage < safeTotal
                ? CommandPlatform.ChatButton.run("[Next ▶]", baseCmd + " " + (safePage + 1), "Go to page " + (safePage + 1))
                : CommandPlatform.ChatButton.disabled("[Next ▶]", false));
        return buttons;
    }

    private static CommandPlatform.ChatButton paginationPageButton(String baseCmd, int page, int current) {
        String label = "[" + page + "]";
        return page == current
                ? CommandPlatform.ChatButton.disabled(label, true)
                : CommandPlatform.ChatButton.run(label, baseCmd + " " + page, "Go to page " + page);
    }

    /** Plain console fallback for a pagination footer. */
    static String paginationFallback(String baseCmd, int page, int totalPages) {
        return "Page " + page + "/" + totalPages
                + (page < totalPages ? " - run " + baseCmd + " " + (page + 1) + " for next page." : "");
    }

    /** Sends a pagination footer only when more than one page exists. */
    private void sendPagination(Object sender, String baseCmd, int page, int totalPages) {
        if (totalPages <= 1) {
            return;
        }
        platform.sendButtonRow(sender, "", buildPaginationButtons(baseCmd, page, totalPages),
                paginationFallback(baseCmd, page, totalPages));
    }

    /**
     * Sends an error line followed by clickable example suggestions and a help-topic chip for
     * players, or plain {@code Try:} / {@code See:} lines for console. The primary error message
     * is always sent first so existing output-substring assertions keep matching.
     */
    void sendErrorWithHint(Object sender, String label, String errorMsg, String helpTopic, List<String> examples) {
        sendErr(sender, errorMsg);
        if (examples != null) {
            for (String example : examples) {
                String command = "/" + label + " " + example;
                platform.sendCommandLine(sender, "Try: " + command, command, "", false);
            }
        }
        String helpCommand = "/" + label + " help " + helpTopic;
        platform.sendButtonRow(sender, "",
                List.of(CommandPlatform.ChatButton.run(
                        "[Help: " + helpTopic + "]", helpCommand, "Open help topic '" + helpTopic + "'")),
                "  See: " + helpCommand);
    }

    private static HelpEntry entry(String label, String syntax, String description) {
        String display = "/" + label + " " + syntax;
        return new HelpEntry(display, display, description, false);
    }

    private static HelpEntry runEntry(String label, String syntax, String description) {
        String command = "/" + label + " " + syntax;
        return new HelpEntry(command, command, description, true);
    }

    private HelpContent helpContent(String label, String topic) {
        return switch (topic) {
            case "general" -> new HelpContent("General", 1, List.of(
                    runEntry(label, "info", "Show system stats, mode, and write state"),
                    runEntry(label, "health", "Check local store or hub health and revision"),
                    runEntry(label, "listgroups", "List all groups with weights"),
                    runEntry(label, "listtracks", "List all tracks and their group order"),
                    entry(label, "user <player> [info|permission|parent|meta|promote|demote|...]",
                            "Manage a player's permissions, parents, meta, and tracks"),
                    entry(label, "group <name> [info|permission|parent|meta|rename|clone|...]",
                            "Manage a group's permissions, parents, meta, and members"),
                    entry(label, "track <name> [info|create|set|append|insert|remove|...]",
                            "Manage promotion tracks"),
                    entry(label, "check <player> <permission>", "Authoritative permission check against live data"),
                    entry(label, "search <query>", "Search permission nodes across users and groups"),
                    entry(label, "verbose [record|stop|paste]", "Record and inspect permission checks"),
                    entry(label, "editor [filter]", "Open the web editor for users, groups, and tracks"),
                    entry(label, "tree [root] [player]", "Open the permission tree viewer"),
                    entry(label, "sync | networksync", "Reload authoritative storage and refresh connected backends"),
                    entry(label, "reload [remote]", "Reload permission data/caches only (remote asks the hub)"),
                    entry(label, "reloadconfig", "Re-read config, apply safe changes, then reload data")),
                    List.of(),
                    List.of());
            case "user" -> new HelpContent("Users", 2, List.of(
                    entry(label, "user <player> info", "Show a player's effective permissions, parents, and meta"),
                    entry(label, "user <player> permission [info|set|settemp|unset|unsettemp|check|clear]",
                            "Manage a player's permission nodes (aliases: perm, perms, p)"),
                    entry(label, "user <player> parent [info|add|addtemp|set|remove|settrack|cleartrack|switchprimarygroup]",
                            "Manage a player's group parents and track positions"),
                    entry(label, "user <player> meta [info|set|settemp|unset|unsettemp|setprefix|addprefix|...|clear]",
                            "Manage a player's meta entries, prefixes, and suffixes"),
                    entry(label, "user <player> promote <track>", "Move a player up one track position"),
                    entry(label, "user <player> demote <track>", "Move a player down one track position"),
                    entry(label, "user <player> showtracks", "Show which tracks the player is on"),
                    entry(label, "user <player> primarygroup <group>", "Set the player's primary group"),
                    entry(label, "user <player> clone <targetUser>", "Copy all data to another player"),
                    entry(label, "user <player> clear [all|permissions|parents|meta]", "Clear player data"),
                    entry(label, "user <player> editor", "Open the web editor scoped to this player")),
                    List.of(),
                    List.of("user Steve permission settemp fly.use true 1h server=survival",
                            "user Steve parent addtemp vip 30d"));
            case "group" -> new HelpContent("Groups", 3, List.of(
                    runEntry(label, "group list", "List all groups (alias of listgroups)"),
                    entry(label, "group <name> info", "Show a group's weight, parents, nodes, and meta"),
                    entry(label, "group <name> create [weight] [displayName]", "Create a new group"),
                    entry(label, "group <name> delete", "Delete a group"),
                    entry(label, "group <name> setweight <weight>", "Update the group inheritance weight"),
                    entry(label, "group <name> setdisplayname <name>", "Update the chat display name"),
                    entry(label, "group <name> permission [info|set|settemp|unset|unsettemp|check|clear]",
                            "Manage the group's permission nodes (aliases: perm, perms, p)"),
                    entry(label, "group <name> parent [info|add|addtemp|set|remove|settrack|cleartrack]",
                            "Manage the group's parents and track positions"),
                    entry(label, "group <name> meta [info|set|settemp|unset|unsettemp|setprefix|addprefix|...|clear]",
                            "Manage the group's meta entries, prefixes, and suffixes"),
                    entry(label, "group <name> rename <newName>", "Rename a group"),
                    entry(label, "group <name> clone <newName>", "Clone a group"),
                    entry(label, "group <name> listmembers", "List members of a group"),
                    entry(label, "group <name> showtracks", "Show which tracks contain this group"),
                    entry(label, "group <name> clear [all|permissions|parents|meta|prefixes|suffixes]", "Clear group data"),
                    entry(label, "group <name> editor", "Open the web editor scoped to this group")),
                    List.of(),
                    List.of("group vip permission set kit.vip true",
                            "group vip meta setprefix 100 \"&a[VIP] \""));
            case "track" -> new HelpContent("Tracks", 4, List.of(
                    runEntry(label, "track list", "List all tracks (alias of listtracks)"),
                    entry(label, "track <name> info", "Show a track's group order"),
                    entry(label, "track <name> create [group1 group2 ...]", "Create a promotion track"),
                    entry(label, "track <name> delete", "Delete a track"),
                    entry(label, "track <name> set <group1> [group2 ...]", "Replace the track's group order"),
                    entry(label, "track <name> append <group>", "Add a group to the end of the track"),
                    entry(label, "track <name> insert <group> <position>", "Insert a group at a 1-based position"),
                    entry(label, "track <name> remove <group>", "Remove a group from the track"),
                    entry(label, "track <name> rename <newName>", "Rename a track"),
                    entry(label, "track <name> clone <newName>", "Clone a track"),
                    entry(label, "track <name> clear", "Empty a track"),
                    entry(label, "track <name> editor", "Open the web editor scoped to this track"),
                    entry(label, "log trackhistory <name>", "Audit history for a track (see help log)")),
                    List.of(),
                    List.of("track ranks append vip", "user Steve parent settrack ranks vip"));
            case "meta" -> new HelpContent("Meta & Affixes", 0, List.of(
                    entry(label, "user <player> meta info | group <name> meta info",
                            "Show prefixes, suffixes, and meta entries"),
                    entry(label, "meta set <key> <value> [contexts...]", "Set a permanent meta entry"),
                    entry(label, "meta settemp <key> <value> <duration> [accumulate|replace|deny] [contexts...]",
                            "Set a temporary meta entry"),
                    entry(label, "meta unset|unsettemp <key> [contexts...]", "Remove a meta entry"),
                    entry(label, "meta setprefix|addprefix <priority> <value> [contexts...]",
                            "Replace (set) or stack (add) a prefix"),
                    entry(label, "meta settempprefix|addtempprefix <priority> <value> <duration> [modifier]",
                            "Temporary prefix variants"),
                    entry(label, "meta removeprefix|removetempprefix <priority> [value]", "Remove prefixes"),
                    entry(label, "meta setsuffix|addsuffix|settempsuffix|addtempsuffix|removesuffix|removetempsuffix ...",
                            "Suffix equivalents of every prefix verb"),
                    entry(label, "group <name> prefix|suffix set|add|settemp|addtemp|remove|removetemp <priority> <value> ...",
                            "Group prefix/suffix shorthand")),
                    List.of("set* replaces existing affixes; add* stacks a new one at the same priority.",
                            "Higher priority wins; use 10/50/100/500 bands.",
                            "Temporary affixes need a positive duration (e.g. 2h, 7d) and an optional modifier."),
                    List.of("group vip meta setprefix 100 \"&a[VIP] \"",
                            "user Steve meta addtempprefix 200 \"&e[EVENT] \" 2h replace",
                            "group vip prefix set 50 \"&6[VIP] \""));
            case "bulkupdate" -> new HelpContent("Bulk Update", 0, List.of(
                    entry(label, "bulkupdate <all|users|groups> update <permission|server|world> <value> [where <field> <==|!=|~~|!~> <pattern>...] [--confirm]",
                            "Bulk-update matching nodes"),
                    entry(label, "bulkupdate <all|users|groups> delete [where <field> <==|!=|~~|!~> <pattern>...] [--confirm]",
                            "Bulk-delete matching nodes"),
                    entry(label, "bulkupdate confirm <code>", "Apply a previewed bulk update within 60s")),
                    List.of("Preview first, then run 'bulkupdate confirm <code>' within 60s, or append --confirm to apply immediately.",
                            "Operators: == exact, != not-equal, ~~ contains, !~ not-contains.",
                            "Chain constraints with 'where a == x and b ~~ y' (the 'and' keyword is optional)."),
                    List.of("bulkupdate groups update server survival where server == lobby",
                            "bulkupdate all delete where permission ~~ oldplugin.*",
                            "bulkupdate users update world nether where world ~~ old --confirm"));
            case "editor" -> new HelpContent("Web Editor", 0, List.of(
                    entry(label, "editor [filter]", "Open the web editor for all data"),
                    entry(label, "user <player> editor | group <name> editor | track <name> editor",
                            "Open the web editor scoped to one entity"),
                    entry(label, "applyedits <code>", "Apply portable web editor edits by code"),
                    entry(label, "applyedits file <name>", "Apply edits from a .spedit file in the imports directory"),
                    entry(label, "tree [root] [player]", "Open the permission tree viewer")),
                    List.of("Live-save mode writes through the API as you edit; portable mode (#data=sp1_...) produces a zero-knowledge URL.",
                            "Standalone servers store edits locally; bridge mode stores them on the Gate/Velocity hub."),
                    List.of("editor fly.*", "applyedits file batch"));
            case "log" -> new HelpContent("Audit Log", 0, List.of(
                    entry(label, "log recent [limit]", "Show the most recent audit entries"),
                    entry(label, "log search <query> [limit]", "Search audit entries by actor/target/action"),
                    entry(label, "log userhistory <user> [limit]", "Audit history for one user"),
                    entry(label, "log grouphistory <group> [limit]", "Audit history for one group"),
                    entry(label, "log trackhistory <track> [limit]", "Audit history for one track"),
                    entry(label, "log notify <on|off>", "Acknowledge the audit notify mode"),
                    entry(label, "log type=<user|group|track> target=<name> actor=<name> limit=<n>",
                            "Filter audit entries with key=value pairs")),
                    List.of(),
                    List.of("log userhistory Steve 50", "log search setprefix"));
            case "contexts" -> new HelpContent("Contexts & Durations", 0, List.of(
                    entry(label, "permission settemp <key> <value> <duration> [accumulate|replace|deny] [key=value...]",
                            "Temporary permission nodes"),
                    entry(label, "parent addtemp <group> <duration> [modifier] [key=value...]",
                            "Temporary group parents"),
                    entry(label, "meta settemp|settempprefix|settempsuffix <...> <duration> [modifier] [key=value...]",
                            "Temporary meta and affixes")),
                    List.of("Durations: 10m, 1h, 7d, 30d12h, 1y, or 'permanent'/'perm' (capped at 10 years).",
                            "Modifiers: accumulate adds time, replace overwrites, deny blocks shorter-lived overrides.",
                            "Contexts are key=value pairs (lowercase keys, up to 16 pairs, 128-byte values), e.g. server=survival."),
                    List.of("user Steve permission settemp fly.use true 1h server=lobby",
                            "group vip parent addtemp mod 30d accumulate server=survival",
                            "user Steve meta settempprefix 100 \"&e[EVENT] \" 2h replace"));
            default -> new HelpContent("General", 1, List.of(), List.of(), List.of());
        };
    }

    private static boolean isModifierToken(String tok) {
        return tok != null && MODIFIERS.contains(tok.toLowerCase(Locale.ROOT));
    }

    private static ParentMode resolveParentMode(String sub, String modifier) {
        ParentMode base = switch (sub) {
            case "set" -> ParentMode.SET;
            case "accumulate" -> ParentMode.ACCUMULATE;
            case "replace" -> ParentMode.REPLACE;
            case "deny" -> ParentMode.DENY;
            default -> ParentMode.ADD;
        };
        if (modifier == null) {
            return base;
        }
        ParentMode fromMod = switch (modifier) {
            case "accumulate" -> ParentMode.ACCUMULATE;
            case "replace" -> ParentMode.REPLACE;
            case "deny" -> ParentMode.DENY;
            default -> base;
        };
        if (base == ParentMode.ADD || base == fromMod) {
            return fromMod;
        }
        throw new IllegalArgumentException("Conflicting modifier '" + modifier + "' for parent '" + sub + "'");
    }

    private static DurationModifierContexts parseDurationModifierContexts(
            List<String> args, int startIdx, boolean requirePositiveDuration) {
        long durationSeconds = 0L;
        String modifier = null;
        int idx = startIdx;
        if (idx < args.size() && !ContextParser.isContextToken(args.get(idx)) && !isModifierToken(args.get(idx))) {
            durationSeconds = DurationParser.parseDurationSeconds(args.get(idx));
            idx++;
        }
        if (requirePositiveDuration && durationSeconds <= 0L) {
            throw new IllegalArgumentException("A positive duration is required (e.g. 30d, 1h)");
        }
        if (idx < args.size() && isModifierToken(args.get(idx))) {
            modifier = args.get(idx).toLowerCase(Locale.ROOT);
            idx++;
        }
        int end = args.size();
        if (modifier == null && end > idx && isModifierToken(args.get(end - 1))) {
            modifier = args.get(end - 1).toLowerCase(Locale.ROOT);
            end--;
        }
        Map<String, String> contexts = ContextParser.parseTrailing(args.subList(0, end), idx);
        return new DurationModifierContexts(durationSeconds, modifier, contexts);
    }

    private static PermArgs parsePermArgs(List<String> args, int startIdx, boolean requirePositiveDuration) {
        boolean value = true;
        boolean parsedBool = false;
        int idx = startIdx;
        if (idx < args.size()) {
            String tok = args.get(idx).toLowerCase(Locale.ROOT);
            if (tok.equals("true") || tok.equals("false")) {
                value = Boolean.parseBoolean(tok);
                parsedBool = true;
                idx++;
            }
        }
        try {
            DurationModifierContexts dc = parseDurationModifierContexts(args, idx, requirePositiveDuration);
            return new PermArgs(value, dc.durationSeconds, dc.modifier, dc.contexts);
        } catch (IllegalArgumentException err) {
            if (!parsedBool && idx < args.size()
                    && !ContextParser.isContextToken(args.get(idx))
                    && !isModifierToken(args.get(idx))
                    && err.getMessage() != null
                    && err.getMessage().startsWith("Invalid duration")) {
                throw new IllegalArgumentException(
                        "Invalid value or duration '" + args.get(idx)
                                + "': expected true, false, or a duration like 30m, 1h, 7d");
            }
            throw err;
        }
    }

    private static MetaSetArgs parseMetaSetArgs(List<String> args, int keyIdx) {
        String key = args.get(keyIdx);
        int valueStart = keyIdx + 1;
        int ctxStart = args.size();
        while (ctxStart > valueStart + 1 && ContextParser.isContextToken(args.get(ctxStart - 1))) {
            ctxStart--;
        }
        String value = joinArgs(args.subList(0, ctxStart), valueStart);
        Map<String, String> contexts = ContextParser.parseTrailing(args, ctxStart);
        return new MetaSetArgs(key, value, contexts);
    }

    private static String joinArgs(List<String> args, int startIdx) {
        StringJoiner joiner = new StringJoiner(" ");
        for (int i = startIdx; i < args.size(); i++) {
            joiner.add(args.get(i));
        }
        return joiner.toString();
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw);
            return val > 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** Joins space-split quoted arguments while preserving already-tokenized array elements. */
    static List<String> normalizeQuotedArgs(String[] rawArgs) {
        if (rawArgs == null || rawArgs.length == 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>(rawArgs.length);
        StringBuilder openQuote = null;
        char quoteChar = 0;

        for (String token : rawArgs) {
            if (token == null) {
                continue;
            }
            if (openQuote == null) {
                if (token.isEmpty()) {
                    continue;
                }
                char first = token.charAt(0);
                if (first == '\'' || first == '"') {
                    if (token.length() >= 2 && token.charAt(token.length() - 1) == first) {
                        out.add(token.substring(1, token.length() - 1));
                    } else {
                        quoteChar = first;
                        openQuote = new StringBuilder(token.substring(1));
                    }
                } else {
                    out.add(token);
                }
            } else {
                openQuote.append(' ');
                if (!token.isEmpty() && token.charAt(token.length() - 1) == quoteChar) {
                    openQuote.append(token, 0, token.length() - 1);
                    out.add(openQuote.toString());
                    openQuote = null;
                } else {
                    openQuote.append(token);
                }
            }
        }
        if (openQuote != null) {
            out.add(openQuote.toString());
        }
        return out;
    }

    private static List<String> normalizeTabArgs(String[] rawArgs) {
        if (rawArgs == null || rawArgs.length == 0) {
            return List.of();
        }
        List<String> list = new ArrayList<>(rawArgs.length);
        for (String s : rawArgs) {
            list.add(s == null ? "" : s);
        }
        return list;
    }

    private static List<String> filter(List<String> candidates, String prefix) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        return candidates.stream()
                .filter(c -> c.toLowerCase(Locale.ROOT).startsWith(lower))
                .toList();
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cur = error;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null
                && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static String formatInvalidArgument(IllegalArgumentException error) {
        String msg = error.getMessage();
        if (msg == null || msg.isBlank()) {
            return "Invalid argument";
        }
        if (msg.regionMatches(true, 0, "Invalid ", 0, 8)) {
            return msg;
        }
        return "Invalid argument: " + msg;
    }

    private String formatError(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof ApiException apiEx) {
            if (api.isStandalone() && apiEx.rawMessage() != null && !apiEx.rawMessage().isBlank()) {
                return apiEx.rawMessage();
            }
            return apiEx.getMessage();
        }
        if (cause instanceof IllegalArgumentException || cause instanceof IllegalStateException) {
            return cause.getMessage();
        }
        return cause.getClass().getSimpleName()
                + (cause.getMessage() != null && !cause.getMessage().isBlank() ? ": " + cause.getMessage() : "");
    }

    private record DurationModifierContexts(long durationSeconds, String modifier, Map<String, String> contexts) {
    }

    private record PermArgs(boolean value, long durationSeconds, String modifier, Map<String, String> contexts) {
    }

    private record MetaSetArgs(String key, String value, Map<String, String> contexts) {
    }

    private record PendingBulk(
            String scope,
            String action,
            String field,
            String value,
            List<BulkConstraintRecord> constraints,
            String actor,
            long expiresAtMillis) {
    }
}
