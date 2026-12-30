package com.aionn.payment.infrastructure.persistence;

import com.aionn.contracts.port.catalog.PlatformCommissionQueryPort;
import com.aionn.contracts.port.ordering.OrderQueryPort;
import com.aionn.payment.application.port.out.PaymentPersistencePort;
import com.aionn.payment.application.service.SettlementService;
import com.aionn.payment.domain.model.MerchantBalance;
import com.aionn.payment.domain.model.Payment;
import com.aionn.payment.domain.valueobject.PaymentGatewayKind;
import com.aionn.payment.infrastructure.persistence.adapter.payment.PaymentPersistenceAdapter;
import com.aionn.payment.infrastructure.persistence.adapter.settlement.MerchantBalancePersistenceAdapter;
import com.aionn.payment.infrastructure.persistence.adapter.settlement.SettlementLedgerPersistenceAdapter;
import com.aionn.payment.infrastructure.persistence.mapper.PaymentDomainMapper;
import com.aionn.sharedkernel.domain.vo.Money;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the settlement ledger against a real PostgreSQL (Flyway schema, row locks, native
 * upsert/aggregate queries) and checks the authoritative balance equations:
 * pending = SUM(pending_delta), available = SUM(available_delta), receivable = SUM(receivable_delta).
 */
@DataJpaTest
@Testcontainers
@EntityScan("com.aionn.payment.infrastructure.persistence.entity")
@Import({
        SettlementLedgerPersistenceAdapter.class,
        MerchantBalancePersistenceAdapter.class,
        PaymentPersistenceAdapter.class,
        PaymentDomainMapper.class,
        SettlementService.class,
        SettlementLedgerIntegrationTest.TestConfig.class
})
class SettlementLedgerIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final String MERCHANT = "merch-1";

    @SuppressWarnings("resource")
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payment_ledger_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "classpath:db");
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        OrderQueryPort orderQueryPort() {
            return mock(OrderQueryPort.class);
        }

        @Bean
        PlatformCommissionQueryPort platformCommissionQueryPort() {
            return () -> new BigDecimal("0.10");
        }
    }

    @Autowired
    private SettlementService settlementService;
    @Autowired
    private MerchantBalancePersistenceAdapter balanceAdapter;
    @Autowired
    private PaymentPersistencePort paymentPersistencePort;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private OrderQueryPort orderQueryPort;

    private void assertStatementRejected(String sql) {
        assertThatThrownBy(() -> jdbcTemplate.update(sql))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @BeforeEach
    void clean() {
        // Ledger rows are immutable (BEFORE UPDATE/DELETE triggers); TRUNCATE resets the test
        // database between test cases without firing row-level triggers.
        jdbcTemplate.execute("TRUNCATE TABLE transaction_ledgers, settlement_ledger, merchant_balances, payments");
    }

    private void order(String orderId, String paymentMethodId) {
        when(orderQueryPort.findOrderSummary(orderId)).thenReturn(Optional.of(
                new OrderQueryPort.OrderSummary(orderId, "user-1", MERCHANT,
                        new BigDecimal("100.00"), "VND", "APPROVED", paymentMethodId)));
    }

    private BigDecimal ledgerSum(String column) {
        return jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(" + column + "), 0) FROM settlement_ledger WHERE merchant_id = ?",
                BigDecimal.class, MERCHANT);
    }

    private void assertBalanceMatchesLedger(MerchantBalance balance) {
        assertThat(balance.getPending()).isEqualByComparingTo(ledgerSum("pending_delta"));
        assertThat(balance.getAvailable()).isEqualByComparingTo(ledgerSum("available_delta"));
        assertThat(balance.getReceivable()).isEqualByComparingTo(ledgerSum("receivable_delta"));
    }

    @Test
    void prepaidOrderMovesFromPendingToAvailableAndPartialRefundIsAllocatedInLedger() {
        order("order-1", "SAVED_CARD");

        settlementService.onOrderApproved("order-1", "pay-1");
        MerchantBalance afterSale = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(afterSale.getPending()).isEqualByComparingTo("90.00");
        assertThat(afterSale.getAvailable()).isEqualByComparingTo("0.00");
        assertThat(afterSale.getReceivable()).isEqualByComparingTo("0.00");
        assertBalanceMatchesLedger(afterSale);

        settlementService.onOrderCompleted("order-1");
        MerchantBalance afterComplete = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(afterComplete.getPending()).isEqualByComparingTo("0.00");
        assertThat(afterComplete.getAvailable()).isEqualByComparingTo("90.00");
        assertBalanceMatchesLedger(afterComplete);

        // Partial refund of 20.00 on a 100.00 sale -> 20% of net 90.00 = 18.00 from available.
        settlementService.onPaymentRefunded("order-1", "pay-1", "refund-1", new BigDecimal("20.00"), "VND");
        MerchantBalance afterRefund = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(afterRefund.getPending()).isEqualByComparingTo("0.00");
        assertThat(afterRefund.getAvailable()).isEqualByComparingTo("72.00");
        assertThat(afterRefund.getReceivable()).isEqualByComparingTo("0.00");
        assertBalanceMatchesLedger(afterRefund);

        assertThat(balanceAdapter.findReconciliationMismatches()).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE merchant_id = ?", Integer.class, MERCHANT))
                .isEqualTo(3);
    }

    @Test
    void codOrderStaysPendingUntilRemittanceIsReconciled() {
        order("order-2", "COD");

        settlementService.onOrderApproved("order-2", "pay-2");
        settlementService.onOrderCompleted("order-2");
        MerchantBalance beforeRemittance = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(beforeRemittance.getPending()).isEqualByComparingTo("90.00");
        assertThat(beforeRemittance.getAvailable()).isEqualByComparingTo("0.00");
        assertBalanceMatchesLedger(beforeRemittance);

        settlementService.releaseCod("order-2");
        MerchantBalance afterRemittance = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(afterRemittance.getPending()).isEqualByComparingTo("0.00");
        assertThat(afterRemittance.getAvailable()).isEqualByComparingTo("90.00");
        assertBalanceMatchesLedger(afterRemittance);
        assertThat(balanceAdapter.findReconciliationMismatches()).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void ledgerRowsAreAppendOnlyAtDatabaseLevel() {
        jdbcTemplate.update("""
                INSERT INTO transaction_ledgers (ledger_id, payment_id, amount, currency, type, gateway)
                VALUES ('ledger-1', 'pay-1', 10.00, 'VND', 'CREDIT', 'VNPAY')
                """);
        assertStatementRejected("UPDATE transaction_ledgers SET amount = 1.00 WHERE ledger_id = 'ledger-1'");
        assertStatementRejected("DELETE FROM transaction_ledgers WHERE ledger_id = 'ledger-1'");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT amount FROM transaction_ledgers WHERE ledger_id = 'ledger-1'", BigDecimal.class))
                .isEqualByComparingTo("10.00");

        jdbcTemplate.update("""
                INSERT INTO settlement_ledger (entry_id, merchant_id, kind, gross, net, currency)
                VALUES ('entry-1', 'merch-1', 'SALE', 100.00, 90.00, 'VND')
                """);
        jdbcTemplate.update("""
                INSERT INTO settlement_ledger (entry_id, merchant_id, kind, gross, net, currency)
                VALUES ('entry-2', 'merch-1', 'REVERSAL', -100.00, -90.00, 'VND')
                """);
        assertStatementRejected("UPDATE settlement_ledger SET net = 0.00 WHERE entry_id = 'entry-1'");
        assertStatementRejected("DELETE FROM settlement_ledger WHERE entry_id = 'entry-1'");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE merchant_id = 'merch-1'", Integer.class))
                .isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT SUM(net) FROM settlement_ledger WHERE merchant_id = 'merch-1'", BigDecimal.class))
                .isEqualByComparingTo("0.00");
    }

    @Test
    void stripeConnectPaymentDoesNotCreditInternalBalanceAndKeepsAuditTrail() {
        order("order-connect", "SAVED_CARD");
        Payment payment = Payment.initiate("pay-connect", "order-connect", "user-1", null,
                Money.of(new BigDecimal("100.00"), "VND"), PaymentGatewayKind.STRIPE,
                "idem-connect", NOW);
        payment.recordConnectedAccount("acct_seller", NOW);
        paymentPersistencePort.save(payment);

        settlementService.onOrderApproved("order-connect", "pay-connect");
        settlementService.onOrderApproved("order-connect", "pay-connect");
        entityManager.flush();
        assertThat(balanceAdapter.find(MERCHANT, "VND")).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE order_id = 'order-connect'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT kind FROM settlement_ledger WHERE order_id = 'order-connect'", String.class))
                .isEqualTo("CONNECT_SALE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT pending_delta + available_delta + receivable_delta FROM settlement_ledger "
                        + "WHERE order_id = 'order-connect'",
                BigDecimal.class)).isEqualByComparingTo("0");

        settlementService.onOrderCompleted("order-connect");
        entityManager.flush();
        assertThat(balanceAdapter.find(MERCHANT, "VND")).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE order_id = 'order-connect'", Integer.class))
                .isEqualTo(1);

        settlementService.onPaymentRefunded("order-connect", "pay-connect", "refund-connect-1",
                new BigDecimal("20.00"), "VND");
        settlementService.onPaymentRefunded("order-connect", "pay-connect", "refund-connect-1",
                new BigDecimal("20.00"), "VND");
        settlementService.onPaymentRefunded("order-connect", "pay-connect", "refund-connect-2",
                new BigDecimal("80.00"), "VND");
        entityManager.flush();
        assertThat(balanceAdapter.find(MERCHANT, "VND")).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE order_id = 'order-connect'", Integer.class))
                .isEqualTo(3);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(pending_delta), 0) FROM settlement_ledger WHERE order_id = 'order-connect'",
                BigDecimal.class)).isEqualByComparingTo("0");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(available_delta), 0) FROM settlement_ledger WHERE order_id = 'order-connect'",
                BigDecimal.class)).isEqualByComparingTo("0");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(receivable_delta), 0) FROM settlement_ledger WHERE order_id = 'order-connect'",
                BigDecimal.class)).isEqualByComparingTo("0");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(net), 0) FROM settlement_ledger WHERE order_id = 'order-connect'",
                BigDecimal.class)).isEqualByComparingTo("0");
        assertThat(balanceAdapter.findReconciliationMismatches()).isEmpty();
    }

    @Test
    void connectLedgerKindsRejectNonZeroBalanceDeltas() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO settlement_ledger
                    (entry_id, merchant_id, kind, gross, net, pending_delta, currency)
                VALUES ('entry-connect-bad', 'merch-1', 'CONNECT_SALE', 100.00, 90.00, 90.00, 'VND')
                """))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void redeliveredOrderApprovedEventDoesNotPostTheSaleTwice() {
        order("order-3", "SAVED_CARD");

        settlementService.onOrderApproved("order-3", "pay-3");
        settlementService.onOrderApproved("order-3", "pay-3");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM settlement_ledger WHERE order_id = ?", Integer.class, "order-3"))
                .isEqualTo(1);
        MerchantBalance balance = balanceAdapter.find(MERCHANT, "VND").orElseThrow();
        assertThat(balance.getPending()).isEqualByComparingTo("90.00");
        assertBalanceMatchesLedger(balance);
    }
}
