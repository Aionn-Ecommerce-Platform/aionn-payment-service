package com.aionn.payment.infrastructure.persistence;

import com.aionn.contracts.port.catalog.PlatformCommissionQueryPort;
import com.aionn.contracts.port.ordering.OrderQueryPort;
import com.aionn.payment.application.service.SettlementService;
import com.aionn.payment.domain.model.MerchantBalance;
import com.aionn.payment.infrastructure.persistence.adapter.settlement.MerchantBalancePersistenceAdapter;
import com.aionn.payment.infrastructure.persistence.adapter.settlement.SettlementLedgerPersistenceAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private OrderQueryPort orderQueryPort;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM settlement_ledger");
        jdbcTemplate.update("DELETE FROM merchant_balances");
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
