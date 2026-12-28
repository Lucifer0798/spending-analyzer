import type { PresetId } from "./datePresets";

export interface Transaction {
  id: number;
  date: string;
  description: string;
  amount: number;
  type: "debit" | "credit";
  category: string | null;
  /** "cache" means it came from merchant memory rather than a fresh model call. */
  /** "rule" is the built-in keyword rules; "ai" only appears on rows categorized before those replaced the model. */
  category_source: "ai" | "rule" | "user" | "import" | "cache" | null;
  upload_batch_id: string;
  created_at: string;
  account_id: number;
  account_name: string | null;
  account_currency: string | null;
  /** What you're responsible for, out of `amount`. Null means unsplit -- the full amount is yours. */
  split_share: number | null;
  /** Who the rest belongs to; null whenever split_share is. */
  split_note: string | null;
  /** The bank's own ID for it (an OFX FITID) when it came from an OFX/QFX file; null otherwise. */
  external_id: string | null;
  /** Your own free-text note on it ("returned the shoes"); null for none. Found by the search box. */
  note: string | null;
}

/** A transaction as the list endpoint returns it, with its tags attached. */
export interface TransactionWithTags extends Transaction {
  tags: string[];
  /** Whether a receipt is attached -- the receipt itself is fetched separately (receiptUrl). */
  has_receipt: boolean;
  /** On a purchase, what confirmed refunds took off it; null when none. */
  refunded: number | null;
  /** On a confirmed refund, the description of the purchase it refunds; null otherwise. */
  refund_for: string | null;
  /** On a split charge, what's still owed to you (0 once settled); null otherwise. */
  owed_left: number | null;
  /** On a credit recorded as money paid back, the description of the split charge it repays. */
  repayment_for: string | null;
}

/** A tag and how many transactions currently carry it. */
export interface Tag {
  name: string;
  count: number;
}

export type AccountType =
  | "checking"
  | "savings"
  | "credit_card"
  | "cash"
  | "investment"
  | "other";

export interface Account {
  id: number;
  name: string;
  type: AccountType;
  archived: boolean;
  created_at: string;
  currency: string;
  transactionCount: number;
}

export interface CategoryDetail {
  id: number;
  name: string;
  is_builtin: boolean;
  is_income: boolean;
  is_transfer: boolean;
  sort_order: number;
  /** Null means ungrouped -- rolls up as its own group of one on the dashboard and in exports. */
  group_name: string | null;
  /** "#rrggbb", or null to fall back to the chart's default color. */
  color: string | null;
  transactionCount: number;
}

/** Inclusive date window; null on either side means open-ended. */
export interface DateRangeValue {
  from: string | null;
  to: string | null;
  /** The preset these dates came from; left out for dates picked by hand. */
  preset?: PresetId;
}

export const ALL_TIME: DateRangeValue = { from: null, to: null };

export interface DateBounds {
  earliest: string | null;
  latest: string | null;
}

export interface CategorizeResult {
  categorized: number;
  total?: number;
  message?: string;
  /** Answered from merchant memory -- what the user has taught. */
  fromMemory: number;
  /** Answered by the built-in keyword rules. */
  /** Answered by your own keyword rules. */
  fromKeywordRules: number;
  fromRules: number;
  /** Left uncategorized: neither memory nor a rule recognised them. */
  unmatched: number;
  /** The same counts for just the upload named in the request; absent when none was. */
  batch?: {
    /** How many of the upload's rows were still uncategorized going in. */
    total: number;
    fromMemory: number;
    fromKeywordRules: number;
    fromRules: number;
    unmatched: number;
  };
  /** With an upload named: rows from earlier uploads that got categorized in passing. */
  earlier?: number;
}

export interface MerchantMemory {
  id: number;
  merchant_key: string;
  category: string;
  /** Inclusive lower bound on the transaction amount. */
  min_amount: number;
  /** Exclusive upper bound; effectively infinite for a catch-all. */
  max_amount: number;
  /** True when the rule covers every amount, which is what a correction writes. */
  is_catch_all: boolean;
  source: "ai" | "user";
  hit_count: number;
  created_at: string;
  updated_at: string;
}

export interface MerchantsResponse {
  merchants: MerchantMemory[];
  count: number;
  totalMemoryHits: number;
}

