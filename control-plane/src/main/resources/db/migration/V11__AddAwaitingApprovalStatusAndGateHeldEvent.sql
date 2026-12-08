-- Nothing in this file may use 'AWAITING_APPROVAL' or 'GATE_HELD': Postgres rejects a new enum
-- value inside the transaction that added it, so V12 holds the constraints that name them.
ALTER TYPE run_status ADD VALUE 'AWAITING_APPROVAL';
ALTER TYPE run_event_kind ADD VALUE 'GATE_HELD';
