package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.shop.ShopItem;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemUtil;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * 管理员单品库存编辑界面。
 * 使用 GUI 局部草稿状态（不直接改写共享内存 ShopItem）：
 * - 相对增减（+1/+10/+64/-1/-10）保存时通过原子 SQL {@code stock = GREATEST(0, stock + delta)} 落库，
 *   不覆盖编辑期间其他子服的实时成交；
 * - 设为无限(-1) / 清空(0) 保存时走显式绝对写库；
 * - 点击“返回”放弃修改时不对内存或数据库造成任何副作用。
 */
public class ShopItemEditGUI extends AbstractGUI {

    private final ShopItem shopItem;
    private boolean absoluteOverride = false;
    private int absoluteStock = 0;
    private int pendingDelta = 0;
    private boolean saving = false;

    public ShopItemEditGUI(FoliaShopPlugin plugin, Player player, ShopItem shopItem) {
        super(plugin, player, "§c编辑: " + shopItem.getId(), 27);
        this.shopItem = shopItem;
    }

    @Override
    protected void initialize() {
        fillBorder();

        ItemStack infoItem = shopItem.getDisplayItem();
        if (infoItem == null) {
            infoItem = createDecorItem("empty", Material.BARRIER);
        }
        infoItem = infoItem.clone();
        ItemUtil.setDisplayName(infoItem, "§e§l" + shopItem.getId());
        List<String> lore = new ArrayList<>();
        lore.add("§7当前预览库存: " + getStockDisplay());
        if (!absoluteOverride && pendingDelta != 0) {
            lore.add("§7待提交增量: " + (pendingDelta > 0 ? "§a+" + pendingDelta : "§c" + pendingDelta));
        } else if (absoluteOverride) {
            lore.add("§7待提交模式: §e绝对设置");
        }
        lore.add("§7购买价格: §e" + plugin.getShopConfig().formatCurrency(shopItem.getBuyPrice()));
        lore.add("§7出售价格: §e" + plugin.getShopConfig().formatCurrency(shopItem.getSellPrice()));
        ItemUtil.setLore(infoItem, lore);
        setItem(4, infoItem);

        ItemStack unlimitedBtn = createDecorItem("unlimited", Material.NETHER_STAR);
        ItemUtil.setDisplayName(unlimitedBtn, "§a§l设置为无限库存");
        ItemUtil.setLore(unlimitedBtn, List.of("§7点击将库存设置为无限(-1)", "§7需点击保存生效"));
        setItem(10, unlimitedBtn, p -> setDraftAbsolute(-1));

        ItemStack minus10Btn = createDecorItem("decrease", Material.RED_WOOL);
        ItemUtil.setDisplayName(minus10Btn, "§c§l-10");
        ItemUtil.setLore(minus10Btn, List.of("§7减少10个库存"));
        setItem(11, minus10Btn, p -> adjustDraft(-10));

        ItemStack minus1Btn = createDecorItem("decrease", Material.RED_WOOL);
        ItemUtil.setDisplayName(minus1Btn, "§c§l-1");
        ItemUtil.setLore(minus1Btn, List.of("§7减少1个库存"));
        setItem(12, minus1Btn, p -> adjustDraft(-1));

        ItemStack plus1Btn = createDecorItem("increase", Material.LIME_WOOL);
        ItemUtil.setDisplayName(plus1Btn, "§a§l+1");
        ItemUtil.setLore(plus1Btn, List.of("§7增加1个库存"));
        setItem(14, plus1Btn, p -> adjustDraft(1));

        ItemStack plus10Btn = createDecorItem("increase", Material.LIME_WOOL);
        ItemUtil.setDisplayName(plus10Btn, "§a§l+10");
        ItemUtil.setLore(plus10Btn, List.of("§7增加10个库存"));
        setItem(15, plus10Btn, p -> adjustDraft(10));

        ItemStack plus64Btn = createDecorItem("increase", Material.LIME_WOOL);
        ItemUtil.setDisplayName(plus64Btn, "§a§l+64");
        ItemUtil.setLore(plus64Btn, List.of("§7增加64个库存"));
        setItem(16, plus64Btn, p -> adjustDraft(64));

        ItemStack clearStockBtn = createDecorItem("clear-stock", Material.BARRIER);
        ItemUtil.setDisplayName(clearStockBtn, "§c§l清空库存");
        ItemUtil.setLore(clearStockBtn, List.of(
            "§7点击将库存草稿设为 0",
            "§7点击保存后写入数据库"
        ));
        setItem(21, clearStockBtn, p -> setDraftAbsolute(0));

        ItemStack resetBtn = createDecorItem("reset", Material.BOOK);
        ItemUtil.setDisplayName(resetBtn, "§b§l从配置文件重置");
        ItemUtil.setLore(resetBtn, List.of(
            "§7点击从配置文件重新加载该物品的",
            "§7所有配置（包括价格、库存、分类、每日上限等）",
            "",
            "§c警告: 数据库中的修改将被覆盖！"
        ));
        setItem(22, resetBtn, p -> {
            boolean success = plugin.getShopManager().resetItemFromConfig(shopItem.getId());
            if (success) {
                player.sendMessage("§a已从配置文件重置 §e" + shopItem.getId());
                ShopItem refreshedItem = plugin.getShopManager().getItem(shopItem.getId());
                p.closeInventory();
                if (refreshedItem != null) {
                    new ShopItemEditGUI(plugin, p, refreshedItem).open();
                } else {
                    new ShopAdminGUI(plugin, p).open();
                }
            } else {
                player.sendMessage("§c配置文件中没有找到 §e" + shopItem.getId() + " §c的定义");
            }
        });

        ItemStack deleteBtn = createDecorItem("delete", Material.TNT);
        ItemUtil.setDisplayName(deleteBtn, "§4§l删除物品");
        ItemUtil.setLore(deleteBtn, List.of(
            "§7点击从数据库中删除该商店物品",
            "",
            "§c§l危险操作！此操作不可撤销！",
            "§7该物品将从商店中完全移除"
        ));
        setItem(23, deleteBtn, p -> new ConfirmDeleteGUI(plugin, p, shopItem, () -> {
            plugin.getShopManager().deleteItem(shopItem.getId());
            player.sendMessage("§c已删除商店物品 §e" + shopItem.getId());
            p.closeInventory();
            new ShopAdminGUI(plugin, p).open();
        }).open());

        ItemStack saveBtn = createDecorItem("save", Material.EMERALD_BLOCK);
        ItemUtil.setDisplayName(saveBtn, "§a§l保存并返回");
        ItemUtil.setLore(saveBtn, List.of("§7保存后库存: " + getStockDisplay()));
        setItem(25, saveBtn, this::handleSave);

        addBackButton(18, () -> new ShopAdminGUI(plugin, player).open());
    }

