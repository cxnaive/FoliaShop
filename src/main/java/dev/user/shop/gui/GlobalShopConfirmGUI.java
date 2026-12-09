package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.globalshop.GlobalShopListing;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemUtil;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全球商店购买二次确认界面（防误触）。
 */
public class GlobalShopConfirmGUI extends AbstractGUI {

    static final int CONFIRM_SLOT = 11;
    static final int PREVIEW_SLOT = 13;
    static final int CANCEL_SLOT = 15;

    private final GlobalShopListing listing;
    private final int returnPage;
    private final AtomicBoolean submitted = new AtomicBoolean(false);

    public GlobalShopConfirmGUI(FoliaShopPlugin plugin, Player player, GlobalShopListing listing, int returnPage) {
        super(plugin, player, plugin.getShopConfig().getGUITitle("globalshop-confirm"), 27);
        this.listing = listing;
        this.returnPage = Math.max(0, returnPage);
    }

    @Override
    protected void initialize() {
        fillBorder();

        String currencyName = plugin.getShopConfig().getCurrencyName();
        String priceText = String.format("%.2f", listing.getPrice()) + " " + currencyName;

        // 中间槽位：展示商品完整预览（保留物品原有 Lore 与附魔，并在底部追加交易信息）
        ItemStack preview = listing.deserializeItem();
        if (preview == null) {
            preview = createDecorItem("item-fallback", Material.CHEST);
            ItemUtil.setDisplayName(preview, "§f" + listing.getItemDisplayName());
        } else {
            preview = preview.clone();
            preview.setAmount(Math.min(Math.max(1, listing.getAmount()), 64));
        }
        ItemUtil.addLore(preview, List.of(
                "",
                "§8────────────────",
                "§7卖家: §f" + listing.getSellerName(),
                "§7数量: §f" + listing.getAmount(),
                "§7售价: §e" + priceText
        ));
        setItem(PREVIEW_SLOT, preview);

        // 左侧槽位：确认购买（带防连点原子开关）
        ItemStack confirmBtn = createDecorItem("confirm", Material.LIME_WOOL);
        ItemUtil.setDisplayName(confirmBtn, "§a§l确认购买");
        ItemUtil.setLore(confirmBtn, List.of(
                "§7将支付: §e" + priceText,
                "§7数量: §f" + listing.getAmount(),
                "",
                "§a点击确认付款购买"
        ));
        setItem(CONFIRM_SLOT, confirmBtn, this::handleConfirm);

        // 右侧槽位：取消并返回浏览页
        ItemStack cancelBtn = createDecorItem("cancel", Material.RED_WOOL);
        ItemUtil.setDisplayName(cancelBtn, "§c§l取消");
        ItemUtil.setLore(cancelBtn, List.of(
                "§7点击取消购买",
                "",
                "§7返回全球商店"
        ));
        setItem(CANCEL_SLOT, cancelBtn, this::handleCancel);
    }

    void handleConfirm(Player clicker) {
        if (!submitted.compareAndSet(false, true)) {
            return;
        }
        clicker.closeInventory();
        clicker.sendMessage("§e正在购买...");

        plugin.getGlobalShopManager().getPurchaseManager().submitPurchase(clicker, listing.getId(), result ->
                FoliaSchedulerUtil.runOnPlayer(plugin, clicker, () -> clicker.sendMessage(result.getMessage()))
        );
    }

    void handleCancel(Player clicker) {
        clicker.closeInventory();
        new GlobalShopBrowseGUI(plugin, clicker, returnPage).open();
    }
}
