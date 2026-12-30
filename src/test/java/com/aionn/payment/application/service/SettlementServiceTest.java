package com.aionn.payment.application.service;

import java.util.List;

import com.aionn.payment.application.port.out.MerchantBalancePersistencePort;
import com.aionn.payment.application.port.out.PaymentPersistencePort;
import com.aionn.payment.application.port.out.PaymentProviderClient;
import com.aionn.payment.application.port.out.PaymentProviderRouter;
import com.aionn.payment.application.port.out.SettlementLedgerPersistencePort;
import com.aionn.payment.domain.model.MerchantBalance;
import com.aionn.payment.domain.model.Payment;
import com.aionn.payment.domain.model.SettlementLedgerEntry;
import com.aionn.payment.domain.valueobject.PaymentGatewayKind;
import com.aionn.sharedkernel.domain.vo.Money;

import com.aionn.contracts.port.catalog.PlatformCommissionQueryPort;
import com.aionn.contracts.port.ordering.OrderQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Optional;

import static com.aionn.sharedkernel.testing.fixture.TestClocks.FIXED;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SettlementServiceTest {

    @Mock
    private MerchantBalancePersistencePort balanceRepo;
    @Mock
    private SettlementLedgerPersistencePort ledgerRepo;
    @Mock
    private OrderQueryPort orderQueryPort;
    @Mock
    private PlatformCommissionQueryPort platformCommissionQueryPort;
    @Mock
    private PaymentPersistencePort paymentPersistencePort;
    @Mock
    private PaymentProviderRouter providerRouter;
    @Mock
    private PaymentProviderClient providerClient;

    private Clock clock;
    private SettlementService service;

    @BeforeEach
    void setUp() {
        clock = FIXED;
        lenient().when(platformCommissionQueryPort.getPlatformCommissionRate())
                .thenReturn(new BigDecimal("0.0500"));
        service = new SettlementService(balanceRepo, ledgerRepo, orderQueryPort,
                platformCommissionQueryPort, paymentPersistencePort, providerRouter, clock);
    }

    private Payment payment(String paymentId, String connectedAccountId) {
        Payment payment = Payment.initiate(paymentId, "order-1", "user-1", null,
                Money.of(new BigDecimal("100"), "VND"), PaymentGatewayKind.STRIPE,
                "idem-" + paymentId, clock.instant());
        if (connectedAccountId != null) {
            payment.recordConnectedAccount(connectedAccountId, clock.instant());
        }
        return payment;
    }

    private SettlementLedgerEntry connectSale() {
        return new SettlementLedgerEntry("sle-connect-1", "merch-1", "order-1", "pay-connect", null,
                SettlementLedgerEntry.SettlementKind.CONNECT_SALE, BigDecimal.valueOf(100),
                BigDecimal.valueOf(5), BigDecimal.valueOf(95),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "VND", null, clock.instant());
    }

    @Test
    void onOrderApprovedShouldCreditPendingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));

        MerchantBalance balance = MerchantBalance.empty("merch-1", "VND", clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "VND", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-1", "pay-1");

        verify(balanceRepo).save(any());
        verify(ledgerRepo).save(any());
    }

    @Test
    void onOrderApprovedRoundsCommissionToCurrencyFractionDigits() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", new BigDecimal("101"), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        MerchantBalance balance = MerchantBalance.empty("merch-1", "VND", clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "VND", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-1", "pay-1");

        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(new BigDecimal("5"), entry.getValue().getCommission());
        assertEquals(new BigDecimal("96"), entry.getValue().getNet());
        assertEquals(new BigDecimal("96"), balance.getPending());
    }

    @Test
    void onOrderApprovedPreservesTwoDecimalCurrencyPrecision() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", new BigDecimal("1.01"), "USD");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        MerchantBalance balance = MerchantBalance.empty("merch-1", "USD", clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "USD", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-1", "pay-1");

        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(new BigDecimal("0.05"), entry.getValue().getCommission());
        assertEquals(new BigDecimal("0.96"), entry.getValue().getNet());
    }

    @Test
    void onOrderApprovedMissingOrderShouldSkip() {
        when(orderQueryPort.findOrderSummary("order-missing")).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> service.onOrderApproved("order-missing", "pay-1"));
        verify(balanceRepo, never()).save(any());
    }

    @Test
    void onOrderCompletedShouldMoveBalanceToAvailable() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5),
                BigDecimal.valueOf(95), BigDecimal.valueOf(95), BigDecimal.ZERO, BigDecimal.ZERO,
                "VND", null, clock.instant());

        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(sale));

        MerchantBalance balance = new MerchantBalance("merch-1", "VND", BigDecimal.valueOf(95), BigDecimal.ZERO, 0L, clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onOrderCompleted("order-1");

        verify(balanceRepo).save(any());
        verify(ledgerRepo).save(any());
    }

    @Test
    void onPaymentRefundedShouldDeductBalance() {
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5), BigDecimal.valueOf(95), "VND", null, clock.instant());

        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(sale));
        MerchantBalance balance = new MerchantBalance("merch-1", "VND", BigDecimal.ZERO, BigDecimal.valueOf(100), 0L, clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onPaymentRefunded("order-1", "pay-1", "refund-1", BigDecimal.valueOf(100), "VND");

        verify(balanceRepo).save(any());
        verify(ledgerRepo).save(any());
    }

    @Test
    void completedOrderDoesNotMoveSaleAmountUsedToRepayReceivable() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        SettlementLedgerEntry sale = new SettlementLedgerEntry(
                "sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE,
                BigDecimal.valueOf(100), BigDecimal.valueOf(5), BigDecimal.valueOf(95),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.valueOf(-95),
                "VND", null, clock.instant());
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(sale));
        MerchantBalance balance = MerchantBalance.empty("merch-1", "VND", clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onOrderCompleted("order-1");

        verify(balanceRepo, never()).save(any());
        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(BigDecimal.ZERO, entry.getValue().getPendingDelta());
        assertEquals(BigDecimal.ZERO, entry.getValue().getAvailableDelta());
    }

    @Test
    void partialRefundsAllocateRoundingFromCumulativeTotal() {
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5),
                BigDecimal.valueOf(95), "VND", null, clock.instant());
        SettlementLedgerEntry firstRefund = new SettlementLedgerEntry(
                "sle-r1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.REFUND, BigDecimal.valueOf(50), BigDecimal.ZERO,
                BigDecimal.valueOf(-48), "VND", null, clock.instant());
        when(ledgerRepo.findByOrder("order-1"))
                .thenReturn(List.of(sale))
                .thenReturn(List.of(sale, firstRefund));
        MerchantBalance balance = new MerchantBalance(
                "merch-1", "VND", BigDecimal.ZERO, BigDecimal.valueOf(47), 0L,
                clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onPaymentRefunded("order-1", "pay-1", "refund-2", BigDecimal.valueOf(50), "VND");

        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(BigDecimal.valueOf(-47), entry.getValue().getNet());
        assertEquals(BigDecimal.ZERO, balance.getAvailable());
    }

    @Test
    void refundUsesAvailableAndPendingTogether() {
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5),
                BigDecimal.valueOf(95), "VND", null, clock.instant());
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(sale));
        MerchantBalance balance = new MerchantBalance(
                "merch-1", "VND", BigDecimal.valueOf(55), BigDecimal.valueOf(40), 0L,
                clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onPaymentRefunded("order-1", "pay-1", "refund-split",
                BigDecimal.valueOf(100), "VND");

        assertEquals(BigDecimal.ZERO, balance.getAvailable());
        assertEquals(BigDecimal.ZERO, balance.getPending());
        verify(balanceRepo).save(balance);
        verify(ledgerRepo).save(any());
    }

    @Test
    void insufficientRefundBalanceCreatesMerchantReceivable() {
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-1", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5),
                BigDecimal.valueOf(95), "VND", null, clock.instant());
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(sale));
        MerchantBalance balance = new MerchantBalance(
                "merch-1", "VND", BigDecimal.TEN, BigDecimal.TEN, 0L,
                clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.onPaymentRefunded(
                "order-1", "pay-1", "refund-insufficient", BigDecimal.valueOf(100), "VND");

        assertEquals(BigDecimal.ZERO, balance.getPending());
        assertEquals(BigDecimal.ZERO, balance.getAvailable());
        assertEquals(BigDecimal.valueOf(75), balance.getReceivable());
        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(BigDecimal.valueOf(-10), entry.getValue().getPendingDelta());
        assertEquals(BigDecimal.valueOf(-10), entry.getValue().getAvailableDelta());
        assertEquals(BigDecimal.valueOf(75), entry.getValue().getReceivableDelta());
    }

    @Test
    void newSaleRepaysReceivableBeforeCreditingPending() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-2", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-2")).thenReturn(Optional.of(summary));
        MerchantBalance balance = new MerchantBalance(
                "merch-1", "VND", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.valueOf(75),
                0L, clock.instant(), clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "VND", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-2", "pay-2");

        assertEquals(BigDecimal.ZERO, balance.getReceivable());
        assertEquals(BigDecimal.valueOf(20), balance.getPending());
        ArgumentCaptor<SettlementLedgerEntry> entry = ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(entry.capture());
        assertEquals(BigDecimal.valueOf(20), entry.getValue().getPendingDelta());
        assertEquals(BigDecimal.valueOf(-75), entry.getValue().getReceivableDelta());
    }

    @Test
    void codOrderCompletionWaitsForReconciliation() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-cod", "user-1", "merch-1", BigDecimal.valueOf(100), "VND",
                "COMPLETED", "COD");
        when(orderQueryPort.findOrderSummary("order-cod")).thenReturn(Optional.of(summary));

        service.onOrderCompleted("order-cod");

        verify(balanceRepo, never()).lockForUpdate(anyString(), anyString());
        verify(ledgerRepo, never()).save(any());
    }

    @Test
    void codRemittanceReleasesPendingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-cod", "user-1", "merch-1", BigDecimal.valueOf(100), "VND",
                "COMPLETED", "COD");
        SettlementLedgerEntry sale = new SettlementLedgerEntry("sle-1", "merch-1", "order-cod", "pay-1", null,
                SettlementLedgerEntry.SettlementKind.SALE, BigDecimal.valueOf(100), BigDecimal.valueOf(5),
                BigDecimal.valueOf(95), BigDecimal.valueOf(95), BigDecimal.ZERO, BigDecimal.ZERO,
                "VND", null, clock.instant());
        when(orderQueryPort.findOrderSummary("order-cod")).thenReturn(Optional.of(summary));
        when(ledgerRepo.findByOrder("order-cod")).thenReturn(List.of(sale));
        MerchantBalance balance = new MerchantBalance("merch-1", "VND",
                BigDecimal.valueOf(95), BigDecimal.ZERO, 0L, clock.instant(), clock.instant());
        when(balanceRepo.lockForUpdate("merch-1", "VND")).thenReturn(Optional.of(balance));

        service.releaseCod("order-cod");

        assertEquals(BigDecimal.ZERO, balance.getPending());
        assertEquals(BigDecimal.valueOf(95), balance.getAvailable());
        verify(balanceRepo).save(balance);
        verify(ledgerRepo).save(any());
    }

    @Test
    void duplicateRefundEffectDoesNotMutateBalance() {
        when(ledgerRepo.existsById(anyString())).thenReturn(true);

        service.onPaymentRefunded("order-1", "pay-1", "refund-duplicate",
                BigDecimal.valueOf(100), "VND");

        verify(balanceRepo, never()).lockForUpdate(anyString(), anyString());
        verify(ledgerRepo, never()).save(any());
    }

    @Test
    void connectSaleRecordsAuditEntryWithoutCreditingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        when(paymentPersistencePort.findById("pay-connect"))
                .thenReturn(Optional.of(payment("pay-connect", "acct_seller")));

        service.onOrderApproved("order-1", "pay-connect");

        verifyNoInteractions(balanceRepo);
        ArgumentCaptor<SettlementLedgerEntry> captor =
                ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(captor.capture());
        SettlementLedgerEntry entry = captor.getValue();
        assertEquals(SettlementLedgerEntry.SettlementKind.CONNECT_SALE, entry.getKind());
        assertEquals(0, entry.getGross().compareTo(BigDecimal.valueOf(100)));
        assertEquals(0, entry.getCommission().compareTo(BigDecimal.valueOf(5)));
        assertEquals(0, entry.getNet().compareTo(BigDecimal.valueOf(95)));
        assertEquals(0, entry.getPendingDelta().compareTo(BigDecimal.ZERO));
        assertEquals(0, entry.getAvailableDelta().compareTo(BigDecimal.ZERO));
        assertEquals(0, entry.getReceivableDelta().compareTo(BigDecimal.ZERO));
        assertEquals("pay-connect", entry.getPaymentId());
    }

    @Test
    void cardPaymentWithoutConnectedAccountStillCreditsPendingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        when(paymentPersistencePort.findById("pay-card"))
                .thenReturn(Optional.of(payment("pay-card", null)));
        MerchantBalance balance = MerchantBalance.empty("merch-1", "VND", clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "VND", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-1", "pay-card");

        assertEquals(0, balance.getPending().compareTo(BigDecimal.valueOf(95)));
        ArgumentCaptor<SettlementLedgerEntry> captor =
                ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(captor.capture());
        assertEquals(SettlementLedgerEntry.SettlementKind.SALE, captor.getValue().getKind());
        assertEquals(0, captor.getValue().getPendingDelta().compareTo(BigDecimal.valueOf(95)));
    }

    @Test
    void connectOrderCompletionDoesNotMoveBalanceToAvailable() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(connectSale()));

        service.onOrderCompleted("order-1");

        verifyNoInteractions(balanceRepo);
        verify(ledgerRepo, never()).save(any());
    }

    @Test
    void connectRefundRecordsAuditEntryWithoutBalanceOrReceivableChanges() {
        when(ledgerRepo.findByOrder("order-1")).thenReturn(List.of(connectSale()));

        service.onPaymentRefunded("order-1", "pay-connect", "refund-connect-1",
                BigDecimal.valueOf(100), "VND");

        verifyNoInteractions(balanceRepo);
        ArgumentCaptor<SettlementLedgerEntry> captor =
                ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(captor.capture());
        SettlementLedgerEntry entry = captor.getValue();
        assertEquals(SettlementLedgerEntry.SettlementKind.CONNECT_REFUND, entry.getKind());
        assertEquals(0, entry.getGross().compareTo(BigDecimal.valueOf(100)));
        assertEquals(0, entry.getNet().compareTo(BigDecimal.valueOf(-95)));
        assertEquals(0, entry.getPendingDelta().compareTo(BigDecimal.ZERO));
        assertEquals(0, entry.getAvailableDelta().compareTo(BigDecimal.ZERO));
        assertEquals(0, entry.getReceivableDelta().compareTo(BigDecimal.ZERO));
        assertEquals("Stripe Connect refund funded by platform balance; transfer not reversed on connected account",
                entry.getNote());
    }

    @Test
    void legacyConnectPaymentWithoutStoredAccountIsClassifiedByStripeDestination() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        Payment legacy = payment("pay-legacy", null);
        legacy.recordTransactionNo("pi_legacy", clock.instant());
        when(paymentPersistencePort.findById("pay-legacy")).thenReturn(Optional.of(legacy));
        when(providerRouter.route(PaymentGatewayKind.STRIPE)).thenReturn(providerClient);
        when(providerClient.resolveConnectedAccountIdForTransaction("pi_legacy")).thenReturn("acct_legacy");

        service.onOrderApproved("order-1", "pay-legacy");

        verifyNoInteractions(balanceRepo);
        ArgumentCaptor<SettlementLedgerEntry> captor =
                ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(captor.capture());
        assertEquals(SettlementLedgerEntry.SettlementKind.CONNECT_SALE, captor.getValue().getKind());
        assertEquals(0, captor.getValue().getPendingDelta().compareTo(BigDecimal.ZERO));
    }

    @Test
    void legacyStripePaymentWithoutTransferDestinationStillCreditsPendingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        Payment legacy = payment("pay-legacy-platform", null);
        legacy.recordTransactionNo("pi_platform", clock.instant());
        when(paymentPersistencePort.findById("pay-legacy-platform")).thenReturn(Optional.of(legacy));
        when(providerRouter.route(PaymentGatewayKind.STRIPE)).thenReturn(providerClient);
        when(providerClient.resolveConnectedAccountIdForTransaction("pi_platform")).thenReturn(null);
        MerchantBalance balance = MerchantBalance.empty("merch-1", "VND", clock.instant());
        when(balanceRepo.createIfAbsentAndLock("merch-1", "VND", clock.instant())).thenReturn(balance);

        service.onOrderApproved("order-1", "pay-legacy-platform");

        assertEquals(0, balance.getPending().compareTo(BigDecimal.valueOf(95)));
        ArgumentCaptor<SettlementLedgerEntry> captor =
                ArgumentCaptor.forClass(SettlementLedgerEntry.class);
        verify(ledgerRepo).save(captor.capture());
        assertEquals(SettlementLedgerEntry.SettlementKind.SALE, captor.getValue().getKind());
    }

    @Test
    void legacyConnectDestinationLookupFailurePropagatesInsteadOfCreditingBalance() {
        OrderQueryPort.OrderSummary summary = new OrderQueryPort.OrderSummary(
                "order-1", "user-1", "merch-1", BigDecimal.valueOf(100), "VND");
        when(orderQueryPort.findOrderSummary("order-1")).thenReturn(Optional.of(summary));
        Payment legacy = payment("pay-legacy-fail", null);
        legacy.recordTransactionNo("pi_legacy_fail", clock.instant());
        when(paymentPersistencePort.findById("pay-legacy-fail")).thenReturn(Optional.of(legacy));
        when(providerRouter.route(PaymentGatewayKind.STRIPE)).thenReturn(providerClient);
        when(providerClient.resolveConnectedAccountIdForTransaction("pi_legacy_fail"))
                .thenThrow(new RuntimeException("Stripe unavailable"));

        assertThrows(RuntimeException.class,
                () -> service.onOrderApproved("order-1", "pay-legacy-fail"));

        verifyNoInteractions(balanceRepo);
        verify(ledgerRepo, never()).save(any());
    }

    @Test
    void duplicateConnectRefundEffectIsIgnored() {
        when(ledgerRepo.existsById(anyString())).thenReturn(true);

        service.onPaymentRefunded("order-1", "pay-connect", "refund-connect-dup",
                BigDecimal.valueOf(100), "VND");

        verifyNoInteractions(balanceRepo);
        verify(ledgerRepo, never()).findByOrder(anyString());
        verify(ledgerRepo, never()).save(any());
    }
}
