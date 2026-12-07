package dev.user.shop.globalshop;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import me.yic.xconomy.api.XConomyAPI;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 全球商店原子购买处理器。
 * <p>
 * 统一由 {@link dev.user.shop.util.PlayerActionExecutor} 按买家 UUID 串行、跨买家并行调度：
 * 1. 行锁校验 listing 处于 ACTIVE 且未过期；
 * 2. 事务内先完成状态更新、卖家收益待领取记录与交易流水写入；
 * 3. 在 commit 前扣款（扣款失败整体 rollback，零竞态窗口），commit 失败自动退款补偿；
 * 4. 成交后物品通过 {@link PlayerDeliveryUtil} 在玩家实体区域线程投递（离线/切服/满包自动落待领取邮箱）。
 */
public class GlobalShopPurchaseManager {

    private final FoliaShopPlugin plugin;
    private final XConomyAPI xconomyAPI;

    public GlobalShopPurchaseManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
        this.xconomyAPI = plugin.getEconomyManager().isEnabled()
                ? plugin.getEconomyManager().getAPI()
                : new XConomyAPI();
    }

    public void submitPurchase(Player buyer, long listingId, Consumer<GlobalShopPurchaseResult> callback) {
        if (!plugin.getPlayerActionExecutor().isRunning()) {
            callback.accept(GlobalShopPurchaseResult.fail("§c商店系统已关闭"));
            return;
        }
        PurchaseTask task = new PurchaseTask(buyer.getUniqueId(), buyer.getName(), listingId, callback);
        boolean accepted = plugin.getPlayerActionExecutor().submit(
                buyer.getUniqueId(),
                "gs:buy:" + listingId,
                () -> processPurchase(task)
        );
        if (!accepted) {
            callback.accept(GlobalShopPurchaseResult.fail("§c商店系统已关闭"));
        }
    }

    private void processPurchase(PurchaseTask task) {
        Connection conn = null;
        try {
            conn = plugin.getDatabaseManager().getConnection();
            conn.setAutoCommit(false);

            long listingId = task.listingId;
            long now = System.currentTimeMillis();

            // 1. 查询上架状态（MySQL & H2 均加 FOR UPDATE 行锁，同时校验未过期）
            String selectSql = "SELECT id, seller_uuid, seller_name, item_data, item_key, item_display_name, amount, price, status, expire_at " +
                    "FROM global_shop_listings WHERE id = ? AND status = 'ACTIVE' FOR UPDATE";

            String sellerUuid;
            String sellerName;
            byte[] itemData;
            String itemKey;
            String itemDisplayName;
            int amount;
            double price;
            long expireAt;

            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setLong(1, listingId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        sendResult(task, GlobalShopPurchaseResult.fail("§c物品已售出或不存在"));
                        return;
                    }
                    sellerUuid = rs.getString("seller_uuid");
                    sellerName = rs.getString("seller_name");
                    itemData = rs.getBytes("item_data");
                    itemKey = rs.getString("item_key");
                    itemDisplayName = rs.getString("item_display_name");
                    amount = rs.getInt("amount");
                    price = rs.getDouble("price");
                    expireAt = rs.getLong("expire_at");
                }
            }

            if (expireAt <= now) {
                conn.rollback();
                sendResult(task, GlobalShopPurchaseResult.fail("§c该商品已过期，无法购买"));
                return;
            }

            // 2. 防止自购
            if (task.buyerUuid.toString().equals(sellerUuid)) {
                conn.rollback();
                sendResult(task, GlobalShopPurchaseResult.fail("§c不能购买自己上架的物品"));
                return;
            }

            // 3. 条件更新：标记为 SOLD
            String updateSql = "UPDATE global_shop_listings SET status = 'SOLD' WHERE id = ? AND status = 'ACTIVE' AND expire_at > ?";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setLong(1, listingId);
                ps.setLong(2, now);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    sendResult(task, GlobalShopPurchaseResult.fail("§c物品已被他人购买或已过期"));
                    return;
                }
            }

            // 4. 预检买家在线与余额
            Player buyer = Bukkit.getPlayer(task.buyerUuid());
            if (buyer == null || !buyer.isOnline()) {
                conn.rollback();
                sendResult(task, GlobalShopPurchaseResult.fail("§c你已离线"));
                return;
            }

            var buyerData = xconomyAPI.getPlayerData(task.buyerUuid);
            double buyerBalance = (buyerData != null && buyerData.getBalance() != null)
                    ? buyerData.getBalance().doubleValue() : 0;
            if (buyerBalance < price) {
                conn.rollback();
                sendResult(task, GlobalShopPurchaseResult.fail("§c余额不足！需要 §e" + String.format("%.2f", price) + " " + plugin.getShopConfig().getCurrencyName()));
                return;
            }

            // 5. 计算卖家收益和税费
            double taxRate = plugin.getShopConfig().getGlobalShopTaxRate();
            double taxAmount = price * taxRate;
            double sellerEarnings = price - taxAmount;

            // 6. 为卖家创建收益待领取条目
            String insertReturnSql = "INSERT INTO global_shop_returns (owner_uuid, listing_id, earnings, reason, created_at, claimed) VALUES (?, ?, ?, 'SOLD', ?, FALSE)";
            try (PreparedStatement ps = conn.prepareStatement(insertReturnSql)) {
                ps.setString(1, sellerUuid);
                ps.setLong(2, listingId);
                ps.setDouble(3, sellerEarnings);
                ps.setLong(4, now);
                ps.executeUpdate();
            }

            // 7. 记录交易
            String insertTxSql = "INSERT INTO global_shop_transactions (buyer_uuid, buyer_name, seller_uuid, seller_name, listing_id, item_key, item_display_name, amount, total_price, tax_amount, seller_earnings, timestamp) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(insertTxSql)) {
                ps.setString(1, task.buyerUuid.toString());
                ps.setString(2, task.buyerName);
                ps.setString(3, sellerUuid);
                ps.setString(4, sellerName);
                ps.setLong(5, listingId);
                ps.setString(6, itemKey);
                ps.setString(7, itemDisplayName);
                ps.setInt(8, amount);
                ps.setDouble(9, price);
                ps.setDouble(10, taxAmount);
                ps.setDouble(11, sellerEarnings);
                ps.setLong(12, now);
                ps.executeUpdate();
            }

            // 8. 扣除买家金钱（在 commit 之前：扣款失败则整事务 rollback，零刷钱窗口）
            boolean withdrawn = chargeBuyer(xconomyAPI, task.buyerUuid, task.buyerName, price);
            if (!withdrawn) {
                conn.rollback();
                sendResult(task, GlobalShopPurchaseResult.fail("§c扣款失败，请稍后再试"));
                return;
            }

            // 9. 提交事务；若失败则给买家退款补偿
            try {
                conn.commit();
            } catch (Exception commitEx) {
                boolean refunded = false;
                try {
                    refunded = refundBuyer(xconomyAPI, task.buyerUuid, task.buyerName, price);
                } catch (Exception refundEx) {
                    plugin.getLogger().severe("[全球商店] 退款补偿异常: " + refundEx.getMessage());
                }
                plugin.getLogger().severe("[全球商店] 购买 commit 失败，退款补偿" + (refunded ? "成功" : "失败")
                        + "! buyer=" + task.buyerName + " listing=" + listingId + " price=" + price + " err=" + commitEx.getMessage());
                throw commitEx;
            }

            // 10. 安全投递物品（在买家实体区域线程入包；离线/切服/满包/损坏自动转存待领取邮箱）
            PlayerDeliveryUtil.deliverBytesOrStore(
                    plugin, task.buyerUuid, itemData, itemKey, itemDisplayName,
                    amount, PlayerDeliveryUtil.REASON_PURCHASE, listingId, null
            );

            sendResult(task, GlobalShopPurchaseResult.success(
                    "§a购买成功！", itemKey, amount, price, taxAmount));

        } catch (Exception e) {
            try { if (conn != null) conn.rollback(); } catch (Exception ignored) {}
            plugin.getLogger().severe("全球商店购买处理失败: " + e.getMessage());
            e.printStackTrace();
            sendResult(task, GlobalShopPurchaseResult.fail("§c购买失败，请稍后再试"));
        } finally {
            if (conn != null) {
                try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
                try { conn.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void sendResult(PurchaseTask task, GlobalShopPurchaseResult result) {
        FoliaSchedulerUtil.runOnPlayer(plugin, task.buyerUuid, p -> task.callback.accept(result), null);
    }

    static boolean chargeBuyer(XConomyAPI api, UUID uuid, String name, double price) {
        return Double.isFinite(price) && price > 0
                && api.changePlayerBalance(uuid, name, BigDecimal.valueOf(price), false) == 0;
    }

    static boolean refundBuyer(XConomyAPI api, UUID uuid, String name, double price) {
        return Double.isFinite(price) && price > 0
                && api.changePlayerBalance(uuid, name, BigDecimal.valueOf(price), true) == 0;
    }

    public void shutdown() {
        // 执行器已统一由 FoliaShopPlugin 的 PlayerActionExecutor 托管
    }

    private record PurchaseTask(UUID buyerUuid, String buyerName, long listingId, Consumer<GlobalShopPurchaseResult> callback) {}
}
