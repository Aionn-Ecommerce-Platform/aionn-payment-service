package com.aionn.payment.application.service;

import com.aionn.payment.application.port.out.MerchantBalancePersistencePort;
import com.aionn.payment.application.port.out.PaymentPersistencePort;
import com.aionn.payment.application.port.out.PaymentProviderRouter;
import com.aionn.payment.application.port.out.SettlementLedgerPersistencePort;
import com.aionn.payment.domain.model.MerchantBalance;
import com.aionn.payment.domain.model.Payment;
import com.aionn.payment.domain.model.SettlementLedgerEntry;
import com.aionn.payment.domain.model.SettlementLedgerEntry.SettlementKind;
import com.aionn.payment.domain.valueobject.PaymentGatewayKind;
import com.aionn.sharedkernel.domain.vo.Money;
import com.aionn.contracts.port.catalog.PlatformCommissionQueryPort;
import com.aionn.contracts.port.ordering.OrderQueryPort;
import com.aionn.sharedkernel.util.Sha256Hasher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

@Slf4j
@Service
@Transactional
public class SettlementService {

    private final MerchantBalancePersistencePort balanceRepo;
    private final SettlementLedgerPersistencePort ledgerRepo;
    private final OrderQueryPort orderQueryPort;
    private final PlatformCommissionQueryPort platformCommissionQueryPort;
    private final PaymentPersistencePort paymentPersistencePort;
    private final PaymentProviderRouter providerRouter;
    private final Clock clock;

    public SettlementService(MerchantBalancePersistencePort balanceRepo,
            SettlementLedgerPersistencePort ledgerRepo,
            OrderQueryPort orderQueryPort,
            PlatformCommissionQueryPort platformCommissionQueryPort,
            Clock clock) {
        this(balanceRepo, ledgerRepo, orderQueryPort, platformCommissionQueryPort,
                (PaymentPersistencePort) null, (PaymentProviderRouter) null, clock);
    }

    public SettlementService(MerchantBalancePersistencePort balanceRepo,
            SettlementLedgerPersistencePort ledgerRepo,
            OrderQueryPort orderQueryPort,
            PlatformCommissionQueryPort platformCommissionQueryPort,
            PaymentPersistencePort paymentPersistencePort,
            Clock clock) {
        this(balanceRepo, ledgerRepo, orderQueryPort, platformCommissionQueryPort,
                paymentPersistencePort, (PaymentProviderRouter) null, clock);
    }

    @Autowired
    public SettlementService(MerchantBalancePersistencePort balanceRepo,
            SettlementLedgerPersistencePort ledgerRepo,
            OrderQueryPort orderQueryPort,
            PlatformCommissionQueryPort platformCommissionQueryPort,
            PaymentPersistencePort paymentPersistencePort,
            ObjectProvider<PaymentProviderRouter> providerRouterProvider,
            Clock clock) {
        this(balanceRepo, ledgerRepo, orderQueryPort, platformCommissionQueryPort,
                paymentPersistencePort, providerRouterProvider.getIfAvailable(), clock);
    }

    public SettlementService(MerchantBalancePersistencePort balanceRepo,
            SettlementLedgerPersistencePort ledgerRepo,
            OrderQueryPort orderQueryPort,
            PlatformCommissionQueryPort platformCommissionQueryPort,
            PaymentPersistencePort paymentPersistencePort,
            PaymentProviderRouter providerRouter,
            Clock clock) {
        this.balanceRepo = balanceRepo;
        this.ledgerRepo = ledgerRepo;
        this.orderQueryPort = orderQueryPort;
        this.platformCommissionQueryPort = platformCommissionQueryPort;
        this.paymentPersistencePort = paymentPersistencePort;
        this.providerRouter = providerRouter;
        this.clock = clock;
    }

    public void onOrderApproved(String orderId, String paymentId) {
        String effectId = effectId("SALE", orderId);
        if (ledgerRepo.existsById(effectId)) return;
        OrderQueryPort.OrderSummary order = orderQueryPort.findOrderSummary(orderId).orElse(null);
        if (order == null) {
            log.warn("Settlement: order {} not found, skipping SALE entry", orderId);
            return;
        }
        BigDecimal rate = platformCommissionQueryPort.getPlatformCommissionRate();
        BigDecimal commission = currencyAmount(order.totalAmount().multiply(rate), order.currency());
        BigDecimal net = currencyAmount(order.totalAmount().subtract(commission), order.currency());
        Instant now = clock.instant();

        if (settledToConnectedAccount(paymentId)) {
            // Destination charge: the seller's connected Stripe account already received
            // the funds. Record an audit entry only; never credit the internal balance
            // (which the seller can withdraw through payouts).
            ledgerRepo.save(new SettlementLedgerEntry(
                    effectId,
                    order.merchantId(), orderId, paymentId, null,
                    SettlementKind.CONNECT_SALE, order.totalAmount(), commission, net,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    order.currency(), "Stripe Connect destination charge", now));
            return;
        }

        MerchantBalance balance = loadOrCreate(order.merchantId(), order.currency(), now);
        if (ledgerRepo.existsById(effectId)) return;
        BigDecimal repaidReceivable = balance.addPendingAfterReceivable(net, now);
        BigDecimal pendingCredit = net.subtract(repaidReceivable);
        balanceRepo.save(balance);

        ledgerRepo.save(new SettlementLedgerEntry(
                effectId,
                order.merchantId(), orderId, paymentId, null,
                SettlementKind.SALE, order.totalAmount(), commission, net,
                pendingCredit, BigDecimal.ZERO, repaidReceivable.negate(),
                order.currency(), null, now));
    }

