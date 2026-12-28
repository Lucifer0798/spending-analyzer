package com.spendinganalyzer.service;

import com.spendinganalyzer.dto.OwedSplit;
import com.spendinganalyzer.dto.RecordedRepayment;
import com.spendinganalyzer.model.SplitRepayment;
import com.spendinganalyzer.model.Transaction;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Who owes you: split charges (V17) with part of them still to come back, and the repayments
 * recorded against them (V33).
 *
 * <p>A charge's <em>owed</em> is its amount less your share; <em>outstanding</em> is owed less what's
 * been repaid. A repayment can be linked to the credit it arrived as (a Zelle from Sam), which then
 * stops counting as income -- {@code SplitRepaymentRepository.REPAID_AMOUNT}, by amount. Spending doesn't
 * change either way: it already counts only your share.
 */
@Service
public class OwedService {

    /** People usually pay you back within weeks; a few days early happens too (paying ahead). */
    static final int SUGGEST_DAYS_BEFORE = 3;
    static final int SUGGEST_DAYS_AFTER = 90;
    static final int MAX_SUGGESTIONS = 3;

    /** Words in a split note that aren't who owes it -- so "Sam owes half" names only Sam. */
    private static final Set<String> NOT_NAMES = Set.of(
            "owes", "owe", "owed", "half", "split", "splits", "with", "and", "the", "for", "ways", "way",
            "each", "between", "paid", "pay", "pays", "back", "from", "our", "his", "her", "their", "them",
            "they", "you", "rest", "share", "shares", "dinner", "lunch", "rent", "trip", "bill", "who", "what",
            "third", "thirds", "quarter", "all", "one", "two", "three", "four", "five", "of", "to");
    /**
     * When it was, which a note mentions as often as who: "Dinner in November with Jo". Left out are
     * the ones that are names as well -- April, May, June, Jan.
     */
    private static final Set<String> TIMES = Set.of(
            "january", "february", "march", "july", "august", "september", "october", "november", "december",
            "feb", "apr", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
            "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
            "mon", "tue", "tues", "wed", "thu", "thur", "thurs", "fri", "sat", "sun",
            "today", "yesterday", "tonight", "morning", "evening", "night", "weekend", "week", "month", "year",
            "last", "next", "this", "since", "until", "before", "after");
    private static final Pattern WORD = Pattern.compile("[A-Za-z]{3,}");

    /**
     * A two-letter name -- Jo, Al, Ed -- counts only written as one, capitalized, and not one of
     * the short words that start a sentence just as often: "Me and Jo" names Jo, not "Me".
     */
    private static final Pattern SHORT_NAME = Pattern.compile("\\b[A-Z][a-z]\\b");
    private static final Set<String> NOT_SHORT_NAMES = Set.of(
            "me", "we", "us", "my", "he", "it", "is", "be", "to", "of", "in", "on", "at", "by", "or", "so",
            "up", "no", "do", "go", "an", "am", "as", "if", "ok", "hi", "oh", "ah", "re", "vs", "pm", "mr", "ms", "dr");

    /** Words in a description a name could match -- two letters and up, so "ZELLE FROM JO K" names Jo. */
    private static final Pattern DESCRIPTION_WORD = Pattern.compile("[A-Za-z]{2,}");

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionRepository transactions;
    private final SplitRepaymentRepository repayments;
    private final RefundPairRepository refundPairs;
    private final TransferPairRepository transferPairs;
    private final Clock clock;

    /** Nothing on a split -- the charge or a repayment -- for this long, and it's worth a nudge. */
    public static final int NUDGE_AFTER_DAYS = 30;

    @Autowired
    public OwedService(NamedParameterJdbcTemplate jdbc, TransactionRepository transactions,
                       SplitRepaymentRepository repayments, RefundPairRepository refundPairs,
                       TransferPairRepository transferPairs) {
        this(jdbc, transactions, repayments, refundPairs, transferPairs, Clock.systemDefaultZone());
    }

    /** Package-private: lets tests fix "today". */
    OwedService(NamedParameterJdbcTemplate jdbc, TransactionRepository transactions,
                SplitRepaymentRepository repayments, RefundPairRepository refundPairs,
                TransferPairRepository transferPairs, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.repayments = repayments;
        this.refundPairs = refundPairs;
        this.transferPairs = transferPairs;
        this.clock = clock;
    }

    /** Outstanding per currency -- amounts in different currencies are never added together. */
    public record CurrencyTotal(String currency, double outstanding, int splits) {}

