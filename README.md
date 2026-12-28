# Spending Analyzer

Upload a bank or credit card statement and get back a categorized, analysed picture of your
spending: where the money went, what's recurring, what next month is likely to look like, and
where you could cut back.

It runs locally on your machine. Your statements go into a SQLite file in the project folder —
there's no hosted database and no account to sign up for.

---

## What it does

| | |
|---|---|
| **Import** | Reads CSV and Excel statements, working out the date, description, amount, and direction columns for you — or OFX/QFX downloads, which need no guessing at all |
| **Skip duplicates** | Re-importing an overlapping statement adds only what's new |
| **Categorize** | Sorts transactions into categories with built-in rules, and remembers every merchant you correct |
| **Multiple accounts** | Keep a current account and a credit card separate, or view everything together |
| **Transfers** | Spots money moved between your own accounts so it isn't counted as spending or income |
| **Monthly summary** | "How October went" at the top of the Dashboard: the total against the month before, the biggest changes, budgets and challenges kept |
| **Spending challenges** | "No eating out for two weeks" or "under $200 on Shopping this month", tracked day by day on the Dashboard |
| **Merchant names** | Rename `AMZN MKTP US*2K4` to "Amazon" and merge its other spellings, so reports count it once |
| **Recurring charges** | Finds subscriptions and regular bills, with an annual cost and next expected date |
| **Predictions** | Forecasts next month per category and suggests where to reduce spending |
| **Cash-flow forecast** | Projects each account's balance two months ahead and warns before one goes below zero |
| **Installable** | Add it to a phone's home screen (or install it on a desktop) and it opens like an app |
| **Private** | Everything runs on your machine — no external service, no API key, nothing sent anywhere |

---

## The flow: what happens when you upload a file

This is the whole pipeline, start to finish.

**1. Parse the file.** The uploaded CSV or Excel file is read and the columns are worked out by
name — `Date` / `Transaction Date` / `Posted Date` all count as the date column, and so on. It
handles the common awkward cases: currency symbols and thousands separators, accounting-style
negatives like `(99.99)`, amounts marked `CR` or `DR`, European decimals (`1.234,56`), and
statements that use separate *Debit* and *Credit* columns instead of one signed *Amount*. Dates can
be US, day-first or ISO: `03/04/2026` is March in the US and April almost everywhere else, so one
`25/12/2026` anywhere in the file settles the rest, and a file without one goes by the account's
currency. Rows it can't read are left out and counted, rather than failing the whole import. If the
file's headers are too unusual to guess at all — a statement in another language, say — the upload
comes back asking you to match each column by hand instead of just refusing the file.

**2. Skip anything already imported.** Each row gets a fingerprint of account + date +
description + amount + direction. The importer compares *counts* rather than rejecting exact
matches — so re-uploading last month's statement adds nothing, but two identical coffees bought
on the same day are both kept, because the file genuinely contains two and the database has none.

**3. Categorize, on this machine.** Every new transaction needs a category, and none of them
leave the app to get one:

- Merchants already in **merchant memory** — ones you've categorized before — are answered from
  the database first.
- Then **your own keyword rules**, set on the Manage page — "anything containing `VET` goes in
  Pets" — for patterns broader than one merchant. Longest keyword first.
- Everything else goes through the **built-in rules**: a few hundred keywords for common merchants
  and bill types (`STARBUCKS`, `WHOLE FOODS`, `NETFLIX`, `SHELL`, `OVERDRAFT FEE`, `ZELLE`…), matched
  as whole words. Money coming in is income unless it's a transfer.
