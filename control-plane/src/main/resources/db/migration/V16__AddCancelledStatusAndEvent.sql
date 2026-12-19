-- Nothing in this file may use 'CANCELLED': Postgres rejects a new enum value inside the transaction that added it, so V17 holds the constraints that name it.
ALTER TYPE run_status ADD VALUE 'CANCELLED';
ALTER TYPE run_event_kind ADD VALUE 'CANCELLED';
