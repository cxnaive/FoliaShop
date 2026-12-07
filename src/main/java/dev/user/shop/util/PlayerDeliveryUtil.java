package dev.user.shop.util;

import dev.user.shop.FoliaShopPlugin;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.sql.PreparedStatement;
import java.util.Collection;
import java.util.UUID;

/**
 * 统一安全物品投递原语（Asset Conservation）。
 * <p>
 * 保证任何已成交或应退还的物品在以下场景绝不丢失：
 * 1. 玩家在线且背包足够：在玩家实体区域线程（{@link Player#getScheduler()}）直接放入背包；
 * 2. 玩家在线但背包部分/全部满：能放入的放入背包，未放入的精确数量写入 {@code global_shop_returns} 待领取邮箱；
 * 3. 玩家已离线、切服或调度期间实体 retired：全量写入 {@code global_shop_returns} 待领取邮箱，上线后随时领取；
 * 4. 序列化数据损坏反序列化失败：保留原始字节写入待领取邮箱，绝不静默丢弃。
 */
public final class PlayerDeliveryUtil {

    public static final String REASON_PURCHASE = "PURCHASE";
    public static final String REASON_RETURN = "RETURN";
    public static final String REASON_SHOP_BUY = "SHOP_BUY";
    public static final String REASON_SHOP_SELL_RETURN = "SHOP_SELL_RET";

    private PlayerDeliveryUtil() {}

    /**
     * 投递一个已构造的 {@link ItemStack}（调用前应确保 item 为独立克隆且可在当前线程安全序列化）。
     * 先预序列化字节用于离线/满包兜底，再调度至玩家实体区域线程发放。
     */
    public static void deliverItemOrStore(FoliaShopPlugin plugin, UUID playerUuid,
                                          ItemStack item, String itemKey, String displayName,
                                          String reason, Long listingId,
                                          Runnable onOnlineFinished) {
        if (item == null || item.getAmount() <= 0) return;

        int amount = item.getAmount();
        ItemStack singleTemplate = item.clone();
        singleTemplate.setAmount(1);
        byte[] serialized = safeSerialize(plugin, singleTemplate);
        String resolvedKey = (itemKey != null && !itemKey.isEmpty()) ? itemKey : ItemUtil.getItemKey(singleTemplate);
        String resolvedName = (displayName != null && !displayName.isEmpty()) ? displayName : ItemUtil.getDisplayName(singleTemplate);

        deliverSerializedOrStore(plugin, playerUuid, item.clone(), serialized,
                resolvedKey, resolvedName, amount, reason, listingId, onOnlineFinished);
    }

    /**
     * 投递已序列化的物品字节数据（适用于全球商店购买、上架失败退物、会话超时/取消退物）。
     */
    public static void deliverBytesOrStore(FoliaShopPlugin plugin, UUID playerUuid,
                                           byte[] itemData, String itemKey, String displayName,
                                           int amount, String reason, Long listingId,
                                           Runnable onOnlineFinished) {
        if (itemData == null || amount <= 0) return;
        deliverSerializedOrStore(plugin, playerUuid, null, itemData,
                itemKey, displayName, amount, reason, listingId, onOnlineFinished);
    }

    private static void deliverSerializedOrStore(FoliaShopPlugin plugin, UUID playerUuid,
                                                 ItemStack prebuiltItem, byte[] itemData,
                                                 String itemKey, String displayName,
                                                 int amount, String reason, Long listingId,
                                                 Runnable onOnlineFinished) {
        Runnable storeAll = () -> storeInMailbox(plugin, playerUuid, itemData, itemKey, displayName, amount, reason, listingId);

        Player player = Bukkit.getPlayer(playerUuid);
        if (player == null || !player.isOnline()) {
            storeAll.run();
            return;
        }

        FoliaSchedulerUtil.runOnPlayer(plugin, player, () -> {
            ItemStack toGive = (prebuiltItem != null) ? prebuiltItem.clone() : ItemDataUtil.deserializeItem(itemData);
            if (toGive == null) {
                plugin.getLogger().warning("[安全投递] 物品反序列化失败，已转存待领取邮箱: player=" + player.getName() + " reason=" + reason);
                storeAll.run();
                player.sendMessage("§c物品数据异常，已存入待领取列表，请使用 §e/fshop returns §c查看");
                if (onOnlineFinished != null) {
                    onOnlineFinished.run();
                }
                return;
            }

            toGive.setAmount(amount);
            Collection<ItemStack> leftover = player.getInventory().addItem(toGive).values();
            if (!leftover.isEmpty()) {
                int leftoverCount = leftover.stream().mapToInt(ItemStack::getAmount).sum();
                if (leftoverCount > 0) {
                    if (itemData != null) {
                        storeInMailbox(plugin, playerUuid, itemData, itemKey, displayName, leftoverCount, reason, listingId);
                        player.sendMessage("§e背包空间不足，剩余 §f" + leftoverCount + " §e个物品已存入待领取列表（§6/fshop returns§e）");
                    } else {
                        for (ItemStack drop : leftover) {
                            player.getWorld().dropItemNaturally(player.getLocation(), drop);
                        }
                        player.sendMessage("§e背包已满，部分物品已掉落在脚下！");
                    }
                }
            }
            if (onOnlineFinished != null) {
                onOnlineFinished.run();
            }
        }, storeAll);
    }

    /**
     * 直接持久化到待领取邮箱表 {@code global_shop_returns}（离线/retired/满包统一兜底）。
     */
    public static void storeInMailbox(FoliaShopPlugin plugin, UUID playerUuid,
                                      byte[] itemData, String itemKey, String displayName,
                                      int amount, String reason, Long listingId) {
        if (itemData == null || amount <= 0) {
            plugin.getLogger().severe("[安全投递] 无法写入待领取邮箱（序列化数据为空）! player=" + playerUuid + " key=" + itemKey + " amount=" + amount + " reason=" + reason);
            return;
        }
        String safeReason = (reason != null && reason.length() <= 16) ? reason : REASON_RETURN;
        plugin.getDatabaseQueue().submit("写入待领取邮箱", conn -> {
            String sql = "INSERT INTO global_shop_returns (owner_uuid, listing_id, item_data, item_key, item_display_name, amount, earnings, reason, created_at, claimed) " +
                         "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, FALSE)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUuid.toString());
                if (listingId != null) {
                    ps.setLong(2, listingId);
                } else {
                    ps.setNull(2, java.sql.Types.BIGINT);
                }
                ps.setBytes(3, itemData);
                ps.setString(4, itemKey);
                ps.setString(5, displayName);
                ps.setInt(6, amount);
                ps.setString(7, safeReason);
                ps.setLong(8, System.currentTimeMillis());
                ps.executeUpdate();
            }
            return null;
        }, r -> {}, e -> plugin.getLogger().severe("[安全投递] 写入待领取邮箱失败! player=" + playerUuid + " key=" + itemKey + " amount=" + amount + " err=" + e.getMessage()));
    }

    private static byte[] safeSerialize(FoliaShopPlugin plugin, ItemStack item) {
        try {
            return ItemDataUtil.serializeItem(item);
        } catch (Throwable t) {
            plugin.getLogger().warning("[安全投递] 预序列化物品失败: " + t.getMessage());
            return null;
        }
    }
}
