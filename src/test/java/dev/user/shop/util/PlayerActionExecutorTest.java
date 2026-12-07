package dev.user.shop.util;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PlayerActionExecutorTest {

    @Test
    void samePlayerTasksRunStrictlySequentiallyInFifoOrder() throws Exception {
        PlayerActionExecutor executor = new PlayerActionExecutor(Logger.getAnonymousLogger(), 4);
        try {
            UUID player = UUID.randomUUID();
            int total = 60;
            CountDownLatch done = new CountDownLatch(total);
            AtomicInteger concurrentActive = new AtomicInteger(0);
            AtomicBoolean overlapDetected = new AtomicBoolean(false);
            List<Integer> order = Collections.synchronizedList(new ArrayList<>());

            for (int i = 0; i < total; i++) {
                final int idx = i;
                assertTrue(executor.submit(player, "task-" + idx, () -> {
                    if (concurrentActive.incrementAndGet() > 1) {
                        overlapDetected.set(true);
                    }
                    try {
                        order.add(idx);
                        Thread.sleep(1);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        concurrentActive.decrementAndGet();
                        done.countDown();
                    }
                }));
            }

            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertFalse(overlapDetected.get(), "同一玩家的并发任务出现了重叠执行");
            assertEquals(total, order.size());
            for (int i = 0; i < total; i++) {
                assertEquals(i, order.get(i), "同一玩家的任务必须严格 FIFO");
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void differentPlayersRunConcurrentlyWithoutHeadOfLineBlocking() throws Exception {
        PlayerActionExecutor executor = new PlayerActionExecutor(Logger.getAnonymousLogger(), 2);
        try {
            UUID p1 = UUID.randomUUID();
            UUID p2 = UUID.randomUUID();
            CountDownLatch bothEntered = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);

            executor.submit(p1, "p1", () -> {
                bothEntered.countDown();
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            });
            executor.submit(p2, "p2", () -> {
                bothEntered.countDown();
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            });

            assertTrue(bothEntered.await(5, TimeUnit.SECONDS), "不同玩家的任务应并行执行，不应互相队头阻塞");
            release.countDown();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void exceptionInOneTaskDoesNotBreakSubsequentTasksForSamePlayer() throws Exception {
        PlayerActionExecutor executor = new PlayerActionExecutor(Logger.getAnonymousLogger(), 2);
        try {
            UUID player = UUID.randomUUID();
            CountDownLatch secondDone = new CountDownLatch(1);

            executor.submit(player, "boom", () -> {
                throw new RuntimeException("simulated failure");
            });
            executor.submit(player, "after-boom", secondDone::countDown);

            assertTrue(secondDone.await(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void rejectsNewTasksAfterShutdown() {
        PlayerActionExecutor executor = new PlayerActionExecutor(Logger.getAnonymousLogger(), 2);
        executor.shutdown();
        assertFalse(executor.isRunning());
        assertFalse(executor.submit(UUID.randomUUID(), "rejected", () -> {}));
    }
}
