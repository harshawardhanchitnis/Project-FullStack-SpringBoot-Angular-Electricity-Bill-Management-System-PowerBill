-- Supports keyset paging of the operations bill list, which is ordered newest billing period first.
-- A later page then starts with an index range scan instead of reading and discarding every earlier row.
CREATE INDEX bills_period_keyset_idx ON bills (billing_year DESC, billing_month DESC, issued_at DESC, id DESC);
