SET @debit_ddl = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='journal' AND index_name='journal_debit_match'),
  'DO 0', 'CREATE INDEX journal_debit_match ON journal (debit_account, amount_minor, posted_at, id)'
);
PREPARE ledger_index FROM @debit_ddl;
EXECUTE ledger_index;
DEALLOCATE PREPARE ledger_index;

SET @credit_ddl = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='journal' AND index_name='journal_credit_match'),
  'DO 0', 'CREATE INDEX journal_credit_match ON journal (credit_account, amount_minor, posted_at, id)'
);
PREPARE ledger_index FROM @credit_ddl;
EXECUTE ledger_index;
DEALLOCATE PREPARE ledger_index;
