package com.spendinganalyzer.service;

import com.spendinganalyzer.controller.OwedController;
import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.model.SplitRepayment;
import com.spendinganalyzer.model.Transaction;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Settling up with a person: their splits grouped, and one payment spread over several. */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class SettleUpTest {

    @Autowired private OwedService owed;
    @Autowired private OwedController api;
    @Autowired private SplitRepaymentRepository repayments;
    @Autowired private RefundPairRepository refundPairs;
    @Autowired private TransferPairRepository transferPairs;
    @Autowired private TransactionRepository transactions;
    @Autowired private AccountRepository accounts;
    @Autowired private StatsService stats;
    @Autowired private NamedParameterJdbcTemplate jdbc;

    private long add(String date, String description, double amount, String type, String category, long accountId) {
        transactions.insertBatch(List.of(new ParsedTransaction(date, description, amount, type, category)),
                "settle-test", accountId);
        return jdbc.queryForObject("SELECT MAX(id) FROM transactions", new MapSqlParameterSource(), Long.class);
    }

    private long split(String date, String description, double amount, double share, String note) {
        long id = add(date, description, amount, "debit", "Dining & Coffee", Account.DEFAULT_ID);
        transactions.updateSplit(id, share, note);
        return id;
    }

    private double outstanding(long id) {
        return owed.list(null).splits().stream().filter(s -> s.transaction().id() == id)
                .mapToDouble(s -> s.outstanding()).findFirst().orElse(0);
    }

    @Test
    @DisplayName("someone named in two or more open splits is grouped, with what's outstanding on them and payments from them")
    void groupsByPerson() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Dinner with Sam and Alex");
        split("2026-05-12", "CINEMA", 30, 15, "Alex owes half");
        split("2026-05-13", "PIZZA", 20, 10, "Kim owes half");                // Kim, once: no group
        long zelle = add("2026-05-20", "ZELLE FROM SAM K", 75, "credit", "Income", Account.DEFAULT_ID);
        add("2026-05-21", "ZELLE FROM SAM K", 200, "credit", "Income", Account.DEFAULT_ID);   // more than owed
        add("2026-05-22", "ZELLE FROM PAT", 50, "credit", "Income", Account.DEFAULT_ID);      // someone else

        List<OwedService.Person> people = owed.list(null).people();
        assertThat(people).extracting(OwedService.Person::name).containsExactly("Sam", "Alex");
        OwedService.Person sam = people.get(0);
        assertThat(sam.outstanding()).isEqualTo(105.0);
        assertThat(sam.transactionIds()).containsExactly(first, second);
        assertThat(sam.suggestions()).extracting(Transaction::id).containsExactly(zelle);
    }

    @Test
    @DisplayName("one payment is spread over several splits, oldest first, and leaves income")
    void oneCreditManySplits() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");      // 45 owed
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Sam owes the rest");  // 60 owed
        long zelle = add("2026-05-20", "ZELLE FROM SAM", 75, "credit", "Income", Account.DEFAULT_ID);
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isEqualTo(75.0);

        List<Long> recorded = owed.settle(List.of(second, first), zelle, null);

        assertThat(recorded).hasSize(2);
        assertThat(repayments.findForTransactions(List.of(first, second)))
                .extracting(SplitRepayment::transactionId, SplitRepayment::amount, SplitRepayment::repaidOn, SplitRepayment::repaymentId)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(first, 45.0, "2026-05-20", zelle),
                        org.assertj.core.groups.Tuple.tuple(second, 30.0, "2026-05-20", zelle));
        assertThat(outstanding(first)).isZero();
        assertThat(outstanding(second)).isEqualTo(30.0);
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isZero();

        assertThatThrownBy(() -> owed.settle(List.of(second), zelle, null)).hasMessage("That credit is already a repayment.");
        assertThat(owed.undoAll(recorded)).isEqualTo(2);
        assertThat(outstanding(first)).isEqualTo(45.0);
        assertThat(outstanding(second)).isEqualTo(60.0);
    }

    @Test
    @DisplayName("without a payment, each split is paid back in full on the day")
    void settleAllInFull() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Sam owes the rest");
        Clock clock = Clock.fixed(LocalDate.parse("2026-06-02").atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);
        OwedService onTheDay = new OwedService(jdbc, transactions, repayments, refundPairs, transferPairs, clock);

        onTheDay.settle(List.of(first, second), null, null);

        assertThat(owed.list(null).splits()).isEmpty();
        assertThat(repayments.findForTransactions(List.of(first, second))).extracting(SplitRepayment::repaidOn)
                .containsOnly("2026-06-02");
    }

    @Test
    @DisplayName("settling refuses what doesn't fit, with why")
    void refusals() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Sam owes the rest");
        long groceries = add("2026-05-02", "GROCER", 40, "debit", "Groceries", Account.DEFAULT_ID);
        long big = add("2026-05-20", "ZELLE FROM SAM", 120, "credit", "Income", Account.DEFAULT_ID);
        long euros = accounts.create("Euro card", "credit_card", "EUR").id();
        long abroad = add("2026-05-11", "CAFE PARIS", 40, "debit", "Dining & Coffee", euros);
        transactions.updateSplit(abroad, 20.0, "Sam owes half");

        assertThatThrownBy(() -> owed.settle(List.of(first, second), big, null))
                .hasMessage("That credit is more than what's owed on these charges together.");
        assertThatThrownBy(() -> owed.settle(List.of(first, abroad), null, null))
                .hasMessage("These charges are in different currencies.");
        assertThatThrownBy(() -> owed.settle(List.of(first, groceries), null, null))
                .hasMessage("Only a split charge has money owed on it.");
        assertThatThrownBy(() -> owed.settle(List.of(), null, null))
                .hasMessage("transactionIds is required and must not be empty.");
        owed.settle(List.of(first), null, null);
        assertThatThrownBy(() -> owed.settle(List.of(first), null, null))
                .hasMessage("Nothing is outstanding on these charges.");
        assertThat(repayments.findForTransactions(List.of(second))).isEmpty();   // a refusal records nothing

        assertThat(api.settle(Map.of("transactionIds", List.of(second), "repaymentId", "x")).getStatusCode().value()).isEqualTo(400);
        assertThat(api.settle(Map.of("transactionIds", List.of(999_999))).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("a payment spread over splits leaves income by amount: clearing one split brings back just its part")
    void incomeByAmount() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");      // 45 owed
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Sam owes the rest");  // 60 owed
        long zelle = add("2026-05-20", "ZELLE FROM SAM", 75, "credit", "Income", Account.DEFAULT_ID);
        add("2026-05-28", "PAYROLL", 1000, "credit", "Income", Account.DEFAULT_ID);
        owed.settle(List.of(first, second), zelle, null);                            // 45 + 30
        assertThat(income()).isEqualTo(1000.0);
        assertThat(incomeRows()).containsExactly("PAYROLL");

        transactions.updateSplit(first, null, null);       // its 45 is the credit's own again
        assertThat(income()).isEqualTo(1045.0);
        assertThat(incomeRows()).containsExactlyInAnyOrder("PAYROLL", "ZELLE FROM SAM");

        transactions.updateSplit(second, null, null);
        assertThat(income()).isEqualTo(1075.0);

        transactions.updateSplit(first, 45.0, "Sam owes half");
        assertThat(income()).isEqualTo(1030.0);
    }

    private double income() {
        return stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL);
    }

    private List<String> incomeRows() {
        return transactions.findIncomeTransactions(Account.DEFAULT_ID, DateRange.ALL).stream()
                .map(Transaction::description).toList();
    }

    @Test
    @DisplayName("a two-letter name groups splits and finds the payment that names them")
    void shortNames() {
        long first = split("2026-06-01", "NOODLE BAR", 40, 20, "Jo owes half");
        long second = split("2026-06-08", "CINEMA", 30, 15, "Movie with Jo");
        long zelle = add("2026-06-12", "ZELLE FROM JO K", 25, "credit", "Income", Account.DEFAULT_ID);   // not the total: found by name
        add("2026-06-13", "ZELLE TO US BANK", 20, "credit", "Income", Account.DEFAULT_ID);   // "US" names nobody

        OwedService.Person jo = owed.list(null).people().stream().filter(p -> p.name().equals("Jo")).findFirst().orElseThrow();
        assertThat(jo.transactionIds()).containsExactly(first, second);
        assertThat(jo.outstanding()).isEqualTo(35.0);
        assertThat(jo.suggestions()).extracting(Transaction::id).containsExactly(zelle);
    }

    @Test
    @DisplayName("the history lists every payment, settled splits included; one that covered several splits is one entry, undone whole")
    void history() {
        long first = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");
        long second = split("2026-05-10", "TAPAS BAR", 90, 30, "Sam owes the rest");
        long zelle = add("2026-05-20", "ZELLE FROM SAM", 75, "credit", "Income", Account.DEFAULT_ID);
        owed.settle(List.of(first, second), zelle, null);          // 45 + 30
        owed.record(second, 10.0, null, "2026-06-01");
        owed.record(second, null, null, "2026-06-01");             // the last 20: everything's settled
        assertThat(owed.list(null).splits()).isEmpty();

        var all = owed.history();
        assertThat(all).extracting(r -> r.amount()).containsExactly(20.0, 10.0, 75.0);
        var payment = all.get(2);
        assertThat(payment.repaidOn()).isEqualTo("2026-05-20");
        assertThat(payment.credit().id()).isEqualTo(zelle);
        assertThat(payment.ids()).hasSize(2);
        assertThat(payment.parts()).extracting(p -> p.charge().id(), p -> p.amount()).containsExactly(
                org.assertj.core.groups.Tuple.tuple(first, 45.0), org.assertj.core.groups.Tuple.tuple(second, 30.0));
        assertThat(all.get(0).credit()).isNull();

        owed.undoAll(payment.ids());
        assertThat(owed.history()).extracting(r -> r.amount()).containsExactly(20.0, 10.0);
        assertThat(outstanding(first)).isEqualTo(45.0);
        assertThat(outstanding(second)).isEqualTo(30.0);
        assertThat(owed.settle(List.of(first, second), zelle, null)).hasSize(2);   // free to record again
    }

    @Test
    @DisplayName("a repayment on a charge no longer split stays in the history, so it can still be undone")
    void historyKeepsUnsplitCharges() {
        long dinner = split("2026-05-01", "TRATTORIA", 90, 45, "Sam owes half");
        owed.record(dinner, 45.0, null, "2026-05-08");
        transactions.updateSplit(dinner, null, null);

        assertThat(owed.history()).singleElement()
                .satisfies(r -> assertThat(r.parts().get(0).charge().splitShare()).isNull());
        assertThat((List<?>) api.history().get("repayments")).hasSize(1);
    }
}
