package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.shop.ShopItem;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemDataUtil;
import dev.user.shop.util.ItemUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import dev.user.shop.util.PriceUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class SellGUI extends AbstractGUI {

    private final List<Integer> sellSlots;

    public SellGUI(FoliaShopPlugin plugin, Player player) {
        super(plugin, player, "§8出售物品", 54);
        this.sellSlots = new ArrayList<>();
    }

    @Override
    protected void initialize() {
        fillBorder();

        ItemStack info = createDecorItem("info", Material.PAPER);
        ItemUtil.setDisplayName(info, "§e§l出售说明");
        ItemUtil.setLore(info, List.of(
            "§7将物品放入下方格子",
            "§7点击确认出售按钮出售",
            "",
            "§7系统只会收购商店中有收购价的物品"
        ));
        setItem(4, info);

        sellSlots.clear();
        for (int row = 1; row <= 4; row++) {
            for (int col = 1; col <= 7; col++) {
                sellSlots.add(row * 9 + col);
            }
        }

        ItemStack confirm = createDecorItem("confirm", Material.LIME_WOOL);
        ItemUtil.setDisplayName(confirm, "§a§l确认出售");
        ItemUtil.setLore(confirm, List.of(
            "§7点击出售格子中的所有物品",
            ""
        ));
        setItem(49, confirm, this::confirmSell);

        addBackButton(52, () -> new ShopCategoryGUI(plugin, player).open());
    }

    private void confirmSell(Player player) {
        if (!plugin.getShopConfig().isSellSystemEnabled()) {
            player.sendMessage("§c系统回收功能已关闭！");
            return;
        }

        // 第一阶段（玩家区域线程）：收集可售条目并预序列化字节快照，确保离线/失败/截断兜底绝不丢物
        List<SellEntry> entries = new ArrayList<>();
        Map<String, Double> categoryTotals = new LinkedHashMap<>();
        for (int slot : sellSlots) {
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType() == Material.AIR) continue;

            SellPriceResult result = getSellPrice(item);
            if (result.price <= 0) continue;

            int amount = item.getAmount();
            double reward = result.price * amount;
            String itemKey = ItemUtil.getItemKey(item);
            String displayName = ItemUtil.getDisplayName(item);
            ItemStack singleTemplate = item.clone();
            singleTemplate.setAmount(1);
            byte[] serialized = safeSerialize(singleTemplate);

            SellEntry entry = new SellEntry(
                    slot, item.clone(), serialized, amount, reward,
                    result.shopItemId, itemKey, displayName, result.category
            );
            entries.add(entry);

            if (entry.category != null) {
                categoryTotals.merge(entry.category, reward, Double::sum);
            }
        }

        if (entries.isEmpty()) {
            player.sendMessage("§c没有可以出售的物品！");
            return;
        }

        // 原子清空可售格子再关闭 GUI（不可售的物品仍留在格子中由 onInventoryClose 同步退回背包）
        for (SellEntry entry : entries) {
            inventory.setItem(entry.slot, null);
        }
        player.closeInventory();
        player.sendMessage("§e正在处理出售请求...");

        UUID playerUuid = player.getUniqueId();
        String playerName = player.getName();

        // 第二阶段（PlayerActionExecutor 按 UUID 串行）：一次完成限额预留 + 截断拆分 + XConomy 存款 + 失败补偿
        boolean accepted = plugin.getPlayerActionExecutor().submit(playerUuid, "shop:sell", () ->
                processSellInWorker(playerUuid, playerName, entries, categoryTotals));
        if (!accepted) {
            // 执行器关闭时立即退回全部物品
            for (SellEntry entry : entries) {
                returnEntrySafely(playerUuid, entry, entry.amount);
            }
            player.sendMessage("§c商店系统已关闭，物品已退回");
        }
    }

    private void processSellInWorker(UUID playerUuid, String playerName,
                                     List<SellEntry> entries, Map<String, Double> categoryTotals) {
        // 1. 原子预留分类每日出售额度
        Map<String, Double> reservedAmounts = plugin.getShopManager()
                .tryReserveCategorySellAmountsSync(playerUuid, categoryTotals);

        // 2. 贪心拆分：按顺序尽量多卖，超限时拆分堆叠
        Map<String, Double> categoryAccumulated = new HashMap<>();
        List<SellEntry> sellEntries = new ArrayList<>();
        List<ReturnPiece> truncatedReturns = new ArrayList<>();

        for (SellEntry entry : entries) {
            if (entry.category == null || !reservedAmounts.containsKey(entry.category)) {
                sellEntries.add(entry);
                continue;
            }
            double budget = reservedAmounts.get(entry.category);
            double accumulated = categoryAccumulated.getOrDefault(entry.category, 0.0);
            double remaining = budget - accumulated;

            if (remaining <= 0) {
                truncatedReturns.add(new ReturnPiece(entry, entry.amount));
                continue;
            }

            double pricePerUnit = entry.reward / entry.amount;
            if (entry.reward <= remaining + 1e-9) {
                sellEntries.add(entry);
                categoryAccumulated.merge(entry.category, entry.reward, Double::sum);
            } else {
                int maxAffordable = (int) (remaining / pricePerUnit);
                if (maxAffordable <= 0) {
                    truncatedReturns.add(new ReturnPiece(entry, entry.amount));
                    continue;
                }
                ItemStack soldStack = entry.originalItem.clone();
                soldStack.setAmount(maxAffordable);
                double actualReward = pricePerUnit * maxAffordable;

                SellEntry splitEntry = new SellEntry(
                        entry.slot, soldStack, entry.serializedSingle, maxAffordable, actualReward,
                        entry.shopItemId, entry.itemKey, entry.displayName, entry.category
                );
                sellEntries.add(splitEntry);
                categoryAccumulated.merge(entry.category, actualReward, Double::sum);

                int returnAmount = entry.amount - maxAffordable;
                if (returnAmount > 0) {
                    truncatedReturns.add(new ReturnPiece(entry, returnAmount));
                }
            }
        }

        // 3. 释放未使用的预留额度
        Map<String, Double> excessReserved = new HashMap<>();
        for (Map.Entry<String, Double> reserved : reservedAmounts.entrySet()) {
            double used = categoryAccumulated.getOrDefault(reserved.getKey(), 0.0);
            double excess = reserved.getValue() - used;
            if (excess > 1e-9) {
                excessReserved.put(reserved.getKey(), excess);
            }
        }
        if (!excessReserved.isEmpty()) {
            plugin.getShopManager().rollbackCategorySellAmountsSync(playerUuid, excessReserved);
        }

        // 4. 安全退还被截断的物品（在线入包，离线/切服/满包入待领取邮箱，绝不吞物）
        for (ReturnPiece piece : truncatedReturns) {
            returnEntrySafely(playerUuid, piece.entry, piece.amount);
        }

        if (sellEntries.isEmpty()) {
            FoliaSchedulerUtil.runOnPlayer(plugin, playerUuid,
                    p -> p.sendMessage("§c今日出售额度已用完，物品已退回！"), null);
            return;
        }

        // 5. 直接在 PlayerActionExecutor 线程调用 XConomy 存款（支持离线按 UUID 入账）
        double totalReward = sellEntries.stream().mapToDouble(e -> e.reward).sum();
        int totalItems = sellEntries.stream().mapToInt(e -> e.amount).sum();

        boolean deposited = plugin.getEconomyManager().deposit(playerUuid, playerName, totalReward);
        if (!deposited) {
            // 存款失败：无条件回滚分类出售额度 + 无条件安全退还全部物品（不因玩家离线而丢物/漏回滚）
            rollbackSellReserveSync(playerUuid, categoryAccumulated);
            for (SellEntry entry : sellEntries) {
                returnEntrySafely(playerUuid, entry, entry.amount);
            }
            FoliaSchedulerUtil.runOnPlayer(plugin, playerUuid,
                    p -> p.sendMessage(Component.text("经济系统错误，出售已取消，物品已返还！").color(NamedTextColor.RED)),
                    null);
            return;
        }

        // 6. 存款成功：无条件补库存（SQL 守门仅对 stock >= 0 生效）和记交易日志
        if (plugin.getShopConfig().isAddStockOnSell()) {
            for (SellEntry entry : sellEntries) {
                if (entry.shopItemId != null && !entry.shopItemId.isEmpty()) {
                    plugin.getShopManager().atomicAddStock(entry.shopItemId, entry.amount);
                }
            }
        }
        for (SellEntry entry : sellEntries) {
            plugin.getShopManager().logTransaction(
                playerUuid, playerName,
                entry.itemKey != null ? entry.itemKey : "unknown",
                entry.itemKey != null ? entry.itemKey : "unknown",
                entry.amount,
                entry.reward,
                "SELL"
            );
        }

        Component sellMessage = plugin.getShopConfig().getComponent("sell-success-batch",
            Map.of("count", String.valueOf(sellEntries.size()),
                   "total", String.valueOf(totalItems),
                   "reward", String.format("%.2f", totalReward),
                   "currency", plugin.getShopConfig().getCurrencyName()));
        FoliaSchedulerUtil.runOnPlayer(plugin, playerUuid, p -> p.sendMessage(sellMessage), null);
    }

    private void rollbackSellReserveSync(UUID playerUuid, Map<String, Double> categoryAccumulated) {
        Map<String, Double> toRollback = new HashMap<>();
        for (Map.Entry<String, Double> entry : categoryAccumulated.entrySet()) {
            if (entry.getValue() > 0) {
                toRollback.put(entry.getKey(), entry.getValue());
            }
        }
        if (!toRollback.isEmpty()) {
            plugin.getShopManager().rollbackCategorySellAmountsSync(playerUuid, toRollback);
        }
    }

    private void returnEntrySafely(UUID playerUuid, SellEntry entry, int amount) {
        if (amount <= 0) return;
        if (entry.serializedSingle != null) {
            PlayerDeliveryUtil.deliverBytesOrStore(
                    plugin, playerUuid, entry.serializedSingle,
                    entry.itemKey, entry.displayName, amount,
                    PlayerDeliveryUtil.REASON_SHOP_SELL_RETURN, null, null
            );
        } else {
            ItemStack toReturn = entry.originalItem.clone();
            toReturn.setAmount(amount);
            PlayerDeliveryUtil.deliverItemOrStore(
                    plugin, playerUuid, toReturn, entry.itemKey, entry.displayName,
                    PlayerDeliveryUtil.REASON_SHOP_SELL_RETURN, null, null
            );
        }
    }

    private byte[] safeSerialize(ItemStack singleTemplate) {
        try {
            return ItemDataUtil.serializeItem(singleTemplate);
        } catch (Throwable t) {
            plugin.getLogger().warning("[系统回收] 预序列化物品失败: " + t.getMessage());
            return null;
        }
    }

    private static final class ReturnPiece {
        final SellEntry entry;
        final int amount;

        ReturnPiece(SellEntry entry, int amount) {
            this.entry = entry;
            this.amount = amount;
        }
    }

    private static final class SellEntry {
        final int slot;
        final ItemStack originalItem;
        final byte[] serializedSingle;
        final int amount;
        final double reward;
        final String shopItemId;
        final String itemKey;
        final String displayName;
        final String category;

        SellEntry(int slot, ItemStack originalItem, byte[] serializedSingle, int amount, double reward,
                  String shopItemId, String itemKey, String displayName, String category) {
            this.slot = slot;
            this.originalItem = originalItem;
            this.serializedSingle = serializedSingle;
            this.amount = amount;
            this.reward = reward;
            this.shopItemId = shopItemId;
            this.itemKey = itemKey;
            this.displayName = displayName;
            this.category = category;
        }
    }

    private SellPriceResult getSellPrice(ItemStack item) {
        ShopItem shopItem = plugin.getShopManager().findShopItemByStack(item);
        if (shopItem != null && shopItem.canSell()) {
            double price = shopItem.hasRandomSellPrice()
                ? PriceUtil.computeDailyPrice(player.getUniqueId(), shopItem.getId(), shopItem.getSellPrice(), shopItem.getSellPriceMax())
                : shopItem.getSellPrice();
            return new SellPriceResult(price, shopItem.getId(), shopItem.getCategory());
        }
        return new SellPriceResult(0, null, null);
    }

    private static final class SellPriceResult {
        final double price;
        final String shopItemId;
        final String category;

        SellPriceResult(double price, String shopItemId, String category) {
            this.price = price;
            this.shopItemId = shopItemId;
            this.category = category;
        }
    }

    public boolean isSellSlot(int slot) {
        return sellSlots.contains(slot);
    }

    public List<Integer> getSellSlots() {
        return sellSlots;
    }
}
