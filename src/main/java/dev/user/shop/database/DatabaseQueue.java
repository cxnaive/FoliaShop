package dev.user.shop.database;

import dev.user.shop.FoliaShopPlugin;

import java.sql.SQLException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 异步数据库任务调度层（读写/维护分通道）：
 * <ul>
 *   <li>{@link #submit}：有序写通道（单线程 FIFO），保证依赖顺序的既有写操作与迁移/备份不乱序，回调默认派发至 GlobalRegionScheduler；</li>
 *   <li>{@link #submitRead}：并发只读池（3 线程），隔离界面浏览与统计查询，避免被慢写/维护任务队头阻塞，回调在工作线程直接执行（调用方按需切回玩家区域线程）；</li>
 *   <li>{@link #submitMaintenance}：后台维护专用单线程，运行过期扫描与历史清理，与玩家实时请求彻底隔离。</li>
 * </ul>
 */
public class DatabaseQueue {

    private final FoliaShopPlugin plugin;
    private final BlockingQueue<DatabaseTask<?>> taskQueue;
    private final ExecutorService executor;
    private final ExecutorService readExecutor;
    private final ExecutorService maintenanceExecutor;
    private volatile boolean running = true;

    public DatabaseQueue(FoliaShopPlugin plugin) {
        this.plugin = plugin;
        this.taskQueue = new LinkedBlockingQueue<>();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "FoliaShop-DB-Queue");
            t.setDaemon(true);
            return t;
        });
        AtomicInteger readIdx = new AtomicInteger(1);
        this.readExecutor = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "FoliaShop-DB-Read-" + readIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.maintenanceExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "FoliaShop-DB-Maint");
            t.setDaemon(true);
            return t;
        });

        startProcessing();
    }

    private void startProcessing() {
        executor.submit(() -> {
            while (running || !taskQueue.isEmpty()) {
                try {
                    DatabaseTask<?> task = taskQueue.poll(100, TimeUnit.MILLISECONDS);
                    if (task != null) {
                        processTask(task, true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    // 吞并单个任务的非中断异常，避免打死整个 DB 队列线程（单点故障会让全插件持久化停摆）
                    plugin.getLogger().severe("数据库队列任务异常（已吞并，队列继续运行）: " + e.getMessage());
                    e.printStackTrace();
                }
            }
        });
    }

    private <T> void processTask(DatabaseTask<T> task, boolean dispatchCallbackToGlobal) {
        long startTime = System.currentTimeMillis();

        // 使用 try-with-resources 确保连接被正确关闭
        try (java.sql.Connection connection = plugin.getDatabaseManager().getConnection()) {
            T result = task.getOperation().execute(connection);
            long duration = System.currentTimeMillis() - startTime;

            if (duration > 1000) {
                plugin.getLogger().warning("慢查询 [" + task.getName() + "] 耗时: " + duration + "ms");
            }

            if (task.getCallback() != null) {
                if (dispatchCallbackToGlobal) {
                    plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                        try {
                            task.getCallback().accept(result);
                        } catch (Exception e) {
                            plugin.getLogger().warning("数据库回调执行失败: " + e.getMessage());
                        }
                    });
                } else {
                    try {
                        task.getCallback().accept(result);
                    } catch (Exception e) {
                        plugin.getLogger().warning("数据库回调执行失败 [" + task.getName() + "]: " + e.getMessage());
                    }
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("数据库操作失败 [" + task.getName() + "]: " + e.getMessage());

            if (task.getErrorCallback() != null) {
                if (dispatchCallbackToGlobal) {
                    plugin.getServer().getGlobalRegionScheduler().execute(plugin, () ->
                            task.getErrorCallback().accept(e));
                } else {
                    try {
                        task.getErrorCallback().accept(e);
                    } catch (Exception cbEx) {
                        plugin.getLogger().warning("数据库错误回调执行失败 [" + task.getName() + "]: " + cbEx.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().severe("数据库任务未预期异常 [" + task.getName() + "]: " + t.getMessage());
            t.printStackTrace();
            if (task.getErrorCallback() != null) {
                SQLException wrapped = new SQLException(t.getMessage(), t);
                if (dispatchCallbackToGlobal) {
                    plugin.getServer().getGlobalRegionScheduler().execute(plugin, () ->
                            task.getErrorCallback().accept(wrapped));
                } else {
                    task.getErrorCallback().accept(wrapped);
                }
            }
        }
    }

    /**
     * 有序写队列（默认向后兼容，回调派发至 GlobalRegionScheduler）。
     */
    public <T> void submit(String name, DatabaseOperation<T> operation, Consumer<T> callback, Consumer<SQLException> errorCallback) {
        if (!running) {
            plugin.getLogger().warning("数据库队列已关闭，无法提交任务: " + name);
            return;
        }

        DatabaseTask<T> task = new DatabaseTask<>(name, operation, callback, errorCallback);
        try {
            taskQueue.offer(task, 5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("提交数据库任务被中断: " + name);
        }
    }

    public void submit(String name, DatabaseOperation<Void> operation) {
        submit(name, operation, null, null);
    }

    /**
     * 并发只读池：用于全球商店浏览、待领取查询等无状态读操作，回调直接运行在工作线程（由调用方切到玩家区域线程）。
     */
    public <T> void submitRead(String name, DatabaseOperation<T> operation, Consumer<T> callback, Consumer<SQLException> errorCallback) {
        if (!running) {
            plugin.getLogger().warning("数据库读池已关闭，无法提交任务: " + name);
            return;
        }
        DatabaseTask<T> task = new DatabaseTask<>(name, operation, callback, errorCallback);
        try {
            readExecutor.execute(() -> processTask(task, false));
        } catch (RejectedExecutionException e) {
            plugin.getLogger().warning("数据库读池已拒绝任务: " + name);
        }
    }

    /**
     * 后台维护专用通道：用于过期扫描、历史清理，与在线玩家读写彻底隔离。
     */
    public <T> void submitMaintenance(String name, DatabaseOperation<T> operation, Consumer<T> callback, Consumer<SQLException> errorCallback) {
        if (!running) {
            return;
        }
        DatabaseTask<T> task = new DatabaseTask<>(name, operation, callback, errorCallback);
        try {
            maintenanceExecutor.execute(() -> processTask(task, false));
        } catch (RejectedExecutionException ignored) {
        }
    }

    public void shutdown() {
        running = false;
        maintenanceExecutor.shutdown();
        readExecutor.shutdown();
        executor.shutdown();
        awaitExecutor(maintenanceExecutor, 5);
        awaitExecutor(readExecutor, 5);
        awaitExecutor(executor, 10);
    }

    private void awaitExecutor(ExecutorService pool, int timeoutSeconds) {
        try {
            if (!pool.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    public interface DatabaseOperation<T> {
        T execute(java.sql.Connection connection) throws SQLException;
    }

    private static class DatabaseTask<T> {
        private final String name;
        private final DatabaseOperation<T> operation;
        private final Consumer<T> callback;
        private final Consumer<SQLException> errorCallback;

        public DatabaseTask(String name, DatabaseOperation<T> operation, Consumer<T> callback, Consumer<SQLException> errorCallback) {
            this.name = name;
            this.operation = operation;
            this.callback = callback;
            this.errorCallback = errorCallback;
        }

        public String getName() { return name; }
        public DatabaseOperation<T> getOperation() { return operation; }
        public Consumer<T> getCallback() { return callback; }
        public Consumer<SQLException> getErrorCallback() { return errorCallback; }
    }
}
