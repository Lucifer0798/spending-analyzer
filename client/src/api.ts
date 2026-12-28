import type {
  Account,
  AccountBalance,
  AccountType,
  AnomaliesResponse,
  AuthStatus,
  BackupSummary,
  Budget,
  BudgetPeriod,
  BudgetSummary,
  CashFlowForecast,
  CategorizeResult,
  CategoryDrilldown,
  DailySpend,
  CategoryDetail,
  ChallengeAlert,
  ChallengeProgress,
  ChallengeTemplate,
  ComparisonResponse,
  DateBounds,
  DateRangeValue,
  DuplicateChargeGroup,
  FreshnessResponse,
  HistoryEntry,
  EscalationType,
  FilterPreset,
  Goal,
  GoalContribution,
  GoalFundingPlan,
  GoalProgress,
  KeywordRule,
  KeywordRulePreview,
  ReapplyRulesResult,
  MerchantImportMode,
  MerchantImportResult,
  MerchantMemory,
  MerchantNamesResponse,
  MerchantsResponse,
  MoneyFlow,
  MonthlySummary,
  NetWorthResponse,
  PredictionsResponse,
  RecurringAction,
  RecurringIncomeResponse,
  RecurringOverride,
  RecurringResponse,
  SubscriptionAuditResponse,
  SummaryResponse,
  Tag,
  TopMerchantsResponse,
  Transaction,
  TransactionWithTags,
  OwedResponse,
  RecordedRepayment,
  RefundPairView,
  RefundSuggestionsResponse,
  TransferPairView,
  TransferSuggestionsResponse,
  UncategorizedMerchant,
  UploadResult,
  YearReview,
} from "./types";
import { ALL_TIME } from "./types";

function readCookie(name: string): string | null {
  const match = document.cookie.match(new RegExp(`(?:^|;\\s*)${name}=([^;]*)`));
  return match ? decodeURIComponent(match[1]) : null;
}

/**
 * Called whenever the server says we are not signed in, including when a session expires
 * mid-use. App registers this so a stale session sends you back to the login screen rather
 * than showing a wall of failed requests.
 */
let onUnauthorized: (() => void) | null = null;

export function setUnauthorizedHandler(handler: (() => void) | null) {
  onUnauthorized = handler;
}

interface RequestOptions extends RequestInit {
  /**
   * Skips the "session ended, go back to the login screen" reaction to a 401. Set for the
   * sign-in call itself, where a 401 means the password was wrong, not that a session lapsed.
   */
  ownsAuthFailure?: boolean;
}

/**
 * Thrown in place of a plain Error so a caller that needs more than the message -- the status
 * code, or a structured body that isn't shaped like `{error}` -- can still get at it, while every
 * existing `catch (e) { e instanceof Error ? ... }` elsewhere in this app keeps working unchanged.
 */
export class ApiError extends Error {
  readonly status: number;
  readonly body: unknown;

  constructor(message: string, status: number, body: unknown) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.body = body;
  }
}

async function request<T>(path: string, options?: RequestOptions): Promise<T> {
  const method = (options?.method ?? "GET").toUpperCase();
  const headers: Record<string, string> = {};

  if (!(options?.body instanceof FormData)) {
    headers["Content-Type"] = "application/json";
  }

  // Spring hands the CSRF token out as a readable cookie; anything that changes state has to
  // echo it back in this header or the request is refused as cross-site. Reads don't need it.
  if (method !== "GET" && method !== "HEAD") {
    const token = readCookie("XSRF-TOKEN");
    if (token) headers["X-XSRF-TOKEN"] = token;
  }

  const res = await fetch(`/api${path}`, {
    ...options,
    headers: { ...headers, ...(options?.headers as Record<string, string> | undefined) },
  });

  if (!res.ok) {
    const body = await res.json().catch(() => ({}) as { error?: string });

    if (res.status === 401 && !options?.ownsAuthFailure) {
      onUnauthorized?.();
      throw new Error("Your session has ended. Please sign in again.");
    }

    // Otherwise pass the server's own wording through — "Incorrect password." is far more use
    // to someone signing in than a generic failure would be.
    throw new ApiError(
      (body as { error?: string }).error || `Request failed: ${res.status}`,
      res.status,
      body
    );
  }
  const body = (await res.json()) as T;
  // A write's History entry, for an Undo beside it. Transaction writes put it in the body; settings
  // writes send it as a header, since their bodies are the saved thing itself. Either way the
  // caller finds it as `changeId` (see changeIdOf).
  const changeId = res.headers.get("X-Change-Id");
  if (changeId && body && typeof body === "object" && !Array.isArray(body) && !("changeId" in body)) {
    (body as Record<string, unknown>).changeId = Number(changeId);
  }
  return body;
}

