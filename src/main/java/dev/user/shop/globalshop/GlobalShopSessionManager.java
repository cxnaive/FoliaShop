package dev.user.shop.globalshop;

import dev.user.shop.FoliaShopPlugin;
import dev.user.shop.util.PlayerDeliveryUtil;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bukkit.entity.Player;

/**
 * 全球商店上架会话管理器。
 * 管理玩家聊天价格输入的会话，30s 超时、覆盖旧会话、玩家退出或插件关闭时均确保物品安全退回（绝不吞物）。
 */
public class GlobalShopSessionManager {

    private static final long TIMEOUT_MILLIS = 30_000L;

    private final FoliaShopPlugin plugin;
    private final Map<UUID, GlobalShopSession> sessions = new ConcurrentHashMap<>();
    private final Consumer<GlobalShopSession> timeoutReturnHandler;
    private final Consumer<GlobalShopSession> overrideReturnHandler;
    private final Consumer<GlobalShopSession> shutdownReturnHandler;
    private ScheduledTask timeoutTask;

    public GlobalShopSessionManager(FoliaShopPlugin plugin) {
        this.plugin = plugin;
        this.timeoutReturnHandler = session -> returnSessionItem(session, "§c上架操作超时，物品已退回到你的背包");
        this.overrideReturnHandler = session -> returnSessionItem(session, "§e已开启新上架，旧物品已退回到你的背包");
        this.shutdownReturnHandler = session -> PlayerDeliveryUtil.storeInMailbox(
                plugin, session.getPlayerUuid(), session.getItemData(),
                session.getItemKey(), session.getItemDisplayName(),
                session.getAmount(), PlayerDeliveryUtil.REASON_RETURN, null
        );
        startTimeoutChecker();
    }

    /**
     * 供单元测试使用的包级构造器（不依赖 Bukkit 调度器）。
     */
    GlobalShopSessionManager(Consumer<GlobalShopSession> timeoutReturnHandler,
                             Consumer<GlobalShopSession> overrideReturnHandler,
                             Consumer<GlobalShopSession> shutdownReturnHandler) {
        this.plugin = null;
        this.timeoutReturnHandler = timeoutReturnHandler;
        this.overrideReturnHandler = overrideReturnHandler;
        this.shutdownReturnHandler = shutdownReturnHandler;
    }

    private void startTimeoutChecker() {
        timeoutTask = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            if (sessions.isEmpty()) return;

            long now = System.currentTimeMillis();
            sessions.entrySet().removeIf(entry -> {
                if (now - entry.getValue().getCreateTime() > TIMEOUT_MILLIS) {
                    handleTimeout(entry.getValue());
                    return true;
                }
                return false;
            });
        }, 20L, 20L);
    }

    private void handleTimeout(GlobalShopSession session) {
        if (!session.markConsumed()) return;
        timeoutReturnHandler.accept(session);
    }

    private void returnSessionItem(GlobalShopSession session, String onlineMessage) {
        if (plugin == null) return;
        if (!plugin.isEnabled()) {
            // 插件禁用阶段不再依赖实体调度器，直接持久化至待领取邮箱
            shutdownReturnHandler.accept(session);
            return;
        }
        PlayerDeliveryUtil.deliverBytesOrStore(
                plugin,
                session.getPlayerUuid(),
                session.getItemData(),
                session.getItemKey(),
                session.getItemDisplayName(),
                session.getAmount(),
                PlayerDeliveryUtil.REASON_RETURN,
                null,
                () -> {
                    Player p = org.bukkit.Bukkit.getPlayer(session.getPlayerUuid());
                    if (p != null && p.isOnline() && onlineMessage != null) {
                        p.sendMessage(onlineMessage);
                    }
                }
        );
    }

    public void startSession(Player player, byte[] itemData, String itemKey,
                             String itemDisplayName, int amount) {
        startSession(player.getUniqueId(), itemData, itemKey, itemDisplayName, amount);
    }

    public void startSession(UUID playerUuid, byte[] itemData, String itemKey,
                             String itemDisplayName, int amount) {
        GlobalShopSession newSession = new GlobalShopSession(
                playerUuid, itemData, itemKey, itemDisplayName, amount);
        GlobalShopSession oldSession = sessions.put(playerUuid, newSession);
        // 修复：此前先调用 oldSession.markConsumed() 又调用内部再次 markConsumed() 的 handleTimeout，导致旧物品 100% 被吞
        if (oldSession != null && oldSession.markConsumed()) {
            overrideReturnHandler.accept(oldSession);
        }
    }

    public GlobalShopSession getSession(UUID playerUuid) {
        GlobalShopSession session = sessions.get(playerUuid);
        if (session == null) return null;
        if (System.currentTimeMillis() - session.getCreateTime() > TIMEOUT_MILLIS) {
            sessions.remove(playerUuid, session);
            handleTimeout(session);
            return null;
        }
        return session;
    }

    public void removeSession(UUID playerUuid) {
        sessions.remove(playerUuid);
    }

    public boolean hasSession(UUID playerUuid) {
        return getSession(playerUuid) != null;
    }

    public void shutdown() {
        if (timeoutTask != null) {
            timeoutTask.cancel();
        }
        // 关闭/重载期间直接持久化所有未消费会话到待领取邮箱，避免实体调度器失效导致丢物
        for (Map.Entry<UUID, GlobalShopSession> entry : sessions.entrySet()) {
            GlobalShopSession session = entry.getValue();
            if (session.markConsumed()) {
                shutdownReturnHandler.accept(session);
            }
        }
        sessions.clear();
    }
}
