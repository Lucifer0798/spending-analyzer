# Working context

Notes for picking this project up cold — environment quirks, conventions, and decisions
that would otherwise get re-litigated. `README.md` explains what the app *is*; this covers
how to work on it.

**Getting up to speed:** read `README.md`, then this file. That should be enough to start.

---

## Environment (this machine)

| | |
|---|---|
| Java | 21+ installed. No Maven — use `./mvnw` (`mvnw.cmd` on Windows). CI and the image use 25; the compile target stays 21, so any JDK from 21 up builds and runs it |
| Node | 22 |
| Shell | Git Bash and PowerShell both available |
| `gh` CLI | Installed at `C:\Program Files\GitHub CLI`, **not on PATH**. Prefix commands with `export PATH="$PATH:/c/Program Files/GitHub CLI"` |

| Docker | Desktop 4.87 / engine 29.7.2, WSL2 backend. Must be **running** — start `Docker Desktop.exe` first, the daemon does not start on demand |

### Six traps that cost time

**`JAVA_HOME` is not set on this machine.** `mvnw` fails before doing anything with *"JAVA_HOME
not found in your environment"* even though a JDK is installed. Point it at the JDK for the one
command rather than changing the system setting:

```bash
JAVA_HOME="/c/Program Files/Java/jdk-23" ./mvnw.cmd -o verify
```

**`-o` (offline) fails straight after a Dependabot bump.** The new dependency version isn't in the
local Maven repository yet, so an offline build reports it as missing. Run one build online
(drop `-o`) to fetch it; offline works again after that.

**A running app locks the jar.** If `./mvnw clean` fails with *"The process cannot access the
file because it is being used by another process"*, a Spring Boot process is still holding
`target/spending-analyzer.jar`. It is not a build problem. `pkill -f` does **not** reliably
kill Windows Java processes — use PowerShell:

```powershell
Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
  Where-Object { $_.CommandLine -like '*spending-analyzer*' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
```

**A running Vite dev server breaks `-Pfrontend`.** Same trap, other half of the app. The profile
runs `npm ci`, which deletes `client/node_modules` — and Windows refuses to unlink Rolldown's
native binding while Vite holds it, so the build dies with `EPERM ... unlink
rolldown-binding.win32-x64-msvc.node`. Nothing is wrong with the build; stop the dev server:

```powershell
Get-CimInstance Win32_Process -Filter "Name = 'node.exe'" |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
```

Docker builds are immune — they run against a clean copy inside the container, which is a good
reason to reach for `docker build` when only checking that packaging still works.

**`oxlint-disable-next-line` means the literal next line, not the next line of code.** A
multi-line explanatory comment placed between the directive and the statement it's meant to
cover breaks it silently — the warning stays, pointing at the same line, with no error telling
you the comment did nothing. Put the directive on the line immediately above the flagged
statement; if you want a longer explanation, put that comment *above* the directive instead:

```tsx
// Longer reason can go here, across as many lines as it needs.
// oxlint-disable-next-line react/set-state-in-effect
setLoading(true);
```

**Stale `target/test-classes` can mask a fix.** Maven does not remove deleted resources on an
incremental build, so a config file you deleted can still be on the test classpath and make a
correct fix look broken. When test behaviour contradicts the source, run `clean` before
debugging further.

---

## Workflow

`main` is protected: no direct pushes, the required CI checks must pass, and a branch must be up
to date with `main` before merging. Enforced for admins, so there is no bypass without turning
protection off in **Settings → Branches**.

Required checks are **Client (React + Vite)**, **Server (Spring Boot)** and **Docker image**.
Adding a job to the workflow does not make it required — that is a separate setting under
**Settings → Branches**.

> **CodeQL is deliberately not required.** It runs on every change and weekly, and its findings
> belong in the Security tab. Blocking a merge on a scanner's opinion trades a real cost for a
> judgement call that a human should be making.

- Branch names: `feat/*`, `chore/*`, `docs/*`
- Squash merge, delete the branch
- If a PR goes `BEHIND` after something else merges: `gh pr update-branch <n>`, wait for CI, then merge
- Dependabot runs weekly. Minor/patch are grouped per ecosystem; majors arrive separately

---

## Decisions worth not re-opening

Each of these looks like an oversight until you know the reason.

**Duplicate detection compares counts, not matches.** Rejecting every exact match would throw
away genuine repeat purchases — two identical coffees on one day are real. Only the surplus
over what is already stored gets imported.

**Recurring detection requires a steady amount *and* a steady rhythm.** Cadence alone flags the
weekly supermarket run, which makes the view useless. Charges sharing a date collapse into one
billing event; without that, two cards billed by the same merchant on the same day produce a
zero-day gap that drags the median interval to zero and hides the subscription entirely.

**Merchant memory maps one merchant to one category.** Wrong for somewhere like Amazon that
spans Shopping and Subscriptions — the first answer sticks until corrected. Accepted trade; the
correction path and per-entry *forget* are the escape hatches.

**`user` memory entries outrank `ai` ones.** `ai` entries were written by the model this app
used before its built-in rules; nothing writes them now, but older memory and imported files still
carry them, and they still never overwrite a category fixed by hand.

**The net worth exports reuse `NetWorthService`, not a second calculation.** `net-worth.csv` is
`compute()`'s history — each account's last balance carried forward, archived accounts left out —
written as `date,currency,net_worth`; with one currency `compute()` returns a flat history, which
the controller wraps as a single `CurrencyNetWorth` so `CsvExportService.netWorthHistory` only
ever sees per-currency series. Several currencies come out as separate series in the same file,
never summed. `balances.csv` is `findAllForActiveAccounts()` as-is. Neither takes the date or
account filter, like the page itself; nothing logged gives a header-only file, and the page
disables both links until there's history.

