package portfolio.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
class Statements {
    record Input(String externalId, LocalDate bookedOn, long amountMinor, String reference) {}
    record ImportReceipt(String batchId, int inserted, int duplicates, boolean replay) {}
    record Candidate(String journalId, String kind, String memo) {}
    record Line(long id, String externalId, LocalDate bookedOn, long amountMinor,
                String reference, String status, String matchedJournal, List<Candidate> candidates) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;

    Statements(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ImportReceipt importLines(String account, List<Input> supplied, String actor) {
        if (supplied == null || supplied.isEmpty() || supplied.size() > 500) {
            throw new Ledger.Rejection(422, "Supply 1–500 statement records.");
        }
        var unique = new TreeMap<String, Input>();
        for (Input input : supplied) {
            if (input == null) throw new Ledger.Rejection(422, "A statement record is missing.");
            var clean = validate(input);
            var previous = unique.putIfAbsent(clean.externalId(), clean);
            if (previous != null && !previous.equals(clean)) {
                throw new Ledger.Rejection(409, "Conflicting records share the external ID " + clean.externalId() + ".");
            }
        }
        String id = Ledger.accountId(account);
        lockAccount(id);
        String digest = hash(encode(unique.values()));
        var existing = db.queryForList("SELECT id FROM statement_batches WHERE account_id=? AND digest=?", String.class, id, digest);
        if (!existing.isEmpty()) return new ImportReceipt(existing.getFirst(), 0, supplied.size(), true);
        String batch = UUID.randomUUID().toString();
        db.update("INSERT INTO statement_batches(id,account_id,digest,actor) VALUES (?,?,?,?)", batch, id, digest, actor);
        int inserted = 0;
        for (Input line : unique.values()) {
            var prior = db.query("""
                SELECT external_id,booked_on,amount_minor,reference FROM statement_lines
                WHERE account_id=? AND external_id=?
                """, (row, i) -> new Input(row.getString(1), row.getObject(2, LocalDate.class),
                row.getLong(3), row.getString(4)), id, line.externalId());
            if (!prior.isEmpty()) {
                if (!line.equals(prior.getFirst())) {
                    throw new Ledger.Rejection(409, "Imported record conflicts with external ID " + line.externalId() + ".");
                }
                continue;
            }
            db.update("""
                INSERT INTO statement_lines(batch_id,account_id,external_id,booked_on,amount_minor,reference,raw_record)
                VALUES (?,?,?,?,?,?,?)
                """, batch, id, line.externalId(), line.bookedOn(), line.amountMinor(), line.reference(), encode(line));
            inserted++;
        }
        return new ImportReceipt(batch, inserted, supplied.size() - inserted, false);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public List<Line> review(String account, int offset) {
        if (offset < 0) throw new Ledger.Rejection(422, "Offset cannot be negative.");
        String id = Ledger.accountId(account);
        var rows = db.query("""
            SELECT s.id,s.external_id,s.booked_on,s.amount_minor,s.reference,m.journal_id
            FROM statement_lines s LEFT JOIN reconciliation_matches m ON m.line_id=s.id
            WHERE s.account_id=? ORDER BY s.booked_on DESC,s.id DESC LIMIT 50 OFFSET ?
            """, (rs, i) -> new Line(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDate.class),
            rs.getLong(4), rs.getString(5), null, rs.getString(6), List.of()), id, offset);
        var result = new ArrayList<Line>(rows.size());
        for (var row : rows) {
            var options = row.matchedJournal() == null ? candidates(id, row.bookedOn(), row.amountMinor(), row.reference()) : List.<Candidate>of();
            String state = row.matchedJournal() != null ? "MATCHED" : options.isEmpty() ? "UNMATCHED" : options.size() == 1 ? "CANDIDATE" : "AMBIGUOUS";
            result.add(new Line(row.id(), row.externalId(), row.bookedOn(), row.amountMinor(), row.reference(), state, row.matchedJournal(), options));
        }
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void match(String account, long lineId, String journalId, String reason, String actor) {
        String id = Ledger.accountId(account);
        String journal = Ledger.accountId(journalId);
        String checkedReason = Ledger.bounded(reason, 400, "Review reason");
        lockAccount(id);
        var rows = db.query("""
            SELECT s.booked_on,s.amount_minor,s.reference,m.journal_id
            FROM statement_lines s LEFT JOIN reconciliation_matches m ON m.line_id=s.id
            WHERE s.account_id=? AND s.id=?
            """, (rs, i) -> new Line(lineId, null, rs.getObject(1, LocalDate.class), rs.getLong(2),
            rs.getString(3), null, rs.getString(4), List.of()), id, lineId);
        if (rows.isEmpty()) throw new Ledger.Rejection(404, "Statement line was not found.");
        var row = rows.getFirst();
        if (journal.equals(row.matchedJournal())) return;
        if (row.matchedJournal() != null) throw new Ledger.Rejection(409, "This line is already matched.");
        if (candidates(id, row.bookedOn(), row.amountMinor(), row.reference()).stream().noneMatch(c -> journal.equals(c.journalId()))) {
            throw new Ledger.Rejection(409, "The journal entry is no longer an eligible match.");
        }
        db.update("INSERT INTO reconciliation_matches(line_id,journal_id,account_id,reviewed_by,reason) VALUES (?,?,?,?,?)",
            lineId, journal, id, actor, checkedReason);
    }

    private List<Candidate> candidates(String account, LocalDate date, long amount, String reference) {
        String accountColumn = amount < 0 ? "debit_account" : "credit_account";
        if (!reference.isEmpty()) {
            var exact = db.query("""
                SELECT j.id,j.journal_kind,j.memo FROM journal j
                WHERE j.id=? AND j.%s=? AND j.amount_minor=? AND j.posted_at>=? AND j.posted_at<?
                  AND NOT EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.account_id=? AND m.journal_id=j.id)
                """.formatted(accountColumn), (rs, i) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3)),
                reference, account, Math.abs(amount), date.atStartOfDay(), date.plusDays(1).atStartOfDay(), account);
            if (!exact.isEmpty()) return exact;
        }
        return db.query("""
            SELECT j.id,j.journal_kind,j.memo FROM journal j
            WHERE j.%s=? AND j.amount_minor=? AND j.posted_at>=? AND j.posted_at<?
              AND NOT EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.account_id=? AND m.journal_id=j.id)
            ORDER BY j.id
            """.formatted(accountColumn), (rs, i) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3)),
            account, Math.abs(amount), date.atStartOfDay(), date.plusDays(1).atStartOfDay(), account);
    }

    private void lockAccount(String account) {
        if (db.queryForList("SELECT id FROM accounts WHERE id=? AND account_kind='CUSTOMER' FOR UPDATE", String.class, account).isEmpty()) {
            throw new Ledger.Rejection(404, "Customer account was not found.");
        }
    }

    private static Input validate(Input input) {
        String externalId = Ledger.bounded(input.externalId(), 100, "External ID");
        long amount = input.amountMinor();
        if (input.bookedOn() == null || amount == 0 || amount < -1_000_000_000_000L || amount > 1_000_000_000_000L) {
            throw new Ledger.Rejection(422, "Every record requires a date and a supported nonzero signed amount.");
        }
        String reference = input.reference() == null ? "" : input.reference().strip();
        if (reference.length() > 100) throw new Ledger.Rejection(422, "Reference exceeds 100 characters.");
        return new Input(externalId, input.bookedOn(), amount, reference);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JacksonException exception) {
            throw new IllegalArgumentException("Could not encode statement record.", exception);
        }
    }

    private static String hash(String body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
