package portfolio.ledger;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class LedgerMysqlTest {
    @Autowired Ledger ledger;
    @Autowired JdbcTemplate db;
    @Autowired Statements statements;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void openingTransferRetryConflictAndReversalLeaveBalancedHistory() {
        var from = ledger.open("Operating", 100_000, "tester");
        var to = ledger.open("Reserves", 0, "tester");
        String key = UUID.randomUUID().toString();
        var command = new Ledger.Transfer(from.id(), to.id(), 25_000, "Fixture");
        var posted = ledger.transfer(key, command, "tester");
        assertFalse(posted.replay());
        assertEquals(new Ledger.Receipt(posted.id(), true), ledger.transfer(key, command, "tester"));
        var conflicting = new Ledger.Transfer(from.id(), to.id(), 25_001, "Fixture");
        assertEquals(409, assertThrows(Ledger.Rejection.class,
            () -> ledger.transfer(key, conflicting, "tester")).status);
        assertEquals(75_000L, balance(from.id()));
        assertEquals(25_000L, balance(to.id()));
        assertEquals(2L, db.queryForObject("SELECT COUNT(*) FROM postings WHERE journal_id=?", Long.class, posted.id()));
        assertEquals(0L, db.queryForObject("SELECT SUM(amount_minor) FROM postings WHERE journal_id=?", Long.class, posted.id()));
        String reverseKey = UUID.randomUUID().toString();
        var reversed = ledger.reverse(reverseKey, posted.id(), "tester");
        assertEquals(new Ledger.Receipt(reversed.id(), true), ledger.reverse(reverseKey, posted.id(), "tester"));
        assertEquals(409, assertThrows(Ledger.Rejection.class,
            () -> ledger.reverse(UUID.randomUUID().toString(), posted.id(), "tester")).status);
        assertEquals(100_000L, balance(from.id()));
        assertEquals(0L, balance(to.id()));
        assertEquals(3, ledger.history(from.id(), 0, 100).size());
        assertEquals(1, ledger.history(from.id(), 2, 2).size());
    }

    @Test
    void competingDebitsSerializeAndRejectedRequestLeavesNoReservation() throws Exception {
        var from = ledger.open("Contended account", 100, "tester");
        var first = ledger.open("First receiver", 0, "tester");
        var second = ledger.open("Second receiver", 0, "tester");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var jobs = List.of(first, second).stream().map(target -> pool.submit(() -> {
                String key = UUID.randomUUID().toString();
                try {
                    ledger.transfer(key, new Ledger.Transfer(from.id(), target.id(), 90, ""), "tester");
                    return 201;
                } catch (Ledger.Rejection rejected) {
                    assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM transfer_requests WHERE request_key=?", Long.class, key));
                    return rejected.status;
                }
            })).toList();
            assertEquals(1, jobs.stream().filter(job -> result(job) == 201).count());
            assertEquals(1, jobs.stream().filter(job -> result(job) == 409).count());
        }
        assertEquals(10L, balance(from.id()));
        assertEquals(90L, balance(first.id()) + balance(second.id()));
    }

    @Test
    void rollbackRemovesBothPostingsAndAllowsTheSameCommandToRetry() {
        var from = ledger.open("Rollback source", 1000, "tester");
        var to = ledger.open("Rollback destination", 0, "tester");
        String key = UUID.randomUUID().toString();
        var command = new Ledger.Transfer(from.id(), to.id(), 250, "Synthetic rollback");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var receipt = ledger.transfer(key, command, "tester");
            assertEquals(2L, db.queryForObject("SELECT COUNT(*) FROM postings WHERE journal_id=?", Long.class, receipt.id()));
            status.setRollbackOnly();
        });
        assertEquals(1000L, balance(from.id()));
        assertEquals(0L, balance(to.id()));
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM transfer_requests WHERE request_key=?", Long.class, key));
        assertFalse(ledger.transfer(key, command, "tester").replay());
        assertEquals(750L, balance(from.id()));
        assertEquals(250L, balance(to.id()));
    }

    @Test
    void statementReplayAndAmbiguityRequireOneToOneReview() {
        var from = ledger.open("Statement account", 2500, "tester");
        var to = ledger.open("Settlement", 0, "tester");
        var transfer = new Ledger.Transfer(from.id(), to.id(), 500, "First and second look alike");
        var first = ledger.transfer(UUID.randomUUID().toString(), transfer, "tester");
        ledger.transfer(UUID.randomUUID().toString(), transfer, "tester");
        var day = db.queryForObject("SELECT DATE(posted_at) FROM journal WHERE id=?",
            (rs, i) -> rs.getObject(1, java.time.LocalDate.class), first.id());
        var left = new Statements.Input("first", day, -500, "");
        var right = new Statements.Input("second", day, -500, "");
        var imported = statements.importLines(from.id(), List.of(left, right, left), "tester");
        assertEquals(2, imported.inserted());
        assertEquals(1, imported.duplicates());
        assertTrue(statements.importLines(from.id(), List.of(right, left), "tester").replay());
        var before = statements.review(from.id(), 0);
        assertEquals(List.of("AMBIGUOUS", "AMBIGUOUS"), before.stream().map(Statements.Line::status).toList());
        statements.match(from.id(), before.getFirst().id(), first.id(), "Confirmed against synthetic statement", "tester");
        assertEquals("MATCHED", statements.review(from.id(), 0).getFirst().status());
        assertEquals("CANDIDATE", statements.review(from.id(), 0).getLast().status());
        assertEquals(409, assertThrows(Ledger.Rejection.class,
            () -> statements.match(from.id(), before.getLast().id(), first.id(), "Duplicate", "tester")).status);
    }

    @Test
    void reconciliationAtVolumeRecognizesExactReferencesAcrossPages() {
        var account = ledger.open("Reconciliation volume", 100_000_000, "tester");
        var clearing = ledger.open("Reconciliation clearing", 0, "tester");
        var day = LocalDate.of(2026, 7, 15);
        var entries = new ArrayList<Object[]>();
        var lines = new ArrayList<Statements.Input>();
        var amountByExternalId = new java.util.HashMap<String, Long>();
        for (int index = 0; index < 10_000; index++) {
            String journal = UUID.randomUUID().toString();
            long amount = 1050 + index % 250;
            entries.add(new Object[] {journal, account.id(), clearing.id(), amount, day.atTime(12, 0)});
            if (index % 20 == 0) {
                String external = "settlement-" + index;
                String reference = index % 200 == 0 ? "" : journal;
                lines.add(new Statements.Input(external, day, -amount, reference));
                amountByExternalId.put(external, amount);
            }
        }
        db.batchUpdate("""
            INSERT INTO journal(id,debit_account,credit_account,amount_minor,journal_kind,actor,memo,posted_at)
            VALUES (?,?,?,?,'TRANSFER','tester','Synthetic volume fixture',?)
            """, entries);

        long start = System.nanoTime();
        assertEquals(500, statements.importLines(account.id(), lines, "tester").inserted());
        long imported = System.nanoTime();
        var actual = new ArrayList<Statements.Line>();
        for (int offset = 0; offset < lines.size(); offset += 50) {
            var page = statements.review(account.id(), offset);
            assertEquals(50, page.size());
            actual.addAll(page);
        }
        long reviewed = System.nanoTime();
        var expected = actual.stream()
            .map(line -> entries.stream()
                .filter(entry -> entry[3].equals(amountByExternalId.get(line.externalId())))
                .map(entry -> (String) entry[0])
                .filter(id -> line.reference().isEmpty() || line.reference().equals(id))
                .sorted().toList())
            .toList();
        long scanned = System.nanoTime();
        for (int index = 0; index < actual.size(); index++) {
            var line = actual.get(index);
            assertEquals(expected.get(index), line.candidates().stream().map(Statements.Candidate::journalId).toList());
            assertEquals(line.reference().isEmpty() ? "AMBIGUOUS" : "CANDIDATE", line.status());
        }
        assertTrue(statements.review(account.id(), 500).isEmpty());
        System.out.printf("Reconciliation volume: %,d journal rows, %,d statement rows, import %.1f ms, "
                + "indexed review ten pages %.1f ms, in-memory reference scan %.1f ms%n",
            entries.size(), lines.size(), (imported - start) / 1_000_000.0,
            (reviewed - imported) / 1_000_000.0, (scanned - reviewed) / 1_000_000.0);
    }

    private long balance(String id) {
        return ledger.accounts().stream().filter(account -> account.id().equals(id)).findFirst().orElseThrow().balanceMinor();
    }

    private static int result(java.util.concurrent.Future<Integer> job) {
        try {
            return job.get(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }
}
