package portfolio.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Ledger {
    private static final long MAX_AMOUNT = 1_000_000_000_000L;
    private final JdbcTemplate db;

    public Ledger(JdbcTemplate db) {
        this.db = db;
    }

    public record Receipt(String id, boolean replay) {}
    public record Transfer(String from, String to, long amountMinor, String memo) {}
    public record Account(String id, String name, long balanceMinor) {}

    public static class Rejection extends RuntimeException {
        public final int status;

        Rejection(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Account open(String name, long opening, String actor) {
        String checkedName = bounded(name, 100, "Account name");
        if (opening != 0) checkAmount(opening);
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO accounts(id,name,currency,account_kind) VALUES (?,?,'INR','CUSTOMER')", id, checkedName);
        if (opening > 0) {
            post("equity", id, opening, "OPENING", null, "Synthetic opening credit", actor);
        }
        return new Account(id, checkedName, opening);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt transfer(String key, Transfer input, String actor) {
        String from = accountId(input.from());
        String to = accountId(input.to());
        checkAmount(input.amountMinor());
        if (from.equals(to)) throw new Rejection(422, "Choose two different accounts.");
        String memo = input.memo() == null ? "" : input.memo().strip();
        if (memo.length() > 200) throw new Rejection(422, "Memo exceeds 200 characters.");
        return once(key, fingerprint(actor, "transfer", from, to, Long.toString(input.amountMinor()), memo), () -> {
            lockAccounts(from, to);
            checkFunds(from, input.amountMinor());
            return post(from, to, input.amountMinor(), "TRANSFER", null, memo, actor);
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt reverse(String key, String id, String actor) {
        String journalId = accountId(id);
        return once(key, fingerprint(actor, "reverse", journalId), () -> {
            var entries = db.queryForList("SELECT * FROM journal WHERE id=?", journalId);
            if (entries.isEmpty()) throw new Rejection(404, "Transaction was not found.");
            var entry = entries.getFirst();
            if (!"TRANSFER".equals(entry.get("journal_kind"))) {
                throw new Rejection(422, "Only transfers can be reversed.");
            }
            String from = (String) entry.get("credit_account");
            String to = (String) entry.get("debit_account");
            long amount = ((Number) entry.get("amount_minor")).longValue();
            lockAccounts(from, to);
            if (db.queryForObject("SELECT COUNT(*) FROM journal WHERE reverses=?", Long.class, journalId) > 0) {
                throw new Rejection(409, "This transfer has already been reversed.");
            }
            checkFunds(from, amount);
            return post(from, to, amount, "REVERSAL", journalId, "Transfer reversal", actor);
        });
    }

    public List<Account> accounts() {
        return db.query("""
            SELECT a.id,a.name,COALESCE(SUM(p.amount_minor),0) balance
            FROM accounts a LEFT JOIN postings p ON p.account_id=a.id
            WHERE a.account_kind='CUSTOMER' GROUP BY a.id,a.name ORDER BY a.name,a.id
            """, (row, index) -> new Account(row.getString("id"), row.getString("name"), row.getLong("balance")));
    }

    public List<Map<String, Object>> history(String account, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) throw new Rejection(422, "Use an offset of at least 0 and a limit of 1–100.");
        return db.queryForList("""
            SELECT p.journal_id,p.amount_minor,p.posted_at,j.journal_kind,j.memo,j.reverses,j.actor
            FROM postings p JOIN journal j ON j.id=p.journal_id WHERE p.account_id=?
            ORDER BY p.posted_at DESC,p.journal_id DESC LIMIT ? OFFSET ?
            """, accountId(account), limit, offset);
    }

    private Receipt once(String key, String fingerprint, Supplier<String> action) {
        if (key == null || !key.matches("[A-Za-z0-9._-]{8,100}")) {
            throw new Rejection(422, "Use an idempotency key with 8–100 letters, digits, dots, dashes or underscores.");
        }
        db.update("""
            INSERT INTO transfer_requests(request_key,fingerprint) VALUES (?,?)
            ON DUPLICATE KEY UPDATE journal_id=journal_id
            """, key, fingerprint);
        var stored = db.queryForMap("SELECT fingerprint,journal_id FROM transfer_requests WHERE request_key=? FOR UPDATE", key);
        if (!fingerprint.equals(stored.get("fingerprint"))) {
            throw new Rejection(409, "That key was already used for a different request.");
        }
        if (stored.get("journal_id") instanceof String journalId) return new Receipt(journalId, true);
        String journalId = action.get();
        db.update("UPDATE transfer_requests SET journal_id=? WHERE request_key=?", journalId, key);
        return new Receipt(journalId, false);
    }

    private void lockAccounts(String from, String to) {
        for (String id : List.of(from, to).stream().sorted().toList()) {
            var accounts = db.queryForList("SELECT account_kind FROM accounts WHERE id=? FOR UPDATE", String.class, id);
            if (accounts.isEmpty() || !"CUSTOMER".equals(accounts.getFirst())) {
                throw new Rejection(404, "Customer account was not found.");
            }
        }
    }

    private void checkFunds(String account, long amount) {
        var balance = db.queryForObject("SELECT COALESCE(SUM(amount_minor),0) FROM postings WHERE account_id=?", Long.class, account);
        if (balance < amount) throw new Rejection(409, "Available balance is insufficient.");
    }

    private String post(String from, String to, long amount, String kind, String reverses, String memo, String actor) {
        String id = UUID.randomUUID().toString();
        db.update("""
            INSERT INTO journal(id,debit_account,credit_account,amount_minor,journal_kind,reverses,memo,actor)
            VALUES (?,?,?,?,?,?,?,?)
            """, id, from, to, amount, kind, reverses, memo, actor);
        return id;
    }

    private static String fingerprint(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String accountId(String input) {
        try {
            if (input != null && UUID.fromString(input).toString().equals(input)) return input;
        } catch (IllegalArgumentException ignored) {
            // Report malformed identifiers consistently.
        }
        throw new Rejection(422, "Use a valid identifier.");
    }

    static String bounded(String input, int max, String field) {
        if (input == null || input.isBlank() || input.strip().length() > max) {
            throw new Rejection(422, field + " must contain 1–" + max + " characters.");
        }
        return input.strip();
    }

    private static void checkAmount(long amount) {
        if (amount < 1 || amount > MAX_AMOUNT) throw new Rejection(422, "Amount is outside the supported range.");
    }
}
