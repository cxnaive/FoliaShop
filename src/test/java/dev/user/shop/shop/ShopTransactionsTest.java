package dev.user.shop.shop;

import me.yic.xconomy.api.XConomyAPI;
import org.black_ixx.playerpoints.PlayerPointsAPI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShopTransactionsTest {

    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:h2:mem:shop_tx_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE shop_items (
                        id VARCHAR(64) PRIMARY KEY,
                        item_key VARCHAR(128) NOT NULL,
                        buy_price DECIMAL(18,2) DEFAULT 0,
                        sell_price DECIMAL(18,2) DEFAULT 0,
                        buy_points INT DEFAULT 0,
                        stock INT DEFAULT -1,
                        category VARCHAR(32) DEFAULT 'misc',
                        slot INT DEFAULT 0,
                        enabled BOOLEAN DEFAULT TRUE,
                        daily_limit INT DEFAULT 0,
                        player_limit INT DEFAULT 0,
                        components TEXT,
                        commands TEXT,
                        conditions TEXT,
                        give_item BOOLEAN DEFAULT TRUE
                    )""");
            stmt.execute("""
                    CREATE TABLE daily_limits (
                        player_uuid VARCHAR(36) NOT NULL,
                        item_id VARCHAR(64) NOT NULL,
                        buy_count INT DEFAULT 0,
                        last_date VARCHAR(10) NOT NULL,
                        PRIMARY KEY (player_uuid, item_id)
                    )""");
            stmt.execute("""
                    CREATE TABLE player_item_limits (
                        player_uuid VARCHAR(36) NOT NULL,
                        item_id VARCHAR(64) NOT NULL,
                        buy_count INT DEFAULT 0,
                        PRIMARY KEY (player_uuid, item_id)
                    )""");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    @Test
    void syncConfigItemNeverOverwritesExistingLiveStock() throws Exception {
        ShopItem initial = new ShopItem("diamond", "minecraft:diamond", 100.0, 50.0, 50, "minerals", 10);
        ShopManager.syncConfigItemSql(conn, false, initial, null, null, null);
        assertEquals(50, readStock("diamond"));

        // 模拟其他子服卖出了 20 件（DB 实时库存降至 30）
        PurchaseManager.StockDeduction deduction = PurchaseManager.atomicReduceStock(conn, "diamond", 20);
        assertTrue(deduction.success());
        assertEquals(30, deduction.observedStock());
        assertEquals(30, readStock("diamond"));

        // 另一子服 reload 同步配置（配置文件价格改为 120，内存旧库存仍为 50）
        ShopItem reloaded = new ShopItem("diamond", "minecraft:diamond", 120.0, 60.0, 50, "minerals", 10);
        ShopManager.syncConfigItemSql(conn, false, reloaded, null, null, null);

        assertEquals(30, readStock("diamond"), "reload 同步配置绝不能覆盖 DB 中已扣减的实时库存");
        assertEquals(120.0, readBuyPrice("diamond"), 1e-6);
    }

    @Test
    void atomicAddStockNeverMutatesUnlimitedStock() throws Exception {
        ShopItem unlimited = new ShopItem("stone", "minecraft:stone", 10.0, 5.0, -1, "building", 10);
        ShopItem limited = new ShopItem("gold", "minecraft:gold_ingot", 50.0, 25.0, 10, "minerals", 11);
        ShopManager.syncConfigItemSql(conn, false, unlimited, null, null, null);
        ShopManager.syncConfigItemSql(conn, false, limited, null, null, null);

        assertFalse(ShopManager.atomicAddStockSql(conn, "stone", 64), "无限库存(-1)出售回流不得修改为有限库存");
        assertEquals(-1, readStock("stone"));

        assertTrue(ShopManager.atomicAddStockSql(conn, "gold", 5));
        assertEquals(15, readStock("gold"));
    }

    @Test
    void adjustItemStockInTxAppliesRelativeDeltaAndClampsAtZero() throws Exception {
        ShopItem limited = new ShopItem("iron", "minecraft:iron_ingot", 20.0, 10.0, 15, "minerals", 12);
        ShopManager.syncConfigItemSql(conn, false, limited, null, null, null);

        assertEquals(25, ShopManager.adjustItemStockInTx(conn, "iron", 10));
        assertEquals(0, ShopManager.adjustItemStockInTx(conn, "iron", -100));
        assertEquals(0, readStock("iron"));
    }

    @Test
    void purchaseManagerDailyAndPlayerLimitsWorkOnH2() throws Exception {
        UUID player = UUID.randomUUID();
        conn.setAutoCommit(false);

        // 每日限购 10
        assertEquals(-1, PurchaseManager.tryIncrementDailyLimit(conn, false, player, "item_a", 6, 10, "2026-12-07"));
        assertEquals(4, PurchaseManager.tryIncrementDailyLimit(conn, false, player, "item_a", 5, 10, "2026-12-07"));
        assertEquals(-1, PurchaseManager.tryIncrementDailyLimit(conn, false, player, "item_a", 4, 10, "2026-12-07"));
        // 跨天重置
        assertEquals(-1, PurchaseManager.tryIncrementDailyLimit(conn, false, player, "item_a", 10, 10, "2026-12-08"));

        // 终身限购 3（此前 H2 会因 SQLite ON CONFLICT 语法报错）
        assertEquals(-1, PurchaseManager.tryIncrementPlayerLimit(conn, false, player, "vip_item", 2, 3));
        assertEquals(1, PurchaseManager.tryIncrementPlayerLimit(conn, false, player, "vip_item", 2, 3));
        assertEquals(-1, PurchaseManager.tryIncrementPlayerLimit(conn, false, player, "vip_item", 1, 3));
        assertEquals(0, PurchaseManager.tryIncrementPlayerLimit(conn, false, player, "vip_item", 1, 3));

        conn.commit();
        conn.setAutoCommit(true);
    }

    @Test
    void externalChargeAndRefundHelpersUseCorrectSigns() {
        XConomyAPI xconomy = mock(XConomyAPI.class);
        PlayerPointsAPI points = mock(PlayerPointsAPI.class);
        UUID player = UUID.randomUUID();

        when(xconomy.changePlayerBalance(player, "Alex", BigDecimal.valueOf(50.0), false)).thenReturn(0);
        when(xconomy.changePlayerBalance(player, "Alex", BigDecimal.valueOf(50.0), true)).thenReturn(0);
        when(points.take(player, 20)).thenReturn(true);
        when(points.give(player, 20)).thenReturn(true);

        assertTrue(PurchaseManager.chargeMoney(xconomy, player, "Alex", 50.0));
        assertTrue(PurchaseManager.refundMoney(xconomy, player, "Alex", 50.0));
        assertTrue(PurchaseManager.chargePoints(points, player, 20));
        assertTrue(PurchaseManager.refundPoints(points, player, 20));

        assertFalse(PurchaseManager.chargeMoney(xconomy, player, "Alex", -5.0));
        assertFalse(PurchaseManager.refundPoints(points, player, 0));

        verify(xconomy).changePlayerBalance(player, "Alex", BigDecimal.valueOf(50.0), false);
        verify(xconomy).changePlayerBalance(player, "Alex", BigDecimal.valueOf(50.0), true);
        verify(points).take(player, 20);
        verify(points).give(player, 20);
    }

    private int readStock(String id) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT stock FROM shop_items WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    private double readBuyPrice(String id) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT buy_price FROM shop_items WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getDouble(1);
            }
        }
    }
}
