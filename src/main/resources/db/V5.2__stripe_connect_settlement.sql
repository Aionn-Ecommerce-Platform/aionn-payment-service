-- Destination charges (Stripe Connect) pay the seller's connected account directly at
-- capture time. Remember the destination on the payment so settlement can avoid crediting
-- the same sale a second time to the internal, withdrawable merchant balance.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS connected_account_id VARCHAR(100);

-- Audit-only ledger kinds for sales/refunds settled on the connected account. They are
-- recorded with zero pending/available/receivable deltas.
ALTER TABLE settlement_ledger DROP CONSTRAINT IF EXISTS chk_ledger_kind;
ALTER TABLE settlement_ledger ADD CONSTRAINT chk_ledger_kind CHECK (kind IN (
    'SALE', 'MOVE_AVAILABLE', 'REVERSAL', 'REFUND',
    'PAYOUT_DEBIT', 'PAYOUT_REVERSAL', 'BALANCE_BASELINE',
    'CONNECT_SALE', 'CONNECT_REFUND'
));

-- Connect ledger entries are audit-only: funds were settled on the seller's connected
-- Stripe account, so they must never carry a pending/available/receivable delta.
ALTER TABLE settlement_ledger DROP CONSTRAINT IF EXISTS chk_ledger_connect_audit_only;
ALTER TABLE settlement_ledger ADD CONSTRAINT chk_ledger_connect_audit_only CHECK (
    kind NOT IN ('CONNECT_SALE', 'CONNECT_REFUND')
    OR (pending_delta = 0 AND available_delta = 0 AND receivable_delta = 0)
);