    /**
     * Someone named in the notes of two or more open splits, for settling them in one go. A note can
     * name several people ("Alex and Sam"), so a split can be in more than one group, and
     * {@code outstanding} is what's still owed on those splits -- not a claim about who owes what.
     *
     * @param suggestions credits from them (or for exactly the total) that could settle the lot
     */
    public record Person(String name, String currency, double outstanding, List<Long> transactionIds,
                         List<Transaction> suggestions) {}

    public record Owed(List<OwedSplit> splits, List<CurrencyTotal> totals, List<Person> people) {}

    private static long cents(double amount) {
        return Math.round(amount * 100);
    }

    /** What isn't yours on a split charge, in cents; zero for anything else. */
    private static long owedCents(Transaction t) {
        if (!"debit".equals(t.type()) || t.splitShare() == null) return 0;
        return Math.max(0, cents(t.amount()) - cents(t.splitShare()));
    }

    /** Split charges with money still to come back, newest first, each with likely repayments. */
    public Owed list(Long accountId) {
        List<Long> ids = jdbc.queryForList("""
                SELECT t.id FROM transactions t
                WHERE t.type = 'debit' AND t.split_share IS NOT NULL
                """ + (accountId != null ? " AND t.account_id = :accountId" : ""),
                new MapSqlParameterSource("accountId", accountId), Long.class);
        // A split where your share is the whole amount owes nothing; the outstanding check below drops it.
        List<Transaction> charges = transactions.findByIds(ids);

        Map<Long, List<SplitRepayment>> byCharge = repayments.findForTransactions(charges.stream().map(Transaction::id).toList())
                .stream().collect(Collectors.groupingBy(SplitRepayment::transactionId));
        Set<Long> creditIds = new HashSet<>();
        byCharge.values().forEach(rows -> rows.forEach(r -> { if (r.repaymentId() != null) creditIds.add(r.repaymentId()); }));
        Map<Long, Transaction> credits = transactions.findByIds(List.copyOf(creditIds)).stream()
                .collect(Collectors.toMap(Transaction::id, Function.identity()));
        List<Transaction> candidates = repaymentCandidates();
        LocalDate today = LocalDate.now(clock);

        List<OwedSplit> open = new ArrayList<>();
        for (Transaction t : charges) {
            List<SplitRepayment> rows = byCharge.getOrDefault(t.id(), List.of());
            long repaidCents = rows.stream().mapToLong(r -> cents(r.amount())).sum();
            long outstanding = Math.max(0, owedCents(t) - repaidCents);
            if (outstanding == 0) continue;
            // Quiet since the later of the charge and its latest repayment: a part paid last week
            // means it's being dealt with.
            String lastActivity = rows.stream().map(SplitRepayment::repaidOn)
                    .filter(d -> d.compareTo(t.date()) > 0).max(String::compareTo).orElse(t.date());
            LocalDate since = parse(lastActivity);
            int quietDays = since == null ? 0 : (int) Math.max(0, ChronoUnit.DAYS.between(since, today));
            open.add(new OwedSplit(t, owedCents(t) / 100.0, repaidCents / 100.0, outstanding / 100.0,
                    rows.stream().map(r -> new OwedSplit.Repayment(r.id(), r.amount(), r.repaidOn(),
                            r.repaymentId() == null ? null : credits.get(r.repaymentId()))).toList(),
                    suggest(t, outstanding, candidates), quietDays, quietDays >= NUDGE_AFTER_DAYS));
        }
        open.sort(Comparator.comparing((OwedSplit s) -> s.transaction().date()).reversed()
                .thenComparing(s -> s.transaction().id(), Comparator.reverseOrder()));

        Map<String, CurrencyTotal> totals = new LinkedHashMap<>();
        for (OwedSplit s : open) {
            String currency = s.transaction().accountCurrency() != null ? s.transaction().accountCurrency() : "USD";
            CurrencyTotal prior = totals.getOrDefault(currency, new CurrencyTotal(currency, 0, 0));
            totals.put(currency, new CurrencyTotal(currency, Money.round2(prior.outstanding() + s.outstanding()),
                    prior.splits() + 1));
        }
        return new Owed(open, List.copyOf(totals.values()), people(open, candidates));
    }

