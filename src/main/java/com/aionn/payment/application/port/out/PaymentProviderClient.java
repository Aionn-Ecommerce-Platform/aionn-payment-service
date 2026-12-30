package com.aionn.payment.application.port.out;

import com.aionn.payment.domain.valueobject.PaymentGatewayKind;

import java.math.BigDecimal;


// One impl per provider (Stripe, VNPay), routed by {@link PaymentGatewayKind}.
public interface PaymentProviderClient {

        PaymentGatewayKind kind();

        // Async gateways return {@code authUrl} populated and {@code captured=false}.
        Authorization authorize(AuthorizationRequest request);

        // Resolves the destination account for a merchant before authorization so the
        // payment can persist its routing before capture can be observed by a webhook.
        default String resolveConnectedAccountId(String merchantId) {
                return null;
        }

        // Reads the destination account stored on an existing provider transaction.
        // Used to classify legacy payments captured before Connect routing was persisted.
        default String resolveConnectedAccountIdForTransaction(String transactionNo) {
                return null;
        }

        // Rebuilds pending authorization handoff data (for example a Stripe 3DS challenge)
        // when an idempotent initiation request is replayed.
        default Authorization replayAuthorization(String transactionNo) {
                return null;
        }

        Refund refund(RefundRequest request);

        String generateInvoice(String paymentId, String orderId, BigDecimal amount, String currency);

        WebhookEvent verifyAndParse(String rawBody, String signatureHeader);

        record AuthorizationRequest(
                        String paymentId,
                        String orderId,
                        String userId,
                        String merchantId,
                        String paymentMethodToken,
                        BigDecimal amount,
                        String currency,
                        String idempotencyKey,
                        String returnUrl,
                        String connectedAccountId,
                        boolean connectedAccountResolved) {

                public AuthorizationRequest(String paymentId, String orderId, String userId, String merchantId,
                                String paymentMethodToken, BigDecimal amount, String currency,
                                String idempotencyKey, String returnUrl) {
                        this(paymentId, orderId, userId, merchantId, paymentMethodToken, amount, currency,
                                        idempotencyKey, returnUrl, null, false);
                }

                public AuthorizationRequest(String paymentId, String orderId, String userId, String merchantId,
                                String paymentMethodToken, BigDecimal amount, String currency,
                                String idempotencyKey, String returnUrl, String connectedAccountId) {
                        this(paymentId, orderId, userId, merchantId, paymentMethodToken, amount, currency,
                                        idempotencyKey, returnUrl, connectedAccountId, true);
                }
        }

        record Authorization(
                        boolean captured,
                        String transactionNo,
                        String authUrl,
                        String declineCode,
                        String declineReason,
                        String clientSecret,
                        String connectedAccountId) {

                public Authorization(boolean captured, String transactionNo, String authUrl,
                                String declineCode, String declineReason) {
                        this(captured, transactionNo, authUrl, declineCode, declineReason, null, null);
                }

                public Authorization(boolean captured, String transactionNo, String authUrl,
                                String declineCode, String declineReason, String clientSecret) {
                        this(captured, transactionNo, authUrl, declineCode, declineReason, clientSecret, null);
                }
        }

        record ProviderStatus(
                        String status,
                        BigDecimal amount,
                        String currency,
                        String transactionNo,
                        String errorCode,
                        String errorReason) {
        }

        default ProviderStatus fetchStatus(String transactionNo) {
                return null;
        }

        // Stops an in-flight authorization so a later completion cannot capture.
        // Returns {@code true} when the provider confirms it is no longer payable.
        default boolean cancel(String transactionNo) {
                return false;
        }

        // Whether {@link #cancel(String)} can stop an in-flight authorization.
        default boolean supportsCancellation() {
                return false;
        }

        // Whether this gateway participates in the pending-payment timeout sweep.
        default boolean supportsTimeout() {
                return false;
        }

        // Local expiry window for gateways without a cancel API. The payment is
        // failed only after this window plus the scheduler's safety margin.
        default java.time.Duration localExpiryWindow() {
                return null;
        }

        record RefundRequest(
                        String paymentId,
                        String transactionNo,
                        BigDecimal amount,
                        String currency,
                        String reason,
                        String idempotencyKey,
                        java.time.Instant transactionDate) {

                public RefundRequest(
                                String paymentId,
                                String transactionNo,
                                BigDecimal amount,
                                String currency,
                                String reason,
                                String idempotencyKey) {
                        this(paymentId, transactionNo, amount, currency, reason, idempotencyKey, null);
                }
        }

        record Refund(boolean accepted, String refundTransactionNo, String declineReason) {
        }

        record WebhookEvent(
                        String type,
                        String paymentId,
                        String transactionNo,
                        BigDecimal amount,
                        String currency,
                        boolean success,
                        String errorCode,
                        String errorReason) {
        }
}
