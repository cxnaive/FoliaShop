package dev.user.shop.command;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.gui.GlobalShopBrowseGUI;
import dev.user.shop.gui.GlobalShopManageGUI;
import dev.user.shop.gui.GlobalShopReturnsGUI;
import dev.user.shop.gui.GlobalShopSubmitGUI;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;

public class GlobalShopCommand implements CommandExecutor, TabCompleter {

    private final FoliaShopPlugin plugin;

    public GlobalShopCommand(FoliaShopPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.getShopConfig().getComponent("player-only"));
            return true;
        }
        String subArg = args.length >= 1 ? args[0] : null;
        openFor(plugin, player, subArg);
        return true;
    }

    /**
     * 供 /globalshop (/gs) 与 /foliashop globalshop 共用的入口分发。
     */
    public static void openFor(FoliaShopPlugin plugin, Player player, String subArg) {
        if (!plugin.getShopConfig().isGlobalShopEnabled()) {
            player.sendMessage(plugin.getShopConfig().getComponent("feature-disabled"));
            return;
        }
        if (!player.hasPermission("foliashop.globalshop.use")) {
            player.sendMessage(plugin.getShopConfig().getComponent("no-permission"));
            return;
        }
        if (subArg == null || subArg.isEmpty()) {
            new GlobalShopBrowseGUI(plugin, player).open();
            return;
        }
        switch (subArg.toLowerCase()) {
            case "sell", "submit" -> {
                if (!player.hasPermission("foliashop.globalshop.sell")) {
                    player.sendMessage(plugin.getShopConfig().getComponent("no-permission"));
                    return;
                }
                new GlobalShopSubmitGUI(plugin, player).open();
            }
            case "manage", "mylistings" -> new GlobalShopManageGUI(plugin, player).open();
            case "returns", "claim" -> new GlobalShopReturnsGUI(plugin, player).open();
            default -> new GlobalShopBrowseGUI(plugin, player).open();
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!plugin.getShopConfig().isGlobalShopEnabled() || !sender.hasPermission("foliashop.globalshop.use")) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            return subCommandsFor(sender).stream()
                    .filter(s -> s.startsWith(prefix))
                    .toList();
        }
        return List.of();
    }

    static List<String> subCommandsFor(CommandSender sender) {
        if (sender.hasPermission("foliashop.globalshop.sell")) {
            return List.of("sell", "manage", "returns");
        }
        return List.of("manage", "returns");
    }
}
