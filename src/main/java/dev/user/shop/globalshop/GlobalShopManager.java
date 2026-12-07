package dev.user.shop.globalshop;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.bukkit.entity.Player;

/**
 * 全球商店核心管理器。
 * 协调上架创建、过期检查、浏览查询、取消上架与历史归档清理。
 */
public class GlobalShopManager {

    private final FoliaShopPlugin plugin;
    private final GlobalShopSessionManager sessionManager;
    private final GlobalShopPurchaseManager purchaseManager;
    private final GlobalShopReturnManager returnManager;
    private ScheduledTask expiryTask;
    private ScheduledTask cleanupTask;

    public GlobalShopManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
        this.sessionManager = new GlobalShopSessionManager(plugin);
        this.purchaseManager = new GlobalShopPurchaseManager(plugin);
        this.returnManager = new GlobalShopReturnManager(plugin);
        if (plugin.getShopConfig().isGlobalShopEnabled() && plugin.getShopConfig().isGlobalShopMaintenanceEnabled()) {
            startExpiryCheck();
            startCleanupTask();
        } else if (plugin.getShopConfig().isGlobalShopEnabled()) {
            plugin.getLogger().info("[全球商店] 本服已关闭 maintenance-enabled，跳过过期扫描与历史清理任务");
        }
    }

    // ==================== 上架 ====================

    /**
     * 创建上架记录（在 PlayerActionExecutor 中按卖家 UUID 串行执行：扣费 + 单事务查上限插入 + 失败完整补偿）。
     */
    public void createListing(Player seller, GlobalShopSession session, double price, Consumer<Boolean> callback) {
        UUID sellerUuid = seller.getUniqueId();
        String sellerName = seller.getName();

        if (!session.markConsumed()) {
            FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                p.sendMessage("§c操作已过期");
                callback.accept(false);
            }, () -> callback.accept(false));
            return;
        }

        boolean accepted = plugin.getPlayerActionExecutor().submit(sellerUuid, "gs:createListing", () ->
                processCreateListing(sellerUuid, sellerName, session, price, callback));
        if (!accepted) {
            PlayerDeliveryUtil.storeInMailbox(
                    plugin, sellerUuid, session.getItemData(),
                    session.getItemKey(), session.getItemDisplayName(),
                    session.getAmount(), PlayerDeliveryUtil.REASON_RETURN, null
            );
            callback.accept(false);
        }
    }

    private void processCreateListing(UUID sellerUuid, String sellerName,
                                      GlobalShopSession session, double price,
                                      Consumer<Boolean> callback) {
        double fee = plugin.getShopConfig().getGlobalShopListingFee();
        String currencyName = plugin.getShopConfig().getCurrencyName();
        int maxListings = plugin.getShopConfig().getGlobalShopMaxListings();

        boolean feeCharged = false;
        if (fee > 0) {
            feeCharged = plugin.getEconomyManager().withdraw(sellerUuid, sellerName, fee);
            if (!feeCharged) {
                returnSessionItem(sellerUuid, session);
                FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                    p.sendMessage("§c上架费用不足！需要 §e" + String.format("%.2f", fee) + " " + currencyName);
                    callback.accept(false);
                }, () -> callback.accept(false));
                return;
            }
        }

        try (Connection conn = plugin.getDatabaseManager().getConnection()) {
            conn.setAutoCommit(false);
            try {
                // 单事务校验活跃上架上限并插入
                String countSql = "SELECT COUNT(*) FROM global_shop_listings WHERE seller_uuid = ? AND status = 'ACTIVE'";
                try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                    ps.setString(1, sellerUuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getInt(1) >= maxListings) {
                            conn.rollback();
                            refundFeeAndReturnItem(sellerUuid, sellerName, feeCharged ? fee : 0, session);
                            FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                                p.sendMessage("§c上架数量已达上限（" + maxListings + "个）");
                                callback.accept(false);
                            }, () -> callback.accept(false));
                            return;
                        }
                    }
                }

                long now = System.currentTimeMillis();
                long expireAt = now + plugin.getShopConfig().getGlobalShopRentalPeriodMs();
                String insertSql = "INSERT INTO global_shop_listings (seller_uuid, seller_name, item_data, item_key, item_display_name, amount, price, status, created_at, expire_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                    ps.setString(1, sellerUuid.toString());
                    ps.setString(2, sellerName);
                    ps.setBytes(3, session.getItemData());
                    ps.setString(4, session.getItemKey());
                    ps.setString(5, session.getItemDisplayName());
                    ps.setInt(6, session.getAmount());
                    ps.setDouble(7, price);
                    ps.setLong(8, now);
                    ps.setLong(9, expireAt);
                    ps.executeUpdate();
                }

                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }

            FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                p.sendMessage("§a§l上架成功！");
                p.sendMessage("§7物品: §f" + session.getItemDisplayName() + " §7x" + session.getAmount());
                p.sendMessage("§7售价: §e" + String.format("%.2f", price) + " " + currencyName);
                if (fee > 0) {
                    p.sendMessage("§7上架费: §e" + String.format("%.2f", fee) + " " + currencyName);
                }
                callback.accept(true);
            }, () -> callback.accept(true));

        } catch (Exception e) {
            plugin.getLogger().severe("创建上架记录失败: " + e.getMessage());
            refundFeeAndReturnItem(sellerUuid, sellerName, feeCharged ? fee : 0, session);
            FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                p.sendMessage("§c上架失败，请稍后再试");
                callback.accept(false);
            }, () -> callback.accept(false));
        }
    }

    private void refundFeeAndReturnItem(UUID sellerUuid, String sellerName, double fee, GlobalShopSession session) {
        if (fee > 0) {
            boolean refunded = plugin.getEconomyManager().deposit(sellerUuid, sellerName, fee);
            if (!refunded) {
                plugin.getLogger().severe("[全球商店] 上架失败退还上架费失败! player=" + sellerName + " fee=" + fee);
            }
        }
        returnSessionItem(sellerUuid, session);
    }

    private void returnSessionItem(UUID sellerUuid, GlobalShopSession session) {
        PlayerDeliveryUtil.deliverBytesOrStore(
                plugin, sellerUuid, session.getItemData(),
                session.getItemKey(), session.getItemDisplayName(),
                session.getAmount(), PlayerDeliveryUtil.REASON_RETURN, null, null
        );
    }

    // ==================== 浏览（走并发只读池） ====================

    /**
     * 浏览活跃且未过期的上架（分页，利用联合索引 idx_gs_listing_status_created）。
     */
    public void browseListings(int page, int pageSize, Consumer<List<GlobalShopListing>> callback) {
        int offset = Math.max(0, page) * pageSize;
        long now = System.currentTimeMillis();
        plugin.getDatabaseQueue().submitRead("浏览全球商店", conn -> {
            List<GlobalShopListing> listings = new ArrayList<>();
            String sql = "SELECT * FROM global_shop_listings WHERE status = 'ACTIVE' AND expire_at > ? ORDER BY created_at DESC LIMIT ? OFFSET ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, now);
                ps.setInt(2, pageSize);
                ps.setInt(3, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        listings.add(GlobalShopListing.fromResultSet(rs));
                    }
                }
            }
            return listings;
        }, callback, e -> {
            plugin.getLogger().severe("浏览全球商店失败: " + e.getMessage());
            callback.accept(new ArrayList<>());
        });
    }

    /**
     * 获取活跃上架总数（走并发只读池）。
     */
    public void getActiveListingCount(Consumer<Integer> callback) {
        long now = System.currentTimeMillis();
        plugin.getDatabaseQueue().submitRead("统计上架数量", conn -> {
            String sql = "SELECT COUNT(*) FROM global_shop_listings WHERE status = 'ACTIVE' AND expire_at > ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, now);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt(1);
                }
            }
            return 0;
        }, callback, e -> callback.accept(0));
    }

    // ==================== 管理上架 ====================

    /**
     * 获取玩家的活跃上架（走并发只读池，利用联合索引 idx_gs_listing_seller_status_created）。
     */
    public void getMyListings(UUID sellerUuid, int page, int pageSize, Consumer<List<GlobalShopListing>> callback) {
        int offset = Math.max(0, page) * pageSize;
        plugin.getDatabaseQueue().submitRead("查询我的上架", conn -> {
            List<GlobalShopListing> listings = new ArrayList<>();
            String sql = "SELECT * FROM global_shop_listings WHERE seller_uuid = ? AND status = 'ACTIVE' ORDER BY created_at DESC LIMIT ? OFFSET ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sellerUuid.toString());
                ps.setInt(2, pageSize);
                ps.setInt(3, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        listings.add(GlobalShopListing.fromResultSet(rs));
                    }
                }
            }
            return listings;
        }, callback, e -> {
            plugin.getLogger().severe("查询我的上架失败: " + e.getMessage());
            callback.accept(new ArrayList<>());
        });
    }

    /**
     * 取消上架（按卖家 UUID 串行 + 单事务 FOR UPDATE 锁定，防止与跨服购买冲突）。
     */
    public void cancelListing(Player seller, long listingId, Consumer<Boolean> callback) {
        UUID sellerUuid = seller.getUniqueId();
        boolean accepted = plugin.getPlayerActionExecutor().submit(sellerUuid, "gs:cancel:" + listingId, () -> {
            boolean cancelled = false;
            try (Connection conn = plugin.getDatabaseManager().getConnection()) {
                cancelled = cancelListingInTx(conn, sellerUuid, listingId);
            } catch (Exception e) {
                plugin.getLogger().severe("取消上架事务异常: " + e.getMessage());
            }

            final boolean success = cancelled;
            FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid, p -> {
                if (success) {
                    p.sendMessage("§a已取消上架，物品已进入待领取列表");
                } else {
                    p.sendMessage("§c取消失败，物品可能已售出或不存在");
                }
                callback.accept(success);
            }, () -> callback.accept(success));
        });

        if (!accepted) {
            callback.accept(false);
        }
    }

    static boolean cancelListingInTx(Connection conn, UUID sellerUuid, long listingId) throws SQLException {
        conn.setAutoCommit(false);
        try {
            String selectSql = "SELECT item_data, item_key, item_display_name, amount " +
                    "FROM global_shop_listings WHERE id = ? AND seller_uuid = ? AND status = 'ACTIVE' FOR UPDATE";
            byte[] itemData;
            String itemKey;
            String displayName;
            int amount;
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setLong(1, listingId);
                ps.setString(2, sellerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return false;
                    }
                    itemData = rs.getBytes("item_data");
                    itemKey = rs.getString("item_key");
                    displayName = rs.getString("item_display_name");
                    amount = rs.getInt("amount");
                }
            }

            String updateSql = "UPDATE global_shop_listings SET status = 'CANCELLED' WHERE id = ? AND status = 'ACTIVE' AND seller_uuid = ?";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setLong(1, listingId);
                ps.setString(2, sellerUuid.toString());
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    return false;
                }
            }

            String insertReturnSql = "INSERT INTO global_shop_returns (owner_uuid, listing_id, item_data, item_key, item_display_name, amount, earnings, reason, created_at, claimed) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 0, 'CANCELLED', ?, FALSE)";
            try (PreparedStatement ps = conn.prepareStatement(insertReturnSql)) {
                ps.setString(1, sellerUuid.toString());
                ps.setLong(2, listingId);
                ps.setBytes(3, itemData);
                ps.setString(4, itemKey);
                ps.setString(5, displayName);
                ps.setInt(6, amount);
                ps.setLong(7, System.currentTimeMillis());
                ps.executeUpdate();
            }

            conn.commit();
            return true;
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    // ==================== 后台维护（独立维护线程 + 错峰抖动 + SKIP LOCKED） ====================

    private void startExpiryCheck() {
        // 30~90 秒随机初始延迟错峰，避免多子服同时重启产生惊群
        long initialDelayTicks = ThreadLocalRandom.current().nextLong(30, 91) * 20L;
        expiryTask = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            checkExpiredListings();
        }, initialDelayTicks, 60 * 20L);
    }

    private void startCleanupTask() {
        int retainDays = plugin.getShopConfig().getGlobalShopExpiredRetainDays();
        if (retainDays <= 0) return;
        // 5~15 分钟随机错峰，每 60 分钟运行一次
        long initialDelayTicks = ThreadLocalRandom.current().nextLong(5, 16) * 60 * 20L;
        long periodTicks = 60 * 60 * 20L;
        cleanupTask = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            cleanupOldData(retainDays);
        }, initialDelayTicks, periodTicks);
    }

    private void cleanupOldData(int retainDays) {
        long cutoffTime = System.currentTimeMillis() - (retainDays * 24L * 60 * 60 * 1000L);
        boolean isMySQL = plugin.getDatabaseManager().isMySQL();
        plugin.getDatabaseQueue().submitMaintenance("清理全球商店历史数据", conn -> {
            int deletedReturns = deleteOldReturnsBatched(conn, isMySQL, cutoffTime, 500, 20);
            int deletedListings = deleteOldTerminalListingsBatched(conn, isMySQL, cutoffTime, 500, 20);
            return new int[]{deletedReturns, deletedListings};
        }, counts -> {
            if (counts != null && (counts[0] > 0 || counts[1] > 0)) {
                plugin.getLogger().info("[全球商店] 历史清理完成：已领取待领记录 " + counts[0] + " 条，历史终态上架 " + counts[1] + " 条");
            }
        }, e -> plugin.getLogger().severe("清理全球商店历史数据失败: " + e.getMessage()));
    }

    static int deleteOldReturnsBatched(Connection conn, boolean isMySQL, long cutoffTime, int batchSize, int maxBatches) throws SQLException {
        int total = 0;
        String sql = isMySQL
                ? "DELETE FROM global_shop_returns WHERE claimed = TRUE AND created_at < ? LIMIT ?"
                : "DELETE FROM global_shop_returns WHERE id IN (SELECT id FROM global_shop_returns WHERE claimed = TRUE AND created_at < ? LIMIT ?)";
        for (int i = 0; i < maxBatches; i++) {
            int deleted;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, cutoffTime);
                ps.setInt(2, batchSize);
                deleted = ps.executeUpdate();
            }
            total += deleted;
            if (deleted < batchSize) break;
        }
        return total;
    }

    static int deleteOldTerminalListingsBatched(Connection conn, boolean isMySQL, long cutoffTime, int batchSize, int maxBatches) throws SQLException {
        int total = 0;
        String[] terminalStatuses = {"SOLD", "EXPIRED", "CANCELLED"};
        String sql = isMySQL
                ? "DELETE FROM global_shop_listings WHERE status = ? AND created_at < ? LIMIT ?"
                : "DELETE FROM global_shop_listings WHERE id IN (SELECT id FROM global_shop_listings WHERE status = ? AND created_at < ? LIMIT ?)";
        for (String status : terminalStatuses) {
            for (int i = 0; i < maxBatches; i++) {
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, status);
                    ps.setLong(2, cutoffTime);
                    ps.setInt(3, batchSize);
                    deleted = ps.executeUpdate();
                }
                total += deleted;
                if (deleted < batchSize) break;
            }
        }
        return total;
    }

    private void checkExpiredListings() {
        boolean useSkipLocked = plugin.getDatabaseManager().supportsSkipLocked();
        plugin.getDatabaseQueue().submitMaintenance("检查过期上架", conn -> {
            long now = System.currentTimeMillis();
            int batchSize = 50;
            int maxBatches = 20;
            List<ExpiredNotification> allNotifications = new ArrayList<>();

            for (int batchIdx = 0; batchIdx < maxBatches; batchIdx++) {
                List<ExpiredNotification> batch = expireListingsBatchInTx(conn, useSkipLocked, now, batchSize);
                allNotifications.addAll(batch);
                if (batch.size() < batchSize) {
                    break;
                }
            }
            return allNotifications;
        }, notifications -> {
            if (notifications == null || notifications.isEmpty()) return;
            plugin.getLogger().info("[全球商店] 事务化处理了 " + notifications.size() + " 条过期上架");
            for (ExpiredNotification n : notifications) {
                try {
                    UUID sellerUuid = UUID.fromString(n.sellerUuid());
                    FoliaSchedulerUtil.runOnPlayer(plugin, sellerUuid,
                            seller -> seller.sendMessage("§c你的全球商店物品 §f" + n.displayName() + " §c已过期，物品已转入待领取列表"),
                            null);
                } catch (IllegalArgumentException ignored) {}
            }
        }, e -> plugin.getLogger().severe("检查过期上架失败: " + e.getMessage()));
    }

    /**
     * 单事务过期一批上架并原子写入待领取记录（MySQL 8+ / MariaDB 10.6+ 使用 FOR UPDATE SKIP LOCKED 消除多服争抢）。
     */
    static List<ExpiredNotification> expireListingsBatchInTx(Connection conn, boolean useSkipLocked,
                                                             long now, int batchSize) throws SQLException {
        List<ExpiredNotification> notifications = new ArrayList<>();
        conn.setAutoCommit(false);
        try {
            String selectSql = "SELECT id, seller_uuid, item_data, item_key, item_display_name, amount " +
                    "FROM global_shop_listings WHERE status = 'ACTIVE' AND expire_at < ? " +
                    "ORDER BY expire_at ASC LIMIT ? " +
                    (useSkipLocked ? "FOR UPDATE SKIP LOCKED" : "FOR UPDATE");

            List<Object[]> batch = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setLong(1, now);
                ps.setInt(2, batchSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        batch.add(new Object[]{
                                rs.getLong("id"),
                                rs.getString("seller_uuid"),
                                rs.getBytes("item_data"),
                                rs.getString("item_key"),
                                rs.getString("item_display_name"),
                                rs.getInt("amount")
                        });
                    }
                }
            }

            if (batch.isEmpty()) {
                conn.rollback();
                return notifications;
            }

            String updateSql = "UPDATE global_shop_listings SET status = 'EXPIRED' WHERE id = ? AND status = 'ACTIVE'";
            String insertReturnSql = "INSERT INTO global_shop_returns (owner_uuid, listing_id, item_data, item_key, item_display_name, amount, earnings, reason, created_at, claimed) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 0, 'EXPIRED', ?, FALSE)";

            try (PreparedStatement updatePs = conn.prepareStatement(updateSql);
                 PreparedStatement insertPs = conn.prepareStatement(insertReturnSql)) {
                for (Object[] row : batch) {
                    long id = (long) row[0];
                    String sellerUuid = (String) row[1];
                    byte[] itemData = (byte[]) row[2];
                    String itemKey = (String) row[3];
                    String displayName = (String) row[4];
                    int amount = (int) row[5];

                    updatePs.setLong(1, id);
                    if (updatePs.executeUpdate() > 0) {
                        insertPs.setString(1, sellerUuid);
                        insertPs.setLong(2, id);
                        insertPs.setBytes(3, itemData);
                        insertPs.setString(4, itemKey);
                        insertPs.setString(5, displayName);
                        insertPs.setInt(6, amount);
                        insertPs.setLong(7, now);
                        insertPs.executeUpdate();

                        notifications.add(new ExpiredNotification(sellerUuid, displayName));
                    }
                }
            }

            conn.commit();
            return notifications;
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * 为离线玩家创建退回物品的待领取条目（保留兼容签名，内部统一委托 PlayerDeliveryUtil）。
     */
    public void createReturnEntryForOffline(UUID playerUuid, byte[] itemData, String itemKey, String displayName, int amount) {
        PlayerDeliveryUtil.storeInMailbox(
                plugin, playerUuid, itemData, itemKey, displayName,
                amount, PlayerDeliveryUtil.REASON_RETURN, null
        );
    }

    record ExpiredNotification(String sellerUuid, String displayName) {}

    // ==================== 生命周期 ====================

    public GlobalShopSessionManager getSessionManager() { return sessionManager; }
    public GlobalShopPurchaseManager getPurchaseManager() { return purchaseManager; }
    public GlobalShopReturnManager getReturnManager() { return returnManager; }

    public void shutdown() {
        if (expiryTask != null) expiryTask.cancel();
        if (cleanupTask != null) cleanupTask.cancel();
        sessionManager.shutdown();
        purchaseManager.shutdown();
    }
}
