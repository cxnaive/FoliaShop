package dev.user.shop.globalshop;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemDataUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 全球商店 / 通用待领取物品与收益管理器。
 * <p>
 * 第一性原理保障：
 * - 只读查询走 {@code DatabaseQueue.submitRead} 并发读池；
 * - 领取物品与领取全部收益均走 {@link dev.user.shop.util.PlayerActionExecutor} 按 UUID 串行；
 * - 数据库端全部采用单事务 {@code SELECT ... FOR UPDATE} + 条件 {@code UPDATE ... WHERE claimed = FALSE}
 *   + 受影响行数校验，彻底杜绝并发/切服双领；
 * - 收益发放先短事务置 {@code claimed = TRUE} 释放行锁再调 XConomy，存款失败精确按原行 ID 回滚；
 * - 物品发放在玩家实体区域线程（{@link Player#getScheduler()}）执行，{@code retired}/离线/满包安全回滚或留存。
 */
public class GlobalShopReturnManager {

    private final FoliaShopPlugin plugin;

    public GlobalShopReturnManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * 获取玩家所有未领取的条目（走并发只读池，回调运行在读线程，调用方自行切至玩家区域线程）。
     */
    public void getUnclaimedReturns(UUID ownerUuid, Consumer<List<GlobalShopReturnEntry>> callback) {
        plugin.getDatabaseQueue().submitRead("查询待领取条目", conn -> {
            List<GlobalShopReturnEntry> entries = new ArrayList<>();
            String sql = "SELECT * FROM global_shop_returns WHERE owner_uuid = ? AND claimed = FALSE ORDER BY created_at DESC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, ownerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        entries.add(GlobalShopReturnEntry.fromResultSet(rs));
                    }
                }
            }
            return entries;
        }, callback, e -> {
            plugin.getLogger().severe("查询待领取条目失败: " + e.getMessage());
            callback.accept(new ArrayList<>());
        });
    }

    /**
     * 领取单个条目（物品或收益）。
     */
    public void claimItem(PlayerContext ctx, long returnId, Consumer<ClaimOutcome> callback) {
        UUID ownerUuid = ctx.uuid();
        boolean accepted = plugin.getPlayerActionExecutor().submit(ownerUuid, "gs:claim:" + returnId, () -> {
            ClaimItemData data = claimSingleItemFromDb(ownerUuid, returnId);
            if (data == null) {
                FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, p -> callback.accept(new ClaimOutcome(false, 0)), null);
                return;
            }

            // 情况 A：纯收益条目 — 短事务已释放行锁，直接在 PlayerActionExecutor 线程调用 XConomy 存款（支持离线按 UUID 到账）
            if (data.itemData == null && data.earnings > 0) {
                Player online = Bukkit.getPlayer(ownerUuid);
                String playerName = (online != null) ? online.getName() : (ctx.playerName() != null ? ctx.playerName() : "");
                boolean deposited = plugin.getEconomyManager().deposit(ownerUuid, playerName, data.earnings);
                if (deposited) {
                    FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid,
                            p -> callback.accept(new ClaimOutcome(true, data.earnings)), null);
                } else {
                    rollbackClaimsByIdsSync(List.of(returnId));
                    FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, p -> {
                        p.sendMessage("§c收益到账失败，请稍后重试");
                        callback.accept(new ClaimOutcome(false, 0));
                    }, null);
                }
                return;
            }

            // 情况 B：包含物品的条目 — 必须在玩家实体区域线程操作背包，retired/离线时自动回滚 claimed
            Runnable retiredRollback = () -> rollbackClaimAsync(returnId);
            FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, player -> {
                ItemStack item = ItemDataUtil.deserializeItem(data.itemData);
                if (item == null) {
                    rollbackClaimAsync(returnId);
                    player.sendMessage("§c物品数据异常，领取已回滚，请联系管理员");
                    callback.accept(new ClaimOutcome(false, 0));
                    return;
                }
                item.setAmount(data.amount);
                if (!hasSpace(player, item)) {
                    rollbackClaimAsync(returnId);
                    player.sendMessage("§c背包空间不足，请清理背包后再领取");
                    callback.accept(new ClaimOutcome(false, 0));
                    return;
                }

                Map<Integer, ItemStack> leftover = player.getInventory().addItem(item);
                if (!leftover.isEmpty()) {
                    int leftoverCount = leftover.values().stream().mapToInt(ItemStack::getAmount).sum();
                    if (leftoverCount > 0) {
                        PlayerDeliveryUtil.storeInMailbox(
                                plugin, player.getUniqueId(), data.itemData,
                                data.itemKey, data.itemDisplayName, leftoverCount,
                                PlayerDeliveryUtil.REASON_RETURN, null
                        );
                        player.sendMessage("§e背包空间不足，" + leftoverCount + " 个物品已重新存入待领取列表");
                    }
                }

                // 兼容极少数同时带物品和收益的历史脏数据
                if (data.earnings > 0) {
                    double earnings = data.earnings;
                    String pName = player.getName();
                    plugin.getPlayerActionExecutor().submit(ownerUuid, "gs:claimMixedEarnings:" + returnId, () -> {
                        boolean deposited = plugin.getEconomyManager().deposit(ownerUuid, pName, earnings);
                        if (!deposited) {
                            plugin.getLogger().warning("[全球商店] 领取条目 " + returnId + " 物品已发但收益存款失败: " + earnings);
                        }
                        FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid,
                                p -> callback.accept(new ClaimOutcome(true, deposited ? earnings : 0)), null);
                    });
                    return;
                }

                callback.accept(new ClaimOutcome(true, 0));
            }, retiredRollback);
        });

        if (!accepted) {
            callback.accept(new ClaimOutcome(false, 0));
        }
    }

    /**
     * 领取全部待领取收益（向后兼容重载）。
     */
    public void claimAllEarnings(UUID ownerUuid, Consumer<Double> callback) {
        Player p = Bukkit.getPlayer(ownerUuid);
        claimAllEarnings(ownerUuid, p != null ? p.getName() : "", callback);
    }

    /**
     * 原子领取全部待领取收益：
     * 1. 在单事务内 {@code SELECT ... FOR UPDATE} + {@code UPDATE ... WHERE id IN (...) AND owner_uuid = ? AND claimed = FALSE}
     *    并严格校验受影响行数等于锁定行数后 commit；
     * 2. 释放行锁后在 PlayerActionExecutor 线程调用 XConomy 存款（支持切服/离线按 UUID 入账）；
     * 3. 若存款失败，精确按原 ID 列表恢复 {@code claimed = FALSE}（不伪造新行）。
     */
    public void claimAllEarnings(UUID ownerUuid, String ownerName, Consumer<Double> callback) {
        boolean accepted = plugin.getPlayerActionExecutor().submit(ownerUuid, "gs:claimAllEarnings", () -> {
            EarningsClaimResult claimed = claimAllEarningsFromDb(ownerUuid);
            if (claimed == null || claimed.ids().isEmpty() || claimed.total() <= 0) {
                FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, p -> callback.accept(0.0), null);
                return;
            }

            Player online = Bukkit.getPlayer(ownerUuid);
            String resolvedName = (online != null) ? online.getName() : (ownerName != null ? ownerName : "");

            boolean deposited = plugin.getEconomyManager().deposit(ownerUuid, resolvedName, claimed.total());
            if (!deposited) {
                plugin.getLogger().warning("[全球商店] 批量收益存入失败，精确回滚原条目 claimed=FALSE: owner=" + ownerUuid + " ids=" + claimed.ids());
                rollbackClaimsByIdsSync(claimed.ids());
                FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, p -> callback.accept(0.0), null);
                return;
            }

            FoliaSchedulerUtil.runOnPlayer(plugin, ownerUuid, p -> callback.accept(claimed.total()), null);
        });

        if (!accepted) {
            callback.accept(0.0);
        }
    }

    /**
     * 获取未领取条目数量（走并发只读池，用于登录提醒）。
     */
    public void getUnclaimedCount(UUID ownerUuid, Consumer<Integer> callback) {
        plugin.getDatabaseQueue().submitRead("查询未领取数量", conn -> {
            String sql = "SELECT COUNT(*) FROM global_shop_returns WHERE owner_uuid = ? AND claimed = FALSE";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, ownerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            }
            return 0;
        }, callback, e -> callback.accept(0));
    }

    // ==================== 事务内原子 SQL 原语（包级可见，供 H2 单测直接验证） ====================

    private ClaimItemData claimSingleItemFromDb(UUID ownerUuid, long returnId) {
        try (Connection conn = plugin.getDatabaseManager().getConnection()) {
            return claimSingleInTx(conn, ownerUuid, returnId);
        } catch (SQLException e) {
            plugin.getLogger().severe("领取条目数据库异常: " + e.getMessage());
            return null;
        }
    }

    static ClaimItemData claimSingleInTx(Connection conn, UUID ownerUuid, long returnId) throws SQLException {
        conn.setAutoCommit(false);
        try {
            String selectSql = "SELECT item_data, item_key, item_display_name, amount, earnings " +
                    "FROM global_shop_returns WHERE id = ? AND owner_uuid = ? AND claimed = FALSE FOR UPDATE";
            byte[] itemData;
            String itemKey;
            String itemDisplayName;
            int amount;
            double earnings;

            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setLong(1, returnId);
                ps.setString(2, ownerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return null;
                    }
                    itemData = rs.getBytes("item_data");
                    itemKey = rs.getString("item_key");
                    itemDisplayName = rs.getString("item_display_name");
                    amount = rs.getInt("amount");
                    earnings = rs.getDouble("earnings");
                }
            }

            if (itemData == null && earnings <= 0) {
                conn.rollback();
                return null;
            }

            String updateSql = "UPDATE global_shop_returns SET claimed = TRUE WHERE id = ? AND owner_uuid = ? AND claimed = FALSE";
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setLong(1, returnId);
                ps.setString(2, ownerUuid.toString());
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return null;
                }
            }

            conn.commit();
            return new ClaimItemData(itemData, itemKey, itemDisplayName, amount, earnings);
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private EarningsClaimResult claimAllEarningsFromDb(UUID ownerUuid) {
        try (Connection conn = plugin.getDatabaseManager().getConnection()) {
            return claimAllEarningsInTx(conn, ownerUuid);
        } catch (SQLException e) {
            plugin.getLogger().severe("领取全部收益数据库异常: " + e.getMessage());
            return null;
        }
    }

    static EarningsClaimResult claimAllEarningsInTx(Connection conn, UUID ownerUuid) throws SQLException {
        conn.setAutoCommit(false);
        try {
            String selectSql = "SELECT id, earnings FROM global_shop_returns " +
                    "WHERE owner_uuid = ? AND claimed = FALSE AND earnings > 0 AND item_data IS NULL FOR UPDATE";
            List<Long> ids = new ArrayList<>();
            double totalEarnings = 0;

            try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                ps.setString(1, ownerUuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getLong("id"));
                        totalEarnings += rs.getDouble("earnings");
                    }
                }
            }

            if (ids.isEmpty() || totalEarnings <= 0) {
                conn.rollback();
                return new EarningsClaimResult(List.of(), 0);
            }

            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) placeholders.append(",");
                placeholders.append("?");
            }
            String updateSql = "UPDATE global_shop_returns SET claimed = TRUE " +
                    "WHERE id IN (" + placeholders + ") AND owner_uuid = ? AND claimed = FALSE";
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setLong(i + 1, ids.get(i));
                }
                ps.setString(ids.size() + 1, ownerUuid.toString());
                updated = ps.executeUpdate();
            }

            if (updated != ids.size()) {
                // 严格守卫：受影响行数与预期不符说明并发冲突，整事务回滚防止多发
                conn.rollback();
                return new EarningsClaimResult(List.of(), 0);
            }

            conn.commit();
            return new EarningsClaimResult(ids, totalEarnings);
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    static void rollbackClaimsByIdsInConn(Connection conn, List<Long> ids) throws SQLException {
        if (ids == null || ids.isEmpty()) return;
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) placeholders.append(",");
            placeholders.append("?");
        }
        String sql = "UPDATE global_shop_returns SET claimed = FALSE WHERE id IN (" + placeholders + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < ids.size(); i++) {
                ps.setLong(i + 1, ids.get(i));
            }
            ps.executeUpdate();
        }
    }

    private void rollbackClaimsByIdsSync(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        try (Connection conn = plugin.getDatabaseManager().getConnection()) {
            rollbackClaimsByIdsInConn(conn, ids);
        } catch (SQLException e) {
            plugin.getLogger().severe("同步回滚待领取状态失败 ids=" + ids + ": " + e.getMessage());
        }
    }

    private void rollbackClaimAsync(long returnId) {
        plugin.getDatabaseQueue().submit("回滚领取状态", conn -> {
            rollbackClaimsByIdsInConn(conn, List.of(returnId));
            return null;
        }, r -> {}, e -> plugin.getLogger().warning("回滚领取状态失败: " + e.getMessage()));
    }

    private boolean hasSpace(Player player, ItemStack item) {
        int remaining = item.getAmount();
        for (ItemStack slot : player.getInventory().getStorageContents()) {
            if (slot == null || slot.getType().isAir()) {
                remaining -= item.getMaxStackSize();
            } else if (slot.isSimilar(item)) {
                remaining -= (item.getMaxStackSize() - slot.getAmount());
            }
            if (remaining <= 0) return true;
        }
        return false;
    }

    public record PlayerContext(UUID uuid, String playerName) {
        public PlayerContext(UUID uuid) {
            this(uuid, "");
        }
    }

    public record ClaimOutcome(boolean success, double earnings) {}
    record ClaimItemData(byte[] itemData, String itemKey, String itemDisplayName, int amount, double earnings) {}
    record EarningsClaimResult(List<Long> ids, double total) {}
}
