package com.contentanalytics.service.payment;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Payment gateway abstraction.
 *
 * Today Paystack is the only implementation. The interface exists so the
 * checkout flow ({@code PaymentService}) never touches provider HTTP details
 * directly - a second provider later is a new class, not a rewrite. The test
 * suite also implements this interface with a scripted stub (no network), so
 * the money-safety rules are asserted without calling Paystack.
 *
 * Implementations must never grant credits themselves - they report what the
 * provider said, and {@code PaymentService} decides what to persist.
 */
public interface PaymentProvider {

    /** Stable name stored on {@code payment_transactions.provider}. */
    String getName();

    /**
     * Create a checkout on the provider side.
     *
     * @param email       payer email (Paystack requires it)
     * @param amountCents amount in USD cents (USD x 100)
     * @param reference   our unique reference, sent to the provider as-is
     * @param callbackUrl where the provider sends the browser after payment
     * (UX only - never trusted for crediting)
     * @return provider checkout URL + access code for the response DTO
     */
    InitializeResult initialize(String email, int amountCents, String reference, String callbackUrl);

    /**
     * Server-side re-query of a transaction. Called by the webhook handler,
     * the browser-callback fallback and the reconciler - the webhook body and
     * the browser are never trusted on their own.
     *
     * @param reference our reference echoed back by the provider
     * @return authoritative status, currency and paid amount
     */
    VerifyResult verify(String reference);

    /**
     * Verify the webhook signature using the provider secret.
     *
     * @param rawBody  exact request bytes as received
     * @param signature value of the provider signature header
     * @return true when the payload genuinely came from the provider
     */
    boolean verifyWebhookSignature(byte[] rawBody, String signature);

    /**
     * Convenience overload for callers that already hold a String (e.g. unit tests).
     * Production must use the byte[] overload so the HMAC covers the exact octets
     * received from the provider.
     */
    default boolean verifyWebhookSignature(String rawBody, String signature) {
        return verifyWebhookSignature(
                rawBody == null ? new byte[0] : rawBody.getBytes(StandardCharsets.UTF_8), signature);
    }

    /**
     * Extract our reference from a webhook payload. Empty when the event is
     * not a charge event we act on.
     */
    java.util.Optional<String> extractReference(Map<String, Object> payload);

    /**
     * Whether the configured credentials are sandbox credentials. The SPA uses
     * this to tell testers that no real money moves. Default keeps scripted
     * test doubles simple.
     */
    default boolean isTestMode() {
        return false;
    }

    record InitializeResult(String checkoutUrl, String accessCode) {}

    /**
     * Authoritative answer from {@link #verify(String)}.
     *
     * @param paid        true only for a successful charge in the configured currency
     * @param amountCents amount reported by the provider, in its minor unit
     * @param paidAt      provider settlement timestamp, when available
     * @param status      raw provider status (success/pending/failed/abandoned/unknown)
     * @param currency    raw provider currency, used to detect wrong-currency charges
     */
    record VerifyResult(boolean paid, int amountCents, String paidAt,
                        String status, String currency) {

        /** Backwards-compatible constructor for scripted test doubles. */
        public VerifyResult(boolean paid, int amountCents, String paidAt) {
            this(paid, amountCents, paidAt, paid ? "success" : "pending", null);
        }
    }
}

