package dev.stonyperms.paper;

import com.sun.net.httpserver.HttpServer;
import dev.stonyperms.api.DefaultStonyPermsAPI;
import dev.stonyperms.core.PermissionService;
import dev.stonyperms.core.Contexts;
import dev.stonyperms.core.GroupRecord;
import dev.stonyperms.core.GroupRef;
import dev.stonyperms.core.Node;
import dev.stonyperms.core.PermissionResolver;
import dev.stonyperms.core.PriorityMeta;
import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.SnapshotCache;
import dev.stonyperms.core.StonyPermsClient;
import dev.stonyperms.core.UserInfo;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StonyPermsVaultTest {

    private HttpServer server;
    private ExecutorService executor;

    @AfterEach
    void cleanup() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void readsCachedNonBlockingAndFailsClosedOnWriteDisabled() throws Exception {
        UUID steveId = UUID.randomUUID();
        List<String> httpHits = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            httpHits.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        executor = Executors.newSingleThreadExecutor();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        SnapshotCache cache = new SnapshotCache(60_000);
        Map<String, String> ctx = Map.of("server", "lobby", "world", "hub");
        Snapshot snap = new Snapshot(
                1, 3, "", 30,
                new UserInfo(steveId.toString(), "Steve", "vip", false,
                        Map.of("tokens", "42", "rate", "2.5", "featured", "true"), "&a[VIP] ", " &7*"),
                List.of(new GroupRef("vip", "VIP", 50), new GroupRef("default", "Default", 0)),
                List.of(new Node("vault.node", true, ctx, 0, "group:vip", 50, false)));
        cache.put(new SnapshotCache.Key(steveId, Contexts.key(ctx)), snap, null, System.currentTimeMillis());

        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);

        VaultPlayerLookup lookup = new VaultPlayerLookup() {
            @Override
            public Optional<UUID> findUuidByName(String playerName) {
                return "Steve".equalsIgnoreCase(playerName) ? Optional.of(steveId) : Optional.empty();
            }

            @Override
            public Optional<String> onlineWorld(UUID uuid) {
                return steveId.equals(uuid) ? Optional.of("hub") : Optional.empty();
            }
        };

        try (StonyPermsClient client = new StonyPermsClient(base, "read-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI roApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, cache, new PermissionResolver(), true, true),
                    client, executor, false, "paper", ignored -> {}, () -> {});

            StonyPermsVaultPermission perms = new StonyPermsVaultPermission(
                    plugin, roApi, lookup, p -> ctx, w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));
            perms.updateGroupsCache(List.of(new GroupRecord(
                    "vip", "VIP", 50, List.of(),
                    List.of(new Node("group.perm", true, Map.of(), 0, "group:vip", 50, false)),
                    Map.of("color", "green"),
                    List.of(new PriorityMeta(50, "&a[VIP] ", 0, Map.of())),
                    List.of())));
            StonyPermsVaultChat chat = new StonyPermsVaultChat(
                    perms, roApi, lookup, w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));

            Player online = mock(Player.class);
            World world = mock(World.class);
            when(world.getName()).thenReturn("hub");
            when(online.getUniqueId()).thenReturn(steveId);
            when(online.getWorld()).thenReturn(world);

            assertTrue(perms.playerHas("hub", "Steve", "vault.node"));
            assertTrue(perms.playerHas((String) null, "Steve", "vault.node"));
            assertTrue(perms.playerHas(online, "vault.node"));
            assertTrue(perms.playerInGroup("hub", "Steve", "vip"));
            assertEquals("vip", perms.getPrimaryGroup("hub", "Steve"));
            assertArrayEquals(new String[]{"vip", "default"}, perms.getPlayerGroups("hub", "Steve"));
            assertArrayEquals(new String[]{"vip"}, perms.getGroups());
            assertTrue(perms.groupHas("hub", "vip", "group.perm"));

            assertEquals("&a[VIP] ", chat.getPlayerPrefix((String) null, "Steve"));
            assertEquals(" &7*", chat.getPlayerSuffix("hub", "Steve"));
            assertEquals(42, chat.getPlayerInfoInteger("hub", "Steve", "tokens", 0));
            assertEquals(2.5, chat.getPlayerInfoDouble("hub", "Steve", "rate", 0.0));
            assertTrue(chat.getPlayerInfoBoolean("hub", "Steve", "featured", false));
            assertEquals("&a[VIP] ", chat.getGroupPrefix("hub", "vip"));
            assertEquals("green", chat.getGroupInfoString("hub", "vip", "color", ""));

            // Fail-closed writes
            assertFalse(perms.playerAdd("hub", "Steve", "extra.perm"));
            assertFalse(perms.playerRemove("hub", "Steve", "extra.perm"));
            assertFalse(perms.playerAddGroup("hub", "Steve", "mvp"));
            assertFalse(perms.playerRemoveGroup("hub", "Steve", "vip"));
            assertFalse(perms.groupAdd("hub", "vip", "extra.perm"));
            assertFalse(perms.groupRemove("hub", "vip", "extra.perm"));
            chat.setPlayerPrefix("hub", "Steve", "&c[Admin] ");
            chat.setPlayerInfoString("hub", "Steve", "tokens", "99");
            assertTrue(httpHits.isEmpty());
        }
    }

    @Test
    void dispatchesAsyncWritesWhenWriteEnabled() throws Exception {
        UUID steveId = UUID.randomUUID();
        CountDownLatch fourWrites = new CountDownLatch(4);
        List<String> calls = new CopyOnWriteArrayList<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            String resp = exchange.getRequestURI().getPath().startsWith("/v1/users/")
                    ? "{\"revision\":10,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\"}}"
                    : "{\"revision\":10,\"group\":{\"name\":\"vip\",\"weight\":50}}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            fourWrites.countDown();
        });
        server.start();

        executor = Executors.newSingleThreadExecutor();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);

        OfflinePlayer offline = mock(OfflinePlayer.class);
        when(offline.getUniqueId()).thenReturn(steveId);

        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "vault", ignored -> {}, () -> {});

            StonyPermsVaultPermission perms = new StonyPermsVaultPermission(
                    plugin, rwApi, name -> Optional.of(steveId), p -> Map.of(), w -> Map.of());
            StonyPermsVaultChat chat = new StonyPermsVaultChat(perms, rwApi, name -> Optional.of(steveId), w -> Map.of());

            assertTrue(perms.playerAdd("hub", offline, "vault.fly"));
            assertTrue(perms.playerAddGroup("hub", offline, "vip"));
            chat.setPlayerPrefix("hub", offline, "&a[VIP] ");
            chat.setPlayerInfoString("hub", offline, "badge", "star");

            assertTrue(fourWrites.await(5, TimeUnit.SECONDS));
            assertTrue(calls.contains("POST /v1/users/" + steveId + "/permissions"));
            assertTrue(calls.contains("POST /v1/users/" + steveId + "/parents"));
            assertTrue(calls.contains("POST /v1/users/" + steveId + "/prefixes"));
            assertTrue(calls.contains("PUT /v1/users/" + steveId + "/meta/badge"));
        }
    }

    @Test
    void groupHasUsesFullEngineAndChatPassesWorldContextAndMetaEntries() throws Exception {
        UUID steveId = UUID.randomUUID();
        List<String> calls = new CopyOnWriteArrayList<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath()
                    + (query == null ? "" : "?" + query) + " " + body);
            String resp = exchange.getRequestURI().getRawPath().startsWith("/v1/users/")
                    ? "{\"revision\":10,\"user\":{\"uuid\":\"" + steveId + "\",\"username\":\"Steve\",\"primaryGroup\":\"vip\"}}"
                    : "{\"revision\":10,\"group\":{\"name\":\"vip\",\"weight\":50}}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        executor = Executors.newSingleThreadExecutor();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);

        try (StonyPermsClient client = new StonyPermsClient(
                base, "read-token-0123456789", "write-token-0123456789", Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            DefaultStonyPermsAPI rwApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, new SnapshotCache(60_000), new PermissionResolver(), true, true),
                    client, executor, true, "vault", ignored -> {}, () -> {});

            StonyPermsVaultPermission perms = new StonyPermsVaultPermission(
                    plugin, rwApi, name -> Optional.of(steveId), p -> Map.of(),
                    w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));
            GroupRecord baseGrp = new GroupRecord(
                    "base", "Base", 10, List.of(),
                    List.of(
                            new Node("base.wild.*", true, Map.of(), 0, "group:base", 10, false),
                            new Node("r=^region\\.plot[0-9]+$", true, Map.of("world", "nether"), 0, "group:base", 10, false),
                            new Node("base.expired", true, Map.of(), 1000L, "group:base", 10, false)),
                    Map.of("Tier", "bronze"),
                    List.of(),
                    List.of(),
                    List.of(new dev.stonyperms.core.MetaEntry("Tier", "gold", 10, 0L, Map.of("world", "nether"))));
            GroupRecord vipGrp = new GroupRecord(
                    "vip", "VIP", 50,
                    List.of(new dev.stonyperms.core.ParentEntry("base", 0L, Map.of())),
                    List.of(),
                    Map.of("Fallback", "yes"),
                    List.of(),
                    List.of(),
                    List.of(new dev.stonyperms.core.MetaEntry("Tag", "nether-vip", 20, 0L, Map.of("world", "nether"))));
            perms.updateGroupsCache(List.of(baseGrp, vipGrp));
            StonyPermsVaultChat chat = new StonyPermsVaultChat(
                    perms, rwApi, name -> Optional.of(steveId),
                    w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));

            // Full engine evaluation for groupHas: inheritance, wildcard, regex, context, expiry
            assertTrue(perms.groupHas("hub", "vip", "base.wild.jump"));
            assertTrue(perms.groupHas("nether", "vip", "region.plot42"));
            assertFalse(perms.groupHas("hub", "vip", "region.plot42"));
            assertFalse(perms.groupHas("hub", "vip", "base.expired"));

            // getGroupInfoString honors metaEntries, world context, and case-insensitive key lookup
            assertEquals("nether-vip", chat.getGroupInfoString("nether", "vip", "tag", "none"));
            assertEquals("none", chat.getGroupInfoString("hub", "vip", "tag", "none"));
            assertEquals("yes", chat.getGroupInfoString("hub", "vip", "fallback", "none"));

            // Write and remove methods propagate world context instead of dropping it
            chat.setPlayerInfoString("nether", "Steve", "home", "bastion");
            chat.setPlayerInfoString("nether", "Steve", "home", null);
            chat.setGroupInfoString("nether", "vip", "motd", "hot");
            chat.setGroupInfoString("nether", "vip", "motd", null);
            chat.setPlayerPrefix("nether", "Steve", null);
            chat.setPlayerSuffix("nether", "Steve", null);
            chat.setGroupPrefix("nether", "vip", null);
            chat.setGroupSuffix("nether", "vip", null);

            long deadline = System.currentTimeMillis() + 5000;
            while (calls.size() < 8 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(8, calls.size(), calls.toString());
            for (String call : calls) {
                assertTrue(call.contains("nether"), "missing world context in: " + call);
            }
        }
    }

    @Test
    void onlineVaultReadsUseFullPlayerContextsIncludingGamemode() {
        UUID steveId = UUID.randomUUID();
        Map<String, String> fullCtx = Map.of(
                "server", "lobby",
                "world", "hub",
                "dimension-type", "overworld",
                "gamemode", "survival");
        Map<String, String> otherWorldCtx = Map.of("server", "lobby", "world", "nether");
        SnapshotCache cache = new SnapshotCache(60_000);
        Snapshot snap = new Snapshot(
                1, 5, "", 30,
                new UserInfo(steveId.toString(), "Steve", "vip", false, Map.of("rank", "pro"), "&a[VIP] ", ""),
                List.of(new GroupRef("vip", "VIP", 50)),
                List.of(new Node("vault.gamemode", true, fullCtx, 0, "user", 0, true)));
        cache.put(new SnapshotCache.Key(steveId, Contexts.key(fullCtx)), snap, null, System.currentTimeMillis());

        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try (StonyPermsClient client = new StonyPermsClient(
                URI.create("http://127.0.0.1:1"), "read-token-0123456789", Duration.ofMillis(100), Duration.ofMillis(100))) {
            DefaultStonyPermsAPI roApi = new DefaultStonyPermsAPI(
                    new PermissionService(client, cache, new PermissionResolver(), true, true),
                    client, exec, false, "paper", ignored -> {}, () -> {});
            VaultPlayerLookup lookup = new VaultPlayerLookup() {
                @Override
                public Optional<UUID> findUuidByName(String playerName) {
                    return "Steve".equalsIgnoreCase(playerName) ? Optional.of(steveId) : Optional.empty();
                }

                @Override
                public Optional<String> onlineWorld(UUID uuid) {
                    return steveId.equals(uuid) ? Optional.of("hub") : Optional.empty();
                }

                @Override
                public Optional<Map<String, String>> onlineContexts(UUID uuid) {
                    return steveId.equals(uuid) ? Optional.of(fullCtx) : Optional.empty();
                }
            };
            StonyPermsVaultPermission perms = new StonyPermsVaultPermission(
                    plugin, roApi, lookup, p -> fullCtx,
                    w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));
            StonyPermsVaultChat chat = new StonyPermsVaultChat(
                    perms, roApi, lookup,
                    w -> w == null ? Map.of("server", "lobby") : Map.of("server", "lobby", "world", w));

            // Matching world (explicit or null) uses full online context including gamemode/dimension-type
            assertTrue(perms.playerHas("hub", "Steve", "vault.gamemode"));
            assertTrue(perms.playerHas((String) null, "Steve", "vault.gamemode"));
            assertEquals("&a[VIP] ", chat.getPlayerPrefix("hub", "Steve"));
            assertEquals("pro", chat.getPlayerInfoString((String) null, "Steve", "rank", "none"));

            // Different world falls back to {server, world} instead of reusing hub's gamemode context
            assertFalse(perms.playerHas("nether", "Steve", "vault.gamemode"));
            assertFalse(cache.lookup(new SnapshotCache.Key(steveId, Contexts.key(otherWorldCtx)), System.currentTimeMillis()).present());
        } finally {
            exec.shutdownNow();
        }
    }
}
