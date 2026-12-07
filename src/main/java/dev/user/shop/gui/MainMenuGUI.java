package dev.user.shop.gui;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import dev.user.shop.util.ItemUtil;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

public class MainMenuGUI extends AbstractGUI {

    public MainMenuGUI(FoliaShopPlugin plugin, Player player) {
        super(plugin, player, plugin.getShopConfig().getGUITitle("main-menu"), 27);
    }

    @Override
    protected void initialize() {
        fillBorder();

        boolean shopEnabled = plugin.getShopConfig().isShopEnabled();
        boolean gachaEnabled = plugin.getShopConfig().isGachaEnabled();
        boolean globalShopEnabled = plugin.getShopConfig().isGlobalShopEnabled();
        boolean exchangeEnabled = plugin.getShopConfig().isExchangeEnabled() && plugin.getPlayerPointsManager().isEnabled();

        if (!shopEnabled && !gachaEnabled) {
            initializeGlobalShopFocusedMenu(globalShopEnabled, exchangeEnabled);
            return;
        }

        // 商店按钮（需要功能启用且有权限）
        if (shopEnabled && player.hasPermission("foliashop.shop.use")) {
            ItemStack shopBtn = createDecorItem("shop", Material.EMERALD);
            ItemUtil.setDisplayName(shopBtn, "§a§l系统商店");
            ItemUtil.setLore(shopBtn, java.util.Arrays.asList(
                "§7点击打开系统商店",
                "",
                "§e购买和出售各种物品"
            ));
            setItem(11, shopBtn, p -> {
                p.closeInventory();
                new ShopCategoryGUI(plugin, p).open();
            });
        }

        // 扭蛋按钮（需要功能启用且有权限）
        if (gachaEnabled && player.hasPermission("foliashop.gacha.use")) {
            ItemStack gachaBtn = createDecorItem("gacha", Material.NETHER_STAR);
            ItemUtil.setDisplayName(gachaBtn, "§6§l扭蛋中心");
            ItemUtil.setLore(gachaBtn, java.util.Arrays.asList(
                "§7点击打开扭蛋中心",
                "",
                "§e试试你的手气！"
            ));
            setItem(15, gachaBtn, p -> {
                p.closeInventory();
                new GachaMainGUI(plugin, p).open();
            });
        }

        // 交易记录按钮（仅系统商店启用时显示，查询系统商店历史记录）
        if (shopEnabled) {
            ItemStack historyBtn = createDecorItem("history", Material.BOOK);
            ItemUtil.setDisplayName(historyBtn, "§b§l交易记录");
            ItemUtil.setLore(historyBtn, java.util.Arrays.asList(
                "§7查看最近的交易记录",
                "",
                "§e点击查询"
            ));
            setItem(13, historyBtn, p -> {
                p.closeInventory();
                new TransactionHistoryGUI(plugin, p, this).open();
            });
        }

        // 点券兑换按钮（仅当兑换功能启用且 PlayerPoints 可用时显示）
        if (exchangeEnabled) {
            addExchangeButton(21);
        }

        // 全球商店按钮（仅当功能启用且有权限时显示）
        if (globalShopEnabled && player.hasPermission("foliashop.globalshop.use")) {
            addGlobalShopButton(20);
        }

        // 关闭按钮
        addCloseButton(22);
    }

    /**
     * 纯全球商店模式（普通商店与扭蛋均关闭）的主菜单居中布局。
     */
    private void initializeGlobalShopFocusedMenu(boolean globalShopEnabled, boolean exchangeEnabled) {
        if (globalShopEnabled && player.hasPermission("foliashop.globalshop.use")) {
            addGlobalShopButton(11);

            ItemStack manageBtn = createDecorItem("manage", Material.CHEST);
            ItemUtil.setDisplayName(manageBtn, "§e§l我的上架");
            ItemUtil.setLore(manageBtn, java.util.Arrays.asList(
                "§7管理或上架你的全球商店物品",
                "",
                "§e点击查看"
            ));
            setItem(13, manageBtn, p -> {
                p.closeInventory();
                new GlobalShopManageGUI(plugin, p).open();
            });

            ItemStack returnsBtn = createDecorItem("returns", Material.HOPPER);
            ItemUtil.setDisplayName(returnsBtn, "§6§l待领取");
            ItemUtil.setLore(returnsBtn, java.util.Arrays.asList(
                "§7领取未收取的物品与出售收益",
                "",
                "§e点击查看"
            ));
            setItem(15, returnsBtn, p -> {
                p.closeInventory();
                new GlobalShopReturnsGUI(plugin, p).open();
            });
        } else if (!exchangeEnabled) {
            ItemStack emptyBtn = createDecorItem("empty", Material.BARRIER);
            ItemUtil.setDisplayName(emptyBtn, "§c当前无可用功能");
            setItem(13, emptyBtn);
        }

        if (exchangeEnabled) {
            addExchangeButton(21);
        }

        addCloseButton(22);
    }

    private void addGlobalShopButton(int slot) {
        ItemStack globalShopBtn = createDecorItem("globalshop", Material.ENDER_CHEST);
        ItemUtil.setDisplayName(globalShopBtn, "§d§l全球商店");
        ItemUtil.setLore(globalShopBtn, java.util.Arrays.asList(
            "§7玩家间自由交易市场",
            "",
            "§e浏览/上架/购买物品"
        ));
        setItem(slot, globalShopBtn, p -> {
            p.closeInventory();
            new GlobalShopBrowseGUI(plugin, p).open();
        });
    }

    private void addExchangeButton(int slot) {
        ItemStack exchangeBtn = createDecorItem("exchange", Material.SUNFLOWER);
        ItemUtil.setDisplayName(exchangeBtn, "§e§l点券兑换");
        List<String> lore = new ArrayList<>();
        lore.add("§7将点券兑换为" + plugin.getShopConfig().getCurrencyName());
        lore.add("§7汇率: §e1 §7点券 = §a" + String.format("%.0f", plugin.getShopConfig().getExchangeRate()) + " " + plugin.getShopConfig().getCurrencyName());

        // 异步加载点券余额
        final ItemStack btn = exchangeBtn;
        plugin.getPlayerPointsManager().getPointsAsync(player, points ->
            FoliaSchedulerUtil.runOnPlayer(plugin, player, () -> {
                if (player.getOpenInventory().getTopInventory() != inventory) return;
                lore.add("§7你的点券: §e" + points);
                lore.add("");
                lore.add("§a点击进行兑换");
                ItemUtil.setLore(btn, new ArrayList<>(lore));
                inventory.setItem(slot, btn);
            })
        );
        ItemUtil.setLore(exchangeBtn, lore);
        setItem(slot, exchangeBtn, p -> {
            p.closeInventory();
            plugin.getExchangeSessionManager().startSession(p);
            p.sendMessage("§e━━━━━━━━━━━━━━━━━━━━━━━━━━");
            p.sendMessage("§6§l点券兑换");
            p.sendMessage("§7请输入要兑换的§e点券数量§7（输入'取消'取消）");
            p.sendMessage("§7当前汇率: §e1 §7点券 = §a" + String.format("%.0f", plugin.getShopConfig().getExchangeRate()) + " " + plugin.getShopConfig().getCurrencyName());
            p.sendMessage("§e━━━━━━━━━━━━━━━━━━━━━━━━━━");
        });
    }
}
