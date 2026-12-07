package dev.user.shop.command;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.config.ShopConfig;
import dev.user.shop.listener.BlockInteractListener;
import dev.user.shop.listener.ChunkListener;
import dev.user.shop.shop.ShopManager;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModuleIsolationCommandTest {

    private FoliaShopPlugin plugin;
    private ShopConfig shopConfig;
    private Command bukkitCmd;

    @BeforeEach
    void setUp() {
        plugin = mock(FoliaShopPlugin.class);
        shopConfig = mock(ShopConfig.class);
        bukkitCmd = mock(Command.class);
        when(plugin.getShopConfig()).thenReturn(shopConfig);
        when(shopConfig.getComponent("feature-disabled")).thenReturn(Component.text("功能未启用"));
        when(shopConfig.getComponent("no-permission")).thenReturn(Component.text("无权限"));
    }

    @Test
    void foliaShopTabCompleteHidesDisabledModulesInPureGlobalShopMode() {
        when(shopConfig.isShopEnabled()).thenReturn(false);
        when(shopConfig.isAllowSell()).thenReturn(false);
        when(shopConfig.isSellSystemEnabled()).thenReturn(false);
        when(shopConfig.isGachaEnabled()).thenReturn(false);
        when(shopConfig.isGlobalShopEnabled()).thenReturn(true);

        Player admin = mock(Player.class);
        when(admin.hasPermission(anyString())).thenReturn(true);

        FoliaShopCommand cmd = new FoliaShopCommand(plugin);
        List<String> tab = cmd.onTabComplete(admin, bukkitCmd, "fshop", new String[]{""});

        assertTrue(tab.contains("help"));
        assertTrue(tab.contains("returns"));
        assertTrue(tab.contains("globalshop"));
        assertTrue(tab.contains("reload"));
        assertTrue(tab.contains("clean"));

        assertFalse(tab.contains("shop"));
        assertFalse(tab.contains("sell"));
        assertFalse(tab.contains("gacha"));
        assertFalse(tab.contains("collect"));
        assertFalse(tab.contains("pick"));
        assertFalse(tab.contains("admin"));
        assertFalse(tab.contains("reset"));
        assertFalse(tab.contains("exportshop"));
        assertFalse(tab.contains("bindblock"));
        assertFalse(tab.contains("unbindblock"));
        assertFalse(tab.contains("listblocks"));
        assertFalse(tab.contains("stats"));
    }

    @Test
    void foliaShopCommandBlocksDisabledShopResetWithoutTouchingShopManager() {
        when(shopConfig.isShopEnabled()).thenReturn(false);
        ShopManager shopManager = mock(ShopManager.class);
        when(plugin.getShopManager()).thenReturn(shopManager);

        Player admin = mock(Player.class);
        when(admin.hasPermission("foliashop.admin")).thenReturn(true);

        FoliaShopCommand cmd = new FoliaShopCommand(plugin);
        cmd.onCommand(admin, bukkitCmd, "fshop", new String[]{"reset"});
        cmd.onCommand(admin, bukkitCmd, "fshop", new String[]{"admin"});

        verify(shopManager, never()).reloadFromConfig();
        verify(admin, org.mockito.Mockito.times(2)).sendMessage(Component.text("功能未启用"));
    }

    @Test
    void globalShopCommandTabCompleteRespectsEnabledFlagAndSellPermission() {
        GlobalShopCommand cmd = new GlobalShopCommand(plugin);
        Player player = mock(Player.class);

        when(shopConfig.isGlobalShopEnabled()).thenReturn(false);
        when(player.hasPermission(anyString())).thenReturn(true);
        assertEquals(List.of(), cmd.onTabComplete(player, bukkitCmd, "gs", new String[]{""}));

        when(shopConfig.isGlobalShopEnabled()).thenReturn(true);
        when(player.hasPermission("foliashop.globalshop.use")).thenReturn(true);
        when(player.hasPermission("foliashop.globalshop.sell")).thenReturn(false);
        assertEquals(List.of("manage", "returns"), cmd.onTabComplete(player, bukkitCmd, "gs", new String[]{""}));

        when(player.hasPermission("foliashop.globalshop.sell")).thenReturn(true);
        assertEquals(List.of("sell", "manage", "returns"), cmd.onTabComplete(player, bukkitCmd, "gs", new String[]{""}));
    }

    @Test
    void globalShopCommandRejectsDisabledOrMissingSellPerm() {
        GlobalShopCommand cmd = new GlobalShopCommand(plugin);
        Player player = mock(Player.class);

        when(shopConfig.isGlobalShopEnabled()).thenReturn(false);
        cmd.onCommand(player, bukkitCmd, "gs", new String[]{});
        verify(player).sendMessage(Component.text("功能未启用"));

        when(shopConfig.isGlobalShopEnabled()).thenReturn(true);
        when(player.hasPermission("foliashop.globalshop.use")).thenReturn(true);
        when(player.hasPermission("foliashop.globalshop.sell")).thenReturn(false);
        cmd.onCommand(player, bukkitCmd, "gs", new String[]{"sell"});
        verify(player).sendMessage(Component.text("无权限"));
    }

    @Test
    void shopAndGachaTabCompleteReturnEmptyWhenDisabled() {
        when(shopConfig.isShopEnabled()).thenReturn(false);
        when(shopConfig.isGachaEnabled()).thenReturn(false);
        Player player = mock(Player.class);
        when(player.hasPermission(anyString())).thenReturn(true);

        assertEquals(List.of(), new ShopCommand(plugin).onTabComplete(player, bukkitCmd, "shop", new String[]{""}));
        assertEquals(List.of(), new GachaCommand(plugin).onTabComplete(player, bukkitCmd, "gacha", new String[]{""}));
    }

    @Test
    void chunkAndBlockListenersShortCircuitWhenGachaDisabled() {
        when(shopConfig.isGachaEnabled()).thenReturn(false);
        when(shopConfig.isDisplayEntityEnabled()).thenReturn(false);
        Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);

        ChunkLoadEvent chunkEvent = mock(ChunkLoadEvent.class);
        new ChunkListener(plugin).onChunkLoad(chunkEvent);
        verify(server, never()).getRegionScheduler();
        verify(chunkEvent, never()).getChunk();

        PlayerInteractEvent interactEvent = mock(PlayerInteractEvent.class);
        when(interactEvent.getAction()).thenReturn(Action.RIGHT_CLICK_BLOCK);
        new BlockInteractListener(plugin).onPlayerInteract(interactEvent);
        verify(plugin, never()).getGachaBlockManager();
    }
}
