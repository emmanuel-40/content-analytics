package com.contentanalytics.entity;

/**
 * Lifecycle of a checkout attempt.
 *
 * The only legal transition that grants credits is PENDING  to  SUCCESS, and it
 * always follows a server-side provider re-query. The webhook, browser fallback
 * and scheduled reconciler all use that same guarded path, so none of them can
 * mint credits on its own. FAILED/ABANDONED are terminal and grant nothing.
 */
public enum PaymentStatus {

    /** Checkout created, user has not paid yet. */
    PENDING,

    /** Webhook verified + provider re-query confirmed paid. Credits granted. */
    SUCCESS,

    /** Provider reports the charge failed. Terminal, no credits. */
    FAILED,

    /**
     * We stopped actively checking after a bounded window. No credits while
     * unconfirmed; a late verified webhook can still settle it.
     */
    ABANDONED
}