/** Builds a query string, omitting null/undefined so "all accounts" means no filter. */
function qs(params: Record<string, string | number | boolean | null | undefined>) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== null && value !== undefined && value !== "") {
      search.set(key, String(value));
    }
  }
  const s = search.toString();
  return s ? `?${s}` : "";
}

// --- auth -------------------------------------------------------------------

/**
 * Whether this instance has a password at all, and whether this browser is past it.
 *
 * <p>Call this before anything else: it is also what causes the server to issue the CSRF
 * cookie, which every later write depends on.
 */
export function fetchAuthStatus() {
  return request<AuthStatus>("/auth/status");
}

export async function login(password: string) {
  // Refresh the CSRF token first. A cookie left over from a previous run of the server — a
  // redeploy, or a different instance on the same port — is no longer valid, and because the
  // caller is not signed in yet the rejection comes back as a 401 that reads like a wrong
  // password. One extra GET removes the whole confusing class of failure.
  await fetchAuthStatus();

  return request<{ ok: true }>("/auth/login", {
    method: "POST",
    body: JSON.stringify({ password }),
    ownsAuthFailure: true,
  });
}

export function logout() {
  return request<{ ok: true }>("/auth/logout", { method: "POST" });
}

// --- upload -----------------------------------------------------------------

/**
 * Each field names the actual header in the file to read that column from -- left out (or
 * undefined), the server keeps guessing for that one. Only needed when a first attempt comes
 * back as a 422 {@link ColumnDetectionResult} asking for help with specific columns.
 */
export interface ColumnMappingInput {
  dateColumn?: string;
  descriptionColumn?: string;
  amountColumn?: string;
  debitColumn?: string;
  creditColumn?: string;
  categoryColumn?: string;
}

export function uploadFile(
  file: File,
  accountId: number | null,
  skipDuplicates = true,
  columnMapping?: ColumnMappingInput
) {
  const form = new FormData();
  form.append("file", file);
  if (columnMapping) {
    for (const [key, value] of Object.entries(columnMapping)) {
      if (value) form.append(key, value);
    }
  }
  return request<UploadResult>(`/upload${qs({ accountId, skipDuplicates })}`, {
    method: "POST",
    body: form,
  });
}

// --- transactions -----------------------------------------------------------

export function fetchTransactions(params: {
  category?: string;
  month?: string;
  accountId?: number | null;
  range?: DateRangeValue;
  tag?: string;
  /** Case-insensitive substring match on description. */
  search?: string;
  limit?: number;
  offset?: number;
} = {}) {
  const { range, ...rest } = params;
  return request<{ transactions: TransactionWithTags[]; total: number }>(
    `/transactions${qs({ ...rest, from: range?.from, to: range?.to })}`
  );
}

export function updateTransactionCategory(id: number, category: string) {
  return updateTransaction(id, { category });
}

/**
 * Any subset of the editable fields; omitted fields are left unchanged. `split_share` is what
 * actually sets or clears a split -- `null` clears the note along with it -- while `split_note`
 * alone can only update the note on a split that already exists.
 */
export function updateTransaction(
  id: number,
  changes: {
    category?: string;
    date?: string;
    description?: string;
    amount?: number;
    type?: "debit" | "credit";
    split_share?: number | null;
    split_note?: string | null;
    /** Your own note; blank or null removes it. */
    note?: string | null;
  }
) {
  // changeId: the History entry, for an Undo beside the edit -- null when nothing changed.
  return request<{ ok: true; transaction: Transaction; learnedMerchant: string; changeId: number | null }>(
    `/transactions/${id}`,
    { method: "PATCH", body: JSON.stringify(changes) }
  );
}

/** Sets or replaces a transaction's split; share must be between 0 and the transaction's amount. */
export function setTransactionSplit(id: number, shareAmount: number, note: string) {
  return updateTransaction(id, { split_share: shareAmount, split_note: note });
}

export function clearTransactionSplit(id: number) {
  return updateTransaction(id, { split_share: null });
}

export function deleteTransaction(id: number) {
  return request<{ ok: true; changeId: number | null }>(`/transactions/${id}`, { method: "DELETE" });
}

/** Tags a transaction, creating the tag first if this is the first time it's been used. */
export function addTransactionTag(id: number, name: string) {
  return request<{ ok: true; tags: string[] }>(`/transactions/${id}/tags`, {
    method: "POST",
    body: JSON.stringify({ name }),
  });
}

