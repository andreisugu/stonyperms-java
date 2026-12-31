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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandHandlerTest {

    private HttpServer server;
    private ExecutorService executor;

    @AfterEach
    void cleanup() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void enforcesPermissionsAndWriteEnabledGate() throws Exception {
        UUID steveId = UUID.randomUUID();
        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = "{\"revision\":1,\"groups\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(base, "read-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI roApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, false, "test", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(steveId);
            CommandHandler handler = new CommandHandler(roApi, platform);

            // Unauthorized sender denied
            FakeSender pleb = new FakeSender("Pleb", false, false);
            handler.execute(pleb, "stonyperms", new String[]{"status"});
            assertTrue(pleb.messages.getFirst().contains("do not have permission"));

            // Admin satisfies command nodes but cannot mutate while the write tier is disabled.
            FakeSender adminOnly = new FakeSender("Mod", true, false);
            handler.execute(adminOnly, "stonyperms", new String[]{"user", "Steve", "group", "add", "vip"});
            assertTrue(adminOnly.messages.getFirst().contains("write.enabled=false"));

            // Write sender blocked when write.enabled=false
            FakeSender writer = new FakeSender("Admin", true, true);
            handler.execute(writer, "stonyperms", new String[]{"user", "Steve", "group", "add", "vip", "30d", "server=survival"});
            assertTrue(writer.messages.getFirst().contains("write.enabled=false"));

            // Plain reload refreshes data only; reloadconfig performs the full platform reload.
            FakeSender root = new FakeSender("Root", true, true);
            handler.execute(root, "stonyperms", new String[]{"reload"});
            assertEquals(1, platform.reloadDataCalls.get());
            assertEquals(0, platform.reloadCalls.get());
            assertEquals(1, platform.refreshAllCalls.get(), "reloadData must refresh exactly once");
            handler.execute(root, "stonyperms", new String[]{"reloadconfig"});
            assertEquals(1, platform.reloadDataCalls.get());
            assertEquals(1, platform.reloadCalls.get());
            assertEquals(2, platform.refreshAllCalls.get(), "reloadconfig refreshes once after the full reload");

            // Read nodes remain visible with the write tier disabled; mutations stay hidden.
            List<String> top = handler.tabComplete(writer, new String[]{""});
            assertTrue(top.contains("status"));
            assertTrue(top.contains("log"));
            assertFalse(top.contains("bulkupdate"));
            assertFalse(top.contains("editor"));
        }
    }

    @Test
    void payNowAutoEnsuresOnlinePlayerOn404WithoutFabricatingOfflineTypo() throws Exception {
        UUID steveId = UUID.randomUUID();
        List<String> requests = new CopyOnWriteArrayList<>();
        AtomicInteger steveEnsured = new AtomicInteger();

        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(exchange.getRequestMethod() + " " + path + " " + body);

            if (path.equals("/v1/users") && exchange.getRequestMethod().equals("POST")) {
                steveEnsured.incrementAndGet();
                respond(exchange, 201, "{\"revision\":5,\"created\":true,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"default\"}}");
            } else if (path.equals("/v1/users/Steve/parents") && steveEnsured.get() == 0) {
                respond(exchange, 404, "{\"error\":\"user_not_found\"}");
            } else if (path.equals("/v1/users/" + steveId + "/parents")) {
                respond(exchange, 200, "{\"revision\":6,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"default\"}}");
            } else if (path.equals("/v1/users/GhostTypo/parents")) {
                respond(exchange, 404, "{\"error\":\"user_not_found\"}");
            } else {
                respond(exchange, 404, "{\"error\":\"not_found\"}");
            }
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(steveId);
            CommandHandler handler = new CommandHandler(rwApi, platform);

            FakeSender console = new FakeSender("CONSOLE", true, true);
            handler.execute(console, "stonyperms", new String[]{"user", "Steve", "group", "add", "vip", "30d", "server=survival"});
            assertTrue(console.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(console.messages.getFirst().contains("Updated group 'vip'"), console.messages.toString());
            assertEquals(1, steveEnsured.get());
            assertTrue(requests.stream().anyMatch(r -> r.startsWith("POST /v1/users ")));

            // Offline typo must NOT create offline user
            FakeSender console2 = new FakeSender("CONSOLE", true, true);
            handler.execute(console2, "stonyperms", new String[]{"user", "GhostTypo", "group", "add", "vip"});
            assertTrue(console2.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(console2.messages.getFirst().contains("user_not_found"));
            assertEquals(1, steveEnsured.get());
        }
    }

    @Test
    void executesReadWriteQuotedCommandsAndTabCompletes() throws Exception {
        UUID steveId = UUID.randomUUID();
        List<String> calls = new CopyOnWriteArrayList<>();

        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(method + " " + path + ":" + body);
            if (path.equals("/v1/groups") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":1,\"groups\":[{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\"}]}");
            } else if (path.equals("/v1/groups") && method.equals("POST")) {
                respond(exchange, 201, "{\"revision\":2,\"group\":{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\"}}");
            } else if (path.equals("/v1/groups/vip/members") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":3,\"members\":[{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"permanent\":true}]}");
            } else if (path.startsWith("/v1/groups/")) {
                respond(exchange, 200, "{\"revision\":3,\"group\":{\"name\":\"vip\",\"weight\":60,\"displayName\":\"VIP\"}}");
            } else if (path.startsWith("/v1/users/")) {
                respond(exchange, 200, "{\"revision\":7,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\"}}");
            } else if (path.equals("/v1/tracks/ranks")) {
                respond(exchange, 200, "{\"revision\":8,\"track\":{\"name\":\"ranks\",\"groups\":[\"default\",\"vip\"]}}");
            } else if (path.equals("/v1/logs")) {
                respond(exchange, 200, "{\"revision\":8,\"logs\":[{\"timestamp\":1700000000,\"actor\":\"console\",\"targetType\":\"user\",\"target\":\"Steve\",\"action\":\"Set prefix\"}]}");
            } else if (path.equals("/v1/reload")) {
                respond(exchange, 200, "{\"revision\":9,\"reloaded\":true}");
            } else {
                respond(exchange, 404, "{\"error\":\"not_found\"}");
            }
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(steveId);
            CommandHandler handler = new CommandHandler(rwApi, platform);
            FakeSender admin = new FakeSender("Console", true, true);

            // Quoted prefix
            handler.execute(admin, "stonyperms", new String[]{"user", "Steve", "meta", "setprefix", "100", "\"&a[VIP]", "\"", "server=lobby"});
            assertTrue(admin.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(b -> b.contains("&a[VIP] ")));

            // Group create + track append + reload remote + permission settemp + logs
            FakeSender grpSender = new FakeSender("Console", true, true);
            handler.execute(grpSender, "stonyperms", new String[]{"group", "vip", "create", "50", "&aVIP"});
            assertTrue(grpSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(grpSender.messages.getFirst().contains("Created group 'vip'"));

            FakeSender permSender = new FakeSender("Console", true, true);
            handler.execute(permSender, "stonyperms", new String[]{"user", "Steve", "permission", "settemp", "fly.use", "1h", "server=lobby"});
            assertTrue(permSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(b -> b.contains("\"key\":\"fly.use\"") && b.contains("\"durationSeconds\":3600")));

            FakeSender trkSender = new FakeSender("Console", true, true);
            handler.execute(trkSender, "stonyperms", new String[]{"track", "ranks", "append", "mvp"});
            assertTrue(trkSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(b -> b.contains("PUT /v1/tracks/ranks") && b.contains("\"mvp\"")));

            FakeSender reloadSender = new FakeSender("Console", true, true);
            handler.execute(reloadSender, "stonyperms", new String[]{"reload", "remote"});
            assertTrue(reloadSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(reloadSender.messages.getFirst().contains("Remote StonyPerms reload triggered"));

            FakeSender logSender = new FakeSender("Console", true, true);
            handler.execute(logSender, "stonyperms", new String[]{"log", "10"});
            assertTrue(logSender.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(logSender.messages.stream().anyMatch(m -> m.contains("Set prefix")));

            assertTrue(handler.tabComplete(admin, new String[]{""}).contains("log"));
            assertTrue(handler.tabComplete(admin, new String[]{"user", "Steve", ""}).contains("group"));
            assertTrue(handler.tabComplete(admin, new String[]{"user", "Steve", "group", ""}).contains("accumulate"));
        }
    }


    @Test
    void executesPass2ParityCommandsAndTabCompletions() throws Exception {
        UUID steveId = UUID.randomUUID();
        List<String> calls = new CopyOnWriteArrayList<>();

        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            String fullPath = query == null || query.isEmpty() ? path : path + "?" + query;
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(method + " " + fullPath + ":" + body);

            if (path.equals("/v1/search") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":10,\"query\":\"fly\",\"groupHits\":[{\"targetType\":\"group\",\"target\":\"vip\",\"nodeKey\":\"fly.use\",\"value\":true}],\"userHits\":[{\"targetType\":\"user\",\"target\":\"Steve\",\"uuid\":\"" + steveId + "\",\"nodeKey\":\"fly.temp\",\"value\":true}]}");
            } else if (path.equals("/v1/bulkupdate") && method.equals("POST")) {
                boolean dryRun = body.contains("\"dryRun\":true");
                respond(exchange, 200, "{\"dryRun\":" + dryRun + ",\"groupsChanged\":1,\"usersChanged\":2,\"nodesAffected\":3,\"revision\":11}");
            } else if (path.equals("/v1/reload") && method.equals("POST")) {
                respond(exchange, 200, "{\"revision\":12,\"reloaded\":true}");
            } else if (path.equals("/v1/users/Steve") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":12,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"default\",\"nodes\":[{\"key\":\"essentials.fly\",\"value\":true}]}}");
            } else if (path.startsWith("/v1/users/")) {
                respond(exchange, 200, "{\"revision\":13,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\"}}");
            } else if (path.equals("/v1/groups/vip/members") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":3,\"members\":[{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"permanent\":true}]}");
            } else if (path.startsWith("/v1/groups/")) {
                respond(exchange, 200, "{\"revision\":14,\"group\":{\"name\":\"vip\",\"weight\":50}}");
            } else if (path.equals("/v1/tracks/donors") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":15,\"track\":{\"name\":\"donors\",\"groups\":[\"default\",\"vip\"]}}");
            } else if (path.equals("/v1/tracks") && method.equals("POST")) {
                respond(exchange, 201, "{\"revision\":16,\"track\":{\"name\":\"staff\",\"groups\":[\"default\",\"vip\"]}}");
            } else {
                respond(exchange, 404, "{\"error\":\"not_found\"}");
            }
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(steveId);
            CommandHandler handler = new CommandHandler(rwApi, platform);
            FakeSender adminOnly = new FakeSender("Mod", true, false);
            FakeSender writer = new FakeSender("Admin", true, true);

            // search + permission info require only admin permission
            handler.execute(adminOnly, "stonyperms", new String[]{"search", "fly"});
            assertTrue(adminOnly.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(adminOnly.messages.stream().anyMatch(m -> m.contains("[G] vip -> +fly.use")));

            FakeSender permInfoSender = new FakeSender("Mod", true, false);
            handler.execute(permInfoSender, "stonyperms", new String[]{"user", "Steve", "permission", "info"});
            assertTrue(permInfoSender.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(permInfoSender.messages.stream().anyMatch(m -> m.contains("essentials.fly = true")));

            // sync triggers remote reload and local refresh
            FakeSender syncSender = new FakeSender("Admin", true, true);
            handler.execute(syncSender, "stonyperms", new String[]{"sync"});
            assertTrue(syncSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(platform.refreshAllCalls.get() >= 1);

            // bulkupdate preview + confirm <code>
            FakeSender bulkSender = new FakeSender("Admin", true, true);
            handler.execute(bulkSender, "stonyperms", new String[]{"bulkupdate", "all", "delete", "where", "permission", "~~", "essentials.*"});
            assertTrue(bulkSender.awaitMessages(2, 5, TimeUnit.SECONDS));
            String confirmLine = bulkSender.messages.stream().filter(m -> m.contains("confirm ")).findFirst().orElseThrow();
            String code = confirmLine.replaceAll(".*confirm ([0-9a-f]+).*", "$1");
            FakeSender otherAdmin = new FakeSender("OtherAdmin", true, true);
            handler.execute(otherAdmin, "stonyperms", new String[]{"bulkupdate", "confirm", code});
            assertTrue(otherAdmin.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(otherAdmin.messages.getLast().contains("Invalid or expired"));
            handler.execute(bulkSender, "stonyperms", new String[]{"bulkupdate", "confirm", code});
            assertTrue(bulkSender.awaitMessages(3, 5, TimeUnit.SECONDS));
            assertTrue(bulkSender.messages.getLast().contains("Bulk update complete"));

            // bulkupdate --confirm bypasses preview
            FakeSender directBulk = new FakeSender("Admin", true, true);
            handler.execute(directBulk, "stonyperms", new String[]{"bulkupdate", "users", "update", "group", "mvp", "group == vip", "--confirm"});
            assertTrue(directBulk.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("POST /v1/bulkupdate:") && c.contains("\"dryRun\":false") && c.contains("\"mvp\"")));

            // permission settemp + modifier & unsettemp
            FakeSender permSet = new FakeSender("Admin", true, true);
            handler.execute(permSet, "stonyperms", new String[]{"user", "Steve", "permission", "settemp", "fly.use", "true", "1h", "accumulate", "server=lobby"});
            assertTrue(permSet.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.contains("/v1/users/Steve/permissions:") && c.contains("\"modifier\":\"accumulate\"")));

            FakeSender permUnset = new FakeSender("Admin", true, true);
            handler.execute(permUnset, "stonyperms", new String[]{"user", "Steve", "permission", "unsettemp", "fly.use", "server=lobby"});
            assertTrue(permUnset.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /v1/users/Steve/permissions?") && c.contains("tempOnly=true")));

            // parent settrack, cleartrack, removetemp
            FakeSender trkSet = new FakeSender("Admin", true, true);
            handler.execute(trkSet, "stonyperms", new String[]{"user", "Steve", "parent", "settrack", "donors", "mvp", "server=lobby"});
            assertTrue(trkSet.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("POST /v1/users/Steve/tracks/donors:") && c.contains("\"mvp\"")));

            FakeSender trkClear = new FakeSender("Admin", true, true);
            handler.execute(trkClear, "stonyperms", new String[]{"user", "Steve", "parent", "cleartrack", "donors"});
            assertTrue(trkClear.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /v1/users/Steve/tracks/donors")));

            FakeSender remTemp = new FakeSender("Admin", true, true);
            handler.execute(remTemp, "stonyperms", new String[]{"user", "Steve", "parent", "removetemp", "vip"});
            assertTrue(remTemp.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /v1/users/Steve/parents/vip?") && c.contains("tempOnly=true")));

            // meta settemp + modifier, addprefix (mode=add), addtempprefix (mode=add + modifier)
            FakeSender metaTemp = new FakeSender("Admin", true, true);
            handler.execute(metaTemp, "stonyperms", new String[]{"user", "Steve", "meta", "settemp", "color", "gold", "30m", "replace", "server=lobby"});
            assertTrue(metaTemp.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.contains("/v1/users/Steve/meta/color:") && c.contains("\"modifier\":\"replace\"")));

            FakeSender addPref = new FakeSender("Admin", true, true);
            handler.execute(addPref, "stonyperms", new String[]{"user", "Steve", "meta", "addprefix", "20", "&b[S]", "server=lobby"});
            assertTrue(addPref.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.contains("/v1/users/Steve/prefixes:") && c.contains("\"mode\":\"add\"")));

            FakeSender addTempPref = new FakeSender("Admin", true, true);
            handler.execute(addTempPref, "stonyperms", new String[]{"user", "Steve", "meta", "addtempprefix", "30", "&e[T]", "1h", "deny"});
            assertTrue(addTempPref.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.contains("/v1/users/Steve/prefixes:") && c.contains("\"mode\":\"add\"") && c.contains("\"modifier\":\"deny\"")));

            // track clone + group permission settemp modifier
            FakeSender trkClone = new FakeSender("Admin", true, true);
            handler.execute(trkClone, "stonyperms", new String[]{"track", "donors", "clone", "staff"});
            assertTrue(trkClone.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("POST /v1/tracks:") && c.contains("\"name\":\"staff\"")));

            assertTrue(handler.tabComplete(writer, new String[]{""}).containsAll(List.of("search", "bulkupdate", "sync", "networksync", "creategroup", "listgroups", "createtrack", "listtracks")));
            assertTrue(handler.tabComplete(writer, new String[]{"user", "Steve", "permission", ""}).containsAll(List.of("info", "check", "clear", "unsettemp")));
            assertTrue(handler.tabComplete(writer, new String[]{"user", "Steve", "parent", ""}).containsAll(List.of("info", "clear", "removetemp", "settrack", "cleartrack")));
            assertTrue(handler.tabComplete(writer, new String[]{"track", "donors", ""}).containsAll(List.of("append", "insert", "remove", "clear", "clone", "editor")));
        }
    }

    @Test
    void executesFullLuckPermsParityCommands() throws Exception {
        UUID steveId = UUID.randomUUID();
        UUID alexId = UUID.randomUUID();
        List<String> calls = new CopyOnWriteArrayList<>();

        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            String fullPath = query == null || query.isEmpty() ? path : path + "?" + query;
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(method + " " + fullPath + ":" + body);

            if (path.equals("/v1/groups") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":1,\"groups\":[{\"name\":\"default\",\"weight\":0},{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\"}]}");
            } else if (path.equals("/v1/groups") && method.equals("POST")) {
                respond(exchange, 201, "{\"revision\":2,\"group\":{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\"}}");
            } else if (path.equals("/v1/groups/vip") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":2,\"group\":{\"name\":\"vip\",\"weight\":50,\"displayName\":\"VIP\",\"nodes\":[{\"key\":\"essentials.fly\",\"value\":true}],\"parents\":[{\"group\":\"default\"}],\"prefixes\":[{\"priority\":50,\"value\":\"&6[VIP] \"}],\"meta\":{\"tier\":\"gold\"},\"metaEntries\":[{\"key\":\"tier\",\"value\":\"gold\"}]}}");
            } else if (path.equals("/v1/groups/vip/members") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":3,\"members\":[{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"permanent\":true}]}");
            } else if (path.startsWith("/v1/groups/")) {
                respond(exchange, 200, "{\"revision\":3,\"group\":{\"name\":\"vip\",\"weight\":60,\"displayName\":\"VIP+\"}}");
            } else if (path.equals("/v1/tracks") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":4,\"tracks\":[{\"name\":\"staff\",\"groups\":[\"default\",\"vip\"]}]}");
            } else if (path.equals("/v1/tracks") && method.equals("POST")) {
                respond(exchange, 201, "{\"revision\":5,\"track\":{\"name\":\"staff\",\"groups\":[]}}");
            } else if (path.equals("/v1/tracks/staff") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":5,\"track\":{\"name\":\"staff\",\"groups\":[\"default\",\"mod\"]}}");
            } else if (path.startsWith("/v1/tracks/")) {
                respond(exchange, 200, "{\"revision\":6,\"track\":{\"name\":\"staff\",\"groups\":[\"vip\",\"default\",\"mod\"]}}");
            } else if (path.equals("/v1/users/Steve") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":7,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\",\"nodes\":[{\"key\":\"essentials.fly\",\"value\":true}],\"parents\":[{\"group\":\"vip\"}],\"prefixes\":[{\"priority\":50,\"value\":\"&6[VIP] \"}],\"meta\":{\"nick\":\"Stevie\"},\"metaEntries\":[{\"key\":\"nick\",\"value\":\"Stevie\"}]}}");
            } else if (path.equals("/v1/users/Alex") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":7,\"user\":{\"uuid\":\"" + alexId + "\",\"username\":\"Alex\",\"primaryGroup\":\"default\"}}");
            } else if (path.endsWith("/check") && method.equals("POST")) {
                respond(exchange, 200, "{\"revision\":7,\"value\":\"true\",\"source\":\"group:vip\"}");
            } else if (path.startsWith("/v1/users/")) {
                respond(exchange, 200, "{\"revision\":8,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\"}}");
            } else if (path.equals("/v1/search") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":8,\"query\":\"group.vip\",\"groupHits\":[],\"userHits\":[{\"targetType\":\"user\",\"target\":\"Steve\",\"uuid\":\"" + steveId + "\",\"nodeKey\":\"group.vip\",\"value\":true}]}");
            } else if (path.equals("/v1/logs") && method.equals("GET")) {
                respond(exchange, 200, "{\"revision\":8,\"logs\":[{\"timestamp\":1700000000,\"actor\":\"console\",\"targetType\":\"user\",\"target\":\"Steve\",\"action\":\"Set fly.use\"}]}");
            } else if (path.equals("/v1/web/sessions") && method.equals("POST")) {
                respond(exchange, 201, "{\"url\":\"https://stonyperms.example/editor#session=abc\",\"expiresInSeconds\":1800}");
            } else {
                respond(exchange, 404, "{\"error\":\"not_found\"}");
            }
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(steveId);
            CommandHandler handler = new CommandHandler(rwApi, platform);

            // Top-level flat LuckPerms commands
            FakeSender s1 = new FakeSender("Admin", true, true);
            handler.execute(s1, "sp", new String[]{"creategroup", "vip", "50", "VIP"});
            assertTrue(s1.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s1.messages.getFirst().contains("Created group 'vip'"));

            FakeSender s2 = new FakeSender("Admin", true, true);
            handler.execute(s2, "sp", new String[]{"listgroups"});
            assertTrue(s2.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s2.messages.stream().anyMatch(m -> m.contains("vip")));

            FakeSender s3 = new FakeSender("Admin", true, true);
            handler.execute(s3, "sp", new String[]{"createtrack", "staff"});
            assertTrue(s3.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s3.messages.getFirst().contains("Created track 'staff'"));

            FakeSender s4 = new FakeSender("Admin", true, true);
            handler.execute(s4, "sp", new String[]{"listtracks"});
            assertTrue(s4.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s4.messages.stream().anyMatch(m -> m.contains("staff")));

            // Track insert & clear
            FakeSender s5 = new FakeSender("Admin", true, true);
            handler.execute(s5, "sp", new String[]{"t", "staff", "insert", "vip", "1"});
            assertTrue(s5.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("PUT /v1/tracks/staff:") && c.contains("[\"vip\",\"default\",\"mod\"]")));

            FakeSender s6 = new FakeSender("Admin", true, true);
            handler.execute(s6, "sp", new String[]{"track", "staff", "clear"});
            assertTrue(s6.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("PUT /v1/tracks/staff:") && c.contains("[]")));

            // User p/m aliases, permission check, meta info, showtracks, clone
            FakeSender s7 = new FakeSender("Admin", true, true);
            handler.execute(s7, "sp", new String[]{"u", "Steve", "p", "check", "essentials.fly"});
            assertTrue(s7.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s7.messages.getFirst().toLowerCase().contains("true"), s7.messages.toString());

            FakeSender s8 = new FakeSender("Admin", true, true);
            handler.execute(s8, "sp", new String[]{"user", "Steve", "m", "info"});
            assertTrue(s8.awaitMessages(10, 5, TimeUnit.SECONDS));
            assertTrue(s8.messages.stream().anyMatch(m -> m.contains("nick = Stevie")), s8.messages.toString());

            FakeSender s9 = new FakeSender("Admin", true, true);
            handler.execute(s9, "sp", new String[]{"user", "Steve", "showtracks"});
            assertTrue(s9.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s9.messages.stream().anyMatch(m -> m.contains("staff")));

            FakeSender s10 = new FakeSender("Admin", true, true);
            handler.execute(s10, "sp", new String[]{"user", "Steve", "clone", "Alex"});
            assertTrue(s10.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s10.messages.getFirst().contains("Cloned user 'Steve' to 'Alex'"));

            // Group listmembers, showtracks, clone, clear
            FakeSender s11 = new FakeSender("Admin", true, true);
            handler.execute(s11, "sp", new String[]{"g", "vip", "listmembers"});
            assertTrue(s11.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s11.messages.stream().anyMatch(m -> m.contains("Steve")));

            FakeSender s12 = new FakeSender("Admin", true, true);
            handler.execute(s12, "sp", new String[]{"group", "vip", "showtracks"});
            assertTrue(s12.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s12.messages.stream().anyMatch(m -> m.contains("staff")));

            FakeSender s13 = new FakeSender("Admin", true, true);
            handler.execute(s13, "sp", new String[]{"group", "vip", "clone", "mvp"});
            assertTrue(s13.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s13.messages.getFirst().contains("Cloned group 'vip' to 'mvp'"));

            FakeSender s14 = new FakeSender("Admin", true, true);
            handler.execute(s14, "sp", new String[]{"group", "vip", "clear"});
            assertTrue(s14.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s14.messages.getFirst().contains("Cleared"));

            // Log subcommands: recent, search, userhistory, notify
            FakeSender s15 = new FakeSender("Admin", true, true);
            handler.execute(s15, "sp", new String[]{"log", "userhistory", "Steve"});
            assertTrue(s15.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("GET /v1/logs?") && c.contains("targetType=user") && c.contains("target=Steve")));

            FakeSender s16 = new FakeSender("Admin", true, true);
            handler.execute(s16, "sp", new String[]{"history", "search", "fly"});
            assertTrue(s16.awaitMessages(2, 5, TimeUnit.SECONDS));
            assertTrue(s16.messages.stream().anyMatch(m -> m.contains("Set fly.use")));

            FakeSender s17 = new FakeSender("Admin", true, true);
            handler.execute(s17, "sp", new String[]{"log", "notify"});
            assertTrue(s17.awaitMessages(1, 5, TimeUnit.SECONDS));

            // reloadconfig, deletegroup, deletetrack
            FakeSender s18 = new FakeSender("Admin", true, true);
            handler.execute(s18, "sp", new String[]{"reloadconfig"});
            assertTrue(s18.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(s18.messages.getFirst().contains("reloaded"));

            FakeSender s19 = new FakeSender("Admin", true, true);
            handler.execute(s19, "sp", new String[]{"deletegroup", "vip"});
            assertTrue(s19.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /v1/groups/vip")));

            FakeSender s20 = new FakeSender("Admin", true, true);
            handler.execute(s20, "sp", new String[]{"deletetrack", "staff"});
            assertTrue(s20.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(calls.stream().anyMatch(c -> c.startsWith("DELETE /v1/tracks/staff")));
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static final class FakeSender {
        final String name;
        final boolean admin;
        final boolean write;
        final Set<String> extraPermissions;
        final List<String> messages = new CopyOnWriteArrayList<>();

        FakeSender(String name, boolean admin, boolean write) {
            this(name, admin, write, new String[0]);
        }

        FakeSender(String name, boolean admin, boolean write, String... extraPermissions) {
            this.name = name;
            this.admin = admin;
            this.write = write;
            this.extraPermissions = Set.of(extraPermissions);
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

    private static final class FakePlatform implements CommandPlatform {
        private final UUID steveId;
        final AtomicInteger refreshAllCalls = new AtomicInteger();
        final AtomicInteger reloadCalls = new AtomicInteger();
        final AtomicInteger reloadDataCalls = new AtomicInteger();

        FakePlatform(UUID steveId) {
            this.steveId = steveId;
        }

        @Override
        public boolean hasAdminPermission(Object sender) {
            return sender instanceof FakeSender fs && fs.admin;
        }

        @Override
        public boolean hasWritePermission(Object sender) {
            return sender instanceof FakeSender fs && fs.write;
        }

        @Override
        public boolean hasPermission(Object sender, String node) {
            return sender instanceof FakeSender fs
                    && (fs.admin || fs.extraPermissions.contains(node));
        }

        @Override
        public String actorName(Object sender) {
            return sender instanceof FakeSender fs ? fs.name : "console";
        }

        @Override
        public void sendMessage(Object sender, String message) {
            if (sender instanceof FakeSender fs) {
                fs.addMessage(message);
            }
        }

        @Override
        public List<String> onlinePlayerNames() {
            return List.of("Steve");
        }

        @Override
        public Optional<OnlinePlayerRef> findOnlinePlayer(String nameOrUuid) {
            if ("Steve".equalsIgnoreCase(nameOrUuid) || steveId.toString().equalsIgnoreCase(nameOrUuid)) {
                return Optional.of(new OnlinePlayerRef(steveId, "Steve", Map.of("server", "lobby")));
            }
            return Optional.empty();
        }

        @Override
        public void requestRefreshAll() {
            refreshAllCalls.incrementAndGet();
        }

        @Override
        public void requestRefreshPlayer(UUID uuid) {
        }

        @Override
        public boolean reload() {
            reloadCalls.incrementAndGet();
            return true;
        }

        @Override
        public boolean reloadData(String actor) {
            reloadDataCalls.incrementAndGet();
            requestRefreshAll();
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
    }

    @Test
    void standaloneReadOnlyAllowsLogTreeVerboseWhileBlockingMutations() throws Exception {
        Path tempDir = Files.createTempDirectory("sp-cmd-ro");
        var offlineCfg = new dev.stonyperms.core.local.StandaloneConfig(
                "json", tempDir, dev.stonyperms.core.local.DatabaseConfig.defaults(), "default", "stored",
                dev.stonyperms.core.local.StandaloneConfig.StackConfig.defaults(), true,
                dev.stonyperms.core.local.StandaloneConfig.DEFAULT_WEB_URL, 60L, "");
        try (var local = dev.stonyperms.core.local.LocalStonyPermsBackend.create(offlineCfg, null)) {
            executor = Executors.newSingleThreadExecutor();
            DefaultStonyPermsAPI roApi = new DefaultStonyPermsAPI(
                    new PermissionService(local, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    local, executor, false, "console", ignored -> {}, () -> {});
            FakePlatform platform = new FakePlatform(UUID.randomUUID());
            CommandHandler handler = new CommandHandler(roApi, platform);
            FakeSender admin = new FakeSender("Admin", true, false);

            List<String> top = handler.tabComplete(admin, new String[]{""});
            assertTrue(top.contains("log"));
            assertTrue(top.contains("tree"));
            assertTrue(top.contains("verbose"));
            assertFalse(top.contains("bulkupdate"));

            FakeSender logSender = new FakeSender("Admin", true, false);
            handler.execute(logSender, "sp", new String[]{"log", "5"});
            assertTrue(logSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(logSender.messages.getFirst().contains("Audit Logs"), logSender.messages.toString());

            FakeSender treeSender = new FakeSender("Admin", true, false);
            handler.execute(treeSender, "sp", new String[]{"tree", "."});
            assertTrue(treeSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(treeSender.messages.getFirst().contains("Permission tree"), treeSender.messages.toString());

            FakeSender verboseSender = new FakeSender("Admin", true, false);
            handler.execute(verboseSender, "sp", new String[]{"verbose", "paste"});
            assertTrue(verboseSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(verboseSender.messages.getFirst().contains("Verbose log"), verboseSender.messages.toString());

            FakeSender mutateSender = new FakeSender("Admin", true, true);
            handler.execute(mutateSender, "sp", new String[]{"group", "default", "permission", "set", "foo.bar", "true"});
            assertTrue(mutateSender.messages.getFirst().contains("write.enabled=false"));
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void bulkupdateTabCompletionUsesValidFieldsAndWhere() throws Exception {
        UUID steveId = UUID.randomUUID();
        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, 200, "{}"));
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            CommandHandler handler = new CommandHandler(rwApi, new FakePlatform(steveId));
            FakeSender writer = new FakeSender("Admin", true, true);

            assertEquals(List.of("permission", "server", "world"),
                    handler.tabComplete(writer, new String[]{"bulkupdate", "all", "update", ""}));
            assertEquals(List.of("where", "--confirm"),
                    handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", ""}));
            assertEquals(List.of("where", "--confirm"),
                    handler.tabComplete(writer, new String[]{"bulkupdate", "all", "update", "world", "nether", ""}));
            assertEquals(List.of("permission", "value", "server", "world"),
                    handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", "where", ""}));
            assertEquals(List.of("==", "!=", "~~", "!~"),
                    handler.tabComplete(writer, new String[]{"bulkupdate", "all", "delete", "where", "permission", ""}));
        }
    }

    @Test
    void applyEditsFileWorksInBridgeModeWithPathAndSymlinkChecks() throws Exception {
        Path tempDir = Files.createTempDirectory("sp-bridge-spedit");
        Path importsDir = tempDir.resolve("imports");
        Files.createDirectories(importsDir);
        Files.writeString(importsDir.resolve("batch.spedit"), "sp1:testcode");
        Path outside = tempDir.resolve("outside.spedit");
        Files.writeString(outside, "sp1:evil");
        Files.createSymbolicLink(importsDir.resolve("link.spedit"), outside);

        List<String> bodies = new CopyOnWriteArrayList<>();
        executor = Executors.newSingleThreadExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/editor/applyedits", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"ok\":true,\"revision\":42,\"groupsUpdated\":1,\"groupsDeleted\":0,\"tracksUpdated\":0,\"tracksDeleted\":0,\"usersUpdated\":0,\"usersDeleted\":0}");
        });
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789",
                Duration.ofSeconds(1), Duration.ofSeconds(2), tempDir)) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "console", ignored -> {}, () -> {});
            CommandHandler handler = new CommandHandler(rwApi, new FakePlatform(UUID.randomUUID()));

            FakeSender okSender = new FakeSender("Console", true, true);
            handler.execute(okSender, "sp", new String[]{"applyedits", "file", "batch"});
            assertTrue(okSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(okSender.messages.getFirst().contains("rev #42"), okSender.messages.toString());
            assertTrue(bodies.getFirst().contains("\"code\":\"sp1:testcode\""));

            FakeSender escapeSender = new FakeSender("Console", true, true);
            handler.execute(escapeSender, "sp", new String[]{"applyedits", "file", "../outside"});
            assertTrue(escapeSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(escapeSender.messages.getFirst().contains("Failed to apply edits"));

            FakeSender symlinkSender = new FakeSender("Console", true, true);
            handler.execute(symlinkSender, "sp", new String[]{"applyedits", "file", "link"});
            assertTrue(symlinkSender.awaitMessages(1, 5, TimeUnit.SECONDS));
            assertTrue(symlinkSender.messages.getFirst().contains("Failed to apply edits"));
            assertEquals(1, bodies.size());
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void standaloneAuthTierParityHealthErrorsAndSyncWording() throws Exception {
        Path tempDir = Files.createTempDirectory("sp-standalone-parity");
        executor = Executors.newSingleThreadExecutor();
        try {
            var config = new dev.stonyperms.core.local.StandaloneConfig(
                    tempDir, "default", "stored",
                    dev.stonyperms.core.local.StandaloneConfig.StackConfig.defaults(),
                    true, dev.stonyperms.core.local.StandaloneConfig.DEFAULT_WEB_URL, 60L);
            try (var backend = dev.stonyperms.core.local.LocalStonyPermsBackend.create(config, ignored -> {})) {
                DefaultStonyPermsAPI standaloneApi = new DefaultStonyPermsAPI(
                        new PermissionService(backend, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                        backend, executor, true, "test", ignored -> {}, () -> {});
                CommandHandler handler = new CommandHandler(standaloneApi, new FakePlatform(UUID.randomUUID()));

                // Scoped write-only player (admin=false, write=true): read/write allowed, admin denied
                FakeSender writeInfo = new FakeSender("Writer", false, true);
                handler.execute(writeInfo, "sp", new String[]{"info"});
                assertFalse(writeInfo.messages.getFirst().contains("do not have permission"), writeInfo.messages.toString());

                FakeSender writeHealth = new FakeSender("Writer", false, true);
                handler.execute(writeHealth, "sp", new String[]{"health"});
                assertTrue(writeHealth.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertTrue(writeHealth.messages.getFirst().contains("Standalone health: ok"), writeHealth.messages.toString());

                FakeSender writeGroupInfo = new FakeSender("Writer", false, true);
                handler.execute(writeGroupInfo, "sp", new String[]{"group", "default", "info"});
                assertTrue(writeGroupInfo.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertTrue(writeGroupInfo.messages.getFirst().contains("Group Info: default"), writeGroupInfo.messages.toString());

                for (String[] adminCmd : new String[][]{
                        {"reload"}, {"reloadconfig"}, {"sync"}, {"log"}, {"export", "out.json"}, {"import", "in.json"}
                }) {
                    FakeSender writeDenied = new FakeSender("Writer", false, true);
                    handler.execute(writeDenied, "sp", adminCmd);
                    assertFalse(writeDenied.messages.isEmpty(), "expected denial for " + String.join(" ", adminCmd));
                    assertTrue(writeDenied.messages.getFirst().contains("requires stonyperms."),
                            String.join(" ", adminCmd) + " -> " + writeDenied.messages);
                }

                // Fine-grained Gate read nodes authorize read-only helpers without write/admin.
                FakeSender infoOnly = new FakeSender("Helper", false, false, "stonyperms.info");
                handler.execute(infoOnly, "sp", new String[]{"info"});
                assertFalse(infoOnly.messages.getFirst().contains("do not have permission"), infoOnly.messages.toString());
                assertTrue(handler.tabComplete(infoOnly, new String[]{""}).contains("info"));
                assertFalse(handler.tabComplete(infoOnly, new String[]{""}).contains("sync"));
                FakeSender checkOnly = new FakeSender("Checker", false, false, "stonyperms.check");
                handler.execute(checkOnly, "sp", new String[]{"check", "Steve", "x.y"});
                assertTrue(checkOnly.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertFalse(checkOnly.messages.getFirst().contains("do not have permission"), checkOnly.messages.toString());
                FakeSender infoOnlyCheck = new FakeSender("Helper2", false, false, "stonyperms.info");
                handler.execute(infoOnlyCheck, "sp", new String[]{"check", "Steve", "x.y"});
                assertTrue(infoOnlyCheck.messages.getFirst().contains("requires stonyperms.check"),
                        infoOnlyCheck.messages.toString());
                FakeSender groupReader = new FakeSender("Reader", false, false, "stonyperms.group");
                handler.execute(groupReader, "sp", new String[]{"listgroups"});
                assertTrue(groupReader.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertFalse(groupReader.messages.getFirst().contains("do not have permission"), groupReader.messages.toString());
                assertTrue(handler.tabComplete(groupReader, new String[]{""}).contains("listgroups"));
                FakeSender syncOnly = new FakeSender("Syncer", false, false, "stonyperms.sync");
                handler.execute(syncOnly, "sp", new String[]{"sync"});
                assertTrue(syncOnly.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertTrue(syncOnly.messages.getFirst().contains("standalone storage"), syncOnly.messages.toString());

                // Scoped editor suggestions require the editor node in addition to subtree access.
                FakeSender userOnly = new FakeSender("UserOnly", false, false, "stonyperms.user");
                assertFalse(handler.tabComplete(userOnly, new String[]{"user", "Steve", ""}).contains("editor"));
                FakeSender userEditor = new FakeSender("UserEditor", false, false, "stonyperms.user", "stonyperms.editor");
                assertTrue(handler.tabComplete(userEditor, new String[]{"user", "Steve", ""}).contains("editor"));
                FakeSender groupOnly = new FakeSender("GroupOnly", false, false, "stonyperms.group");
                assertFalse(handler.tabComplete(groupOnly, new String[]{"group", "default", ""}).contains("editor"));
                FakeSender trackOnly = new FakeSender("TrackOnly", false, false, "stonyperms.track");
                assertFalse(handler.tabComplete(trackOnly, new String[]{"track", "ranks", ""}).contains("editor"));

                // Gate intentionally authorizes import through its own node, not generic write.
                FakeSender importOnly = new FakeSender("Importer", false, false, "stonyperms.import");
                handler.execute(importOnly, "sp", new String[]{"import", "missing.json"});
                assertTrue(importOnly.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertFalse(importOnly.messages.getFirst().contains("do not have permission"),
                        importOnly.messages.toString());

                // Standalone lookup errors strip [code] (HTTP 404) bridge jargon
                FakeSender adminLookup = new FakeSender("Admin", true, true);
                handler.execute(adminLookup, "sp", new String[]{"group", "nonexistent", "info"});
                assertTrue(adminLookup.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertTrue(adminLookup.messages.getFirst().contains("group not found"), adminLookup.messages.toString());
                assertFalse(adminLookup.messages.getFirst().contains("HTTP 404"), adminLookup.messages.toString());

                // Standalone sync wording does not mention proxy cache
                FakeSender adminSync = new FakeSender("Admin", true, true);
                handler.execute(adminSync, "sp", new String[]{"sync"});
                assertTrue(adminSync.awaitMessages(1, 5, TimeUnit.SECONDS));
                assertTrue(adminSync.messages.getFirst().contains("standalone storage"), adminSync.messages.toString());
                assertFalse(adminSync.messages.getFirst().contains("proxy"), adminSync.messages.toString());

                // Missing <node> and invalid boolean/duration errors are explicit
                FakeSender adminMissingNode = new FakeSender("Admin", true, true);
                handler.execute(adminMissingNode, "sp", new String[]{"group", "default", "perm", "set"});
                assertTrue(adminMissingNode.messages.getFirst().contains("permission set <node>"), adminMissingNode.messages.toString());

                FakeSender adminBadValue = new FakeSender("Admin", true, true);
                handler.execute(adminBadValue, "sp", new String[]{"group", "default", "perm", "set", "foo.bar", "notabool"});
                assertTrue(adminBadValue.messages.getFirst().contains("Invalid value or duration 'notabool'"), adminBadValue.messages.toString());
                // Drain queued async tasks before closing the local backend
                executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            }
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