    private void handleSave(Player p) {
        if (saving) return;
        if (!absoluteOverride && pendingDelta == 0) {
            p.closeInventory();
            new ShopAdminGUI(plugin, p).open();
            return;
        }
        saving = true;
        if (absoluteOverride) {
            int target = absoluteStock;
            plugin.getShopManager().updateItemStock(shopItem.getId(), target, success ->
                    FoliaSchedulerUtil.runOnPlayer(plugin, p, () -> {
                        saving = false;
                        if (success) {
                            p.sendMessage("§a已保存 §e" + shopItem.getId() + " §a的库存设置: " + formatStock(target));
                            p.closeInventory();
                            new ShopAdminGUI(plugin, p).open();
                        } else {
                            p.sendMessage("§c保存 §e" + shopItem.getId() + " §c的库存失败，请重试！");
                        }
                    }));
        } else {
            int delta = pendingDelta;
            plugin.getShopManager().adjustItemStock(shopItem.getId(), delta, updatedStock ->
                    FoliaSchedulerUtil.runOnPlayer(plugin, p, () -> {
                        saving = false;
                        if (updatedStock != null) {
                            p.sendMessage("§a已原子调整 §e" + shopItem.getId() + " §a库存(" + (delta > 0 ? "+" + delta : delta) + ")，当前库存: " + formatStock(updatedStock));
                            p.closeInventory();
                            new ShopAdminGUI(plugin, p).open();
                        } else {
                            p.sendMessage("§c保存 §e" + shopItem.getId() + " §c的库存失败，请重试！");
                        }
                    }));
        }
    }

    private int getPreviewStock() {
        if (absoluteOverride) {
            return absoluteStock;
        }
        int base = shopItem.getStock();
        if (base < 0) {
            return pendingDelta == 0 ? -1 : Math.max(0, pendingDelta);
        }
        return Math.max(0, base + pendingDelta);
    }

    private String getStockDisplay() {
        return formatStock(getPreviewStock());
    }

    private String formatStock(int stock) {
        return stock < 0 ? "§a无限" : "§e" + stock;
    }

    private void adjustDraft(int delta) {
        if (absoluteOverride) {
            int base = absoluteStock < 0 ? 0 : absoluteStock;
            absoluteStock = Math.max(0, base + delta);
        } else if (shopItem.getStock() < 0) {
            absoluteOverride = true;
            absoluteStock = Math.max(0, delta);
            pendingDelta = 0;
        } else {
            int nextPreview = Math.max(0, shopItem.getStock() + pendingDelta + delta);
            pendingDelta = nextPreview - shopItem.getStock();
        }
        initialize();
    }

    private void setDraftAbsolute(int stock) {
        absoluteOverride = true;
        absoluteStock = stock;
        pendingDelta = 0;
        initialize();
    }
}
