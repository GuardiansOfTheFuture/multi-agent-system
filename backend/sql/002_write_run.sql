-- Run once in the database containing paper and task. No existing tasks are backfilled.
CREATE TABLE IF NOT EXISTS paper_write_run (
    paper_id BIGINT NOT NULL PRIMARY KEY,
    run_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    base_version INT NOT NULL,
    request_json LONGTEXT NOT NULL,
    state VARCHAR(16) NOT NULL,
    touched_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_write_run_paper FOREIGN KEY (paper_id) REFERENCES paper(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