    public void onOrderCompleted(String orderId) {
        OrderQueryPort.OrderSummary order = orderQueryPort.findOrderSummary(orderId).orElse(null);
        if (order == null) return;
        if (isCod(order)) {
            // COD orders stay pending until the carrier remittance is reconciled.
            return;
        }
        moveToAvailable(orderId, order);
    }

    public void releaseCod(String orderId) {
        OrderQueryPort.OrderSummary order = orderQueryPort.findOrderSummary(orderId).orElse(null);
        if (order == null || !isCod(order)) return;
        moveToAvailable(orderId, order);
    }

    private void moveToAvailable(String orderId, OrderQueryPort.OrderSummary order) {
        String effectId = effectId("MOVE", orderId);
        if (ledgerRepo.existsById(effectId)) return;
        SettlementLedgerEntry sale = findSaleEntry(orderId);
        if (sale == null) return;

        Instant now = clock.instant();
        MerchantBalance balance = balanceRepo.lockForUpdate(order.merchantId(), order.currency())
                .orElse(null);
        if (balance == null) {
            log.warn("Settlement: balance missing for completed order {}", orderId);
            return;
        }
        if (ledgerRepo.existsById(effectId)) return;

        // Pending can already be reduced by refunds issued before completion; move
        // only what this order still contributes so the balance guard cannot reject
        // a legitimate completion.
        List<SettlementLedgerEntry> entries = ledgerRepo.findByOrder(orderId);
        BigDecimal amountToMove = entries.stream()
                .filter(entry -> entry.getKind() == SettlementKind.SALE
                        || entry.getKind() == SettlementKind.REFUND)
                .map(SettlementLedgerEntry::getPendingDelta)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .max(BigDecimal.ZERO);
        if (amountToMove.signum() > 0) {
            balance.moveToAvailable(amountToMove, now);
            balanceRepo.save(balance);
        }

        ledgerRepo.save(new SettlementLedgerEntry(
                effectId,
                order.merchantId(), orderId, sale.getPaymentId(), null,
                SettlementKind.MOVE_AVAILABLE, amountToMove, BigDecimal.ZERO, amountToMove,
                amountToMove.negate(), amountToMove, BigDecimal.ZERO,
                order.currency(), isCod(order) ? "COD reconciled" : null, now));
    }

    private static boolean isCod(OrderQueryPort.OrderSummary order) {
        return order.paymentMethodId() != null
                && "COD".equalsIgnoreCase(order.paymentMethodId());
    }

    public void onPaymentRefunded(String orderId, String paymentId, String refundId,
            BigDecimal refundAmount, String currency) {
        String effectId = effectId("REFUND", refundId);
        if (ledgerRepo.existsById(effectId)) return;
        List<SettlementLedgerEntry> initialEntries = ledgerRepo.findByOrder(orderId);
        SettlementLedgerEntry connectSale = initialEntries.stream()
                .filter(entry -> entry.getKind() == SettlementKind.CONNECT_SALE)
                .findFirst()
                .orElse(null);
        if (connectSale != null) {
            recordConnectRefund(effectId, orderId, paymentId, connectSale, refundAmount, currency,
                    initialEntries);
            return;
        }
        SettlementLedgerEntry sale = initialEntries.stream()
                .filter(entry -> entry.getKind() == SettlementKind.SALE)
                .findFirst()
                .orElse(null);
        if (sale == null) return;
        MerchantBalance balance = balanceRepo.lockForUpdate(sale.getMerchantId(), currency).orElse(null);
        if (balance == null) return;
        if (ledgerRepo.existsById(effectId)) return;

        // Re-read under the merchant-balance lock so concurrent partial refunds allocate
        // against the same cumulative ledger state. Rounding the cumulative target and
        // subtracting what was already allocated guarantees that all parts add up to
        // exactly the sale net amount.
        List<SettlementLedgerEntry> entries = ledgerRepo.findByOrder(orderId);
        sale = entries.stream()
                .filter(entry -> entry.getKind() == SettlementKind.SALE)
                .findFirst()
                .orElse(null);
        if (sale == null || refundAmount == null || refundAmount.signum() <= 0
                || !sale.getCurrency().equals(currency)) {
            return;
        }
        BigDecimal netDeduct = netRefundDeduction(sale, SettlementKind.REFUND, entries,
                refundAmount, currency);
        if (netDeduct.signum() <= 0) return;

        Instant now = clock.instant();
        MerchantBalance.RefundAllocation allocation = balance.allocateRefund(netDeduct, now);
        balanceRepo.save(balance);

        ledgerRepo.save(new SettlementLedgerEntry(
                effectId,
                sale.getMerchantId(), orderId, paymentId, null,
                SettlementKind.REFUND, refundAmount, BigDecimal.ZERO, netDeduct.negate(),
                allocation.pending().negate(), allocation.available().negate(), allocation.receivable(),
                currency, "payment refunded", now));
    }

