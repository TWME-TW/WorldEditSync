package dev.twme.worldeditsync.paper.util;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.logging.Level;

import org.bukkit.plugin.java.JavaPlugin;

/**
 * Runs asynchronous jobs on a fixed number of workers and queues the rest.
 * Waiting jobs are never dropped, so every player gets a turn on a busy server.
 */
public final class BoundedWorkers {

    private final JavaPlugin plugin;
    private final int limit;
    private final Deque<Runnable> queue = new ArrayDeque<>();
    private int active;

    public BoundedWorkers(JavaPlugin plugin, int limit) {
        this.plugin = plugin;
        this.limit = limit;
    }

    /** @return false if the job was not accepted because no worker could be started */
    public boolean submit(Runnable job) {
        return submit(job, false);
    }

    /** Runs before all waiting jobs. Meant for jobs that already hold a serialized clipboard. */
    public boolean submitFirst(Runnable job) {
        return submit(job, true);
    }

    public void clear() {
        synchronized (queue) {
            queue.clear();
        }
    }

    private boolean submit(Runnable job, boolean first) {
        synchronized (queue) {
            if (first) {
                queue.addFirst(job);
            } else {
                queue.addLast(job);
            }
            if (active == limit) {
                return true;
            }
            active++;
        }
        try {
            if (SchedulerUtil.runAsync(plugin, this::drain) != null) {
                return true;
            }
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.FINE, "Could not start an async worker", e);
        }
        synchronized (queue) {
            active--;
            // Another worker may have taken the job in the meantime.
            return !queue.remove(job);
        }
    }

    private void drain() {
        for (Runnable job; (job = next()) != null; ) {
            try {
                job.run();
            } catch (Throwable e) {
                plugin.getLogger().log(Level.SEVERE, "Clipboard worker failed", e);
            }
        }
    }

    private Runnable next() {
        synchronized (queue) {
            Runnable job = queue.pollFirst();
            if (job == null) {
                active--;
            }
            return job;
        }
    }
}