- Anything neither recognises is **left uncategorized** rather than guessed at — a blank you can
  see beats a confident wrong answer you don't notice. The upload then offers **Review
  uncategorized**, which groups those by merchant so one choice covers every transaction from the
  same place (and teaches merchant memory, so it's automatic from then on).

**4. Learn from your corrections.** If you change a transaction's category by hand, that merchant
is saved to memory as *your* correction. Memory is checked before the rules on every import and is
never silently overwritten, so a fix you make once stays fixed — and every merchant you set teaches
the app something the rules didn't know.

**5. Crunch the numbers.** Monthly totals per category are computed in SQL, plus two statistical
baselines: a straight-line trend and a three-month moving average. Anything marked as income or
a transfer is excluded, so moving money between your own accounts doesn't look like spending.

**6. Predict and advise.** From those numbers the app forecasts next month per category — the recent
three-month average blended with the trend line, with the trend capped so one big month can't swing
it, and a month only partly imported so far left out — and marks each as rising, falling or steady,
with a confidence based on how regular the history is. It then suggests where to cut back: avoidable
fees, categories that have been climbing, and trims to discretionary spending like eating out and
shopping. Every sentence quotes the figures it came from, and the same history always gives the same
answer.

**7. Spot what's recurring.** Separately, charges are grouped by merchant and checked for a steady
rhythm *and* a steady amount. Both are required, which is what keeps your weekly grocery run out
of a list that's meant to show subscriptions.

---

## Running it

There are two ways: **one container**, or **two dev servers**. Use the container to just run the
app; use the dev servers when changing it.

Nothing needs configuring for either: there's no API key and no external service. Everything —
categorization and forecasts included — runs on your machine.

### Option A: Docker — one thing to run

**You'll need:** Docker. Nothing else — not Java, not Node, not this repository.

```bash
docker run -p 4000:4000 -v spending-data:/data \
  -e APP_PASSWORD=pick-something \
  -e TZ=Asia/Kolkata \
  ghcr.io/lucifer0798/spending-analyzer:latest
```

`TZ` is your own time zone. Leave it out and the container is on UTC, so what the app calls "today"
changes at midnight there.

Every merge to `main` publishes an image, tagged `latest` and with the commit it was built from,
for both `linux/amd64` and `linux/arm64` — so it runs on ordinary servers and on Arm machines
like Oracle's free Ampere VMs, Apple-silicon Macs or a Raspberry Pi. Only images that passed the
smoke test on their own architecture are pushed, so `latest` is always one that booted and served.
Pin the commit tag instead of `latest` if you want to control when you move.

**Hosting it on a VM:** [`deploy/server/`](deploy/server/README.md) is a complete, step-by-step
setup for one Linux VM — on Oracle Cloud Always Free (free indefinitely) or the AWS Free plan (free
from credits, for up to 6 months) — with HTTPS via Caddy, and a nightly backup pulled down to your
Windows PC by [`deploy/backup/`](deploy/backup/Backup-SpendingAnalyzer.ps1).

To build it yourself from a checkout instead:

```bash
APP_PASSWORD=pick-something docker compose up --build
```

Either way, open **http://localhost:4000** and sign in with that password. That's the whole app:
the React frontend is built into the jar and served by Spring Boot, so there's one process and
one port.

The password isn't optional here. The image refuses to start without one, because an image
exists to be run somewhere reachable and coming up open on a network is the mistake nobody
notices. With compose you can put `APP_PASSWORD` in `server-springboot/.env` (copy
`.env.example`) rather than typing it each time, and `TZ` beside it.

Your database lives in a named volume either way, so it survives `docker compose down`, a
`docker rm`, and any rebuild or image upgrade.

To build the same single artifact without Docker:

```bash
cd server-springboot && ./mvnw -Pfrontend clean package
java -jar target/spending-analyzer.jar
```

The `frontend` profile is what compiles the client and packages it into the jar. It's off by
default so the everyday build stays fast — see `CONTEXT.md`.

### Option B: Dev servers — for working on it

**You'll need:** Java 21+ and Node 22+.

```bash
# Backend on port 4000
cd server-springboot && ./mvnw spring-boot:run

# Frontend on port 5173, in another terminal
cd client && npm install && npm run dev
```

Open **http://localhost:5173**. Vite proxies `/api` to the backend and reloads on save. On
Windows use `mvnw.cmd`; no Maven install is needed, the wrapper fetches it. The database and its
tables are created automatically on first run.

No password is needed for this — a local run is open by default, and the server says so in its
startup log. Set `APP_PASSWORD` if you want to exercise the login screen.

---

## Project layout

```
client/                     React + Vite frontend
  src/components/           Upload, Dashboard, Transactions, Recurring, Year, Goals, Net Worth, Manage
  src/components/manage/    One component per Manage page section
  src/components/transactions/  The Transactions page's rows, bulk-action bar and filter presets
  src/api.ts                Every backend call lives here
  src/dates.ts              Formatting and arithmetic for the app's ISO date strings
  src/types.ts              Shared TypeScript types
  public/                   Icons, the app manifest and the service worker (sw.js)
  scripts/generate-icons.mjs  Redraws the PNG icons

server-springboot/          Spring Boot backend
  src/main/java/.../
    controller/             HTTP endpoints
    service/                Parsing, categorization rules, stats, forecasts, recurring
    repository/             Database access
    model/ dto/             Data shapes
  src/main/resources/
    db/migration/           Versioned schema migrations (V1–V35)
  src/test/                 971 tests
  pom.xml                   The `frontend` profile builds the client into the jar

Dockerfile                  Multi-stage build producing the single deployable image
compose.yaml                Runs that image with a volume for the database
deploy/server/              One-VM hosting (Oracle Always Free or AWS EC2), with Caddy for HTTPS
deploy/backup/              Nightly backup of a deployed instance to a Windows PC

.github/workflows/ci.yml    Client, server, Docker image (amd64 + arm64); publishes on main
.github/workflows/codeql.yml  CodeQL security scanning
.github/dependabot.yml      Weekly dependency updates
```

---

## Tech stack

**Backend** — Java 21 (built and shipped on 25), Spring Boot 4.2, Spring Security for the
password gate, SQLite (`sqlite-jdbc`), Flyway for schema migrations,
and Apache Commons CSV and Apache POI for file parsing. No external APIs: categorization and
forecasting are plain Java in `RuleBasedCategorizer` and `ForecastService`.

**Frontend** — React, TypeScript, Vite, Tailwind CSS, and Recharts for the charts.

---

## The database

Twenty-two tables, all created automatically:

| Table | Holds |
|---|---|
| `transactions` | Every imported transaction, with the bank's own ID for it when it came from an OFX/QFX file |
| `accounts` | Your accounts; everything belongs to one, defaulting to "Default". Each has its own currency |
| `categories` | The 16 built-in categories plus any you add |
| `merchant_categories` | Merchant memory — how each merchant was last categorized |
| `budgets` | A spending target per category, weekly, monthly, or quarterly |
| `predictions_cache` | The most recent forecast, one row per account |
| `recurring_overrides` | A "cancel" reminder or "exclude" flag per merchant, set from the Recurring page |
| `goals` | A savings target — name, amount, optional date, its own currency |
| `goal_contributions` | Amounts logged by hand toward a goal; negative is a withdrawal |
| `tags` | Free-form labels a transaction can carry alongside its single category |
| `transaction_tags` | Which tags apply to which transaction — a transaction can carry any number |
| `account_balances` | A manually-logged balance per account per date, for net worth; negative is a liability |
| `filter_presets` | A saved combination of the Transactions page's filters, applied with one click |
| `transaction_receipts` | A receipt image or PDF attached to a transaction, at most one each, stored as a BLOB |
| `net_worth_target` | A single target net worth to compare the forecast against, optionally by a date |
| `keyword_rules` | Your own "description contains this word → this category" rules |
| `transfer_pairs` | A debit and credit you matched as one transfer (with what each was before, for undo), or ruled out |
| `duplicate_dismissals` | Groups of look-alike charges you said aren't double charges, so they aren't flagged again |
| `change_log` | Recent changes to transactions and settings — before-and-after snapshots — so they can be undone |
| `merchant_names` | A friendlier name per merchant; spellings sharing a name are merged into one merchant |
| `merchant_suggestion_dismissals` | Look-alike merchants you said aren't one, so they aren't suggested again |
| `challenges` | A short spending challenge — a category (or all spending), a limit (0 for "none at all") and dates |

Schema changes are **Flyway migrations** in `db/migration/`. Each file runs once, in order, and
is recorded — so upgrading never wipes your data. To change the schema, add a new `V31__*.sql`
rather than editing an existing file.

Categories carry `is_income` and `is_transfer` flags rather than the code checking for the literal
names "Income" and "Transfer". That means a category *you* create can also be kept out of spending
totals.

---

## Configuration

Everything is an environment variable, and every one has a working default — the app starts with
none of them set.

| Variable | Default | What it does |
|---|---|---|
| `APP_PASSWORD` | *(empty)* | The password guarding this instance. Empty means no authentication at all — fine on localhost, not anywhere else |
| `APP_AUTH_REQUIRED` | `false` | When true, the app refuses to start without a password. The Docker image sets this, so a container can never come up open |
| `APP_AUTH_MAX_ATTEMPTS` | `5` | Consecutive wrong passwords from the same caller before it's locked out |
| `APP_AUTH_LOCKOUT_MINUTES` | `15` | How long that lockout lasts |
| `FORWARD_HEADERS_STRATEGY` | `none` | `native` trusts `X-Forwarded-For`/`-Proto` from a private-range proxy, so the login lockout sees real client addresses behind one. Only set it where nothing but the proxy can reach the app — `deploy/server` does |
| `SPENDING_ANALYZER_DB` | `./data.sqlite` | Path to the SQLite file. The container points this at `/data` on a volume |
| `PORT` | `4000` | Port the server listens on |
| `TZ` | *(the machine's; UTC in a container)* | Time zone for "today", which challenges, goals, due dates and the monthly summary go by — e.g. `Asia/Kolkata`. For Docker; run directly, the app follows the machine |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:[*]`, `http://127.0.0.1:[*]` | Comma-separated origin patterns allowed to call `/api`. Loopback on any port by default, because Vite moves off 5173 when it's taken. Blank turns CORS off, which is what the container does — packaged as one artifact the frontend is same-origin and needs no exception |

---

## API

All endpoints live under `/api`.

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/upload` | Import a statement — `.csv`, `.xlsx`, or `.ofx`/`.qfx`/`.qbo` (`?accountId=`, `?skipDuplicates=`); `unreadable` counts the rows left out; 422 with the file's headers if a spreadsheet's columns can't be auto-detected, taking an explicit mapping to retry |
| `GET` | `/transactions` | List transactions (filter by category, month, account, tag, and `search` -- text, or an amount: `42.50`, `>200`, `<20`, `10-50`) |
| `PATCH` | `/transactions/{id}` | Change a category (also teaches merchant memory), set/clear a split, or set/clear your own `note` |
| `POST` `DELETE` | `/transactions/{id}/tags` | Tag a transaction, creating the tag if new, or untag it (`DELETE …/tags?name=`) |
| `GET` `POST` `DELETE` | `/transactions/{id}/receipt` | View, attach, or remove a transaction's receipt image or PDF |
| `PATCH` `POST` | `/transactions/bulk-category` `/transactions/bulk-tags` | Categorize or tag several transactions in one request |
| `GET` | `/transactions/uncategorized-merchants` | Uncategorized transactions grouped by merchant (and currency), most first, with the ids to answer each group via `bulk-category` |
| `GET` `POST` | `/transactions/duplicates` | Likely double charges (`accountId`); `/transactions/duplicates/dismiss` with `{"transaction_ids": [...]}` marks a group "not a duplicate" |
| `GET` `POST` | `/history` | Recent changes to transactions and settings (`limit`, default 50); `POST /history/{id}/undo` undoes one, leaving anything changed again since |
| `POST` | `/transactions/bulk-delete` | Delete several transactions in one request |
| `POST` | `/categorize` | Categorize anything uncategorized; `batchId` (an upload's id) also reports that upload's own counts, and how many earlier rows were categorized in passing |
| `GET` | `/summary` | Category totals, monthly totals, per-category trends |
| `GET` | `/category-detail` | One category for the active range and account — total, share, monthly trend, change vs. the period before, top merchants, latest transactions (`category`, required) |
| `GET` | `/daily-spend` | Spend per day in range (only days with spend), for the Dashboard's calendar; `recordFrom` and `recordTo` are the first and last day on record |
| `GET` | `/money-flow` | Income per income category and spend per category (with its group) for the active range, and what was saved or overspent |
| `GET` | `/accounts/freshness` | Per active account: newest imported transaction and logged balance, and whether a statement or balance is due (nothing newer than 35 days) |
| `GET` | `/cash-flow` | Each account's balance projected forward from its latest logged balance and its recurring money in and out (`horizonDays`, 7–120, default 60) |
| `GET` | `/top-merchants` | Merchants ranked by spend in the active range, branches of a chain counted as one (`limit`, default 10) |
| `GET` | `/year-review` | One calendar year summarised — income, spend, savings rate, months, top categories and merchants, change vs. the year before (`year`, default newest) |
| `GET` | `/summary/comparison` | The active date range vs. the equal-length period before it (or an explicit `compareFrom`/`compareTo` range), per category |
| `GET` | `/recurring` | Detected recurring charges |
| `GET` | `/recurring/audit` | Price rises, charges continuing after a cancel flag, and several small plans in one category, each with what's at stake a year |
| `GET` | `/recurring-income` | Detected recurring income, plus actual income received in a given month |
| `GET` | `/anomalies` | Transactions well above their category's typical amount |
| `GET` `POST` `DELETE` | `/recurring/overrides` | Flag a merchant "cancel" or "exclude", list flags, or clear one |
| `GET` | `/predictions` | Last saved forecast |
| `POST` | `/predictions/refresh` | Generate a new forecast |
| `GET` `POST` `DELETE` | `/budgets` | Weekly, monthly, or quarterly targets per category, with spend against them; auto-increase and rollover are monthly-only. `saved` lists the targets alone, which is all there is across accounts in different currencies |
| `GET` `POST` `PATCH` `DELETE` | `/goals` | Savings goals, measured against logged contributions; `PATCH` with a null `target_date` takes the deadline off |
| `GET` `POST` `DELETE` | `/goals/{id}/contributions` | A goal's contribution history; log or remove one |
| `POST` | `/goals/contributions/split` | Log one contribution split across several goals at once |
| `GET` | `/goals/funding` | A suggested monthly contribution per open goal, checked against average monthly surplus |
| `GET` `DELETE` | `/tags` | Every tag with its usage count, or delete one everywhere it's applied (`DELETE /tags?name=`) |
| `GET` | `/export/transactions.csv` | Download transactions, filters and all — including each one's split share and note |
| `GET` | `/export/categories.csv` | Download spend per category |
| `GET` | `/export/monthly.csv` | Download spend per month |
| `GET` | `/export/predictions.csv` | Download the forecast |
| `GET` | `/export/recommendations.csv` | Download the savings suggestions |
| `GET` | `/export/net-worth.csv` `/export/balances.csv` | Download net worth over time (as the Net Worth page charts it, one series per currency) and every logged account balance |
| `GET` | `/export/merchants.csv` | Download merchant memory, in the format `/merchants/import` reads back |
| `GET` | `/backup` | Everything as one JSON file — accounts, transactions, categories, budgets, merchant memory, recurring overrides, savings goals, tags, net worth balances and target, receipts, keyword rules, matched transfers |
| `POST` | `/backup/import` | Restore from a backup file, replacing everything currently in this instance |
| `GET` | `/net-worth` | Net worth across every active account, its history over time, and a trend-line forecast |
| `POST` `DELETE` | `/net-worth/target` | Set or clear a single target net worth, optionally by a date |
| `GET` `POST` `DELETE` | `/filter-presets` | Save, list, or delete a named combination of Transactions filters |
| `GET` `POST` `PATCH` `DELETE` | `/accounts` | Manage accounts |
| `GET` `POST` `DELETE` | `/accounts/{id}/balances` | Log, list, or remove an account's balance entries |
| `GET` `POST` `PATCH` `DELETE` | `/categories` | Manage categories, including an optional rollup group and display color |
| `GET` `POST` `DELETE` | `/merchants` | View merchant memory, add an amount-range rule, or forget an entry |
| `POST` | `/categorize/reapply-rules` | Re-decide transactions a rule categorized, after rules change; `dryRun=true` (default) only reports. Categories you set are never touched |
| `GET` `POST` `DELETE` | `/keyword-rules` | Your keyword rules — list, add, remove; `/keyword-rules/preview?keyword=` shows what a keyword would match first |
| `GET` | `/transfers/suggestions` | Likely transfers between your accounts — same currency and amount, different accounts, at most 3 days apart (`limit`, default 50; `batchId` keeps only pairs with a side from that upload) |
| `GET` `POST` `DELETE` | `/transfers` | Matched and dismissed pairs; `/transfers/confirm` and `/transfers/dismiss` take `{"pairs": [{"debit_id", "credit_id"}]}`; `DELETE /transfers/{id}` undoes one |
| `GET` | `/refunds/suggestions` | Likely refunds — a credit from a merchant you bought from, same account, at most 120 days after, no more than what's left of the purchase (`limit`, default 50; `batchId` keeps only pairs with a side from that upload) |
| `GET` | `/owed` | Split charges with money still owed to you, each with what's repaid, what's outstanding and likely repayment credits; totals per currency (`accountId`) |
| `GET` | `/owed/repayments` | Every payment recorded as money paid back, newest first, settled splits included; undo one by sending its `ids` to `/owed/repayments/undo` |
| `POST` | `/owed/settle` | Settle several split charges at once: `{"transactionIds", "repaymentId"}` spreads that credit over them, oldest first; without `repaymentId` each is paid back in full today. `POST /owed/repayments/undo {"ids"}` takes a batch back |
| `POST` `DELETE` | `/owed/{id}/repayments` | Record money paid back toward split charge `id`: `{"repaymentId"}` links the credit it came as, else `{"amount", "repaidOn"}` (default: all outstanding, today); `DELETE /owed/repayments/{id}` takes one back |
| `GET` `POST` `DELETE` | `/refunds` | Paired and dismissed refunds; `/refunds/confirm` and `/refunds/dismiss` take `{"pairs": [{"purchaseId", "refundId"}]}`; `DELETE /refunds/{id}` unpairs one |
| `GET` | `/monthly-summary` | How the last complete month went (`accountId`): total against the month before, biggest category rise and fall, budgets and challenges kept |
| `GET` `POST` `DELETE` | `/challenges` | Every spending challenge with how it's going; `POST {"category", "limitAmount", "startDate", "endDate", "accountId"}` starts one (limit 0 = no spending, category null = all spending), `DELETE /challenges/{id}` removes one; `GET /challenges/templates` suggests ready-made ones from your spending; `GET /challenges/alerts` lists those over pace, or broken or kept in the last three days |
| `GET` `POST` | `/merchant-names` | Every merchant with its name and look-alikes worth merging; `POST {"keys": [...], "name": "Amazon"}` names one or merges several, `/merchant-names/clear` takes names off, `/merchant-names/suggestions/dismiss` turns a suggestion down |
| `POST` | `/merchants/import` | Load merchant rules from a CSV — `mode=merge` (default) or `mode=replace`; all or nothing |
| `DELETE` | `/reset` | Delete all transactions and their receipts (keeps accounts and categories) |
| `GET` | `/auth/status` | Whether this instance has a password, and whether you're past it. The only endpoint outside the gate, so it's what a health check should poll |
| `POST` | `/auth/login` `/auth/logout` | Sign in and out |
| `GET` | `/health` | Liveness |

---

## How the trickier bits work

**A column-detection failure asks for a mapping instead of just refusing the file.** Auto-detection
works by matching each header against a short list of names column headers are usually spelled —
`Date`, `Transaction Date`, `Posted Date`, and so on. A statement in another language, or from a
bank with genuinely unusual column names, won't match any of them. Rather than rejecting the file
outright, the upload fails with a 422 that carries every header the file actually has, plus
whichever columns it *did* manage to guess — a caller only has to supply the ones that came back
null. Supplying an explicit column for one field doesn't disturb auto-detection for the others:
correcting the date column on an otherwise-ordinary file still lets `Description`/`Amount` resolve
the normal way. This is a one-off clarification for a single ambiguous file, not a remembered rule
— unlike merchant memory, there's no "statement format" concept to recognize on a later import.

**Duplicate detection compares counts, not just matches.** Rejecting every exact match would
throw away genuine repeat purchases. Counting means only the surplus over what's already stored
gets imported, which makes re-importing an overlapping statement safe.

**OFX/QFX files are matched on the bank's own transaction IDs.** The "Quicken" or "Money" download
most banks offer (`.qfx`, `.ofx`, and QuickBooks' `.qbo`) states every transaction's date, signed
amount and an ID the bank assigns it, so there are no columns to guess. Re-importing recognises a
transaction by that ID even if the bank has since reworded it or moved its date (pending to
posted), and two identical coffees with different IDs are two coffees. Rows the ID doesn't settle
still go through the count check above, so an OFX download overlapping a CSV you imported earlier
doesn't double up. A statement also says what currency it's in, so importing one into an account
of another currency is refused rather than mixing the two; a file with several accounts' statements
in it is refused too — import each into its own account.

**Recurring detection needs a steady rhythm *and* a steady amount.** Cadence alone would flag your
supermarket, since you shop there regularly — but for a different amount each time. Requiring both
is what separates "Netflix, £15.49 every month" from "groceries, roughly fortnightly, £60–£100".
Charges on the same date are treated as one billing event, so two cards billed by the same
merchant on the same day don't confuse the rhythm.

**Detection is fully derived, so acting on a recurring charge needs somewhere else to live.**
Nothing about a `RecurringSeries` is stored — it's recomputed from transactions on every request,
so there's no row to attach "I'm cancelling this" or "this was never really a subscription" to.
`recurring_overrides` gives merchants exactly those two flags, keyed by the same normalized
merchant name recurring detection and merchant memory already agree on. "Cancel" is a reminder
that stays next to the series until you clear it; "exclude" hides the merchant from the list for
good. Both are set from the Recurring page, in context next to the charge they apply to, but
listed and cleared from Manage — the same split merchant memory's own rules follow.

**Recurring detection also reports how soon the next charge is due, and whether the price moved.**
`due_in_days` is just `next_expected_date` minus today, computed the same on-read way everything
else derived here is — negative once the expected date has passed with no newer charge showing up
yet, so the Recurring page can badge a row "overdue" instead of quietly letting the date scroll
into the past. Separately, the latest charge's amount is compared against the average of
everything that came before it: a difference past a small noise threshold is flagged as
`price_changed`, with `previous_amount` carrying what it used to cost, so a subscription's price
hike shows up next to the merchant rather than needing to be noticed by eye against last month's
statement. Both figures are entirely derived from the same transaction list `detect()` already
takes — no new table, no separate "reminder" concept to keep in sync with the transactions it's
supposed to be reminding about.

**Recurring income reuses the exact same detector, fed credits instead of debits.** A paycheck
is "a steady rhythm and a steady amount" just as much as a subscription is, so
`RecurringDetectionService` needed no changes at all — only a mirrored query (credits in income
categories, rather than debits outside them) to feed it. It has no cancel/exclude override,
unlike spending recurring: "cancel" describes dropping a subscription, which has no income
equivalent, and a false-positive income source is rare enough on a personal account not to need
its own management screen. The "per month" figure is the same kind of average
`totalMonthlyEquivalent` already is for spending (annualized ÷ 12) — not a claim that this
specific month will see that much, which is what the separate "received this month" figure is
for. The two are shown side by side rather than compared outright, since a quarterly bonus
averaged into a monthly figure will honestly disagree with most months by design.

**Anomaly detection compares a transaction to its own category's median, not a mean.** A single
$400 grocery run would drag a category's *average* up toward itself — the very transaction being
judged would raise its own bar for what counts as unusual. The median barely moves for one extreme
value in an otherwise-typical group, so it stays a meaningful "typical" even with the outlier
sitting right there in the data. A category needs at least five transactions before anything in it
gets judged at all — with fewer, there's no reliable typical to compare against, and everything
would read as either an anomaly or not by chance. Categories are judged independently: a $100
dinner never gets compared against a $5 coffee habit's usual range.

**Net worth is logged by hand, and takes a balance literally.** Everything else derived in this
app comes from categorized transactions, but a transaction only ever says "this much moved" —
never "this account currently holds this much." So a balance is exactly what you type: a positive
number for an asset, a negative one for a liability, with no automatic sign-flip based on account
type. The one exception is in the UI, not the data model — logging a credit card's balance asks
"how much do you owe" and negates it before saving, so nobody has to remember to type a minus
sign, but what's actually stored is the same plain "this account is worth this much" number every
other account uses. History is reconstructed by carrying each account's last-known balance forward
until a newer one is logged, the same way a running balance sheet works — log Checking today and
Savings next week, and today's total already reflects Checking, updating again once Savings is
known. Archived accounts are left out entirely, current total and history alike, on the assumption
that an archived account is one you're done tracking. Like everything else that spans accounts,
"all accounts" refuses to add balances across currencies — accounts that disagree get a
per-currency breakdown instead, the same split the dashboard uses for spend.

**The net worth forecast is a plain least-squares line.**
Every logged point (date, total) feeds a linear regression — using the actual number of days
between logged dates as the x-axis, not just point order, since balances are logged "whenever you
check it" rather than on a steady schedule the way monthly spend totals already are. The fitted
line is evaluated 1, 3, and 6 months from today, alongside the average of the most recently logged
totals as a steadier, less reactive reference point. Unlike the spend forecast it isn't bounded
against one-off spikes — a balance doesn't spike the way a month of spending does. It's also never clamped at
zero the way a spend forecast is — heading toward more debt than assets is a real, meaningful
answer for net worth, not a nonsensical one. Fewer than two logged dates means no line to fit, so
the forecast is simply absent rather than guessed at, the same honesty a goal with no contributions
yet gets from its own pace projection.

**A net worth target is a single row, not a goal you fund.** Unlike a savings goal, there's
nothing to log contributions toward — net worth is already derived from logged balances, so a
target is just a number (and optionally a date) compared against the forecast's own trend line.
It reuses that exact fitted line rather than deriving a second one, so the two never disagree:
`projected_date` is when the line is expected to cross the target, left blank once already
achieved or once the trend isn't heading toward it at all (a flat or declining line will never
reach a target still ahead of it). Setting a target in a currency your accounts no longer share
makes it stop showing up — the same refusal a mismatched currency already gets everywhere else in
this app, rather than comparing two numbers that don't mean the same thing.

**One password, and no user accounts.** There is exactly one secret, read from the environment.
That isn't a shortcut — this app holds one person's statements in a local SQLite file, so per-user
accounts would mean an owner column on all six tables and a scoping clause in every query, to
solve a problem it doesn't have. What it does need is a lock on the door once it's reachable from
anywhere but localhost.

Which is why the default differs by how you run it. A local `mvnw spring-boot:run` is open, and
says so loudly in its startup log. The Docker image sets `APP_AUTH_REQUIRED=true` and **refuses
to start** without a password, because an image exists to be run somewhere reachable, and coming
up open on a network is the failure nobody notices. CI asserts both halves: that the container
answers 401 to an unauthenticated caller, and that it exits when given no password.

**One password also means one thing worth guessing, so the login endpoint locks out a caller
after too many wrong ones** (`APP_AUTH_MAX_ATTEMPTS`, `APP_AUTH_LOCKOUT_MINUTES`) — a `429` with
a `Retry-After` header, not another `401` that reads the same as a typo. Tracked per caller
address rather than globally, so someone guessing from one network never locks out the owner
signing in from another; and in memory rather than in the database, since a restart already
clears every other piece of session state and this is no different.

Sessions are cookie-based, so writes carry a CSRF token. One consequence worth knowing: because
a rejected token from a not-yet-signed-in caller comes back through the authentication entry
point, it surfaces as a 401 rather than a 403 — so the frontend refreshes its token immediately
before signing in, rather than showing you "incorrect password" when the password was fine.

**Budgets measure a month, and pick the month that has data in it.** A budget is monthly, so a
date filter is reduced to the month it ends in. With no filter, the default is the newest month
on record rather than the current calendar month — statements get imported weeks after the fact,
and defaulting to "now" would show every budget untouched at zero on a fresh import. The month
being measured is always named on the card, so it can't quietly disagree with your filter.

Targets are stored per category name, which means a category rename or delete has to reach them.
A rename carries the budget across; a delete drops it rather than folding it into whichever
category the transactions moved to, since that would silently change a number you set.

**A category can belong to a group, rolled up client-side rather than in a second backend
query.** A group is a free-form label on the category itself (`group_name`, nullable) — not a
parent category or a second table — so "Food" over Groceries and Dining & Coffee is just two
rows sharing a string, the same flat shape a tag's name already is. The dashboard's per-category
totals already carry everything needed to fold them into a rollup client-side: a category with no
group is treated as its own group of one, so "spending by category group" and "spending by
category" agree exactly until a group is actually set. The categories CSV export does the same
fallback server-side for the same reason a spreadsheet pivot needs it: a blank cell would form
its own accidental bucket instead of grouping an ungrouped row under its own name. Built-in
categories can be grouped too, unlike renaming — a group is just a label, not an identity, so
there's nothing about grouping "Groceries" under "Food" that a built-in category needs protecting
from the way its literal name is protected from a rename.

**A category can carry a display color, used the same way everywhere it appears.** `color`
(nullable, a `#rrggbb` hex code) sits on the category row exactly like `group_name` — set and
cleared the same "absent leaves it alone, blank clears it" way from Manage. A category with no
color renders exactly as it always did (the dashboard's one flat chart color), so nobody who never
opens the picker sees any change. One with a color gets it everywhere: the dashboard's category
bar chart, the swatch next to a budget's name, and the dot beside a transaction's category.

**A budget can auto-increase on a schedule, computed on read rather than mutated by a background
job.** The stored `monthly_limit` is always the original base the user set; a budget with an
escalation schedule (a fixed amount or a percentage, every 1/3/12 months from a start month) has
its limit for whichever month is being measured computed at request time — periods elapsed since
the start, floored, times the fixed step or compounded for a percentage step. This app has no
scheduler, so there was never a "cron job that bumps the number every month" option on the table;
computing the effective value fresh each time is also what every other derived number here
already does (recurring charges, anomalies, net worth history). Measuring a month before the
schedule starts reports the plain base, same as having no schedule at all. Editing just the base
limit has to leave an existing schedule's start month untouched — carrying it forward, not
resetting it to "now" on every save, is what makes the increases keep counting from when the
schedule actually began rather than restarting every time someone touches the target.

**A budget's period can be weekly or quarterly instead of monthly, with escalation and rollover
staying monthly-only.** Every budget on the page still shares one anchor month — there's only one
"which month" control — but a weekly budget measures the Monday-to-Sunday week containing that
month's last day (or your newest transaction, in the month that one is in: the week of the 31st says
nothing when the statement ends on the 10th), and a quarterly one measures the calendar quarter
containing it, so both still move in step when the anchor changes rather than tracking today's date
on their own. Escalation and rollover are both defined in whole months, so neither has a sensible
meaning against a week or a quarter; the server refuses to combine either with a non-monthly period
rather than silently ignoring it. A week's or a quarter's own target also isn't the same unit as
"this month," so the page's combined total only adds up budgets that actually share the measured
month — a weekly or quarterly budget still gets its own row and its own progress bar, just left out
of that sum, the same reasoning a mixed-currency "all accounts" total is refused rather than summed.

**A budget can roll unused amounts (or overspend) into the next month, computed the same
on-read way escalation is.** Turning rollover on adds nothing to configure beyond "since when" —
no value or frequency, just a start month the server manages entirely. The carry-in for a
measured month is the sum of every prior month's own `(that month's effective limit − that
month's actual spend)`, walked forward from the start month one month at a time; a month that
came in under target contributes a positive number, one that ran over contributes a negative
one, and both simply add. This composes with escalation for free — each historical month's
contribution already uses that month's own escalated limit — without either feature needing to
know about the other. Measuring the start month itself carries in nothing yet, the same honesty
an escalation schedule's first month already has. Re-enabling an already-enabled rollover
preserves its original start month rather than resetting to "now", the same care an escalation
schedule's start month gets on an unrelated save — except here the server manages it entirely,
since rollover (unlike escalation) has no other value the client needs to carry forward itself.

**The header's over-budget badge fetches independently of the Dashboard.** It has to: the badge
is meant to be visible from Upload, Transactions, Manage — everywhere, not just the one screen
that happens to render `BudgetsCard`. So `App` calls `/api/budgets` itself, on the same
`accountId`/`refreshKey` triggers as everything else in the header, and counts `status === "over"`.
Only "over" counts as alert-worthy, not "near" — that stays a quieter color on the progress bars,
same as before this existed. Once accounts disagree on currency, `/api/budgets` already returns
no rows for "all accounts" (see multi-currency above), so the badge simply has nothing to count —
an existing limitation, not a new one.

**The budget-vs-income card is composed entirely client-side from two endpoints that already
exist.** `/api/budgets` and `/api/recurring-income` each already carry everything needed — a
combined monthly target and a month's actual (plus average recurring) income — so there was no
reason for a third backend aggregate. The harder part is that each endpoint resolves its own
"which month" independently by default (the newest month with *spend* data for one, the newest
with *income* data for the other), and those can genuinely differ once one side of the ledger is
imported before the other. So `BudgetVsIncomeCard` resolves the budgets side first, then passes
its resolved month explicitly into the income call, pinning both to the same month rather than
letting them silently disagree. It shows three figures side by side — budgeted, actual income,
and average recurring income — rather than folding them into one number, the same reasoning
`/recurring-income` itself already applies to `actualThisMonth` vs. `totalMonthlyEquivalent`: an
average and a specific month's real figure answer different questions, and conflating them would
be a precision neither actually has.

**Period comparison mirrors the active filter's own length, whatever that is.** "This month vs
last month" and "this quarter vs last quarter" are the same feature — the length of the current
range is measured, then a period of that same length immediately before it is computed, so the
comparison never needs to know which preset produced the range. "All time" and a half-open
filter (only a `from` or only a `to`) have no defined length to mirror, so the card simply doesn't
render rather than comparing against something arbitrary; `/summary/comparison` says
`applicable: false` outright, the same honesty the "full history" forecast labelling below
already applies. A category can appear in only one of the two periods — a subscription just
started, or one that ended — in which case its missing side is zero and the percentage change is
left out rather than reported as an infinite or invented number.

**A comparison's second period can be picked outright instead of mirrored.** `/summary/comparison`
accepts an optional `compareFrom`/`compareTo` pair; when given, that exact range is compared
against instead of the auto-derived one, and — unlike the mirrored case — the two ranges don't
need to share a length. "This March vs last March" or "this week vs a specific week last year"
are both a custom pick, not a mirror. A half-open custom range (only one of the two given) is
refused the same honest way a half-open primary filter already is, rather than guessing at the
missing bound. `PeriodComparison.custom` says which kind of comparison actually ran, so the
dashboard card can label a custom pick differently from the default "previous period" language
without needing to compare the two date ranges itself to work it out.

**Predictions are always full-history, and the dashboard says so.** The forecast covers every
transaction on an account, never just the date range currently selected — a projection built
from a narrow window would be a worse one, so this is deliberate. Before the labeling caught up
to that, the stat tile and the forecast cards gave no sign of it, so the numbers could silently
disagree with whatever the date filter implied. Both now say "full history" outright, so they
can't.

**The forecast is cached per account, so switching accounts can't show someone else's numbers.**
The cache used to be a single global row: generate a forecast while looking at one account, then
switch to another, and the dashboard kept showing the first account's forecast with nothing to
say it didn't belong to the one on screen — a stale-account bug wearing the same "full history"
label as a correct one. `predictions_cache` is now keyed by account id, with `0` standing in for
"all accounts combined" so a `NULL` never has to — SQLite treats every `NULL` as distinct in a
primary key, which would have let two "all accounts" rows coexist instead of one replacing the
other. Real account ids start at 1, so `0` can never collide with one.

**Each account has its own currency, and "all accounts" refuses to add two of them together.**
An account picks a currency (defaulting to USD) when it's created, and every amount on screen for
that account — transactions, the dashboard, budgets, the forecast — is formatted in it. Changing
an account's currency later only changes the label on its numbers; there's no exchange-rate
history to redo the math with, so past amounts keep whatever number they already had.

The harder question is what "all accounts" means once two of them disagree. Summing €40 and $100
into "$140" would be a wrong number wearing a confident font, so the dashboard doesn't: once the
accounts in view use more than one currency, the combined total, chart and forecast are replaced
by one section per currency instead, each totaled and charted on its own. Budgets and the
forecast go further and simply ask you to pick one account — a budget target is one number that
can't be compared against two currencies of spend at once, and a forecast has to be generated in
a single currency in the first place. The transactions list and its CSV export are the exception:
each row already carries its own account, so it carries that account's currency too and never
needs to total anything.

For the same reason, **the forecast exports take an account filter, but no date range.** Every
other export mirrors the filters on screen; these two only take one of the two, because a
forecast is always full-history — there is no filtered-by-date version to export, only a
filtered-by-account one. Each row repeats the moment the forecast was made, since a projection
means little without its date and a spreadsheet has nowhere to put a fact belonging to the file
rather than a row. The payload's free-text summary is left out: it's a paragraph about the whole
forecast, so it would either be duplicated down every row or sit in a column that's empty except
once, and neither of those is a table.

**CSV exports carry the filters you're looking at, and a signed amount.** Exporting a filtered
view gives you the filtered rows — but *all* of them, not the page on screen, because a silently
truncated export is worse than none. Amounts are stored unsigned with direction in a separate
`type` column, which would make a naive spreadsheet `SUM` wrong, so a `signed_amount` column sits
alongside: negative for debits. The files start with a byte-order mark, without which Excel reads
them in the OS codepage and mangles any accented merchant name. A transactions export uploads back
in as a statement: the upload sees past the byte-order mark and reads `signed_amount`, so debits
stay debits.

**A split transaction has one stored amount and a separate "your share."** Splitting a $90 dinner
three ways doesn't change what was actually charged — `amount` stays $90, exactly what the bank
shows — it adds an optional `split_share` (what you're responsible for) and a free-text
`split_note` for who owes what. Every total this app computes (the dashboard's charts, budgets,
period comparison, the categories and monthly CSV exports, the numbers predictions are built
from) is measured from the share when one is set, the full amount otherwise — the same fallback
everywhere, so a category with one split transaction in it doesn't suddenly disagree with itself
depending on which chart you're looking at. The transactions CSV export carries both: `amount`/
`signed_amount` are still the actual charge, and a `your_share`/`signed_your_share` pair sits
alongside for a spreadsheet SUM that matches what the app already shows as "spend." Recurring
detection and anomaly detection are deliberately left out of this — they're about recognizing
*what a charge is*, not what your portion of it happens to be, so they still compare against the
full amount.

**A receipt is stored as a BLOB in the same database, not a file on disk.** This app already
promises "everything in one SQLite file, no hosted database" — a receipts folder would need its
own volume mount in Docker and its own place in a backup, both of which storing the bytes
alongside everything else avoids. `transaction_receipts` is its own table, keyed one-to-one by
transaction id, rather than a column on `transactions` — the transactions list's ordinary query
never has to pull receipt bytes along with every row just to answer "does this one have a
receipt," which is a lightweight check instead, the same shape the tag filter already uses.
Uploading a second receipt for the same transaction replaces the first; there's only ever one.
Unlike a forecast, a receipt is irreplaceable — a photo can't be regenerated — so it does
round-trip through the full backup and restore, unlike `predictions_cache`.

**Savings goals track logged contributions, not a real balance.** Budgets, recurring detection,
and everything else in this app is derived from categorized transactions — but nothing here
represents an account's actual balance, so there's no number to point a "how much have I saved"
goal at automatically. Instead, a goal's progress is exactly the sum of contributions logged
against it by hand, positive for money added and negative for money taken back out. That also
means a goal isn't scoped to an account: it has its own currency, set once at creation, so a
savings target isn't forced to share a currency with whichever account the money eventually sits
in. Deleting a goal deletes its contributions too, done explicitly at the application layer rather
than by a database cascade — this schema doesn't enforce foreign keys anywhere, the same as every
other table that references an id.

**Splitting one contribution across goals needed no new table.** A paycheck split across several
goals is still just several ordinary contribution rows underneath — `/goals/contributions/split`
validates every entry up front (each goal exists, no goal repeated, every amount nonzero) and
writes them together as one atomic operation, so a bad entry rejects the whole request rather
than leaving some goals updated and others not. There's nothing recorded to say "these came from
the same split" beyond a shared date and an optional shared note; each row is independently
removable afterward like any other contribution, the same as if it had been logged one at a time.
Splitting a total by percentage only makes sense when the selected goals share a currency — this
app has no exchange rate to convert "$500, 60% to a EUR goal" into anything honest — so that
constraint is enforced client-side, where the percentages are turned into concrete amounts before
the request is ever sent; the endpoint itself only ever sees plain per-goal amounts and has no
concept of "percent" or "total" at all.

**A goal's pace is measured from its first contribution, not a trailing window.** The dashboard's
spend forecast has months of transactions to average over, so a three-month moving window makes
sense there; a goal might have one or two logged contributions total, and averaging those over
only the most recent few weeks would swing wildly on each new entry. Instead the pace is simply
everything saved so far divided by the days since the very first contribution, scaled to a
30.44-day month — with anything under a month counted as a whole month, so $800 logged today
reads as $800/month rather than one day's saving multiplied thirty-fold. That's also why
applying a funding plan to a goal with nothing logged yet makes its pace match the suggestion
straight away. A goal met, or one with nothing logged yet, has no pace worth projecting from —
the projected date is left `null` rather than showing a meaningless one. So is a pace that's zero
or negative: a goal being drained faster than it's funded will never arrive at this rate, and
`today + a negative or infinite number of days` isn't a date worth showing either. Where a target
date exists, the projected date is compared against it to say "on track" or "behind pace"; where
none was set, the projection is just informational.

**Funding suggestions pay for deadlines first and never shrink them to fit.** The Goals page's
funding plan works out what each goal with a target date needs per month — what's left divided by
the months until the deadline, or all of it at once if the deadline is this month or already past —
and sets the total against your average monthly surplus: income minus spend over the newest three
months that are fully on record. If the surplus covers it, what's left over is split evenly across
the goals with no date, each with an estimated finish. If it doesn't, the plan says how much short
you are each month rather than quietly scaling every deadline down, and the undated goals get
nothing until there's room. Months with no transactions at all are skipped, not counted as zero — a
gap in what was imported isn't a month where nothing was earned — and a month only partly imported
so far waits until it's whole, unless it's all there is. Each goal currency gets its own plan
against only its own accounts' surplus, the same "never mix currencies" rule as everywhere else.
**Apply plan** copies the suggested amounts into the split-contribution form rather than logging
them straight away — what you actually put aside rarely matches a suggestion to the cent, so you
review and adjust before anything is recorded.

**A tag name is case-insensitive, so retyping it never creates a near-duplicate.** "Business Trip"
and "business trip" resolve to the same tag — the `tags.name` column is declared `COLLATE NOCASE`,
so the uniqueness check, the create-if-missing insert, and every lookup all inherit that comparison
for free rather than needing to normalize case in application code. The first spelling used wins
and sticks around for later reuse of the same tag under any casing. Untagging a transaction only
removes that one association; the tag itself stays on record — and in the filter dropdown — until
whatever else used it is gone too, or someone deletes it outright from Manage.

**A filter preset saves five independent things and applies them all in one click.** The
Transactions page's category, tag, and search filters are local to that component, but the
account and date range are owned by `App` and shared with every other tab. Applying a preset
therefore can't just set local state — it needs two callback props, `onAccountIdChange` and
`onRangeChange`, that `App` fills with the same setters it already uses for its own account and
range pickers, so one click can reach into state it doesn't own. A preset's name is the natural
key, `COLLATE NOCASE` like a tag, so saving under a name you've already used replaces that preset
rather than creating a near-duplicate. Unlike tags or recurring overrides, there's no separate
Manage section for presets — apply and delete are both already one click away as chips right
where the filters live, so a second place to manage them would just be a redundant list. Deleting
an account clears its id from any preset that referenced it (the same explicit cleanup pattern
`account_balances` uses) rather than leaving a dangling id or deleting the whole preset.

**Bulk actions are real bulk SQL, not a loop over the single-transaction endpoints.**
`UPDATE ... WHERE id IN (:ids)` and `DELETE ... WHERE id IN (:ids)` touch every selected row in
one statement, so selecting a thousand transactions costs one round trip, not a thousand. Bulk
categorizing still teaches merchant memory exactly the way editing one transaction's category
does — each distinct merchant among the selection gets remembered, just once per merchant even if
several selected rows share it, rather than once per row. Bulk delete goes through `POST
/transactions/bulk-delete` rather than `DELETE` with a body: sending a set of ids has to travel as
a request body, and putting a body on a `DELETE` is a fight not worth having for no benefit here.

**Search is a plain `LIKE`, not a separate full-text index — and its wildcard characters are
escaped.** Transaction volumes here are personal-finance-sized, not web-scale, so a substring match
on `description` needs no `FTS5` virtual table, ranking, or tokenizer to stay fast; SQLite's `LIKE`
is already case-insensitive for ASCII, so no `COLLATE` or `LOWER()` is needed either. The one thing
a naive `LIKE '%' || term || '%'` gets wrong is a search term that itself contains `%` or `_` —
without escaping, searching for "50% off" would match every row, since `%` is a wildcard to `LIKE`
whether or not the user meant it as one. The search box escapes both characters (and the escape
character itself) before building the pattern, so a literal percent sign searches for a literal
percent sign.

**The backup is a restore, not a merge, and that's what makes it simple.** Importing wipes every
table it covers and reloads it exactly as exported — ids included, since SQLite happily accepts an
explicit id into an `AUTOINCREMENT` column and advances its own counter to match afterward. That
sidesteps the entire problem a merge would have to solve: which account in the file is "the same"
as one already here, what happens when two merchant rules disagree, whether a transaction is a
duplicate or a coincidence. A restore has none of those questions — it's either exactly the file,
or (on a rejected version) untouched. The cost is that import is destructive by design, which is
why it asks first and why forecasts are left out of the file entirely: they're a cache, not
data, the same reasoning that let the old prediction cache row be dropped rather than migrated.

**Transfers between your own accounts are matched, not guessed from the description.** Paying
your credit card from checking shows up twice — a debit in one account, a credit in the other —
and unless both land in a transfer category the payment counts as spending and the deposit can
count as income. The Transactions page suggests pairs: the same amount, in the same currency, out
of one account and into another within three days. Nothing changes until you confirm; then both
sides move to **Transfer**, remembering what they were so **Manage → Transfers** can undo it.
"Not a transfer" stops a coincidence being suggested again. Matching is exact to the cent on
purpose — pairing loosely would hide real spending behind a lookalike, which is worse than
leaving a transfer for you to categorize by hand.

**The money flow diagram uses the same totals as the rest of the Dashboard.** Income categories
flow into one hub, out to category groups and their categories, with whatever is left as
**Saved** — or, when spending outran income, a **From savings** source makes up the difference.
Very small categories fold together so their labels stay readable; the table under it lists every
one, and on a phone the table replaces the chart.

**The cash-flow forecast only counts what repeats, and leans pessimistic.** On the Net Worth
page, each account with a logged balance gets a two-month projection. It starts from that balance
plus every transaction imported since, then adds the account's own recurring charges and
deposits — rent, pay, subscriptions, and fixed transfers too, since those move the balance as surely
as a bill does. Monthly ones land on the same day of the month each time. Everyday spending isn't
guessed at, which makes the projection the optimistic case; the cautious choices go the other way —
a charge that's one cycle late is counted straight away in case it's merely late, while a late
paycheck isn't counted on until it arrives. A checking, savings or cash account heading below zero
gets a warning with the date; a credit card below zero is just a balance owed. The same warning
is in the header's alerts menu on every page — "Checking running low" — and opens the forecast.

**It reminds you when an account's statements fall behind.** Budgets, forecasts and the
low-balance alert are only as current as the newest statement you imported, and statements don't
arrive on their own. The Upload page lists each account with its newest transaction and logged
balance; an account you import into with nothing newer than 35 days is marked **Statement due**,
with **Import into this** to pick it in the form. The same is in the header's alerts menu —
"Store card statement due" — and opens the Upload page with that account selected. Accounts you've
never imported into aren't nagged, and a logged balance that's gone stale is pointed out too.

**The Recurring page audits your subscriptions.** Above the list, a "Worth a look" card picks out
three things from the same charges it lists: a **price that went up** (with what the rise costs a
year, and a button to flag it to cancel), anything **still charging after you flagged it to
cancel** (worth checking the cancellation went through), and **several small plans in one
category** on the same schedule — two or three streaming services, say — with what they add up to.
The last is a prompt to check you use them all, not a claim they're duplicates; bills of $50 or more
are left out of it, so rent and utilities don't count.

**Possible double charges are pointed out, not removed.** The Transactions page flags debits that
look like one purchase taken twice: the same amount at the same merchant in the same account, a
day or two apart. Places you buy the same thing from all the time — the morning coffee — are left
out, so it's the unusual repeat that stands out. **Show these** lists the charges side by side;
**Not a duplicate** stops that group being flagged again. Nothing is deleted: a real double charge
is one to raise with the merchant or your bank. They're in the header's alerts menu too, as "N
possible double charges", which opens Transactions with the review already open.

**Recent changes can be undone.** **Manage → History** lists what's been done to your transactions —
editing one, recategorizing (including a whole merchant from the review queue), deleting,
re-applying keyword rules, importing a statement — newest first, each with **Undo**. Undo puts rows
back exactly as they were, a deleted one with its original id so its tags reattach, and unlearns
what a category correction taught merchant memory. It never overwrites something you've changed
again since: those rows are left alone and counted. Undoing an import removes what it added. A
deleted transaction's receipt can't come back, and the entry says so beforehand. Neither can a
category or an account deleted since: the transaction returns uncategorized, or to the default
account. The newest 200 changes are kept; a reset or a backup restore clears the list. Changes on
the Manage page are there too: adding, renaming, recoloring or deleting a category (a rename or
delete is one entry covering everything it touched — the category's transactions, budget, keyword
rules and memory), setting or removing a budget, adding or deleting a keyword rule, merchant memory
rules (one, forgetting all, an import), and merchant names. Each of those, and re-applying your
rules, also shows "Done — **Undo**" in a note pinned to the bottom of the screen, so the change you
just made can be taken back without scrolling down to History. (Adding a keyword rule that
immediately categorized transactions is the exception: Undo would remove the rule but not those
categories, so it's left to History.) You don't have to go to Manage for the latest one:
recategorizing, editing or deleting on the Transactions page, answering the uncategorized review,
and importing a statement each show "Done — **Undo**" right where you did it.

**Top merchants and the year in review count a chain as one place.** Both group spend by the
same cleaned-up merchant name merchant memory uses, so `WHOLE FOODS MARKET #101` and `#202` are
one row. Clicking a merchant opens Transactions searching for that name — a plain text search, so
a description whose cleanup removed digits from the *middle* of the name can slip past it (naming
the merchant fixes that: a name search finds every description that is that merchant). The
**Year** tab ignores the date filter (the year is the range) but follows the account filter, and
like every other total it declines to add up accounts in different currencies. It says how many
months of the year actually have transactions, because a year imported from March reads very
differently from a full one. Against the year before it compares like for like: only the months
both years have fully imported (saying which, e.g. "Jul–Sep of both years"), so a year to date isn't set
against a full twelve months — spent, income and saved side by side, then the categories that went
up and down. Next to the biggest month it shows the quietest, leaving out a month only partly
imported so far.

**The Dashboard opens with how last month went.** Once a month has ended, a card shows what you
spent against the month before, the category that rose most and the one that fell most, how many
monthly budgets were kept (naming any overspent) and which challenges ended kept or broken. **Look
at October** sets the date filter to that month; × hides the card until the next month ends (per
browser, like the theme). It follows the account filter but not the date filter. It says when its
numbers are shaky: if nothing newer than part-way through the month is imported, or if your
transactions start part-way through the month before. A budget set after the month ended isn't
counted, and neither are weekly or quarterly ones, which don't measure that month.

**Spending challenges are a short promise, checked against what you actually spent.** The
Dashboard's **Challenges** card starts one from today — or from an idea worked out from your last
three months: a no-spend week for what you buy most often in small amounts, halving the biggest
category you buy from regularly, or a fortnight at 85% of your usual. Subscriptions, rent and other
regular charges are never suggested for a category idea. Picking one fills the form in to adjust.
A challenge is *no spending* on a category (or on anything), or *spend under* an amount, for a week,
two weeks, 30 days or the rest of the month. Each shows a
square per day — green with nothing spent, red with spend (amber for a cap's smaller days), grey
still to come — with the streak of clear days, a cap's amount left and whether it's on pace, and
roughly what it saved against your usual: the average daily spend in that scope over the 90 days
before it started, times the days so far, minus what you spent. It's worked out from transactions
every time, so importing a late statement can still break (or keep) one; while the newest
transaction is older than today, the card says so. Any spend over the limit — any at all, for a
no-spend one — marks it **Broken**; finishing within it marks it **Kept**. Starting or deleting one
offers **Undo** right in the card and is in History too, and renaming or deleting a category carries its challenges along, like budgets.
The header's alerts menu mentions them too: a cap that's **over pace** while it runs, and one that
**broke** or was **kept** in the last three days — the kept ones in green, and when that's all there
is, the button shows a green ★ "update" instead of a warning. Each opens the Dashboard at the card.

**Merchants can have a name, and spellings can be merged.** **Manage → Merchant names** lists every
merchant with how often it appears. Give one a name (`AMZN MKTP US` → "Amazon") and top merchants,
the year in review, Recurring, the bills calendar, the cash-flow forecast and the double-charge
review all show it; give several spellings the same name and they're merged — one row in top
merchants and the year review, found together by searching the name, and what merchant memory
learned for one spelling categorizes the others (their own lessons first; if they were taught
differently, the latest correction). Recurring keeps merged spellings as separate series, since
two spellings can be two subscriptions, but shows the name. The section also suggests look-alikes
that start with the same distinctive word (`AMAZON.COM`, `AMAZON MKTP`) — never merged until you say
so, and "Not the same" stops one being offered again. Descriptions are never changed, and a reset
keeps names, as it keeps merchant memory. You don't have to go to Manage to name one: a small ✎ beside a merchant
in the Dashboard's top merchants, a category's page, the Year page, both Recurring tables, the
uncategorized review and the double-charge review renames it on the spot
(a merged group is renamed as a whole), with Undo right there and an entry in History.

**Merchant memory keys on a cleaned-up merchant name.** Store numbers and order references vary
per visit (`WHOLE FOODS MARKET #123`, `AMAZON.COM*AB123`), so they're stripped before matching.
That means one entry covers every branch of a chain. The same cleanup is shared with recurring
detection, so both agree on what counts as one merchant.

**Merchant memory exports to a CSV you can edit and import back.** The file has one row per
rule — merchant, category, and amount range, with a blank upper limit meaning "no limit" — so it
can carry what this instance has learned to another one, or be cleaned up in a spreadsheet.
Importing **merges** by default: rules the file doesn't mention are kept, and a rule for the same
merchant and amount range is overwritten by the file's. **Replace** instead leaves memory holding
exactly what the file does. Either way it's all or nothing — one bad row (an unknown category, a
backwards range, a duplicate) rejects the whole file with every problem listed by line number, so
memory is never left half-updated. Category names match regardless of case, and a category that
doesn't exist here has to be created first rather than being made up on the fly.

**Categorization and forecasts are rules and arithmetic, not a model.** Earlier versions sent
unknown merchants and the monthly figures to Claude. That needed an API key, sent transaction
descriptions to an outside service, cost money per import, and could answer differently twice. Now
the built-in keyword rules (`RuleBasedCategorizer`) and the forecast (`ForecastService`) run in the
app, give the same answer for the same input, and work offline. The trade-off is that the rules
only know common merchants: an unfamiliar one is left uncategorized rather than guessed at, and the
fix is the one that always mattered most — categorize it once and merchant memory handles it from
then on. Categories set by the rules are labelled `rule`, ones from memory `cache`; transactions
the model categorized before the switch keep their `ai` label. Rule matches are not copied into
memory, so improving a rule improves every later import instead of being frozen by an old copy.

**One merchant can map to two categories, split by amount.** Descriptions that differ already
sort themselves out — `AMAZON PRIME` and `AMAZON.COM` normalise to separate keys and always
could. The case that needed solving is a merchant whose description never varies whatever you
bought: a £9.99 subscription and a £60 order both arriving as `AMAZON.COM`, where the amount is
the only signal left.

So a memory entry can carry an amount range. A rule for £0–15 beats the merchant's general
category, because it says more about that particular transaction. Bounds are inclusive at the
bottom and exclusive at the top, so adjacent ranges meet without overlapping and £15.00 belongs
to exactly one of them. Correcting a transaction still writes a plain entry covering every
amount — correcting one charge says nothing about which amounts you meant. Ranges are set
explicitly in **Manage → Merchant memory**, which is also where you can forget any entry.

**It installs like an app, but keeps no data on the device.** A web app manifest, icons and a
small service worker (`client/public/sw.js`) make it installable — from the header's **Install
app** button where the browser offers one (Chrome, Edge), or Share → **Add to Home Screen** on an
iPhone. The worker caches only the app shell: the page (fetched from the network first, so a new
version shows up on the next load) and the content-hashed build files. Only the first page's code
loads up front; the other pages follow in the background once the app is idle, so every tab still
opens offline. It never touches `/api`, so
nothing private sits in the browser's cache and there's no stale data to show; opened with the
server out of reach, the app says so and offers **Try again** rather than a login screen that
can't work. Installing needs HTTPS (or `localhost`), which the VM guide's Caddy provides. The
icons are drawn by `client/scripts/generate-icons.mjs` — no image library — from the same
geometry as `favicon.svg`.

**Light/dark theme follows the OS by default, with a manual override saved per browser.** The
header's theme picker (System / Light / Dark) writes to `localStorage`, and an inline script in
`index.html` applies it before React ever loads, so there's no flash of the wrong theme on the
way in. Picking "System" clears the saved value entirely rather than storing the word "system" —
its *absence* is what "follow the OS" means, so a later change to the OS setting is picked up on
the next load with nothing to update. Both localStorage and Tailwind's `dark:` variant are
rewired to key off a `.dark` class on `<html>` instead of `prefers-color-scheme` directly, which
is what makes an explicit choice able to override the OS setting at all. A browser with storage
disabled (private mode, some sandboxes) still gets a working toggle for that page load — it just
won't be remembered next time.

---

## Development

```bash
# Backend: build and run all tests
cd server-springboot && ./mvnw verify

# Frontend: lint, type-check, build
cd client && npm run lint && npm run build

# The deployable artifact, as CI builds it
docker build -t spending-analyzer .
```

**Tests (971).** Most cover pure logic and run in milliseconds: the duplicate counting rules, the
file-parsing edge cases, merchant name cleanup, and recurring detection — including the negative
cases that keep groceries and coffee *out* of the recurring list. A smoke test boots the whole
application with no configuration at all, which is how CI runs it, and catches broken wiring or a failed
migration that a compile-only check would miss.

**CI.** Every push and pull request runs on GitHub Actions: the client, the server, and the Docker
image — built natively twice, on an x86 runner and on GitHub's Arm runner. Client, server and the
x86 image are required to merge. Each image job doesn't just build — it starts the container and
checks that the packaged frontend responds, that an unauthenticated caller is refused, and that it
exits rather than starting without a password (one shared action, so both architectures face the
same checks). On `main` each job pushes the image it just tested, and a final job joins the two into
one multi-arch `latest`, so nothing reaches the registry unproven.

**Security scanning.** CodeQL analyses the Java and the TypeScript on every change, and again
weekly — new queries ship over time, so a scheduled run finds problems in code nobody has touched.
Results land in the repository's Security tab. It is not a required check: a scanner's opinion is
worth reading, not worth blocking a merge on.

**Dependencies.** Dependabot checks npm, Maven, the base images, and the CI actions weekly. Small
updates are grouped into one pull request; major ones arrive separately so they get a proper look.
One thing it can't see: the Node version in the `frontend` profile is a Maven property, not a
dependency, so that line is bumped by hand.

---

## How this was built

Roughly in order:

1. **The app itself** — Spring Boot backend and React frontend: import, AI categorization,
   dashboard, and predictions.
2. **Published to GitHub**, with build output, the database file, and `.env` kept out of version
   control.
3. **CI on GitHub Actions**, plus a smoke test that boots the app — because a build that only
   compiles proves very little. It earned its keep almost immediately.
4. **Dependabot**, along with vulnerability alerts and automated security fixes.
5. **Accounts, custom categories, recurring detection, and duplicate detection** — with Flyway
   introduced first, since the previous setup could create tables but not alter them, so no schema
   change would have reached an existing database.
6. **Spring Boot 4 upgrade**, which moved Jackson 2 → 3 and needed Flyway's auto-configuration
   module added. Both problems only appeared at runtime; the code compiled cleanly throughout.
7. **Merchant memory**, so repeat imports mostly skip the AI entirely.
8. **Branch protection on `main`**, so the CI in step 3 actually enforces something.
9. **One deployable artifact** — the frontend packaged into the jar and a Docker image, with CI
   starting the container and probing it rather than trusting a successful build.
10. **Off the API** — categorization and forecasts moved from Claude to built-in rules and
    statistics, so the app needs no key and sends nothing anywhere.

---

## Working on it

`main` is protected. You can't push to it directly — changes go through a pull request, and the
required CI jobs have to pass before it can merge. A branch also has to be up to date with `main`
before merging, which stops two separately-green changes from being combined untested.

```bash
git checkout -b my-change
# ... make changes, then:
git push -u origin my-change
gh pr create --base main
```

If you ever genuinely need to bypass this, turn protection off in
**Settings → Branches**, do what you need, and turn it back on.

---

## Next improvements

The running to-do list, roughly in the order worth tackling. Updated as things get done.

Nothing open right now — see Done below.

### Done

- ~~Statements the way banks write them~~ — day-first dates, currency symbols, `CR`/`DR` marks,
  European decimals, Excel dates and formulas, and files that aren't UTF-8 are read as the bank
  meant them; the import summary says how many rows it couldn't read. Earlier imports whose dates
  show they were read the wrong way around are put right on the next start
- ~~Repayment history~~ — Manage → Repayments lists every payment recorded as money paid back, settled
  splits included, each with Undo; one that covered several splits is one entry, undone whole
- ~~Settle up by person~~ — someone named in two or more open splits gets a row on the Owed card
  ("Sam · $41.09 on 2 splits"): mark them all paid back, or pick the one payment that covered them,
  spread over the splits oldest first
- ~~Owed nudges in alerts~~ — a split nobody has paid toward for 30 days shows in the header's
  alerts ("$45 still owed on TRATTORIA ROMA · Nothing for 5 weeks"), opening the Owed card
- ~~Who owes you~~ — "Owed to you" on the Dashboard lists split charges with money still to come
  back; mark one paid back (in full or part), or pick the Zelle/Venmo it came as -- which then
  isn't counted as income. Rows show what's still owed and what a credit repaid
- ~~Refund matching~~ — a refund from a merchant you bought from is offered as a refund of that
  purchase; pairing takes it off the purchase in every total and out of income (Manage → Refunds to undo).
  The import summary offers "Review refunds" too, and a paired refund leaves the uncategorized review
- ~~Notes on transactions~~ — a note of your own on any transaction ("returned the shoes"), shown
  under its description and found by the search box; in History with Undo, backups and CSV export.
  Also shown on a category's latest transactions and on unusual charges, and editable in the Edit row
- ~~Rename in more places~~ — the ✎ is also on a category's top merchants, the uncategorized review
  and the double-charge review
- ~~Search by amount~~ — the Transactions search box finds charges by amount too: `42.50`,
  `>200`, `<20` or `10-50`, in exports and saved presets as well
- ~~Year page like for like~~ — the Year page compares against last year over the months both
  years have, with spent, income and saved side by side, and names the quietest month
- ~~Challenge templates~~ — the challenge form suggests ready-made challenges from your last three
  months of spending, leaving out subscriptions and other regular charges
- ~~Monthly summary~~ — "How October went" at the top of the Dashboard: total against the month
  before, biggest changes, budgets and challenges kept, and a warning when the data is thin
- ~~Undo on the Dashboard~~ — starting or deleting a challenge offers Undo right in the card
- ~~Rename from where you see it~~ — a ✎ beside merchants on top merchants, the Year page and
  Recurring names them in place, with Undo beside it
- ~~Challenges in alerts~~ — a cap over pace, or a challenge broken or kept in the last three days,
  shows in the header's alerts menu (kept in green) and opens the Challenges card
- ~~Smaller app download~~ — every page but Upload loads on demand (and in the background once
  the app is idle), so the first load is about a third of the size; the service worker keeps them all
- ~~Spending challenges~~ — no-spend or spend-under challenges for a category or everything, tracked
  day by day on the Dashboard with a streak, pace and what they saved against your usual
- ~~Undo on Manage~~ — a change on the Manage page shows "Done — Undo" in a toast at the bottom of
  the screen, like the Transactions page
- ~~More actions in History~~ — category, budget, keyword-rule, merchant-memory and merchant-name
  changes on the Manage page are recorded in History with Undo, a category rename or delete as one entry
- ~~Merchant rename / merge~~ — Manage → Merchant names gives merchants a friendly name and merges
  look-alike spellings, used by top merchants, the year review, recurring, search and categorization
- ~~Double charges in alerts~~ — possible double charges show in the header's alerts menu and open
  the review on the Transactions page
- ~~Undo where you act~~ — the Transactions page, the uncategorized review and the import summary
  offer Undo for the change just made, without going to Manage → History
- ~~Change history & undo~~ — Manage → History lists recent edits, recategorizing, deletes,
  re-applied rules and imports, each with Undo that never overwrites a newer change
- ~~Double-charge detector~~ — likely duplicate charges (same merchant and amount, a day or two
  apart, not a habit) are flagged on the Transactions page, with "Not a duplicate" to dismiss
- ~~Subscription audit~~ — the Recurring page flags price rises, charges still coming after a
  cancel flag, and several small plans in one category, each with what's at stake a year
- ~~Combined header alerts~~ — over budget, running low and statements due share one "⚠ N alerts"
  button with a dropdown, red when anything is serious, instead of a badge each
- ~~Statement reminders~~ — the Upload page shows how current each account is, marks a statement
  due after 35 days with nothing newer, and a header badge points at the account that's behind
- ~~Low-balance header alert~~ — a header badge, like the over-budget one, when the cash-flow
  forecast has a checking, savings or cash account going below zero; it opens the forecast
- ~~Clearer import summary~~ — after an upload the category counts cover just that file's rows
  (earlier rows categorized in passing are mentioned separately), and likely transfers involving
  the file are pointed out with a button that opens the transfer review
- ~~Cash-flow forecast~~ — each account's balance projected 60 days ahead on the Net Worth page,
  from its latest logged balance and its recurring money in and out, with a warning before a
  checking, savings or cash account goes below zero
- ~~OFX/QFX import~~ — the Quicken/Money/QuickBooks downloads banks offer import directly, and
  re-imports are matched on the bank's own transaction IDs before falling back to the count check
- ~~Installable app~~ — a manifest, icons and a shell-only service worker: add it to a phone's
  home screen (or install it on a desktop) and it opens like an app; offline or with the server
  down it says so instead of showing a login screen
- ~~Transfer matching~~ — money moved between your own accounts (same amount out of one, into
  another, within three days) is suggested on the Transactions page; confirming moves both halves
  to Transfer so neither counts as spending or income, with undo under Manage → Transfers
- ~~Money flow diagram~~ — a Sankey on the Dashboard from income categories, through category
  groups, to categories and savings; follows the account and date filters, table on phones
- ~~Category drill-down~~ — click a bar in the Dashboard's category chart (or pick from the list
  under it) for that category's page: total and share, month-by-month trend with its budget line,
  change vs. the period before, where the money goes, and the latest transactions
- ~~Bill calendar~~ — upcoming recurring charges appear on the spending calendar as markers on their
  expected dates (weekly ones every week), with a list of the next 30 days' bills underneath
- ~~Net worth CSV export~~ — download net worth over time and every logged account balance from the
  Net Worth page, matching the other exports
- ~~Spending calendar~~ — a month grid on the Dashboard shading each day by how much was spent,
  with the average per weekday underneath; click a day to see its transactions
- ~~AWS deployment~~ — the VM guide (now `deploy/server`) covers the AWS Free plan on an EC2
  t4g.micro alongside Oracle; `setup.sh` adds swap on 1 GB machines and only touches the firewall
  where the image blocks ports
- ~~Re-apply rules to past transactions~~ — after adding, changing or removing a keyword rule,
  re-check the transactions a rule categorized earlier: preview what would move, then apply.
  Categories you or merchant memory set are never touched
- ~~Phone-friendly transactions~~ — on a phone each transaction is a stacked card (description and
  amount, date and account, category, tags, actions) instead of a table that scrolls sideways
- ~~Custom keyword rules~~ — your own "description contains X → category" rules on the Manage page,
  checked after merchant memory and before the built-in rules, with a preview of what a keyword
  matches before you save it; a new rule fills in matching uncategorized transactions right away
- ~~Uncategorized review queue~~ — whatever categorization couldn't place is grouped by merchant on
  the Transactions page (and offered straight after an upload); one choice categorizes the whole
  group and is remembered for every later import
- ~~Free deployment~~ — a step-by-step Oracle Cloud Always Free setup with automatic HTTPS, an
  arm64 image alongside x86, a proxy-aware login lockout, and nightly backups to your PC
- ~~In-app categorization and forecasts~~ — categorization and the spending forecast run on built-in
  rules and statistics instead of the Claude API: no API key, no external calls, same answer every
  time; unfamiliar merchants are left for you to categorize once
- ~~Year in review~~ — a Year tab summarises any calendar year: income, spend, savings rate, a
  month-by-month chart, top categories and merchants, the biggest month, and what changed per
  category against the year before
- ~~Top merchants~~ — a Dashboard card ranks where the money went by merchant, with visit count,
  average spend and last visit, and opens a merchant's transactions in one click
- ~~Merchant memory export/import~~ — download learned merchant rules as CSV and load them back,
  merging with or replacing what's remembered, to move them between instances or bulk-edit them
- ~~Apply funding plan~~ — one click fills the split-contribution form with the funding plan's
  suggested amounts, to adjust and log as this month's contributions
- ~~Goal funding suggestions~~ — the Goals page suggests a monthly contribution for each open goal:
  enough to hit each deadline, with any surplus left over shared among goals without one, and a
  clear shortfall figure when your average surplus can't cover it all
- ~~CSV column mapping override~~ — when an unusual statement's columns can't be auto-detected,
  the upload asks you to match them by hand instead of just refusing the file
- ~~Net worth target~~ — set a target net worth, optionally by a date, and see whether the
  current trend gets you there — "on track" / "behind pace", the same framing a savings goal uses
- ~~Net worth forecast~~ — the Net Worth page projects a trend line 1/3/6 months out from your
  logged balance history, computed in code so it works without an API key
- ~~Receipt attachments~~ — attach a receipt image or PDF to a transaction, viewable and
  removable from the transaction list; stored in the same database and included in backups
- ~~Budget vs. income overview~~ — a dashboard card compares total budgeted spend against actual
  and average recurring income for the same month, so it's visible at a glance whether budgets
  add up to less than what comes in
- ~~Manual light/dark theme toggle~~ — a System/Light/Dark picker in the header overrides the
  OS setting, saved per browser, with no flash of the wrong theme on load
- ~~Category colors~~ — each category can carry a display color, used consistently across the
  dashboard's category chart, budgets, and the transaction list
- ~~Weekly/quarterly budgets~~ — a budget's period can be weekly or quarterly instead of monthly,
  for a grocery allowance or a quarterly premium; auto-increase and rollover stay monthly-only
- ~~Recurring price-change alerts~~ — a recurring charge's latest amount is compared to what it
  used to cost; a shift past a small noise threshold is flagged right next to the merchant
- ~~Bill due-date countdown~~ — the Recurring page shows how many days until (or past) each
  charge's next expected date, badged red once it's overdue
- ~~Multi-goal contribution split~~ — log one contribution and divide it across several savings
  goals at once by percentage or fixed amount, instead of recording each goal separately
- ~~Envelope/rollover budgets~~ — unused budget from a month carries into the next month's limit
  (or overspend eats into it), so a category that comes in under target has more room next month
- ~~Recurring income tracking~~ — regular deposits (paychecks and the like) are detected the same
  way recurring charges are, with average-per-month income shown alongside what actually came in
- ~~Shared/split transactions~~ — mark a transaction as split between people and only your share
  counts toward totals, budgets, and exports; a free-text note records who owes what
- ~~Custom date-range comparison~~ — the dashboard's comparison card can compare the active
  range against any independently-chosen range instead of only the auto-derived previous period
- ~~Category groups~~ — roll several categories up under one label (e.g. "Food" over Groceries
  and Dining & Coffee) for a coarser view on the dashboard and in the categories CSV export
- ~~Scheduled/recurring budgets~~ — a budget can auto-increase by a fixed amount or a percentage
  every month, quarter, or year, so a target set once keeps pace without a manual bump each time
- ~~Saved filter presets~~ — save the Transactions page's current category, tag, search, account,
  and date range under a name, then reapply all of them in one click from a chip on the same page
- ~~Bulk transaction actions~~ — select several transactions on the Transactions page to
  categorize, tag, or delete them together, instead of one row at a time
- ~~Net worth tracking~~ — log each account's balance whenever you check it, and see the total
  (and its history) across every active account. Manual, not derived from transactions — this app
  has no way to know an account's actual balance from categorized spend alone
- ~~Spending anomaly alerts~~ — a transaction well above its category's usual amount (a $400
  grocery run against an $80 typical one) shows on the dashboard, with how many times over typical
  it came to
- ~~Goal pace projection~~ — each goal shows "on track" or "behind pace" against its target date,
  and the date it'd be reached at the average rate saved since the first contribution
- ~~Full-text search~~ — a search box on Transactions matches anywhere in the description,
  case-insensitively, and combines with the category/tag/account/date filters already there
- ~~Transaction tags~~ — free-form labels alongside a transaction's single category, for
  filtering that cuts across categories ("business trip", "reimbursable"). Set from Transactions,
  filtered from the same page, listed and forgotten from Manage
- ~~Savings goals~~ — a target amount, and optionally a date to reach it by. Progress comes from
  contributions logged by hand, since this app tracks categorized spending rather than account
  balances and has no automatic way to know how much has actually been saved
- ~~Full data export/import~~ — one JSON file covers accounts, transactions, categories, budgets,
  merchant memory, and recurring overrides, for backing up or moving to a new instance. Importing
  is a restore, not a merge — it replaces everything currently in this instance with the file
- ~~Recurring-detection actions~~ — flag a subscription "cancel" as a reminder until the charges
  actually stop, or mark it "not recurring" to hide a coincidentally regular pattern for good.
  Set from Recurring, listed and cleared from Manage
- ~~Budget alerts~~ — a blown budget now shows as a badge in the header, visible from every tab
  rather than only when the Dashboard happens to be open. Clicking it jumps to the Dashboard
- ~~Multi-currency support~~ — each account now has its own currency. "All accounts" refuses to
  sum two currencies together; it shows one section per currency instead, and budgets, the AI
  forecast, and the period comparison all ask you to pick a single account
- ~~Period-over-period comparison~~ — the dashboard shows the active range against the
  equal-length period immediately before it, per category, whatever preset produced the range
- ~~Login rate limiting~~ — the shared password locks a caller out after too many consecutive
  wrong guesses, tracked per caller address rather than globally
- ~~Predictions ignored which account was selected~~ — the cache was one global row; switching
  accounts after generating a forecast kept showing the previous account's numbers with nothing
  to say so. Now keyed by account id, so each account keeps its own
- ~~Predictions per date range~~ — full history was always the deliberate design, not a bug;
  what was missing was saying so. The dashboard's stat tile and forecast cards now both say
  "full history" outright, so a filtered view can't quietly look like it disagrees with them
- ~~Smarter merchant memory~~ — a merchant can map to different categories by amount range
- ~~Export the forecast~~ — predictions and recommendations as CSV, alongside the spend exports
- ~~Publish the image~~ — every merge to `main` pushes to GHCR, tagged `latest` and by commit
- ~~Authentication~~ — one shared password, session cookie, CSRF; the image will not start without it
- ~~CodeQL~~ — security scanning of the Java and the TypeScript, on every change and weekly
- ~~Budgets~~ — a monthly target per category, tracked on the dashboard
- ~~CSV export~~ — transactions, category totals and monthly totals, honouring the active filters
- ~~Deployable as one thing~~ — frontend packaged into the jar, Docker image, CI builds and boots it
- ~~Date range filtering~~ — presets and a custom window across dashboard, transactions, recurring
- ~~Edit and delete transactions~~
- ~~Branch protection on `main`~~ — required CI checks, enforced for admins
- ~~Merchant memory~~ — repeat imports skip the AI
- ~~Accounts, custom categories, recurring detection, duplicate detection~~
- ~~CI on GitHub Actions~~ and ~~Dependabot~~
