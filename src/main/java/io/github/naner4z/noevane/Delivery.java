package io.github.naner4z.noevane;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** FIFO sender. The application thread never waits for transport I/O on submit. */
final class Delivery implements AutoCloseable {
    static final int CAPACITY = 512;
    static final int BATCH_SIZE = 64;

    private final Sink sink;
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final Thread worker;
    private boolean closed;
    private long accepted;
    private long completed;
    private long delivered;
    private long dropped;

    Delivery(Sink sink) {
        this.sink = sink;
        worker = new Thread(this::drain, "noevane-sender");
        worker.setDaemon(true);
        worker.start();
    }

    synchronized long delivered() { return delivered; }
    synchronized long dropped() { return dropped; }
    synchronized long pending() { return accepted - completed; }

    synchronized void submit(String line) {
        if (closed || queue.size() >= CAPACITY) {
            dropped++;
            return;
        }
        accepted++;
        queue.addLast(line);
        if (queue.size() == 1) {
            notifyAll();
        }
    }

    synchronized boolean flush(Duration timeout) throws InterruptedException {
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Negative timeout");
        }
        // A rejected submission must never release a waiter for an older, in-flight event.
        long barrier = accepted;
        long start = System.nanoTime();
        long budget = timeout.toNanos();
        while (completed < barrier) {
            long remaining = budget - (System.nanoTime() - start);
            if (remaining <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return true;
    }

    private synchronized boolean take(List<String> batch) throws InterruptedException {
        while (queue.isEmpty() && !closed) {
            wait();
        }
        while (!queue.isEmpty() && batch.size() < BATCH_SIZE) {
            batch.add(queue.removeFirst());
        }
        return !batch.isEmpty();
    }

    private synchronized void finish(int count, boolean ok) {
        completed += count;
        if (ok) {
            delivered += count;
        } else {
            dropped += count;
        }
        notifyAll();
    }

    private void drain() {
        List<String> batch = new ArrayList<>(BATCH_SIZE);
        try (Sink target = sink) {
            while (take(batch)) {
                boolean ok = false;
                try {
                    target.write(batch);
                    ok = true;
                } catch (IOException | RuntimeException unavailable) {
                    // A failed export never replaces a business result or exception.
                } finally {
                    finish(batch.size(), ok);
                    batch.clear();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // close() after the final write. No queued event can be retried safely here.
        } finally {
            synchronized (this) {
                closed = true;
                finish(queue.size(), false);
                queue.clear();
            }
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        try {
            worker.join(4500);
            if (worker.isAlive()) {
                worker.interrupt();
                worker.join(250);
            }
        } catch (InterruptedException interrupted) {
            worker.interrupt();
            Thread.currentThread().interrupt();
        }
    }
}
