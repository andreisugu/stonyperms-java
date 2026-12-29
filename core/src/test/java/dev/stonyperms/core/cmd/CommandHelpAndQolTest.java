package dev.stonyperms.core.cmd;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the rich help system (pages 1..4 + 9 topics), pagination buttons, bulkupdate confirm
 * buttons, smart error hints, humanized expiries, clickable list chips, and the upgraded
 * tab-completion wiring on both plain console and rich player platforms.
 */
class CommandHelpAndQolTest {

    private static final List<String> ALL_HELP_TOPICS = List.of(
            "", "1", "2", "3", "4",
            "general", "gen", "overview",
            "user", "users", "u",
            "group", "groups", "g",
            "track", "tracks", "t",
            "meta", "affix", "affixes", "prefix", "suffix", "m",
            "bulkupdate", "bulk", "bu",
            "editor", "ed", "web", "applyedits", "tree",
            "log", "logs", "history", "audit",
            "contexts", "context", "ctx", "duration", "temp");

    private HttpServer server;
    private ExecutorService executor;
    private StonyPermsClient client;

    @AfterEach
    void cleanup() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
        if (client != null) client.close();
    }

    // -------------------------------------------------------------------------
    // Help system
    // -------------------------------------------------------------------------

    @Test
    void allHelpTopicsAndPagesRenderCleanPlainConsoleText() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        PlainQolPlatform platform = new PlainQolPlatform();
        CommandHandler handler = new CommandHandler(api, platform);

        for (String topic : ALL_HELP_TOPICS) {
            QolSender sender = new QolSender("Admin", true, false);
            handler.execute(sender, "sp", topic.isEmpty() ? new String[]{"help"} : new String[]{"help", topic});
            assertTrue(sender.awaitMessages(1, 5, TimeUnit.SECONDS), "no output for topic '" + topic + "'");
            for (String message : sender.messages) {
                assertFalse(message.contains("[Insert]"), message);
                assertFalse(message.contains("[Run]"), message);
                assertFalse(message.contains("[◀ Prev]"), message);
                assertFalse(message.contains("[Next ▶]"), message);
                assertFalse(message.contains("[Help"), message);
                assertFalse(message.contains("[Confirm"), message);
            }
        }

        // Bare /sp also renders help page 1.
        QolSender bare = new QolSender("Admin", true, false);
        handler.execute(bare, "sp", new String[0]);
        assertTrue(bare.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(bare.messages.getFirst().contains("StonyPerms Help: General (Page 1/4)"), bare.messages.getFirst());

        QolSender page1 = new QolSender("Admin", true, false);
        handler.execute(page1, "sp", new String[]{"help", "1"});
        assertTrue(awaitMatching(page1, m -> m.startsWith("Page 1/4"), 5000));
        assertTrue(page1.messages.getFirst().contains("StonyPerms Help: General (Page 1/4)"), page1.messages.getFirst());
        assertTrue(page1.messages.contains("Topics: general, user, group, track, meta, bulkupdate, editor, log, contexts"),
                page1.messages.toString());
        assertTrue(page1.messages.contains("Page 1/4 - run /sp help 2 for next page."), page1.messages.toString());
        assertTrue(page1.messages.stream().anyMatch(m -> m.contains("/sp info - Show system stats")),
                page1.messages.toString());

        QolSender page4 = new QolSender("Admin", true, false);
        handler.execute(page4, "sp", new String[]{"help", "4"});
        assertTrue(awaitMatching(page4, m -> m.startsWith("Page 4/4"), 5000));
        assertTrue(page4.messages.getFirst().contains("StonyPerms Help: Tracks (Page 4/4)"), page4.messages.getFirst());
        assertTrue(page4.messages.contains("Page 4/4"), page4.messages.toString());
        assertFalse(page4.messages.stream().anyMatch(m -> m.contains("for next page")), page4.messages.toString());

        // Label interpolation uses the active invocation alias everywhere.
        QolSender labeled = new QolSender("Admin", true, false);
        handler.execute(labeled, "stonypermsvelocity", new String[]{"help", "user"});
        assertTrue(awaitMatching(labeled, m -> m.contains("Topics: general"), 5000));
        assertTrue(labeled.messages.stream()
                        .anyMatch(m -> m.contains("/stonypermsvelocity user Steve permission settemp fly.use true 1h server=survival")),
                labeled.messages.toString());
        assertTrue(labeled.messages.stream().anyMatch(m -> m.contains("Topics: general")), labeled.messages.toString());
    }

    @Test
    void unknownHelpTopicShowsErrorAndHelpIndex() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");

        PlainQolPlatform plain = new PlainQolPlatform();
        CommandHandler handler = new CommandHandler(api, plain);
        QolSender console = new QolSender("Admin", true, false);
        handler.execute(console, "sp", new String[]{"help", "bogus"});
        assertTrue(awaitMatching(console, m -> m.contains("See: /sp help"), 5000));
        assertTrue(console.messages.getFirst().contains("Unknown help topic 'bogus'"), console.messages.getFirst());
        assertTrue(console.messages.getFirst().contains("general"), console.messages.getFirst());
        assertTrue(console.messages.getFirst().contains("contexts"), console.messages.getFirst());
        assertTrue(console.messages.getLast().contains("See: /sp help"), console.messages.toString());

        RichQolPlatform rich = new RichQolPlatform();
        CommandHandler richHandler = new CommandHandler(api, rich);
        QolSender player = new QolSender("Admin", true, false);
        richHandler.execute(player, "sp", new String[]{"help", "bogus"});
        assertTrue(player.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.buttonRows, 1, 5000));
        assertTrue(rich.buttonRows.stream().anyMatch(r -> r.buttons().stream()
                .anyMatch(b -> "[Help Index]".equals(b.label()) && "/sp help".equals(b.command()))),
                rich.buttonRows.toString());
    }

    @Test
    void richHelpRendersClickableLinesTopicStripAndPagination() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        RichQolPlatform rich = new RichQolPlatform();
        CommandHandler handler = new CommandHandler(api, rich);
        QolSender player = new QolSender("Admin", true, false);

        handler.execute(player, "sp", new String[]{"help", "bulkupdate"});
        assertTrue(player.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.commandLines, 1, 5000));
        assertTrue(awaitSize(rich.buttonRows, 1, 5000));
        assertTrue(rich.commandLines.stream()
                        .anyMatch(c -> c[0].startsWith("/sp bulkupdate") && "false".equals(c[3])),
                rich.commandLines.toString());

        List<CommandPlatform.ChatButton> topicButtons = rich.buttonRows.stream()
                .filter(r -> CommandPlatform.stripLegacyCodes(r.prefix()).equals("Topics:"))
                .findFirst()
                .orElseThrow()
                .buttons();
        assertEquals(9, topicButtons.size());
        CommandPlatform.ChatButton bulkChip = topicButtons.stream()
                .filter(b -> "[bulk]".equals(b.label()))
                .findFirst()
                .orElseThrow();
        assertTrue(bulkChip.active());
        assertNull(bulkChip.command());
        CommandPlatform.ChatButton userChip = topicButtons.stream()
                .filter(b -> "[user]".equals(b.label()))
                .findFirst()
                .orElseThrow();
        assertFalse(userChip.active());
        assertEquals("/sp help user", userChip.command());
        // Named topics are not part of the 1..4 pagination sequence.
        assertEquals(1, rich.buttonRows.size());

        rich.commandLines.clear();
        rich.buttonRows.clear();
        player.messages.clear();
        handler.execute(player, "sp", new String[]{"help", "2"});
        assertTrue(player.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.buttonRows, 2, 5000));
        assertTrue(player.messages.getFirst().contains("StonyPerms Help: Users (Page 2/4)"), player.messages.getFirst());
        List<CommandPlatform.ChatButton> pages = rich.buttonRows.stream()
                .filter(r -> r.prefix().isEmpty())
                .findFirst()
                .orElseThrow()
                .buttons();
        assertEquals(6, pages.size());
        assertEquals("[◀ Prev]", pages.get(0).label());
        assertEquals("/sp help 1", pages.get(0).command());
        assertEquals("[1]", pages.get(1).label());
        assertEquals("[2]", pages.get(2).label());
        assertTrue(pages.get(2).active());
        assertEquals("[3]", pages.get(3).label());
        assertEquals("[4]", pages.get(4).label());
        assertEquals("[Next ▶]", pages.get(5).label());
        assertEquals("/sp help 3", pages.get(5).command());
    }

    @Test
    void buildPaginationButtonsWindowing() {
        List<CommandPlatform.ChatButton> one = CommandHandler.buildPaginationButtons("/sp help", 1, 1);
        assertEquals(3, one.size());
        assertEquals("[◀ Prev]", one.get(0).label());
        assertFalse(one.get(0).active());
        assertNull(one.get(0).command());
        assertEquals("[1]", one.get(1).label());
        assertTrue(one.get(1).active());
        assertEquals("[Next ▶]", one.get(2).label());
        assertNull(one.get(2).command());

        List<CommandPlatform.ChatButton> four = CommandHandler.buildPaginationButtons("/sp help", 2, 4);
        assertEquals(6, four.size());
        assertEquals("/sp help 1", four.get(0).command());
        assertEquals("/sp help 1", four.get(1).command());
        assertTrue(four.get(2).active());
        assertEquals("/sp help 3", four.get(3).command());
        assertEquals("/sp help 4", four.get(4).command());
        assertEquals("/sp help 3", four.get(5).command());

        List<CommandPlatform.ChatButton> ten = CommandHandler.buildPaginationButtons("/sp help", 5, 10);
        assertEquals(9, ten.size());
        assertEquals(List.of("[◀ Prev]", "[1]", "...", "[4]", "[5]", "[6]", "...", "[10]", "[Next ▶]"),
                ten.stream().map(CommandPlatform.ChatButton::label).toList());
        assertTrue(ten.get(4).active());
        assertEquals("/sp help 10", ten.get(7).command());
        assertEquals("/sp help 6", ten.get(8).command());

        assertEquals("Page 5/10 - run /sp help 6 for next page.",
                CommandHandler.paginationFallback("/sp help", 5, 10));
        assertEquals("Page 10/10", CommandHandler.paginationFallback("/sp help", 10, 10));
    }

    // -------------------------------------------------------------------------
    // Bulkupdate confirm buttons & error hints
    // -------------------------------------------------------------------------

    @Test
    void bulkupdatePreviewOffersConfirmButtonAndPlainFallback() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> {
            if (path.equals("/v1/bulkupdate")) {
                boolean dryRun = body.contains("\"dryRun\":true");
                return "{\"dryRun\":" + dryRun
                        + ",\"groupsChanged\":1,\"usersChanged\":2,\"nodesAffected\":3,\"revision\":11}";
            }
            return "{}";
        });

        RichQolPlatform rich = new RichQolPlatform();
        CommandHandler richHandler = new CommandHandler(api, rich);
        QolSender player = new QolSender("Admin", true, true);
        richHandler.execute(player, "sp",
                new String[]{"bulkupdate", "all", "delete", "where", "permission", "~~", "oldplugin.*"});
        assertTrue(player.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.buttonRows, 1, 5000));
        assertTrue(rich.buttonRows.stream().anyMatch(r -> "Confirm:".equals(CommandPlatform.stripLegacyCodes(r.prefix()))
                        && r.buttons().stream().anyMatch(b -> "[Confirm Bulk Update]".equals(b.label())
                        && b.command() != null && b.command().matches("/sp bulkupdate confirm [0-9a-f]{8}"))),
                rich.buttonRows.toString());

        PlainQolPlatform plain = new PlainQolPlatform();
        CommandHandler plainHandler = new CommandHandler(api, plain);
        QolSender console = new QolSender("Admin", true, true);
        plainHandler.execute(console, "sp",
                new String[]{"bulkupdate", "all", "delete", "where", "permission", "~~", "oldplugin.*"});
        assertTrue(console.awaitMessages(2, 5, TimeUnit.SECONDS));
        String confirmLine = console.messages.stream().filter(m -> m.contains("confirm ")).findFirst().orElseThrow();
        String code = confirmLine.replaceAll(".*confirm ([0-9a-f]+).*", "$1");
        assertTrue(code.matches("[0-9a-f]{8}"), code);
        assertEquals("Run /sp bulkupdate confirm " + code + " to apply.", confirmLine);

        QolSender confirmer = new QolSender("Admin", true, true);
        plainHandler.execute(confirmer, "sp", new String[]{"bulkupdate", "confirm", code});
        assertTrue(confirmer.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(confirmer.messages.getLast().contains("Bulk update complete"), confirmer.messages.toString());
    }

    @Test
    void errorHintsKeepPrimaryMessageFirstAndAddChips() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");

        PlainQolPlatform plain = new PlainQolPlatform();
        CommandHandler handler = new CommandHandler(api, plain);
        QolSender console = new QolSender("Admin", true, true);
        handler.execute(console, "sp", new String[]{"bulkupdate"});
        assertTrue(awaitMatching(console, m -> m.contains("See: /sp help bulkupdate"), 5000));
        assertTrue(console.messages.getFirst().contains("Usage: /sp bulkupdate"), console.messages.getFirst());
        assertTrue(console.messages.stream()
                .anyMatch(m -> m.contains("Try: /sp bulkupdate groups update server survival where server == lobby")),
                console.messages.toString());
        assertTrue(console.messages.getLast().contains("See: /sp help bulkupdate"), console.messages.toString());
        assertTrue(console.messages.stream().noneMatch(m -> m.contains("[Help") || m.contains("[Insert]")),
                console.messages.toString());

        RichQolPlatform rich = new RichQolPlatform();
        CommandHandler richHandler = new CommandHandler(api, rich);
        QolSender player = new QolSender("Admin", true, true);
        richHandler.execute(player, "sp", new String[]{"bulkupdate", "bogus", "update"});
        assertTrue(player.awaitMessages(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.buttonRows, 1, 5000));
        assertTrue(awaitSize(rich.commandLines, 2, 5000));
        assertTrue(player.messages.getFirst().contains("Invalid scope 'bogus'"), player.messages.getFirst());
        assertTrue(rich.buttonRows.stream().anyMatch(r -> r.buttons().stream()
                .anyMatch(b -> "[Help: bulkupdate]".equals(b.label()) && "/sp help bulkupdate".equals(b.command()))),
                rich.buttonRows.toString());
        assertTrue(rich.commandLines.stream()
                .anyMatch(c -> c[0].startsWith("Try: /sp bulkupdate") && "false".equals(c[3])),
                rich.commandLines.toString());

        QolSender verboseSender = new QolSender("Admin", true, true);
        handler.execute(verboseSender, "sp", new String[]{"verbose", "bogus"});
        // verbose error hint sends 4 plain lines: usage, 2 Try examples, See footer.
        assertTrue(verboseSender.awaitMessages(4, 5, TimeUnit.SECONDS));
        assertTrue(verboseSender.messages.getFirst().contains("Usage: /sp verbose"),
                verboseSender.messages.getFirst());
        assertTrue(verboseSender.messages.stream()
                .anyMatch(m -> m.contains("Try: /sp verbose record Steve fly.*")),
                verboseSender.messages.toString());
        assertTrue(verboseSender.messages.getLast().contains("See: /sp help general"),
                verboseSender.messages.toString());
    }

    // -------------------------------------------------------------------------
    // Humanized expiries & clickable list chips
    // -------------------------------------------------------------------------

    @Test
    void humanizesExpiryInUserInfoAndGroupMembers() throws Exception {
        long expiry = Instant.now().getEpochSecond() + 3600;
        UUID steveId = UUID.randomUUID();
        DefaultStonyPermsAPI api = api((method, path, body) -> {
            if (path.equals("/v1/users/Steve")) {
                return "{\"revision\":7,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\","
                        + "\"primaryGroup\":\"default\",\"nodes\":[{\"key\":\"fly.use\",\"value\":true,\"expiry\":" + expiry + "}],"
                        + "\"parents\":[{\"group\":\"vip\",\"expiry\":" + expiry + "}]}}";
            }
            if (path.equals("/v1/groups/vip/members")) {
                return "{\"revision\":3,\"members\":[{\"uuid\":\"" + steveId + "\",\"username\":\"Temp\","
                        + "\"permanent\":false,\"expiry\":" + expiry + "}]}";
            }
            return "{}";
        });
        PlainQolPlatform platform = new PlainQolPlatform();
        CommandHandler handler = new CommandHandler(api, platform);

        QolSender info = new QolSender("Admin", true, false);
        handler.execute(info, "sp", new String[]{"user", "Steve", "info"});
        // user info card emits 9 lines for this fixture (header, uuid, primaryGroup, sep, parents hdr+item, nodes hdr+item, sep).
        assertTrue(info.awaitMessages(9, 5, TimeUnit.SECONDS));
        assertTrue(info.messages.stream().anyMatch(m -> m.contains("expires in") && !m.contains("@")),
                info.messages.toString());

        QolSender members = new QolSender("Admin", true, false);
        handler.execute(members, "sp", new String[]{"group", "vip", "listmembers"});
        assertTrue(members.awaitMessages(3, 5, TimeUnit.SECONDS));
        assertTrue(members.messages.stream().anyMatch(m -> m.contains("[expires in") && !m.contains("expires@")),
                members.messages.toString());
    }

    @Test
    void listGroupsAndTracksOfferClickableChipsForPlayers() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> {
            if (path.equals("/v1/groups")) {
                return "{\"revision\":1,\"groups\":[{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\"}]}";
            }
            if (path.equals("/v1/tracks")) {
                return "{\"revision\":4,\"tracks\":[{\"name\":\"staff\",\"groups\":[\"default\",\"vip\"]}]}";
            }
            return "{}";
        });

        RichQolPlatform rich = new RichQolPlatform();
        CommandHandler richHandler = new CommandHandler(api, rich);
        QolSender player = new QolSender("Admin", true, false);
        richHandler.execute(player, "sp", new String[]{"listgroups"});
        assertTrue(player.awaitMessages(2, 5, TimeUnit.SECONDS));
        assertTrue(awaitSize(rich.buttonRows, 1, 5000));
        assertTrue(rich.buttonRows.stream().anyMatch(r -> CommandPlatform.stripLegacyCodes(r.prefix()).contains("vip")
                && r.buttons().stream()
                .anyMatch(b -> "[Info]".equals(b.label()) && "/sp group vip info".equals(b.command()))
                && r.buttons().stream()
                .anyMatch(b -> "[Members]".equals(b.label()) && "/sp group vip listmembers".equals(b.command()))),
                rich.buttonRows.toString());

        QolSender trackPlayer = new QolSender("Admin", true, false);
        richHandler.execute(trackPlayer, "sp", new String[]{"listtracks"});
        assertTrue(awaitSize(rich.commandLines, 1, 5000));
        assertTrue(rich.commandLines.stream().anyMatch(c -> "staff".equals(c[0])
                && "/sp track staff info".equals(c[1]) && "default -> vip".equals(c[2]) && "true".equals(c[3])),
                rich.commandLines.toString());

        // Console keeps the clean plain lines with zero chip spam.
        PlainQolPlatform plain = new PlainQolPlatform();
        CommandHandler plainHandler = new CommandHandler(api, plain);
        QolSender console = new QolSender("Admin", true, false);
        plainHandler.execute(console, "sp", new String[]{"listgroups"});
        assertTrue(console.awaitMessages(3, 5, TimeUnit.SECONDS));
        assertTrue(console.messages.stream().anyMatch(m -> m.contains("  vip (weight=50")),
                console.messages.toString());

        QolSender trackConsole = new QolSender("Admin", true, false);
        plainHandler.execute(trackConsole, "sp", new String[]{"listtracks"});
        assertTrue(trackConsole.awaitMessages(3, 5, TimeUnit.SECONDS));
        assertTrue(trackConsole.messages.stream().anyMatch(m -> m.equals("  staff - default -> vip")),
                trackConsole.messages.toString());
    }

    @Test
    void userAndGroupPermsAliasRoutesToPermissionHandler() throws Exception {
        UUID steveId = UUID.randomUUID();
        DefaultStonyPermsAPI api = api((method, path, body) -> {
            if (path.equals("/v1/users/Steve")) {
                return "{\"revision\":7,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\","
                        + "\"primaryGroup\":\"default\",\"nodes\":[{\"key\":\"essentials.fly\",\"value\":true}]}}";
            }
            if (path.equals("/v1/groups/vip")) {
                return "{\"revision\":8,\"group\":{\"name\":\"vip\",\"weight\":50,"
                        + "\"nodes\":[{\"key\":\"kit.vip\",\"value\":true}]}}";
            }
            return "{}";
        });
        CommandHandler handler = new CommandHandler(api, new PlainQolPlatform());

        QolSender userSender = new QolSender("Admin", true, false);
        handler.execute(userSender, "sp", new String[]{"user", "Steve", "perms", "info"});
        assertTrue(userSender.awaitMessages(3, 5, TimeUnit.SECONDS));
        assertTrue(userSender.messages.stream().anyMatch(m -> m.contains("Permissions (Page")),
                userSender.messages.toString());

        QolSender groupSender = new QolSender("Admin", true, false);
        handler.execute(groupSender, "sp", new String[]{"group", "vip", "perms", "info"});
        assertTrue(groupSender.awaitMessages(3, 5, TimeUnit.SECONDS));
        assertTrue(groupSender.messages.stream().anyMatch(m -> m.contains("Permissions (Page")),
                groupSender.messages.toString());
    }

    // -------------------------------------------------------------------------
    // Tab completion
    // -------------------------------------------------------------------------

    @Test
    void tabCompleteHelpTopics() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        CommandHandler handler = new CommandHandler(api, new RichQolPlatform());
        QolSender writer = new QolSender("Admin", true, true);

        assertEquals(List.of("1", "2", "3", "4", "general", "user", "group", "track", "meta",
                        "bulkupdate", "editor", "log", "contexts"),
                handler.tabComplete(writer, new String[]{"help", ""}));
        assertEquals(List.of("1", "2", "3", "4", "general", "user", "group", "track", "meta",
                        "bulkupdate", "editor", "log", "contexts"),
                handler.tabComplete(writer, new String[]{"?", ""}));
        assertEquals(List.of("bulkupdate"), handler.tabComplete(writer, new String[]{"help", "bulk"}));
        assertEquals(List.of("user"), handler.tabComplete(writer, new String[]{"help", "u"}));
    }

    @Test
    void tabCompleteBulkupdateDeepConstraints() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        CommandHandler handler = new CommandHandler(api, new RichQolPlatform());
        QolSender writer = new QolSender("Admin", true, true);

        assertEquals(List.of("where", "--confirm"),
                handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", ""}));
        assertEquals(List.of("permission", "value", "server", "world"),
                handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", "where", ""}));
        assertEquals(List.of("==", "!=", "~~", "!~"),
                handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", "where", "permission", ""}));
        // After a full 3-token constraint clause: chain with and / more fields / --confirm.
        List<String> chained = handler.tabComplete(
                writer, new String[]{"bulkupdate", "all", "delete", "where", "permission", "~~", "old.*", ""});
        assertTrue(chained.containsAll(List.of("and", "permission", "server", "world", "--confirm")), chained.toString());
        assertEquals(List.of("permission", "value", "server", "world"),
                handler.tabComplete(writer,
                        new String[]{"bulkupdate", "all", "delete", "where", "permission", "~~", "old.*", "and", ""}));
        // Update value positions use registered context values.
        assertEquals(List.of("world", "world_nether"),
                handler.tabComplete(writer, new String[]{"bulkupdate", "all", "update", "world", ""}));
        assertEquals(List.of("lobby"),
                handler.tabComplete(writer, new String[]{"bulkupdate", "all", "update", "server", ""}));
    }

    @Test
    void tabCompleteLogSubcommands() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        CommandHandler handler = new CommandHandler(api, new RichQolPlatform());
        QolSender admin = new QolSender("Admin", true, true);

        assertTrue(handler.tabComplete(admin, new String[]{"log", ""})
                .containsAll(List.of("recent", "search", "userhistory", "grouphistory", "trackhistory", "notify", "10", "20", "50")));
        assertEquals(List.of("Steve"), handler.tabComplete(admin, new String[]{"log", "userhistory", ""}));
        assertEquals(List.of("default", "vip"), handler.tabComplete(admin, new String[]{"log", "grouphistory", ""}));
        assertEquals(List.of("staff"), handler.tabComplete(admin, new String[]{"log", "trackhistory", ""}));
        assertEquals(List.of("on", "off", "status"), handler.tabComplete(admin, new String[]{"log", "notify", ""}));
        assertEquals(List.of("10", "20", "50"), handler.tabComplete(admin, new String[]{"log", "recent", ""}));
        assertEquals(List.of("10", "20", "50"), handler.tabComplete(admin, new String[]{"log", "userhistory", "Steve", ""}));
    }

    @Test
    void tabCompleteExportCheckAndVerbose() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        CommandHandler handler = new CommandHandler(api, new RichQolPlatform());
        QolSender writer = new QolSender("Admin", true, true);

        assertEquals(List.of("backup.json", "backup.json.gz"),
                handler.tabComplete(writer, new String[]{"export", ""}));
        assertEquals(List.of("essentials.fly", "paper.custom"),
                handler.tabComplete(writer, new String[]{"check", "Steve", ""}));
        // Bridge mode: verbose only offers paste/upload.
        assertEquals(List.of("paste", "upload"), handler.tabComplete(writer, new String[]{"verbose", ""}));
    }

    @Test
    void standaloneVerboseSuggestsOnOffAndRecordTargets() throws Exception {
        Path tempDir = Files.createTempDirectory("sp-qol-verbose");
        var offlineCfg = new dev.stonyperms.core.local.StandaloneConfig(
                "json", tempDir, dev.stonyperms.core.local.DatabaseConfig.defaults(), "default", "stored",
                dev.stonyperms.core.local.StandaloneConfig.StackConfig.defaults(), true,
                dev.stonyperms.core.local.StandaloneConfig.DEFAULT_WEB_URL, 60L, "");
        try (var local = dev.stonyperms.core.local.LocalStonyPermsBackend.create(offlineCfg, null)) {
            executor = Executors.newSingleThreadExecutor();
            DefaultStonyPermsAPI roApi = new DefaultStonyPermsAPI(
                    new PermissionService(local, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    local, executor, false, "console", ignored -> {}, () -> {});
            CommandHandler handler = new CommandHandler(roApi, new RichQolPlatform());
            QolSender admin = new QolSender("Admin", true, false);

            List<String> opts = handler.tabComplete(admin, new String[]{"verbose", ""});
            assertTrue(opts.containsAll(List.of("record", "stop", "paste", "upload", "on", "off")), opts.toString());
            assertEquals(List.of("Steve"), handler.tabComplete(admin, new String[]{"verbose", "record", ""}));
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void tabCompleteEntityNamesPermsContextsAndPriorities() throws Exception {
        DefaultStonyPermsAPI api = api((method, path, body) -> "{}");
        CommandHandler handler = new CommandHandler(api, new RichQolPlatform());
        QolSender writer = new QolSender("Admin", true, true);

        // Root-level group/track names from the non-blocking platform caches.
        assertTrue(handler.tabComplete(writer, new String[]{"group", ""}).containsAll(List.of("list", "default", "vip")));
        assertTrue(handler.tabComplete(writer, new String[]{"track", ""}).containsAll(List.of("list", "staff")));
        assertEquals(List.of("default", "vip"), handler.tabComplete(writer, new String[]{"deletegroup", ""}));
        assertEquals(List.of("staff"), handler.tabComplete(writer, new String[]{"deletetrack", ""}));

        // idx == 4 entity args: group names, track names, permission nodes, meta keys, priorities.
        assertEquals(List.of("default", "vip"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "parent", "add", ""}));
        assertEquals(List.of("staff"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "parent", "settrack", ""}));
        assertEquals(List.of("default", "vip"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "parent", "settrack", "staff", ""}));
        assertEquals(List.of("staff"), handler.tabComplete(writer, new String[]{"user", "Steve", "promote", ""}));
        assertEquals(List.of("essentials.fly", "paper.custom"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "p", "set", ""}));
        assertEquals(List.of("essentials.fly"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "permission", "set", "essentials."}));
        assertEquals(List.of("prefix", "suffix", "display-name", "color"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "meta", "set", ""}));
        assertEquals(List.of("10", "50", "100", "500"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "meta", "setprefix", ""}));
        assertEquals(List.of("10", "50", "100", "500"),
                handler.tabComplete(writer, new String[]{"group", "vip", "prefix", "set", ""}));

        // Context key hints for unset/unsettemp and plain parent verbs.
        assertEquals(List.of("server=", "world="),
                handler.tabComplete(writer, new String[]{"user", "Steve", "permission", "unset", "fly.use", ""}));
        assertEquals(List.of("server=", "world="),
                handler.tabComplete(writer, new String[]{"user", "Steve", "parent", "add", "vip", ""}));

        // Temp durations only where a duration is actually required.
        assertEquals(List.of("30d", "7d", "24h", "1h", "permanent"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "parent", "addtemp", "vip", ""}));
        assertEquals(List.of("30d", "7d", "24h", "1h"),
                handler.tabComplete(writer, new String[]{"user", "Steve", "meta", "addtempprefix", "30", "&e[T]", ""}));
        // Non-temp affix verbs must NOT suggest temp modifiers/durations.
        assertEquals(List.of(),
                handler.tabComplete(writer, new String[]{"user", "Steve", "meta", "addprefix", "20", "&b[S]", ""}));
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface Router {
        String respond(String method, String path, String body);
    }

    private DefaultStonyPermsAPI api(Router router) throws IOException {
        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(exchange, 200, router.respond(method, path, body));
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789",
                Duration.ofSeconds(1), Duration.ofSeconds(2));
        return new DefaultStonyPermsAPI(
                new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                client, executor, true, "console", ignored -> {}, () -> {});
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** Polls until {@code collection.size() >= size} or the timeout elapses (async send callbacks). */
    private static boolean awaitSize(java.util.Collection<?> collection, int size, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (collection.size() >= size) {
                return true;
            }
            Thread.sleep(10);
        }
        return collection.size() >= size;
    }

    /** Polls until {@code sender} has received a message matching {@code predicate}. */
    private static boolean awaitMatching(QolSender sender, java.util.function.Predicate<String> predicate,
            long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (sender.messages.stream().anyMatch(predicate)) {
                return true;
            }
            Thread.sleep(10);
        }
        return sender.messages.stream().anyMatch(predicate);
    }

    private record ButtonRow(String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
    }

    private static final class QolSender {
        final String name;
        final boolean admin;
        final boolean write;
        final List<String> messages = new CopyOnWriteArrayList<>();

        QolSender(String name, boolean admin, boolean write) {
            this.name = name;
            this.admin = admin;
            this.write = write;
        }

        synchronized void addMessage(String msg) {
            messages.add(msg);
            notifyAll();
        }

        synchronized boolean awaitMessages(int count, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (messages.size() < count) {
                long remNs = deadline - System.nanoTime();
                if (remNs <= 0) {
                    return false;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNs));
                wait(waitMs);
            }
            return true;
        }
    }

    /** Plain console-style platform: relies on the CommandPlatform default plain-text fallbacks. */
    private static class PlainQolPlatform implements CommandPlatform {
        @Override
        public boolean hasAdminPermission(Object sender) {
            return sender instanceof QolSender s && s.admin;
        }

        @Override
        public boolean hasWritePermission(Object sender) {
            return sender instanceof QolSender s && s.write;
        }

        @Override
        public String actorName(Object sender) {
            return sender instanceof QolSender s ? s.name : "console";
        }

        @Override
        public void sendMessage(Object sender, String message) {
            if (sender instanceof QolSender s) {
                s.addMessage(message);
            }
        }

        @Override
        public List<String> onlinePlayerNames() {
            return List.of("Steve");
        }

        @Override
        public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
            if ("Steve".equalsIgnoreCase(nameOrUuid)) {
                return Optional.of(new OnlinePlayerRef(UUID.randomUUID(), "Steve", Map.of("server", "lobby")));
            }
            return Optional.empty();
        }

        @Override
        public void requestRefreshAll() {
        }

        @Override
        public void requestRefreshPlayer(UUID uuid) {
        }

        @Override
        public boolean reload() {
            return true;
        }

        @Override
        public String statusSummary() {
            return "StonyPerms Java\n  write: enabled";
        }

        @Override
        public Map<String, String> defaultContexts() {
            return Map.of("server", "lobby");
        }

        @Override
        public List<String> knownGroupNames() {
            return List.of("default", "vip");
        }

        @Override
        public List<String> knownTrackNames() {
            return List.of("staff");
        }

        @Override
        public List<String> collectKnownPermissions() {
            return List.of("essentials.fly", "paper.custom");
        }

        @Override
        public Map<String, List<String>> collectExtraContexts() {
            Map<String, List<String>> out = new LinkedHashMap<>();
            out.put("server", List.of("lobby"));
            out.put("world", List.of("world", "world_nether"));
            return out;
        }
    }

    /** Rich player-style platform: records clickable command lines and button rows. */
    private static final class RichQolPlatform extends PlainQolPlatform {
        final List<String[]> commandLines = new CopyOnWriteArrayList<>();
        final List<ButtonRow> buttonRows = new CopyOnWriteArrayList<>();

        @Override
        public boolean isPlayer(Object sender) {
            return true;
        }

        @Override
        public void sendCommandLine(
                Object sender, String displaySyntax, String command, String description, boolean executeOnClick) {
            commandLines.add(new String[]{displaySyntax, command, description, String.valueOf(executeOnClick)});
        }

        @Override
        public void sendButtonRow(
                Object sender, String prefix, List<CommandPlatform.ChatButton> buttons, String consoleFallback) {
            buttonRows.add(new ButtonRow(prefix, buttons, consoleFallback));
        }
    }
}