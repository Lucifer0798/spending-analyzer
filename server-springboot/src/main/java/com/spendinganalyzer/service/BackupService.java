package com.spendinganalyzer.service;

import com.spendinganalyzer.dto.BackupData;
import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.repository.AccountBalanceRepository;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.BudgetRepository;
import com.spendinganalyzer.repository.CategoryRepository;
import com.spendinganalyzer.repository.ChallengeRepository;
import com.spendinganalyzer.repository.DuplicateDismissalRepository;
import com.spendinganalyzer.repository.MerchantNameRepository;
import com.spendinganalyzer.repository.FilterPresetRepository;
import com.spendinganalyzer.repository.GoalContributionRepository;
import com.spendinganalyzer.repository.GoalRepository;
import com.spendinganalyzer.repository.MerchantCategoryRepository;
import com.spendinganalyzer.repository.KeywordRuleRepository;
import com.spendinganalyzer.repository.NetWorthTargetRepository;
import com.spendinganalyzer.repository.PredictionsCacheRepository;
import com.spendinganalyzer.repository.RecurringOverrideRepository;
import com.spendinganalyzer.repository.TagRepository;
import com.spendinganalyzer.repository.TransactionReceiptRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.TreeSet;

/**
 * Everything worth backing up, as one JSON file, and the other direction: replacing every table
 * it covers with exactly what a file holds. A restore, not a merge — see {@link
 * com.spendinganalyzer.controller.BackupController} for why that's the deliberate choice.
 */
@Service
public class BackupService {

    /** Exports are unpaged for the same reason the CSV exports are: a partial backup is worse than none. */
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    private final AccountRepository accounts;
    private final CategoryRepository categories;
    private final TransactionRepository transactions;
    private final MerchantCategoryRepository merchants;
    private final BudgetRepository budgets;
    private final RecurringOverrideRepository recurringOverrides;
    private final GoalRepository goals;
    private final GoalContributionRepository goalContributions;
    private final TagRepository tags;
    private final AccountBalanceRepository accountBalances;
    private final FilterPresetRepository filterPresets;
    private final PredictionsCacheRepository predictionsCache;
    private final TransactionReceiptRepository transactionReceipts;
    private final NetWorthTargetRepository netWorthTarget;
    private final KeywordRuleRepository keywordRules;
    private final TransferPairRepository transferPairs;
    private final RefundPairRepository refundPairs;
    private final SplitRepaymentRepository splitRepayments;
    private final DuplicateDismissalRepository duplicateDismissals;
    private final MerchantNameRepository merchantNames;
    private final ChallengeRepository challenges;
    private final ChangeLogService changeLog;

    public BackupService(
            AccountRepository accounts,
            CategoryRepository categories,
            TransactionRepository transactions,
            MerchantCategoryRepository merchants,
            BudgetRepository budgets,
            RecurringOverrideRepository recurringOverrides,
            GoalRepository goals,
            GoalContributionRepository goalContributions,
            TagRepository tags,
            AccountBalanceRepository accountBalances,
            FilterPresetRepository filterPresets,
            PredictionsCacheRepository predictionsCache,
            TransactionReceiptRepository transactionReceipts,
            NetWorthTargetRepository netWorthTarget,
            KeywordRuleRepository keywordRules,
            TransferPairRepository transferPairs,
            RefundPairRepository refundPairs,
            SplitRepaymentRepository splitRepayments,
            DuplicateDismissalRepository duplicateDismissals,
            MerchantNameRepository merchantNames,
            ChallengeRepository challenges,
            ChangeLogService changeLog
    ) {
        this.accounts = accounts;
        this.categories = categories;
        this.transactions = transactions;
        this.merchants = merchants;
        this.budgets = budgets;
        this.recurringOverrides = recurringOverrides;
        this.goals = goals;
        this.goalContributions = goalContributions;
        this.tags = tags;
        this.accountBalances = accountBalances;
        this.filterPresets = filterPresets;
        this.predictionsCache = predictionsCache;
        this.transactionReceipts = transactionReceipts;
        this.netWorthTarget = netWorthTarget;
        this.keywordRules = keywordRules;
        this.transferPairs = transferPairs;
        this.refundPairs = refundPairs;
        this.splitRepayments = splitRepayments;
        this.duplicateDismissals = duplicateDismissals;
        this.merchantNames = merchantNames;
        this.challenges = challenges;
        this.changeLog = changeLog;
    }

