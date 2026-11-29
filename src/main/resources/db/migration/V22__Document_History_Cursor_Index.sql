-- Cursor pagination reads "my documents, newest first" with an id tie-breaker so rows
-- sharing a created_at value cannot be skipped between pages. The existing
-- idx_documents_user_created index cannot satisfy the id tie-breaker from the index alone.
CREATE INDEX IF NOT EXISTS idx_documents_user_created_id
    ON documents(user_id, created_at DESC, id DESC);