    private void recordConnectRefund(String effectId, String orderId, String paymentId,
            SettlementLedgerEntry sale, BigDecimal refundAmount, String currency,
            List<SettlementLedgerEntry> entries) {
        if (refundAmount == null || refundAmount.signum() <= 0
                || !sale.getCurrency().equals(currency)) {
            return;
        }
        BigDecimal netDeduct = netRefundDeduction(sale, SettlementKind.CONNECT_REFUND, entries,
                refundAmount, currency);
        if (netDeduct.signum() <= 0) return;
        // Stripe destination-charge refunds do not reverse the transfer: the
        // platform balance funds the refund and the seller's connected Stripe
        // account keeps the transferred funds. No internal pending/available/
        // receivable balance is affected, so keep an audit entry with zero deltas
        // so the ledger remains a complete trail.
        ledgerRepo.save(new SettlementLedgerEntry(
                effectId,
                sale.getMerchantId(), orderId, paymentId, null,
                SettlementKind.CONNECT_REFUND, refundAmount, BigDecimal.ZERO, netDeduct.negate(),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                currency,
                "Stripe Connect refund funded by platform balance; transfer not reversed on connected account",
                clock.instant()));
    }

    private static BigDecimal netRefundDeduction(SettlementLedgerEntry sale, SettlementKind refundKind,
            List<SettlementLedgerEntry> entries, BigDecimal refundAmount, String currency) {
        BigDecimal previouslyRefundedGross = entries.stream()
                .filter(entry -> entry.getKind() == refundKind)
                .map(SettlementLedgerEntry::getGross)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal previouslyAllocatedNet = entries.stream()
                .filter(entry -> entry.getKind() == refundKind)
                .map(SettlementLedgerEntry::getNet)
                .map(BigDecimal::abs)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cumulativeRefund = previouslyRefundedGross.add(refundAmount).min(sale.getGross());
        BigDecimal cumulativeProportion = cumulativeRefund.divide(sale.getGross(), 8, RoundingMode.HALF_UP);
        BigDecimal cumulativeNet = currencyAmount(sale.getNet().multiply(cumulativeProportion), currency);
        return cumulativeNet.subtract(previouslyAllocatedNet);
    }

    private boolean settledToConnectedAccount(String paymentId) {
        if (paymentId == null || paymentId.isBlank() || paymentPersistencePort == null) {
            return false;
        }
        Payment payment = paymentPersistencePort.findById(paymentId).orElse(null);
        if (payment == null) {
            return false;
        }
        if (payment.isSettledToConnectedAccount()) {
            return true;
        }
        // Payments captured before V5.2 may have no persisted connected_account_id.
        // Ask Stripe for the PaymentIntent destination so a legacy destination charge
        // is still classified as CONNECT_SALE instead of crediting the internal balance.
        // A lookup failure propagates so the approval event is retried rather than
        // silently recorded as an internal SALE.
        if (payment.getGateway() == PaymentGatewayKind.STRIPE
                && providerRouter != null
                && payment.getTransactionNo() != null
                && !payment.getTransactionNo().isBlank()) {
            String destination = providerRouter.route(PaymentGatewayKind.STRIPE)
                    .resolveConnectedAccountIdForTransaction(payment.getTransactionNo());
            return destination != null && !destination.isBlank();
        }
        return false;
    }

    private MerchantBalance loadOrCreate(String merchantId, String currency, Instant now) {
        return balanceRepo.createIfAbsentAndLock(merchantId, currency, now);
    }

    private SettlementLedgerEntry findSaleEntry(String orderId) {
        return ledgerRepo.findByOrder(orderId).stream()
                .filter(e -> e.getKind() == SettlementKind.SALE)
                .findFirst()
                .orElse(null);
    }

    private static BigDecimal currencyAmount(BigDecimal amount, String currency) {
        return Money.of(amount, currency).amount();
    }

    private static String effectId(String kind, String businessKey) {
        return "SLE_" + kind + "_" + Sha256Hasher.hexDigest(businessKey).substring(0, 32);
    }
}