    /** People named in two or more open splits (per currency), most owed first. */
    private List<Person> people(List<OwedSplit> open, List<Transaction> candidates) {
        Map<String, List<OwedSplit>> byPerson = new LinkedHashMap<>();
        for (OwedSplit s : open) {
            String currency = s.transaction().accountCurrency() != null ? s.transaction().accountCurrency() : "USD";
            for (String name : namesIn(s.transaction().splitNote())) {
                byPerson.computeIfAbsent(name + "|" + currency, k -> new ArrayList<>()).add(s);
            }
        }
        List<Person> people = new ArrayList<>();
        for (var e : byPerson.entrySet()) {
            List<OwedSplit> splits = e.getValue();
            if (splits.size() < 2) continue;
            String name = e.getKey().substring(0, e.getKey().indexOf('|'));
            String currency = e.getKey().substring(e.getKey().indexOf('|') + 1);
            long total = splits.stream().mapToLong(s -> cents(s.outstanding())).sum();
            people.add(new Person(Character.toUpperCase(name.charAt(0)) + name.substring(1), currency, total / 100.0,
                    splits.stream().map(s -> s.transaction().id()).sorted().toList(),
                    suggestForPerson(name, currency, splits, total, candidates)));
        }
        people.sort(Comparator.comparingDouble(Person::outstanding).reversed().thenComparing(Person::name));
        return people;
    }

    /**
     * Credits that could settle a person's splits together: in their currency, from a few days
     * before the earliest to {@link #SUGGEST_DAYS_AFTER} after the latest, no more than the total --
     * and naming them, or for exactly the total.
     */
    private List<Transaction> suggestForPerson(String name, String currency, List<OwedSplit> splits, long totalCents,
                                               List<Transaction> candidates) {
        LocalDate first = splits.stream().map(s -> parse(s.transaction().date())).filter(d -> d != null)
                .min(LocalDate::compareTo).orElse(null);
        LocalDate last = splits.stream().map(s -> parse(s.transaction().date())).filter(d -> d != null)
                .max(LocalDate::compareTo).orElse(null);
        if (first == null) return List.of();
        record Scored(Transaction t, int rank, long days) {}
        List<Scored> scored = new ArrayList<>();
        for (Transaction c : candidates) {
            if (!currency.equals(c.accountCurrency() != null ? c.accountCurrency() : "USD")) continue;
            LocalDate d = parse(c.date());
            if (d == null || d.isBefore(first.minusDays(SUGGEST_DAYS_BEFORE)) || d.isAfter(last.plusDays(SUGGEST_DAYS_AFTER))) continue;
            if (cents(c.amount()) > totalCents) continue;
            boolean named = mentions(c.description(), Set.of(name));
            boolean exact = cents(c.amount()) == totalCents;
            if (!named && !exact) continue;
            scored.add(new Scored(c, named && exact ? 0 : named ? 1 : 2, Math.abs(ChronoUnit.DAYS.between(last, d))));
        }
        return scored.stream()
                .sorted(Comparator.comparingInt(Scored::rank).thenComparingLong(Scored::days).thenComparingLong(s -> s.t().id()))
                .limit(MAX_SUGGESTIONS)
                .map(Scored::t)
                .toList();
    }

