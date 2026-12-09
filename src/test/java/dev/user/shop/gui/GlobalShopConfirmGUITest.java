package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.config.ShopConfig;
import dev.user.shop.globalshop.GlobalShopListing;
import dev.user.shop.globalshop.GlobalShopManager;
import dev.user.shop.globalshop.GlobalShopPurchaseManager;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GlobalShopConfirmGUITest {

    @Test
    void rapidConfirmClicksOnlySubmitPurchaseOnce() {
        FoliaShopPlugin plugin = mock(FoliaShopPlugin.class);
        ShopConfig config = mock(ShopConfig.class);
        GlobalShopManager gsManager = mock(GlobalShopManager.class);
        GlobalShopPurchaseManager purchaseManager = mock(GlobalShopPurchaseManager.class);
        when(plugin.getShopConfig()).thenReturn(config);
        when(config.getGUITitle("globalshop-confirm")).thenReturn("确认购买");
        when(plugin.getGlobalShopManager()).thenReturn(gsManager);
        when(gsManager.getPurchaseManager()).thenReturn(purchaseManager);

        GlobalShopListing listing = mock(GlobalShopListing.class);
        when(listing.getId()).thenReturn(42L);

        Player buyer = mock(Player.class);
        GlobalShopConfirmGUI gui = new GlobalShopConfirmGUI(plugin, buyer, listing, 0);

        gui.handleConfirm(buyer);
        gui.handleConfirm(buyer);
        gui.handleConfirm(buyer);

        verify(buyer, times(1)).closeInventory();
        verify(buyer, times(1)).sendMessage("§e正在购买...");
        verify(purchaseManager, times(1)).submitPurchase(eq(buyer), eq(42L), any());
    }

    @Test
    void browseRejectsSelfPurchaseBeforeOpeningConfirmGui() {
        FoliaShopPlugin plugin = mock(FoliaShopPlugin.class);
        ShopConfig config = mock(ShopConfig.class);
        when(plugin.getShopConfig()).thenReturn(config);
        when(config.getGUITitle("globalshop")).thenReturn("全球商店");

        UUID sellerId = UUID.randomUUID();
        Player seller = mock(Player.class);
        when(seller.getUniqueId()).thenReturn(sellerId);

        GlobalShopListing ownListing = mock(GlobalShopListing.class);
        when(ownListing.getSellerUuid()).thenReturn(sellerId.toString());

        GlobalShopBrowseGUI browseGUI = new GlobalShopBrowseGUI(plugin, seller, 0);
        browseGUI.handleSelectListing(seller, ownListing);

        verify(seller).sendMessage("§c不能购买自己上架的物品");
        verify(seller, never()).openInventory(any(org.bukkit.inventory.Inventory.class));
    }
}
