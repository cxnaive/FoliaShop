package dev.user.shop.globalshop;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GlobalShopSessionManagerTest {

    @Test
    void startingNewSessionReturnsOverriddenOldSessionItem() {
        List<GlobalShopSession> overridden = new ArrayList<>();
        List<GlobalShopSession> shutDown = new ArrayList<>();
        GlobalShopSessionManager manager = new GlobalShopSessionManager(
                s -> {},
                overridden::add,
                shutDown::add
        );

        UUID player = UUID.randomUUID();
        manager.startSession(player, new byte[]{1, 2, 3}, "minecraft:diamond", "Diamond", 16);
        manager.startSession(player, new byte[]{4, 5, 6}, "minecraft:emerald", "Emerald", 8);

        assertEquals(1, overridden.size(), "覆盖旧会话时必须退还旧会话物品，绝不能重复 markConsumed 吞物");
        assertEquals("minecraft:diamond", overridden.get(0).getItemKey());
        assertEquals(16, overridden.get(0).getAmount());
        assertTrue(overridden.get(0).isConsumed());

        GlobalShopSession current = manager.getSession(player);
        assertNotNull(current);
        assertEquals("minecraft:emerald", current.getItemKey());

        manager.shutdown();
        assertEquals(1, shutDown.size(), "shutdown 必须将剩余未消费会话落入待领取邮箱");
        assertEquals("minecraft:emerald", shutDown.get(0).getItemKey());
    }

    @Test
    void shutdownNeverDoubleReturnsAlreadyConsumedSession() {
        List<GlobalShopSession> shutDown = new ArrayList<>();
        GlobalShopSessionManager manager = new GlobalShopSessionManager(s -> {}, s -> {}, shutDown::add);

        UUID player = UUID.randomUUID();
        manager.startSession(player, new byte[]{9}, "minecraft:gold_ingot", "Gold", 32);
        GlobalShopSession session = manager.getSession(player);
        assertNotNull(session);
        assertTrue(session.markConsumed());

        manager.shutdown();
        assertTrue(shutDown.isEmpty(), "已被消费的会话绝不可在 shutdown 时重复退物");
    }
}
