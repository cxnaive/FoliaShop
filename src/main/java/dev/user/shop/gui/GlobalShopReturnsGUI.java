package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.globalshop.GlobalShopReturnEntry;
import dev.user.shop.globalshop.GlobalShopReturnManager;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemUtil;
import dev.user.shop.util.MessageUtil;
import dev.user.shop.util.PlayerDeliveryUtil;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * 待领取物品与收益界面（支持全球商店与普通商店离线/满包兜底投递）。
 */
public class GlobalShopReturnsGUI extends AbstractGUI {

    private int page = 0;
    private boolean claiming = false;
    private static final int ITEMS_PER_PAGE = 28;

    public GlobalShopReturnsGUI(FoliaShopPlugin plugin, Player player) {
        this(plugin, player, 0);
    }

    public GlobalShopReturnsGUI(FoliaShopPlugin plugin, Player player, int page) {
        super(plugin, player, plugin.getShopConfig().getGUITitle("globalshop-returns"), 54);
        this.page = page;
    }

    @Override
    protected void initialize() {
        fillBorder();

        plugin.getGlobalShopManager().getReturnManager().getUnclaimedReturns(player.getUniqueId(), entries ->
            FoliaSchedulerUtil.runOnPlayer(plugin, player, () -> {
                if (player.getOpenInventory().getTopInventory() != inventory) return;

                if (entries.isEmpty()) {
                    ItemStack emptyInfo = createDecorItem("empty", Material.BARRIER);
                    ItemUtil.setDisplayName(emptyInfo, "§7暂无待领取物品");
                    setItem(22, emptyInfo);
                } else {
                    int totalPages = (entries.size() + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE;
                    if (page >= totalPages) page = Math.max(0, totalPages - 1);

                    int startIdx = page * ITEMS_PER_PAGE;
                    int endIdx = Math.min(startIdx + ITEMS_PER_PAGE, entries.size());

                    int[] slots = getContentSlots();
                    for (int i = startIdx; i < endIdx; i++) {
                        GlobalShopReturnEntry entry = entries.get(i);
                        ItemStack displayItem = createDisplayItem(entry);
                        int slotIdx = i - startIdx;
                        if (slotIdx < slots.length) {
                            setItem(slots[slotIdx], displayItem, p -> handleClaim(p, entry));
                        }
                    }
                }

                setupNavigation(entries.size());
            })
        );
    }

    private ItemStack createDisplayItem(GlobalShopReturnEntry entry) {
        ItemStack display;
        if (entry.hasItem()) {
            display = entry.deserializeItem();
            if (display != null) {
                display = display.clone();
                display.setAmount(Math.min(entry.getAmount(), 64));
            } else {
                display = createDecorItem("empty", Material.BARRIER);
            }
        } else {
            display = createDecorItem("money", Material.SUNFLOWER);
            ItemUtil.setDisplayName(display, "§6§l出售收益");
        }

        List<String> lore = new ArrayList<>();
        if (entry.hasItem()) {
            lore.add("§7数量: §f" + entry.getAmount());
        }
        if (entry.hasEarnings()) {
            lore.add("§7收益: §e" + String.format("%.2f", entry.getEarnings()) + " " + plugin.getShopConfig().getCurrencyName());
        }

        String reasonText = switch (entry.getReason()) {
            case "SOLD" -> "§a出售收益";
            case "EXPIRED" -> "§c过期退回";
            case "CANCELLED" -> "§e取消退回";
            case PlayerDeliveryUtil.REASON_PURCHASE -> "§b全球商店购买";
            case PlayerDeliveryUtil.REASON_SHOP_BUY -> "§b系统商店购买";
            case PlayerDeliveryUtil.REASON_SHOP_SELL_RETURN -> "§e出售退回物品";
            case PlayerDeliveryUtil.REASON_RETURN -> "§e退回物品";
            default -> entry.getReason();
        };
        lore.add("§7类型: " + reasonText);
        lore.add("");
        lore.add("§a点击领取");

        ItemUtil.setLore(display, lore);
        return display;
    }

    private void handleClaim(Player player, GlobalShopReturnEntry entry) {
        if (claiming) return;
        if (!entry.hasItem() && !entry.hasEarnings()) return;

        claiming = true;
        GlobalShopReturnManager.PlayerContext ctx =
                new GlobalShopReturnManager.PlayerContext(player.getUniqueId(), player.getName());

        plugin.getGlobalShopManager().getReturnManager().claimItem(ctx, entry.getId(), outcome ->
            FoliaSchedulerUtil.runOnPlayer(plugin, player, () -> {
                claiming = false;
                if (outcome.success()) {
                    if (entry.hasItem()) {
                        StringBuilder msg = new StringBuilder("§a已领取物品");
                        if (outcome.earnings() > 0) {
                            msg.append("和§e").append(String.format("%.2f", outcome.earnings()))
                               .append(" ").append(plugin.getShopConfig().getCurrencyName()).append("§a收益");
                        }
                        player.sendMessage(msg.toString());
                    } else if (outcome.earnings() > 0) {
                        player.sendMessage("§a已领取 §e" + String.format("%.2f", outcome.earnings())
                                + " " + plugin.getShopConfig().getCurrencyName() + " §a收益");
                    }
                }
                new GlobalShopReturnsGUI(plugin, player, page).open();
            })
        );
    }

    private void setupNavigation(int totalEntries) {
        // 返回按钮：若全球商店开启则返回全球商店浏览，否则返回主菜单
        addBackButton(45, () -> {
            if (plugin.getShopConfig().isGlobalShopEnabled()) {
                new GlobalShopBrowseGUI(plugin, player).open();
            } else {
                new MainMenuGUI(plugin, player).open();
            }
        });

        // 领取全部收益按钮（防连点 + 事务原子化）
        ItemStack claimAllBtn = createDecorItem("claim-all", Material.GOLD_INGOT);
        ItemUtil.setDisplayName(claimAllBtn, "§6§l领取全部收益");
        ItemUtil.setLore(claimAllBtn, List.of("§7一键领取所有待领取收益"));
        setItem(48, claimAllBtn, p -> {
            if (claiming) return;
            claiming = true;
            plugin.getGlobalShopManager().getReturnManager().claimAllEarnings(p.getUniqueId(), p.getName(), total ->
                FoliaSchedulerUtil.runOnPlayer(plugin, p, () -> {
                    claiming = false;
                    if (total > 0) {
                        p.sendMessage("§a已领取 §e" + String.format("%.2f", total) + " " + plugin.getShopConfig().getCurrencyName() + " §a收益");
                    } else {
                        p.sendMessage("§c暂无可领取的收益");
                    }
                    new GlobalShopReturnsGUI(plugin, p, 0).open();
                })
            );
        });

        // 页码指示
        ItemStack pageInfo = createDecorItem("page-info", Material.PAPER);
        ItemUtil.setDisplayName(pageInfo, "§7第 §e" + (page + 1) + " §7页");
        setItem(49, pageInfo);

        // 上一页
        if (page > 0) {
            var decoration = plugin.getShopConfig().getGUIDecoration("prev-page");
            ItemStack prevBtn = ItemUtil.createItemFromKey(plugin,
                    decoration != null ? decoration.getMaterial() : "minecraft:arrow");
            if (prevBtn != null) {
                ItemUtil.setDisplayName(prevBtn, decoration != null ? MessageUtil.convertMiniMessageToLegacy(decoration.getName()) : "§e上一页");
                setItem(47, prevBtn, p -> new GlobalShopReturnsGUI(plugin, p, page - 1).open());
            }
        }

        // 下一页
        int totalPages = (totalEntries + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE;
        if (page < totalPages - 1) {
            var decoration = plugin.getShopConfig().getGUIDecoration("next-page");
            ItemStack nextBtn = ItemUtil.createItemFromKey(plugin,
                    decoration != null ? decoration.getMaterial() : "minecraft:arrow");
            if (nextBtn != null) {
                ItemUtil.setDisplayName(nextBtn, decoration != null ? MessageUtil.convertMiniMessageToLegacy(decoration.getName()) : "§e下一页");
                setItem(53, nextBtn, p -> new GlobalShopReturnsGUI(plugin, p, page + 1).open());
            }
        }

        // 关闭按钮
        addCloseButton(52);
    }

    private int[] getContentSlots() {
        int[] slots = new int[28];
        int idx = 0;
        for (int row = 1; row <= 4; row++) {
            for (int col = 1; col <= 7; col++) {
                slots[idx++] = row * 9 + col;
            }
        }
        return slots;
    }
}
