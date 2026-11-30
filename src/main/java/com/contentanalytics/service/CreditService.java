package com.contentanalytics.service;

import com.contentanalytics.dto.CreditTransactionDto;
import com.contentanalytics.dto.SubscriptionDto;
import com.contentanalytics.entity.*;
import com.contentanalytics.exception.InsufficientCreditsException;
import com.contentanalytics.repository.CreditTransactionRepository;
import com.contentanalytics.repository.SubscriptionRepository;
import com.contentanalytics.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Credit accounting for the freemium model.
 *
 * Every balance change writes an immutable ledger row so a user's credit history can be
 * reconstructed and audited. Deductions take a pessimistic row lock on the subscription to
 * stop two concurrent analyses from both spending the same final credit.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CreditService {

    private final SubscriptionRepository subscriptionRepository;
    private final CreditTransactionRepository creditTransactionRepository;
    private final UserRepository userRepository;

    /**
     * Injectable time source. Spring supplies {@link Clock#systemUTC()} in production; tests
     * swap in {@link Clock#fixed} so period boundaries ({@code now}, {@code now + 30d}) are exact
     * and never race the wall clock.
     */
    private final Clock clock;

    /**
     * Optional in unit tests (which construct this service directly). In the
     * application Spring supplies it, allowing the free-subscription insert to
     * run in its own transaction so a unique-constraint race can be retried.
     */
    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    /**
     * Fetch (or lazily create) a user's subscription, rolling the period forward if elapsed.
     *
     * Uses {@code SELECT ... FOR UPDATE} so concurrent calls for the same user serialize
     * on the subscription row. If two requests both find no row, only one creates it;
     * the other hits the unique constraint on {@code user_id} and re-reads the existing row.
     */
    @Transactional
    public Subscription getOrCreateSubscription(UUID userId) {
        Subscription subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                .orElse(null);

        if (subscription == null) {
            createFreeSubscriptionIdempotent(userId);
            // Re-read in THIS transaction so the returned entity is managed and
            // the row is locked before any balance change.
            subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Subscription race: neither created nor found for user " + userId));
        }

        if (subscription.getStatus() == SubscriptionStatus.ACTIVE
                && subscription.getPeriodEnd().isBefore(LocalDateTime.now(clock))) {
            rollPeriod(subscription);
        }

        return subscription;
    }

    /**
     * Create the free subscription in a disposable REQUIRES_NEW transaction.
     * PostgreSQL aborts a transaction on a unique violation, so the recovery
     * re-read must happen in a fresh transaction — never after the violation
     * inside the caller's transaction.
     */
    private void createFreeSubscriptionIdempotent(UUID userId) {
        if (transactionManager == null) {
            // Unit tests without a Spring context: single-threaded convenience.
            createFreeSubscription(userId);
            return;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            template.executeWithoutResult(status -> createFreeSubscription(userId));
        } catch (DataIntegrityViolationException e) {
            log.debug("Concurrent subscription creation for user {} — reusing existing row", userId);
        }
    }

    private Subscription createFreeSubscription(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        // Read the clock exactly once so periodStart/periodEnd come from a single instant
        // (periodEnd is then precisely start + 30 days, never a couple of microseconds off).
        LocalDateTime now = LocalDateTime.now(clock);
        Subscription subscription = Subscription.builder()
                .user(user)
                .tier(SubscriptionTier.FREE)
                .monthlyCreditAllowance(SubscriptionTier.FREE.getMonthlyCredits())
                .creditsUsedThisPeriod(0)
                .purchasedCredits(0)
                .periodStart(now)
                .periodEnd(now.plusDays(30))
                .status(SubscriptionStatus.ACTIVE)
                .autoRenew(true)
                .build();

        // flush inside the REQUIRES_NEW block so a unique violation is caught
        // there and the caller's transaction is never marked rollback-only.
        Subscription saved = subscriptionRepository.saveAndFlush(subscription);

        recordTransaction(saved, SubscriptionTier.FREE.getMonthlyCredits(),
                CreditTransactionType.MONTHLY_ALLOCATION,
                "Welcome - free tier monthly allowance", null);

        log.info("Created FREE subscription for user: {}", userId);
        return saved;
    }

    /**
     * Roll the billing period: reset usage and re-grant the monthly allowance.
     * Purchased credits are preserved.
     */
    @Transactional
    public void rollPeriod(Subscription subscription) {
        if (subscription.getStatus() != SubscriptionStatus.ACTIVE) {
            log.debug("Skipping rollover for non-active subscription of user {}",
                    subscription.getUser().getId());
            return;
        }
        int allowance = subscription.getTier().getMonthlyCredits();

        log.info("Rolling credit period for user: {} (tier: {})", subscription.getUser().getId(),
                subscription.getTier());

        subscription.rollPeriod(allowance, LocalDateTime.now(clock));
        subscriptionRepository.save(subscription);

        recordTransaction(subscription, allowance, CreditTransactionType.MONTHLY_ALLOCATION,
                "Monthly credit allowance (" + subscription.getTier() + ")", null);
    }

    /**
     * Deduct credits inside the caller's transaction.
     *
     * Upload uses this method so the document row, the debit and the ledger entry commit or
     * roll back together. {@code MANDATORY} turns a missing transaction into a programming
     * error instead of a silently independent debit.
     *
     * @param documentId the document being analysed, stored on the ledger entry
     * @throws InsufficientCreditsException when the balance is too low
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void consumeCreditsForUpload(UUID userId, int amount, UUID documentId) {
        consumeCreditsInternal(userId, amount, documentId);
    }

    /**
     * Deduct credits in an independent transaction.
     *
     * Kept for callers that need the debit to survive a surrounding rollback. The upload
     * path deliberately does not use it: the debit must be atomic with the document insert.
     *
     * @param documentId the document being analysed, stored on the ledger entry
     * @throws InsufficientCreditsException when the balance is too low
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void consumeCredits(UUID userId, int amount, UUID documentId) {
        consumeCreditsInternal(userId, amount, documentId);
    }

    private void consumeCreditsInternal(UUID userId, int amount, UUID documentId) {
        // Lock the subscription row FIRST. Two duplicate uploads/workers for the same
        // document both reach this point; the row lock serialises them.
        Subscription subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                .orElse(null);
        if (subscription == null) {
            createFreeSubscriptionIdempotent(userId);
            subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Subscription race: neither created nor found for user " + userId));
        }

        // Re-check UNDER the lock: the pre-flight check alone is a TOCTOU.
        if (documentId != null
                && creditTransactionRepository.existsByReferenceIdAndType(
                        documentId.toString(), CreditTransactionType.AI_ANALYSIS)) {
            log.info("Credits already consumed for document {} — skipping debit", documentId);
            return;
        }

        if (subscription.getStatus() == SubscriptionStatus.ACTIVE
                && subscription.getPeriodEnd().isBefore(LocalDateTime.now(clock))) {
            rollPeriod(subscription);
        }

        int available = subscription.getAvailableCredits();

        if (available < amount) {
            log.warn("Insufficient credits for user {}: requested {}, available {}", userId, amount, available);
            throw new InsufficientCreditsException(
                    "Insufficient credits. Required: " + amount + ", available: " + available);
        }

        // Spend the expiring monthly allowance first so paid credits survive period rollover.
        int unusedMonthly = Math.max(
                subscription.getMonthlyCreditAllowance() - subscription.getCreditsUsedThisPeriod(), 0);
        int fromMonthly = Math.min(unusedMonthly, amount);
        int fromPurchased = amount - fromMonthly;
        subscription.setCreditsUsedThisPeriod(subscription.getCreditsUsedThisPeriod() + fromMonthly);
        subscription.setPurchasedCredits(subscription.getPurchasedCredits() - fromPurchased);

        subscriptionRepository.save(subscription);

        recordTransaction(subscription, -amount, CreditTransactionType.AI_ANALYSIS,
                "AI analysis", documentId != null ? documentId.toString() : null, fromMonthly);

        log.debug("Consumed {} credit(s) for user {} (monthly: {}, purchased: {}, remaining: {})",
                amount, userId, fromMonthly, fromPurchased, subscription.getAvailableCredits());
    }

    /**
     * Return the upload's credit when no usable AI result was produced or the job failed.
     * Idempotent per document: the subscription row lock plus the ledger reference make
     * duplicate worker deliveries safe.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void refundCredits(UUID userId, UUID documentId, int amount) {
        if (userId == null || documentId == null || amount <= 0) return;

        Subscription subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                .orElse(null);
        if (subscription == null) return;

        String reference = documentId.toString();
        Optional<CreditTransaction> charge = creditTransactionRepository
                .findByReferenceIdAndType(reference, CreditTransactionType.AI_ANALYSIS);
        if (charge.isEmpty()) return;
        if (creditTransactionRepository.existsByReferenceIdAndType(
                reference, CreditTransactionType.REFUND)) {
            log.info("Credit for document {} was already refunded", documentId);
            return;
        }

        // Restore the exact buckets used by the original charge. Legacy charges have no
        // bucket recorded; refund those to purchased credits so no allowance is over-granted.
        int fromMonthly = charge.get().getMonthlyCreditAmount() == null
                ? 0 : Math.min(charge.get().getMonthlyCreditAmount(), amount);
        int fromPurchased = amount - fromMonthly;
        subscription.setCreditsUsedThisPeriod(
                Math.max(0, subscription.getCreditsUsedThisPeriod() - fromMonthly));
        subscription.setPurchasedCredits(subscription.getPurchasedCredits() + fromPurchased);
        subscriptionRepository.save(subscription);

        recordTransaction(subscription, amount, CreditTransactionType.REFUND,
                "Refund: AI analysis unavailable", reference, fromMonthly);
        log.info("Refunded {} credit(s) for document {} (monthly: {}, purchased: {})",
                amount, documentId, fromMonthly, fromPurchased);
    }

    /**
     * Add purchased credits (pay-as-you-go). Purchased credits survive the monthly reset.
     *
     * Takes a pessimistic write lock on the subscription row so concurrent purchases
     * for the same user serialize. The DB unique index on
     * {@code credit_transactions(reference_id)} is the final dedupe guard.
     */
    @Transactional
    public SubscriptionDto purchaseCredits(UUID userId, int credits, String referenceId) {
        if (credits <= 0) {
            throw new IllegalArgumentException("Credit amount must be positive");
        }

        Subscription subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                .orElse(null);
        if (subscription == null) {
            createFreeSubscriptionIdempotent(userId);
            subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Subscription race: neither created nor found for user " + userId));
        }

        // Re-check under the lock. Same payment reference never credits twice.
        if (referenceId != null && !referenceId.isBlank()
                && creditTransactionRepository.existsByReferenceIdAndType(
                        referenceId, CreditTransactionType.PURCHASE)) {
            log.info("Purchase reference {} already credited — returning current balance", referenceId);
            return toDto(subscription);
        }

        subscription.setPurchasedCredits(subscription.getPurchasedCredits() + credits);
        subscriptionRepository.save(subscription);

        recordTransaction(subscription, credits, CreditTransactionType.PURCHASE,
                "Purchased " + credits + " credit(s)", referenceId);

        log.info("User {} purchased {} credit(s)", userId, credits);
        return toDto(subscription);
    }

    /**
     * Change a user's tier, resetting the allowance to the new tier's value.
     *
     * Takes a pessimistic write lock on the subscription row so concurrent tier changes
     * for the same user serialize. Re-applying the same tier is a no-op: it must not
     * mint another monthly allowance.
     */
    @Transactional
    public SubscriptionDto changeTier(UUID userId, SubscriptionTier tier) {
        Subscription subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                .orElse(null);
        if (subscription == null) {
            createFreeSubscriptionIdempotent(userId);
            subscription = subscriptionRepository.findByUserIdForUpdate(userId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Subscription race: neither created nor found for user " + userId));
        }

        if (subscription.getTier() == tier) {
            log.debug("User {} already on tier {} — no allowance change", userId, tier);
            return toDto(subscription);
        }

        subscription.setTier(tier);
        subscription.rollPeriod(tier.getMonthlyCredits(), LocalDateTime.now(clock));
        subscriptionRepository.save(subscription);

        recordTransaction(subscription, tier.getMonthlyCredits(), CreditTransactionType.ADMIN_ADJUSTMENT,
                "Subscription changed to " + tier, null);

        log.info("User {} changed tier to {}", userId, tier);
        return toDto(subscription);
    }

    /**
     * Current subscription status for a user (creates the free tier row if missing).
     */
    @Transactional
    public SubscriptionDto getSubscription(UUID userId) {
        return toDto(getOrCreateSubscription(userId));
    }

    /**
     * Cheap pre-flight check before writing a file. This is not an authorization decision:
     * consumeCreditsForUpload re-checks under a row lock and remains the authoritative debit.
     */
    @Transactional
    public boolean hasAvailableCredits(UUID userId, int amount) {
        if (amount <= 0) {
            return true;
        }
        return getSubscription(userId).getAvailableCredits() >= amount;
    }

    /**
     * Paged credit ledger for a user, newest first.
     */
    @Transactional(readOnly = true)
    public List<CreditTransactionDto> getTransactionHistory(UUID userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 0);

        return creditTransactionRepository
                .findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(safePage, safeSize))
                .getContent()
                .stream()
                .map(t -> CreditTransactionDto.builder()
                        .id(t.getId())
                        .amount(t.getAmount())
                        .balanceAfter(t.getBalanceAfter())
                        .type(t.getType().name())
                        .description(t.getDescription())
                        .referenceId(t.getReferenceId())
                        .createdAt(t.getCreatedAt())
                        .build())
                .toList();
    }

    /**
     * Whether a user may run an AI analysis right now. Does not deduct.
     */
    @Transactional(readOnly = true)
    public boolean hasCredits(UUID userId) {
        Subscription subscription = subscriptionRepository.findByUserId(userId).orElse(null);
        return subscription != null && subscription.getAvailableCredits() > 0;
    }

    /**
     * Append a ledger entry capturing the balance after the movement.
     */
    private void recordTransaction(Subscription subscription, int amount,
                                   CreditTransactionType type, String description, String referenceId) {
        recordTransaction(subscription, amount, type, description, referenceId, null);
    }

    private void recordTransaction(Subscription subscription, int amount,
                                   CreditTransactionType type, String description, String referenceId,
                                   Integer monthlyCreditAmount) {
        CreditTransaction transaction = CreditTransaction.builder()
                .user(subscription.getUser())
                .amount(amount)
                .balanceAfter(subscription.getAvailableCredits())
                .type(type)
                .description(description)
                .referenceId(referenceId)
                .monthlyCreditAmount(monthlyCreditAmount)
                .build();

        creditTransactionRepository.save(transaction);
    }

    private SubscriptionDto toDto(Subscription subscription) {
        return SubscriptionDto.builder()
                .tier(subscription.getTier().name())
                .status(subscription.getStatus().name())
                .monthlyCreditAllowance(subscription.getMonthlyCreditAllowance())
                .creditsUsedThisPeriod(subscription.getCreditsUsedThisPeriod())
                .purchasedCredits(subscription.getPurchasedCredits())
                .availableCredits(subscription.getAvailableCredits())
                .periodStart(subscription.getPeriodStart())
                .periodEnd(subscription.getPeriodEnd())
                .autoRenew(subscription.getAutoRenew())
                .build();
    }

}