/** Untags a transaction; the tag itself remains for whatever other transactions carry it. */
export function removeTransactionTag(id: number, name: string) {
  return request<{ ok: true; tags: string[] }>(`/transactions/${id}/tags?name=${encodeURIComponent(name)}`, {
    method: "DELETE",
  });
}

/** Attaches a receipt image or PDF to a transaction, replacing any existing one. */
export function uploadTransactionReceipt(id: number, file: File) {
  const form = new FormData();
  form.append("file", file);
  return request<{ ok: true }>(`/transactions/${id}/receipt`, { method: "POST", body: form });
}

/** A direct, cookie-authenticated link to a transaction's receipt -- for an <a>/<img>, not a fetch. */
export function receiptUrl(id: number) {
  return `/api/transactions/${id}/receipt`;
}

export function deleteTransactionReceipt(id: number) {
  return request<{ ok: true }>(`/transactions/${id}/receipt`, { method: "DELETE" });
}

/** Uncategorized transactions grouped by merchant, most transactions first -- the review queue. */
export function fetchUncategorizedMerchants(accountId: number | null) {
  return request<{ merchants: UncategorizedMerchant[]; transactions: number }>(
    `/transactions/uncategorized-merchants${qs({ accountId })}`
  );
}

/** Categorizes several transactions at once, teaching merchant memory for each one's own description. */
export function bulkCategorize(ids: number[], category: string) {
  return request<{ ok: true; updated: number; changeId: number | null }>("/transactions/bulk-category", {
    method: "PATCH",
    body: JSON.stringify({ ids, category }),
  });
}

/** Tags several transactions at once, creating the tag first if this is the first time it's been used. */
export function bulkAddTag(ids: number[], name: string) {
  return request<{ ok: true; tagged: number }>("/transactions/bulk-tags", {
    method: "POST",
    body: JSON.stringify({ ids, name }),
  });
}

export function bulkDeleteTransactions(ids: number[]) {
  return request<{ ok: true; deleted: number; changeId: number | null }>("/transactions/bulk-delete", {
    method: "POST",
    body: JSON.stringify({ ids }),
  });
}

// --- accounts ---------------------------------------------------------------

export function fetchAccounts(includeArchived = false) {
  return request<{ accounts: Account[]; types: AccountType[]; currencies: string[] }>(
    `/accounts${qs({ includeArchived })}`
  );
}

export function createAccount(name: string, type: AccountType, currency = "USD") {
  return request<Account>("/accounts", {
    method: "POST",
    body: JSON.stringify({ name, type, currency }),
  });
}

export function updateAccount(
  id: number,
  changes: { name?: string; type?: AccountType; archived?: boolean; currency?: string }
) {
  return request<Account>(`/accounts/${id}`, {
    method: "PATCH",
    body: JSON.stringify(changes),
  });
}

export function deleteAccount(id: number) {
  return request<{ ok: true; transactionsMovedToDefault: number }>(`/accounts/${id}`, {
    method: "DELETE",
  });
}

/**
 * Logs an account's balance as of a date, for net worth — replacing whatever was logged for that
 * same day. The number is taken literally; a credit card's outstanding bill is a negative amount.
 */
export function logAccountBalance(accountId: number, date: string, balance: number) {
  return request<AccountBalance>(`/accounts/${accountId}/balances`, {
    method: "POST",
    body: JSON.stringify({ date, balance }),
  });
}

/** An account's own balance history, newest first. */
export function fetchAccountBalances(accountId: number) {
  return request<AccountBalance[]>(`/accounts/${accountId}/balances`);
}

export function deleteAccountBalance(accountId: number, balanceId: number) {
  return request<{ ok: true }>(`/accounts/${accountId}/balances/${balanceId}`, { method: "DELETE" });
}

/** Net worth across every active account, its history over time, and a trend-line forecast. */
export function fetchNetWorth() {
  return request<NetWorthResponse>("/net-worth");
}

/**
 * Sets the single net worth target, replacing any existing one. `targetDate` is optional --
 * without it, progress against the target is informational only, the same as a savings goal
 * with no target date of its own.
 */
export function setNetWorthTarget(targetAmount: number, currencyCode: string, targetDate?: string) {
  return request<{ target_amount: number; target_date: string | null; currency: string }>("/net-worth/target", {
    method: "POST",
    body: JSON.stringify({ target_amount: targetAmount, target_date: targetDate ?? null, currency: currencyCode }),
  });
}

export function clearNetWorthTarget() {
  return request<{ ok: true }>("/net-worth/target", { method: "DELETE" });
}

// --- filter presets -----------------------------------------------------------

export function fetchFilterPresets() {
  return request<FilterPreset[]>("/filter-presets");
}

