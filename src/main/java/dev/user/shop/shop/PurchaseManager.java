package dev.user.shop.shop;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import dev.user.shop.util.PriceUtil;
import dev.user.shop.util.TimeUtil;
import me.yic.xconomy.api.XConomyAPI;
import org.black_ixx.playerpoints.PlayerPoints;
import org.black_ixx.playerpoints.PlayerPointsAPI;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 普通商店购买事务管理器。
 * <p>
 * 第一性原理协议：
 * 1. 通过 {@link dev.user.shop.util.PlayerActionExecutor} 按玩家 UUID 串行、跨玩家并行执行；
 * 2. 数据库为非 autoFill 商品库存与限购的唯一真相源（不再信赖内存 stock == -1 跳过 DB 校验）；
 * 3. 事务顺序严格为：全部 DB 校验与写入（限购递增 + 库存扣减）→ 外部钱包扣款（金币 + 点券）→ DB commit；
 *    任何一步失败均保证回滚或全额补偿退款/退点券；
 * 4. 成交后物品投递走 {@link PlayerDeliveryUtil}，玩家离线/切服/满包自动落入待领取邮箱，绝不吞货。
 */
public class PurchaseManager {

    private final FoliaShopPlugin plugin;
    private final XConomyAPI xconomyAPI;
    private final PlayerPointsAPI playerPointsAPI;

    public PurchaseManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
        this.xconomyAPI = plugin.getEconomyManager().isEnabled()
                ? plugin.getEconomyManager().getAPI()
                : null;