/** Every uncategorized transaction at one merchant, in one currency -- one row of the review queue. */
export interface UncategorizedMerchant {
  /** The normalized merchant key -- what merchant memory learns. */
  merchant: string;
  currency: string;
  count: number;
  /** Unsigned sum; debits/credits say which way the money went. */
  total: number;
  debits: number;
  credits: number;
  first_date: string;
  last_date: string;
  /** Up to three distinct raw descriptions. */
  examples: string[];
  /** Send these to bulkCategorize to answer the whole group. */
  transaction_ids: number[];
  /** The merchant's name if it has one, else `merchant` (the key memory learns). */
  name: string;
}

export type MerchantImportMode = "merge" | "replace";

export interface MerchantImportResult {
  imported: number;
  /** Rules for a merchant and amount band that weren't in memory before. */
  created: number;
  /** Rules that overwrote an existing one for the same merchant and band; always 0 when replacing. */
  updated: number;
  /** Rules dropped because replace cleared memory first; always 0 when merging. */
  removed: number;
  replaced: boolean;
}

export interface UploadResult {
  batchId: string;
  inserted: number;
  preCategorized: number;
  skippedDuplicates: number;
  /** Rows left out for having no date or amount that could be read. */
  unreadable: number;
  parsed: number;
  accountId: number;
  accountName: string;
  /** The History entry for this import -- what "Undo this import" calls. Null when nothing was added. */
  changeId: number | null;
}

/**
 * Returned (422) when the importer can't confidently map every required column on its own.
 * `headers` is every column the file actually has; the rest are whichever ones auto-detection
 * did manage to guess, null for the ones it couldn't.
 */
export interface ColumnDetectionResult {
  headers: string[];
  dateColumn: string | null;
  descriptionColumn: string | null;
  amountColumn: string | null;
  debitColumn: string | null;
  creditColumn: string | null;
  categoryColumn: string | null;
}

export interface RecurringSeries {
  merchant: string;
  category: string | null;
  cadence: "weekly" | "biweekly" | "monthly" | "quarterly" | "yearly";
  average_amount: number;
  last_amount: number;
  last_date: string;
  next_expected_date: string;
  occurrences: number;
  median_interval_days: number;
  annualized_cost: number;
  confidence: "low" | "medium" | "high";
  flagged_for_cancellation: boolean;
  /** The override's id, for clearing it — null unless flagged_for_cancellation. */
  override_id: number | null;
  /** Days until next_expected_date; negative once that date has passed without a newer charge. */
  due_in_days: number;
  /** True when the last charge differs from what came before it by more than a rounding blip. */
  price_changed: boolean;
  /** What it used to cost, going into the change — null unless price_changed. */
  previous_amount: number | null;
  /** What to call it: the merchant's name (Manage → Merchant names), else `merchant`, which stays
   *  the key overrides are saved against. */
  name: string;
}

export type RecurringAction = "cancel" | "exclude";

export interface RecurringOverride {
  id: number;
  merchant_key: string;
  action: RecurringAction;
  created_at: string;
}

export interface RecurringResponse {
  recurring: RecurringSeries[];
  totalAnnualizedCost: number;
  totalMonthlyEquivalent: number;
  currency: string;
  /** True when "all accounts" spans more than one currency — recurring is left empty above. */
  mixedCurrencies: boolean;
}

/**
 * The mirror of RecurringResponse for the credit side. `totalMonthlyEquivalent` is an average
 * (annualized income / 12), not a prediction for `month` specifically — `actualThisMonth` is
 * what actually came in during `month`, put alongside it rather than compared outright.
 */
export interface RecurringIncomeResponse {
  recurring: RecurringSeries[];
  totalAnnualizedIncome: number;
  totalMonthlyEquivalent: number;
  /** The month `actualThisMonth` was measured over — the newest with income data, by default. */
  month: string;
  actualThisMonth: number;
  currency: string;
  /** True when "all accounts" spans more than one currency — recurring is left empty above. */
  mixedCurrencies: boolean;
}

/** A transaction whose amount stood out against its own category's typical spend. */
export interface SpendingAnomaly {
  transactionId: number;
  date: string;
  description: string;
  category: string;
  amount: number;
  /** The category's median amount — what the transaction is being compared against. */
  typicalAmount: number;
  multiplier: number;
  /** Your own note on the transaction, often the explanation; null for none. */
  note: string | null;
}

export interface AnomaliesResponse {
  anomalies: SpendingAnomaly[];
  currency: string;
  /** True when "all accounts" spans more than one currency — anomalies is left empty above. */
  mixedCurrencies: boolean;
}

