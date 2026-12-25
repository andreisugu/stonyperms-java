package dev.stonyperms.paper;

import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Thread / region scheduler abstraction for Paper and Folia.
 *
 * <p>Uses only Paper's native Folia scheduler API ({@link AsyncScheduler},
 * {@link GlobalRegionScheduler}, and {@link EntityScheduler}), which is available on both Paper
 * and Folia. The legacy {@code BukkitScheduler} is never touched
 * because Folia throws {@link UnsupportedOperationException} for it.</p>
 */
public final class PaperScheduler {

    /** Folia-only server class used for runtime platform detection. */
    static final String FOLIA_SERVER_CLASS = "io.papermc.paper.threadedregions.RegionizedServer";

    private final Plugin plugin;
    private final Server server;
    private final Set<ScheduledTask> tracked = ConcurrentHashMap.newKeySet();

    public PaperScheduler(Plugin plugin) {
        this(plugin, plugin.getServer());
    }

    PaperScheduler(Plugin plugin, Server server) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.server = server;
    }

    /** Runtime Folia detection; false on regular Paper. */
    public static boolean isFolia() {
        return detectFolia(PaperScheduler.class.getClassLoader());
    }

    static boolean detectFolia(ClassLoader classLoader) {
        ClassLoader loader = classLoader == null
                ? ClassLoader.getSystemClassLoader()
                : classLoader;
        try {
            loader.loadClass(FOLIA_SERVER_CLASS);
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    public String platformName() {
        return isFolia() ? "Folia" : "Paper";
    }

    // -------------------------------------------------------------------------
    // AsyncScheduler
    // -------------------------------------------------------------------------

    /** Runs a task on Paper's async pool / Folia's async scheduler. */
    public ScheduledTask runAsync(Runnable task) {
        Objects.requireNonNull(task, "task");
        AsyncScheduler scheduler = asyncScheduler();
        if (scheduler == null) {
            task.run();
            return null;
        }
        return runOneShot(task, wrapped -> scheduler.runNow(plugin, wrapped));
    }

    /** Repeating async task; delays and period are expressed in seconds. */
    public ScheduledTask runAsyncTimer(Runnable task, long initialDelaySec, long periodSec) {
        Objects.requireNonNull(task, "task");
        AsyncScheduler scheduler = asyncScheduler();
        if (scheduler == null) {
            task.run();
            return null;
        }
        long delay = Math.max(0L, initialDelaySec);
        long period = Math.max(1L, periodSec);
        return track(scheduler.runAtFixedRate(
                plugin, scheduled -> task.run(), delay, period, TimeUnit.SECONDS));
    }

    // -------------------------------------------------------------------------
    // GlobalRegionScheduler
    // -------------------------------------------------------------------------

    /** Runs a task on the global region thread (the main thread on Paper). */
    public void runGlobal(Runnable task) {
        Objects.requireNonNull(task, "task");
        GlobalRegionScheduler scheduler = globalScheduler();
        if (scheduler == null) {
            task.run();
            return;
        }
        scheduler.execute(plugin, task);
    }

    /** Runs a task once after a delay measured in server ticks (minimum 1 tick per Paper/Folia API). */
    public ScheduledTask runGlobalLater(Runnable task, long delayTicks) {
        Objects.requireNonNull(task, "task");
        GlobalRegionScheduler scheduler = globalScheduler();
        if (scheduler == null) {
            task.run();
            return null;
        }
        long delay = Math.max(1L, delayTicks);
        return runOneShot(task, wrapped -> scheduler.runDelayed(plugin, wrapped, delay));
    }

    /** Repeating global-region task; delays and period are expressed in server ticks (minimum 1 tick). */
    public ScheduledTask runGlobalTimer(Runnable task, long initialDelayTicks, long periodTicks) {
        Objects.requireNonNull(task, "task");
        GlobalRegionScheduler scheduler = globalScheduler();
        if (scheduler == null) {
            task.run();
            return null;
        }
        long delay = Math.max(1L, initialDelayTicks);
        long period = Math.max(1L, periodTicks);
        return track(scheduler.runAtFixedRate(plugin, scheduled -> task.run(), delay, period));
    }

    // -------------------------------------------------------------------------
    // EntityScheduler
    // -------------------------------------------------------------------------

    /**
     * Runs a task on the player's owning region thread. On Folia this is the
     * player's {@link EntityScheduler}; on Paper it schedules on the main thread.
     * Falls back to the global scheduler only when an entity scheduler is unavailable
     * (for example, mocked players in unit tests).
     */
    public ScheduledTask runForPlayer(Player player, Runnable task) {
        Objects.requireNonNull(task, "task");
        if (player == null) {
            return null;
        }
        EntityScheduler entityScheduler = player.getScheduler();
        if (entityScheduler != null) {
            return runOneShot(task, wrapped -> entityScheduler.run(plugin, wrapped, null));
        }
        GlobalRegionScheduler global = globalScheduler();
        if (global != null) {
            return runOneShot(task, wrapped -> global.run(plugin, wrapped));
        }
        task.run();
        return null;
    }

    /** Runs a task for a player after a delay measured in server ticks (minimum 1 tick per Paper/Folia API). */
    public ScheduledTask runForPlayerLater(Player player, Runnable task, long delayTicks) {
        Objects.requireNonNull(task, "task");
        if (player == null) {
            return null;
        }
        long delay = Math.max(1L, delayTicks);
        EntityScheduler entityScheduler = player.getScheduler();
        if (entityScheduler != null) {
            return runOneShot(task, wrapped -> entityScheduler.runDelayed(plugin, wrapped, null, delay));
        }
        GlobalRegionScheduler global = globalScheduler();
        if (global != null) {
            return runOneShot(task, wrapped -> global.runDelayed(plugin, wrapped, delay));
        }
        task.run();
        return null;
    }

    // -------------------------------------------------------------------------
    // Cancellation
    // -------------------------------------------------------------------------

    public void cancel(ScheduledTask handle) {
        if (handle == null) {
            return;
        }
        tracked.remove(handle);
        try {
            handle.cancel();
        } catch (RuntimeException ignored) {
            // The task may already have completed or been cancelled by the server.
        }
    }

    /**
     * Cancels every scheduled task owned by this helper and asks both Paper/Folia
     * schedulers to drop any remaining plugin tasks. Called on plugin disable.
     */
    public void cancelAll() {
        List<ScheduledTask> handles = new ArrayList<>(tracked);
        tracked.clear();
        for (ScheduledTask handle : handles) {
            try {
                handle.cancel();
            } catch (RuntimeException ignored) {
                // Best-effort cancellation during shutdown.
            }
        }
        AsyncScheduler async = asyncScheduler();
        if (async != null) {
            try {
                async.cancelTasks(plugin);
            } catch (RuntimeException ignored) {
                // Best-effort cancellation during shutdown.
            }
        }
        GlobalRegionScheduler global = globalScheduler();
        if (global != null) {
            try {
                global.cancelTasks(plugin);
            } catch (RuntimeException ignored) {
                // Best-effort cancellation during shutdown.
            }
        }
    }

    private ScheduledTask runOneShot(Runnable task, Function<Consumer<ScheduledTask>, ScheduledTask> submitter) {
        AtomicBoolean done = new AtomicBoolean();
        ScheduledTask handle = submitter.apply(scheduled -> {
            try {
                task.run();
            } finally {
                done.set(true);
                if (scheduled != null) {
                    tracked.remove(scheduled);
                }
            }
        });
        if (handle != null && !done.get()) {
            tracked.add(handle);
            if (done.get()) {
                tracked.remove(handle);
            }
        }
        return handle;
    }

    private ScheduledTask track(ScheduledTask task) {
        if (task != null) {
            tracked.add(task);
        }
        return task;
    }

    int trackedCount() {
        return tracked.size();
    }

    private AsyncScheduler asyncScheduler() {
        return server == null ? null : server.getAsyncScheduler();
    }

    private GlobalRegionScheduler globalScheduler() {
        return server == null ? null : server.getGlobalRegionScheduler();
    }
}