    /**
     * Settles several split charges at once. With {@code repaymentId}, that credit is spread over
     * them, the oldest charge first, each taking what's outstanding on it until the credit runs out
     * -- so a credit may leave the newest only part paid. It can't be more than they owe together.
     * Without one, each is marked paid back in full on {@code repaidOn} (default: today).
     *
     * @return the ids of the repayments recorded, for undoing them together
     */
    @Transactional
    public List<Long> settle(List<Long> transactionIds, Long repaymentId, String repaidOn) {
        if (transactionIds == null || transactionIds.isEmpty()) {
            throw new IllegalArgumentException("transactionIds is required and must not be empty.");
        }
        Map<Long, Double> repaidSoFar = repayments.repaidByTransaction(transactionIds);
        record Open(Transaction t, long outstanding) {}
        List<Open> open = new ArrayList<>();
        for (long id : new java.util.LinkedHashSet<>(transactionIds)) {
            Transaction t = transactions.findById(id).orElseThrow(() -> new NoSuchElementException("Transaction not found."));
            long owed = owedCents(t);
            if (owed == 0) throw new IllegalArgumentException("Only a split charge has money owed on it.");
            long outstanding = owed - (repaidSoFar.containsKey(id) ? cents(repaidSoFar.get(id)) : 0);
            if (outstanding > 0) open.add(new Open(t, outstanding));
        }
        if (open.isEmpty()) throw new IllegalArgumentException("Nothing is outstanding on these charges.");
        String currency = open.get(0).t().accountCurrency();
        if (open.stream().anyMatch(o -> !java.util.Objects.equals(o.t().accountCurrency(), currency))) {
            throw new IllegalArgumentException("These charges are in different currencies.");
        }
        open.sort(Comparator.comparing((Open o) -> o.t().date()).thenComparingLong(o -> o.t().id()));

        List<Long> recorded = new ArrayList<>();
        if (repaymentId == null) {
            String on = repaidOn == null || repaidOn.isBlank() ? LocalDate.now(clock).toString() : repaidOn.trim();
            if (parse(on) == null) throw new IllegalArgumentException("repaidOn must be a date like 2026-11-25.");
            for (Open o : open) recorded.add(repayments.insert(o.t().id(), o.outstanding() / 100.0, on, null));
            return recorded;
        }

        Transaction credit = usableCredit(repaymentId, currency);
        long left = cents(credit.amount());
        long total = open.stream().mapToLong(Open::outstanding).sum();
        if (left > total) throw new IllegalArgumentException("That credit is more than what's owed on these charges together.");
        for (Open o : open) {
            if (left == 0) break;
            long take = Math.min(left, o.outstanding());
            recorded.add(repayments.insert(o.t().id(), take / 100.0, credit.date(), repaymentId));
            left -= take;
        }
        return recorded;
    }

    /** The credit, if it can be recorded as a repayment in {@code currency} -- otherwise why not. */
    private Transaction usableCredit(long repaymentId, String currency) {
        Transaction credit = transactions.findById(repaymentId)
                .orElseThrow(() -> new NoSuchElementException("That credit no longer exists."));
        if (!"credit".equals(credit.type())) throw new IllegalArgumentException("A repayment is money coming in.");
        if (credit.splitShare() != null) throw new IllegalArgumentException("A split transaction can't be a repayment.");
        if (repayments.linkedRepaymentIds().contains(repaymentId)) {
            throw new IllegalArgumentException("That credit is already a repayment.");
        }
        if (refundPairs.confirmedRefundIds().contains(repaymentId)) {
            throw new IllegalArgumentException("That credit is a refund of a purchase.");
        }
        if (transferPairs.confirmedTransactionIds().contains(repaymentId)) {
            throw new IllegalArgumentException("That credit is half of a transfer between your accounts.");
        }
        if (currency != null && !currency.equals(credit.accountCurrency())) {
            throw new IllegalArgumentException("That credit is in a different currency.");
        }
        return credit;
    }

    /**
     * Every payment recorded as money paid back, the most recent first -- settled splits' included,
     * which the Owed card no longer shows. Rows from one credit are one payment.
     */
    public List<RecordedRepayment> history() {
        Map<String, List<SplitRepayment>> payments = new LinkedHashMap<>();
        for (SplitRepayment r : repayments.findAll()) {
            payments.computeIfAbsent(r.repaymentId() != null ? "credit:" + r.repaymentId() : "row:" + r.id(),
                    k -> new ArrayList<>()).add(r);
        }
        Set<Long> ids = new HashSet<>();
        payments.values().forEach(rows -> rows.forEach(r -> {
            ids.add(r.transactionId());
            if (r.repaymentId() != null) ids.add(r.repaymentId());
        }));
        Map<Long, Transaction> byId = transactions.findByIds(List.copyOf(ids)).stream()
                .collect(Collectors.toMap(Transaction::id, Function.identity()));

        return payments.values().stream()
                .map(rows -> new RecordedRepayment(
                        rows.stream().map(SplitRepayment::id).toList(),
                        rows.get(0).repaidOn(),
                        rows.stream().mapToLong(r -> cents(r.amount())).sum() / 100.0,
                        rows.get(0).repaymentId() == null ? null : byId.get(rows.get(0).repaymentId()),
                        rows.stream().filter(r -> byId.containsKey(r.transactionId()))
                                .map(r -> new RecordedRepayment.Part(r.amount(), byId.get(r.transactionId()))).toList()))
                .sorted(Comparator.comparing(RecordedRepayment::repaidOn).reversed()
                        .thenComparing(r -> r.ids().get(0), Comparator.reverseOrder()))
                .toList();
    }

    /** Takes several recorded repayments back together -- the Undo after settling, or from the history. */
    @Transactional
    public int undoAll(List<Long> repaymentRecordIds) {
        int undone = 0;
        for (long id : repaymentRecordIds) if (repayments.delete(id)) undone++;
        return undone;
    }