/** Saves a named combination of filters, replacing whatever was already saved under that name. */
export function saveFilterPreset(preset: {
  name: string;
  category?: string;
  tag?: string;
  search?: string;
  account_id?: number | null;
  date_from?: string;
  date_to?: string;
}) {
  return request<FilterPreset>("/filter-presets", { method: "POST", body: JSON.stringify(preset) });
}

export function deleteFilterPreset(id: number) {
  return request<{ ok: true }>(`/filter-presets/${id}`, { method: "DELETE" });
}

// --- categories -------------------------------------------------------------

export function fetchCategories() {
  return request<{ categories: string[]; detailed: CategoryDetail[] }>("/categories");
}

export function createCategory(name: string, flags: { is_income?: boolean; is_transfer?: boolean } = {}) {
  return request<CategoryDetail>("/categories", {
    method: "POST",
    body: JSON.stringify({ name, ...flags }),
  });
}

export function updateCategory(
  id: number,
  changes: {
    name?: string;
    is_income?: boolean;
    is_transfer?: boolean;
    group_name?: string | null;
    color?: string | null;
  }
) {
  return request<CategoryDetail>(`/categories/${id}`, {
    method: "PATCH",
    body: JSON.stringify(changes),
  });
}

export function deleteCategory(id: number) {
  return request<{ ok: true; transactionsReassignedTo: string; transactionsReassigned: number }>(
    `/categories/${id}`,
    { method: "DELETE" }
  );
}

// --- tags ---------------------------------------------------------------------

/** Every tag on record with its usage count, for a filter dropdown or autocomplete list. */
export function fetchTags() {
  return request<Tag[]>("/tags");
}

/** Deletes a tag everywhere it's applied — the tag itself, not just one transaction's use of it. */
export function deleteTag(name: string) {
  return request<{ ok: true; transactionsUntagged: number }>(`/tags?name=${encodeURIComponent(name)}`, {
    method: "DELETE",
  });
}

// --- budgets ----------------------------------------------------------------

/** Omit `month` to get the newest month on record, which is what the dashboard shows. */
export function fetchBudgets(accountId: number | null, month?: string) {
  return request<BudgetSummary>(`/budgets${qs({ accountId, month })}`);
}

/** An escalation schedule to attach to a budget -- see {@link EscalationType}. */
export interface BudgetEscalation {
  type: EscalationType;
  value: number;
  frequencyMonths: number;
  /** YYYY-MM; omit to start counting from the current calendar month. */
  startMonth?: string;
}

/**
 * Upsert: sets the target for a category whether or not one already exists. Omitting
 * `escalation` clears any schedule the budget previously had -- the whole row is replaced,
 * same as the target itself. `rollover: true` turns on carrying unused budget (or overspend)
 * into the next month; the server manages the actual start month, preserving it across a
 * resave so re-enabling never loses already-accumulated carry-in. `period` defaults to
 * "monthly" when omitted, and (unlike rollover's start month) is always resent explicitly on
 * every save, the same as the target itself -- escalation and rollover only make sense for a
 * monthly period, so the server rejects combining either with "weekly" or "quarterly".
 */
export function setBudget(
  category: string,
  monthlyLimit: number,
  escalation?: BudgetEscalation,
  rollover?: boolean,
  period?: BudgetPeriod
) {
  return request<Budget>("/budgets", {
    method: "POST",
    body: JSON.stringify({
      category,
      monthly_limit: monthlyLimit,
      escalation_type: escalation?.type ?? null,
      escalation_value: escalation?.value ?? null,
      escalation_frequency_months: escalation?.frequencyMonths ?? null,
      escalation_start_month: escalation?.startMonth ?? null,
      rollover: rollover ?? false,
      period: period ?? "monthly",
    }),
  });
}

export function deleteBudget(id: number) {
  return request<{ ok: true }>(`/budgets/${id}`, { method: "DELETE" });
}

// --- goals --------------------------------------------------------------------

/** Every goal, measured against what has actually been logged toward it. */
export function fetchGoals() {
  return request<GoalProgress[]>("/goals");
}

/** A suggested monthly contribution per open goal, one plan per goal currency. */
export function fetchGoalFunding() {
  return request<GoalFundingPlan[]>("/goals/funding");
}

export function createGoal(goal:{ name: string; target_amount: number; target_date?: string; currency?: string }) {
  return request<Goal>("/goals", { method: "POST", body: JSON.stringify(goal) });
}

/**
 * Any subset of the editable fields; omitted fields are left unchanged, and a null `target_date` takes
 * the deadline off. Currency can't be changed once set.
 */
export function updateGoal(id: number, changes: { name?: string; target_amount?: number; target_date?: string | null }) {
  return request<Goal>(`/goals/${id}`, { method: "PATCH", body: JSON.stringify(changes) });
}

