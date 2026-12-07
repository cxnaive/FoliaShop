package dev.user.shop.util;

import dev.user.shop.FoliaShopPlugin;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Folia 线程域调度工具。
 * 强制区分：
 * - 玩家实体区域线程（背包、GUI、玩家交互）：使用 {@link Player#getScheduler()}
 * - 全局区域线程（控制台命令、纯全局任务）：使用 {@code GlobalRegionScheduler}
 */
public final class FoliaSchedulerUtil {

    private FoliaSchedulerUtil() {}

    /**
     * 在玩家所属实体区域线程执行任务；若玩家已离线或调度前已 retired，则执行 retiredFallback（可为 null）。
     */
    public static void runOnPlayer(FoliaShopPlugin plugin, Player player, Runnable action, Runnable retiredFallback) {
        if (player == null || !player.isOnline()) {
            if (retiredFallback != null) {
                retiredFallback.run();
            }
            return;
        }
        boolean scheduled = player.getScheduler().execute(plugin, () -> {
            if (!player.isOnline()) {
                if (retiredFallback != null) {
                    retiredFallback.run();
                }
                return;
            }
            action.run();
        }, retiredFallback, 1L);

        if (!scheduled && retiredFallback != null) {
            retiredFallback.run();
        }
    }

    /**
     * 在玩家所属实体区域线程执行任务（离线/retired 时静默跳过）。
     */
    public static void runOnPlayer(FoliaShopPlugin plugin, Player player, Runnable action) {
        runOnPlayer(plugin, player, action, null);
    }

    /**
     * 按 UUID 查找在线玩家并在其所属实体区域线程执行；玩家不在线或 retired 时执行 retiredFallback。
     */
    public static void runOnPlayer(FoliaShopPlugin plugin, UUID playerUuid, java.util.function.Consumer<Player> action, Runnable retiredFallback) {
        Player player = Bukkit.getPlayer(playerUuid);
        if (player == null || !player.isOnline()) {
            if (retiredFallback != null) {
                retiredFallback.run();
            }
            return;
        }
        runOnPlayer(plugin, player, () -> action.accept(player), retiredFallback);
    }

    /**
     * 仅用于全局操作（如控制台执行命令、纯全局状态更新）。
     */
    public static void runOnGlobal(FoliaShopPlugin plugin, Runnable action) {
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, action);
    }
}
