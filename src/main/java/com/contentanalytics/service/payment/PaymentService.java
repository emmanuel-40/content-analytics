package com.contentanalytics.service.payment;

import com.contentanalytics.entity.*;
import com.contentanalytics.repository.PaymentTransactionRepository;
import com.contentanalytics.repository.UserRepository;
import com.contentanalytics.service.CreditService;
import com.contentanalytics.service.WebhookIdempotencyService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Checkout orchestration: initialize, webhook, browser fallback, history.
 *
 * Invariants:
 *
 *   The PENDING payment row is committed before calling the provider,
 * so a webhook that beats our HTTP response can still find it.
 * Webhook dedupe is claimed only after HMAC verification, and is
 * released for every outcome that should be retried.
 * Credits move only inside {@link #applyVerifiedPayment}, after a
 * server-side re-query and an exact amount check. The webhook is the
 * primary signal; the browser callback and the scheduled reconciler use
 * the same verified path, so a missed webhook cannot strand a paid charge.
 * Explicit provider failures are terminal; transient/outage states stay
 * PENDING and are retried instead of silently disappearing.
 * */
@Service
@Slf4j
public class PaymentService {

    /**
     * Charge currency sent to Paystack and reported to the SPA. NGN works on
     * every Nigerian account; USD must be enabled by Paystack first. Change it
     * with {@code PAYMENTS_CURRENCY} - the matching price list below is picked
     * automatically.
     */
    @Value("${app.payments.currency:NGN}")
    private String currency;

    /** Price lists in each currency's minor unit (kobo/cents). */
    @Value("#{${app.payments.packs.NGN:{10:200000,50:800000,120:1600000}}}")
    private Map<Integer, Integer> ngnPacks;

    @Value("#{${app.payments.packs.USD:{10:200,50:800,120:1600}}}")
    private Map<Integer, Integer> usdPacks;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> WEBHOOK_PAYLOAD_TYPE =
            new TypeReference<Map<String, Object>>() { };

    private final PaymentTransactionRepository paymentRepository;
    private final UserRepository userRepository;
    private final CreditService creditService;
    private final PaystackProvider paystack;
    private final WebhookIdempotencyService webhookIdempotency;
    private final TransactionTemplate transactionTemplate;

    @Value("${app.payments.callback-url:http://localhost:3000/payment/callback}")
    private String callbackUrl;

    public PaymentService(PaymentTransactionRepository paymentRepository,
                          UserRepository userRepository,
                          CreditService creditService,
                          PaystackProvider paystack,
                          WebhookIdempotencyService webhookIdempotency,
                          PlatformTransactionManager transactionManager) {
        this.paymentRepository = paymentRepository;
        this.userRepository = userRepository;
        this.creditService = creditService;
        this.paystack = paystack;
        this.webhookIdempotency = webhookIdempotency;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ------------------------------------------------------------------
    // Initialize
    // ------------------------------------------------------------------

    /**
     * Start a checkout: validate the pack, commit a PENDING row, then ask
     * the provider for a checkout URL outside any transaction.
     */
    public PaymentTransaction initializeCheckout(UUID userId, int credits) {
        Map<Integer, Integer> packs = getCreditPacks();
        Integer amountCents = packs.get(credits);
        if (amountCents == null) {
            throw new IllegalArgumentException(
                    "Unknown credit pack '" + credits + "'. Available: " + packs.keySet());
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        String reference = "ca-" + UUID.randomUUID();
        PaymentProvider provider = paystack;

        PaymentTransaction tx = PaymentTransaction.builder()
                .user(user)
                .reference(reference)
                .provider(provider.getName())
                .amountCents(amountCents)
                .credits(credits)
                .status(PaymentStatus.PENDING)
                .build();

        // 1. Durably persist the PENDING row BEFORE the provider knows the reference.
        PaymentTransaction pending = transactionTemplate.execute(status ->
                paymentRepository.saveAndFlush(tx));
        if (pending == null) {
            throw new IllegalStateException("Failed to persist pending payment");
        }

        // 2. External HTTP call with no DB connection or row lock held.
        PaymentProvider.InitializeResult checkout =
                provider.initialize(user.getEmail(), amountCents, reference, callbackUrl);

        // 3. Short transaction to store the resulting checkout URL.
        PaymentTransaction result = transactionTemplate.execute(status -> {
            PaymentTransaction stored = paymentRepository.findById(pending.getId())
                    .orElseThrow(() -> new IllegalStateException("Payment row disappeared"));
            stored.setCheckoutUrl(checkout.checkoutUrl());
            return paymentRepository.save(stored);
        });

        log.info("Checkout {} opened for user {} ({} credits, {} {} minor units)",
                reference, userId, credits, amountCents, getCurrency());
        return result;
    }

    // ------------------------------------------------------------------
    // Webhook
    // ------------------------------------------------------------------

    /** String overload kept for callers/tests that already hold a decoded body. */
    public Optional<String> handleWebhook(String rawBody, String signature) {
        return handleWebhook(rawBody == null ? new byte[0]
                : rawBody.getBytes(StandardCharsets.UTF_8), signature);
    }

    /**
     * Apply a provider webhook. Safe to call repeatedly and safe to call with
     * forged bodies: HMAC is checked first, the dedupe claim is taken second,
     * and the claim is released for every non-crediting outcome.
     *
     * @param rawBody exact request bytes (HMAC covers these, not re-serialized JSON)
     * @return the reference when the event reached a terminal outcome (paid or
     *         explicitly failed), or empty when it should be ignored/retried
     */
    public Optional<String> handleWebhook(byte[] rawBody, String signature) {
        PaymentProvider provider = paystack;

        // HMAC FIRST. Nothing derived from the body is trusted before this line.
        if (!provider.verifyWebhookSignature(rawBody, signature)) {
            log.warn("Rejected webhook with bad signature (provider {})", provider.getName());
            return Optional.empty();
        }

        Map<String, Object> payload;
        try {
            payload = MAPPER.readValue(rawBody, WEBHOOK_PAYLOAD_TYPE);
        } catch (Exception e) {
            log.warn("Rejected unparseable webhook body", e);
            return Optional.empty();
        }

        Optional<String> ref = provider.extractReference(payload);
        if (ref.isEmpty()) {
            return Optional.empty(); // not a charge event we act on
        }

        String reference = ref.get();
        if (!claimWebhook(reference)) {
            log.info("Duplicate webhook delivery for {} - acknowledging without re-applying", reference);
            return Optional.of(reference);
        }

        try {
            Optional<String> applied = applyVerifiedPayment(reference, new String(rawBody, StandardCharsets.UTF_8));
            if (applied.isPresent()) {
                // applyVerifiedPayment commits its own transaction before returning.
                // Burn the dedupe key only after a terminal outcome (credited or
                // explicitly failed) has been committed.
                markWebhookProcessed(reference);
            } else {
                // Unknown reference (e.g. webhook beat the PENDING commit),
                // still pending at the provider, or provider outage: release the
                // claim so a later webhook/reconciler pass can succeed.
                releaseWebhook(reference);
            }
            return applied;
        } catch (RuntimeException e) {
            releaseWebhook(reference);
            throw e;
        }
    }

    /** Best-effort Redis claim; the DB status guard remains the source of truth. */
    private boolean claimWebhook(String reference) {
        try {
            return !webhookIdempotency.isDuplicate("paystack", reference);
        } catch (RuntimeException e) {
            log.warn("Webhook dedupe store unavailable - relying on the DB status guard: {}", e.getMessage());
            return true;
        }
    }

    private void markWebhookProcessed(String reference) {
        try {
            webhookIdempotency.markProcessed("paystack", reference);
        } catch (RuntimeException e) {
            log.warn("Could not mark webhook processed (DB guard still applies): {}", e.getMessage());
        }
    }

    private void releaseWebhook(String reference) {
        try {
            webhookIdempotency.clear("paystack", reference);
        } catch (RuntimeException e) {
            log.warn("Could not release webhook claim: {}", e.getMessage());
        }
    }

    /**
     * Re-query the provider, then settle exactly once.
     *
     * The provider HTTP call is deliberately OUTSIDE the transaction: a slow
     * Paystack response must not hold a DB connection or a pessimistic row lock.
     * Settlement still serialises through a short REQUIRES_NEW transaction and
     * the status guard, so concurrent webhook + browser + reconciler calls
     * cannot credit twice.
     *
     * @return present for a terminal outcome (credited or explicitly failed),
     *         empty when the caller should retry later
     */
    public Optional<String> applyVerifiedPayment(String reference, String rawWebhook) {
        // 5xx/unreachable throws here; the payment stays PENDING and the caller
        // releases the webhook claim so Paystack's retry can try again.
        PaymentProvider.VerifyResult confirmed = paystack.verify(reference);

        Optional<String> result = transactionTemplate.execute(status ->
                applyConfirmedPayment(reference, confirmed, rawWebhook));
        return result == null ? Optional.empty() : result;
    }

    /** Runs inside {@link #transactionTemplate} with the payment row locked. */
    private Optional<String> applyConfirmedPayment(String reference,
                                                   PaymentProvider.VerifyResult confirmed,
                                                   String rawWebhook) {
        PaymentTransaction tx = paymentRepository.findByReferenceForUpdate(reference).orElse(null);
        if (tx == null) {
            log.warn("Verification for unknown reference {} - leaving claim open for retry", reference);
            return Optional.empty();
        }

        String storedRaw = storeRawWebhook(rawWebhook, tx.getRawWebhook());
        String status = confirmed.status() == null ? "" : confirmed.status().trim().toLowerCase(Locale.ROOT);

        if (tx.getStatus() == PaymentStatus.SUCCESS) {
            log.info("Duplicate reconciliation for {} - already credited, ignoring", reference);
            return Optional.of(reference);
        }
        if (tx.getStatus() == PaymentStatus.FAILED) {
            log.debug("Reference {} is terminally FAILED - ignoring", reference);
            return Optional.of(reference);
        }
        // ABANDONED only means we stopped actively checking. A late verified
        // success (e.g. a slow bank transfer) must still settle; unconfirmed
        // activity leaves the row ABANDONED.
        if (tx.getStatus() == PaymentStatus.ABANDONED && !confirmed.paid()) {
            log.debug("Reference {} remains ABANDONED - provider has not confirmed payment", reference);
            return Optional.of(reference);
        }

        // A "success" in the wrong currency is worse than a retry: refusing to
        // credit is cheap, crediting the wrong settlement is not.
        String providerCurrency = confirmed.currency();
        if ("success".equals(status) && providerCurrency != null && !providerCurrency.isBlank()
                && !getCurrency().equalsIgnoreCase(providerCurrency)) {
            tx.setStatus(PaymentStatus.FAILED);
            tx.setRawWebhook(storedRaw);
            paymentRepository.save(tx);
            log.error("Currency mismatch on {}: expected {}, provider settled in {}",
                    reference, getCurrency(), providerCurrency);
            return Optional.of(reference);
        }

        // Paystack can tell us definitively that a charge failed or was
        // abandoned. That is terminal: stop checking it and show the truth.
        if ("failed".equals(status) || "abandoned".equals(status)) {
            tx.setStatus("abandoned".equals(status)
                    ? PaymentStatus.ABANDONED : PaymentStatus.FAILED);
            tx.setRawWebhook(storedRaw);
            paymentRepository.save(tx);
            log.warn("Provider reports {} as {} - no credits granted", reference, status);
            return Optional.of(reference);
        }

        if (!confirmed.paid()) {
            // 4xx/unknown, still processing, or success with missing currency.
            // None of these prove the customer will never pay, so keep the row
            // PENDING and let a later webhook/reconciler pass settle it.
            tx.setRawWebhook(storedRaw);
            paymentRepository.save(tx);
            log.warn("Provider re-query says {} is '{}' (paid={}) - keeping PENDING for retry",
                    reference, status, confirmed.paid());
            return Optional.empty();
        }

        if (confirmed.amountCents() != tx.getAmountCents()) {
            tx.setStatus(PaymentStatus.FAILED);
            tx.setRawWebhook(storedRaw);
            paymentRepository.save(tx);
            log.error("Amount mismatch on {}: expected {} {} minor units, provider says {}",
                    reference, tx.getAmountCents(), getCurrency(), confirmed.amountCents());
            return Optional.of(reference);
        }

        // Idempotent at the ledger: same reference never grants credits twice.
        creditService.purchaseCredits(tx.getUser().getId(), tx.getCredits(), reference);
        tx.setStatus(PaymentStatus.SUCCESS);
        tx.setPaidAt(LocalDateTime.now());
        tx.setRawWebhook(storedRaw);
        paymentRepository.save(tx);

        log.info("Credited {} credits to user {} for payment {}",
                tx.getCredits(), tx.getUser().getId(), reference);
        return Optional.of(reference);
    }

    /**
     * Age out a checkout that the provider never confirmed. Used by the
     * reconciler only after a bounded verification window, so a delayed bank
     * transfer is not written off prematurely.
     */
    public boolean markAbandoned(String reference) {
        Boolean changed = transactionTemplate.execute(status -> {
            PaymentTransaction tx = paymentRepository.findByReferenceForUpdate(reference).orElse(null);
            if (tx == null || tx.getStatus() != PaymentStatus.PENDING) {
                return false;
            }
            tx.setStatus(PaymentStatus.ABANDONED);
            paymentRepository.save(tx);
            log.info("Aged out unconfirmed payment {} as ABANDONED", reference);
            return true;
        });
        return Boolean.TRUE.equals(changed);
    }

    /** Keep real webhook JSON for disputes; never overwrite it with a marker. */
    private String storeRawWebhook(String incoming, String existing) {
        if (incoming == null || incoming.isBlank()) {
            return existing;
        }
        String trimmed = incoming.trim();
        return trimmed.startsWith("{") || trimmed.startsWith("[") ? incoming : existing;
    }

    // ------------------------------------------------------------------
    // Browser callback reconciliation + history
    // ------------------------------------------------------------------

    public PaymentTransaction verifyAndApply(String reference) {
        return verifyAndApply(reference, null);
    }

    /**
     * Reconcile after the browser returns from the provider page. The optional
     * currentUserId is enforced by the controller so one user cannot inspect
     * another user's checkout details by guessing a reference.
     */
    public PaymentTransaction verifyAndApply(String reference, UUID currentUserId) {
        PaymentTransaction tx = paymentRepository.findByReference(reference)
                .orElseThrow(() -> new IllegalArgumentException("Unknown payment reference"));
        if (currentUserId != null && !tx.getUser().getId().equals(currentUserId)) {
            throw new IllegalArgumentException("Payment reference does not belong to the current user");
        }
        applyVerifiedPayment(reference, "browser-callback");
        return paymentRepository.findByReference(reference)
                .orElseThrow(() -> new IllegalArgumentException("Unknown payment reference"));
    }

    @Transactional(readOnly = true)
    public java.util.List<PaymentTransaction> history(UUID userId) {
        return paymentRepository.findByUserIdOrderByCreatedAtDesc(userId);
    }

    /** ISO currency code currently charged, upper-case. */
    public String getCurrency() {
        return currency == null || currency.isBlank()
                ? "NGN"
                : currency.trim().toUpperCase(Locale.ROOT);
    }

    /** Pack -> price in the active currency's minor unit, smallest pack first. */
    public Map<Integer, Integer> getCreditPacks() {
        Map<Integer, Integer> configured = "USD".equals(getCurrency()) ? usdPacks : ngnPacks;
        if (configured == null || configured.isEmpty()) {
            throw new IllegalStateException("No credit packs configured for " + getCurrency());
        }
        return configured.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                        (left, right) -> left, LinkedHashMap::new));
    }

    public boolean isConfigured() {
        return paystack.isConfigured();
    }

    /** Exposed to the SPA so sandbox checkouts can say "no real money moves". */
    public boolean isTestMode() {
        return paystack.isTestMode();
    }
}