/** One manually-logged balance for an account, as of a date. Negative is a liability. */
export interface AccountBalance {
  id: number;
  account_id: number;
  date: string;
  balance: number;
  created_at: string;
}

/** One account's most recently logged balance. */
export interface NetWorthAccount {
  accountId: number;
  accountName: string;
  balance: number;
  asOfDate: string;
}

/** Total net worth as of one date -- a point on the history chart. */
export interface NetWorthPoint {
  date: string;
  total: number;
}

/**
 * Net worth projected forward from the logged history's linear trend, plus a steadier 3-point
 * moving average as a less reactive alternative. Never clamped at zero -- a trend toward more
 * debt than assets is a real answer, not a nonsensical one.
 */
export interface NetWorthForecast {
  in_1_month: number;
  in_3_months: number;
  in_6_months: number;
  moving_average: number;
  trend: "increasing" | "decreasing" | "stable";
}

/**
 * A net worth target compared against the forecast's trend line. `projected_date` is when the
 * line is expected to cross `target_amount` -- null once already achieved, or once the trend
 * isn't heading toward it at all.
 */
export interface NetWorthTargetProgress {
  target_amount: number;
  target_date: string | null;
  achieved: boolean;
  projected_date: string | null;
}

/** One currency's slice of a {@link NetWorthResponse} whose accounts don't all share one. */
export interface CurrencyNetWorth {
  currency: string;
  total: number;
  accounts: NetWorthAccount[];
  history: NetWorthPoint[];
  /** Null once there are fewer than two logged dates -- one point has no trend to fit a line through. */
  forecast: NetWorthForecast | null;
  /** Null once no target is set, or the target was set in a currency this slice doesn't share. */
  target: NetWorthTargetProgress | null;
}

/** Null currency (with perCurrency populated instead) once active accounts span more than one. */
export interface NetWorthResponse {
  total: number;
  accounts: NetWorthAccount[];
  history: NetWorthPoint[];
  currency: string | null;
  perCurrency: CurrencyNetWorth[] | null;
  forecast: NetWorthForecast | null;
  target: NetWorthTargetProgress | null;
}

/** A saved combination of the Transactions page's filters. Every field but the name is optional. */
export interface FilterPreset {
  id: number;
  name: string;
  category: string | null;
  tag: string | null;
  search: string | null;
  account_id: number | null;
  date_from: string | null;
  date_to: string | null;
  created_at: string;
}

export interface CategoryTotal {
  category: string;
  total: number;
  count: number;
}

export interface MonthlyTotal {
  month: string;
  total: number;
}

export interface CategoryMonthlySeries {
  category: string;
  months: MonthlyTotal[];
  linearTrendNextMonth: number;
  movingAverage3mo: number;
  overallTotal: number;
  lastMonthTotal: number;
}

/** One currency's slice of a {@link SummaryResponse} whose accounts don't all share one. */
export interface CurrencyBreakdown {
  currency: string;
  categoryTotals: CategoryTotal[];
  monthlyTotals: MonthlyTotal[];
}

export interface SummaryResponse {
  categoryTotals: CategoryTotal[];
  monthlyTotals: MonthlyTotal[];
  monthlyByCategory: CategoryMonthlySeries[];
  /** Null when "all accounts" spans more than one currency — see `perCurrency` instead. */
  currency: string | null;
  perCurrency: CurrencyBreakdown[] | null;
}

/** One category up close -- see CategoryDetailPage. (Not `CategoryDetail`, which is a category's own settings.) */
export interface CategoryDrilldown {
  /** False when "all accounts" spans more than one currency. */
  applicable: boolean;
  category: string;
  currency: string | null;
  total: number;
  count: number;
  sharePercent: number;
  /** Over every month with any spend in range, months this category skipped counted as zero. */
  averagePerMonth: number;
  months: MonthlyTotal[];
  /** Null unless the range has both ends. */
  change: CategoryComparison | null;
  topMerchants: MerchantTotal[];
  merchantCount: number;
  /** The newest spending, as the total counts it -- `spent` is the share less any refund. */
  recent: (Transaction & { spent: number })[];
}

/** Spend per day for the Dashboard calendar; only days with spend are listed. */
export interface DailySpend {
  /** False when "all accounts" spans more than one currency. */
  applicable: boolean;
  currency?: string;
  days: { date: string; total: number; count: number }[];
  /** The first and last day of any transaction on record, whatever the range; null without any. */
  recordFrom?: string | null;
  recordTo?: string | null;
}

