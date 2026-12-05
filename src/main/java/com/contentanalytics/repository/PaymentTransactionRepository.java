package com.contentanalytics.repository;

import com.contentanalytics.entity.PaymentStatus;
import com.contentanalytics.entity.PaymentTransaction;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {

    /** Webhook lookup: the reference Paystack echoes back. */
    Optional<PaymentTransaction> findByReference(String reference);

    /**
     * Lock the payment row so concurrent webhook + browser-verify cannot both
     * flip PENDING → SUCCESS and grant credits twice.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM PaymentTransaction t WHERE t.reference = :reference")
    Optional<PaymentTransaction> findByReferenceForUpdate(@Param("reference") String reference);

    List<PaymentTransaction> findByUserIdOrderByCreatedAtDesc(UUID userId);

    /**
     * Bounded work queue for the payment reconciler: only checkouts the provider
     * actually knows about, created recently enough to still be worth re-querying.
     */
    List<PaymentTransaction> findByStatusAndCreatedAtAfterAndCheckoutUrlNotNullOrderByCreatedAtAsc(
            PaymentStatus status, LocalDateTime createdAfter, Pageable pageable);

    /** Stale checkouts to age out, including ones that never got a checkout URL. */
    List<PaymentTransaction> findByStatusAndCreatedAtBeforeOrderByCreatedAtAsc(
            PaymentStatus status, LocalDateTime createdBefore, Pageable pageable);
}
