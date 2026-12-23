package com.aionn.payment.infrastructure.listener;

import com.aionn.contracts.event.identity.AccountDeletedIntegrationEvent;
import com.aionn.payment.infrastructure.persistence.repository.PaymentMethodRepository;
import com.aionn.payment.infrastructure.persistence.repository.PaymentPreferenceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Erases the personal payment data of a deleted account: saved payment methods (card tokens)
 * and the default payment preference. Payments and ledger rows are kept as financial records.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountDeletionListener {

    private final PaymentMethodRepository paymentMethodRepository;
    private final PaymentPreferenceRepository paymentPreferenceRepository;

    @EventListener
    @Transactional
    public void onAccountDeleted(AccountDeletedIntegrationEvent event) {
        long methods = paymentMethodRepository.deleteByUserId(event.userId());
        long preferences = paymentPreferenceRepository.deleteByUserId(event.userId());
        log.info("Account {} deleted: removed {} payment methods and {} payment preferences",
                event.userId(), methods, preferences);
    }
}
