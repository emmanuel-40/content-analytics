package com.contentanalytics.scheduler;

import com.contentanalytics.entity.PaymentStatus;
import com.contentanalytics.entity.PaymentTransaction;
import com.contentanalytics.repository.PaymentTransactionRepository;
import com.contentanalytics.service.payment.PaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Self-heals the payment path when the provider webhook or the browser
 * callback is missed.
 *
 * The webhook remains the primary signal, but a successful charge must never
 * depend on the user's browser surviving a redirect. This job re-queries
 * Paystack for recent PENDING checkouts through the exact same verified path
 * used by the webhook, so it cannot be fooled by a forged response and cannot
 * credit twice. Explicit failures are settled immediately; checkouts that
 * never confirm are aged out to ABANDONED instead of hanging forever.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentReconciliationScheduler {

    private final PaymentTransactionRepository paymentRepository;
    private final PaymentService paymentService;

    @Value("${app.payments.reconciliation.enabled:true}")
    private boolean enabled;

    /** How long a PENDING checkout may be actively re-queried. */
    @Value("${app.payments.reconciliation.verify-window-minutes:120}")
    private int verifyWindowMinutes;

    /** After this age, stop actively checking and mark an unconfirmed checkout ABANDONED. */
    @Value("${app.payments.reconciliation.abandon-after-minutes:180}")
    private int abandonAfterMinutes;

    @Value("${app.payments.reconciliation.batch-size:50}")
    private int batchSize;

    @Scheduled(initialDelayString = "${app.payments.reconciliation.initial-delay-ms:30000}",
            fixedDelayString = "${app.payments.reconciliation.interval-ms:120000}")
    public void reconcilePendingPayments() {
        if (!enabled) {
            return;
        }
        if (!paymentService.isConfigured()) {
            log.debug("Payment reconciliation skipped: Paystack is not configured");
            return;
        }

        int size = Math.max(1, Math.min(batchSize, 200));
        int verifyWindow = Math.max(1, verifyWindowMinutes);
        int abandonAfter = Math.max(verifyWindow + 1, abandonAfterMinutes);
        LocalDateTime now = LocalDateTime.now();
        PageRequest page = PageRequest.of(0, size);

        // Age out first, so an old row cannot consume a verification slot.
        List<PaymentTransaction> stale = paymentRepository
                .findByStatusAndCreatedAtBeforeOrderByCreatedAtAsc(
                        PaymentStatus.PENDING, now.minusMinutes(abandonAfter), page);
        for (PaymentTransaction tx : stale) {
            paymentService.markAbandoned(tx.getReference());
        }

        List<PaymentTransaction> recent = paymentRepository
                .findByStatusAndCreatedAtAfterAndCheckoutUrlNotNullOrderByCreatedAtAsc(
                        PaymentStatus.PENDING, now.minusMinutes(verifyWindow), page);
        if (recent.isEmpty()) {
            return;
        }

        log.debug("Payment reconciler re-querying {} pending checkout(s)", recent.size());
        for (PaymentTransaction tx : recent) {
            try {
                paymentService.applyVerifiedPayment(tx.getReference(), "reconciler");
            } catch (RuntimeException e) {
                // One bad/provider-unavailable row must not block the rest of
                // the batch. The row stays PENDING for the next pass.
                log.warn("Payment reconciliation failed for {}: {}",
                        tx.getReference(), e.getMessage());
            }
        }
    }
}
