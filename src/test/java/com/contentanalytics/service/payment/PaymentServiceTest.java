package com.contentanalytics.service.payment;

import com.contentanalytics.entity.*;
import com.contentanalytics.repository.CreditTransactionRepository;
import com.contentanalytics.repository.PaymentTransactionRepository;
import com.contentanalytics.repository.SubscriptionRepository;
import com.contentanalytics.repository.UserRepository;
import com.contentanalytics.scheduler.PaymentReconciliationScheduler;
import com.contentanalytics.service.CreditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Money-safety suite: the rules that stop free credits, double credits, and
 * forged webhooks. A stub provider stands in for Paystack (no network), so
 * these assert OUR logic: idempotency, amount matching, signature gating.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Payments (Paystack flow, stubbed provider)")
class PaymentServiceTest {

    private static final String MARKER = "pay-test";

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentTransactionRepository paymentRepository;

    @Autowired
    private CreditTransactionRepository creditTransactionRepository;

    @Autowired
    private SubscriptionRepository subscriptionRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private CreditService creditService;

    @Autowired
    private PaymentReconciliationScheduler reconciler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private StubProvider stub;

    @BeforeEach
    void setUp() {
        stub = new StubProvider();
        ReflectionTestUtils.setField(paymentService, "paystack", stub);

        // Cleanup order matters (FK): payments and ledger rows first, then
        // subscriptions, then users. References are random UUIDs so cleanup is
        // scoped by joining back to our MARKER users, not by reference text.
        var ours = userRepository.findAll().stream()
                .filter(u -> u.getEmail() != null && u.getEmail().contains(MARKER))
                .map(com.contentanalytics.entity.User::getId)
                .collect(java.util.stream.Collectors.toSet());
        paymentRepository.findAll().stream()
                .filter(t -> t.getUser() != null && ours.contains(t.getUser().getId()))
                .forEach(paymentRepository::delete);
        creditTransactionRepository.findAll().stream()
                .filter(t -> t.getUser() != null && ours.contains(t.getUser().getId()))
                .forEach(creditTransactionRepository::delete);
        subscriptionRepository.findAll().stream()
                .filter(s -> s.getUser() != null && ours.contains(s.getUser().getId()))
                .forEach(subscriptionRepository::delete);
        userRepository.findAll().stream()
                .filter(u -> ours.contains(u.getId()))
                .forEach(userRepository::delete);
    }

    // ------------------------------------------------------------------
    // Initialize
    // ------------------------------------------------------------------

    @Test
    @DisplayName("initialize creates a PENDING row before any money moves")
    void initializeCreatesPendingRow() {
        User user = user(MARKER + "-init@example.com");

        PaymentTransaction tx = seedPending(user, 50);

        assertThat(tx.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(tx.getAmountCents()).isEqualTo(800);
        assertThat(tx.getCredits()).isEqualTo(50);
        assertThat(tx.getCheckoutUrl()).contains("paystack.test");
    }

    @Test
    @DisplayName("unknown credit pack is rejected - clients cannot invent prices")
    void unknownPackIsRejected() {
        User user = user(MARKER + "-pack@example.com");

        assertThatThrownBy(() -> paymentService.initializeCheckout(user.getId(), 999))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown credit pack");
    }
    // ------------------------------------------------------------------
    // Webhook: the only path that grants credits
    // ------------------------------------------------------------------

    @Test
    @DisplayName("verified webhook credits the account exactly once, even delivered twice")
    void verifiedWebhookIsIdempotent() {
        User user = user(MARKER + "-idem@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        int before = balance(user);

        stub.paid = true;
        stub.paidAmountCents = 200;

        Optional<String> first = paymentService.handleWebhook(
                webhookBody(tx.getReference()), "stub-signature");
        Optional<String> second = paymentService.handleWebhook(
                webhookBody(tx.getReference()), "stub-signature");

        assertThat(first).hasValue(tx.getReference());
        assertThat(second).hasValue(tx.getReference());
        assertThat(balance(user)).isEqualTo(before + 10);
        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.SUCCESS));
    }