/** Spend at one merchant -- branches and order references counted as one place. */
export interface MerchantTotal {
  merchant: string;
  total: number;
  count: number;
  averageAmount: number;
  firstDate: string;
  lastDate: string;
  /** Where most of this merchant's spend was categorized, by amount. */
  topCategory: string;
  /** The merchant keys behind this row -- one, or several merged under one name. */
  keys: string[];
  /** Whether `merchant` is a name rather than the key itself. */
  named: boolean;
}

export interface TopMerchantsResponse {
  /** False when "all accounts" spans more than one currency -- nothing is ranked then. */
  applicable: boolean;
  currency: string | null;
  /** Distinct merchants in range, before the list was capped. */
  merchantCount: number;
  merchants: MerchantTotal[];
}

export interface YearReviewMonth {
  month: string;
  income: number;
  spend: number;
}

export interface YearReview {
  /** False when "all accounts" spans more than one currency. */
  applicable: boolean;
  /** Null only when there are no transactions at all. */
  year: number | null;
  availableYears: number[];
  currency: string | null;
  income: number;
  spend: number;
  saved: number;
  /** Saved as a percentage of income; null when there was no income. */
  savingsRate: number | null;
  monthsWithData: number;
  /** Always January to December. */
  months: YearReviewMonth[];
  biggestMonth: MonthlyTotal | null;
  /** Least spend, leaving out a month only partly on record; null with fewer than two to pick from. */
  quietestMonth: MonthlyTotal | null;
  topCategories: { category: string; total: number; count: number; sharePercent: number }[];
  topMerchants: MerchantTotal[];
  /** year - 1 when it has data; otherwise null and categoryChanges is empty. */
  previousYear: number | null;
  previousYearMonthsWithData: number;
  /** Biggest increase first -- over `comparison.months` only. */
  categoryChanges: CategoryComparison[];
  /** Both years over the months both have data for; null without a previous year or a month in common. */
  comparison: YearComparison | null;
}

export interface YearComparison {
  /** Month numbers, 1-12. */
  months: number[];
  /** True when those are fewer months than one of the years has. */
  likeForLike: boolean;
  spend: number;
  previousSpend: number;
  income: number;
  previousIncome: number;
  saved: number;
  previousSaved: number;
  savingsRate: number | null;
  previousSavingsRate: number | null;
}

export interface CategoryComparison {
  category: string;
  currentTotal: number;
  previousTotal: number;
  changeAmount: number;
  /** Null when previousTotal is zero -- there is no meaningful percentage change from nothing. */
  changePercent: number | null;
}

export interface PeriodComparison {
  currentRange: DateRangeValue;
  previousRange: DateRangeValue;
  currentTotal: number;
  previousTotal: number;
  changeAmount: number;
  changePercent: number | null;
  /** Biggest increase first, biggest decrease last. */
  categories: CategoryComparison[];
  /** True when `previousRange` was picked outright rather than auto-derived from `currentRange`'s length. */
  custom: boolean;
}

/** False for "all time" or a half-open filter -- a comparison needs two well-defined
 *  windows, which neither has -- or when "all accounts" spans more than one currency, since a
 *  comparison would mix them. `currency` is null exactly when this is. */
export interface ComparisonResponse {
  applicable: boolean;
  comparison: PeriodComparison | null;
  currency: string | null;
}

export interface AuthStatus {
  /** False when no password is configured, in which case the app is open by design. */
  authRequired: boolean;
  /** Always true when authRequired is false — there is nothing to be signed in to. */
  authenticated: boolean;
}

/** "fixed" adds a flat amount per period; "percent" compounds a percentage of the base. */
export type EscalationType = "fixed" | "percent";

export interface Budget {
  id: number;
  category: string;
  monthly_limit: number;
  escalation_type: EscalationType | null;
  escalation_value: number | null;
  escalation_frequency_months: number | null;
  /** YYYY-MM the schedule starts counting periods from. */
  escalation_start_month: string | null;
  /** YYYY-MM rollover starts accumulating from, or null when unused budget doesn't carry forward. */
  rollover_start_month: string | null;
  period: BudgetPeriod;
  updated_at: string;
  /** When it was first set -- the monthly summary counts a budget only for months it existed in. */
  created_at: string;
}