    /** Credits that could be a repayment: unsplit, not a transfer, not a refund, not linked already. */
    private List<Transaction> repaymentCandidates() {
        List<Long> ids = jdbc.queryForList("""
                SELECT t.id FROM transactions t
                LEFT JOIN categories c ON c.name = t.category
                WHERE t.type = 'credit' AND t.split_share IS NULL
                  AND COALESCE(c.is_transfer, 0) = 0
                  AND NOT EXISTS (SELECT 1 FROM split_repayments sr WHERE sr.repayment_id = t.id)
                """ + "  AND " + RefundPairRepository.NOT_A_REFUND, new MapSqlParameterSource(), Long.class);
        return transactions.findByIds(ids);
    }

    /**
     * The people a split note names: its words of three letters or more, less the ones that say what
     * the split is ("owes", "half"), plus capitalized two-letter names (Jo, Al) that aren't common
     * short words ("Me", "Up").
     */
    static Set<String> namesIn(String note) {
        Set<String> names = new HashSet<>();
        if (note == null) return names;
        if (hasCapitalizedName(note)) return capitalizedNames(note);
        Matcher m = WORD.matcher(note);
        while (m.find()) {
            String word = m.group().toLowerCase(Locale.ROOT);
            if (nameLike(word)) names.add(word);
        }
        Matcher shortName = SHORT_NAME.matcher(note);
        while (shortName.find()) {
            String word = shortName.group().toLowerCase(Locale.ROOT);
            if (nameLike(word)) names.add(word);
        }
        return names;
    }

    /** A Title-case word, as names are written: "Jo", "Priya" -- not "JO", not "jo". */
    private static final Pattern TITLE_WORD = Pattern.compile("\\b[A-Z][a-z]+\\b");
    /** What follows a name at the start of a note: "Sam and Jo", "Sam, Jo", "Sam/Jo", "Sam owes", "Sam's share". */
    private static final Pattern AFTER_A_LEADING_NAME = Pattern.compile("^(\\s*[,&+/]|\\s+(and|owes?|paid|pays)\\b|'s\\b)");
    /** Someone's part, written after their name: "Sam $20", "Sam: half", "Sam (50%)", "Sam the rest". */
    private static final Pattern PART = Pattern.compile("^\\s*(?:[:(-]\\s*)?"
            + "(\\p{Sc}?\\d[\\d.,/]*|(an? |one )?(half|third|quarter)\\b|(the )?rest\\b|(his|her|their) (half|share|part)\\b)");

    private static boolean nameLike(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return w.length() == 2 ? !NOT_SHORT_NAMES.contains(w) : !NOT_NAMES.contains(w) && !TIMES.contains(w);
    }

    /**
     * Whether the note writes a name capitalized somewhere past its first word -- "Movie with Jo".
     * Then capitalization is the signal, and a note's capitalized first word is only a sentence
     * starting ("Movie", "Concert") unless it reads like a name.
     */
    private static boolean hasCapitalizedName(String note) {
        Matcher m = TITLE_WORD.matcher(note);
        while (m.find()) {
            if (m.start() > firstWordStart(note) && nameLike(m.group())) return true;
        }
        return false;
    }

    private static int firstWordStart(String note) {
        Matcher first = Pattern.compile("[A-Za-z]").matcher(note);
        return first.find() ? first.start() : 0;
    }

    /**
     * The capitalized names in a note that writes them so: every Title-case word past the first
     * that isn't one of the words saying what the split is, and the first word only when what
     * follows it reads like a name -- "Sam and Jo", "Sam, Jo and Al", "Sam owes" -- not "Movie with".
     * A part does too, if someone else has one: "Sam $20, Jo $10", but not "Tickets 2, Jo".
     */
    private static Set<String> capitalizedNames(String note) {
        Set<String> names = new HashSet<>();
        int first = firstWordStart(note);
        String firstWithPart = null;
        boolean anotherWithPart = false;
        Matcher m = TITLE_WORD.matcher(note);
        while (m.find()) {
            if (!nameLike(m.group())) continue;
            String name = m.group().toLowerCase(Locale.ROOT);
            String after = note.substring(m.end());
            boolean withPart = PART.matcher(after).find();
            if (m.start() == first && !AFTER_A_LEADING_NAME.matcher(after).find()) {
                if (withPart) firstWithPart = name;
                continue;
            }
            anotherWithPart |= withPart;
            names.add(name);
        }
        if (firstWithPart != null && anotherWithPart) names.add(firstWithPart);
        return names;
    }