    @Test
    @DisplayName("webhook with a bad signature grants nothing")
    void badSignatureGrantsNothing() {
        User user = user(MARKER + "-forged@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        int before = balance(user);
        stub.paid = true;
        stub.paidAmountCents = 200;

        Optional<String> applied = paymentService.handleWebhook(
                webhookBody(tx.getReference()), "attacker-signature");

        assertThat(applied).isEmpty();
        assertThat(balance(user)).isEqualTo(before);
        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.PENDING));
    }

    @Test
    @DisplayName("amount mismatch fails the transaction instead of crediting")
    void amountMismatchFails() {
        User user = user(MARKER + "-tamper@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = true;
        stub.paidAmountCents = 1; // attacker edited the amount somewhere

        paymentService.handleWebhook(webhookBody(tx.getReference()), "stub-signature");

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.FAILED));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    @Test
    @DisplayName("wrong-currency success fails instead of crediting")
    void currencyMismatchFails() {
        User user = user(MARKER + "-currency@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = true;
        stub.paidAmountCents = 200;
        stub.currency = "NGN"; // test profile charges USD

        paymentService.handleWebhook(webhookBody(tx.getReference()), "stub-signature");

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.FAILED));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    @Test
    @DisplayName("unpaid re-query keeps the transaction PENDING for a later retry")
    void unpaidRequeryFails() {
        User user = user(MARKER + "-unpaid@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = false;

        paymentService.handleWebhook(webhookBody(tx.getReference()), "stub-signature");

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.PENDING));
    }

    @Test
    @DisplayName("provider outage throws and leaves the payment retryable")
    void providerOutageKeepsPaymentPending() {
        User user = user(MARKER + "-outage@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.verifyUnavailable = true;

        assertThatThrownBy(() -> paymentService.handleWebhook(
                webhookBody(tx.getReference()), "stub-signature"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("provider unavailable");

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.PENDING));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    @Test
    @DisplayName("webhook for an unknown reference is ignored")
    void unknownReferenceIgnored() {
        stub.paid = true;
        stub.paidAmountCents = 200;

        Optional<String> applied = paymentService.handleWebhook(
                webhookBody("ca-" + MARKER + "-nope"), "stub-signature");

        assertThat(applied).isEmpty();
    }

    @Test
    @DisplayName("charge.failed webhook settles FAILED instead of hanging PENDING")
    void failedWebhookIsTerminal() {
        User user = user(MARKER + "-failed-event@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = false;
        stub.status = "failed";

        Optional<String> applied = paymentService.handleWebhook(
                webhookBody(tx.getReference(), "charge.failed"), "stub-signature");

        assertThat(applied).hasValue(tx.getReference());
        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.FAILED));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    // ------------------------------------------------------------------
    // Reconciler: missed webhook/callback must not strand a paid charge
    // ------------------------------------------------------------------

    @Test
    @DisplayName("reconciler credits a paid checkout whose webhook/callback was missed")
    void reconcilerCreditsMissedWebhook() {
        User user = user(MARKER + "-reconcile@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        int before = balance(user);
        stub.paid = true;
        stub.paidAmountCents = 200;

        reconciler.reconcilePendingPayments();

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.SUCCESS));
        assertThat(balance(user)).isEqualTo(before + 10);
    }

    @Test
    @DisplayName("reconciler settles an explicit provider failure with no credits")
    void reconcilerSettlesExplicitFailure() {
        User user = user(MARKER + "-reconcile-failed@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = false;
        stub.status = "failed";

        reconciler.reconcilePendingPayments();

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.FAILED));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    @Test
    @DisplayName("reconciler ages out a checkout that never confirmed")
    void reconcilerAbandonsOldCheckout() {
        User user = user(MARKER + "-stale@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        stub.paid = false;
        jdbcTemplate.update(
                "UPDATE payment_transactions SET created_at = ? WHERE reference = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(200)), tx.getReference());

        reconciler.reconcilePendingPayments();

        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.ABANDONED));
        assertThat(ledgerCount(user, CreditTransactionType.PURCHASE)).isZero();
    }

    @Test
    @DisplayName("a late verified webhook can still settle an ABANDONED checkout")
    void lateWebhookSettlesAbandonedCheckout() {
        User user = user(MARKER + "-late@example.com");
        PaymentTransaction tx = seedPending(user, 10);
        int before = balance(user);
        stub.paid = false;
        paymentService.markAbandoned(tx.getReference());

        stub.paid = true;
        stub.paidAmountCents = 200;
        Optional<String> applied = paymentService.handleWebhook(
                webhookBody(tx.getReference()), "stub-signature");

        assertThat(applied).hasValue(tx.getReference());
        assertThat(paymentRepository.findByReference(tx.getReference()))
                .hasValueSatisfying(t -> assertThat(t.getStatus()).isEqualTo(PaymentStatus.SUCCESS));
        assertThat(balance(user)).isEqualTo(before + 10);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private User user(String email) {
        String base = email.substring(0, email.indexOf("@"));
        return userRepository.save(User.builder()
                .username(base)
.email(email)
.password("$2a$12$abcdefghijklmnopqrstuvABCDEFGHIJKLMNOPQRSTUV1234567890ab")
.role(UserRole.USER)
.status(UserStatus.ACTIVE)
.tokenVersion(1)
.emailVerified(true)
.provider(AuthProvider.LOCAL)
.createdAt(LocalDateTime.now())
.updatedAt(LocalDateTime.now())
.build());
    }

    private PaymentTransaction seedPending(User user, int credits) {
        stub.nextCheckoutUrl = "https://paystack.test/pay/" + MARKER;
        return paymentService.initializeCheckout(user.getId(), credits);
    }

    private String webhookBody(String reference) {
        return webhookBody(reference, "charge.success");
    }

    private String webhookBody(String reference, String event) {
        return "{\"event\":\"" + event + "\",\"data\":{\"reference\":\"" + reference + "\"}}";
    }

    private int balance(User user) {
        return creditService.getSubscription(user.getId()).getAvailableCredits();
    }

    private long ledgerCount(User user, CreditTransactionType type) {
        return creditTransactionRepository.findByUserIdAndType(user.getId(), type).size();
    }

    /** Stub Paystack: no network, behavior scripted per test via fields. */
    static class StubProvider extends PaystackProvider {
        boolean paid;
        int paidAmountCents;
        boolean verifyUnavailable;
        String status;
        String currency = "USD"; // application-test.properties pins USD packs
        String nextCheckoutUrl = "https://paystack.test/pay/x";

        public String getName() { return "STUB"; }

        @Override
        public boolean isConfigured() { return true; }

        public InitializeResult initialize(String email, int amountCents, String reference, String callbackUrl) {
            return new InitializeResult(nextCheckoutUrl, "stub-access");
        }

        public VerifyResult verify(String reference) {
            if (verifyUnavailable) {
                throw new IllegalStateException("payment provider unavailable (503)");
            }
            String resultStatus = status != null ? status : (paid ? "success" : "pending");
            return new VerifyResult(paid, paidAmountCents, "2026-01-01T00:00:00Z",
                    resultStatus, paid ? currency : null);
        }

        @Override
        public boolean verifyWebhookSignature(byte[] rawBody, String signature) {
            return "stub-signature".equals(signature);
        }

        @Override
        public java.util.Optional<String> extractReference(java.util.Map<String, Object> payload) {
            Object event = payload.get("event");
            boolean chargeEvent = "charge.success".equals(event)
                    || "charge.failed".equals(event)
                    || "charge.abandoned".equals(event);
            if (!chargeEvent) {
                return java.util.Optional.empty();
            }
            Object data = payload.get("data");
            if (data instanceof java.util.Map<?, ?> dataMap) {
                Object ref = dataMap.get("reference");
                if (ref != null && !ref.toString().isBlank()) {
                    return java.util.Optional.of(ref.toString());
                }
            }
            return java.util.Optional.empty();
        }
    }
}
