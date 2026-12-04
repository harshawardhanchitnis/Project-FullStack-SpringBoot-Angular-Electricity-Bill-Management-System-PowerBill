-- When each verification link was sent, so a sign-in attempt resends one at most every 15 minutes.
ALTER TABLE email_verification_tokens ADD COLUMN created_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX email_verification_tokens_user_created_idx ON email_verification_tokens (user_id, created_at DESC);
