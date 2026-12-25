package dev.stonyperms.paper;

import dev.stonyperms.core.Snapshot;
import dev.stonyperms.core.UserInfo;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FoliaCompatibilityTest {

    @Test
    void pluginDescriptorDeclaresFoliaSupportAndPaperFoliaDescription() throws Exception {
        Map<String, Object> root = descriptor();
        assertEquals(Boolean.TRUE, root.get("folia-supported"));
        String description = String.valueOf(root.get("description"));
        assertTrue(description.contains("Paper"), description);
        assertTrue(description.contains("Folia"), description);
    }

    @Test
    void schedulerUsesNativePaperAndFoliaSchedulersWithoutBukkitScheduler() {
        FoliaHarness harness = new FoliaHarness();
        PaperScheduler scheduler = new PaperScheduler(harness.plugin, harness.server);

        AtomicInteger asyncRuns = new AtomicInteger();
        ScheduledTask asyncTask = scheduler.runAsync(asyncRuns::incrementAndGet);
        assertNotNull(asyncTask);
        assertEquals(1, asyncRuns.get());
        verify(harness.async).runNow(eq(harness.plugin), any());

        AtomicInteger globalRuns = new AtomicInteger();
        scheduler.runGlobal(globalRuns::incrementAndGet);
        assertEquals(1, globalRuns.get());
        verify(harness.global).execute(eq(harness.plugin), any(Runnable.class));

        AtomicInteger playerRuns = new AtomicInteger();
        ScheduledTask playerTask = scheduler.runForPlayer(harness.player, playerRuns::incrementAndGet);
        assertNotNull(playerTask);
        assertEquals(1, playerRuns.get());
        verify(harness.entity).run(eq(harness.plugin), any(), isNull());

        verify(harness.server, never()).getScheduler();
    }

    @Test
    void timersUsePaperAndFoliaSchedulerUnits() {
        FoliaHarness harness = new FoliaHarness();
        PaperScheduler scheduler = new PaperScheduler(harness.plugin, harness.server);

        AtomicInteger asyncTicks = new AtomicInteger();
        ScheduledTask asyncTimer = scheduler.runAsyncTimer(asyncTicks::incrementAndGet, 5L, 300L);
        assertNotNull(asyncTimer);
        assertEquals(1, asyncTicks.get());
        verify(harness.async).runAtFixedRate(
                eq(harness.plugin), any(), eq(5L), eq(300L), eq(TimeUnit.SECONDS));

        AtomicInteger globalTicks = new AtomicInteger();
        ScheduledTask globalTimer = scheduler.runGlobalTimer(globalTicks::incrementAndGet, 20L, 40L);
        assertNotNull(globalTimer);
        assertEquals(1, globalTicks.get());
        verify(harness.global).runAtFixedRate(eq(harness.plugin), any(), eq(20L), eq(40L));

        AtomicInteger playerTicks = new AtomicInteger();
        ScheduledTask playerLater = scheduler.runForPlayerLater(
                harness.player, playerTicks::incrementAndGet, 7L);
        assertNotNull(playerLater);
        assertEquals(1, playerTicks.get());
        verify(harness.entity).runDelayed(eq(harness.plugin), any(), isNull(), eq(7L));

        verify(harness.server, never()).getScheduler();
    }

    @Test
    void cancelAllCancelsPendingHandlesAndBothRegionSchedulersAndPrunesCompletedOneShots() {
        Plugin plugin = mock(Plugin.class);
        Server server = mock(Server.class);
        AsyncScheduler async = mock(AsyncScheduler.class);
        GlobalRegionScheduler global = mock(GlobalRegionScheduler.class);
        Player player = mock(Player.class);
        EntityScheduler entity = mock(EntityScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getAsyncScheduler()).thenReturn(async);
        when(server.getGlobalRegionScheduler()).thenReturn(global);
        when(player.getScheduler()).thenReturn(entity);
        doThrow(new UnsupportedOperationException("Folia does not support BukkitScheduler"))
                .when(server).getScheduler();

        ScheduledTask pendingAsync = mock(ScheduledTask.class);
        ScheduledTask pendingGlobal = mock(ScheduledTask.class);
        ScheduledTask pendingEntity = mock(ScheduledTask.class);
        when(async.runNow(eq(plugin), any())).thenReturn(pendingAsync);
        when(global.runAtFixedRate(eq(plugin), any(), anyLong(), anyLong())).thenReturn(pendingGlobal);
        when(entity.run(eq(plugin), any(), isNull())).thenReturn(pendingEntity);

        PaperScheduler scheduler = new PaperScheduler(plugin, server);
        ScheduledTask asyncTask = scheduler.runAsync(() -> {});
        ScheduledTask globalTask = scheduler.runGlobalTimer(() -> {}, 0L, 20L);
        ScheduledTask entityTask = scheduler.runForPlayer(player, () -> {});

        // Zero-tick initial delay must be clamped to >=1 tick per Paper/Folia contract
        verify(global).runAtFixedRate(eq(plugin), any(), eq(1L), eq(20L));
        assertEquals(3, scheduler.trackedCount());

        scheduler.cancelAll();

        assertEquals(0, scheduler.trackedCount());
        verify(asyncTask).cancel();
        verify(globalTask).cancel();
        verify(entityTask).cancel();
        verify(async).cancelTasks(plugin);
        verify(global).cancelTasks(plugin);
        verify(server, never()).getScheduler();

        // Completed one-shot tasks must not leak in the tracked set
        FoliaHarness immediate = new FoliaHarness();
        PaperScheduler immediateScheduler = new PaperScheduler(immediate.plugin, immediate.server);
        immediateScheduler.runAsync(() -> {});
        immediateScheduler.runForPlayer(immediate.player, () -> {});
        immediateScheduler.runForPlayerLater(immediate.player, () -> {}, 0L);
        verify(immediate.entity).runDelayed(eq(immediate.plugin), any(), isNull(), eq(1L));
        assertEquals(0, immediateScheduler.trackedCount());
    }

    @Test
    void nullSchedulersFallBackGracefullyForUnitTestsWithoutLegacyBukkitScheduler() {
        Plugin plugin = mock(Plugin.class);
        Server server = mock(Server.class);
        doThrow(new UnsupportedOperationException("Folia does not support BukkitScheduler"))
                .when(server).getScheduler();
        Player player = mock(Player.class);
        when(player.getScheduler()).thenReturn(null);

        PaperScheduler scheduler = new PaperScheduler(plugin, server);
        AtomicInteger runs = new AtomicInteger();

        assertDoesNotThrow(() -> {
            scheduler.runAsync(runs::incrementAndGet);
            scheduler.runGlobal(runs::incrementAndGet);
            scheduler.runForPlayer(player, runs::incrementAndGet);
        });
        assertEquals(3, runs.get());
        verify(server, never()).getScheduler();
    }

    @Test
    void runForPlayerFallsBackToGlobalSchedulerOnlyWhenEntitySchedulerIsNull() {
        FoliaHarness harness = new FoliaHarness();
        when(harness.player.getScheduler()).thenReturn(null);
        when(harness.global.run(eq(harness.plugin), any())).thenAnswer(invocation -> {
            Consumer<ScheduledTask> consumer = invocation.getArgument(1);
            consumer.accept(mock(ScheduledTask.class));
            return mock(ScheduledTask.class);
        });
        PaperScheduler scheduler = new PaperScheduler(harness.plugin, harness.server);
        AtomicInteger runs = new AtomicInteger();

        scheduler.runForPlayer(harness.player, runs::incrementAndGet);

        assertEquals(1, runs.get());
        verify(harness.global).run(eq(harness.plugin), any());
        verify(harness.server, never()).getScheduler();
    }

    @Test
    void foliaDetectionLooksForRegionizedServerClass() {
        assertFalse(PaperScheduler.detectFolia(PaperScheduler.class.getClassLoader()));
        ClassLoader foliaLoader = new ClassLoader(null) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (PaperScheduler.FOLIA_SERVER_CLASS.equals(name)) {
                    return Object.class;
                }
                throw new ClassNotFoundException(name);
            }
        };
        assertTrue(PaperScheduler.detectFolia(foliaLoader));

        Plugin plugin = mock(Plugin.class);
        Server server = mock(Server.class);
        assertEquals("Paper", new PaperScheduler(plugin, server).platformName());
    }

    @Test
    void userUpdateEventConstructsCleanlyForSyncAndAsyncFoliaDispatch() {
        Player player = mock(Player.class);
        Snapshot snapshot = new Snapshot(1, 7, "", 30,
                new UserInfo(UUID.randomUUID().toString(), "Steve", "vip", false, Map.of(), "", ""),
                List.of(), List.of());

        StonyPermsUserUpdateEvent sync = assertDoesNotThrow(
                () -> new StonyPermsUserUpdateEvent(player, snapshot, 6L));
        assertFalse(sync.isAsynchronous());
        assertEquals(6L, sync.getPreviousRevision());

        StonyPermsUserUpdateEvent async = assertDoesNotThrow(
                () -> new StonyPermsUserUpdateEvent(player, snapshot, 6L, true));
        assertTrue(async.isAsynchronous());
        assertEquals(player, async.getPlayer());
        assertEquals(snapshot, async.getSnapshot());
    }

    @Test
    void mainSourcesNeverReferenceLegacyBukkitSchedulerOrScoreboardManager() throws Exception {
        Path root = Path.of("src/main/java");
        if (!Files.isDirectory(root)) {
            root = Path.of("paper/src/main/java");
        }
        assertTrue(Files.isDirectory(root), "main source root not found: " + root);

        Pattern legacyGetScheduler = Pattern.compile("(?<!player)\\.getScheduler\\s*\\(");
        try (Stream<Path> files = Files.walk(root)) {
            List<Path> sources = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .toList();
            assertFalse(sources.isEmpty());
            for (Path sourcePath : sources) {
                String source = Files.readString(sourcePath, StandardCharsets.UTF_8);
                assertFalse(source.contains("Bukkit.getScheduler"),
                        "legacy Bukkit.getScheduler in " + sourcePath);
                assertFalse(source.contains("getServer().getScheduler"),
                        "legacy server scheduler in " + sourcePath);
                assertFalse(source.contains("Bukkit.getScoreboardManager"),
                        "unguarded scoreboard manager in " + sourcePath);
                Matcher matcher = legacyGetScheduler.matcher(source);
                assertFalse(matcher.find(),
                        "unexpected .getScheduler() in " + sourcePath + ": "
                                + (matcher.reset().find() ? source.substring(
                                Math.max(0, matcher.start() - 20), matcher.end()) : ""));
            }
        }
    }

    private static Map<String, Object> descriptor() throws Exception {
        try (InputStream stream = FoliaCompatibilityTest.class.getResourceAsStream("/plugin.yml")) {
            assertNotNull(stream, "plugin.yml must be on the test classpath");
            String text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return new Yaml().load(text);
        }
    }

    private static final class FoliaHarness {
        final Plugin plugin = mock(Plugin.class);
        final Server server = mock(Server.class);
        final AsyncScheduler async = mock(AsyncScheduler.class);
        final GlobalRegionScheduler global = mock(GlobalRegionScheduler.class);
        final Player player = mock(Player.class);
        final EntityScheduler entity = mock(EntityScheduler.class);

        FoliaHarness() {
            when(plugin.getServer()).thenReturn(server);
            when(server.getAsyncScheduler()).thenReturn(async);
            when(server.getGlobalRegionScheduler()).thenReturn(global);
            when(player.getScheduler()).thenReturn(entity);
            doThrow(new UnsupportedOperationException("Folia does not support BukkitScheduler"))
                    .when(server).getScheduler();

            when(async.runNow(eq(plugin), any())).thenAnswer(invocation -> {
                Consumer<ScheduledTask> consumer = invocation.getArgument(1);
                consumer.accept(mock(ScheduledTask.class));
                return mock(ScheduledTask.class);
            });
            when(async.runAtFixedRate(eq(plugin), any(), anyLong(), anyLong(), any(TimeUnit.class)))
                    .thenAnswer(invocation -> {
                        Consumer<ScheduledTask> consumer = invocation.getArgument(1);
                        consumer.accept(mock(ScheduledTask.class));
                        return mock(ScheduledTask.class);
                    });
            doAnswer(invocation -> {
                Runnable runnable = invocation.getArgument(1);
                runnable.run();
                return null;
            }).when(global).execute(eq(plugin), any(Runnable.class));
            when(global.runAtFixedRate(eq(plugin), any(), anyLong(), anyLong()))
                    .thenAnswer(invocation -> {
                        Consumer<ScheduledTask> consumer = invocation.getArgument(1);
                        consumer.accept(mock(ScheduledTask.class));
                        return mock(ScheduledTask.class);
                    });
            when(entity.run(eq(plugin), any(), isNull())).thenAnswer(invocation -> {
                Consumer<ScheduledTask> consumer = invocation.getArgument(1);
                consumer.accept(mock(ScheduledTask.class));
                return mock(ScheduledTask.class);
            });
            when(entity.runDelayed(eq(plugin), any(), isNull(), anyLong()))
                    .thenAnswer(invocation -> {
                        Consumer<ScheduledTask> consumer = invocation.getArgument(1);
                        consumer.accept(mock(ScheduledTask.class));
                        return mock(ScheduledTask.class);
                    });
        }
    }
}