/** "near" is 80% or more of the target; "over" is past it. */
export type BudgetStatus = "under" | "near" | "over";

/** Escalation and rollover only ever apply to "monthly" -- both are defined in whole months. */
export type BudgetPeriod = "weekly" | "monthly" | "quarterly";

export interface BudgetProgress {
  id: number;
  category: string;
  /** The limit actually in effect for the measured month -- what `spent` is compared against. */
  monthlyLimit: number;
  /** The raw target as originally set, before escalation or rollover. */
  baseLimit: number;
  spent: number;
  /** Negative once the budget is blown. */
  remaining: number;
  /** Uncapped, so 140 means 40% over. */
  percentUsed: number;
  status: BudgetStatus;
  escalationType: EscalationType | null;
  escalationValue: number | null;
  escalationFrequencyMonths: number | null;
  escalationStartMonth: string | null;
  rolloverStartMonth: string | null;
  /** Unused budget (or overspend, negative) carried in from prior months; zero when off. */
  rolloverCarryIn: number;
  period: BudgetPeriod;
  /** The actual range `spent` was measured over -- a week or a quarter for a non-monthly budget,
   *  since the page as a whole is anchored to a single month. */
  periodStart: string;
  periodEnd: string;
}

export interface BudgetSummary {
  /** The month actually measured, which the server picks when none was asked for. */
  month: string;
  budgets: BudgetProgress[];
  totalLimit: number;
  totalSpent: number;
  /** Null when "all accounts" spans more than one currency — budgets is empty in that case. */
  currency: string | null;
  mixedCurrencies: boolean;
  /** Every target as it was set, whether or not there's progress to show against it. */
  saved: Budget[];
}

export interface Prediction {
  category: string;
  predicted_next_month: number;
  trend: "increasing" | "decreasing" | "stable";
  confidence: "low" | "medium" | "high";
  rationale: string;
}

export interface Recommendation {
  category: string;
  insight: string;
  suggested_action: string;
  potential_monthly_savings: number;
}

export interface PredictionsPayload {
  summary: string;
  predictions: Prediction[];
  recommendations: Recommendation[];
}

export interface PredictionsResponse {
  predictions: PredictionsPayload | null;
  generatedAt: string | null;
}

/** How many rows of each kind a backup restore loaded. */
export interface BackupSummary {
  accounts: number;
  categories: number;
  transactions: number;
  merchantCategories: number;
  budgets: number;
  recurringOverrides: number;
  goals: number;
  goalContributions: number;
  tags: number;
  accountBalances: number;
  filterPresets: number;
  transactionReceipts: number;
  netWorthTarget: boolean;
  keywordRules: number;
  transferPairs: number;
  duplicateDismissals: number;
  merchantNames: number;
  challenges: number;
  refundPairs: number;
  splitRepayments: number;
}

/** "A description containing this keyword, as a whole word, goes in this category." */
export interface KeywordRule {
  id: number;
  keyword: string;
  category: string;
  created_at: string;
}

/** What re-applying the rules to rule-categorized transactions did, or would do. */
export interface ReapplyRulesResult {
  /** True when nothing was written -- a preview. */
  dryRun: boolean;
  /** Transactions a rule had categorized. */
  checked: number;
  changed: number;
  /** No rule supports their category any more; they go back to uncategorized. */
  cleared: number;
  unchanged: number;
  /** Up to ten of the changes; `to` is null for "back to uncategorized". */
  examples: { id: number; description: string; from: string | null; to: string | null }[];
}

/** What a keyword would match before it's saved as a rule. */
export interface KeywordRulePreview {
  keyword: string;
  matches: number;
  /** Of those, still uncategorized -- what a new rule would actually fill in. */
  uncategorized: number;
  examples: string[];
}

export interface Goal {
  id: number;
  name: string;
  target_amount: number;
  /** Null when the goal has no deadline. */
  target_date: string | null;
  currency: string;
  created_at: string;
  updated_at: string;
}

/** Positive is money added, negative is money taken back out. */
export interface GoalContribution {
  id: number;
  goal_id: number;
  amount: number;
  date: string;
  note: string | null;
  created_at: string;
}

