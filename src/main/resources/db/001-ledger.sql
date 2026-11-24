CREATE TABLE IF NOT EXISTS accounts (
  id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  currency CHAR(3) NOT NULL CHECK (currency = 'INR'),
  account_kind VARCHAR(10) NOT NULL CHECK (account_kind IN ('CUSTOMER','EQUITY')),
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS journal (
  id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  debit_account VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL REFERENCES accounts(id),
  credit_account VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL REFERENCES accounts(id),
  amount_minor BIGINT NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000000),
  journal_kind VARCHAR(10) NOT NULL CHECK (journal_kind IN ('TRANSFER','OPENING','REVERSAL')),
  reverses VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin UNIQUE REFERENCES journal(id),
  actor VARCHAR(100) NOT NULL,
  memo VARCHAR(200) NOT NULL,
  posted_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  CONSTRAINT debit_account_fk FOREIGN KEY (debit_account) REFERENCES accounts(id),
  CONSTRAINT credit_account_fk FOREIGN KEY (credit_account) REFERENCES accounts(id),
  CONSTRAINT reversal_fk FOREIGN KEY (reverses) REFERENCES journal(id),
  CHECK (debit_account <> credit_account),
  CHECK ((journal_kind = 'REVERSAL') = (reverses IS NOT NULL)),
  INDEX journal_debit (debit_account, posted_at, id),
  INDEX journal_credit (credit_account, posted_at, id)
) ENGINE=InnoDB;

CREATE OR REPLACE SQL SECURITY INVOKER VIEW postings AS
SELECT id AS journal_id, debit_account AS account_id, -amount_minor AS amount_minor, posted_at FROM journal
UNION ALL
SELECT id, credit_account, amount_minor, posted_at FROM journal;

CREATE TABLE IF NOT EXISTS transfer_requests (
  request_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  fingerprint CHAR(64) NOT NULL,
  journal_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
  FOREIGN KEY (journal_id) REFERENCES journal(id)
) ENGINE=InnoDB;

INSERT IGNORE INTO accounts (id,name,currency,account_kind)
VALUES ('equity','Synthetic opening equity','INR','EQUITY');
