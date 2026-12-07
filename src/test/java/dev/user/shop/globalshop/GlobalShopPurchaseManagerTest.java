package dev.user.shop.globalshop;

import me.yic.xconomy.api.XConomyAPI;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GlobalShopPurchaseManagerTest {

    private final XConomyAPI api = mock(XConomyAPI.class);
    private final UUID buyer = UUID.randomUUID();

    @Test
    void purchaseSubtractsPositivePrice() {
        BigDecimal price = BigDecimal.valueOf(123.45);
        when(api.changePlayerBalance(buyer, "buyer", price, false)).thenReturn(0);

        assertTrue(GlobalShopPurchaseManager.chargeBuyer(api, buyer, "buyer", 123.45));

        verify(api).changePlayerBalance(buyer, "buyer", price, false);
    }

    @Test
    void failedCommitRefundAddsPositivePrice() {
        BigDecimal price = BigDecimal.valueOf(123.45);
        when(api.changePlayerBalance(buyer, "buyer", price, true)).thenReturn(0);

        assertTrue(GlobalShopPurchaseManager.refundBuyer(api, buyer, "buyer", 123.45));

        verify(api).changePlayerBalance(buyer, "buyer", price, true);
    }

    @Test
    void invalidPriceNeverChangesBalance() {
        assertFalse(GlobalShopPurchaseManager.chargeBuyer(api, buyer, "buyer", -1));
        assertFalse(GlobalShopPurchaseManager.chargeBuyer(api, buyer, "buyer", Double.NaN));
        assertFalse(GlobalShopPurchaseManager.refundBuyer(api, buyer, "buyer", 0));

        verifyNoInteractions(api);
    }
}
