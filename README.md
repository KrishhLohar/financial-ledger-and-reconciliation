# Financial Transaction System

Java 21 / Spring Boot and MySQL 8.4. INR only, expressed in paise at the API and storage boundaries. Synthetic opening credits balance against a separate equity account. Customer overdrafts are prohibited.

## Local operation

Create an empty MySQL database, apply the numbered migrations under `src/main/resources/db/` in order using the migration administrator, and give the runtime user SELECT and INSERT on the schema, UPDATE (name) on accounts for InnoDB locking reads, and UPDATE (journal_id) on transfer_requests. The runtime user needs no UPDATE or DELETE on the journal. Use a dedicated disposable database and separate credentials for tests.

Set LEDGER_DB_URL, LEDGER_DB_USER, LEDGER_DB_PASSWORD, LEDGER_OPERATOR_PASSWORD and LEDGER_AUDITOR_PASSWORD in the launching process from a protected secret source. Use distinct passwords of at least 12 characters. Run Maven verify with the test database credentials. Run Maven package with tests skipped to package an already verified build, then run the resulting JAR with the application database credentials. Browse to http://127.0.0.1:8303. The operator can post and reconcile. The auditor can inspect.

After a MySQL administrator creates the login, initialize the application database and grant the permissions with `scripts/install_schema.sh /private/path/admin.cnf ledger ledger`. Repeat with a separate database and login for tests. The script uses the `localhost` MySQL account host. The password and connection details belong in the protected administrator option file. After building, launch with `java -jar target/financial-transaction-system-1.0.0.jar` and use `/health` for the process readiness probe.

The journal stores each transfer once. Its postings view emits independent signed debit and credit legs from the same journal amount. Database row locks serialize concurrent debits, and a unique reversal reference ensures a transfer is reversed at most once. Retry a transfer or reversal with the same Idempotency-Key. A reused key with different account IDs, amount, memo or actor returns a conflict.

Statement import expects a JSON array of externalId, bookedOn (ISO date in UTC), amountMinor (signed integer) and reference. Duplicate records are identified by account and external ID. Conflicting repeats roll back the batch. The matcher uses signed amount and UTC day and prefers an exact journal ID reference. Operator review records the reason and uses each posting at most once per account.

## Deployment boundary

The built-in demo listens on loopback. For a shared installation, terminate TLS at a trusted proxy, set the session cookie secure flag, use managed secrets and database TLS with verification, and separate database admin and runtime identities. The test database is disposable. To back up the application, use a consistent MySQL dump or managed snapshot and test restoring into a fresh database before a release.

## Verification

Run `mvn verify` with the test environment and `python3 scripts/verify_http.py` with the disposable application's role passwords. The [MySQL record](verification/mysql-integration.txt) includes rollback, overlapping debits, reversal, audited reconciliation, and a 10,000-entry fixture with 500 statement lines compared to an in-memory reference scan across ten pages. The test compares candidate results. The two timings record different operations because the indexed path includes database calls. The [HTTP record](verification/http.txt) covers sign-in, operator versus auditor authorization, CSRF, replay, transfer, and reconciliation. [Browser walkthrough](verification/browser.md) · [Release checksum](verification/release.sha256)