/** A goal measured against what has actually been logged toward it. */
export interface GoalProgress {
  id: number;
  name: string;
  targetAmount: number;
  targetDate: string | null;
  currency: string;
  saved: number;
  /** Never negative -- a goal met or exceeded has nothing left to go. */
  remaining: number;
  /** Uncapped, so a goal exceeded still reads as more than 100. */
  percentComplete: number;
  achieved: boolean;
  contributionCount: number;
  /** Average net contribution rate since the first one logged, projected to a 30.44-day month.
   *  Zero with nothing logged yet, and can be negative when withdrawals outpace deposits. */
  monthlyPace: number;
  /** Null when there's no pace to project from -- no contributions, already achieved, or the
   *  pace isn't positive. Otherwise the date this goal would be reached at the current pace. */
  projectedCompletionDate: string | null;
}

/** One open goal's suggested monthly contribution within a {@link GoalFundingPlan}. */
export interface GoalFundingSuggestion {
  goalId: number;
  name: string;
  remaining: number;
  targetDate: string | null;
  /** Null only when basis is "unfunded". */
  suggestedMonthly: number | null;
  /** "deadline": what finishing by the target date takes. "surplus": an even share of what's
   *  left after every deadline. "unfunded": no date, and nothing left over to give it. */
  basis: "deadline" | "surplus" | "unfunded";
  monthlyPace: number;
  /** Only for "surplus": when the goal is reached at the suggested rate. */
  projectedCompletionDate: string | null;
}

/** Suggested contributions for the open goals sharing one currency, against that currency's surplus. */
export interface GoalFundingPlan {
  currency: string;
  /** Average monthly income minus spend over the newest monthsMeasured months with data; null
   *  when this currency has no transactions, as are covered and leftover. */
  monthlySurplus: number | null;
  monthsMeasured: number;
  totalRequired: number;
  covered: boolean | null;
  /** Negative is a monthly shortfall. */
  leftover: number | null;
  goals: GoalFundingSuggestion[];
}

/** A debit and a credit that look like the same money moving between two of your accounts. */
export interface TransferSuggestion {
  debit: Transaction;
  credit: Transaction;
  days_apart: number;
}

export interface TransferSuggestionsResponse {
  /** Every suggestion; `suggestions` holds at most the requested limit, newest first. */
  total: number;
  suggestions: TransferSuggestion[];
  /** Where confirmed pairs go; null when no category is flagged as a transfer. */
  transfer_category: string | null;
  max_days_apart: number;
}

/** A recorded pair: "confirmed" moved both into a transfer category, "dismissed" is "not a transfer". */
/** A split charge with money still owed on it -- see OwedCard. */
export interface OwedSplit {
  transaction: Transaction;
  /** The amount less your share. */
  owed: number;
  repaid: number;
  /** owed less repaid. */
  outstanding: number;
  repayments: { id: number; amount: number; repaidOn: string; credit: Transaction | null }[];
  /** Credits that look like the repayment, likeliest first. */
  suggestions: Transaction[];
  /** Days since anything happened on it -- the charge, or its latest repayment. */
  quietDays: number;
  /** Quiet long enough to be worth a reminder (the header's alerts). */
  nudge: boolean;
}

/**
 * One payment recorded as money paid back. A credit that covered several splits is one of these with
 * several parts, and is undone whole: send all its `ids`.
 */
export interface RecordedRepayment {
  ids: number[];
  repaidOn: string;
  amount: number;
  /** The transaction it arrived as; null when recorded by hand. */
  credit: Transaction | null;
  parts: { amount: number; charge: Transaction }[];
}

/**
 * Someone named in two or more open splits, for settling them together. A note can name several
 * people, so a split can be in more than one group; `outstanding` is what's owed on these splits.
 */
export interface OwedPerson {
  name: string;
  currency: string;
  outstanding: number;
  transactionIds: number[];
  /** Credits from them, or for exactly the total, that could settle the lot. */
  suggestions: Transaction[];
}

export interface OwedResponse {
  splits: OwedSplit[];
  /** Outstanding per currency -- never added across currencies. */
  totals: { currency: string; outstanding: number; splits: number }[];
  people: OwedPerson[];
}

/** A credit that looks like a refund of an earlier purchase -- see RefundReview. */
export interface RefundSuggestion {
  purchase: Transaction;
  refund: Transaction;
  daysAfter: number;
  /** What earlier confirmed refunds already took off the purchase. */
  refunded: number;
  /** Whether the refund is all that's left of the purchase. */
  exactAmount: boolean;
}

export interface RefundSuggestionsResponse {
  /** Every suggestion; `suggestions` holds at most the requested limit, newest refund first. */
  total: number;
  suggestions: RefundSuggestion[];
  maxDaysAfter: number;
}

