package dev.user.shop.listener;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * 待领取物品/收益登录提醒监听器。
 * 无论全球商店是否启用，只要玩家在待领取邮箱中有未领取条目（含商店离线/满包兜底发货），均在登录后发送提醒。
 */
public class GlobalShopJoinListener implements Listener {

    private final FoliaShopPlugin plugin;

    public GlobalShopJoinListener(FoliaShopPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!player.hasPermission("foliashop.use") && !player.hasPermission("foliashop.globalshop.use")) return;

        // 延迟 2 秒发送提醒（避免被登录消息刷屏）
        player.getScheduler().execute(plugin, () -> {
            if (!player.isOnline()) return;

            plugin.getGlobalShopManager().getReturnManager().getUnclaimedCount(player.getUniqueId(), count -> {
                if (count == null || count <= 0) return;
                FoliaSchedulerUtil.runOnPlayer(plugin, player, () -> {
                    String cmd = plugin.getShopConfig().isGlobalShopEnabled()
                            ? "/foliashop globalshop returns"
                            : "/foliashop returns";
                    player.sendMessage("§e你有 §6" + count + " §e件未领取的物品/收益，使用 §6" + cmd + " §e查看");
                });
            });
        }, null, 40L);
    }
}