/** Deletes a goal and every contribution logged toward it. */
export function deleteGoal(id: number) {
  return request<{ ok: true }>(`/goals/${id}`, { method: "DELETE" });
}

/** A goal's contribution history, newest first. */
export function fetchGoalContributions(goalId: number) {
  return request<GoalContribution[]>(`/goals/${goalId}/contributions`);
}

/** Logs an amount toward a goal. A negative amount records money taken back out. */
export function addGoalContribution(goalId: number, contribution: { amount: number; date: string; note?: string }) {
  return request<GoalContribution>(`/goals/${goalId}/contributions`, {
    method: "POST",
    body: JSON.stringify(contribution),
  });
}

export function deleteGoalContribution(goalId: number, contributionId: number) {
  return request<{ ok: true }>(`/goals/${goalId}/contributions/${contributionId}`, { method: "DELETE" });
}

/**
 * Logs one real-world contribution split across several goals in a single request, sharing the
 * same date and note. Each entry's amount is that goal's own contribution taken at face value --
 * there's no currency conversion, so splitting by percentage of one total only makes sense when
 * the selected goals share a currency, which is the caller's job to arrange before computing
 * each entry's amount.
 */
export function addSplitGoalContribution(split: {
  date: string;
  note?: string;
  splits: { goal_id: number; amount: number }[];
}) {
  return request<GoalContribution[]>("/goals/contributions/split", {
    method: "POST",
    body: JSON.stringify(split),
  });
}

// --- insights ---------------------------------------------------------------

// --- keyword rules -----------------------------------------------------------

/** Your keyword rules, in the order they're tried (longest keyword first). */
export function fetchKeywordRules() {
  return request<KeywordRule[]>("/keyword-rules");
}

export function createKeywordRule(keyword: string, category: string) {
  return request<KeywordRule>("/keyword-rules", { method: "POST", body: JSON.stringify({ keyword, category }) });
}

export function deleteKeywordRule(id: number) {
  return request<{ ok: true }>(`/keyword-rules/${id}`, { method: "DELETE" });
}

export function previewKeywordRule(keyword: string) {
  return request<KeywordRulePreview>(`/keyword-rules/preview${qs({ keyword })}`);
}

/**
 * Re-decides transactions a rule categorized, against today's memory and rules. Only rule-set rows
 * are considered -- categories you set are never touched. `dryRun` (the default) only reports.
 */
export function reapplyRules(dryRun = true) {
  return request<ReapplyRulesResult>(`/categorize/reapply-rules${qs({ dryRun })}`, { method: "POST" });
}

/** `batchId` (an upload's id) adds that upload's own counts, for an import summary. */
export function runCategorization(batchId?: string) {
  return request<CategorizeResult>(`/categorize${qs({ batchId })}`, { method: "POST" });
}

// --- merchant memory --------------------------------------------------------

export function fetchMerchants() {
  return request<MerchantsResponse>("/merchants");
}

/**
 * Creates or replaces one memory rule. Omit the bounds for a catch-all; supply them to make the
 * rule apply only within an amount band, which is how one merchant maps to two categories.
 */
export function saveMerchantRule(rule: {
  merchant_key: string;
  category: string;
  min_amount?: number;
  max_amount?: number;
}) {
  return request<{ ok: true; merchants: MerchantMemory[] }>("/merchants", {
    method: "POST",
    body: JSON.stringify(rule),
  });
}

export function forgetMerchant(id: number) {
  return request<{ ok: true }>(`/merchants/${id}`, { method: "DELETE" });
}

export function forgetAllMerchants() {
  return request<{ ok: true; forgotten: number }>("/merchants", { method: "DELETE" });
}

/**
 * Reads rules from a CSV in the merchant export's shape. "merge" keeps rules the file doesn't
 * mention; "replace" leaves memory holding exactly the file. Rejected whole if any row is bad --
 * the ApiError's body then carries `errors`, one line-numbered message per problem.
 */
export function importMerchants(file: File, mode: MerchantImportMode) {
  const form = new FormData();
  form.append("file", file);
  return request<MerchantImportResult>(`/merchants/import${qs({ mode })}`, { method: "POST", body: form });
}

export function fetchSummary(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<SummaryResponse>(`/summary${qs({ accountId, from: range.from, to: range.to })}`);
}

/**
 * applicable is false for "all time" or a half-open range -- see ComparisonResponse. Passing
 * `compareAgainst` compares against that exact range instead of the auto-derived previous period;
 * omit it (or pass null) to keep the default behavior.
 */
