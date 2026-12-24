package dev.twme.worldeditsync.paper.testing;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.Messenger;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

/**
 * Manually ticked Bukkit scheduler. Synchronous tasks only run inside {@link #tick()},
 * asynchronous tasks run on real threads, and repeating tasks run through {@link #runTimers()}.
 * Delayed asynchronous tasks are timeouts and retries, which run through {@link #runTimeouts()}.
 */
public final class FakeServer implements AutoCloseable {

    public final JavaPlugin plugin = mock(JavaPlugin.class);
    public final List<String> warnings = new CopyOnWriteArrayList<>();

    private final List<Player> players = new CopyOnWriteArrayList<>();
    private final List<Runnable> timers = new CopyOnWriteArrayList<>();
    private final List<Runnable> timeouts = new CopyOnWriteArrayList<>();
    private final List<ScheduledTask> syncTasks = new ArrayList<>();
    private final ExecutorService asyncExecutor = Executors.newCachedThreadPool();
    private final AtomicInteger activeAsyncTasks = new AtomicInteger();
    private long currentTick;

    public FakeServer() {
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        lenient().when(plugin.getServer()).thenReturn(server);
        lenient().when(plugin.getLogger()).thenReturn(logger);
        lenient().when(server.getScheduler()).thenReturn(scheduler);
        lenient().when(server.getMessenger()).thenReturn(mock(Messenger.class));
        lenient().when(server.getOnlinePlayers()).thenAnswer(ignored -> onlinePlayers());
        lenient().when(server.getPlayer(any(UUID.class))).thenAnswer(call -> players.stream()
                .filter(player -> player.getUniqueId().equals(call.getArgument(0)))
                .findFirst().orElse(null));

        lenient().when(scheduler.runTask(any(), any(Runnable.class)))
                .thenAnswer(call -> scheduleSync(call.getArgument(1), 1L));
        lenient().when(scheduler.runTaskLater(any(), any(Runnable.class), anyLong()))
                .thenAnswer(call -> scheduleSync(call.getArgument(1), call.getArgument(2)));
        lenient().when(scheduler.runTaskAsynchronously(any(), any(Runnable.class)))
                .thenAnswer(call -> runAsync(call.getArgument(1)));
        lenient().when(scheduler.runTaskLaterAsynchronously(any(), any(Runnable.class), anyLong()))
                .thenAnswer(call -> {
                    timeouts.add(call.getArgument(1));
                    return mock(BukkitTask.class);
                });
        lenient().when(scheduler.runTaskTimerAsynchronously(
                any(), any(Runnable.class), anyLong(), anyLong())).thenAnswer(call -> {
                    timers.add(call.getArgument(1));
                    return mock(BukkitTask.class);
                });
    }

    public Player addPlayer(String name) {
        Player player = mock(Player.class);
        UUID playerId = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(playerId);
        lenient().when(player.getName()).thenReturn(name);
        lenient().when(player.isOnline()).thenReturn(true);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        players.add(player);
        return player;
    }

    /** Runs one interval of every repeating task and settles all work it caused. */
    public void runTimers() throws InterruptedException {
        timers.forEach(Runnable::run);
        settle();
    }

    /** Runs everything that is waiting for a delay, without the tasks this schedules in turn. */
    public void runTimeouts() throws InterruptedException {
        List<Runnable> due = List.copyOf(timeouts);
        timeouts.removeAll(due);
        due.forEach(Runnable::run);
        settle();
    }

    /** Ticks until neither synchronous nor asynchronous work remains. */
    public void settle() throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (true) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Scheduled work did not settle");
            }
            if (activeAsyncTasks.get() == 0) {
                synchronized (syncTasks) {
                    if (syncTasks.isEmpty() && activeAsyncTasks.get() == 0) {
                        return;
                    }
                }
            }
            tick();
            Thread.sleep(1L);
        }
    }

    public void tick() {
        List<ScheduledTask> due = new ArrayList<>();
        synchronized (syncTasks) {
            currentTick++;
            syncTasks.removeIf(task -> task.dueTick <= currentTick && due.add(task));
        }
        due.forEach(task -> task.action.run());
    }

    private BukkitTask scheduleSync(Runnable action, long delayTicks) {
        synchronized (syncTasks) {
            syncTasks.add(new ScheduledTask(action, currentTick + Math.max(1L, delayTicks)));
        }
        return mock(BukkitTask.class);
    }

    private BukkitTask runAsync(Runnable action) {
        activeAsyncTasks.incrementAndGet();
        asyncExecutor.execute(() -> {
            try {
                action.run();
            } finally {
                activeAsyncTasks.decrementAndGet();
            }
        });
        return mock(BukkitTask.class);
    }

    private Collection<Player> onlinePlayers() {
        return List.copyOf(players);
    }

    @Override
    public void close() {
        asyncExecutor.shutdownNow();
    }

    private record ScheduledTask(Runnable action, long dueTick) {
    }
}
