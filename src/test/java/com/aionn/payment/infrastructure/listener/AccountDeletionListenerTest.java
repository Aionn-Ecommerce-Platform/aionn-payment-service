package com.aionn.payment.infrastructure.listener;

import com.aionn.contracts.event.identity.AccountDeletedIntegrationEvent;
import com.aionn.payment.infrastructure.persistence.repository.PaymentMethodRepository;
import com.aionn.payment.infrastructure.persistence.repository.PaymentPreferenceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccountDeletionListenerTest {

    @Mock
    private PaymentMethodRepository paymentMethodRepository;
    @Mock
    private PaymentPreferenceRepository paymentPreferenceRepository;
    @InjectMocks
    private AccountDeletionListener listener;

    @Test
    void erasesSavedPaymentMethodsAndPreferencesForDeletedAccount() {
        when(paymentMethodRepository.deleteByUserId("user-1")).thenReturn(2L);
        when(paymentPreferenceRepository.deleteByUserId("user-1")).thenReturn(1L);

        listener.onAccountDeleted(new AccountDeletedIntegrationEvent(
                "evt-1", "user-1", Instant.parse("2026-12-23T10:00:00Z")));

        verify(paymentMethodRepository).deleteByUserId("user-1");
        verify(paymentPreferenceRepository).deleteByUserId("user-1");
        verifyNoMoreInteractions(paymentMethodRepository, paymentPreferenceRepository);
    }
}