        PlayerPoints pp = PlayerPoints.getInstance();
        this.playerPointsAPI = (pp != null && pp.getAPI() != null) ? pp.getAPI() : null;
    }

    /**
     * 提交购买请求（应在玩家区域线程调用，同步完成权限条件预检）。
     */
    public void submitPurchase(Player player, ShopItem shopItem, int amount,
                               Consumer<PurchaseResult> callback) {
        if (!plugin.getPlayerActionExecutor().isRunning()) {
            callback.accept(new PurchaseResult(false, "商店系统已关闭", null, 0, 0, 0));
            return;
        }
        if (amount <= 0) {
            callback.accept(new PurchaseResult(false, "购买数量必须大于 0", null, 0, 0, 0));
            return;
        }

        // 在玩家区域线程同步检查购买条件（避免跨线程读权限状态，同时快速失败）
        if (shopItem.hasConditions()) {
            String failedCondition = checkConditions(player, shopItem.getConditions());
            if (failedCondition != null) {
                callback.accept(new PurchaseResult(false, "不满足购买条件: " + failedCondition, null, 0, 0, 0));
                return;
            }
        }

        PurchaseTask task = new PurchaseTask(
            player.getUniqueId(),
            player.getName(),
            shopItem,
            amount,
            callback
        );

        boolean accepted = plugin.getPlayerActionExecutor().submit(
                player.getUniqueId(),
                "shop:buy:" + shopItem.getId(),
                () -> processPurchase(task)
        );
        if (!accepted) {
            callback.accept(new PurchaseResult(false, "商店系统已关闭", null, 0, 0, 0));
        }
    }

    private void processPurchase(PurchaseTask task) {
        Player player = plugin.getServer().getPlayer(task.playerUuid);
        if (player == null || !player.isOnline()) {
            sendCallback(task, new PurchaseResult(false, "玩家已离线", null, 0, 0, 0));
            return;
        }

        ShopItem shopItem = task.shopItem;
        int amount = task.amount;

        double unitBuyPrice = shopItem.hasRandomBuyPrice()
            ? PriceUtil.computeDailyPrice(task.playerUuid, shopItem.getId(), shopItem.getBuyPrice(), shopItem.getBuyPriceMax())
            : shopItem.getBuyPrice();
        double totalCost = unitBuyPrice * amount;
        int totalPoints = shopItem.getBuyPoints() * amount;

        // 1. 只读预检余额（不占数据库连接与行锁）
        if (totalCost > 0) {
            if (xconomyAPI == null) {
                sendCallback(task, new PurchaseResult(false, "经济系统未启用", null, 0, 0, 0));
                return;
            }
            double balance = getPlayerBalance(task.playerUuid);
            if (balance < totalCost) {
                sendCallback(task, new PurchaseResult(false,
                    String.format("金币不足，需要 %.2f，拥有 %.2f", totalCost, balance),
                    null, 0, 0, 0));
                return;
            }
        }
        if (totalPoints > 0) {
            if (playerPointsAPI == null) {
                sendCallback(task, new PurchaseResult(false, "点券系统未启用", null, 0, 0, 0));
                return;
            }
            int points = playerPointsAPI.look(task.playerUuid);
            if (points < totalPoints) {
                sendCallback(task, new PurchaseResult(false,
                    String.format("点券不足，需要 %d，拥有 %d", totalPoints, points),
                    null, 0, 0, 0));
                return;
            }
        }

        boolean isMySQL = plugin.getDatabaseManager().isMySQL();
        String today = TimeUtil.todayString();

        Connection conn = null;
        boolean moneyDeducted = false;
        boolean pointsDeducted = false;
        try {
            conn = plugin.getDatabaseManager().getConnection();
            conn.setAutoCommit(false);

            // 2. 事务内校验并预写每日限购（在外部扣款前完成所有 DB 写入，避免扣款后 SQL 异常）
            if (shopItem.hasDailyLimit()) {
                int remaining = tryIncrementDailyLimit(conn, isMySQL, task.playerUuid, shopItem.getId(),
                        amount, shopItem.getDailyLimit(), today);
                if (remaining >= 0) {
                    conn.rollback();
                    sendCallback(task, new PurchaseResult(false,
                        String.format("今日购买限额已满，剩余可购买 %d 个", remaining),
                        null, 0, 0, 0));
                    return;
                }
            }

            // 3. 事务内校验并预写终身限购（兼容 MySQL & H2）
            if (shopItem.hasPlayerLimit()) {
                int remaining = tryIncrementPlayerLimit(conn, isMySQL, task.playerUuid, shopItem.getId(),
                        amount, shopItem.getPlayerLimit());
                if (remaining >= 0) {
                    conn.rollback();
                    sendCallback(task, new PurchaseResult(false,
                        String.format("您已购买过该物品，剩余可购买 %d 个", remaining),
                        null, 0, 0, 0));
                    return;
                }
            }

            // 4. 库存校验与扣减（DB 为唯一真相源；仅 autoFill 内存商品无 DB 行）
            Integer latestStock = null;
            if (!shopItem.isAutoFill()) {
                StockDeduction deduction = atomicReduceStock(conn, shopItem.getId(), amount);
                if (!deduction.success()) {
                    if (deduction.observedStock() != null) {
                        shopItem.setStock(deduction.observedStock());
                    }
                    conn.rollback();
                    sendCallback(task, new PurchaseResult(false, deduction.failReason(), null, 0, 0, 0));
                    return;
                }
                latestStock = deduction.observedStock();
            }

            // 5. 所有 DB 写入与校验已成功并持锁，执行外部钱包扣款
            if (totalCost > 0) {
                moneyDeducted = chargeMoney(xconomyAPI, task.playerUuid, task.playerName, totalCost);
                if (!moneyDeducted) {
                    conn.rollback();
                    sendCallback(task, new PurchaseResult(false, "扣除金币失败", null, 0, 0, 0));
                    return;
                }
            }

            if (totalPoints > 0) {
                pointsDeducted = chargePoints(playerPointsAPI, task.playerUuid, totalPoints);
                if (!pointsDeducted) {
                    if (moneyDeducted) {
                        boolean refunded = refundMoney(xconomyAPI, task.playerUuid, task.playerName, totalCost);
                        if (!refunded) {
                            plugin.getLogger().severe("[商店购买] 点券扣款失败后退还金币失败! player=" + task.playerName
                                    + " item=" + shopItem.getId() + " cost=" + totalCost);
                        }
                        moneyDeducted = false;
                    }
                    conn.rollback();
                    sendCallback(task, new PurchaseResult(false, "扣除点券失败", null, 0, 0, 0));
                    return;
                }
            }

            // 6. 提交事务；若 commit 异常则全额补偿已扣的金币和点券
            try {
                conn.commit();
            } catch (Exception commitEx) {
                compensateCharges(task, moneyDeducted ? totalCost : 0, pointsDeducted ? totalPoints : 0, commitEx);
                moneyDeducted = false;
                pointsDeducted = false;
                throw commitEx;
            }

            // 7. 提交成功：刷新本服内存库存缓存（即使从无限改为有限也能立即同步）
            if (latestStock != null) {
                shopItem.setStock(latestStock);
            }

            // 8. 交易日志无条件记录（不因玩家随后离线而丢日志）
            logTransaction(task.playerUuid, task.playerName, shopItem.getId(),
                    shopItem.getItemKey(), amount, totalCost, totalPoints);

            // 9. 控制台命令（全局区域线程）
            if (shopItem.hasCommands()) {
                List<String> commandsToExecute = new ArrayList<>(shopItem.getCommands());
                executeCommands(task.playerName, commandsToExecute);
            }

            PurchaseResult successResult = new PurchaseResult(
                    true, "购买成功", shopItem.getItemKey(), amount, totalCost, totalPoints);

            // 10. 安全投递物品（玩家在线→区域线程入包；离线/切服/满包→写入待领取邮箱，绝不吞货）
            if (shopItem.isGiveItem() && shopItem.getDisplayItem() != null) {
                ItemStack itemToGive = shopItem.getDisplayItem().clone();
                itemToGive.setAmount(amount);
                PlayerDeliveryUtil.deliverItemOrStore(
                        plugin, task.playerUuid, itemToGive, shopItem.getItemKey(), null,
                        PlayerDeliveryUtil.REASON_SHOP_BUY, null,
                        () -> task.callback.accept(successResult)
                );
            } else {
                sendCallback(task, successResult);
            }

        } catch (Exception e) {
            plugin.getLogger().severe("购买数据库异常: " + e.getMessage());
            if (conn != null) {
                try {
                    conn.rollback();
                } catch (SQLException ex) {
                    plugin.getLogger().warning("回滚失败: " + ex.getMessage());
                }
            }
            if (moneyDeducted || pointsDeducted) {
                compensateCharges(task, moneyDeducted ? totalCost : 0, pointsDeducted ? totalPoints : 0, e);
            }
            sendCallback(task, new PurchaseResult(false, "数据库错误，请稍后再试", null, 0, 0, 0));
        } finally {
            if (conn != null) {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {}
                try {
                    conn.close();
                } catch (SQLException e) {
                    plugin.getLogger().warning("关闭连接失败: " + e.getMessage());
                }
            }
        }
    }

    private void compensateCharges(PurchaseTask task, double costToRefund, int pointsToRefund, Exception cause) {
        boolean moneyRefunded = true;
        boolean pointsRefunded = true;
        if (costToRefund > 0) {
            try {
                moneyRefunded = refundMoney(xconomyAPI, task.playerUuid, task.playerName, costToRefund);
            } catch (Exception ex) {
                moneyRefunded = false;
                plugin.getLogger().severe("[商店购买] 退还金币异常: " + ex.getMessage());
            }
        }
        if (pointsToRefund > 0) {
            try {
                pointsRefunded = refundPoints(playerPointsAPI, task.playerUuid, pointsToRefund);
            } catch (Exception ex) {
                pointsRefunded = false;
                plugin.getLogger().severe("[商店购买] 退还点券异常: " + ex.getMessage());
            }
        }
        plugin.getLogger().severe("[商店购买] 提交失败补偿! player=" + task.playerName
                + " item=" + task.shopItem.getId()
                + " cost=" + costToRefund + "(refunded=" + moneyRefunded + ")"
                + " points=" + pointsToRefund + "(refunded=" + pointsRefunded + ")"
                + " err=" + cause.getMessage());
    }

    private void sendCallback(PurchaseTask task, PurchaseResult result) {
        FoliaSchedulerUtil.runOnPlayer(plugin, task.playerUuid, p -> task.callback.accept(result), null);
    }

    // ==================== 事务内原子 SQL 原语（包级可见，供 H2/MySQL 单测直接验证） ====================

    record StockDeduction(boolean success, Integer observedStock, String failReason) {}

    /**
     * 原子检查并扣减 DB 库存（兼容 MySQL & H2）。
     */
    static StockDeduction atomicReduceStock(Connection conn, String itemId, int amount) throws SQLException {
        String selectSql = "SELECT stock FROM shop_items WHERE id = ? AND enabled = TRUE FOR UPDATE";
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setString(1, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new StockDeduction(false, null, "商品已下架或不存在");
                }
                int currentStock = rs.getInt("stock");
                if (currentStock < 0) {
                    return new StockDeduction(true, -1, null);
                }
                if (currentStock < amount) {
                    return new StockDeduction(false, currentStock, "库存不足（剩余 " + currentStock + " 个）");
                }

                String updateSql = "UPDATE shop_items SET stock = stock - ? WHERE id = ? AND stock >= ?";
                try (PreparedStatement updatePs = conn.prepareStatement(updateSql)) {
                    updatePs.setInt(1, amount);
                    updatePs.setString(2, itemId);
                    updatePs.setInt(3, amount);
                    int affected = updatePs.executeUpdate();
                    if (affected > 0) {
                        return new StockDeduction(true, currentStock - amount, null);
                    }
                    return new StockDeduction(false, 0, "库存不足");
                }
            }
        }
    }

    /**
     * 校验并递增每日限购计数。
     * @return {@code -1} 表示成功预占；{@code >= 0} 表示超限时的剩余可买数量
     */
    static int tryIncrementDailyLimit(Connection conn, boolean isMySQL, UUID playerUuid, String itemId,
                                      int amount, int limit, String today) throws SQLException {
        String selectSql = "SELECT buy_count, last_date FROM daily_limits WHERE player_uuid = ? AND item_id = ? FOR UPDATE";
        int currentCount = 0;
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setString(1, playerUuid.toString());
            ps.setString(2, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && today.equals(rs.getString("last_date"))) {
                    currentCount = rs.getInt("buy_count");
                }
            }
        }

        int remaining = Math.max(0, limit - currentCount);
        if (remaining < amount) {
            return remaining;
        }

        if (isMySQL) {
            // 增量 UPSERT：即使两笔首次插入竞态也不会互相覆盖计数
            String upsertSql = "INSERT INTO daily_limits (player_uuid, item_id, buy_count, last_date) VALUES (?, ?, ?, ?) " +
                    "ON DUPLICATE KEY UPDATE buy_count = IF(last_date = VALUES(last_date), buy_count + VALUES(buy_count), VALUES(buy_count)), " +
                    "last_date = VALUES(last_date)";
            try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
                ps.setString(1, playerUuid.toString());
                ps.setString(2, itemId);
                ps.setInt(3, amount);
                ps.setString(4, today);
                ps.executeUpdate();
            }
        } else {
            String mergeSql = "MERGE INTO daily_limits (player_uuid, item_id, buy_count, last_date) KEY(player_uuid, item_id) VALUES (?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(mergeSql)) {
                ps.setString(1, playerUuid.toString());
                ps.setString(2, itemId);
                ps.setInt(3, currentCount + amount);
                ps.setString(4, today);
                ps.executeUpdate();
            }
        }
        return -1;
    }

    /**
     * 校验并递增终身限购计数（兼容 MySQL & H2）。
     * @return {@code -1} 表示成功预占；{@code >= 0} 表示超限时的剩余可买数量
     */
    static int tryIncrementPlayerLimit(Connection conn, boolean isMySQL, UUID playerUuid, String itemId,
                                       int amount, int limit) throws SQLException {
        String selectSql = "SELECT buy_count FROM player_item_limits WHERE player_uuid = ? AND item_id = ? FOR UPDATE";
        int currentCount = 0;
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setString(1, playerUuid.toString());
            ps.setString(2, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    currentCount = rs.getInt("buy_count");
                }
            }
        }

        int remaining = Math.max(0, limit - currentCount);
        if (remaining < amount) {
            return remaining;
        }

        if (isMySQL) {
            String upsertSql = "INSERT INTO player_item_limits (player_uuid, item_id, buy_count) VALUES (?, ?, ?) " +
                    "ON DUPLICATE KEY UPDATE buy_count = buy_count + ?";
            try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
                ps.setString(1, playerUuid.toString());
                ps.setString(2, itemId);
                ps.setInt(3, amount);
                ps.setInt(4, amount);
                ps.executeUpdate();
            }
        } else {
            String mergeSql = "MERGE INTO player_item_limits (player_uuid, item_id, buy_count) KEY(player_uuid, item_id) VALUES (?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(mergeSql)) {
                ps.setString(1, playerUuid.toString());
                ps.setString(2, itemId);
                ps.setInt(3, currentCount + amount);
                ps.executeUpdate();
            }
        }
        return -1;
    }

    // ==================== 外部经济原语（包级可见，供单测验证） ====================

    static boolean chargeMoney(XConomyAPI api, UUID uuid, String name, double amount) {
        return api != null && Double.isFinite(amount) && amount > 0
                && api.changePlayerBalance(uuid, name, BigDecimal.valueOf(amount), false) == 0;
    }

    static boolean refundMoney(XConomyAPI api, UUID uuid, String name, double amount) {
        return api != null && Double.isFinite(amount) && amount > 0
                && api.changePlayerBalance(uuid, name, BigDecimal.valueOf(amount), true) == 0;
    }

    static boolean chargePoints(PlayerPointsAPI api, UUID uuid, int points) {
        return api != null && points > 0 && api.take(uuid, points);
    }

    static boolean refundPoints(PlayerPointsAPI api, UUID uuid, int points) {
        return api != null && points > 0 && api.give(uuid, points);
    }

    private double getPlayerBalance(UUID uuid) {
        try {
            var data = xconomyAPI.getPlayerData(uuid);
            return data != null && data.getBalance() != null ? data.getBalance().doubleValue() : 0;
        } catch (Exception e) {
            plugin.getLogger().warning("获取金币余额失败: " + e.getMessage());
            return 0;
        }
    }

    private String checkConditions(Player player, List<String> conditions) {
        for (String condition : conditions) {
            String trimmed = condition.trim();
            if (trimmed.startsWith("!permission:")) {
                String perm = trimmed.substring(12);
                if (player.hasPermission(perm)) {
                    return "已拥有权限: " + perm;
                }
            } else if (trimmed.startsWith("permission:")) {
                String perm = trimmed.substring(11);
                if (!player.hasPermission(perm)) {
                    return "缺少权限: " + perm;
                }
            }
        }
        return null;
    }

    private void executeCommands(String playerName, List<String> commands) {
        FoliaSchedulerUtil.runOnGlobal(plugin, () -> {
            for (String cmd : commands) {
                String parsed = cmd.replace("{player}", playerName);
                try {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), parsed);
                } catch (Exception e) {
                    plugin.getLogger().warning("执行购买命令失败: " + parsed + " - " + e.getMessage());
                }
            }
        });
    }

    private void logTransaction(UUID playerUuid, String playerName, String itemId,
                                String itemKey, int amount, double cost, int points) {
        if (!plugin.getShopConfig().isLogTransactions()) return;
        String type = points > 0 ? "BUY_POINTS" : "BUY";
        plugin.getDatabaseQueue().submit("logTransaction", conn -> {
            String sql = "INSERT INTO transactions (player_uuid, player_name, item_id, item_key, amount, price, type, timestamp) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUuid.toString());
                ps.setString(2, playerName);
                ps.setString(3, itemId);
                ps.setString(4, itemKey);
                ps.setInt(5, amount);
                ps.setDouble(6, cost);
                ps.setString(7, type);
                ps.setLong(8, System.currentTimeMillis());
                ps.executeUpdate();
            }
            return null;
        });
    }

    public void shutdown() {
        // 执行器已统一由 FoliaShopPlugin 的 PlayerActionExecutor 托管
    }

    private static final class PurchaseTask {
        final UUID playerUuid;
        final String playerName;
        final ShopItem shopItem;
        final int amount;
        final Consumer<PurchaseResult> callback;

        PurchaseTask(UUID playerUuid, String playerName, ShopItem shopItem,
                     int amount, Consumer<PurchaseResult> callback) {
            this.playerUuid = playerUuid;
            this.playerName = playerName;
            this.shopItem = shopItem;
            this.amount = amount;
            this.callback = callback;
        }
    }

    public static class PurchaseResult {
        public final boolean success;
        public final String message;
        public final String itemKey;
        public final int amount;
        public final double cost;
        public final int points;

        public PurchaseResult(boolean success, String message, String itemKey,
                              int amount, double cost, int points) {
            this.success = success;
            this.message = message;
            this.itemKey = itemKey;
            this.amount = amount;
            this.cost = cost;
            this.points = points;
        }
    }
}
