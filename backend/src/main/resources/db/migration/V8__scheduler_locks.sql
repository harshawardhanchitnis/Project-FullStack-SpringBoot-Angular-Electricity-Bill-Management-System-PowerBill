-- ShedLock: one row per scheduled job, so only one Core API instance runs a job at a time.
CREATE TABLE shedlock (
    name varchar(64) PRIMARY KEY,
    lock_until timestamptz NOT NULL,
    locked_at timestamptz NOT NULL,
    locked_by varchar(255) NOT NULL
);