/** One category's drill-down for the active range and account. 404s for an unknown category. */
export function fetchCategoryDetail(category: string, accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<CategoryDrilldown>(`/category-detail${qs({ category, accountId, from: range.from, to: range.to })}`);
}

/** Spend per day in range, for the Dashboard's calendar heatmap. */
export function fetchDailySpend(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<DailySpend>(`/daily-spend${qs({ accountId, from: range.from, to: range.to })}`);
}

/** Merchants ranked by spend in range -- see TopMerchantsResponse. */
export function fetchTopMerchants(accountId: number | null, range: DateRangeValue = ALL_TIME, limit = 10) {
  return request<TopMerchantsResponse>(`/top-merchants${qs({ accountId, from: range.from, to: range.to, limit })}`);
}

/** One calendar year summarised; omit `year` for the newest year with data. Ignores the date filter. */
export function fetchYearReview(accountId: number | null, year?: number | null) {
  return request<YearReview>(`/year-review${qs({ accountId, year })}`);
}

export function fetchComparison(
  accountId: number | null,
  range: DateRangeValue = ALL_TIME,
  compareAgainst?: DateRangeValue | null
) {
  return request<ComparisonResponse>(
    `/summary/comparison${qs({
      accountId,
      from: range.from,
      to: range.to,
      compareFrom: compareAgainst?.from,
      compareTo: compareAgainst?.to,
    })}`
  );
}

export function fetchRecurring(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<RecurringResponse>(`/recurring${qs({ accountId, from: range.from, to: range.to })}`);
}

/** Price rises, charges continuing after a cancel flag, and piles of small same-category plans. */
export function fetchRecurringAudit(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<SubscriptionAuditResponse>(`/recurring/audit${qs({ accountId, from: range.from, to: range.to })}`);
}

/**
 * `range` narrows which income transactions feed detection, same as {@link fetchRecurring}.
 * Omit `month` to get the newest month with income data for `actualThisMonth`, independent of
 * whatever `range` is filtering the detected list to.
 */
export function fetchRecurringIncome(
  accountId: number | null,
  range: DateRangeValue = ALL_TIME,
  month?: string
) {
  return request<RecurringIncomeResponse>(
    `/recurring-income${qs({ accountId, from: range.from, to: range.to, month })}`
  );
}

/** Transactions whose amount stood out against their own category's typical spend. */
export function fetchAnomalies(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<AnomaliesResponse>(`/anomalies${qs({ accountId, from: range.from, to: range.to })}`);
}

/**
 * Flags a merchant as "cancel" (a reminder shown alongside its series until you clear it) or
 * "exclude" (hides it from recurring detection for good). Set from the Recurring page, in
 * context next to the series it applies to.
 */
export function saveRecurringOverride(merchantKey: string, action: RecurringAction) {
  return request<RecurringOverride>("/recurring/overrides", {
    method: "POST",
    body: JSON.stringify({ merchant_key: merchantKey, action }),
  });
}

/** Every flagged or excluded merchant, for the management view in Manage. */
export function fetchRecurringOverrides() {
  return request<RecurringOverride[]>("/recurring/overrides");
}

/** Clears an override — un-flags a cancellation, or brings an excluded merchant back into view. */
export function clearRecurringOverride(id: number) {
  return request<{ ok: true }>(`/recurring/overrides/${id}`, { method: "DELETE" });
}

/** Earliest and latest dates on record, used to anchor the date-range presets. */
export function fetchDateBounds(accountId: number | null) {
  return request<DateBounds>(`/date-bounds${qs({ accountId })}`);
}

/** The cached forecast for this account, or for every account combined when null. */
export function fetchPredictions(accountId: number | null) {
  return request<PredictionsResponse>(`/predictions${qs({ accountId })}`);
}

export function refreshPredictions(accountId: number | null) {
  return request<PredictionsResponse>(`/predictions/refresh${qs({ accountId })}`, { method: "POST" });
}

export function resetAllData() {
  return request<{ ok: true }>("/reset", { method: "DELETE" });
}

// --- export -----------------------------------------------------------------

export type ExportKind =
  | "transactions"
  | "categories"
  | "monthly"
  | "predictions"
  | "recommendations"
  | "merchants"
  | "net-worth"
  | "balances";

/**
 * Builds a download URL rather than fetching. The browser handles the response, which keeps
 * the filename the server sets — fetching would give us a blob with that header discarded,
 * and the app would have to invent a filename to hand back.
 */
export function exportUrl(
  kind: ExportKind,
  params: {
    accountId?: number | null;
    range?: DateRangeValue;
    category?: string;
    month?: string;
    tag?: string;
    search?: string;
  } = {}
) {
  const { range, ...rest } = params;
  return `/api/export/${kind}.csv${qs({ ...rest, from: range?.from, to: range?.to })}`;
}

