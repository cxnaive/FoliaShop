package dev.user.shop.globalshop;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GlobalShopTransactionsTest {

    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:h2:mem:gs_tx_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE global_shop_listings (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        seller_uuid VARCHAR(36) NOT NULL,
                        seller_name VARCHAR(32) NOT NULL,
                        item_data BLOB NOT NULL,
                        item_key VARCHAR(128) NOT NULL,
                        item_display_name VARCHAR(256),
                        amount INT NOT NULL DEFAULT 1,
                        price DECIMAL(18,2) NOT NULL,
                        status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
                        created_at BIGINT NOT NULL,
                        expire_at BIGINT NOT NULL
                    )""");
            stmt.execute("""
                    CREATE TABLE global_shop_returns (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        owner_uuid VARCHAR(36) NOT NULL,
                        listing_id BIGINT,
                        item_data BLOB,
                        item_key VARCHAR(128),
                        item_display_name VARCHAR(256),
                        amount INT NOT NULL DEFAULT 0,
                        earnings DECIMAL(18,2) NOT NULL DEFAULT 0,
                        reason VARCHAR(16) NOT NULL DEFAULT 'SOLD',
                        created_at BIGINT NOT NULL,
                        claimed BOOLEAN NOT NULL DEFAULT FALSE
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
    void claimAllEarningsIsAtomicIdempotentAndRollbackable() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID other = UUID.randomUUID();

        insertReturn(seller, null, 0, 120.50, "SOLD", false);
        insertReturn(seller, null, 0, 79.50, "SOLD", false);
        insertReturn(seller, new byte[]{1, 2}, 4, 0, "EXPIRED", false); // 物品条目不应被领收益消耗
        insertReturn(other, null, 0, 500.00, "SOLD", false); // 其他玩家不受影响

        GlobalShopReturnManager.EarningsClaimResult first =
                GlobalShopReturnManager.claimAllEarningsInTx(conn, seller);
        assertEquals(2, first.ids().size());
        assertEquals(200.00, first.total(), 1e-6);

        // 二次领取必须返回 0，杜绝双领刷钱
        GlobalShopReturnManager.EarningsClaimResult second =
                GlobalShopReturnManager.claimAllEarningsInTx(conn, seller);
        assertTrue(second.ids().isEmpty());
        assertEquals(0.0, second.total(), 1e-6);

        // 模拟 XConomy 存款失败后的精确原行回滚
        GlobalShopReturnManager.rollbackClaimsByIdsInConn(conn, first.ids());

        // 回滚后应可重新完整领取一次
        GlobalShopReturnManager.EarningsClaimResult retry =
                GlobalShopReturnManager.claimAllEarningsInTx(conn, seller);
        assertEquals(2, retry.ids().size());
        assertEquals(200.00, retry.total(), 1e-6);

        // 其他玩家及该玩家的物品条目仍保持未领取
        GlobalShopReturnManager.EarningsClaimResult otherResult =
                GlobalShopReturnManager.claimAllEarningsInTx(conn, other);
        assertEquals(500.00, otherResult.total(), 1e-6);
        assertEquals(1, countReturns(seller, false));
    }

    @Test
    void claimSingleInTxPreventsDoubleClaim() throws Exception {
        UUID owner = UUID.randomUUID();
        long id = insertReturn(owner, new byte[]{7, 8, 9}, 16, 0, "SHOP_BUY", false);

        GlobalShopReturnManager.ClaimItemData first = GlobalShopReturnManager.claimSingleInTx(conn, owner, id);
        assertNotNull(first);
        assertEquals(16, first.amount());
        assertArrayEquals(new byte[]{7, 8, 9}, first.itemData());

        assertNull(GlobalShopReturnManager.claimSingleInTx(conn, owner, id), "同一条目二次领取必须返回 null");
    }

    @Test
    void expireListingsBatchAtomicallyExpiresAndCreatesReturns() throws Exception {
        UUID seller = UUID.randomUUID();
        long now = 1_000_000L;

        long overdueId = insertListing(seller, "Steve", new byte[]{1, 2}, "minecraft:diamond", "Diamond", 5, 100.0, "ACTIVE", now - 20_000, now - 100);
        long activeId = insertListing(seller, "Steve", new byte[]{3, 4}, "minecraft:emerald", "Emerald", 2, 50.0, "ACTIVE", now - 10_000, now + 60_000);
        long soldId = insertListing(seller, "Steve", new byte[]{5, 6}, "minecraft:gold_ingot", "Gold", 1, 20.0, "SOLD", now - 20_000, now - 500);

        List<GlobalShopManager.ExpiredNotification> expired =
                GlobalShopManager.expireListingsBatchInTx(conn, false, now, 50);

        assertEquals(1, expired.size());
        assertEquals("Diamond", expired.get(0).displayName());
        assertEquals("EXPIRED", getListingStatus(overdueId));
        assertEquals("ACTIVE", getListingStatus(activeId));
        assertEquals("SOLD", getListingStatus(soldId));
        assertEquals(1, countReturns(seller, false));

        // 幂等校验：再次执行不会重复创建退回条目
        List<GlobalShopManager.ExpiredNotification> again =
                GlobalShopManager.expireListingsBatchInTx(conn, false, now, 50);
        assertTrue(again.isEmpty());
        assertEquals(1, countReturns(seller, false));
    }

    @Test
    void cancelListingInTxOnlyCancelsOwnActiveListing() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        long activeId = insertListing(seller, "Steve", new byte[]{1}, "minecraft:iron_ingot", "Iron", 32, 80.0, "ACTIVE", 100, 999999);
        long soldId = insertListing(seller, "Steve", new byte[]{2}, "minecraft:iron_ingot", "Iron", 32, 80.0, "SOLD", 100, 999999);

        assertFalse(GlobalShopManager.cancelListingInTx(conn, stranger, activeId), "他人不可取消别人的上架");
        assertFalse(GlobalShopManager.cancelListingInTx(conn, seller, soldId), "已售出商品不可取消");
        assertTrue(GlobalShopManager.cancelListingInTx(conn, seller, activeId));
        assertFalse(GlobalShopManager.cancelListingInTx(conn, seller, activeId), "不可重复取消");

        assertEquals("CANCELLED", getListingStatus(activeId));
        assertEquals(1, countReturns(seller, false));
    }

    @Test
    void cleanupOnlyDeletesOldClaimedReturnsAndOldTerminalListings() throws Exception {
        UUID seller = UUID.randomUUID();
        long cutoff = 500_000L;

        insertReturnWithTime(seller, null, 0, 10.0, "SOLD", true, cutoff - 1000);   // 应删
        insertReturnWithTime(seller, null, 0, 10.0, "SOLD", false, cutoff - 1000);  // 未领，保留
        insertReturnWithTime(seller, null, 0, 10.0, "SOLD", true, cutoff + 1000);   // 未超期，保留

        insertListing(seller, "Steve", new byte[]{1}, "minecraft:coal", "Coal", 1, 10, "SOLD", cutoff - 1000, cutoff);      // 应删
        insertListing(seller, "Steve", new byte[]{1}, "minecraft:coal", "Coal", 1, 10, "EXPIRED", cutoff - 1000, cutoff);   // 应删
        insertListing(seller, "Steve", new byte[]{1}, "minecraft:coal", "Coal", 1, 10, "CANCELLED", cutoff - 1000, cutoff); // 应删
        insertListing(seller, "Steve", new byte[]{1}, "minecraft:coal", "Coal", 1, 10, "ACTIVE", cutoff - 1000, cutoff + 99999); // 在售，保留
        insertListing(seller, "Steve", new byte[]{1}, "minecraft:coal", "Coal", 1, 10, "SOLD", cutoff + 1000, cutoff + 99999);   // 未超期，保留

        int deletedReturns = GlobalShopManager.deleteOldReturnsBatched(conn, false, cutoff, 500, 10);
        int deletedListings = GlobalShopManager.deleteOldTerminalListingsBatched(conn, false, cutoff, 500, 10);

        assertEquals(1, deletedReturns);
        assertEquals(3, deletedListings);
        assertEquals(2, countAllRows("global_shop_returns"));
        assertEquals(2, countAllRows("global_shop_listings"));
    }

    private long insertReturn(UUID owner, byte[] data, int amount, double earnings, String reason, boolean claimed) throws Exception {
        return insertReturnWithTime(owner, data, amount, earnings, reason, claimed, System.currentTimeMillis());
    }

    private long insertReturnWithTime(UUID owner, byte[] data, int amount, double earnings, String reason, boolean claimed, long createdAt) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO global_shop_returns (owner_uuid, item_data, amount, earnings, reason, created_at, claimed) VALUES (?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, owner.toString());
            ps.setBytes(2, data);
            ps.setInt(3, amount);
            ps.setDouble(4, earnings);
            ps.setString(5, reason);
            ps.setLong(6, createdAt);
            ps.setBoolean(7, claimed);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private long insertListing(UUID seller, String sellerName, byte[] data, String key, String name,
                               int amount, double price, String status, long createdAt, long expireAt) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO global_shop_listings (seller_uuid, seller_name, item_data, item_key, item_display_name, amount, price, status, created_at, expire_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, seller.toString());
            ps.setString(2, sellerName);
            ps.setBytes(3, data);
            ps.setString(4, key);
            ps.setString(5, name);
            ps.setInt(6, amount);
            ps.setDouble(7, price);
            ps.setString(8, status);
            ps.setLong(9, createdAt);
            ps.setLong(10, expireAt);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private String getListingStatus(long id) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT status FROM global_shop_listings WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private int countReturns(UUID owner, boolean claimed) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM global_shop_returns WHERE owner_uuid = ? AND claimed = ?")) {
            ps.setString(1, owner.toString());
            ps.setBoolean(2, claimed);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    private int countAllRows(String table) throws Exception {
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
