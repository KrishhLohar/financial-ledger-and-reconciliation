package portfolio.ledger;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
class LedgerController {
    record OpenAccount(String name, long openingMinor) {}

    record MatchRequest(String journalId, String reason) {}

    private final Ledger ledger;
    private final Statements statements;

    LedgerController(Ledger ledger, Statements statements) {
        this.ledger = ledger;
        this.statements = statements;
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "up");
    }

    @GetMapping("/api/session")
    Map<String, String> session(Principal principal, CsrfToken token) {
        return Map.of("username", principal.getName(), "csrf", token.getToken(), "csrfHeader", token.getHeaderName());
    }

    @GetMapping("/api/accounts")
    List<Ledger.Account> accounts() {
        return ledger.accounts();
    }

    @PostMapping("/api/accounts")
    ResponseEntity<Ledger.Account> open(@RequestBody OpenAccount request, Principal principal) {
        return ResponseEntity.status(201).body(ledger.open(request.name(), request.openingMinor(), principal.getName()));
    }

    @GetMapping("/api/accounts/{id}/history")
    List<Map<String, Object>> history(@PathVariable String id, @RequestParam(defaultValue = "0") int offset,
                                       @RequestParam(defaultValue = "20") int limit) {
        return ledger.history(id, offset, limit);
    }

    @PostMapping("/api/transfers")
    ResponseEntity<Ledger.Receipt> transfer(@RequestHeader("Idempotency-Key") String key,
                                            @RequestBody Ledger.Transfer transfer, Principal actor) {
        var receipt = ledger.transfer(key, transfer, actor.getName());
        return ResponseEntity.status(receipt.replay() ? 200 : 201).body(receipt);
    }

    @PostMapping("/api/transfers/{id}/reverse")
    ResponseEntity<Ledger.Receipt> reverse(@PathVariable String id, @RequestHeader("Idempotency-Key") String key,
                                           Principal actor) {
        var receipt = ledger.reverse(key, id, actor.getName());
        return ResponseEntity.status(receipt.replay() ? 200 : 201).body(receipt);
    }

    @GetMapping("/api/accounts/{id}/statements")
    List<Statements.Line> statements(@PathVariable String id, @RequestParam(defaultValue = "0") int offset) {
        return statements.review(id, offset);
    }

    @PostMapping("/api/accounts/{id}/statements")
    ResponseEntity<Statements.ImportReceipt> importStatement(@PathVariable String id,
            @RequestBody List<Statements.Input> lines, Principal actor) {
        var receipt = statements.importLines(id, lines, actor.getName());
        return ResponseEntity.status(receipt.replay() ? 200 : 201).body(receipt);
    }

    @PostMapping("/api/accounts/{id}/statements/{line}/match")
    ResponseEntity<Void> match(@PathVariable String id, @PathVariable long line,
                               @RequestBody MatchRequest request, Principal actor) {
        statements.match(id, line, request.journalId(), request.reason(), actor.getName());
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(Ledger.Rejection.class)
    ResponseEntity<Map<String, String>> rejection(Ledger.Rejection rejected) {
        return ResponseEntity.status(rejected.status).body(Map.of("error", rejected.getMessage()));
    }

    @ExceptionHandler(TransientDataAccessException.class)
    ResponseEntity<Map<String, String>> retryable() {
        return ResponseEntity.status(503).body(Map.of("error", "Database busy. Retry the operation with the same idempotency key."));
    }
}
