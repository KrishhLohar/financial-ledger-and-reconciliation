CREATE TABLE IF NOT EXISTS statement_batches (
  id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  account_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  digest CHAR(64) NOT NULL,
  actor VARCHAR(100) NOT NULL,
  imported_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE (account_id, digest),
  FOREIGN KEY (account_id) REFERENCES accounts(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS statement_lines (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  batch_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  account_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  external_id VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  booked_on DATE NOT NULL,
  amount_minor BIGINT NOT NULL CHECK (amount_minor <> 0),
  reference VARCHAR(100) NOT NULL,
  raw_record JSON NOT NULL,
  UNIQUE (account_id,external_id),
  FOREIGN KEY (batch_id) REFERENCES statement_batches(id),
  FOREIGN KEY (account_id) REFERENCES accounts(id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS reconciliation_matches (
  line_id BIGINT PRIMARY KEY,
  journal_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  account_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  reviewed_by VARCHAR(100) NOT NULL,
  reason VARCHAR(400) NOT NULL,
  matched_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE (account_id,journal_id),
  FOREIGN KEY (line_id) REFERENCES statement_lines(id),
  FOREIGN KEY (journal_id) REFERENCES journal(id),
  FOREIGN KEY (account_id) REFERENCES accounts(id)
) ENGINE=InnoDB;