export interface RefundPairView {
  id: number;
  status: "confirmed" | "dismissed";
  createdAt: string;
  purchase: Transaction;
  refund: Transaction;
}

export interface TransferPairView {
  id: number;
  status: "confirmed" | "dismissed";
  created_at: string;
  debit: Transaction;
  credit: Transaction;
}

/** Where a range's money came from and went -- see the money flow diagram. */
export interface MoneyFlow {
  /** False across accounts in more than one currency. */
  applicable: boolean;
  currency: string | null;
  income: { category: string; total: number }[];
  /** `group` is null for an ungrouped category. "Uncategorized" appears as a category. */
  spending: { category: string; group: string | null; total: number }[];
  totalIncome: number;
  totalSpending: number;
  /** At most one of saved and shortfall is non-zero. */
  saved: number;
  shortfall: number;
}

/** One projected transaction in a cash-flow forecast; `amount` is signed (negative leaves the account). */
export interface CashFlowEvent {
  date: string;
  description: string;
  amount: number;
  cadence: string;
  balanceAfter: number;
  /** Was due by the newest data but hasn't appeared -- counted once, on the first projected day. */
  overdue: boolean;
  /** Flagged to cancel on the Recurring page; still counted until it stops. */
  cancelling: boolean;
}

/** One account's balance projected forward from its latest logged balance. */
export interface AccountCashFlow {
  accountId: number;
  accountName: string;
  accountType: string;
  currency: string;
  balanceDate: string;
  loggedBalance: number;
  /** The starting balance is known through this date: the logged balance plus everything imported since. */
  asOf: string;
  importedSince: number;
  startingBalance: number;
  /** The newest data is old enough that the projection is mostly guesswork. */
  stale: boolean;
  events: CashFlowEvent[];
  daily: { date: string; balance: number }[];
  endingBalance: number;
  lowestBalance: number;
  lowestDate: string;
  firstNegativeDate: string | null;
  /** Goes below zero on an account where that's a problem (checking, savings, cash). */
  warn: boolean;
}

export interface CashFlowForecast {
  today: string;
  horizonDays: number;
  accounts: AccountCashFlow[];
  /** Active accounts with no logged balance to start from. */
  withoutBalance: string[];
}

/** How current one account's imported statements and logged balances are. */
export interface AccountFreshness {
  accountId: number;
  accountName: string;
  accountType: string;
  transactionCount: number;
  latestTransactionDate: string | null;
  /** Null when nothing has been imported. */
  daysSinceTransaction: number | null;
  latestBalanceDate: string | null;
  daysSinceBalance: number | null;
  /** Imported into before, but nothing newer than `dueAfterDays`. */
  statementDue: boolean;
  /** A balance was logged before, but none newer than `dueAfterDays`. */
  balanceDue: boolean;
}

export interface FreshnessResponse {
  today: string;
  dueAfterDays: number;
  accounts: AccountFreshness[];
}

/** One thing about the recurring charges worth acting on -- see the Recurring page's audit. */
export interface SubscriptionFinding {
  kind: "price_increase" | "still_charging" | "overlap";
  /** One merchant, except for an overlap, which lists the group -- keys, what a cancel flag is saved against. */
  merchants: string[];
  /** What to call each of `merchants`, same order. */
  names: string[];
  category: string | null;
  cadence: string;
  /** What's at stake over a year: the extra from a rise, a year more of a charge that should have
   *  stopped, or what an overlapping group adds up to. */
  yearlyAmount: number;
  /** price_increase: the average before the change. */
  fromAmount: number | null;
  /** price_increase and still_charging: the latest charge. */
  toAmount: number | null;
  /** still_charging: the latest charge's date, and when it was flagged to cancel. */
  chargedOn: string | null;
  flaggedOn: string | null;
}

export interface SubscriptionAuditResponse {
  /** False across accounts in more than one currency. */
  applicable: boolean;
  currency?: string;
  findings: SubscriptionFinding[];
}

/** Debits that look like the same purchase taken twice: one account, one merchant, one amount, a day or two apart. */
export interface DuplicateChargeGroup {
  /** The merchant's name if it has one, else the cleaned-up key merchant memory uses. */
  merchant: string;
  /** That key -- for naming the merchant from the review. */
  key: string;
  accountId: number;
  amount: number;
  /** Oldest first. */
  transactions: Transaction[];
}

