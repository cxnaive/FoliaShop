package dev.user.shop.listener;

import dev.user.shop.gui.GUIManager;
import dev.user.shop.gui.GachaMachineGUI;
import dev.user.shop.gui.GlobalShopSubmitGUI;
import dev.user.shop.gui.SellGUI;
import dev.user.shop.gui.ShopItemsGUI;
import dev.user.shop.gui.TargetedBookMachineGUI;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;

class GUIListenerTest {

    private final GUIListener listener = new GUIListener(null);
    private final Player player = mock(Player.class);
    private final Inventory top = mock(Inventory.class);
    private final PlayerInventory bottom = mock(PlayerInventory.class);

    @Test
    void playerInventorySlotMatchingShopItemDoesNotPurchase() {
        ShopItemsGUI gui = mock(ShopItemsGUI.class);
        when(top.getHolder()).thenReturn(gui);
        InventoryClickEvent event = click(bottom, 64, 10, ClickType.SHIFT_LEFT);

        listener.onInventoryClick(event);

        verify(event).setCancelled(true);
        verify(gui, never()).hasAction(anyInt());
        verify(gui, never()).handleItemClick(any(), anyInt(), any());
        verify(gui, never()).handleClick(anyInt(), any());
    }

    @Test
    void topShopItemStillDispatchesPurchaseClick() {
        ShopItemsGUI gui = mock(ShopItemsGUI.class);
        when(top.getHolder()).thenReturn(gui);
        InventoryClickEvent event = click(top, 10, 10, ClickType.LEFT);

        listener.onInventoryClick(event);

        verify(event).setCancelled(true);
        verify(gui).handleItemClick(player, 10, ClickType.LEFT);
    }

    @Test
    void playerInventorySlotMatchingGachaButtonDoesNotRunAction() {
        GachaMachineGUI gui = mock(GachaMachineGUI.class);
        when(top.getHolder()).thenReturn(gui);
        InventoryClickEvent event = click(bottom, 67, 13, ClickType.LEFT);

        listener.onInventoryClick(event);

        verify(event).setCancelled(true);
        verify(gui, never()).handleClick(anyInt(), any());
    }

    @Test
    void topGachaButtonStillRunsAction() {
        GachaMachineGUI gui = mock(GachaMachineGUI.class);
        when(top.getHolder()).thenReturn(gui);
        InventoryClickEvent event = click(top, 13, 13, ClickType.LEFT);

        listener.onInventoryClick(event);

        verify(event).setCancelled(true);
        verify(gui).handleClick(13, player);
    }

    @Test
    void sellGuiStillHandlesPlayerInventoryClicksSeparately() {
        SellGUI gui = mock(SellGUI.class);
        when(top.getHolder()).thenReturn(gui);
        when(gui.getInventory()).thenReturn(top);
        when(player.getInventory()).thenReturn(bottom);
        InventoryClickEvent event = click(bottom, 64, 10, ClickType.SHIFT_LEFT);

        listener.onInventoryClick(event);

        verify(event).setCancelled(true);
        verify(event).getCurrentItem();
    }

    @Test
    void closingSellGuiClearsSlotsAndReturnsItemsSynchronouslyWithoutDelay() {
        UUID playerId = UUID.randomUUID();
        SellGUI gui = mock(SellGUI.class);
        ItemStack stack = mock(ItemStack.class);
        Material mat = mock(Material.class);
        when(mat.isItem()).thenReturn(true);
        when(stack.getType()).thenReturn(mat);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.getInventory()).thenReturn(bottom);
        when(bottom.addItem(stack)).thenReturn(new HashMap<>());
        when(gui.getInventory()).thenReturn(top);
        when(gui.getSellSlots()).thenReturn(List.of(10));
        when(top.getItem(10)).thenReturn(stack, (ItemStack) null);

        GUIManager.registerGUI(playerId, gui);
        InventoryCloseEvent closeEvent = mock(InventoryCloseEvent.class);
        when(closeEvent.getPlayer()).thenReturn(player);

        listener.onInventoryClose(closeEvent);
        // 二次关闭不可重复退物
        listener.onInventoryClose(closeEvent);

        verify(top).setItem(10, null);
        verify(bottom, times(1)).addItem(stack);
        verify(player, never()).getScheduler();
    }

    @Test
    void closingGlobalShopSubmitAndTargetedBookGuisClearSlotsSynchronously() {
        UUID p1 = UUID.randomUUID();
        GlobalShopSubmitGUI submitGui = mock(GlobalShopSubmitGUI.class);
        ItemStack stack1 = mock(ItemStack.class);
        Material mat = mock(Material.class);
        when(mat.isItem()).thenReturn(true);
        when(stack1.getType()).thenReturn(mat);
        when(player.getUniqueId()).thenReturn(p1);
        when(player.getInventory()).thenReturn(bottom);
        when(bottom.addItem(stack1)).thenReturn(new HashMap<>());
        when(submitGui.getInventory()).thenReturn(top);
        when(submitGui.getSubmitSlots()).thenReturn(List.of(11));
        when(top.getItem(11)).thenReturn(stack1, (ItemStack) null);

        GUIManager.registerGUI(p1, submitGui);
        InventoryCloseEvent closeEvent = mock(InventoryCloseEvent.class);
        when(closeEvent.getPlayer()).thenReturn(player);
        listener.onInventoryClose(closeEvent);

        verify(top).setItem(11, null);
        verify(bottom, times(1)).addItem(stack1);

        UUID p2 = UUID.randomUUID();
        TargetedBookMachineGUI bookGui = mock(TargetedBookMachineGUI.class);
        ItemStack stack2 = mock(ItemStack.class);
        when(stack2.getType()).thenReturn(mat);
        when(player.getUniqueId()).thenReturn(p2);
        when(bottom.addItem(stack2)).thenReturn(new HashMap<>());
        when(bookGui.getInventory()).thenReturn(top);
        when(top.getItem(TargetedBookMachineGUI.INPUT_SLOT)).thenReturn(stack2, (ItemStack) null);

        GUIManager.registerGUI(p2, bookGui);
        listener.onInventoryClose(closeEvent);

        verify(top).setItem(TargetedBookMachineGUI.INPUT_SLOT, null);
        verify(bottom, times(1)).addItem(stack2);
        verify(player, never()).getScheduler();
    }

    private InventoryClickEvent click(Inventory clicked, int rawSlot, int localSlot, ClickType clickType) {
        InventoryClickEvent event = mock(InventoryClickEvent.class);
        when(event.getWhoClicked()).thenReturn(player);
        when(event.getInventory()).thenReturn(top);
        when(event.getClickedInventory()).thenReturn(clicked);
        when(event.getRawSlot()).thenReturn(rawSlot);
        when(event.getSlot()).thenReturn(localSlot);
        when(event.getClick()).thenReturn(clickType);
        return event;
    }
}