    private static boolean mentions(String description, Set<String> names) {
        Matcher m = DESCRIPTION_WORD.matcher(description);
        while (m.find()) {
            if (names.contains(m.group().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * Likely repayments of {@code charge}: in its currency, from a few days before it to
     * {@link #SUGGEST_DAYS_AFTER} after, no more than what's outstanding -- and either from someone
     * its note names or for exactly what's outstanding. Both first, then a name, then the amount;
     * nearest in date within each.
     */
    private List<Transaction> suggest(Transaction charge, long outstandingCents, List<Transaction> candidates) {
        LocalDate chargeDate = parse(charge.date());
        if (chargeDate == null) return List.of();
        Set<String> names = namesIn(charge.splitNote());
        record Scored(Transaction t, int rank, long days) {}
        List<Scored> scored = new ArrayList<>();
        for (Transaction c : candidates) {
            if (charge.accountCurrency() != null && !charge.accountCurrency().equals(c.accountCurrency())) continue;
            LocalDate d = parse(c.date());
            if (d == null) continue;
            long days = ChronoUnit.DAYS.between(chargeDate, d);
            if (days < -SUGGEST_DAYS_BEFORE || days > SUGGEST_DAYS_AFTER) continue;
            if (cents(c.amount()) > outstandingCents) continue;
            boolean named = !names.isEmpty() && mentions(c.description(), names);
            boolean exact = cents(c.amount()) == outstandingCents;
            if (!named && !exact) continue;
            scored.add(new Scored(c, named && exact ? 0 : named ? 1 : 2, Math.abs(days)));
        }
        return scored.stream()
                .sorted(Comparator.comparingInt(Scored::rank).thenComparingLong(Scored::days)
                        .thenComparingLong(s -> s.t().id()))
                .limit(MAX_SUGGESTIONS)
                .map(Scored::t)
                .toList();
    }

    /**
     * Records money paid back toward split charge {@code transactionId}. With {@code repaymentId},
     * it's that credit -- its amount and date; otherwise {@code amount} (default: everything
     * outstanding) on {@code repaidOn} (default: today).
     *
     * @return the new repayment's id
     * @throws NoSuchElementException   the charge (or the credit) doesn't exist
     * @throws IllegalArgumentException it can't be recorded, with why
     */
    @Transactional
    public long record(long transactionId, Double amount, Long repaymentId, String repaidOn) {
        Transaction charge = transactions.findById(transactionId)
                .orElseThrow(() -> new NoSuchElementException("Transaction not found."));
        long owed = owedCents(charge);
        if (owed == 0) throw new IllegalArgumentException("Only a split charge has money owed on it.");
        Double repaidSoFar = repayments.repaidByTransaction(List.of(transactionId)).get(transactionId);
        long repaid = repaidSoFar == null ? 0 : cents(repaidSoFar);
        long outstanding = owed - repaid;
        if (outstanding <= 0) throw new IllegalArgumentException("Nothing is outstanding on this charge.");

        if (repaymentId != null) {
            Transaction credit = usableCredit(repaymentId, charge.accountCurrency());
            if (cents(credit.amount()) > outstanding) {
                throw new IllegalArgumentException("That credit is more than what's still owed on this charge.");
            }
            return repayments.insert(transactionId, credit.amount(), credit.date(), repaymentId);
        }

        long paid = amount == null ? outstanding : cents(amount);
        if (paid <= 0) throw new IllegalArgumentException("amount must be greater than zero.");
        if (paid > outstanding) throw new IllegalArgumentException("That's more than what's still owed on this charge.");
        String on = repaidOn == null || repaidOn.isBlank() ? LocalDate.now(clock).toString() : repaidOn.trim();
        if (parse(on) == null) throw new IllegalArgumentException("repaidOn must be a date like 2026-11-25.");
        return repayments.insert(transactionId, paid / 100.0, on, null);
    }

    /** Takes a recorded repayment back. False for an unknown id. */
    public boolean undo(long repaymentRecordId) {
        return repayments.delete(repaymentRecordId);
    }

    private static LocalDate parse(String date) {
        try {
            return LocalDate.parse(date);
        } catch (DateTimeParseException | NullPointerException e) {
            return null;
        }
    }
}