/** One recent change to transactions, as the Manage page's History lists it. */
export interface HistoryEntry {
  id: number;
  /** UTC, "YYYY-MM-DD HH:MM:SS". */
  createdAt: string;
  action: "edit" | "category" | "delete" | "reapply-rules" | "import";
  summary: string;
  rowCount: number;
  undoneAt: string | null;
  /** Receipts deleted along with the transactions -- undo can't bring those back. */
  receiptsLost: number;
}

/** One merchant, by the key merchant memory and recurring detection use. */
export interface MerchantNameEntry {
  key: string;
  /** null when it has none. */
  name: string | null;
  /** Transactions at it; 0 for a name kept after its transactions went (reset keeps names). */
  count: number;
  /** Its commonest raw description -- null when count is 0. */
  example: string | null;
  lastDate: string | null;
}

/** Spellings sharing a distinctive first word, offered for merging under one name. */
export interface MerchantNameSuggestion {
  stem: string;
  keys: string[];
  name: string;
  count: number;
}

export interface MerchantNamesResponse {
  merchants: MerchantNameEntry[];
  suggestions: MerchantNameSuggestion[];
}

/** A short spending challenge. limitAmount 0 is "no spending"; category null is all spending. */
export interface Challenge {
  id: number;
  name: string;
  category: string | null;
  limitAmount: number;
  startDate: string;
  endDate: string;
  accountId: number | null;
  createdAt: string;
}

export type ChallengeStatus = "UPCOMING" | "ACTIVE" | "COMPLETED" | "BROKEN";

/** How a challenge is going, worked out from transactions on every read. */
export interface ChallengeProgress {
  challenge: Challenge;
  /** False for "all accounts" across more than one currency -- nothing below is filled in then. */
  applicable: boolean;
  currency: string | null;
  status: ChallengeStatus;
  spent: number;
  daysTotal: number;
  daysElapsed: number;
  /** Consecutive days with nothing spent, counting back from today (or the end). */
  streak: number;
  /** A cap only: spent no more than the limit's share of the days so far. */
  onPace: boolean | null;
  /** A cap only: what's left of the limit. */
  remaining: number | null;
  /** Against the usual daily spend in the 90 days before it began; null with nothing to compare. */
  saved: number | null;
  /** The newest transaction on record in its scope -- spend after it may not be imported yet. */
  dataThrough: string | null;
  /** One per day; spent is null for days still to come. */
  days: { date: string; spent: number | null }[];
  /** The day spend first went over the limit; null unless broken. */
  brokenOn: string | null;
}

/** A challenge worth the header's alerts menu: over pace, or broken or kept in the last few days. */
export interface ChallengeAlert {
  kind: "OFF_PACE" | "BROKEN" | "KEPT";
  progress: ChallengeProgress;
}

/** How the last complete month went. Everything but `available` is empty when it's false. */
export interface MonthlySummary {
  /** False with no spend that month, or across accounts in more than one currency. */
  available: boolean;
  month: string | null;
  monthStart: string | null;
  monthEnd: string | null;
  previousMonth: string | null;
  currency: string | null;
  total: number;
  /** Null, like the two changes, with no spend the month before. */
  previousTotal: number | null;
  change: number | null;
  changePercent: number | null;
  biggestRise: MonthlyCategoryChange | null;
  biggestFall: MonthlyCategoryChange | null;
  /** Monthly budgets that existed when the month ended. */
  budgetsKept: number;
  budgetsTotal: number;
  budgetsOver: string[];
  /** Challenges that ended in the month. */
  challengesKept: number;
  challengesBroken: number;
  /** Set when nothing newer is on record, so the month may not be fully imported. */
  newestTransaction: string | null;
  /** Set when transactions begin part-way through the month before, so it may read low. */
  dataStarts: string | null;
}

export interface MonthlyCategoryChange {
  category: string;
  total: number;
  previous: number;
  change: number;
}

/** A ready-made challenge worked out from your own spending, to fill the form with. */
export interface ChallengeTemplate {
  key: string;
  title: string;
  /** null for all spending. */
  category: string | null;
  /** 0 for no spending. */
  limitAmount: number;
  /** How long it runs, starting today: 7, 14 or 30. */
  days: number;
  /** What the scope usually costs over those days. */
  usual: number;
  /** What it's worked out from, to show beside it. */
  basis: string;
}