**Undo is snapshot-based and refuses to overwrite newer work.** `ChangeLogService` writes a
`change_log` row (V28) per change, its `payload` JSON (Jackson 3's `tools.jackson` `ObjectMapper`)
holding `RowChange(before, after)` per affected transaction -- `after` null for a delete -- plus
`MemoryChange`s and, for an import, the upload batch id. Recorded from the controllers: single PATCH
(summary `"desc" → Category` when only the category changed, else `Edited "desc"`), bulk-category
(the review queue uses it), single and bulk delete, `reapply-rules` with `dryRun=false` (snapshot of
every `rule` row before, re-read after), and each upload. `recordEdit` drops rows that came out
identical, and records nothing if nothing changed. Undo restores a row only if every stored column
still equals `after` (`sameStored`); otherwise it's skipped and counted. Deletes come back via
`insertWithId` -- AUTOINCREMENT never reuses an id, and `transaction_tags` rows outlive a delete, so
tags reattach (as do links: "Undoing a delete restores its links"); receipts were deleted and don't
(the entry carries `receiptsLost`). A category correction's memory lesson is captured *before* the
`remember` call (`memoryBefore`: the catch-all rule's category and source, or none) and undone only
while the catch-all still holds the corrected category as 'user'; then it's set back (`setCatchAll`)
or removed (`deleteCatchAll`). Undoing an import deletes the batch's remaining rows the way bulk
delete does. Entries past the newest 200 are dropped on insert; reset and backup restore clear the
log, since its snapshots describe a dataset that's gone. PATCH checks the whole request before
writing any of it, in one transaction: a 400 for one field used to leave the fields before it saved,
with no entry here.

> Undo in place: each recording endpoint returns its entry as `changeId` (null when nothing was
> recorded) -- PATCH/DELETE `/transactions/{id}`, bulk-category, bulk-delete (via `withChangeId`,
> since `Map.of` refuses a null) and `UploadResponse.changeId`. The client's `UndoNote` shows
> "text · Undo · ×" where the action happened and calls the same `/history/{id}/undo`, then shows
> `describeUndo`'s wording (shared with History). TransactionsTable keeps one `lastChange`; the
> uncategorized review keeps its note up after undoing (clearing it there left the old "✓ X →
> Category" line showing); the upload summary's "Undo this import" replaces the summary with what
> was removed.

**Undo never brings back a reference to something gone.** Categories are named as text and accounts
by id, with no foreign keys, so nothing else would stop it. A category deleted or renamed since
isn't put back: the rest of an edit is undone without it, a deleted row returns uncategorized (the
review queue asks again), memory is forgotten rather than set back, and a budget or rule naming it
is skipped. A deleted row whose account is gone returns to the default one, where deleting an
account moves its transactions -- or is skipped, if that's in another currency. Undoing a rename
also renames what's been filed under the new name since; undoing an added category is refused while
anything uses it (`CategoryRepository.inUse`). An entry's id is the insert's generated key: `SELECT
MAX(id)` handed 101 of 160 parallel edits somebody else's, whose Undo then undid the wrong change.

**The double-charge detector groups by account, merchant key and cents, and skips habits.**
`DuplicateChargeService` reads every debit outside transfer and income categories, keys it by
account + `MerchantNormalizer` key + amount in cents, and drops any key seen on `HABIT_DAYS` (4) or
more distinct dates -- the daily coffee -- before clustering the rest by date: a charge joins the
cluster while it's within `WINDOW_DAYS` (2) of the previous one, so three in a row chain into one
group. A real double charge at a habitual merchant is missed by design; flagging every habit would
make the panel useless. Clusters of two or more are groups, newest first. "Not a duplicate" stores
the group's sorted, comma-joined ids in `duplicate_dismissals` (V27); a further matching charge
makes a different key, so the bigger group is offered again. Nothing is deleted or changed.
Dismissals are in the backup without bumping `CURRENT_VERSION` (an optional field; a v9 file without
it restores as none) and cleared by reset.

**The Manage page is one component per section, sharing data, `run` and one banner.**
`ManagePage` still loads everything the sections display together (`reload`), owns `run` (do the
write, reload, call `onAccountsChanged`, set the notice or error; it resolves to the write's result,
or undefined if anything failed, so callers read that instead of setting a variable from inside the
action -- oxlint's `react(immutability)` flags that). Forms clear their fields only when it resolved to
something (`.then((done) => done !== undefined && ...)`): before that, a refused save -- "already
exists" -- showed the error and wiped what had been typed and the single error/notice banner,
and passes those down; each section in `components/manage/` keeps its own form drafts (the budget
drafts, the new account/category fields, the merchant rule form, file-import progress). The two
file imports don't fit `run` -- a rejected merchant file lists per-row errors in its own section --
so they get `reload` and a `Banner` (`setError`/`setNotice`) instead. The split was checked by
rendering the page before and after it: identical `innerHTML`, 57,840 characters.

**The Transactions page is split the same way: the list stays in `TransactionsTable`, each row's
actions move into the row.** `TransactionsTable` keeps what the whole page shares -- the page of
rows and `load`, the filters and debounced search, the selection, `editingId`, the one error line
and the `lastChange` undo offer. `components/transactions/` has `TransactionRow` (category picker,
split, tags, receipt, Edit/Delete, each with its own API call), `EditRow` (owns its draft while
open), `BulkActions` and `FilterPresets` (owns the preset list). A row changes itself in place
through `onPatch` (tags, the receipt flag, an optimistic category) or asks for `onReload`. Two
pieces of state stay up on purpose so nothing a user half-typed is lost: the "+ tag" drafts, kept by
id in the page so they outlive opening a row's editor, and the bulk bar's chosen category and tag --
`BulkActions` stays mounted and renders nothing with no selection, as the inline bar's state did.
Checked by rendering the page in seven states (default, reviews open, two ticked, a row being edited,
page 2, a search, search cleared) before and after: identical `innerHTML` in each.

**A merchant name is a label on the `MerchantNormalizer` key; descriptions never change.**
`merchant_names` (V29) maps key → name; keys sharing a name are merged. Each place reads the names
once per run (`MerchantNameRepository.load()` → `Names`) and decides what a merge means there:
top merchants and the year review group by `names.label(key)`, so merged spellings are one row;
recurring stays one series per key (two spellings can be two subscriptions, and pooling charges
would muddle both cadences) and gets `name` beside `merchant` -- the key stays, because recurring
overrides are stored against it; the cash-flow forecast, bills calendar, subscription audit
(`names` beside `merchants`) and double-charge groups show the name but still group by key. Merchant
memory looks up its own key first and, failing that, the most recently taught (`updated_at`) of the
spellings it's merged with -- a correction's lesson stays on the key it was taught for, so taking a
name off undoes the sharing. Search can't compute a key in SQL, so a term matching a name gets the
matching keys, then every distinct description that normalizes to one, then `description IN (...)`;
that only runs when some name matches. A name differing only in case from one other merchants have
takes that spelling, so "amazon" joins "Amazon". Reset keeps names, like merchant memory; backups
carry them (and turned-down suggestions) as optional fields with no version bump. The rename
endpoint is `POST /api/merchant-names`, not PUT: `CorsConfig` allows GET/POST/PATCH/DELETE only, and
the Vite proxy sends an Origin, so a PUT is refused as "Invalid CORS request" in development.

**Settings changes are recorded by snapshot, not by per-action undo code.** A Manage write calls
`changeLog.watch(table, where, params)` for each table it can touch, does its work, then
`recordSettings(...)`, which re-reads the watched rows (by `where` again, to catch created rows, and by
key, for rows a rename moved out of `where`) and keeps every row that differs as a `TableChange`
(before/after maps; null before = created, null after = deleted). Undo walks them last-first and puts
a row back only while it still equals `after` (`hit_count` ignored, since categorizing bumps it); a
clash with a unique constraint (a category re-created under the old name) counts as "changed since"
and is skipped, not a failure -- SQLite reports that as error 19, which Spring doesn't always
translate, so `isConstraintViolation` checks the code. Table and key names come only from `KEYS`.
A category rename or delete watches every table the cascade reaches (transactions' `category`
column only, memory, budgets, keyword rules, transfer pairs' previous categories), so one entry undoes
it all. Category PATCH now validates everything before writing anything, so a bad color no longer
leaves a rename half-applied. The History id comes back in an `X-Change-Id` header
(`ChangeHeader.ok`), not the body: most of these endpoints return the saved entity, and wrapping it
would change their shape. `request` in `api.ts` copies the header onto the parsed body as
`changeId` when the body doesn't already carry one (transaction writes put it in the body), so
`changeIdOf(result)` works for both. `ManagePage.run` uses it to show `UndoNote` in a toast fixed to
the bottom of the screen -- the page is long, and the banner at the top is often out of view. CORS
exposes the header for cross-origin setups. A new keyword rule that categorized transactions at once
gets no toast Undo: that categorizing isn't part of the rule's entry, so Undo would half-work.

**Challenges are computed on read and never store progress.** `challenges` (V30) holds only the
promise: category (null = all spending), `limit_amount` (0 = no spending), dates, account (null =
all). `ChallengeService.progress` works the rest out each time from `StatsService` -- the same spend
definition as everything else (no income or transfers, split share counts), via a new per-category
`computeDailyTotals` overload -- so a late statement can still break one. Broken is spent above the
limit plus a cent of slack (so rounding never breaks a kept one); a cap's "on pace" is spent within
the limit's share of the days so far. "Saved" compares to the scope's average daily spend over the 90
days before the start, null when that window has no spend. All accounts in mixed currencies is "not
applicable" rather than mixing. The card shows every challenge regardless of the Dashboard's filters
(each carries its own dates and account) and starts new ones today, scoped to the account filter.
Create/delete are History entries, offered for undo in the card (`UndoNote`, using the id from
`X-Change-Id`); a new row's watch is `id > maxId()`, since AUTOINCREMENT ids only
grow. Category rename/delete cascade into challenges like budgets (delete removes them; undoing the
delete brings them back).
`ChallengeService.alerts()` feeds the header menu: OFF_PACE (a running cap with `onPace` false),
then BROKEN and KEPT only while recent -- `brokenOn` (the first day the running total passed the
limit) or the end date within `RECENT_DAYS` (3) -- so a broken challenge is news, not a month of
nagging. Kept items use a new AlertsMenu tone, `good` (green dot); a menu of only good items shows ★
"update" in green instead of ⚠ "alert". The click hands off `showChallenges`: the Dashboard's card
scrolls itself into view once loaded, with finished ones shown, since broken and kept sit there.

**Every page but Upload is a lazy chunk, prefetched when idle.** `App.tsx` keeps a `pageLoaders`
map of `import()`s; each page is `lazy()` over its loader, and an effect calls every loader on
`requestIdleCallback` once signed in, so the first screen needs only the 264 kB entry (81 kB gzip,
down from one 866 kB file) while every tab is still fetched -- and cached by the service worker --
for instant switches and offline use. Recharts lands in its own shared chunk with the chart pages.
Pages render inside `PageBoundary` (keyed by tab): Suspense with "Loading…", and an error boundary
offering Reload if a chunk can't be fetched (offline before it was cached, or a deploy replaced it).

**Renaming in place uses the same endpoint as Manage, with the row's keys.** `MerchantTotal` now
carries `keys` (every merchant key the row stands for -- several once merged) and `named`, so a top
merchants or Year row renames its whole group and stays merged; a Recurring row is one series, one
key (`merchant`), so renaming it there can move it out of a merged group -- intended, since it's
that series. `RenameMerchant` keeps its Undo in its own state, so rows are keyed by `keys` (which a
rename doesn't change) rather than the label, and the Recurring sections reload with a quiet
`refresh` -- their `load` swaps the table for "Finding…", which would unmount the row and its Undo. The category page,
uncategorized review and double-charge review have it too: `UncategorizedMerchant` gained `name` (its
`merchant` stays the key memory learns) and `DuplicateChargeService.Group` gained `key` (its
`merchant` was already the label); both rename that one key. Never put the ✎ inside a `truncate`
element: it clips the ✎, its Undo and the rename box along with the name (review round four found
the uncategorized review's ✎ unreachable on a phone). Truncate a span holding only the name, capped
at `max-w-[calc(100%-1.75rem)]` so the ✎ fits beside it. Both review lists' text column is
`grow basis-48`, not `flex-1` (basis 0, so it never wrapped and was squeezed to ~90 px on a phone).

**The monthly summary is computed on read and hedges rather than asserts.** `MonthlySummaryService`
takes the last complete calendar month by `Clock`, follows the account filter and ignores the date
filter. It reuses `computeCategoryTotals`, `BudgetService.progress(month)` and `ChallengeService.all()`
and stores nothing. `newestTransaction` is set when the latest transaction on record is before the month's
end (the month may not be fully imported -- a rent not yet imported reads as a big "drop"), and
`dataStarts` when the record begins more than `START_SLACK_DAYS` into the month before. Budgets count
only if monthly and created by the month's end, via `budgets.created_at`. `Budget` carries
`created_at` and backups restore it (`COALESCE(:createdAt, datetime('now'))`), so a restore keeps the
line; a backup from before that has none and restores its budgets as new, dropping them off the line
until next month -- a missing line, not a wrong one. Challenges count by end date and ignore the account filter, as the
card does. Dismissal is `localStorage` (one month key), a per-browser convenience like the theme.

**Challenge ideas skip what isn't a choice.** `ChallengeTemplateService` looks at the 90 days up to
the newest spend on record (not today, so a lagging import doesn't shrink every habit). The two
category ideas -- a no-spend week (most-frequent category, >= 8 purchases averaging <= 60) and
halving for 30 days (biggest category with >= 6 purchases) -- count only charges from merchants
recurring detection does *not* recognise over the year to that date. The first version didn't, and
on real data its top idea was "No Subscriptions for a week". The cheaper fortnight (85% of a usual two
weeks) counts everything. Categories with a running or upcoming challenge are skipped. Picking an idea
fills the form; its title becomes the name only if it's started unchanged.

**The Year page compares like for like.** `YearReviewService` takes the month numbers each year has
data for (any income or spend) and compares only those both have: category changes are summed month
by month over them (one category query per shared month per year), and `YearComparison` carries
spent, income, saved and savings rate for both, plus `likeForLike` when that's fewer months than one
of the years has. No month in common means no comparison (null), not a misleading one. A month only
partly on record (`StatsService.partialMonths`) is left out of both the comparison and
`quietestMonth`: it's the month the record ends in unless that's within 3 days of its end, and the
one it starts in when that's after day 7. Without that, 27 days of this October were set against all
of last October -- a rent not yet imported read as a big drop (found in review round three).
`quietestMonth` needs two candidates.

**Two ranges say what's on record.** `StatsService.recordRange` runs from the first to the last day
with any transaction; `availableRange` counts only *spending*, and only the budgets' default month
and the challenge ideas go by it (a month with just a paycheck in it so far isn't the one to
measure). Whatever asks how far the data reaches needs the first: `/date-bounds` and so the date
presets, the calendar's `recordFrom`/`recordTo`, how far a challenge is judged (`dataThrough`), the
monthly summary's caveats, `partialMonths`. By spending alone, a no-spend week looked like a missing
statement. `partialMonths` also keeps half a month out of the forecast and the goal plan's surplus
-- four days of December aren't a drop in spending -- unless there's no whole month to go by.

**A transaction's own note is separate from `split_note`.** `note` (V31) is free text on any
transaction; `split_note` belongs to a split and is cleared with it. PATCH `note` is trimmed, blank
or null clears it, over `MAX_NOTE_LENGTH` (500) is a 400; an edit without the key leaves it alone.
It is part of `sameStored`, so a note change is recorded in History (as "Noted …" / "Removed the
note on …" when it's the only change) and Undo restores it via `overwrite`; undoing a delete brings
it back through `insertWithId`. Searched beside the description in `appendSearchFilter`. The CSV
puts `note` last so sheets built on column positions still line up. A backup from before V31 has no
`note` field and restores as none. Any future rebuild of `transactions` must copy `note` too.

**Search reads amounts on the server.** `AmountSearch.parse` turns `42.50` / `$42.5` / `1,200` /
`.99` (exact), `>200` / `>=` / `<` / `<=` (one bound) and `10-20` / `10..20` / `10 – 20` (inclusive,
either order) into bounds in whole cents via BigDecimal -- no float drift, no narrowing cast. Bounds
compare `CAST(ROUND(t.amount * 100) AS INTEGER)`, the full statement amount, not a split share.
Comparisons are amounts only; an exact amount or a range is ORed with the usual description and
merchant-name match, because a plain number is often a store or reference number. Because it lives
in `appendSearchFilter`, the list, its count, CSV export and filter presets all get it.

**Text of several words also matches the merchant's key** (`descriptionsOfMerchantsLike`), not just
the description: the links from top merchants, the year review and the double-charge review search
for a cleaned name, "STORE OXFORD ST", and the description may have something between its words
("STORE 4471 OXFORD ST").

**Look-alike suggestions are deliberately narrow.** Keys are grouped by their first word (split on
anything not a letter or digit) when it's at least four characters, not all digits, and not a
processor or boilerplate prefix (`PAYPAL`, `SQUARE`, `ONLINE`, `POS`, ...; `GENERIC_STEMS`). The
offered name is the whole words all the keys start with ("Blue Bottle Coffee"), or the stem when
they share none (`AMAZON.COM` / `AMAZON MKTP` → "Amazon"), or a name some of them already have.
Nothing merges until the user says so; "Not the same" stores the stem in
`merchant_suggestion_dismissals`.

**Excel parsing has its own tests, run as .xlsx and as .xls.** `ExcelParsingTest` builds workbooks
with Apache POI in memory -- date cells in two formats, a text date, negative and `#,##0.00`
amounts, a formula, a missing row, debit/credit columns, a blank trailing header -- and runs each
case through `XSSFWorkbook` and `HSSFWorkbook`, which are different halves of POI. Nothing tested
Excel before, so a POI upgrade (5.5.1 -> 6.0.0) had no evidence either way; these passed on both
versions. Disabling the date-cell branch in `cellToString` fails the two cases where only the
cell type gives the right date (an ISO-formatted date cell still parses as text).

**Shared helpers instead of copies: `dates.ts`, `Money.round2`, App's `Handoff`.** Every client
date helper lives in `client/src/dates.ts` -- `dayMonth` ("Oct 14"), `dayMonthYear` ("Oct 14, 2026"),
`monthYear` ("October 2026" from "2026-10"), `addDays`, `isoDate`, `todayIso` -- all parsing and
formatting in UTC so an ISO date can't slide a day in another timezone. A dozen components had
their own copies (some parsing in local time, which gives the same calendar date). Two
deliberately different formats stay local: CategoryDetailPage's "Oct 26" chart tick and
YearReviewPage's month names. Server-side, `Money.round2` replaced thirteen identical private
`round`/`round2` helpers. In App, the hand-offs between pages (merchant search, category filter,
review panels, opened category, cash-flow scroll, upload account) are one `Handoff` object set only
through `go(tab, handed)`; every navigation replaces it whole, which is what used to take a
six-setter reset in the nav buttons -- and a new hand-off can't now be forgotten in that reset.

**The subscription audit is a pure function over `/recurring`'s own series.** `/recurring` and
`/recurring/audit` share `InsightsController.recurringSeries` (detection over spending, "exclude"
merchants dropped, "cancel" flags applied), and `SubscriptionAuditService.audit(series, overrides)`
needs no repositories, so it's unit-tested without Spring. Findings are numbers (`fromAmount`,
`toAmount`, `chargedOn`, `flaggedOn`, `yearlyAmount`), not sentences -- the client words them and
formats the currency. Rules: `still_charging` when the latest charge's date is *after* the date part
of the cancel override's `created_at` (same day is ambiguous, so not counted; turning an "exclude"
into a "cancel" starts it over), costed as a year at the latest price; `price_increase` when
`priceChanged` and the latest is above `previousAmount` and the series isn't flagged to cancel
(flagged, the rise is moot), costed as the difference times charges per year by cadence
(52/26/12/4/1); `overlap` when two or more unflagged series share category and cadence with each
latest charge under `SMALL_CHARGE` ($50, which keeps rent, insurance and most utility bills out) --
worded as "worth checking", since it's a heuristic. Sorted still-charging first, then by yearly
amount. The card is keyed to the charges list's data, so flagging from either updates both.

> Possible double charges joined the alerts menu later as one "nudge" item (between the serious
> items and statements due), fetched in App on the same every-tab-change cadence but *with* the
> account filter -- unlike the cash-flow and freshness alerts -- so the count matches what the
> Transactions page's own review lists when the item opens it (`Handoff.reviewDuplicates` ->
> `initialDuplicatesOpen` -> `DuplicateReview initiallyOpen`).

**Header alerts are one menu, not a badge each.** Over-budget, low-balance and statement-due
badges plus eight tabs wrapped onto several lines on a phone, so App builds one `AlertItem[]`
(serious first: overspent budgets as a single item, then each low account; then each statement due
as a "nudge") and `AlertsMenu` renders a "⚠ N alerts" button (just the count below `sm`, the word kept
for screen readers via `sr-only sm:not-sr-only`) that's red if any item is serious, amber otherwise.
The dropdown closes on an outside `pointerdown`, Escape, or picking an item. Items keep the old
badges' hand-offs. The statement item is no longer hidden on the Upload page, so picking it there
must still take effect: `UploadPage` is keyed on `uploadAccountId`, remounting it to re-read
`selectedAccountId`. In a hidden browser pane the cash-flow `scrollIntoView({behavior: "smooth"})`
doesn't move (no animation frames) -- an instant call does; check scrolling with the pane visible.

**Statement reminders are derived, with nothing stored.** `AccountFreshnessService` is two grouped
queries -- `MAX(date)`/`COUNT(*)` over `transactions` and over `account_balances` per account -- joined
to active accounts. `statementDue` needs at least one transaction (an account only ever logged by
balance, like a brokerage, has no statements to nag about) and a newest one more than
`DUE_AFTER_DAYS` (35: monthly statements plus grace) before today; `balanceDue` likewise needs a
logged balance. A future-dated row clamps to 0 days. The service takes a `Clock` like
`CashFlowService`. The header badge is amber (a nudge), next to the red over-budget and low-balance
ones, and hidden on the Upload page itself where the list already says it; App fetches freshness on
the same every-tab-change cadence as the cash flow. Clicking sets `uploadAccountId`, read once when
Upload mounts as its `selectedAccountId` and cleared by the nav. The Upload page re-fetches after
each import (keyed on the result), so the account just caught up drops its badge at once.

**The low-balance badge reuses `/cash-flow` as-is.** App fetches it alongside budgets and shows a
badge for accounts with `warn` (and a `firstNegativeDate`). Unlike the budget fetch it isn't
account-filtered -- a checking account about to run dry matters whichever account is selected --
and it re-fetches on every tab change, because balances are logged on the Net Worth page and
App's `refreshKey` doesn't hear about that. Clicking sets `showCashFlow`, the usual read-once
hand-off (nav buttons clear it); `CashFlowSection` scrolls itself into view the first time its
forecast loads, guarded by a ref so a later reload (logging another balance) doesn't scroll again.

**The import summary counts one upload, not the whole categorization run.** `/categorize` always
works through every uncategorized row -- an older row a new rule now recognises should benefit --
which is why the upload page's counts used to add up to more than the file imported. With
`batchId` (the upload's id, from `UploadResponse`), `categorizeAll(batchId)` also tallies that
upload's rows on their own (`CategorizeResponse.batch`) and reports the rest as `earlier`. The page
shows "already in the file" (`preCategorized`) plus the batch's memory/keyword/built-in/unmatched,
which together equal Imported. Transfer suggestions take the same `batchId`; pairing still runs
over everything (so the pair is the same pair either way) and only then keeps those with a side from
that upload. A pair whose halves the rules already filed under Transfer isn't suggested, so it isn't
counted -- correct, there's nothing left to fix. "Review transfers" uses the same mount-time
hand-off as "Review uncategorized" (`reviewTransfers` in App -> `initialTransfersOpen` ->
`TransferReview initiallyOpen`).

**The cash-flow forecast is per account and reuses recurring detection on every transaction.**
`CashFlowService` starts each active account with a logged balance from its newest balance plus
`netChangeAfter` (credits minus debits at full `amount` -- not split shares, which are what you owe,
not what left the account; any category, transfers included). `asOf` is the newest transaction
after the balance date, else the balance date. It then runs `RecurringDetectionService.detect`
separately on the account's debits and credits (`findByAccountAndType`, all categories -- the
Recurring page's spending-only feed would miss a fixed transfer to savings). Monthly, quarterly
and yearly series step with `plusMonths`/`plusYears` from the last real date (always from `last`,
so Jan 31 gives Feb 28 then Mar 31, not Mar 28); weekly/biweekly step by the median interval. A
series whose first expected date is on or before `asOf` is late: one cycle late, a debit is counted
once on `asOf + 1` (`overdue`), a credit isn't; two cycles late, the series is ignored as stopped.
"exclude" recurring overrides are skipped; "cancel" ones still count. Same-day events sort money in
first. `warn` is only for checking/savings/cash; `stale` when `asOf` is over 45 days before today.
The service takes a `Clock` (package-private constructor, `@Autowired` on the public one) so tests
pin today. Irregular spending is deliberately not modelled -- a fitted "daily burn" would be a
second forecast with its own failure modes; the UI says the result is the optimistic case instead.

**Don't strip the end of a description with a plain `x+$` regex.** `\s+\d{3,}\s*$` retries a long run
of spaces from each of its characters, so one cell of 40,000 took seconds. `MerchantNormalizer` scans
back from the end instead; a lookbehind (`(?<!\s)\s+...`, as in `RefundMatchingService`) is just as
fast, but CodeQL ignores it and still reports polynomial ReDoS. Both have 5-second timeout tests.
CodeQL's PR check only covers alerts a PR adds -- two of these sat open on `main` for months -- so
look at `main`'s own alerts too.

**OFX import stores the FITID and matches on it first; everything else is unchanged.**
`OfxParser` (its own service, not more of `FileParsingService`) reads SGML 1.x and XML 2.x the same
way: each `<STMTTRN>...</STMTTRN>` block, then every `<TAG>value` up to the next `<` -- aggregates
are closed in both dialects, leaf values only in XML. Blocks are found by a forward scan
(`transactionBlocks`), not a `<STMTTRN>(.*?)</STMTTRN>` regex: CodeQL flagged that as polynomial
ReDoS -- many opening tags with no closing one rescan to the end from each -- and the scan also
caches the next closing tag, since re-searching for it per block is just as quadratic. A block
missing its closing tag ends at the next opening one; a test feeds 2 MB of unclosed tags under a
5-second timeout on a separate thread (regex matching ignores interrupts). First occurrence wins, so a nested
`<PAYEE><NAME>` can't override the row's own. The sign of TRNAMT decides debit/credit (TRNTYPE varies
by bank); DTPOSTED (else DTUSER) keeps only the calendar date; a comma-only decimal is read as a
decimal point. Description is NAME and MEMO joined with " - " unless one contains the other. Bytes
decode as strict UTF-8, falling back to Windows-1252. More than one `STMTRS`/`CCSTMTRS` is refused,
and a CURDEF that differs from the account's currency is refused in `UploadController`.

> FITIDs go in `transactions.external_id` (V26, `ALTER TABLE ADD COLUMN`, partial index on
> `(account_id, external_id)`; deliberately *not* unique, because "skip duplicates" can be switched
> off). `ParsedTransaction` gained `externalId` with a 5-arg constructor kept for every CSV/Excel
> caller; `Transaction` gained `external_id`. Dedupe: a row whose FITID the account holds, or which
> repeats an earlier FITID in the same file, is skipped outright; the rest go through the count
> check, but -- when the file has IDs -- counted only against stored rows with `external_id IS NULL`.
> Otherwise a stored coffee with ID A would use up the count for a new identical coffee with ID B.
> The backup version was *not* bumped: `external_id` is an optional field on `Transaction`, a
> version-9 file without it restores with nulls, and bumping would have made every existing nightly
> backup unrestorable for nothing. Any future rebuild of `transactions` (like V23) must carry
> `external_id` across.

**The service worker caches the shell only, and is hand-written rather than a plugin.** No
`vite-plugin-pwa`/Workbox: with no precache manifest to generate, the rules fit in one file.
Navigations are network-first (cached copy stored under `/`, used only when the fetch throws);
`/assets/*` are cache-first, since Vite hashes them; each fresh page load prunes cached assets the
new build no longer uses. "Uses" walks references from `index.html` through each script
(`assetPaths`): the page names `/assets/x`, the entry's preload list `assets/x`, and a chunk
importing another `./x.js`. Pruning by `index.html` alone deleted every lazy page chunk on each load
-- checked by running the worker's own `assetPaths` over a real `dist/` build, which first missed
the two chunks with no shared dependencies (imported only as `./x.js`). Pruning (and caching the page) runs after
the navigation is answered, under `event.waitUntil`: it reads every chunk, which on a new build's
first load means downloading them all, and awaiting it first held the page back until the whole app
had arrived -- found in review, proved with a Node harness running the worker against hanging
downloads. `/api` is never intercepted -- no private data in Cache Storage, nothing to clear on
sign-out. It registers only in production builds (`import.meta.env.PROD`). The manifest is
`manifest.json`, not `.webmanifest`: Spring Boot's MIME table has no `webmanifest` entry, so it would
be served as a generic binary. `SecurityConfig.SHELL` permits the manifest, `sw.js`, `/icons/**`
and the apple-touch icon -- browsers fetch them before any sign-in. `beforeinstallprompt` is
captured in `main.tsx` before React mounts (it can fire first) and exposed via
`useSyncExternalStore`; the Claude desktop browser pane never fires it, so the button was tested by
dispatching a synthetic event. App's auth check now tells "server didn't answer" (`TypeError` from
fetch, or a 5xx such as Caddy's 502 during a restart) apart from "not signed in", showing **Try
again** instead of a login form that can't work; it re-runs when the browser comes back online.

**`GlobalExceptionHandler`'s catch-all honours Spring's own status-carrying exceptions.** Anything
implementing `org.springframework.web.ErrorResponse` (`NoResourceFoundException`, method not
allowed, missing parameter) now gets its own status instead of a 500 (invalid JSON and a mistyped
parameter, which don't implement it, are handled by name as 400s) -- before, a request for a missing
static file came back as "Unexpected error" with a 500. Found because browsers probe for icon files.

**Undoing a delete restores its links.** A delete's History entry also snapshots the refund pairs,
transfer pairs and split repayments the deleted rows were in (`Payload.links`, read in
`recordDelete` before the controller drops them). Undo puts each back, id and all (`INSERT OR
IGNORE`), once both its transactions exist again -- unless one has been claimed by something else
since (a credit now a refund, a transfer half or another split's repayment, or a purchase now
refunded), which keeps the newer claim -- or it no longer fits (review round seven): a refund goes
back only onto a purchase not split since and not refunded past its price by it, and a repayment
only if it doesn't repay more than its split charge now owes (it may have been paid back by hand). A link whose other side is still deleted is skipped; that
other side's own delete entry won't hold it either, since it was already gone. Entries from before
this have no `links` and undo just the rows. `UndoDeleteKeepsLinksTest` covers it.

**One transaction, one claim (review round five).** Transfers, refunds and split repayments each
take a credit out of income (and transfers and refunds a debit out of spending), so a transaction
claimed by two would hide the same money twice. Each refuses what another has claimed, in its
suggestions and when confirming: transfer matching skips confirmed refunds, purchases with a refund
paired and linked repayments (`TransferMatchingService.Claims`); refund matching skips linked
repayments; recording a repayment refuses a confirmed refund or a confirmed transfer half; and PATCH
refuses a split on a purchase with a refund paired (checked before anything in the request is
applied), as refund matching already refused a split purchase. `MoneyClaimedOnceTest` covers it.
Known gap: History's Undo can restore an old split onto a purchase paired with a refund since.

**Who owes you is split charges plus repayments.** A split (V17) is your share of a charge; the rest
is owed by whoever `split_note` names. `split_repayments` (V33) records money coming back: amount,
date, and optionally the credit it arrived as (`repayment_id`). `OwedService`: owed = amount -
share, outstanding = owed - repaid (cents; a split with nothing outstanding isn't listed). A linked
credit leaves income (`SplitRepaymentRepository.REPAID_AMOUNT`, by amount; see below) -- but only
while its charge is still split, so clearing a split (or an Undo that does) needs no clean-up and
splitting again brings it back. Spending is untouched: it already counts only the share. Suggestions
per charge: credits in its currency, unsplit, not a transfer/refund/linked, 3 days before to 90
after, no more than outstanding, and either naming someone from the note (`namesIn` drops words like
"owes"/"half"/"split") or exactly the outstanding amount -- both first, then a name, then the
amount. Recording refuses: not a split charge, nothing outstanding, more than outstanding, a debit,
a split credit, an already-linked credit, a confirmed refund, another currency. Deleting the charge
or the credit drops its rows. Undo is `DELETE /owed/repayments/{id}`, offered inline on the
Dashboard card. The Owed card drops a settled split and undoes only the last action, so `GET
/owed/repayments` (`OwedService.history`, Manage → Repayments) lists them all. Rows from one credit
are one entry (`RecordedRepayment`) undone together: undoing only some would leave the credit part
used, and a linked credit can't be recorded again. A charge no longer split keeps its entry, marked
as not counting. **One payment can settle several splits** (V34 dropped the one-row-per-credit
unique index): `settle` spreads a credit over the given splits oldest first, each taking what's
outstanding until it runs out, and refuses a credit bigger than their total, so what's allocated
from a credit never exceeds it. A credit already linked anywhere still can't be linked again.
`Owed.people` groups open splits by each name `namesIn` finds in their notes (two or more splits per
name and currency); a note naming several people puts a split in several groups, and "All paid back"
for one person settles those splits in full -- the group says "splits naming them", not what that
person owes. When a note writes a capitalized name past its first word ("Movie with Jo"),
capitalization is the signal (`capitalizedNames`): only Title-case words count, and the first word
only when what follows reads like a name ("Sam and Jo", "Sam, Jo", "Sam owes", "Sam's") -- so
"Movie" or "Concert" starting a sentence isn't a person. Otherwise names are words of three letters
or more (`WORD`), plus a capitalized two-letter word that isn't a common short one (`SHORT_NAME`,
less `NOT_SHORT_NAMES`: "Me and Jo" names Jo, not "Me"; a lower-case "jo" doesn't count). Words for
a time (`TIMES`) are never names: "Dinner March" isn't owed by March, though April and June can be
people. A first word with a part of its own is one when someone else has a part too -- "Sam $20, Jo
$30", not "Tickets 2, Jo" (`PART`). Descriptions are matched on words of two letters up
(`DESCRIPTION_WORD`), so "ZELLE FROM JO K" finds Jo. The Owed card ignores the account filter, like
Challenges -- the header's owed alert isn't filtered either, and a filtered card could open onto
nothing -- and both still render in the Dashboard's "no spending for this account and date range"
empty state (review round six). A linked credit leaves income by amount:
`SplitRepaymentRepository.REPAID_AMOUNT` (what's allocated from it to charges still split) comes off
it in `EFFECTIVE_AMOUNT`, and `INCOME_FILTER` drops it only when that's all of it
(`NOT_FULLY_REPAID`) -- so clearing one of several splits a payment covered brings back just that
split's part. Each split carries `quietDays` (since the later of the charge and its latest repayment
-- one dated before the charge doesn't count) and `nudge` (>= `NUDGE_AFTER_DAYS`, 30), which the
header's alerts read; `OwedService` takes a `Clock` like `ChallengeService` so tests fix "today".
The alerts menu measures itself on opening and shifts to stay 8px inside the screen: hung from the
button's right edge it had run 70px off the left on a wide screen, cutting every alert's text.
Backups carry `splitRepayments` (optional). List rows carry `owed_left` (0 once settled) and
`repayment_for`.

**Refunds are netted by pairing, not by recategorizing.** A refund used to count as income (the
categorizer files money in under Income) while its purchase still counted as spending.
`RefundMatchingService` suggests a credit as a refund of a purchase when they're in the same
account, from the same merchant (`refundMerchantOf` sets aside REFUND/RETURN/CREDIT/... before
`MerchantNormalizer`, and one merchant name over several keys counts as one), the credit is 0-120
days after, and no more than what's left of the purchase. A whole-amount match qualifies on its own;
a partial one also needs a refund word (`hasRefundWord`, which "CREDIT" alone isn't). Neither side
may be split or in a transfer category, and the purchase not in income. Greedy: whole amounts first,
then the nearest purchase; each credit used once, and a purchase only up to its amount. Confirming
writes a `refund_pairs` row (V32) and changes neither transaction, so undo is deleting the row and
there's no `prev_category` to keep. `StatsService` reads it: `EFFECTIVE_AMOUNT` is
`MAX(0, share - REFUNDED_AMOUNT)`, `SPEND_FILTER` drops a purchase refunded in full (no $0 rows in
counts or averages), and `INCOME_FILTER` drops a confirmed refund. The same fragments
(`RefundPairRepository.REFUNDED_AMOUNT` / `NOT_FULLY_REFUNDED` / `NOT_A_REFUND`) keep a fully
refunded purchase out of `findSpendingTransactions` (recurring detection, unusual charges, challenge
templates -- a partly refunded one comes back at full amount there, being rows not totals) and the
double-charge check, and a refund out of `findIncomeTransactions`. A category's drill-down lists its
latest spending the same way (`findSpendingInCategory`: debits, not refunded in full), each with
`spent` = share less refund, so the list adds up to the total. Deleting either side drops the
pair (like transfers); History's delete entry keeps it (`ChangeLogService.Links`), so undoing the
delete puts it back -- see "Undoing a delete restores its links". The list rows carry
`refunded` / `refund_for`; the CSV adds `refunded` last; backups carry `refundPairs` (optional, no
version bump). Suggestions take a `batchId` like transfers (a pair with either side from that upload),
for the import summary's "Review refunds" hand-off (`reviewRefunds` -> `initialRefundsOpen`). A paired
refund is left out of the uncategorized review: it counts nowhere, so a category would change nothing.
AI categorization still sees it -- harmless, since `NOT_A_REFUND` keeps it out of income whatever it's filed under.

**Transfer matching pairs strictly and changes nothing until confirmed.** `TransferMatchingService`
loads just id/account/currency/date/cents/is-transfer for every unsplit row, buckets credits by
currency + amount in cents, and keeps debit-credit edges in different accounts at most
`MAX_DAYS_APART` (3) days apart, skipping pairs already both in transfer categories, dismissed
pairs, and rows in a confirmed pair. It's greedy: edges sorted by days apart then ids, each row used
once, so the closest partner wins and the answer is stable. No fuzzy amounts (fees, FX): a wrong pair
hides real spending, a missed one just leaves things counted as before. Suggestions ignore the
account and date filters on purpose -- a transfer *is* two accounts. Confirming re-validates each
pair (skips with a reason rather than failing the batch), moves each side not already in a
transfer-flagged category into `transferCategory()` ("Transfer" if still flagged, else the first
flagged) with source `user`, and records the previous category/source on `transfer_pairs` (V25) for
undo. It doesn't teach merchant memory: "ONLINE PAYMENT" is a transfer because of its other half, not
its text. Undo restores a side only while it's still in a transfer-flagged category (checked by
flag, so renaming "Transfer" doesn't break it); a side recategorized since keeps the newer choice,
and a previous category deleted since falls back to uncategorized. Category rename/delete cascade
into the `*_prev_category` columns. Dismissals are rows with status `dismissed` and no prev values;
undoing one only deletes it. Partial unique indexes keep a transaction in at most one *confirmed*
pair. No foreign keys, like `transaction_tags`: single, bulk delete and reset drop pairs explicitly,
and the surviving half keeps its transfer category. The Manage list sorts by the debit's date, not
by when the pair was recorded, since "mark all" records a batch at once. Pairs are in the backup
(`CURRENT_VERSION` 8 -> 9).

**The money flow is the dashboard's totals rearranged, plus a client-side Sankey.** `/money-flow`
(`MoneyFlowService`) is `computeIncomeCategoryTotals` (new, `INCOME_FILTER` grouped by category)
and `computeCategoryTotals` tagged with each category's group; saved/shortfall is the difference,
at most one non-zero. Transfers are on neither side, which is why transfer matching matters here.
`moneyFlow.ts` builds the graph: income categories (+ "From savings" on a shortfall) -> one "Money
in" hub -> Saved first, then groups biggest first fanning out to their categories, then ungrouped
categories. Sinks under 2% of the hub fold into "Smaller categories" / "Other <group>" when there are
at least two. The Sankey uses `sort={false}` -- Recharts' own sort split a group's children apart
and crossed bands. Links take the color of where the money went (category color if set, else
`--series-2`); income and Saved are `--series-1`. Hover is a hand-rolled HTML tooltip (state set
from the custom node/link elements), not Recharts' Tooltip. Below `sm` the chart and legend are
hidden and the table is shown instead -- labels on both sides don't fit a phone.

**The category drill-down is assembled from the dashboard's own queries.**
`CategoryDetailService` uses `computeCategoryTotals` (total, count, share), `computeComparison`
(the change — null unless the range has both ends), `computeMonthlyTotals` for the timeline with
the new `computeMonthlyTotalsForCategory` mapped onto it (so a month the category skipped is 0,
not missing, and the per-month average divides by every month with spend), the new
category-filtered `computeMerchantTotals` overload, and `transactions.find(category, ...)` for the
latest ten. It therefore always agrees with the bar it was opened from. `GET /category-detail`
404s for a category that doesn't exist; mixed currencies on "all accounts" are not applicable.
Only the main category chart's bars open it (`onSelect`) — never the group rollup (a group isn't a
category) or "Uncategorized" — and a "View a category…" select under the chart gives keyboard
users the same thing. The page is an App tab with no nav button (`openedCategory`), keeps the
date and account filters, draws the **base** monthly budget (not this month's rollover-adjusted
limit) as a dashed line, and links out to Transactions pre-filtered by category (`initialCategory`,
the same mount-time hand-off as `initialSearch`).

> The client type is `CategoryDrilldown`, not `CategoryDetail`: `types.ts` already had a
> `CategoryDetail` (a category's own settings), and TypeScript *merges* two interfaces of the same
> name instead of erroring, so the clash would have compiled into a nonsense combined shape.
**Upcoming bills on the calendar are a client-side projection of recurring detection.**
`upcomingBills.ts` takes `/api/recurring` (full history, ignoring the date filter — "what's due" is
about now) and repeats each series from `next_expected_date` every `median_interval_days` up to 60
days ahead, so a weekly charge appears weekly. A `next_expected_date` already in the past becomes a
single *overdue* entry and is not projected further (its statement may just not be imported;
guessing past a missed charge compounds the guess). The amount is `last_amount` when
`price_changed`, else `average_amount`. No backend change. Markers use `--series-2` (orange), the
palette's second hue, so a bill never reads as a shade of the blue spend ramp, with a surface ring
to separate it from the fill. The month list extends forward to bill months; the default stays the
newest month with spend. Future months hide the weekday-average row and summarise expected charges
instead. The "expected" total excludes overdue and flagged-to-cancel bills and says so. Checked with
a Node (`--experimental-strip-types`) script: weekly repeats, overdue, horizon, sorting, price change.

**The spending calendar shades days on one scale for the whole range, by quantile.**
`GET /api/daily-spend` returns only days with spend (`StatsService.computeDailyTotals`, same
`SPEND_FILTER`/`EFFECTIVE_AMOUNT` as every total; not applicable across mixed currencies), and
`SpendingCalendar` fills the gaps. Step bounds are the 20/40/60/80th percentiles of every spending
day *in range*, not per month — so a shade means the same amount as you page through months, and
one $640 flight doesn't push every coffee day into the lightest step the way a max-based scale
would. The cost: very different amounts can share the top step; the tooltip gives the exact figure.
Colors are the dataviz palette's blue ramp as `--seq-0..4` with matching `--seq-ink-0..4`, run in
reverse under `.dark` so "least" always recedes toward the surface; every ink/fill pair was checked
at >= 5.3:1 (step 300 `#3987e5` failed 4.5:1 with white, so step 500 `#256abf` replaced it). Weekday
averages count *every* such weekday in the month, zero days included. The month shown is derived
(`picked` if still in range, else the newest month), never reset in an effect. A day click sets the
shared range to that day and opens Transactions.

> **`DateRangePicker` derives its selection from `value`.** It used to keep its own `preset` state,
> so a range set from elsewhere (the calendar) left it claiming "All time" while a one-day filter
> was active. Now it shows the preset whose range equals `value`, else "Custom…" with the dates; the
> only state left is `customOpen` (picked Custom, dates not typed yet). Two presets can be the same
> dates -- in December "This year" is also "Last 12 months" -- so `value` carries the `preset` it
> was picked as, which goes first while it still matches.

**Re-applying rules only ever touches `category_source = 'rule'` rows.** `CategorizationService`
has one private `Decider` (memory → keyword rules → built-in, built once per run) shared by
`categorizeAll` and `reapplyRules`, so the two can't disagree about precedence.
`POST /api/categorize/reapply-rules` loads `findByCategorySource("rule")` and re-decides each;
'user', 'cache' (memory), 'import' (from the file) and legacy 'ai' rows are never considered.
A rule row no rule supports any more goes back to **uncategorized** (category and source null)
rather than keeping a label nothing justifies, which drops it into the review queue. A row that
memory now answers becomes `cache` — memory outranks rules here exactly as at import. `dryRun`
defaults to true so a stray POST can't rewrite anything; the UI previews (counts plus up to 10
examples), then confirms with `dryRun=false`. `@Transactional`, and idempotent — a second run
changes nothing. Deleting a keyword rule deliberately does *not* re-apply on its own: the user
sees what would move first.

**Keyword rules sit between merchant memory and the built-in rules.** `keyword_rules` (V24:
`keyword UNIQUE COLLATE NOCASE`, category by name) is loaded once per `categorizeAll` into a
`KeywordRuleMatcher`, ordered longest keyword first then oldest. Precedence is memory → keyword
rules → `RuleBasedCategorizer`: an exact merchant the user corrected is more specific than any
keyword, and the user's keyword outranks the app's guess. Matching reuses
`RuleBasedCategorizer.wholeWord` / `matchText`, so "contains" means the same whole-word thing for
both kinds of rule (`VET` never matches `CORVETTE`). Hits are labelled `category_source = 'rule'`
like built-in ones (no CHECK rebuild needed); `CategorizeResponse` now splits `fromKeywordRules`
from `fromRules`. Category rename/delete cascade to `keyword_rules` in `CategoryRepository`,
alongside merchant memory and budgets. A rule is create/delete only (no edit, and a duplicate
keyword is 409): changing a category means delete-and-recreate, which keeps "what does VET mean"
unambiguous. Creating a rule doesn't touch transactions server-side; the Manage section then calls
`POST /api/categorize`, which only ever fills *uncategorized* rows, so a new rule never overwrites
a category someone chose. `GET /keyword-rules/preview` scans every transaction in Java (fine at
personal scale). Backups include the rules: `BackupData.CURRENT_VERSION` 7 → 8.

**The transactions table is one set of markup with two layouts.** Below `md`, `CARD_ROW` makes
each `<tr>` a `grid-cols-[auto_1fr_auto]` card and `CARD_CELL` makes each `<td>` a block placed by
`col-start`/`row-start` classes (checkbox | description + date line | amount spanning two rows;
category, tags, actions as full-width lines); `md:` restores `table`/`table-row`/`table-cell`, so
the desktop table is untouched. `thead` is hidden on phones, so a `md:hidden` "select all on this
page" sits above the list; the account column is hidden there too and its name rides along on the
date line. Chosen over a separate card component so a new column or action can't be added to one
layout and forgotten in the other. The header filter bar needed `flex-wrap` — it, not the table,
was what pushed the page to 529px.

> The review panel takes `refreshKey={transactions}`: any table change (a row's category set
> directly, a delete, a reload) yields a new array and re-fetches the queue. Before this it only
> refreshed after its own Apply, so categorizing from a row left a stale "N need a category".

**The uncategorized review queue is read-only; answering reuses `bulk-category`.**
`GET /api/transactions/uncategorized-merchants` (`UncategorizedReviewController` →
`UncategorizedReviewService`) groups `findUncategorized(accountId)` by `MerchantNormalizer` key
*and* account currency (a merchant on a USD and a EUR account is two rows, never one mixed
total), sorted by count, then total, then name, and returns each group's `transaction_ids`. The
client answers a group with the existing `PATCH /transactions/bulk-category`, which already sets
`category_source = 'user'` and teaches memory once per merchant — so there's a single write path
for "the user chose this category". A separate controller rather than another method on
`TransactionController` keeps that constructor (built by hand in some tests) unchanged. The
Upload page's "Review N uncategorized" uses the same mount-time hand-off as merchant search:
App sets `reviewUncategorized`, `TransactionsTable` reads `initialReviewOpen` once, and every nav
button clears it. The group key joins merchant and currency with a NUL built as
`String.valueOf((char) 0)`, following #73 — not a `"\u0000"` literal.

**Categorization and forecasting are in-process — no model, no API key, no network.** The Anthropic
SDK, `AnthropicService`, `AnthropicConfig`, `JsonSchemaBuilder` and `DotenvLoader` (which only ever
existed to read the key from `.env`) are gone; `/health` no longer reports `hasApiKey`.
`CategorizationService` is memory first, then `RuleBasedCategorizer` — static keyword lists, whole-
word regexes (`(?<![A-Z0-9])` + quoted keyword + `(?![A-Z0-9])`, so `BP` can't fire in `BPAY`),
first match wins. Order is the conflict policy: on a debit, **fees** before transfers (`TRANSFER
FEE` is spent), then **transfers** (`AUTOPAY`, `AUTO PAY` and `ONLINE PAYMENT` say how something was
paid, so they give way to a bill a later rule knows, "TMOBILE AUTO PAY", unless the description
mentions a card; a biller no rule knows still reads as a transfer), then subscriptions → dining
(`UBER EATS`) → transport (`UBER`) → groceries → travel → utilities → rent → healthcare →
entertainment → personal care → education → shopping last (`AMAZON PRIME` is a subscription, plain
`AMAZON` shopping). A credit that isn't a transfer is `Income`. An unmatched debit stays **null**,
never "Other" — the user categorizing it is what teaches memory. A rule naming a built-in that's
been renamed or deleted is skipped. Rule hits are written with `category_source = 'rule'` (V23
widened the CHECK; see below) and are **not** written to merchant memory, so memory stays "what the
user taught" and a rule fix reaches every later import. `CategorizeResponse` is now `fromMemory /
fromRules / unmatched` (was `fromModel / merchantsQueried`).

> `ForecastService` keeps the old `PredictionsPayload` shape so the cache, CSV exports and Dashboard
> needed no change. Per category, over the newest `WINDOW` (6) months *with any spend* (a
> whole-month gap is an import gap, skipped, and so is a month only partly on record; a month the
> category alone missed is a real 0): forecast = mean(last 3) when there are < 4 months, else the
> average of mean(last 3) and the least-squares point for next month **clamped to [0.5×, 1.5×]
> mean(last 3)** — the old prompt's "smooth out one-off spikes", made explicit. Trend = slope /
> window mean beyond ±5%; confidence = coefficient of variation (≤0.25 with 6 months → high, ≤0.5 →
> medium, else low; < 3 months is always low). Categories with no spend in the window are dropped.
> Suggestions (max 4, one per category, biggest saving first): fees in full; a category whose last-3
> average beats its earlier average by >15% and ≥ $10 → back to the earlier level; 15% trims of
> discretionary categories (Dining, Shopping, Entertainment, Subscriptions, Personal Care, Travel).
> Rent and fees are never "trimmed". Known weakness: a category alternating high/low months can read
> as mildly rising if the last three happen to hold more of the highs. All money in text uses
> `NumberFormat` for the account currency with no decimals.

> **V23 rebuilt `transactions`** (SQLite can't alter a CHECK) to allow `'rule'`, copying every
> column explicitly — including `split_share`/`split_note`, added by ALTER since V5's rebuild — and
> recreating all five indexes. It also carries the `sqlite_sequence` high-water mark across: copying
> explicit ids only advances the new table's sequence to the highest id *still present*, so after
> deleting the newest transactions their ids would be reissued — and anything still keyed to an old
> id would attach to the wrong row. The INSERT-then-UPDATE on `sqlite_sequence` covers both a
> populated copy and an empty one. Verified against in-memory copies (rows / newest deleted / all
> deleted) before shipping.

**Categories carry `is_income` / `is_transfer` flags** rather than the code matching the literal
names. That is what lets a user-created category be excluded from spend totals.

**`transactions.category` is TEXT, not a foreign key.** Renaming cascades inside one transaction
in `CategoryRepository.rename`. Keeping it as text avoided rewriting every DTO and the frontend
types for a single-user local app. Revisit if categories grow more structure.

**Amounts are stored unsigned; direction lives in `type`.** A negative amount would corrupt
every total that sums the column, which is why the edit endpoint rejects one.

**Date presets anchor to the most recent transaction, not today.** Statements are imported after the
fact, so "last 3 months" from today shows nothing for data ending a few months back. They follow
that transaction too (`followAnchor`): left ending on the old day, "Last 3 months" hid exactly what
had just been imported. Dates picked by hand stay put.

**Forecasts ignore the date filter.** A projection from a narrow window would be worse, and the
prediction cache is one row per account, not keyed by range.

**Period comparison needs both bounds of the range set, not just one.** A half-open filter (only
`from` or only `to`) has no defined length, so `StatsService.computeComparison` returns
`Optional.empty()` for it exactly as it does for "all time" — treating a missing bound as "use
the account's earliest/latest date instead" would produce a comparison window nobody asked for
and that changes size every time new data is imported. `ComparisonResponse.applicable` carries
that decision to the frontend explicitly, rather than the client having to infer "not applicable"
from an empty-looking payload.

**A custom comparison range is a third overload parameter, not a second code path.**
`StatsService.computeComparison(accountId, range)` still auto-derives the previous period exactly
as before; the new `computeComparison(accountId, range, explicitPreviousRange)` overload only
skips that derivation when a non-null range is actually passed, so every existing caller (and
every existing test) kept working unchanged. `explicitPreviousRange` still needs both of its own
bounds set — the same "no arbitrary guessing" rule `range` alone already had to satisfy — but,
unlike the auto-derived case, does *not* need to share `range`'s length: "this March vs last
March" is a real comparison worth making even though a leap year makes them different lengths,
and there's no length to defend once both ranges are independently chosen anyway.
`InsightsController.comparison` only builds that explicit range when the caller actually supplies
`compareFrom` or `compareTo` — if just one is given, `DateRange.of` produces a half-open range,
which `computeComparison` refuses the same honest way it already refuses a half-open primary
filter, rather than the controller having a second, different validation path to keep in sync
with the first.

**`PeriodComparison.custom` exists so the frontend doesn't have to compare two `DateRange`s to
find out which kind of comparison it's looking at.** The field is one boolean
(`explicitPreviousRange != null` at the point `computeComparison` builds the result), and it's
what lets `ComparisonCard` swap its heading between "Compared to the previous period" and "Custom
comparison" without re-deriving what the server already knows.

**`ComparisonCard`'s custom-range inputs stay visible through a half-typed pick, but the whole
card still hides by default.** The original behavior — render nothing for "all time," a half-open
filter, or mixed currencies — is preserved exactly when the user hasn't touched the new control:
`if (!applicable && !customizing) return null`. Once `customizing` is true, though, the card stays
up even if the in-progress custom range isn't complete yet (or comes back not-applicable), so
typing the first of two dates doesn't make the card vanish out from under the user mid-edit.
`customizing` can only become true by clicking a button that itself only exists on an
already-visible card, so this never makes the card appear before there is something to compare in
the first place — the discoverability of "you can customize this" is gated on the same
applicability check the card always had.

**Flyway owns the schema.** Never edit an applied migration — add `V6__*.sql`. SQLite cannot
alter a CHECK constraint in place, so widening one means the copy-and-swap rebuild used in `V5`.

**The `frontend` profile is off by default.** With it on, every `./mvnw verify` would download
Node and rebuild the client — around a minute added to a loop that otherwise finishes in seconds,
to produce something the tests never touch. Release builds and the Docker image pass `-Pfrontend`
explicitly. The cost is that a plain `java -jar` gives a working API and a 404 at `/`, which is
the right trade for how often each is run.

**Maven builds the frontend even inside Docker.** The obvious Dockerfile has a Node stage and a
Maven stage, which caches better — but then "how the client is built" is defined twice and the two
drift. The image runs `./mvnw -Pfrontend` instead, so `docker build` and a local release build
produce the same jar by the same path.

**The image is published from the job that tested it, not a separate one.** The `image` job
builds, boots and probes the container, and only then — on `main` only — tags and pushes it to
GHCR as `latest` and `sha-<commit>`. A separate publish job would rebuild, and would be free to
push something the smoke test never saw. Pull requests build and test but never push.

> GHCR rejects uppercase in a repository path and this owner has some, hence the `tr` in that
> step. The package inherited the repository's public visibility on first push — an anonymous
> `docker pull` worked immediately, with no manual step in Packages settings.

**Authentication is one shared password, and its default depends on how you run it.** No user
model: one person's data in one SQLite file, so accounts would mean an owner column on six
tables and a scoping clause in every query for a problem the app does not have. `AuthSettings`
holds the secret; blank means the gate is open and logs a warning, which is right for a local
run. The Dockerfile sets `APP_AUTH_REQUIRED=true`, so the *image* throws `MissingPasswordException`
at startup rather than coming up open — with a `FailureAnalyzer` so the operator sees a readable
block instead of sixty lines of stack trace. CI asserts both: 401 to an unauthenticated caller,
and a non-zero exit with no password.

> **A CSRF rejection reads as 401, not 403, when the caller is not signed in yet.** Spring routes
> `AccessDeniedException` for an anonymous user to the *authentication* entry point, which is
> ours and returns 401. So a stale `XSRF-TOKEN` cookie — from a redeploy, or another instance on
> the same port — looks exactly like a wrong password. `login()` in `api.ts` refreshes the token
> before submitting for precisely this reason; do not "optimise" that call away.

> **The CSRF cookie needs `CsrfCookieFilter` to exist at all.** Spring defers the token, so
> nothing writes the cookie until something reads its value — injecting a `CsrfToken` into a
> controller is not enough. Without the filter a client that has only made GETs holds no token
> and its first write is refused, as a 403 or, when not signed in, a 401 that reads exactly like
> a wrong password. `CsrfCookieTest` guards it, deliberately in its own class: the `csrf()`
> request post-processor primes a token for the request it decorates, which masks whether the
> app would have issued one on its own.

> **A `@SpringBootTest` that writes through MockMvc needs `@Transactional`.** The test database is
> a file, so anything not rolled back leaks into whichever test asserts on it next. `AuthGateTest`
> broke `BudgetControllerTest` this way before the annotation was added.

**Login lockouts are tracked per caller address, in memory, not in the database.** One account means
one thing to guess, so `LoginAttemptLimiter` locks a caller out after `app.auth.max-attempts`
consecutive wrong passwords, for `app.auth.lockout-minutes`. Per-address rather than global, so
guessing from one network never blocks the owner signing in from another. In-memory rather than
persisted: a restart already drops every other piece of session state, and a table plus a cleanup
job would be solving a problem that already resets itself for free. An attempt counts as wrong from
the moment it starts (`begin`), in one step with the check of the count, until the password turns
out right: checking one is slow on purpose, and counting afterwards let 60 guesses sent at once all
be tried.

> `LoginAttemptLimiter` takes a `Clock` via a package-private constructor specifically so
> `LoginAttemptLimiterTest` can advance time without a real sleep to prove a lockout expires.
> `LoginRateLimitTest` covers the HTTP-level wiring instead (status, `Retry-After`, per-caller
> isolation) against the real endpoint, and clears the shared limiter bean's state in
> `@BeforeEach` — it is a singleton that outlives each `@Test` method, so a lockout left behind by
> one case would otherwise leak into the next.

**CORS defaults to loopback on any port, not `*`.** Once the app is one artifact the frontend is
same-origin and needs no CORS at all; the only real caller from another origin is the dev server.
The port has to be a wildcard (`http://localhost:[*]`) rather than a pinned 5173: Vite moves to
5174 and upwards when another project already holds 5173, and a pinned origin turns that into a
403 on every write while reads appear to work — a genuinely confusing failure, and one that
already happened here. `CorsConfigTest` covers both the fallback port and the rejection cases.
`CORS_ALLOWED_ORIGINS` widens it, and the container sets it blank. This is *not* access control —
that is the shared-password gate described above.

**Merchant memory is one row per amount band, not one per merchant.** `merchant_key` is no
longer unique; `MerchantCategory.bestMatch` picks the narrowest band containing the amount, with
source as the tie-break. Two consequences that bit during the change: `remember`'s upsert conflict
target is the whole band, and `recordHits` is keyed by row id — keyed by merchant it would credit
every band for a hit only one of them answered.

> Bounds are stored numbers with `1e12` standing in for "unbounded", **not** NULL. SQLite treats
> NULLs as distinct in a UNIQUE index, so NULL bounds would let duplicate catch-all rows through
> the upsert instead of updating.

**Merchant import is validate-everything-then-write, in `MerchantImportService`, with its own
upsert.** `parse` reads every row and collects line-numbered errors (capped at
`MAX_REPORTED_ERRORS` plus an "…and N more"); any error throws `ImportException` before `apply`
runs, so nothing is half-written. `apply` is `@Transactional` and calls
`MerchantCategoryRepository.importRule` — not `saveRule`, because `saveRule`'s `'ai'` branch is
`DO NOTHING` on conflict, which would silently drop an imported `ai` rule whenever a band already
exists. `importRule` overwrites category *and* source and resets `hit_count` to 0 (hits counted
this instance's matches under the old rule). The controller returns `{error, errors}` on a 400 so
the client's `ApiError.body.errors` can list every line under the Merchant memory heading.
Created vs updated is counted by checking bands present before writing; `replace` reports
`removed` from `deleteAll()` instead.

> The export writes a UTF-8 BOM (every `CsvExportService` file does, for Excel), and Commons CSV
> leaves it glued to the first header (U+FEFF, then `merchant_key`), so the import strips it before
> matching headers, or a round trip fails on its own file (`exportRoundTrips` proves this: remove
> the strip and it fails). The constant is built as `String.valueOf((char) 0xFEFF)` deliberately:
> writing the escape through tooling put a raw invisible BOM byte into the source once, and GNU
> `sed` reads `\u` in a replacement as "uppercase next char", turning the escape `\uFEFF` into
> `FEFF`. Even this note had two raw BOM bytes in it until they were spelled out as U+FEFF; check
> with `LC_ALL=C grep -c $'\xef\xbb\xbf'` after touching any of this. Statement upload
> (`FileParsingService`) strips the BOM the same way now, and also had a sign bug on re-importing
> an export; see "Statement upload strips a UTF-8 byte-order mark" under the column-mapping notes.

**`RecurringSeries` carries override fields it never sets itself.** `RecurringDetectionService`
always constructs one with `flaggedForCancellation=false, overrideId=null` — it has no dependency
on `RecurringOverrideRepository` and never will, the same separation `MerchantCategory`'s bands
keep from the categorization that reads them. `InsightsController.recurring()` is what actually
applies overrides, in two passes over the detected list: a `filter` drops any merchant with an
`exclude` row before the totals are summed (so an excluded merchant contributes nothing, not just
disappears from the visible list), then a `map` calls `RecurringSeries.withOverride(...)` — a
hand-written wither, since records don't get one for free — to layer in a `cancel` row's flag.
Both look the override up by `s.merchant()`, which is already the normalized key
`MerchantNormalizer.normalize()` produces, so there's no re-normalizing on the way in.

> A "cancel" flag is deliberately just a note that survives past the moment it stops being true.
> If the subscription is actually cancelled, the charges stop, and eventually the series ages out
> of the window and stops being detected at all — but the override row lingers, un-cleared, until
> someone visits Manage and removes it. That's accepted: cleaning it up automatically would need
> to guess whether "no longer detected" meant "cancelled as planned" or "range too narrow to see
> it," and guessing wrong silently would be worse than a stale row sitting in a list built
> specifically so stale rows have somewhere to be found and removed.

**`due_in_days` and `price_changed` are computed inside `analyseGroup`, not bolted on afterward.**
Both need data `analyseGroup` already has in scope — `nextExpected` for the countdown, the full
`occurrences` list for the price comparison — so extending the same method that builds the rest of
`RecurringSeries` was simpler than a second pass over the detected list. `RecurringDetectionService`
gained a `Clock` field via the same package-private-constructor-plus-`Clock.systemDefaultZone()`-default
pattern `GoalService` and `LoginAttemptLimiter` already use, so `RecurringDetectionServiceTest` can
fix "today" with `Clock.fixed(...)` instead of asserting `due_in_days` against a moving target. The
price comparison uses the average of every occurrence *except* the last, not just the immediately
prior one — a single prior charge could itself be a one-off blip that the steady-amount check
happened to let through, where an average of everything before the change is a steadier baseline to
measure the jump against. `PRICE_CHANGE_THRESHOLD = 0.02` exists to separate "the price actually
changed" from cent-level rounding noise between otherwise-identical charges; it deliberately doesn't
need to relate to `MAX_AMOUNT_VARIATION` (0.15), since that threshold already ran on the *pre-change*
occurrences either way — a real price hike concentrated in one occurrence moves the coefficient of
variation far less than it moves a two-point average comparison.

> `due_in_days`/`price_changed`/`previous_amount` ride along on `/recurring-income` too, since both
> endpoints share one detector and one DTO. A negative `due_in_days` there just reads as "the usual
> payday came and went" rather than a bill being overdue — harmless, and cheaper than forking the
> DTO to hide a field one of the two callers doesn't have a use for yet.

**Recurring income needed zero changes to `RecurringDetectionService` itself.** `detect(List
<Transaction>)` was already fully agnostic about spending vs. income — cadence and consistent
amount are the only signals it looks at, computed the same way regardless of what the list
contains. The only new code is `TransactionRepository.findIncomeTransactions`, the mirror of
`findSpendingTransactions` (credits in income categories, instead of debits outside them), and
`InsightsController.recurringIncome` wiring that list into the same detector. This is the payoff
of the detector taking a plain `List<Transaction>` rather than querying for spending transactions
itself.

**Recurring income deliberately has no cancel/exclude override, unlike `/recurring`.** "Cancel"
describes dropping a subscription you're paying for; there's no income-side equivalent of that
intent. "Exclude" (a false positive) is still theoretically possible, but a personal account has
far fewer income sources than spending merchants, making a whole override management screen for
it not worth building until it's actually needed. `RecurringSeries` objects returned from
`recurringIncome()` are used exactly as `detect()` produces them, with no `withOverride(...)`
pass the way `/recurring` has.

**`actualThisMonth` and `totalMonthlyEquivalent` are deliberately not compared against each
other.** `totalMonthlyEquivalent` is `annualizedIncome / 12`, the exact same smoothing
`/recurring`'s figure of the same name already does for spending — an average, not a claim that
the measured month specifically will see that much. A quarterly bonus averaged into a monthly
figure will honestly disagree with most individual months by design, so presenting the two as
"expected vs. actual" with an implied should-match relationship would be a precision the detector
doesn't have. They're computed independently and shown side by side instead:
`StatsService.computeIncomeTotal` sums actual income for one resolved month (mirroring
`BudgetService.resolveMonth`'s "newest month with data, not today" default, via
`StatsService.latestIncomeDate`), while the recurring list and its monthly-equivalent figure are
computed from whatever `from`/`to` range the page has active, same as `/recurring`'s own list.

**`computeIncomeTotal`/`latestIncomeDate` use `jdbc.queryForObject`, not
`jdbc.query(...).stream().findFirst()`.** The latter is a real trap for a nullable scalar
aggregate: `Stream.findFirst()` wraps its result in `Optional.of(...)`, which throws
`NullPointerException` outright when the single row's mapped value is itself `null` — exactly
what `MAX(t.date)` produces when there's no income yet. `availableRange` gets away with the
`.stream().findFirst()` pattern because its `RowMapper` wraps the nullable columns inside a
`DateRange` record — the record itself is never null, only its fields are — but a bare nullable
`String`/`Double` result has no such wrapper to hide behind. `queryForObject` doesn't have this
problem: for a single-row, single-column aggregate, it returns `null` directly rather than
throwing, which is exactly what every other single-scalar query in this codebase
(`CategoryRepository.exists`, `BudgetRepository`'s counts) already uses it for.

**`EFFECTIVE_AMOUNT` (the split-share fallback) applies to income the same as it does to
spend.** `computeIncomeTotal` sums `COALESCE(t.split_share, t.amount)`, not `t.amount` — a
deposit split with someone else (a shared reimbursement, a joint account payroll) counts only
your share toward "actual income," the same symmetry a shared expense already gets. No special
case was needed to make this true; it fell out of reusing the same constant.

**`AnomalyDetectionService` uses the median, not the mean, deliberately.** A category's "typical"
amount has to survive the very outlier it's being used to judge — a mean would get dragged toward
a $400 charge sitting in an otherwise-$80 category, quietly raising the bar the $400 charge itself
needs to clear. The median moves far less for one extreme value, the same reasoning
`RecurringDetectionService` already leans on for interval and amount consistency (median interval,
coefficient of variation off a mean amount — though there the mean is safe, since a recurring
charge is defined by having *no* outliers to begin with). `MIN_SAMPLES = 5` exists because a
median of two or three points isn't a "typical" worth naming; a category under that count is
skipped entirely rather than flagging or clearing everything in it by chance. Categories are never
compared to each other — grouped, judged, and thresholded independently, the same per-merchant
independence recurring detection already has for cadence.

> Like `RecurringSeries`, nothing about a `SpendingAnomaly` is stored — `AnomalyDetectionService`
> is pure logic over whatever `TransactionRepository.findSpendingTransactions` returns, recomputed
> on every `/api/anomalies` call. There's no override table the way `recurring_overrides` gives
> recurring detection somewhere to attach "I know, ignore this" — an anomaly is inherently a
> one-off past event, not an ongoing pattern something needs to be remembered about across
> requests the way a subscription's cancel/exclude flag does.

**`InsightsController.anomalies` refuses to compare across currencies, same as `/recurring`.** A
category's median has no single unit once "all accounts" spans more than one currency — comparing
a $400 USD charge to a category baseline built from mixed USD and EUR amounts would be
meaningless, not just imprecise. `mixedCurrencies: true` with an empty list is the same shape
`/recurring` already returns for the same reason, so `AnomaliesCard` on the frontend renders
nothing in that case exactly the way `BudgetsCard` does.

**Net worth is manual snapshots, not derived from a starting balance plus transactions — decided
explicitly, not by default.** The alternative (one starting balance per account, every transaction
netting against it automatically) needs no re-entry, but silently drifts from reality on any
statement gap, missed import, or miscategorization, with no way to detect the drift — a wrong
number that looks exactly as confident as a right one. `account_balances` instead holds exactly
what was logged, on request: `AccountBalanceRepository.upsert` keyed on `(account_id, date)`, the
same "one true value as of a day" `PredictionsCacheRepository`'s per-account key already models,
just with a date added. The number is taken literally, positive or negative, with no sign-flip
based on `accounts.type` — `AccountBalanceCard` on the frontend is the only place that knows a
credit card's balance is a bill rather than a holding, asking "how much do you owe" and negating
it before the request goes out; the API and the stored value never see a "type" concept at all.

**`NetWorthService.computeForCurrency` reconstructs history with a single forward pass, not a
query per date.** Rows come back from `AccountBalanceRepository.findAllForActiveAccounts` already
ordered by date then account id. Walking them once, updating a `Map<accountId, balance>` as each
row is seen and emitting a history point only when the date changes, gets the carry-forward
behavior (every account's *last known* balance counts toward every date, not just the ones it was
itself logged on) in O(n) with no re-fetching. The same map holds the answer for "current total"
and "each account's latest balance" at the end of the loop, so one pass produces both the current
snapshot and the whole history.

> Archived accounts are excluded at the repository query (`WHERE a.archived = 0`), not filtered
> in the service afterward — so an archived account's past balances vanish from history retroactively
> the moment it's archived, not just from the current total. This was a deliberate scope cut for
> v1: correctly preserving an archived account's contribution to *past* points while excluding it
> from the *current* one would need each history point to know which accounts were active as of
> that date, not just which are active now.

**`AccountBalanceRepository` and `NetWorthService` follow the goals/tags split: mutate on the
resource, read in its own controller.** `POST`/`GET`/`DELETE /api/accounts/{id}/balances` live on
`AccountController` since a balance is a sub-resource of one account, mirroring how transaction
tags live on `TransactionController`; the cross-account `/api/net-worth` view gets its own
`NetWorthController`, mirroring how `/api/goals` is separate from whatever reads across every
goal. Deleting an account calls `accountBalanceRepository.deleteByAccountId` directly in
`AccountController.delete`, the same explicit cleanup `GoalController.delete` does for
contributions — there are no foreign keys in this schema, so nothing does it automatically.

**`NetWorthResponse` mirrors `SummaryResponse`'s currency/perCurrency duality exactly, not
`/recurring`'s "refuse and ask for one account."** Recurring detection and budgets are scoped to
one thing at a time (a merchant, a category) where "pick an account" is a reasonable ask; net
worth is inherently "the whole picture across every account," the same shape a combined dashboard
summary is. `currency` is `null` with `perCurrency` populated once active accounts disagree,
`"USD"` with empty lists when nothing has been logged at all yet — that empty-state default matters
because `null` already means something specific (mixed currencies) and reusing it for "no data"
would make the frontend's `NetWorthPage` treat an empty instance as a currency mismatch it needs to
explain, rather than the plain "nothing logged yet" it actually is.

**`BackupService.restore` is the only `@Transactional` boundary; the six `restoreAll` methods
have none of their own.** Each is `DELETE FROM <table>` followed by a batch insert that writes
every column including `id` — deliberately raw SQL rather than going through `create`/`upsert`,
which would assign fresh ids and silently break every reference a backup file has between tables
(a transaction's `account_id`, a budget's category name). Calling six non-transactional methods
in sequence from one `@Transactional` service method is what makes a restore atomic: if row five
fails, Spring rolls back all of it, not just what came after the failure. `predictions_cache` is
cleared the same way from inside that method despite never being part of the backup itself —
`BackupData` has no field for it, so `PredictionsCacheRepository.deleteAll()` is called directly
rather than threaded through `BackupData` for a table that was never going to round-trip anyway.

> Explicit ids into an `AUTOINCREMENT` column are not a hack — SQLite advances `sqlite_sequence`
> to match the highest id it has ever seen inserted, explicit or not. An account created after a
> restore gets the next id in sequence, never one already used by a restored row.

**Goal progress is summed from logged contributions — there is no balance anywhere to read it
from.** Every other derived number in this app (spend totals, budgets, recurring detection) is
computed from categorized transactions, but a transaction only says "this much moved in a
category," never "this account currently holds this much." A savings goal needs the latter, and
this app has no source for it — so `GoalService.progress` doesn't try to infer one. It sums
`goal_contributions.amount` for the goal (`GoalContributionRepository.totalsByGoal`, one grouped
query for every goal rather than one query per goal) and compares that to `target_amount`
directly. A negative contribution is a withdrawal, not a validation error — `CHECK (amount <> 0)`
is the only constraint, so the sum can legitimately go down.

> `remaining` clamps at zero (`Math.max(0, target - saved)`) rather than going negative the way
> `BudgetProgress.remaining` does. The two read oppositely: a budget going negative means "over,"
> which is bad and worth surfacing as a specific number; a goal exceeding its target is already
> fully achieved, and "-200 remaining" would read as confusing rather than informative. `achieved`
> (`saved >= targetAmount`) is the flag the UI actually branches on for the "reached" state.

**Pace projection took an injectable `Clock`, following `LoginAttemptLimiter`'s precedent, not a
bare `LocalDate.now()`.** `GoalService` gained a package-private constructor taking a trailing
`Clock` (now `goals, contributions, stats, Clock`) alongside the public one without it, which defaults to
`Clock.systemDefaultZone()` — the public constructor needs an explicit `@Autowired` once a second
constructor exists, or Spring can't pick one and the context fails to start (this broke on first
pass; the fix was adding the annotation, not removing the second constructor). Tests build a
`GoalService` directly with `Clock.fixed(...)` to assert a projected date exactly rather than
computing an expected value relative to whatever day the suite happens to run on.

> `Clock.systemDefaultZone()`, not `systemUTC()` the way `LoginAttemptLimiter` uses it. That
> class only measures elapsed *duration* for a lockout, where a timezone is irrelevant; this one
> answers "what calendar date is today" to match against `date` strings the rest of the schema
> already treats as local dates with no timezone of their own (same assumption `BudgetService`
> makes with `YearMonth.now()`). `systemUTC()` here could read as tomorrow or yesterday depending
> on where the server runs relative to the user.

> A date more than a century off is no projection (`Projections.dateAfter` returns null): a dollar
> saved toward ten thousand gave the year 35000, which the client can't read. PATCH with
> `target_date` null or blank takes the deadline off; leaving the key out leaves it alone.

**The pace calculation measures from the first contribution ever logged, not a trailing window.**
Unlike `StatsService.computeMonthlyCategorySeries`'s three-month moving average, which has months
of transaction history to smooth over, a goal typically has a handful of contributions total —
averaging only a recent slice would swing hard on every new entry rather than settling toward a
representative rate. `GoalService.monthlyPace` instead divides the total saved by
`ChronoUnit.DAYS.between(firstContributionDate, today)` (floored at one 30.44-day month — see
below) and scales by 30.44 (the average days per month) to get a `$/month` figure comparable to
how budgets already frame targets.

> Once more than a month has passed, the 30.44 conversion cancels out algebraically in the "days
> to go" calculation (`(remaining / monthlyPace) * 30.44`, where `monthlyPace` already carries a
> `* 30.44` factor), so `GoalServiceTest.projectsCompletionDateFromPace` can assert an exact day
> count by hand rather than tolerating a rounding fudge factor. It measures over 60 days, not 30,
> to stay clear of the floor.

**The pace's elapsed time is floored at one whole month, not one day — and a young goal still
gets a pace rather than having it suppressed.** Originally the floor was 1 day, only to avoid
dividing by zero, so $797 logged today read as $797 × 30.44 ≈ "$24,000/month — projected
tomorrow" on the goal card and in the funding plan's "currently $X/month". "Apply plan" made
this the normal case rather than an edge case, since applying a plan logs a first contribution
today. With `Math.max(30.44, daysElapsed)`, everything logged in the first month reads as that
much per month, which is what the user actually did: put $X aside *this month*. It also lines up
with the funding plan exactly — apply a plan to a goal with nothing logged yet and its pace
equals the suggestion, and a deadline goal projects to one month before its target date (this month's share is already in),
i.e. "on track". The cost is understating a goal funded several times within its first month
(two $500 contributions a week apart read as $1,000/month, not ~$4,300); under-promising for a
few weeks is the right side to err on, and past day 30 the floor no longer applies and the
figure is the honest average it always was.

> Suppressing pace and projection until N days of history exist was the alternative, and was
> turned down: N is just as arbitrary as the floor, the UI would need a third "not enough history
> yet" state (and `monthlyPace` a nullable type on both DTOs) for exactly the moment after "Apply
> plan" when feedback is most wanted, and the existing contract — a projection exists whenever
> the goal has contributions, isn't achieved, and has a positive pace — would gain an exception.
> `GoalFundingSuggestion.monthlyPace` comes from the same private method, so both surfaces get
> the floor together; don't add a second pace calculation for one of them.

**No projected date at all beats a nonsensical one.** `projectedCompletionDate` stays `null` in
three cases: the goal has no contributions yet (no pace to measure), it's already `achieved`
(nothing left to project), or `monthlyPace` isn't positive (net withdrawals — the goal is moving
away from its target, and `today + a negative or unbounded number of days` isn't a real date).
Only a target date **and** a positive projection together produce the "on track" / "behind pace"
distinction; a goal with no target date just gets an informational projection with no verdict
attached, since there's nothing to be on track *against*.

**A goal's currency is its own field, not inherited from an account.** Budgets and recurring
detection are account-scoped and use `StatsService.resolveCurrency`; goals deliberately aren't —
a savings target is a personal number ("save $5,000") that doesn't need to match whatever account
the money ends up sitting in, and manual contributions have no account to inherit from in the
first place. `GoalController.create` validates it the same way `AccountController` validates
`accounts.currency` (`java.util.Currency.getInstance`, uppercased), but there's no shared helper —
small enough to duplicate rather than extract, same call the account currency validation made.

**Deleting a goal deletes its contributions in the controller, not the database.** `goal_id` on
`goal_contributions` has no `REFERENCES` clause, matching every other id column in this schema —
foreign keys aren't enforced here, a standing choice explained in `V2__accounts.sql` and
`V8__predictions_cache_per_account.sql`'s comments. `GoalController.delete` calls
`contributions.deleteByGoalId(id)` right after `goals.delete(id)` succeeds; skip that call and a
deleted goal's contributions become permanently orphaned rows with no UI path to reach them.

**Splitting a contribution across goals added no schema and no new concept -- it's N ordinary
`goal_contributions` inserts sharing a date and note, made atomic.**
`GoalService.addSplitContributions` is `@Transactional` and does nothing but loop calling
`GoalContributionRepository.add` once per entry; `GoalController.addSplitContribution` validates
every entry (goal exists, no duplicate `goal_id`, nonzero amount) *before* calling it, so a bad
entry never reaches the transactional method at all and nothing partial gets written. There is no
`split_group_id` or any other column tying the resulting rows together -- once written, a split
contribution's rows are indistinguishable from rows logged one at a time, findable only by
sharing a date and note. That's a deliberate scope cut: the ask was reducing the effort of
*logging* several goals from one event, not building grouped-undo bookkeeping on top of it: each
row already deletes independently through the existing single-contribution endpoint, and a
correction to one goal's share was never meant to need touching the others'.

> `@Transactional` has to live on a method Spring can proxy -- calling `contributions.add(...)` in
> a loop from inside `GoalController` itself would not get transactional semantics, since
> self-invocation bypasses the proxy. That's why the loop is a method on `GoalService` (already a
> `@Service`, and already home to the pace-projection math `progress()` does), not inlined in the
> controller the way most of this controller's other logic already is.

**Percentage-based splitting needs one shared currency across the selected goals; fixed-amount
splitting doesn't, and the backend enforces neither.** `POST /goals/contributions/split` only
ever receives concrete per-goal amounts — it has no "percent" or "total" concept, so there's
nothing for it to validate about currency at all. The constraint lives entirely in
`SplitContributionForm` on the frontend: percentages are only meaningful once turned into a
concrete amount of one specific currency, and "$500, 60% to a EUR goal" has no honest answer
without an exchange rate this app doesn't model anywhere else either. The UI locks percentage
mode's implied currency to whichever goal is checked first and flags any other checked goal whose
currency disagrees, disabling submission until it's resolved -- fixed-amount mode has no such
lock, since each entry is already an independent absolute amount with nothing to convert.

**The funding plan is computed on read in `GoalService.fundingPlan`, grouped by goal currency,
with surplus taken from `StatsService`.** Nothing is stored. Per currency: every open goal with a
`target_date` needs `remaining / max(1, daysUntil / 30.44)` a month — the floor of one month means
a deadline this month or already past asks for the whole remainder, rather than dividing by a
fraction and producing an absurd figure. Surplus comes from `computeMonthlyIncomeTotals` (new,
the `INCOME_FILTER` mirror of `computeMonthlyTotals`) minus `computeMonthlyTotals`, both with
the currency filter and no account filter, merged into one map by month; the newest
`SURPLUS_MONTHS` (3) *months present in that map* are averaged, so an un-imported month is
skipped instead of averaged in as zero. `leftover = surplus − totalRequired`; when it's positive
it's split evenly over the undated goals (`basis: "surplus"`, with a projected date at that
rate), otherwise those are `"unfunded"` with a null suggestion. Dated goals always get their full
requirement (`basis: "deadline"`) even when `covered` is false.

> Two anchors on purpose: deadlines use today's real date via the injected `Clock` (a target
> date is a calendar promise), while surplus uses the newest months *with data* (statements land
> after the fact — the same reason budgets anchor to the latest transaction). A currency with no
> transactions gets `monthlySurplus`, `covered` and `leftover` all null, not zero: "no data" and
> "you saved nothing" are different statements. `GoalProgress`'s camelCase JSON is kept for the
> two new DTOs since they sit beside it, unlike the snake_case net worth DTOs.

**"Apply plan" prefills `SplitContributionForm` by remounting it, not by syncing props into
state.** `GoalsPage` holds `prefill: { data, key }`; the form takes `key={prefill?.key ?? 0}` and
reads `prefill` only in its `useState` initialisers (open, fixed mode, per-goal amounts, the note
"Funding plan"). Bumping `key` on every click means applying the same plan twice still resets the
form, and a successful submit clears `prefill` so the form goes back to its closed default. Doing
this with a `useEffect` that copies props into state would trip `react/set-state-in-effect` and
fight the user's own edits. The scroll-into-view on mount depends on a `useState`-captured flag
for the same reason: `exhaustive-deps` *is* active (via the `react` plugin, though
`.oxlintrc.json` doesn't list it), and a disable directive for it didn't take. The form also
renders for a single goal when prefilled, since a one-goal plan is still worth applying.

**Adding goals to the backup bumped `BackupData.CURRENT_VERSION` from 1 to 2, which is a breaking
change on purpose.** `BackupController.restore` rejects anything whose `version` doesn't match
exactly — there's no upgrade path between backup versions, only "supported" or "400." A version-1
file predates the `goals`/`goalContributions` fields entirely, and there's no honest default to
backfill them with (unlike `V9__account_currency.sql`'s `DEFAULT 'USD'`, "no goals" isn't a
sensible guess about what a pre-goals export meant). This is the same reasoning
`V8__predictions_cache_per_account.sql` used to justify dropping data rather than migrating it —
just applied to the export format instead of a table.

**Adding tags bumped `BackupData.CURRENT_VERSION` again, 2 to 3, same reasoning as the goals
bump above.** `tags`/`transactionTags` are new fields a version-2 file has no values for, and
there's still no upgrade path between versions.

**`TransactionRepository.find`/`count` gained a `tag` parameter via overloads, not by changing the
existing signatures.** Both methods already had several call sites — `ExportController`,
`BackupService`, several tests — that don't need to know about tags at all. Changing the signature
in place would have forced every one of them to pass an extra `null`; the two-argument-list
overload lets the five-argument callers stay exactly as they were and only the transactions
endpoint and its CSV export (which does thread the filter through, so an export matches what's
filtered on screen) opt into the new parameter. The tag filter itself is an `EXISTS` subquery
against `transaction_tags`/`tags`, not a `JOIN` — a transaction can carry several tags, and joining
would multiply a matching row once per tag, corrupting both the list and `count`.

**Search followed the tag filter's overload pattern exactly, one layer deeper.** `find`/`count`
gained an eight/six-argument overload taking `search` after `tag`, with the seven/five-argument
versions delegating with `search = null` — same reasoning as the tag overload above, just one more
rung on the same ladder. `TransactionController.list` and `ExportController.transactions` are the
only two callers that moved to the new overload; everything else (`BackupService`, most tests)
still calls a shorter one and never finds out `search` exists.

**The search filter is a plain `LIKE`, not `FTS5`, and its wildcard characters are escaped by
hand.** `appendSearchFilter` builds `t.description LIKE :search ESCAPE '\\'` with `%`/`_` in the
term backslash-escaped before the surrounding `%...%` wildcards are added — SQLite's `LIKE` treats
both characters specially, so a search for a literal `%` (a discount code, "50% off") would
otherwise match every row instead of rows containing an actual percent sign. No `COLLATE NOCASE`
is needed the way `tags.name` needed it: SQLite's `LIKE` is already case-insensitive over ASCII by
default. `FTS5` (a virtual table, triggers to keep it in sync with `transactions`, a tokenizer)
would be the standard answer at web scale; a personal statement history is small enough that a
substring scan is fast without it, and there's no ranking need since every match is a single flat
list.

**Bulk actions are real `WHERE id IN (:ids)` statements, not a loop calling the single-transaction
methods once per id.** `TransactionRepository.updateCategoryBulk`/`deleteBulk` and
`TagRepository.addTagBulk` each do one SQL statement (a plain `UPDATE`/`DELETE`, or one
`batchUpdate` for the tag join rows) regardless of how many ids are selected — a thousand
selected transactions costs one round trip to SQLite, not a thousand. `TransactionController
.bulkCategory` still teaches merchant memory the same way a single-transaction category edit does,
but the source rows have to be fetched first (`repository.findByIds`) *before* the bulk `UPDATE`
runs — the description merchant memory keys on lives on the row being updated, so it has to be
read while it's still there. A `LinkedHashSet` of already-taught merchant keys means a shared
merchant among the selection is only remembered once, not once per row that happens to share it.

> `bulk-category`/`bulk-tags`/`bulk-delete` are literal path segments alongside `/transactions/{id}`,
> not nested under it — Spring's path matching prefers the more specific literal match over the
> `{id}` variable pattern, so both coexist safely without `bulk-category` ever being parsed as an id.

**Bulk delete is `POST /transactions/bulk-delete`, not `DELETE` with a body.** The set of ids to
remove has to travel as a request body, and while Spring and `fetch` both technically support a
body on `DELETE`, it's an unusual enough combination to be worth avoiding for no real benefit —
`POST` to an action-shaped URL sidesteps the question entirely, the same pragmatic choice
`POST /merchants` already makes for an upsert instead of forcing a `PUT`.

**`transactions` list responses gained tags via a wrapper DTO, not by adding a field to
`Transaction`.** `Transaction` round-trips through the backup file and the CSV export as-is; adding
a `tags` field there would mean every `restoreAll`/CSV path either has to know about tags or
silently ignore a field that doesn't apply to it. Instead `TransactionController.list` composes a
`TransactionWithTags(@JsonUnwrapped Transaction, List<String> tags)` per row — `@JsonUnwrapped`
flattens the wrapper in JSON, so the wire format is unaffected and the client's
`TransactionWithTags` type is just `Transaction` plus a `tags` array. `TagRepository.namesByTransactionId`
fetches every returned row's tags in one grouped query rather than one query per row, the same
batching `GoalContributionRepository.totalsByGoal` uses for goals.

**A tag name is `COLLATE NOCASE` at the column, not normalized in Java.** "Business Trip" and
"business trip" have to resolve to the same tag, and declaring the collation on `tags.name` gets
that for the UNIQUE constraint, `ON CONFLICT(name)`, and every `WHERE name = :name` lookup all at
once — no uppercasing convention to remember and apply consistently, unlike merchant keys
(`MerchantNormalizer`) or account names (`AccountRepository.nameExists`'s explicit `COLLATE
NOCASE`, since that check isn't declared on the column). The casing of whichever spelling was used
first is what sticks, since `ON CONFLICT ... DO NOTHING` leaves the existing row untouched.

**Untagging doesn't delete the tag; only `DELETE /api/tags?name=` does.** `TagRepository.removeTag`
removes one `transaction_tags` row and leaves `tags` alone, so a tag with zero current uses still
appears in the filter dropdown and autocomplete — the same "flagged but now unused" state
`recurring_overrides` accepts (see above) rather than silently vanishing and reappearing under a
fresh row if reused later. Actually deleting a tag everywhere is a distinct, explicit action from
Manage, mirroring "Forget all" for merchant memory, and takes the tag out of saved filters. Both
deletes take the name as a parameter, not in the path: one with a slash, `%` or `;` in it, or that's
just `.`, can't travel there (Tomcat and Spring's firewall refuse it), and could never be removed.

**A filter preset's name is `COLLATE NOCASE`, same convention as `tags.name`.** Both are natural
keys where a user retyping an existing name (different casing or not) should replace, not
duplicate — `filter_presets.upsert` is an `ON CONFLICT(name) DO UPDATE`, exactly the tag
create-if-missing pattern applied to a five-field row instead of a bare name.

**Applying a preset has to reach state `TransactionsTable` doesn't own.** Category, tag, and
search are local to the component; account and date range live in `App` and are shared with
every other tab. There was no way to "just setState" all five from inside `TransactionsTable`,
so `App` passes down `onAccountIdChange`/`onRangeChange` filled with the same `setAccountId`/
`setRange` it already uses for its own header controls — the preset's apply handler calls all
five setters (three local, two lifted) in one click handler, and the two lifted ones happen to
change state one level up instead of in place.

**Filter presets have no Manage-page section, unlike tags and recurring overrides.** Both of
those split "set in context" from "list and clear centrally" because deleting a tag *everywhere*
or clearing a stale override needs a view wider than any one transaction row. A preset has no
such need — apply and delete are already both one click away as chips on the Transactions page
itself, the only place a preset is ever used, so a second page listing the same chips would be
a redundant view onto the same seven-or-so rows a person is likely to ever save.

**Deleting an account clears its id from any preset that referenced it, rather than deleting the
preset.** `AccountController.delete` calls `filterPresetRepository.clearAccountReference(id)`
alongside the existing `accountBalanceRepository.deleteByAccountId(id)` — no foreign keys exist in
this schema, so both are explicit application-layer cleanup. Its challenges go too: left watching an
account with nothing in it, they counted as kept. And it's refused when it has transactions in
another currency than the default account, where they'd go: amounts carry no currency, so €400 would
become $400. A preset losing its account becomes an "all accounts" preset rather than vanishing
outright, since its category/tag/search fields are still meaningful with no account attached.

**Adding filter presets bumped `BackupData.CURRENT_VERSION` again, 4 to 5, same reasoning as
every prior bump.** A version-4 file has no `filterPresets` field and there's still no upgrade
path between backup versions — see the goals (1→2) and tags (2→3) bumps above.

**Categories are named as text everywhere, so category edits must cascade.**
`CategoryRepository.REFERENCES` lists every column that holds a name; `rename`, `deleteAndReassign`
and `inUse` all go by it, so anything new that stores one belongs there. Saved filters and a
transfer pair's previous categories were missing once: a renamed category's filter matched nothing.
A delete drops the budget and challenges rather than folding them into the fallback, which is the
built-in category of the same kind (Transfer, Income or Other) -- into "Other", a transfer
category's rows would have turned into spending. `CategoryController.watchCategory` puts all of it
in one History entry, so a new column needs a watch there too.

**A category group is a flat label on the category row, not a parent-category relationship.**
`categories.group_name` is a plain nullable `TEXT` column, not a self-referential `parent_id` —
the ask was "roll several categories up under one coarser bucket," which a shared string
satisfies exactly, and a real tree would add cascade-on-rename/delete questions and arbitrary
depth this app has no use for. Two categories sharing a group is the entire relationship; nothing
else references it, so unlike a budget or merchant-memory entry, deleting or renaming a category
needs no group-side cleanup at all — the group lives and dies with the row it's a column on.

**Category-group rollup is computed client-side, not as a second backend aggregate query.**
`StatsService.computeCategoryTotals` is unchanged; the frontend already has every category's
totals from `/api/summary` and every category's group from `/api/categories`, so `Dashboard.tsx`'s
`groupTotals` folds one into the other in memory. The one thing that *is* server-side is the
categories CSV export's `group` column (`ExportController.groupByCategory`, a
`Map<String,String>` built once per request) — a CSV has no client afterward to do the folding,
so the same category→group lookup has to be resolved before the file leaves the server. Both
sides apply the identical fallback (a category with no group rolls up under its own name) so a
spreadsheet pivot and the dashboard chart never disagree about what "grouped" means for a category
nobody has grouped.

**A category's group can be set on a built-in category — renaming one still can't be.** These are
different guarantees: a built-in's *name* is load-bearing (recurring detection, merchant memory,
and every hardcoded default assume `"Groceries"` keeps meaning `"Groceries"`), but its *group* is
just a label a user chose, no different in kind from a custom category's group. `CategoryController
.update` gates the name change on `!category.isBuiltin()` and does not gate the group change at
all.

**Setting a category's group uses `body.containsKey("group_name")`, not a null check, to decide
whether to touch it.** A `Map<String, Object>` body returns `null` from `.get()` both when a key
is absent and when it's present with a `null` value, so a plain `body.get("group_name") != null`
check would be unable to tell "this PATCH doesn't mention the group" (leave it alone) apart from
"this PATCH explicitly clears the group" (an omitted key can't express that). `containsKey` is
what lets a rename-only or flags-only `PATCH` leave an existing group untouched while a `PATCH`
that explicitly sends `"group_name": null` (or a blank string) clears it — the same
whole-field-not-a-merge contract an upsert gives everywhere else in this app, applied to one
field of a `PATCH` instead of a whole row.

**A category's `color` follows `group_name`'s exact pattern, one column over.** Nullable `TEXT`
added in `V19__category_colors.sql`, the same `containsKey("color")` PATCH semantics in
`CategoryController.update`, no gate on built-in categories, no version bump to `BackupData` (the
same additive-nullable-column reasoning `V15__budget_escalation.sql` used — an old export
deserializes with `color: null`, which is the correct value for a category that predates this).
The one addition group didn't need: `CategoryController.HEX_COLOR` (`^#[0-9a-fA-F]{6}$`) rejects
anything that isn't what an `<input type="color">` actually sends, so a malformed value fails
loudly at the boundary instead of reaching a chart as an invalid CSS color.

> `color` is read wherever a category name already is, not threaded through as a new prop into
> components that don't otherwise need it. `Dashboard` builds `colorByCategory` alongside the
> `groupByCategory` map it already had (one `fetchCategories()` effect, same shape, one more
> field read off each row) and passes it to `CategoryBarChart` for a per-bar `Cell` fill and to
> `BudgetsCard` for a swatch; `TransactionsTable` builds its own copy from the `fetchCategories()`
> call it was already making for the plain name list. No shared cache or context — three call
> sites, three cheap fetches, the same duplication `groupByCategory` already accepted rather than
> lifting category data into some app-wide store this app has never needed elsewhere.

**A budget's escalation schedule is computed on read, not applied by a background job that
mutates `monthly_limit` over time.** This app has no scheduler or cron equivalent — everything
derived here (recurring detection, anomalies, net worth history) is recomputed fresh from stored
facts on every request, and a budget's effective limit follows the same rule.
`BudgetService.effectiveLimit` takes the base `monthly_limit`, the elapsed whole periods between
`escalation_start_month` and the month being measured (`ChronoUnit.MONTHS.between(...) /
escalationFrequencyMonths`, floored), and applies either a flat multiple (`fixed`) or a compounding
power (`percent`) of that period count. Measuring a month before the start reports the untouched
base, identical to having no schedule — there is no "negative periods" case to reason about.
`BudgetProgress.monthlyLimit` carries the *effective* value (what `spent` is actually compared
against, so the dashboard needs no changes to already be correct); `baseLimit` carries the raw
stored one, which is what an editor has to read from, not `monthlyLimit` — prefilling an edit
field from the escalated number would silently lock in the current inflated value as a new flat
base and erase the schedule's growth curve retroactively.

> All four escalation columns added in `V15__budget_escalation.sql` are nullable and start `NULL`
> on every existing row, which reads as "no schedule" — exactly today's behavior, unchanged. This
> is the same additive-nullable-column shape `V9__account_currency.sql` used, not the "new table"
> shape that bumped `BackupData.CURRENT_VERSION` for goals/tags/net-worth/filter-presets: `Budget`
> was already part of the backup, an old export just deserializes with the new fields `null`, and
> that's a meaningful, correct value here (not a lossy guess), so no version bump was needed.

> The upsert replaces the whole row every save, escalation included — same convention as the base
> target itself — so a save that omits the escalation fields entirely clears any schedule that was
> there. That makes it the frontend's job to always resend the current schedule on a save that
> isn't touching it (`ManagePage`'s escalation draft falls back to the saved budget's own fields,
> including `escalationStartMonth`, whenever the editor hasn't been opened) — the fix for a real
> bug caught during manual verification: falling back to everything *except* the start month meant
> every edit to the plain limit silently reset the schedule's start to "now" and erased whatever
> periods had already elapsed. An unset start month is only ever correct for a schedule that never
> had one before, which is also the one case `BudgetController.set` defaults it to the current
> calendar month for — "starts now" is a real-time action, not tied to the newest imported month
> the rest of this app's date defaults chase.

**Rollover carry-in is a sum of independent per-month contributions, not a compounding "available
balance" tracked month to month.** `BudgetService.rolloverCarryIn` walks every month from
`rolloverStartMonth` up to (not including) the measured month and sums
`effectiveLimit(thatMonth) - actualSpend(thatMonth)` for each one. This looks like it should
diverge from the more intuitive "May's available budget is April's leftover plus May's own
target, and May's leftover is what carries to June" framing — it doesn't, because leftover is a
purely additive quantity and addition doesn't care about grouping: `(base_April - spent_April) +
(base_May - spent_May)` and `((base_April - spent_April) + base_May) - spent_May` are the same
number. The additive form was chosen because it needs no extra state threaded through the loop
(no running "available" variable to carry between iterations) and it makes overspend "eating
into" a future month fall out for free — a negative contribution added is just subtraction,
requiring no separate code path from the underspend case.

> It also means a limit can be zero or less. `percentUsed` is 100 then, not a negative or infinite
> share, and `status` compares the amounts themselves, to the cent: a month whose carried overspend
> ate the whole target read as "under".

**Rollover composes with escalation with no code aware of both at once.** Each historical month's
own contribution calls `effectiveLimit(budget, thatMonth)`, which already resolves that month's
own escalated base if a schedule is active — rollover never computes an escalation-free number
and never needs to. This is the same "derive it, don't special-case it" payoff `RecurringSeries`
detection got when income tracking needed zero changes to the detector itself.

> `BudgetService.progress` memoizes `computeCategoryTotals` per historical `YearMonth` in a map
> scoped to one `progress()` call (`spendByMonth`), not a field on the service. Several budgets
> can share overlapping rollover histories in one request — memoizing avoids re-querying the same
> month's spend once per budget, while keeping the cache request-scoped avoids the far worse bug
> of one request's history leaking into another's.

**Rollover has no value of its own, unlike escalation — which is what let the server manage its
start month entirely instead of asking the client to.** `BudgetController.set` takes a plain
`rollover: boolean`; when true, it checks the *existing* saved budget's `rollover_start_month`
and carries it forward if already set, defaulting to the current calendar month only when this is
a genuinely new enable. Escalation couldn't work this way — a change to its type, value, or
frequency is real configuration the client has to supply, so the client also has to resend the
existing start month on an unrelated save (the exact bug fixed during that feature's manual
verification). Rollover sidesteps the whole class of bug: there is no configuration for the
client to get out of sync with, so there was never a way for it to lose track of the start month
in the first place.

**A budget's `period` reuses the shared anchor month rather than giving weekly/quarterly budgets
their own "which week" or "which quarter" control.** The page only ever had one "which month" input;
adding a second, period-specific navigator for a handful of non-monthly budgets would be a new piece
of UI (and a new query parameter) for a feature that doesn't need one. Instead
`BudgetService.periodRange` derives a weekly or quarterly budget's actual measured range from the
*same* anchor month every monthly budget already resolves — the ISO week containing that month's
last day (or the last day on record, in the month the record ends in: with nothing after the 10th,
the week of the 31st called every weekly budget untouched), or the calendar quarter containing the
month itself — so every budget on the page still moves together when the one shared control changes,
and `resolveMonth` needed no changes at all. `BudgetProgress.periodStart`/`periodEnd` carry the
resolved range back to the frontend precisely so it doesn't have to duplicate that date math
client-side to label a weekly or quarterly row.

> `spendByRange` (a `Map<DateRange, Map<String, Double>>`, scoped to one `progress()` call) sits
> alongside the existing `spendByMonth` rollover-history memo rather than replacing it — they
> answer different questions. `spendByRange` memoizes *the* current measured range per budget
> (almost always the same one `DateRange`, shared by every monthly budget on the page); `spendByMonth`
> memoizes rollover's walk back through *prior* months one at a time, keyed by `YearMonth` since
> that loop already thinks in whole months. Folding them into one map would mean rollover's
> per-month keys and the current-period's arbitrary-`DateRange` keys living in the same map for no
> shared benefit.

**Escalation and rollover are gated on `Budget.MONTHLY`, not left to silently no-op for another
period.** Both are defined in whole months (`escalation_frequency_months`, a rollover start month
walked forward one month at a time) and have no honest translation to "every 4 weeks" or "every
quarter" that this app has any reason to build. `BudgetController.set` rejects the *combination*
outright (400) rather than accepting a weekly budget's escalation fields and quietly ignoring
them — the same "say so, don't guess" instinct behind every other refusal in this app (mixed
currencies, a half-open date range). `BudgetService.progress` still defends the invariant a second
time regardless (`monthly ? effectiveLimit(...) : budget.monthlyLimit()`), since `budgets.upsert`
is also called directly by tests and `BackupService.restoreAll`, neither of which goes through the
controller's validation.

**A week's or a quarter's own target is excluded from `BudgetSummary.totalLimit`/`totalSpent`,
the same reasoning a mixed-currency "all accounts" total is refused rather than summed.** Adding a
$50/week allowance into "this month's" combined total would either overstate it (counted as if
due every month) or understate it (counted only once for what's actually four or five weeks) —
there's no honest single number a monthly-shaped total could add it in as. Every budget still gets
its own `BudgetProgress` row and its own progress bar; the `if (monthly)` guard around the two
running totals in `BudgetService.progress` is the only place a non-monthly budget is treated any
differently from a monthly one for arithmetic purposes.

**`/budgets` answers with the saved targets even when it can't measure them.** Accounts in different
currencies have no one spend to set a target against, so `budgets` is empty then; `saved` lists the
targets regardless, or the Manage page said "No budget" beside a category that has one.

**`BudgetRepository.upsert` kept its original seven-argument signature as an overload rather than
adding `period` as an eighth positional argument everywhere.** `BudgetControllerTest` and
`BackupServiceTest` both call the pre-existing seven-argument form directly (not through the
controller), and every one of those call sites means "an ordinary monthly budget" — changing the
signature in place would have forced null-checking or an extra argument onto call sites that have
no opinion about period at all. The seven-argument overload delegates to the eight-argument one
with `Budget.MONTHLY`, the same "add an overload, don't touch existing callers" precedent the tag
and search filters set on `TransactionRepository.find`/`count`.

**`predictions_cache` is keyed by account id, same 0-sentinel trick as the merchant bands.**
It used to be one global row (`id = 1`) with no account attached — generate a forecast while
looking at one account, switch to another, and the dashboard kept showing the first account's
numbers with nothing to say they didn't belong. `PredictionsCacheRepository.key()` maps a null
`accountId` to `0` before it ever reaches SQL, for the same reason as `MerchantCategory.UNBOUNDED`:
`account_id` is `NOT NULL PRIMARY KEY`, so a real `NULL` couldn't be inserted at all, and even if
it could, SQLite treats every `NULL` as distinct in a key column — two "all accounts" upserts
would insert two rows instead of the second replacing the first. Real accounts start at 1
(`AUTOINCREMENT`), so `0` can never collide with one.

> `V8__predictions_cache_per_account.sql` drops the old single row rather than migrating it.
> There is no account recorded on it, so there is no honest guess at which account it belonged
> to — carrying it forward under an assumed scope would just be a different flavour of the same
> mismatch the migration exists to fix. Unlike the merchant-memory and transaction migrations,
> this one is fine to lose: regenerating a forecast is one click.

**`StatsService.resolveCurrency` is the single source of truth for whether "all accounts" means
anything.** It returns a specific account's own currency when `accountId` is given, the shared
currency when every account agrees, or `null` when they don't — `null` is the signal every caller
branches on. `InsightsController.summary` uses it to decide between the normal combined
`SummaryResponse` and a `perCurrency` breakdown (a second pass over `computeCategoryTotals` /
`computeMonthlyTotals`, now with an optional `currency` filter joined against `accounts.currency`
in `SPEND_FILTER`); `BudgetService.progress` and `InsightsController.recurring` use the same null
check to return an empty, `mixedCurrencies: true` result rather than a total that mixes units;
`InsightsController.refreshPredictions` and the `categories.csv`/`monthly.csv` exports use it to
refuse outright (400) rather than generate or export something wrong. Anything new that sums
across accounts needs to run this same check first — nothing enforces it structurally.

**`accounts.currency` has no sentinel; it's a plain column, unlike the two above.** There's no
NULL-collision problem here because there's no cache row keyed by it — currency is just an
attribute of a row that already has a real primary key. `V9__account_currency.sql` adds it with
`DEFAULT 'USD'`, so every account and every transaction imported before this migration keeps
meaning exactly what it meant. Changing an account's currency later (`AccountController.update`)
only relabels its numbers going forward; nothing recomputes past amounts, since there's no
exchange rate to recompute them with. Validation accepts any code `java.util.Currency` recognizes,
not just `Account.CURRENCIES` — that list is the dropdown's curated shortlist, not the whole rule.

**A split doesn't touch the stored `amount` — it adds a separate `split_share`.** `amount` is
always what the bank actually charged; splitting a transaction never rewrites it, the same way
categorizing one never rewrites its description. `split_share`/`split_note` are two new nullable
columns on `transactions` (`V17__transaction_splits.sql`), always set and cleared together since
a note with no share is meaningless. `TransactionController.update` treats `split_share` as the
field that actually sets or clears the pair — sending it `null` clears the note along with it —
while `split_note` alone can only edit the note on a split that already exists, mirroring how
`CategoryController.update` uses `body.containsKey("group_name")` to decide whether a `PATCH`
touches a field at all versus explicitly clearing it.

**"Spend" is computed from one `EFFECTIVE_AMOUNT` SQL fragment, not `t.amount`, everywhere
`StatsService` totals a category or a month.** `COALESCE(t.split_share, t.amount)` replaces
`t.amount` in `computeCategoryTotals`, `computeMonthlyTotals`, and `computeMonthlyCategorySeries`
— the three queries every "spend" number in this app is built from (the dashboard's charts,
budgets via `computeCategoryTotals`, period comparison, the categories/monthly CSV exports, and
the per-category series predictions read). Centralizing it there, rather than patching each call
site, is only possible because this app already routes every aggregate through `StatsService` —
the same chokepoint `resolveCurrency` already exploits for the mixed-currency check. Anomaly
detection and recurring detection deliberately do *not* get this treatment: both read `Transaction
.amount()` directly rather than through `StatsService`, and both are about recognizing what a
charge *is* (a subscription's cadence, an outlier against a category's typical amount), not what
share of it belongs to the signed-in person — using the split share there would flag a normal
$90 dinner as a shrunken $30 "typical" amount for reasons that have nothing to do with spending
behavior.

**The transactions CSV carries both the actual charge and your share, never just one.**
`amount`/`signed_amount` stay the literal charge, unaffected by a split — an export is supposed to
match what the bank statement said. `your_share`/`signed_your_share` sit alongside, falling back
to the full amount when there's no split, the same fallback `EFFECTIVE_AMOUNT` uses — so a
spreadsheet `SUM` over `signed_your_share` reproduces exactly what the dashboard already shows as
total spend, without the sheet author needing to know which rows happen to be split.

**Exports are links, not fetches.** `/api/export/*.csv` are plain GETs returning an attachment,
so the frontend renders an `<a download>` and the browser does the rest. Fetching them into a blob
would discard the `Content-Disposition` filename and force the client to invent one. They are also
unpaged on purpose — the transactions endpoint's 200-row default would truncate a file silently,
and `ExportControllerTest` seeds 250 rows specifically to catch that regression.

**The database path is an environment variable.** `${user.dir}/data.sqlite` is right for a local
run and useless in a container, where the file has to sit on a mounted volume to survive
`docker rm`. Hence `SPENDING_ANALYZER_DB`, defaulting to the old behaviour.

**Tailwind's `dark:` variant is redefined to key off a `.dark` class, not `prefers-color-scheme`
directly.** `@custom-variant dark (&:where(.dark, .dark *));` in `index.css` is the standard
Tailwind v4 recipe for this — every `dark:` utility already written across the app keeps working
unchanged, since it's the same class name, just resolved a different way. Without this, a manual
override would have nothing to override: the media-query form of `dark:` only ever reads the OS
setting, with no class for `src/theme.ts` to toggle.

> The theme picker writes "system" nowhere. `getStoredTheme` treats a missing `localStorage` key
> as `"system"`, and `applyTheme("system")` removes the key rather than writing the word — so
> the *absence* of a preference is what "follow the OS" means. A stored literal `"system"` would
> have worked too, but would need `theme.ts` to re-check `matchMedia` on every future load even
> when the OS setting hadn't actually changed since the last one; treating "no preference saved"
> as the system state needs no such recheck, since it was never a fixed choice to begin with.

> An inline `<script>` in `index.html`, not an import, applies the saved theme before first
> paint. It has to run synchronously ahead of every bundled script (including React itself) to
> avoid a flash of the wrong theme while the page loads — which is exactly what rules out calling
> the real `applyTheme` from `theme.ts` here. The two are kept in sync by hand; there's no shared
> module both could import from, since the whole point of this script is running before any
> module resolution has happened at all.

> While `theme` is `"system"`, `ThemeToggle` subscribes to
> `matchMedia("(prefers-color-scheme: dark)")`'s `change` event so a live OS-level flip (e.g. the
> OS's own light/dark schedule) is reflected without a reload — same as the page always behaved
> before a manual override existed. The listener is added and removed inside one `useEffect` keyed
> on `theme`, so switching away from "system" tears it down immediately rather than leaving a
> stale subscription that would fight with an explicit Light/Dark choice on the next OS change.

**`BudgetVsIncomeCard` added no backend endpoint, deliberately.** `/api/budgets` and
`/api/recurring-income` already return every number the card needs; a third aggregate would just
be those same two queries wrapped in a new response shape. This mirrors how the dashboard's
category-group rollup reuses `/summary` and `/categories` client-side instead of a dedicated
backend query — the same call already exists elsewhere, so there was nothing new to compute.

> The two calls have to be pinned to the same month by hand. `BudgetService.resolveMonth`
> defaults to the newest month with *spend* data; `InsightsController.resolveIncomeMonth` defaults
> to the newest month with *income* data via `StatsService.latestIncomeDate`. These are genuinely
> different queries and can resolve to different months — a paycheck imported today and a credit
> card statement from three weeks ago is an entirely normal state for this app, which is built
> around statements arriving well after the fact. `BudgetVsIncomeCard` fetches `/api/budgets`
> first, then passes its *returned* `month` into `fetchRecurringIncome`'s explicit `month`
> parameter (already there, added for `/recurring-income`'s own `actualThisMonth`), rather than
> letting each endpoint pick its own default and silently comparing two different months' numbers
> against each other.

> The card renders nothing once `budgets.totalLimit <= 0`, which also covers "every budget is
> weekly or quarterly" now that a budget's period can be non-monthly — those are excluded from
> `totalLimit` for the same reason a mixed-currency total is refused (see the budget-period notes
> above), so a page with only non-monthly budgets set has nothing honest to compare against income
> and correctly shows nothing here, the same as a page with no budgets at all.

**A receipt is a BLOB in `transaction_receipts`, not a file on disk.** The alternative — a
receipts directory alongside `data.sqlite` — would need its own volume mount in `compose.yaml`
and the Dockerfile, and its own answer to "does this survive `docker compose down`" that the
existing named volume already answers for the database. Storing the bytes in the same SQLite file
means there is nothing new to mount, nothing new to lose track of, and the existing backup
mechanism already covers it for free.

> `transaction_receipts` is a separate table, not a `BLOB` column on `transactions`, so that
> `TransactionRepository.find`/the list query never has to pull receipt bytes along with every row
> just to answer "does this one have a receipt." `TransactionController.attachTags` (unchanged in
> name, extended in what it does) now also looks up
> `TransactionReceiptRepository.transactionIdsWithReceipts(ids)` alongside the tag lookup it
> already did, in the same one-query-per-page shape `TagRepository.namesByTransactionId` already
> established, rather than a query per row to check for a receipt.

> `transaction_id` is the table's own primary key, not an `id` column with a unique index on
> `transaction_id` — a transaction can have at most one receipt, so there is no reason for the
> table to have an identity independent of the transaction it belongs to. `upsert` is an ordinary
> `ON CONFLICT(transaction_id) DO UPDATE`, the same shape `RecurringOverrideRepository.upsert`
> already uses for its own one-row-per-key table.

> No foreign key ties `transaction_receipts.transaction_id` back to `transactions.id`, consistent
> with every other table in this schema — but unlike an orphaned `transaction_tags` row (a few
> bytes, never cleaned up on delete, an accepted gap), an orphaned receipt is real disk space that
> could be several megabytes. `TransactionController.delete`/`bulkDelete`/`reset` all explicitly
> clean up the matching receipt rows, the same explicit-cleanup discipline `GoalController.delete`
> already applies to `goal_contributions`.

> Content type is validated against an explicit allow-list (JPEG, PNG, WEBP, HEIC, PDF) taken
> from the multipart request's own `Content-Type`, not sniffed from the file's bytes — trusting
> the browser here is the same level of trust `UploadController` already extends to a `.csv`
> filename extension, and this app has no reason to be stricter for a receipt than it is for a
> bank statement.

> Receipts are the one exception to "left out of the backup like `predictions_cache`." A forecast
> is a regenerable cache; a photo of a receipt is not — there is no way to reconstruct it, so
> leaving it out of "everything as one JSON file" would be a real, surprising gap rather than a
> neutral omission. `TransactionReceipt.data` is a plain `byte[]`, and Jackson already serializes
> that as a base64 string with no extra code on either side of the round trip, which is what made
> including it cheap enough to be worth doing. This bumped `BackupData.CURRENT_VERSION` from 5 to
> 6, same reasoning as every prior bump: a version-5 file has no `transactionReceipts` field and
> there is still no upgrade path between backup versions.

**The net worth forecast fits its line on epoch-day x-values, not point index, unlike
`StatsService.linearRegressionNext`.** Spend's monthly category series is already evenly spaced
(one bucket per calendar month), so treating point order as the x-axis is exact. Net worth history
has no such guarantee — a balance is logged "whenever you check it," so two points could be three
days apart or three months apart, and index-based regression would silently treat both gaps as
"one step," badly distorting the slope. `NetWorthService.forecast` instead uses
`LocalDate.parse(point.date()).toEpochDay()` as x, so the fitted line reflects actual elapsed time
regardless of how irregularly balances happen to have been logged.

> This is also why `NetWorthService.forecast` is a separate implementation from
> `StatsService.linearRegressionNext` rather than a shared call — they solve genuinely different
> problems (irregularly-spaced calendar dates vs. an evenly-spaced index series), and forcing one
> through the other's assumption would have produced subtly wrong numbers for whichever case it
> wasn't designed for.

> `NetWorthService` gained a `Clock` field via the same package-private-constructor-plus-
> `Clock.systemDefaultZone()`-default pattern `GoalService`, `LoginAttemptLimiter`, and
> `RecurringDetectionService` already use, and for the same reason: "1/3/6 months from today"
> needs a fixed "today" for `NetWorthServiceTest` to assert against, not a moving target. Its
> public constructor needed an explicit `@Autowired` once the second constructor existed — the
> same trap `GoalService`'s own comment already documents, and the same fix.

> The projection is deliberately never clamped at zero, unlike `linearRegressionNext`'s
> `Math.max(0, ...)`. A spend total can't be negative, so clamping there just guards against
> regression noise producing a nonsensical negative forecast; a net worth total legitimately can
> be negative (more debt than assets), and a trend heading further into debt is exactly the kind
> of answer this feature exists to surface, not hide.

> `classifyTrend` divides by `Math.max(Math.abs(current), 1.0)`, not `Math.abs(current)` alone, to
> avoid dividing by (near) zero without a separate branch for that case — a current total under a
> dollar is already degenerate enough that a $1 reference doesn't change the answer for any
> realistic net worth figure.

> Unlike the spend forecast, this line isn't bounded against spikes: a logged balance doesn't
> spike the way one month of spending does, so the raw regression is the honest projection.

**`net_worth_target` is a singleton table (`CHECK (id = 1)`), not a row per something else --
there's only ever one target, so the schema says so directly rather than the application layer
promising to keep it that way.** `NetWorthTargetRepository.upsert` is an ordinary `INSERT ...
ON CONFLICT(id) DO UPDATE`, the same shape every other single-key upsert in this app already
uses, just with a literal `1` in place of a natural key -- there's no natural key here since the
whole point is that nothing distinguishes one target from another. `find()` returns at most one
row by construction, not because of an `ORDER BY ... LIMIT 1` a future change could quietly break.

> Unlike a savings goal (`goals` + `goal_contributions`, funded by logged amounts), a net worth
> target has no ledger of its own to maintain -- net worth is already fully derived from
> `account_balances`, so the target is just a number (and optionally a date) sitting next to the
> computation, not a second thing to keep in sync with it.

**`NetWorthService.fit` is shared between `forecast` and `targetProgress` specifically so both
read off the exact same trend line.** Before this was factored out, computing the fit twice (once
per caller) would have been correct but wasteful, and more importantly would have created a seam
where the two could theoretically disagree if one calculation ever drifted from the other during a
future edit. Returning `Optional<LinearFit>` (empty below `MIN_POINTS_FOR_TREND`) lets both callers
handle "no trend yet" the same way without either needing its own re-derivation of that threshold.

> `targetProgress` solves the fitted line for the epoch day where it crosses `targetAmount`
> (`(targetAmount - intercept) / slope`) rather than searching or iterating — the same closed-form
> shortcut a linear fit affords that a moving average or any non-linear model wouldn't.
> `LocalDate.ofEpochDay(Math.round(targetDay))` turns that back into a calendar date; the rounding
> means the projected date can land up to half a day off a mathematically exact crossing, which is
> immaterial at the resolution ("around this date") the feature is honest about giving anyway.

> Achieved and projectable are computed independently, not as an if/else off one boolean. `achieved
> = currentTotal >= target`; `projectedDate` is only attempted `!achieved && slope > 0`. The line
> can already be past the target while the balance isn't (a car bought last week), which put the
> date in the past; then it goes from today's balance at the line's rate. A flat or declining trend
> while still short of the target correctly reports `achieved=false` and `projectedDate=null`
> together -- "not there, and not heading there either" -- rather than forcing the two fields into
> an artificial either/or that would have no honest value for that case.

**The net worth target is included in the backup (bumping `BackupData.CURRENT_VERSION` 6 → 7),
unlike `predictions_cache`.** A target is something the user typed in on purpose, not a cache of
anything -- there's no source it could be regenerated from, so leaving it out of "everything as
one JSON file" would silently lose a real decision on restore. `NetWorthTargetRepository
.restoreAll` takes a single nullable `NetWorthTarget` rather than a `List`, honestly matching the
table's own singleton shape instead of wrapping one optional object in a list of zero or one
elements the way every other `restoreAll` in this app takes a `List` for a genuinely multi-row
table.

**`FileParsingService.ColumnDetectionException` extends the existing `ParseException` rather than
being a new, separate failure type `UploadController` has to know about alongside it.** Every
`ParseException` the service has ever thrown was already a column-detection failure in practice --
there was no second failure mode to preserve -- so the existing test asserting `isInstanceOf
(ParseException.class)` with the same message text keeps passing unchanged; the subclass only adds
a `result` field callers who specifically want the structured data can reach for.
`UploadController.upload` catches `ColumnDetectionException` before the plainer `ParseException`
catch (more specific first), the ordinary Java rule for a catch hierarchy, so today the specific
branch always fires but a hypothetical future `ParseException` that *isn't* a detection failure
would still fall through to the generic 400 correctly.

> The 422 status is deliberately not reused from anywhere else in this app -- every other error
> response here is a 400, 404, 409, or 502, and none of them mean "the request was fine but I need
> more information to act on it." A fresh, unambiguous status lets the frontend branch on `status
> === 422` specifically rather than trying to distinguish "needs a column mapping" from "this
> request was malformed" by inspecting the error body's shape.

**A column mapping is deliberately a per-request override, not a remembered rule tied to "this
bank's statement format."** Matching "the same format" reliably on a later import (same header
set? same filename pattern? something else?) is a real design question with no obvious honest
answer, and the ask was solving a single ambiguous file, not building a format-recognition
subsystem. `ColumnMapping` fields are passed straight through on one `/api/upload` call and never
persisted anywhere -- the next upload of a similarly-shaped file asks again, the same one-off
clarification, which is a smaller cost than a wrong remembered mapping silently misreading a
differently-shaped statement from the same bank.

> A mapping field left null falls back to auto-detection for that one column specifically
> (`mapping.dateColumn() != null ? mapping.dateColumn() : findColumn(...)`), not for the mapping as
> a whole -- so confirming a mapping form that only needed to correct the date column doesn't
> require re-specifying `Description`/`Amount` too. The frontend's `ColumnMappingForm` relies on
> this: it only sends the fields the user actually touched (or that came back non-null from the
> first attempt), not a full six-field mapping every time.

**Merchant totals are grouped in Java, not SQL.** `StatsService.computeMerchantTotals` selects
raw spend rows (`SPEND_FILTER`, `EFFECTIVE_AMOUNT`, so split shares and the income/transfer
exclusions match every other total) and groups by `MerchantNormalizer.normalize(description)` —
SQLite can't run that, and `GROUP BY description` would split a chain into one row per branch.
`topCategory` is the category with the most *amount*, not the most rows; ties break by name, and
the list sorts by total then merchant so it's stable. `/top-merchants` returns the full
`merchantCount` alongside the capped list; the Dashboard card always fetches 25 so "show more" is
a client-side toggle, not a second request.

**`YearReviewService` only cuts existing totals by calendar year — it defines nothing new.** Income
is `computeMonthlyIncomeTotals`, spend is `computeMonthlyTotals`, categories are
`computeCategoryTotals`, the year-over-year list is `computeComparison` with an explicit previous
range — so a year's figures always agree with the dashboard filtered to that year. `months` is
always twelve entries (zero-filled) for a stable chart, while `monthsWithData` counts only months
with income or spend so the UI can say "covers 9 months". The default year is the newest in
`availableYears` (any transaction type, account-filtered), not the calendar year, for the same
after-the-fact reason budgets anchor to data. `previousYear` is only set when year − 1 appears in
`availableYears`; `previousYearMonthsWithData` lets the UI warn that a 3-month year against a
9-month one is mostly a coverage difference. Mixed currencies on "all accounts" return
`applicable: false` (with `availableYears` still filled, so the selector works) — never a sum.

> Merchant click-through is App state, not routing: `openMerchant` sets `transactionSearch` and
> switches to the Transactions tab, and `TransactionsTable` reads `initialSearch` only in its
> `useState` initialisers — the tab switch remounts it, so no effect syncs props to state. Every
> nav button clears `transactionSearch`, so opening Transactions directly starts unfiltered. The
> search is the normalized merchant name as plain text, so a description whose normalization
> dropped a *middle* digit run (`LONG_DIGIT_RUN`) won't match it — accepted rather than adding a
> merchant-key filter to the paged SQL transactions query.

> The Year chart's two series use `--series-1`/`--series-2` CSS variables from `index.css`, with
> separate `.dark` values (`#3987e5`/`#d95926` vs `#2a78d6`/`#eb6834`), both checked with the
> dataviz palette validator against their own surface. Recharts accepts `fill="var(--…)"`. In a
> hidden browser pane, Recharts' entry animation stalls (no animation frames), so bars read as
> zero-height in a screenshot — inspect the `<path>` heights instead before assuming a bug.

**Statement upload strips a UTF-8 byte-order mark from CSV header names, so this app's own
transactions export re-imports.** Every `CsvExportService` file starts with a BOM for Excel, and
Commons CSV leaves it glued to the first header -- U+FEFF then `date` -- which `String.trim()`
doesn't remove, so the anchored `^(date|…)$` match missed and a re-upload landed on the 422
mapping form. `parseCsv` now keys each row by the header with the BOM removed, which covers the
headers echoed on a 422 too, and `ColumnMapping`'s compact constructor strips mapped names the
same way, so a BOM can't reach a name the user sees or maps. Without this an explicit mapping was
worse than a 422: `"date"` never matched the BOM-prefixed row key, every row read a blank date
and was skipped, and the upload failed as "no valid transactions." `BYTE_ORDER_MARK` is built
from its code point for the reason given in the merchant import note. Excel files aren't
touched; a BOM is a text-encoding artifact and never appears in an `.xlsx` cell.

> The same export has an unsigned `amount` (direction lives in `type`) beside `signed_amount`.
> Auto-detection used to pick `amount`, and since a non-negative amount reads as a credit, a round
> trip turned every debit into a credit. `findAmountColumn` now prefers a `signed amount` /
> `signed_amount` header whenever a file has one, before the usual `amount` patterns; files
> without one behave as before. Choosing `amount` by hand on the mapping form still mis-signs an
> export, since that's what the user asked for. A round trip keeps date, description, amount,
> direction and category (which comes back with `category_source = 'import'`, like any category
> read from a file). It drops splits, the account column (rows go to whichever account the upload
> targets) and the original category source. Re-uploading an export into the account it came
> from imports nothing new, because duplicate detection skips every row.

**A statement's dates and amounts are read with the whole file in view, because one row can't say
what it means.** `StatementDates.forFile`: `03/04/2026` is 3 April if any date in the file has a
first number over 12, March 4 if any has a second one; a file that shows neither (or both) goes by
the account's currency -- month first for USD, CAD and PHP, day first for the rest, and for dots
always. A date that doesn't exist is unreadable, never stored. `StatementAmounts.forFile`: when a
file marks its credits ("500.00 CR") and nothing else, the bare amounts are money out. An amount it
can't make sense of is null, not a guess. `StatementText` decodes UTF-16 (with its mark), else
strict UTF-8, else Windows-1252, for CSV and OFX alike. Excel cells are read as numbers, not as
displayed ("12.50" in a "0" format was 13), and formulas are worked out. Rows left out are counted
(`UploadResponse.unreadable`). An archived account is refused, as everything else hides it. Still
not read: title lines above the header, `;` as the separator (both end in the column form), and an
amount beside a separate DR/CR column.

> **V35 puts right what the old reader stored**, on the first start after upgrading: it took every
> numeric date month first, so 25/12/2026 became 2026-25-12 -- a month SQLite and `LocalDate` don't
> know, which broke whole pages -- and 03/12/2026 beside it quietly became 12 March. A date that
> can't exist is always turned; the rest of its import only when all of it makes sense turned. It
> reads History too, for rows deleted since and dates corrected by hand (never touched), and turns
> History's own copies and the dates of linked repayments, or an old Undo would bring the wrong ones
> back. `BackupService.restore` runs the same script, for backups older than it. An import whose
> dates are all 12 or lower can't be told from a month-first one and stays as it is.
> `MisreadDatesRepairTest` and `DayFirstDatesMigrationTest` cover it.

**An import is saved whole or not at all, in one transaction.** `insertBatch` and `categorizeAll`
used to commit row by row: 5,000 rows took 9 seconds to save and 8 more to categorize (now 0.06 and
0.3), and a failure half-way left half a statement behind with nothing to undo it by.

---

## Testing

- **Pure logic** → plain unit tests, no Spring. Fast, and most of the suite.
- **Database behaviour** → `@SpringBootTest` + `@ActiveProfiles("test")` + `@Transactional`, so
  inserts roll back and the shared test database is left as found.
- The **smoke test boots the app with no configuration at all**, matching CI. This is what catches broken
  wiring and failed migrations. It has earned its place twice — see below.

> ⚠️ Test config must be `application-test.properties` (**profile-specific**). A plain
> `application.properties` under `src/test/resources` sits earlier on the classpath and
> *replaces* the main file wholesale, silently dropping datasource and migration settings.
> This one is genuinely hard to spot: the symptom is "no such table".

### Why compile-only CI is not enough

Both of these compiled cleanly and failed only at runtime:

- **Spring Boot 4 moved to Jackson 3** (`tools.jackson`), so the auto-configured Jackson 2
  `ObjectMapper` bean vanished and the services injecting it could not start. Jackson 3 still
  depends on the Jackson 2 *annotations* artifact, so `@JsonProperty` kept working and the wire
  format was unchanged — worth knowing before touching serialization.
- **Spring Boot 4 split auto-configuration into per-technology modules.** `flyway-core` alone is
  no longer auto-configured: no logs, no error, migrations silently skipped. Fixed by adding
  `org.springframework.boot:spring-boot-flyway`.

---

## Deployment

**`deploy/server` runs the published image behind Caddy on one Linux VM — Oracle Always Free
(the free host) or the AWS Free plan.** Render's free tier has no persistent disk (SQLite would be wiped
on every restart) and Fly.io has no free tier for new orgs; Google's e2-micro is free but billable
with no hard cap (budgets only alert, and spend caps don't cover Compute Engine). An un-upgraded
Oracle Free Tier account *can't* be charged, which is why it was chosen. Its real risk is idle
reclamation (CPU, network and — on A1 — memory all under 20% for 7 days), so the deploy is paired
with nightly backups to the owner's PC; recovery is "new VM, restore newest backup".

> **AWS is the same files with different first steps.** The AWS Free plan (accounts since mid-2025)
> is credits, not the old 12-month free micro instance: up to $200, and the account *closes* at 6
> months or when credits run out — it can't bill, but the VM and its EBS disk go with it, so the
> guide treats the backup as the migration path (to Oracle) and says to watch Billing → Credits.
> The recommended instance is **t4g.micro** (Arm, on the Free-plan list, ~$11/month all-in with
> its IPv4 address and 20 GB gp3, so ~6 months fits the first $100); t4g.small also qualifies but
> burns credits about twice as fast. App Runner / Beanstalk have no persistent disk and Fargate +
> EFS puts SQLite on NFS, so neither fits. An Elastic IP keeps `SITE_ADDRESS` and the backup task
> valid across stop/start.

> **`setup.sh` only touches the firewall when an INPUT `REJECT` rule exists (Oracle), and does it
> before Docker is installed.** Saving rules with `netfilter-persistent` after Docker has started
> would freeze Docker's own chains into `rules.v4` and restore stale copies at boot; AWS's Ubuntu
> has no REJECT rule, so it gets no iptables changes and no `iptables-persistent` at all. Memory
> under 2000 MB with no swap gets a 2 GB `/swapfile` (with an idempotent fstab line): the JVM plus
> Caddy fit in a t4g.micro's 1 GB but with little headroom. Tested in privileged Ubuntu 24.04
> containers for both shapes, twice each (`sudo VAR=value cmd` works for the cloud images' `ubuntu`
> user, whose `ALL` rule implies SETENV).

> **The image is multi-arch because Oracle's free VMs are Arm.** CI builds natively on
> `ubuntu-latest` (job `image`, name "Docker image") and `ubuntu-24.04-arm` (job `image-arm64`,
> free for public repos), both running `.github/actions/image-smoke-test`, each pushing
> `:<sha>-amd64` / `:<sha>-arm64` on main; `publish` then `docker buildx imagetools create`s
> `:latest` and `:<sha>` from the pair. Native rather than QEMU cross-builds: the Maven + npm
> build under emulation would be very slow, and native runs let each architecture be smoke-tested
> for real. The amd64 job keeps the exact name "Docker image" because branch protection requires
> that check; the arm64 job isn't required (changing protection is the owner's call) but
> `publish` `needs` it, so nothing reaches `latest` without both passing. The per-arch tags stay
> in GHCR as harmless leftovers. `publish` only runs on pushes to main, so a PR can't exercise
> it — check the first main run after changing it.

> **`FORWARD_HEADERS_STRATEGY` is opt-in (`none` by default) and `deploy/server` sets `native`.**
> Behind Caddy, `getRemoteAddr()` is Caddy's container IP, so `LoginAttemptLimiter` would lock
> *everyone* out after five wrong guesses from anyone. `native` makes Tomcat's RemoteIpValve take
> the client address (and https, so cookies get `Secure` and Spring adds HSTS) from
> `X-Forwarded-*` — but only from private-range callers, its default trusted list. That is
> exactly why it can't be the image default: `docker run -p 4000:4000` exposed directly makes
> outside callers arrive from Docker's bridge gateway, a private address, letting them forge
> `X-Forwarded-For` to dodge the lockout. In `deploy/server` the app publishes no port, so only
> Caddy can reach it, and Caddy overwrites incoming `X-Forwarded-For` with the real peer address.
> Verified live: without it a second client is locked out too (429); with it only the guessing
> client is; through the real Caddy stack a forged `X-Forwarded-For` doesn't escape the lockout,
> and responses carry `Secure` cookies, HSTS, `nosniff` and `X-Frame-Options: DENY`.

> **The root `compose.yaml` takes `APP_PASSWORD` and `TZ` from the shell through
> `deploy/from-shell.env`, not `environment:`.** A bare name under `environment:` that isn't set in
> the shell *removes* what `env_file` gave, so a password put in `server-springboot/.env`, as
> documented, never arrived. A bare name inside an env file is passed on when set and left alone
> when not; listed after `.env`, the shell wins. `TZ` matters because "today" (due dates,
> challenges, alerts) is the server's: on UTC the day starts at 5:30 a.m. in India.

> **`setup.sh` inserts the 80/443 ACCEPT rules above the image's REJECT rule** (Oracle's Ubuntu
> images reject all but SSH in iptables, in addition to the cloud security list — both must be
> opened). Appending would never match. It finds the REJECT line number dynamically, skips rules
> that already exist (`iptables -C`), installs with `DEBIAN_FRONTEND=noninteractive` because
> `iptables-persistent` otherwise prompts, and saves with `netfilter-persistent`. Tested in a
> privileged Ubuntu 24.04 container against Oracle's default rule set, run twice.

> **`deploy/backup/Backup-SpendingAnalyzer.ps1` targets Windows PowerShell 5.1.** It stores the
> app password with `Export-Clixml` (DPAPI: only that Windows user on that PC can decrypt it), does
> the same CSRF dance as the SPA (GET `/api/auth/status` → `XSRF-TOKEN` cookie → POST
> `/api/auth/login` with `X-XSRF-TOKEN`), downloads `/api/backup` to `*.partial`, accepts it only if
> it parses and has `version`, then renames and prunes to `-Keep` newest — pruning only after a
> success, so repeated failures can never delete the last good copies. 401 / 429 / connection
> failures are logged to `backup.log` with a hint and exit 1. `Register-BackupTask.ps1` uses an
> Interactive-logon task with `StartWhenAvailable` (a missed run happens at next login) — S4U or
> "run whether logged on" would need the Windows password stored, and DPAPI decryption needs the
> user's profile loaded anyway.

---

## Ports and commands

```bash
# Backend on :4000
cd server-springboot && ./mvnw spring-boot:run

# Frontend on :5173 (proxies /api to :4000)
cd client && npm run dev

# Full checks, as CI runs them
cd server-springboot && ./mvnw clean verify
cd client && npm run lint && npm run build
docker build -t spending-analyzer .

# The single artifact — whole app on :4000, no Vite
cd server-springboot && ./mvnw -Pfrontend clean package && java -jar target/spending-analyzer.jar

# Or the same thing containerised, with the database on a volume
docker compose up --build
```

`DELETE /api/reset` clears transactions but keeps accounts and categories.
`DELETE /api/merchants` clears merchant memory. Both are useful for resetting after testing.

---

## Keeping context small

This project is documented well enough that a fresh session costs almost nothing — start one
per feature rather than continuing a long thread. Read `README.md` and this file, and go.

When working: filter command output rather than dumping it, scope page reads instead of pulling
whole DOM trees, and do not re-read files immediately after writing them.
