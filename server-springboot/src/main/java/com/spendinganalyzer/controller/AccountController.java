package com.spendinganalyzer.controller;

import com.spendinganalyzer.dto.ErrorResponse;
import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.repository.AccountBalanceRepository;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.ChallengeRepository;
import com.spendinganalyzer.repository.FilterPresetRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Currency;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class AccountController {

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final AccountBalanceRepository accountBalanceRepository;
    private final FilterPresetRepository filterPresetRepository;
    private final ChallengeRepository challengeRepository;

    public AccountController(
            AccountRepository accountRepository,
            TransactionRepository transactionRepository,
            AccountBalanceRepository accountBalanceRepository,
            FilterPresetRepository filterPresetRepository,
            ChallengeRepository challengeRepository
    ) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.accountBalanceRepository = accountBalanceRepository;
        this.filterPresetRepository = filterPresetRepository;
        this.challengeRepository = challengeRepository;
    }

    public record AccountWithCount(
            long id, String name, String type, boolean archived,
            String created_at, String currency, int transactionCount
    ) {}

    @GetMapping("/accounts")
    public Map<String, Object> list(@RequestParam(defaultValue = "false") boolean includeArchived) {
        List<AccountWithCount> accounts = accountRepository.findAll(includeArchived).stream()
                .map(a -> new AccountWithCount(a.id(), a.name(), a.type(), a.archived(), a.createdAt(),
                        a.currency(), accountRepository.transactionCount(a.id())))
                .toList();
        return Map.of("accounts", accounts, "types", Account.TYPES, "currencies", Account.CURRENCIES);
    }

    @PostMapping("/accounts")
    public ResponseEntity<?> create(@RequestBody Map<String, String> body) {
        String name = body.get("name") == null ? "" : body.get("name").trim();
        // Not getOrDefault: a null sent for either is as good as leaving it out.
        String type = body.get("type") != null ? body.get("type") : "checking";
        String currency = body.get("currency") != null ? body.get("currency") : "USD";

        if (name.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("name is required."));
        }
        if (!Account.TYPES.contains(type)) {
            return ResponseEntity.badRequest()
                    .body(new ErrorResponse("type must be one of: " + String.join(", ", Account.TYPES)));
        }
        if (!isValidCurrency(currency)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("currency must be a valid ISO 4217 code."));
        }
        if (accountRepository.nameExists(name, null)) {
            return ResponseEntity.status(409).body(new ErrorResponse("An account named '" + name + "' already exists."));
        }

        return ResponseEntity.ok(accountRepository.create(name, type, currency.toUpperCase()));
    }

    @PatchMapping("/accounts/{id}")
    public ResponseEntity<?> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (accountRepository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Account not found."));
        }

        String name = body.get("name") instanceof String s && !s.isBlank() ? s.trim() : null;
        String type = body.get("type") instanceof String s ? s : null;
        Boolean archived = body.get("archived") instanceof Boolean b ? b : null;
        String currency = body.get("currency") instanceof String s ? s : null;

        if (type != null && !Account.TYPES.contains(type)) {
            return ResponseEntity.badRequest()
                    .body(new ErrorResponse("type must be one of: " + String.join(", ", Account.TYPES)));
        }
        if (currency != null && !isValidCurrency(currency)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("currency must be a valid ISO 4217 code."));
        }
        if (name != null && accountRepository.nameExists(name, id)) {
            return ResponseEntity.status(409).body(new ErrorResponse("An account named '" + name + "' already exists."));
        }

        accountRepository.update(id, name, type, archived, currency != null ? currency.toUpperCase() : null);
        return ResponseEntity.ok(accountRepository.findById(id).orElseThrow());
    }

    private static boolean isValidCurrency(String code) {
        try {
            Currency.getInstance(code.toUpperCase());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Deleting an account moves its transactions to the default account rather than
     * deleting them, so a mis-named account can be cleaned up without losing history. Refused when the
     * two are in different currencies: amounts carry no currency of their own, so 400 euros would
     * become 400 dollars. Its balances go with it, and so do challenges about it, which would be left
     * watching an account with nothing in it -- and so counted as kept.
     */
    @DeleteMapping("/accounts/{id}")
    @Transactional
    public ResponseEntity<?> delete(@PathVariable long id) {
        if (id == Account.DEFAULT_ID) {
            return ResponseEntity.badRequest()
                    .body(new ErrorResponse("The default account cannot be deleted."));
        }
        var account = accountRepository.findById(id);
        if (account.isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Account not found."));
        }

        int moved = accountRepository.transactionCount(id);
        Account defaultAccount = accountRepository.findById(Account.DEFAULT_ID).orElseThrow();
        if (moved > 0 && !account.get().currency().equals(defaultAccount.currency())) {
            return ResponseEntity.badRequest().body(new ErrorResponse(account.get().name() + "'s "
                    + (moved == 1 ? "transaction is" : moved + " transactions are") + " in " + account.get().currency()
                    + ", so " + (moved == 1 ? "it" : "they") + " can't move to " + defaultAccount.name() + ", which is in "
                    + defaultAccount.currency() + ". Archive the account instead, or delete its transactions first."));
        }
        transactionRepository.reassignAccount(id, Account.DEFAULT_ID);
        accountRepository.delete(id);
        accountBalanceRepository.deleteByAccountId(id);
        filterPresetRepository.clearAccountReference(id);
        challengeRepository.deleteByAccountId(id);

        return ResponseEntity.ok(Map.of("ok", true, "transactionsMovedToDefault", moved));
    }

    /**
     * Logs an account's balance as of a date, for net worth tracking. Upsert rather than separate
     * create/update calls: "Checking is $5,230 today" is one intent, and a second entry the same
     * day is a correction, not a second fact. The number is taken literally — a credit card with
     * an outstanding bill is logged as negative, with no automatic sign-flip based on account type.
     */
    @PostMapping("/accounts/{id}/balances")
    public ResponseEntity<?> logBalance(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (accountRepository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Account not found."));
        }

        String date = body.get("date") instanceof String s ? s.trim() : "";
        Double balance = body.get("balance") instanceof Number n ? n.doubleValue() : null;

        if (date.isEmpty()) {
            return ResponseEntity.badRequest().body(new ErrorResponse("date is required."));
        }
        if (!isValidDate(date)) {
            return ResponseEntity.badRequest().body(new ErrorResponse("date must be in YYYY-MM-DD form."));
        }
        if (balance == null) {
            return ResponseEntity.badRequest().body(new ErrorResponse("balance is required."));
        }

        return ResponseEntity.ok(accountBalanceRepository.upsert(id, date, balance));
    }

    /** An account's own balance history, for the log shown alongside it. */
    @GetMapping("/accounts/{id}/balances")
    public ResponseEntity<?> listBalances(@PathVariable long id) {
        if (accountRepository.findById(id).isEmpty()) {
            return ResponseEntity.status(404).body(new ErrorResponse("Account not found."));
        }
        return ResponseEntity.ok(accountBalanceRepository.findByAccountId(id));
    }

    /** Removes one logged balance — undoing a mistaken entry rather than editing it in place. */
    @DeleteMapping("/accounts/{id}/balances/{balanceId}")
    public ResponseEntity<?> deleteBalance(@PathVariable long id, @PathVariable long balanceId) {
        if (!accountBalanceRepository.delete(balanceId)) {
            return ResponseEntity.status(404).body(new ErrorResponse("Balance entry not found."));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private static boolean isValidDate(String s) {
        try {
            LocalDate.parse(s);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }
}
