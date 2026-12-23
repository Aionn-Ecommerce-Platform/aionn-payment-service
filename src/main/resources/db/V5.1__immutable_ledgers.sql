-- Ledger tables are append-only: corrections are posted as new compensating entries,
-- never by mutating or deleting historical rows.
CREATE OR REPLACE FUNCTION prevent_ledger_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger table % is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_transaction_ledgers_immutable ON transaction_ledgers;
CREATE TRIGGER trg_transaction_ledgers_immutable
    BEFORE UPDATE OR DELETE ON transaction_ledgers
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_mutation();

DROP TRIGGER IF EXISTS trg_settlement_ledger_immutable ON settlement_ledger;
CREATE TRIGGER trg_settlement_ledger_immutable
    BEFORE UPDATE OR DELETE ON settlement_ledger
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_mutation();