    public record BackupSummary(
            int accounts,
            int categories,
            int transactions,
            int merchantCategories,
            int budgets,
            int recurringOverrides,
            int goals,
            int goalContributions,
            int tags,
            int accountBalances,
            int filterPresets,
            int transactionReceipts,
            boolean netWorthTarget,
            int keywordRules,
            int transferPairs,
            int duplicateDismissals,
            int merchantNames,
            int challenges,
            int refundPairs,
            int splitRepayments
    ) {}

    /** In one transaction, so a change saved halfway through can't leave its pieces out of step with each other. */
    @Transactional
    public BackupData export() {
        return new BackupData(
                BackupData.CURRENT_VERSION,
                Instant.now().toString(),
                accounts.findAll(true),
                categories.findAll(),
                transactions.find(null, null, null, DateRange.ALL, NO_LIMIT, 0),
                merchants.findAll(),
                budgets.findAll(),
                recurringOverrides.findAll(),
                goals.findAll(),
                goalContributions.findAll(),
                tags.findAll(),
                tags.findAllAssociations(),
                accountBalances.findAll(),
                filterPresets.findAll(),
                transactionReceipts.findAll(),
                netWorthTarget.find().orElse(null),
                keywordRules.findAll(),
                transferPairs.findAll(),
                duplicateDismissals.findAll(),
                merchantNames.findAll(),
                List.copyOf(new TreeSet<>(merchantNames.dismissedStems())),
                challenges.findAll(),
                refundPairs.findAll(),
                splitRepayments.findAll()
        );
    }

    /**
     * Wipes every table a backup covers and reloads it exactly as exported, ids included.
     * {@code predictions_cache} is cleared too even though it isn't part of the backup itself:
     * whatever forecast it held describes a dataset that, after this, may no longer exist.
     * The one thing not kept as it was: dates misread before V35, which the file may be older than.
     */
    @Transactional
    public BackupSummary restore(BackupData data) {
        categories.restoreAll(data.categories());
        accounts.restoreAll(data.accounts());
        transactions.restoreAll(data.transactions());
        merchants.restoreAll(data.merchantCategories());
        budgets.restoreAll(data.budgets());
        recurringOverrides.restoreAll(data.recurringOverrides());
        goals.restoreAll(data.goals());
        goalContributions.restoreAll(data.goalContributions());
        tags.restoreAll(data.tags(), data.transactionTags());
        accountBalances.restoreAll(data.accountBalances());
        filterPresets.restoreAll(data.filterPresets());
        transactionReceipts.restoreAll(data.transactionReceipts());
        netWorthTarget.restoreAll(data.netWorthTarget());
        keywordRules.restoreAll(data.keywordRules());
        transferPairs.restoreAll(data.transferPairs());
        duplicateDismissals.restoreAll(data.duplicateDismissals());
        merchantNames.restoreAll(data.merchantNames());
        merchantNames.restoreDismissedStems(data.dismissedMerchantSuggestions());
        challenges.restoreAll(data.challenges());
        refundPairs.restoreAll(data.refundPairs());
        splitRepayments.restoreAll(data.splitRepayments());
        // History describes the dataset being replaced; undoing any of it now would be nonsense.
        changeLog.clear();
        predictionsCache.deleteAll();
        transactions.repairMisreadDates();

        return new BackupSummary(
                data.accounts().size(),
                data.categories().size(),
                data.transactions().size(),
                data.merchantCategories().size(),
                data.budgets().size(),
                data.recurringOverrides().size(),
                data.goals().size(),
                data.goalContributions().size(),
                data.tags().size(),
                data.accountBalances().size(),
                data.filterPresets().size(),
                data.transactionReceipts().size(),
                data.netWorthTarget() != null,
                data.keywordRules() == null ? 0 : data.keywordRules().size(),
                data.transferPairs() == null ? 0 : data.transferPairs().size(),
                data.duplicateDismissals() == null ? 0 : data.duplicateDismissals().size(),
                data.merchantNames() == null ? 0 : data.merchantNames().size(),
                data.challenges() == null ? 0 : data.challenges().size(),
                data.refundPairs() == null ? 0 : data.refundPairs().size(),
                data.splitRepayments() == null ? 0 : data.splitRepayments().size()
        );
    }
}
