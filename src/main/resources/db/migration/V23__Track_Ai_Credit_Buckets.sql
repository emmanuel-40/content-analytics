-- V23__Track_Ai_Credit_Buckets.sql
-- Record which credit bucket paid for each AI analysis so a refund can restore the
-- same bucket. Without this, a paid credit could be returned as a monthly credit
-- that expires at the end of the period.

ALTER TABLE credit_transactions
    ADD COLUMN monthly_credit_amount INTEGER;

ALTER TABLE credit_transactions
    ADD CONSTRAINT chk_credit_tx_monthly_amount_nonneg
    CHECK (monthly_credit_amount IS NULL OR monthly_credit_amount >= 0);

COMMENT ON COLUMN credit_transactions.monthly_credit_amount IS
    'For AI_ANALYSIS: credits taken from the monthly allowance; remainder from purchased credits';
