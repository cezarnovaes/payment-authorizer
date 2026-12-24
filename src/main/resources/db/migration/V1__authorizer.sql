-- Money is always a whole number of minor units (cents). Never a float, never a formatted string.

CREATE TABLE accounts (
    id         uuid PRIMARY KEY,
    currency   char(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    balance    bigint      NOT NULL CHECK (balance >= 0),
    held       bigint      NOT NULL DEFAULT 0 CHECK (held >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    -- The last line of defence: whatever the code does, nobody spends money that is not there
    CONSTRAINT held_within_balance CHECK (held <= balance)
);

CREATE TABLE authorizations (
    id             uuid PRIMARY KEY,
    account_id     uuid        NOT NULL REFERENCES accounts,
    merchant_id    text        NOT NULL,
    reference      text        NOT NULL,
    currency       char(3)     NOT NULL,
    amount         bigint      NOT NULL CHECK (amount > 0),
    captured       bigint      NOT NULL DEFAULT 0 CHECK (captured >= 0),
    released       bigint      NOT NULL DEFAULT 0 CHECK (released >= 0),
    refunded       bigint      NOT NULL DEFAULT 0 CHECK (refunded >= 0),
    status         text        NOT NULL CHECK (status IN ('AUTHORIZED', 'CAPTURED', 'VOIDED', 'EXPIRED', 'DECLINED')),
    decline_reason text,
    expires_at     timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT never_more_than_authorized CHECK (captured + released <= amount),
    CONSTRAINT never_refund_more_than_captured CHECK (refunded <= captured),
    -- Open means money is still held; closed means nothing is
    CONSTRAINT status_matches_money CHECK (
        CASE status
            WHEN 'AUTHORIZED' THEN captured + released < amount
            WHEN 'CAPTURED'   THEN captured > 0 AND captured + released = amount
            WHEN 'DECLINED'   THEN captured = 0 AND released = 0 AND decline_reason IS NOT NULL
            ELSE captured = 0 AND released = amount
        END)
);

CREATE INDEX authorizations_account ON authorizations (account_id);
CREATE INDEX authorizations_to_expire ON authorizations (expires_at) WHERE status = 'AUTHORIZED';

-- Every change of a balance or a hold, written in the same transaction as the change.
-- Adding up an account's rows must give exactly accounts.balance and accounts.held.
CREATE TABLE ledger_entries (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id       uuid        NOT NULL REFERENCES accounts,
    authorization_id uuid REFERENCES authorizations,
    type             text        NOT NULL CHECK (type IN ('OPENING', 'HOLD', 'CAPTURE', 'VOID', 'EXPIRY', 'REFUND')),
    balance_delta    bigint      NOT NULL,
    held_delta       bigint      NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ledger_entries_account ON ledger_entries (account_id);
CREATE INDEX ledger_entries_authorization ON ledger_entries (authorization_id);

CREATE FUNCTION ledger_is_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger_entries is append-only';
END $$;

CREATE TRIGGER ledger_append_only BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_is_append_only();

-- Inserted first and completed last, in the same transaction as the operation. A second copy of the request waits on
-- the primary key until the first one commits (then it replays the answer) or dies (then it runs the operation).
CREATE TABLE idempotency_keys (
    client_id    text        NOT NULL,
    key          text        NOT NULL,
    request_hash text        NOT NULL,
    status       int,
    body         text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, key)
);

CREATE INDEX idempotency_keys_created ON idempotency_keys (created_at);
