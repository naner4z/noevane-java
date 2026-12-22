package io.github.naner4z.noevane;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DeliveryTest {
    @Test
    void overflowDoesNotBlockProducersOrReleaseTheWrongFlush() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var sizes = new ArrayList<Integer>();
        Noevane client = new Noevane(lines -> {
            entered.countDown();
            resume.await();
            sizes.add(lines.size());
        });
        var session = client.session("run", "worker");
        try (client) {
            try {
                session.turn("slow").close();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                for (int i = 0; i < Delivery.CAPACITY + 12; i++) {
                    session.tool("task").close();
                }
                assertEquals(12, client.dropped());
                assertEquals(Delivery.CAPACITY + 1, client.pending());
                assertFalse(client.flush(Duration.ofMillis(10)));
                assertThrows(IllegalArgumentException.class, () -> client.flush(Duration.ofNanos(-1)));
            } finally {
                resume.countDown();
            }
            assertTrue(client.flush(Duration.ofSeconds(3)));
            assertTrue(client.flush(Duration.ZERO));
        }
        assertEquals(0, client.pending());
        assertEquals(Delivery.CAPACITY + 1, client.delivered());
        assertTrue(sizes.stream().allMatch(n -> n > 0 && n <= Delivery.BATCH_SIZE));
        client.close();
        session.tool("already-closed").close();
        assertEquals(13, client.dropped());
    }

    @Test
    void failedBatchDoesNotStopNextBatch() throws Exception {
        var attempts = new AtomicInteger();
        try (var client = new Noevane(lines -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                throw new IOException("offline");
            }
            if (n == 2) {
                throw new IllegalStateException("unavailable");
            }
        })) {
            for (int i = 0; i < 3; i++) {
                client.session("r", "bot").turn("turn").close();
                assertTrue(client.flush(Duration.ofSeconds(3)));
            }
            assertEquals(1, client.delivered());
            assertEquals(2, client.dropped());
            assertEquals(0, client.pending());
        }
    }

    @Test
    void concurrentSubmissionsUseIndependentSpanIds() throws Exception {
        Set<String> lines = ConcurrentHashMap.newKeySet();
        Noevane client = new Noevane(lines::addAll);
        var pool = Executors.newFixedThreadPool(8);
        var session = client.session("s", "shared");
        try (client) {
            List<Future<?>> workers = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                workers.add(pool.submit(() -> {
                    for (int n = 0; n < 50; n++) {
                        var span = session.model("chat");
                        span.usage(5, 2).ok().close();
                        span.close();
                    }
                }));
            }
            for (Future<?> future : workers) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(400, lines.size());
        assertEquals(400, client.delivered());
        assertEquals(0, client.dropped());
    }
}