// --- backup -------------------------------------------------------------------

/**
 * A download URL rather than a fetch, for the same reason exportUrl is — the browser keeps the
 * filename the server sets. Covers accounts, categories, transactions, merchant memory, budgets,
 * recurring overrides, savings goals, and tags; forecasts aren't included, since regenerating
 * one is one click.
 */
export function backupUrl() {
  return "/api/backup";
}

/**
 * Restores from a file this same export produced — replacing everything currently in this
 * instance, not merging with it. `json` should be that file's untouched text.
 */
export function importBackup(json: string) {
  return request<BackupSummary>("/backup/import", {
    method: "POST",
    body: json,
  });
}

// --- transfers ----------------------------------------------------------------

/** Likely transfers between your own accounts, newest first. Spans every account and all time. */
export function fetchTransferSuggestions(limit = 50, batchId?: string) {
  return request<TransferSuggestionsResponse>(`/transfers/suggestions${qs({ limit, batchId })}`);
}

export function fetchTransferPairs() {
  return request<{ confirmed: TransferPairView[]; dismissed: TransferPairView[] }>("/transfers");
}

type PairRef = { debit_id: number; credit_id: number };

/** Moves both sides of each pair into the transfer category; pairs that no longer qualify come back in `skipped`. */
export function confirmTransfers(pairs: PairRef[]) {
  return request<{ confirmed: number; skipped: (PairRef & { reason: string })[] }>("/transfers/confirm", {
    method: "POST",
    body: JSON.stringify({ pairs }),
  });
}

/** "Not a transfer" -- stops the pair being suggested again. Changes no transaction. */
export function dismissTransfers(pairs: PairRef[]) {
  return request<{ dismissed: number }>("/transfers/dismiss", {
    method: "POST",
    body: JSON.stringify({ pairs }),
  });
}

/** Undoes a confirmation (restoring both categories) or forgets a dismissal. */
export function undoTransferPair(id: number) {
  return request<{ ok: true; restored: number }>(`/transfers/${id}`, { method: "DELETE" });
}

// --- refunds ------------------------------------------------------------------

/**
 * Credits that look like refunds of earlier purchases, newest refund first. `batchId` keeps only
 * pairs with a side from that upload -- what an import summary asks after.
 */
export function fetchRefundSuggestions(limit = 50, batchId?: string) {
  return request<RefundSuggestionsResponse>(`/refunds/suggestions${qs({ limit, batchId })}`);
}

export function fetchRefundPairs() {
  return request<{ confirmed: RefundPairView[]; dismissed: RefundPairView[] }>("/refunds");
}

type RefundRef = { purchaseId: number; refundId: number };

/** Takes each refund off its purchase; pairs that no longer qualify come back in `skipped`. */
export function confirmRefunds(pairs: RefundRef[]) {
  return request<{ confirmed: number; skipped: (RefundRef & { reason: string })[] }>("/refunds/confirm", {
    method: "POST",
    body: JSON.stringify({ pairs }),
  });
}

/** "Not a refund of this" -- stops the pair being suggested again. Changes no transaction. */
export function dismissRefunds(pairs: RefundRef[]) {
  return request<{ dismissed: number }>("/refunds/dismiss", {
    method: "POST",
    body: JSON.stringify({ pairs }),
  });
}

/** Unpairs a confirmed refund, or forgets a dismissal. */
export function undoRefundPair(id: number) {
  return request<{ ok: true }>(`/refunds/${id}`, { method: "DELETE" });
}

// --- who owes you ----------------------------------------------------------------

/** Split charges with money still to come back, newest first. */
export function fetchOwed(accountId: number | null) {
  return request<OwedResponse>(`/owed${qs({ accountId })}`);
}

/**
 * Records money paid back toward a split charge: `repaymentId` links the credit it arrived as (its
 * amount and date); otherwise `amount`, defaulting to everything outstanding, today.
 */
export function recordRepayment(transactionId: number, body: { amount?: number; repaymentId?: number } = {}) {
  return request<{ ok: true; id: number }>(`/owed/${transactionId}/repayments`, {
    method: "POST",
    body: JSON.stringify(body),
  });
}

/** Takes a recorded repayment back. */
export function undoRepayment(id: number) {
  return request<{ ok: true }>(`/owed/repayments/${id}`, { method: "DELETE" });
}

/**
 * Settles several split charges at once: `repaymentId` spreads that credit over them, oldest first;
 * without it each is paid back in full today. Returns the repayments recorded, for undoing them.
 */
