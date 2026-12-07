package dev.user.shop.economy;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.FoliaSchedulerUtil;
import me.yic.xconomy.api.XConomyAPI;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 经济系统管理器（封装 XConomyAPI）。
 * <p>
 * 所有异步经济操作统一委托给 {@link dev.user.shop.util.PlayerActionExecutor} 按玩家 UUID 串行执行，
 * 回调派发至玩家实体区域线程（离线/retired 时仍调用回调以确保调用方能够执行退款/清理逻辑）。
 */
public class EconomyManager {

    private final FoliaShopPlugin plugin;
    private XConomyAPI xconomyAPI;
    private boolean enabled = false;

    public EconomyManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
    }

    public void init() {
        try {
            xconomyAPI = new XConomyAPI();
            enabled = true;
            plugin.getLogger().info("已连接到 XConomy 经济系统");
        } catch (Exception e) {
            plugin.getLogger().severe("XConomy 加载失败: " + e.getMessage());
            plugin.getServer().getPluginManager().disablePlugin(plugin);
        }
    }

    public void shutdown() {
        // 异步执行器已统一由 FoliaShopPlugin 管理的 PlayerActionExecutor 生命周期托管
    }

    public boolean isEnabled() {
        return enabled;
    }

    public XConomyAPI getAPI() {
        return xconomyAPI;
    }

    // ==================== 同步方法（供 PlayerActionExecutor 工作线程直接调用） ====================

    public double getBalance(UUID playerUuid) {
        if (!enabled || xconomyAPI == null || playerUuid == null) return 0;
        try {
            var data = xconomyAPI.getPlayerData(playerUuid);
            return data != null && data.getBalance() != null ? data.getBalance().doubleValue() : 0;
        } catch (Exception e) {
            plugin.getLogger().warning("获取余额失败: " + e.getMessage());
            return 0;
        }
    }

    public boolean withdraw(UUID playerUuid, String playerName, double amount) {
        if (!enabled || xconomyAPI == null || playerUuid == null) return false;
        if (!Double.isFinite(amount) || amount < 0) return false;
        if (amount == 0) return true;
        try {
            BigDecimal bal = BigDecimal.valueOf(getBalance(playerUuid));
            if (bal.compareTo(BigDecimal.valueOf(amount)) < 0) {
                return false;
            }
            int result = xconomyAPI.changePlayerBalance(
                playerUuid,
                playerName,
                BigDecimal.valueOf(amount),
                false
            );
            return result == 0;
        } catch (Exception e) {
            plugin.getLogger().warning("扣除金钱失败: " + e.getMessage());
            return false;
        }
    }

    public boolean deposit(UUID playerUuid, String playerName, double amount) {
        if (!enabled || xconomyAPI == null || playerUuid == null) return false;
        if (!Double.isFinite(amount) || amount < 0) return false;
        if (amount == 0) return true;
        try {
            int result = xconomyAPI.changePlayerBalance(
                playerUuid,
                playerName,
                BigDecimal.valueOf(amount),
                true
            );
            return result == 0;
        } catch (Exception e) {
            plugin.getLogger().warning("给予金钱失败: " + e.getMessage());
            return false;
        }
    }

    public double getBalance(Player player) {
        return player == null ? 0 : getBalance(player.getUniqueId());
    }

    public boolean withdraw(Player player, double amount) {
        return player != null && withdraw(player.getUniqueId(), player.getName(), amount);
    }

    public boolean deposit(Player player, double amount) {
        return player != null && deposit(player.getUniqueId(), player.getName(), amount);
    }

    public boolean hasEnough(Player player, double amount) {
        if (!enabled || amount <= 0) return true;
        return player != null && getBalance(player.getUniqueId()) >= amount;
    }

    // ==================== 异步方法（按玩家 UUID 串行，回调至玩家区域线程） ====================

    public void getBalanceAsync(Player player, Consumer<Double> callback) {
        getBalanceAsync(player, callback, null);
    }

    public void getBalanceAsync(Player player, Consumer<Double> callback, Consumer<Exception> errorCallback) {
        submitPlayerTask("GET_BALANCE", player, () -> getBalance(player.getUniqueId()), callback, errorCallback);
    }

    public void withdrawAsync(Player player, double amount, Consumer<Boolean> callback) {
        withdrawAsync(player, amount, callback, null);
    }

    public void withdrawAsync(Player player, double amount, Consumer<Boolean> callback, Consumer<Exception> errorCallback) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        submitPlayerTask("WITHDRAW", player, () -> withdraw(uuid, name, amount), callback, errorCallback);
    }

    public void depositAsync(Player player, double amount, Consumer<Boolean> callback) {
        depositAsync(player, amount, callback, null);
    }

    public void depositAsync(Player player, double amount, Consumer<Boolean> callback, Consumer<Exception> errorCallback) {
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        submitPlayerTask("DEPOSIT", player, () -> deposit(uuid, name, amount), callback, errorCallback);
    }

    public void hasEnoughAsync(Player player, double amount, Consumer<Boolean> callback) {
        hasEnoughAsync(player, amount, callback, null);
    }

    public void hasEnoughAsync(Player player, double amount, Consumer<Boolean> callback, Consumer<Exception> errorCallback) {
        UUID uuid = player.getUniqueId();
        submitPlayerTask("HAS_ENOUGH", player, () -> !enabled || amount <= 0 || getBalance(uuid) >= amount, callback, errorCallback);
    }

    private <T> void submitPlayerTask(String name, Player player, java.util.function.Supplier<T> op,
                                      Consumer<T> callback, Consumer<Exception> errorCallback) {
        UUID uuid = player.getUniqueId();
        boolean accepted = plugin.getPlayerActionExecutor().submit(uuid, "economy:" + name, () -> {
            try {
                T result = op.get();
                if (callback != null) {
                    Runnable deliver = () -> {
                        try {
                            callback.accept(result);
                        } catch (Exception e) {
                            plugin.getLogger().warning("经济操作回调执行失败: " + e.getMessage());
                        }
                    };
                    // 在线时切至玩家实体区域线程；已离线/retired 时仍在工作线程触发回调，保证调用方退款/清理逻辑不丢
                    FoliaSchedulerUtil.runOnPlayer(plugin, player, deliver, deliver);
                }
            } catch (Exception e) {
                plugin.getLogger().warning("经济操作失败 [" + name + "]: " + e.getMessage());
                if (errorCallback != null) {
                    Runnable deliverErr = () -> errorCallback.accept(e);
                    FoliaSchedulerUtil.runOnPlayer(plugin, player, deliverErr, deliverErr);
                }
            }
        });
        if (!accepted && errorCallback != null) {
            errorCallback.accept(new IllegalStateException("经济执行器已关闭"));
        }
    }

    /**
     * 格式化货币显示
     */
    public String format(double amount) {
        return plugin.getShopConfig().formatCurrency(amount);
    }
}
