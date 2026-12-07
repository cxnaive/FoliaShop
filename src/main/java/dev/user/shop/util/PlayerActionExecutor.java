package dev.user.shop.util;

import dev.user.shop.FoliaShopPlugin;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * 按玩家 UUID 串行、跨玩家并行的任务执行器（Keyed Serial Executor）。
 * <p>
 * 第一性原理设计：
 * - 同一玩家在同一子服内的所有资金/库存/上架/领收益/点券兑换任务严格 FIFO 串行，
 *   从根源消灭单服内多线程重入与 GUI 连点竞态；
 * - 不同玩家的任务在有界工作线程池中并行执行，消除单线程队列的队头阻塞；
 * - 单个 lane 的状态读写全部在 {@link ConcurrentHashMap#compute} 的单键临界区内完成，
 *   不存在双锁交叉死锁、竞态唤醒丢失或空 lane 内存泄漏。
 */
public class PlayerActionExecutor {

    private final Logger logger;
    private final ExecutorService workers;
    private final ConcurrentHashMap<UUID, PlayerLane> lanes = new ConcurrentHashMap<>();
    private volatile boolean running = true;

    public PlayerActionExecutor(FoliaShopPlugin plugin, int workerCount) {
        this(plugin.getLogger(), workerCount);
    }

    public PlayerActionExecutor(Logger logger, int workerCount) {
        this.logger = logger;
        int threads = Math.max(2, workerCount);
        AtomicInteger counter = new AtomicInteger(1);
        this.workers = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "FoliaShop-Player-Worker-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 提交一个属于指定玩家的异步任务。同一 UUID 的任务严格按提交顺序串行执行。
     * @return 是否成功入队（关闭后返回 false）
     */
    public boolean submit(UUID playerUuid, String taskName, Runnable task) {
        if (!running) {
            if (logger != null) {
                logger.warning("玩家任务执行器已关闭，拒绝任务: " + taskName);
            }
            return false;
        }
        Runnable wrapped = () -> {
            try {
                task.run();
            } catch (Throwable t) {
                if (logger != null) {
                    logger.severe("玩家任务执行异常 [" + taskName + "] player=" + playerUuid + ": " + t.getMessage());
                }
                t.printStackTrace();
            }
        };

        boolean[] shouldSchedule = {false};
        lanes.compute(playerUuid, (id, existing) -> {
            PlayerLane lane = (existing != null) ? existing : new PlayerLane();
            lane.queue.add(wrapped);
            if (!lane.active) {
                lane.active = true;
                shouldSchedule[0] = true;
            }
            return lane;
        });

        if (shouldSchedule[0]) {
            try {
                workers.execute(() -> drainLane(playerUuid));
            } catch (RejectedExecutionException e) {
                lanes.remove(playerUuid);
                return false;
            }
        }
        return true;
    }

    private void drainLane(UUID playerUuid) {
        while (true) {
            Runnable[] nextHolder = {null};
            lanes.compute(playerUuid, (id, lane) -> {
                if (lane == null) return null;
                Runnable next = lane.queue.poll();
                if (next == null) {
                    lane.active = false;
                    return null;
                }
                nextHolder[0] = next;
                return lane;
            });
            if (nextHolder[0] == null) {
                return;
            }
            nextHolder[0].run();
        }
    }

    public boolean isRunning() {
        return running;
    }

    public void shutdown() {
        running = false;
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static final class PlayerLane {
        final Queue<Runnable> queue = new ArrayDeque<>();
        boolean active = false;
    }
}