export function settleSplits(transactionIds: number[], repaymentId?: number) {
  return request<{ ok: true; ids: number[] }>("/owed/settle", {
    method: "POST",
    body: JSON.stringify({ transactionIds, repaymentId }),
  });
}

/** Every payment recorded as money paid back, newest first -- settled splits' included. */
export function fetchRepayments() {
  return request<{ repayments: RecordedRepayment[] }>("/owed/repayments");
}

/** Takes several recorded repayments back together. */
export function undoRepayments(ids: number[]) {
  return request<{ ok: true; undone: number }>("/owed/repayments/undo", {
    method: "POST",
    body: JSON.stringify({ ids }),
  });
}

/** Income sources against spending categories for the range -- see MoneyFlow. */
export function fetchMoneyFlow(accountId: number | null, range: DateRangeValue = ALL_TIME) {
  return request<MoneyFlow>(`/money-flow${qs({ accountId, from: range.from, to: range.to })}`);
}

/** Each account's balance projected forward from its latest logged balance. */
export function fetchCashFlow(horizonDays = 60) {
  return request<CashFlowForecast>(`/cash-flow${qs({ horizonDays })}`);
}

/** How current each active account's statements and balances are. */
export function fetchAccountFreshness() {
  return request<FreshnessResponse>("/accounts/freshness");
}

/** Likely double charges, newest first; `accountId` null means every account. */
export function fetchDuplicateCharges(accountId: number | null) {
  return request<{ groups: DuplicateChargeGroup[] }>(`/transactions/duplicates${qs({ accountId })}`);
}

/** "Not a duplicate" for exactly this group, so it isn't offered again. */
export function dismissDuplicateCharges(transactionIds: number[]) {
  return request<{ ok: true }>("/transactions/duplicates/dismiss", {
    method: "POST",
    body: JSON.stringify({ transaction_ids: transactionIds }),
  });
}

/** Every merchant (by key) with its name, if any, plus look-alikes worth merging. */
export function fetchMerchantNames() {
  return request<MerchantNamesResponse>("/merchant-names");
}

/** Names each merchant -- one key renames it, several merge them. Returns the name as stored. */
export function renameMerchants(keys: string[], name: string) {
  return request<{ ok: true; name: string; updated: number }>("/merchant-names", {
    method: "POST",
    body: JSON.stringify({ keys, name }),
  });
}

/** Takes the name off each, so it shows (and counts) as itself again. */
export function clearMerchantNames(keys: string[]) {
  return request<{ ok: true; cleared: number }>("/merchant-names/clear", {
    method: "POST",
    body: JSON.stringify({ keys }),
  });
}

/** "Not the same merchant" for one look-alike suggestion, by its shared word. */
export function dismissMerchantSuggestion(stem: string) {
  return request<{ ok: true }>("/merchant-names/suggestions/dismiss", {
    method: "POST",
    body: JSON.stringify({ stem }),
  });
}

/** How the last complete month went, for one account or all of them. */
export function fetchMonthlySummary(accountId: number | null) {
  return request<MonthlySummary>(`/monthly-summary${qs({ accountId })}`);
}

/** Every spending challenge with how it's going, newest start first. */
export function fetchChallenges() {
  return request<{ challenges: ChallengeProgress[] }>("/challenges");
}

/** Starts a challenge; limitAmount 0 means no spending, category null means all spending. */
export function createChallenge(body: {
  category: string | null;
  limitAmount: number;
  startDate: string;
  endDate: string;
  accountId: number | null;
  name?: string;
}) {
  return request<ChallengeProgress>("/challenges", { method: "POST", body: JSON.stringify(body) });
}

/** Challenges over pace, or broken or kept in the last few days -- for the alerts menu. */
export function fetchChallengeAlerts() {
  return request<{ alerts: ChallengeAlert[] }>("/challenges/alerts");
}

/** Challenge ideas from the account's own spending -- see ChallengeTemplateService. */
export function fetchChallengeTemplates(accountId: number | null) {
  return request<{ templates: ChallengeTemplate[] }>(`/challenges/templates${qs({ accountId })}`);
}

export function deleteChallenge(id: number) {
  return request<{ ok: true }>(`/challenges/${id}`, { method: "DELETE" });
}

/** Recent changes to transactions, newest first. */
export function fetchHistory(limit = 50) {
  return request<{ entries: HistoryEntry[] }>(`/history${qs({ limit })}`);
}

/** Undoes one change; rows changed again since are left alone and counted in `skipped`. */
export function undoChange(id: number) {
  // settingsRestored: categories, budgets, rules, merchant memory or names put back.
  return request<{ restored: number; skipped: number; removed: number; settingsRestored: number }>(`/history/${id}/undo`, {
    method: "POST",
  });
}
