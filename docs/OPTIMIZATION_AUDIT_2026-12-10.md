# ThunBudget — Optimization and Reliability Audit

**Date:** 2026-12-10  
**Verified baseline:** ThunBudget Analytics 1.3.102, versionCode 115, GitHub Actions run #1499  
**Baseline commit:** `39b74218c0371ae1595623d04f1fcfe46d7c0a42`  
**Working branch:** `feature/optimization-audit-2026-12-10`

## Scope and evidence

This is a static source audit and a plan for measurement. It is not a benchmark and does not claim that a suspected bottleneck has already caused visible lag on Pixel 8. No financial formulas, Room schema, user data, release signing settings, or UI behavior were changed for this audit.

The baseline was verified against the successful Actions run #1499 on the exact commit above. The feature branch is intentionally kept separate from the stale/diverged `main` branch. Do not merge or rebase it without an explicit decision.

## Confirmed architecture

- Android-first, offline-first application using Kotlin and Jetpack Compose.
- Room is the selected local financial data source after the verified startup migration.
- Monetary amounts in Room are stored as integer kopecks (`Long`).
- The main screen uses a single `BudgetScreenDataSnapshot` read contract.
- Room backup/restore, Undo, and corruption recovery are implemented with integration tests.
- Banking notifications are captured by `NotificationListenerService`, parsed locally, and queued for review separately from the actual income/expense ledger.
- Voice text interpretation has local parser and date/amount utilities with unit coverage.
- CSV/XLSX/OFX statement parsing, preview, duplicate classification, and Room write path are already present. They remain a secondary reconciliation/import channel, not the daily entry method.

## Findings — performance and reliability

### OPT-001 — Full financial snapshot is loaded on startup and foreground return

**Evidence**
- `BudgetScreenDataSource.load()` returns all expenses, income entries, categories, plans, recurring payments, flexible periods, and redistribution rows.
- `RoomBudgetRepository.readSnapshotFromDaos()` calls `getAll()` for the financial tables.
- `MainActivity.refreshScreenData` loads this full snapshot on initial readiness and again from the activity `ON_RESUME` observer.

**Risk**
Read and mapping cost grows with the complete transaction history. The same read model is appropriate for correctness but may become expensive as the ledger grows.

**Action**
Measure cold start, foreground return, Room query time, mapping time, memory, and UI-ready time using synthetic ledgers of 100, 1,000, 5,000, and 10,000 operations. Only then consider summary queries, incremental reads, or screen-specific projections. Preserve a single financial source of truth and exact totals.

**Priority:** P1 — benchmark first; no formula changes.

### OPT-002 — A Room write performs full before/after snapshots and a verified backup

**Evidence**
- `RoomBudgetRepositoryProvider.withWriteRepository` reads a full snapshot before the action and another full snapshot after it to detect changes.
- On changed data it stores an Undo snapshot and calls `RoomAutomaticBackupWriter.save`.
- The backup writer exports a verified Room snapshot and rotates six automatic backups.

**Risk**
A small operation edit can trigger multiple full-table reads and a full archive serialization. This is a deliberate safety design, so removing it without replacement would weaken Undo and recovery guarantees.

**Action**
Benchmark common writes (add expense, edit expense, delete expense, confirm recurring payment, category update) at several ledger sizes. Record transaction time separately from Undo snapshot time and automatic backup time. Any future optimization must retain atomicity, rollback, six-copy rotation, and the guarantee that backup failure does not falsely report a committed write as failed.

**Priority:** P1 — benchmark first; safety behavior is non-negotiable.

### OPT-003 — Forecast backtesting may be a repeated CPU hotspot

**Evidence**
- `BudgetForecastBacktester` evaluates up to 24 completed reporting periods.
- For each target period it filters the training history, calls `BudgetForecastCalculator.calculate`, filters target actuals, then aggregates actuals by category.
- The main screen contains two backtest call sites: one for redistribution inputs and one for the displayed forecast.
- The forecast calculator filters valid expense rows and groups history by iterating expense rows and requested categories.

**Risk**
The work scales with history size, category count, and evaluated periods. Similar inputs may be evaluated independently by the redistribution and forecast paths.

**Action**
Measure each backtest call independently and compare its inputs. If results are equivalent, share a memoized result keyed by the exact history revision, categories, date, and reporting-period settings. Otherwise optimize aggregation in a pure calculation layer and keep all current outputs and boundary rules unchanged. Add regression tests before refactoring.

**Priority:** P1 — measure and prove duplicate work before changing code.

### OPT-003A — CI synthetic performance measurements and duplicate backtest removal

**CI evidence**
Instrumentation test `RoomFinancialReadPerformanceBaselineTest` passed on the GitHub Actions AOSP Android 15 emulator. It uses synthetic data only and reports median timings after warm-up:

| Synthetic expense rows | Full Room domain snapshot | One rolling-origin backtest | One forecast calculation |
|---:|---:|---:|
| 100 | 2.25 ms | 125.32 ms | 3.85 ms |
| 1,000 | 8.96 ms | 375.19 ms | 12.66 ms |
| 5,000 | 32.17 ms | 1,415.10 ms | 51.73 ms |
| 10,000 | 52.59 ms | 2,680.93 ms | 103.47 ms |

At 10,000 synthetic rows, the forecast backtest was about 42 times the duration of a full Room domain snapshot in this emulator test. These are CI emulator measurements, not Pixel 8 timings. They are directional evidence, not release performance targets.

**Additional source finding**
The overview independently executed two memoized backtests with identical history filtering, categories, as-of date, and reporting-period settings: one for budget redistribution and one for the forecast card.

**Change made**
The forecast card now reuses the already-calculated redistribution backtest and the same forecast-row input. This removes one complete rolling-origin evaluation from each relevant overview refresh without changing forecast formulas, calibration, reporting dates, or financial writes.

**Next validation**
CI run #1502 must pass. Then compare the same synthetic benchmark against this revision and perform a Pixel 8 cold-start/foreground-return check.

### OPT-003B — Forecast backtesting was executed synchronously during Compose composition

**Evidence**
- The main screen originally invoked `BudgetForecastBacktester.evaluate(...)` from a `remember { ... }` calculation. The synthetic 10,000-row CI measurement was approximately 2.56 seconds per backtest on the AOSP emulator.
- Compose executes a `remember` calculation as part of composition, so a long backtest could block the UI thread.
- Automatic redistribution depends on the proposal built from the forecast calibration.

**Change made**
The backtest now runs in `Dispatchers.Default` from `LaunchedEffect`. Automatic redistribution is gated until the current input set has a completed backtest. A failed calculation leaves automatic redistribution paused rather than applying a proposal using an incomplete calibration.

**Validation**
CI run for this revision compiles and exercises the app and performance instrumentation. Manual Pixel 8 responsiveness and automatic-redistribution behavior still require device acceptance.

**Priority:** P1 — implemented; CI and device verification pending.

### OPT-003C — Backtest completion is now bound to the exact input snapshot

**Change made**
The completed backtest result carries a value key containing the exact forecast rows, categories, as-of date, and reporting-period boundary settings. The UI only exposes the calibration as ready when the stored result key equals the current key. Automatic redistribution remains blocked for any mismatched or failed calculation. This closes the short recomposition window in which a previous completed backtest could otherwise still be considered ready after financial inputs changed.

**Priority:** P1 — implemented; CI and Pixel 8 verification pending.

### OPT-004A — Notification queue benchmark added

A synthetic Android instrumentation benchmark is added for 100, 500, 1,000, 2,500, and 5,000 serialized queue records. It measures load and enqueue independently and seeds the current V3 persistence format directly so fixture creation does not contaminate the measured path. It does not modify queue storage or retention behavior.

**CI run #1506 baseline (before the queue optimization)**

The synthetic Android 15 emulator benchmark completed successfully. Median timings:

| Queue records | Load | Enqueue |
|---:|---:|---:|
| 100 | 13.72 ms | 16.24 ms |
| 500 | 104.04 ms | 131.55 ms |
| 1,000 | 374.80 ms | 408.14 ms |
| 2,500 | 2,215.12 ms | 2,305.58 ms |
| 5,000 | 8,724.09 ms | 8,901.93 ms |

The benchmark uses synthetic T-Bank purchase entries. These are CI emulator measurements, not Pixel 8 timings. Unit reports contained 695 passing tests and the Android emulator instrumentation suite contained 70 passing tests, with no failures or skips; the signed release artifact and signature verification also succeeded.

**CI run #1508 after OPT-004B** completed with the following queue medians:

| Queue records | Load | Enqueue |
|---:|---:|---:|
| 100 | 8.41 ms | 14.82 ms |
| 500 | 24.03 ms | 55.59 ms |
| 1,000 | 45.76 ms | 92.73 ms |
| 2,500 | 96.43 ms | 220.68 ms |
| 5,000 | 172.79 ms | 409.93 ms |

Compared with the #1506 pre-optimization baseline, 5,000-row load time is 98.0% lower and enqueue time is 95.4% lower. This measures the synthetic T-Bank purchase workload only; it is not a physical-device result.

**CI run #1509 after the Sber enqueue fast-path change** completed successfully. The queue benchmark medians were:

| Queue records | Load | Enqueue |
|---:|---:|---:|
| 100 | 8.43 ms | 10.90 ms |
| 500 | 18.20 ms | 38.15 ms |
| 1,000 | 33.73 ms | 70.57 ms |
| 2,500 | 72.17 ms | 155.96 ms |
| 5,000 | 126.28 ms | 294.90 ms |

At 5,000 synthetic rows, queue load is about 69 times faster and enqueue about 30 times faster than the #1506 pre-optimization baseline. These are AOSP Android 15 emulator figures, not Pixel 8 timings. Run #1509 passed 695 unit tests and 70 Android instrumentation tests; signed Release APK assembly and signature verification passed.

### OPT-004B — Restrict historical Sber coalescing to eligible transfer fingerprints

**Evidence**
The previous coalescer put every queue row into a group and scanned existing groups for every candidate. Ordinary purchases and notifications from other banks could never match the Sber-only transfer predicate, but still participated in the growing scan. This produced near-quadratic work even when no Sber redeliveries were present.

**Change made**
The coalescer now separates ineligible rows from Sber transfers and creates a key containing every field used by the former equality predicate, including amount, direction, currency, category, bank reference, review reasons, counterparty, user edits, imported ledger link, and normalized source payload. It only compares records within an exact-key bucket and tracks the latest still-open 5-second group. Non-Sber rows and non-transfer events pass through unchanged. The winner rule remains the same: stronger reviewed/imported status takes precedence, with the older observation winning ties.

A regression test covers two identical Sber transfers outside one another's 5-second window followed by a re-delivery inside the newer window. Existing tests for changed balances, user-edited rows, and reviewed-state preservation remain in place.

**Follow-up micro-optimization**

The enqueue path now avoids scanning the full queue for Sber-only semantic duplicates unless the incoming source is a supported Sber package and the parsed operation is a transfer with a valid amount. The Sber transfer operation set is shared rather than rebuilt at each predicate check. This leaves stable-identity duplicate handling unchanged and keeps the Sber semantic path active for eligible events.

**Next validation**
Run the full CI workflow, verify the existing Sber duplicate/review/edit tests, and compare the same 100-to-5,000-row queue benchmark. Any observed improvement is still an emulator result; the Pixel 8 and installed bank-notification acceptance checks remain outstanding.

### OPT-004C — Reuse one process-local queue snapshot between notification callbacks and UI refreshes

**Evidence**
- `NotificationReviewQueueRepositoryProvider` supplies the same repository instance to `TBankNotificationListenerService` and `MainActivity`.
- Before this change, each `loadAll()` decoded every Base64 row, repaired Sber redeliveries, and sorted the full history again, even when the process had not changed the queue.
- Stable duplicate detection also scanned the entire loaded list for every incoming notification.

**Change made**
- Cache the sorted decoded snapshot in the shared repository instance.
- Build a stable-identity index from that snapshot, preserving the previous oldest-first duplicate selection behavior.
- Refresh the in-memory snapshot and index only after a successful durable `NotificationQueueStore.write`.
- On persistence failure, keep the last committed snapshot; failed edits/import transitions are never exposed as saved.
- If an initial Sber coalescing repair cannot be persisted, do not cache the unrepaired snapshot, so a later read retries the repair.
- Process restart naturally discards the cache and reloads the durable SharedPreferences value.

**Safety boundary**
- No pending row is dropped, no resolved row is pruned, and no notification identity or review status is changed.
- SharedPreferences remains the durable source of truth. This is a process-local read/index optimization, not a replacement for a future Room-backed queue if long-term storage volume requires it.
- Android instrumentation now measures cold loads/enqueues separately from warm repeated loads/enqueues.

**CI run #1556 after the process-local cache and stable-identity index**
- All Unit tests passed; Room schema and compilation checks passed; 70 Android instrumentation tests passed (0 failures, 0 skipped); the signed Release APK and signature verification passed.
- AOSP Android 15 emulator benchmark medians:

| Rows | Cold load | Cold enqueue | Warm load | Warm enqueue |
|---:|---:|---:|---:|---:|
| 100 | 7.06 ms | 15.34 ms | 0.00 ms | 5.74 ms |
| 500 | 21.40 ms | 40.32 ms | 0.00 ms | 20.76 ms |
| 1,000 | 36.22 ms | 69.01 ms | 0.00 ms | 35.59 ms |
| 2,500 | 81.36 ms | 155.33 ms | 0.00 ms | 85.79 ms |
| 5,000 | 150.24 ms | 293.13 ms | 0.00 ms | 157.59 ms |

Warm reads round to 0.00 ms at the benchmark's two-decimal precision; they return the in-memory snapshot without a second SharedPreferences read. These remain emulator measurements, not Pixel 8 timings.

**Next validation**
Verify failed persistence, stable-identity duplicate replay, Sber redelivery coalescing, manual edits, and imported/rejected states remain unchanged. Then profile the queue on the Pixel 8 during Stage 1 acceptance.

### BANK-003 — Universal Russian bank notification parsing

**Architecture finding**
The notification listener is already source-agnostic in its default mode. \`BankNotificationSourceSettingsStore\` defaults to \`ALL_APPLICATIONS\`; all nonblank package names resolve to \`GenericBankNotificationSourceAdapter\` unless an exact T-Bank or Sber adapter applies. The selected-app allowlist is opt-in. The main coverage gap is semantic: the shared classifier and amount/merchant parsers understood a narrower set of words and message layouts than appear in community-maintained bank message formats.

**External corpus review**
The public \`zenmoney/sms-formats\` repository describes a community-maintained collection of bank SMS senders and regex formats, with example messages and CI validation of regex groups and examples. A tree review found 270 Russian bank/family directories, including historic or inactive entities, and 1,093 SMS format files across a sample of 20 major banks. This is an SMS corpus, not a catalog of Android push layouts and not proof that any given bank exposes those strings through \`NotificationListenerService\`. Its root has no explicit license file in the inspected tree, so this project does not copy its regexes or raw examples. It is used only to identify general format families for independently authored, synthetic tests.

Common variations observed across the sample include Romanized Russian operation terms, \`RUR\` as a currency spelling, amount-first lines, merchant-before-operation clauses, and separate available-balance/date fields.

**Change made**
The generic parser now recognizes common Russian and Romanized terms for purchases/debits, incoming top-ups, explicit outgoing transfers, cash withdrawals/deposits, refunds and reversals. It accepts \`RUR\` as a spelling of RUB, handles a plus-signed amount only after an incoming operation has already been classified, and adds conservative extraction for amount-first and delimited merchant layouts. Bank counterparty cues and diagnostic-source markers were broadened for additional Russian institutions. No per-bank package allowlist was introduced.

**Safety boundaries**
- A bare amount or ambiguous generic word such as \`Perevod\` is not enough to create an income or expense.
- Refunds and reversals remain \`REVIEW\`; internal transfers remain separate from income/expense.
- Amounts in non-RUB currencies are not converted or treated as RUB.
- The parser now prefers an explicitly labelled operation date/time (`Дата операции`, `Transaction date`, `Date`, `Data`) in ISO or day-first date/time formats; Android `Notification.when` / notification post time remains the fallback for unlabeled or invalid values. The legacy Bank Orange `Auth:` template is a narrow exception for its trailing ISO timestamp. Unlabelled dates in arbitrary bank text are deliberately not inferred.
- Android can redact OTP/authentication content from notification listeners, and an app may expose only shortened/custom notification text. No parser can recover text Android or the bank app does not expose.

**CI run #1511 after the signed-top-up and own-account transfer fix** completed successfully:
- 708 unit tests, 0 failed, 0 skipped.
- 70 Android instrumentation tests, 0 failed, 0 skipped.
- Room schema and pre-release verification gates passed.
- Persistent release APK was built, signature verified, and artifact uploaded.
- Queue benchmark: 100 rows 6.40/11.51 ms; 500 rows 20.93/38.26 ms; 1,000 rows 34.52/68.86 ms; 2,500 rows 75.99/160.18 ms; 5,000 rows 131.66/312.56 ms (load/enqueue). This is an AOSP Android 15 emulator benchmark, not a Pixel 8 measurement.

**Follow-up found by CI run #1510**

The first expanded parser run completed the emulator suite (70/70) and the Room/schema checks, but the verification gate correctly blocked Release signing because one of 706 unit tests failed: the signed Ozon top-up fixture `+5 188.50 RUR Popolnenie`. The classifier recognized it as incoming, but generic amount selection did not yet accept a signed amount outside the Sber SBP-specific path.

The fix now accepts exactly one plus-prefixed amount only when the operation has already been classified as `TRANSFER_IN`; it then ignores a later available-balance token. A bare plus amount still remains unclassified. Two additional regression tests ensure Russian and transliterated "transfer to own account" phrases become `OWN_ACCOUNT_TRANSFER` / `INTERNAL`, never expense.

**Additional generic verbs after run #1511**

Coverage was further extended for common incoming forms such as `Поступило`, `Зачислено`, and `Карта пополнена`, including transaction-amount selection when the notification contains a later available-balance token. Three synthetic regression tests were added; these changes require the next CI validation.

**Next validation**
Run full CI with the new date fixtures. CI validates synthetic parser behavior only. Physical notification availability and actual layouts still require final Pixel 8 acceptance; the banking-notification stage remains open until real Sber, T-Bank, Alpha, and other bank fixtures are checked on-device.

### OPT-004 — Notification review queue is a serialized whole-history store

**Evidence**
- `NotificationReviewQueueRepository.loadAll()` decodes the complete persisted queue, coalesces selected Sber redeliveries, and sorts the complete result.
- `enqueue`, edit, confirm, reject, dismiss, and import-state transitions read and rewrite the serialized queue.
- Source payload length is limited to 2,000 characters, but the inspected repository has no comparable overall item-count or age-retention limit.

**Risk**
Queue load/encode/write cost grows with all pending and resolved notification records. This can affect capture latency and settings/history screens after long use.

**Action**
Measure queue operations at 100, 500, 1,000, and 5,000 rows. Decide on a bounded resolved-history retention or a Room-backed queue/paged history. Never delete actionable pending items automatically; preserve imported/rejected audit semantics and duplicate identity. Keep notification callbacks off the main thread.

**Priority:** P1 — important for notification reliability.

### OPT-005 — Merchant learning refresh is now event-driven

**Evidence**
- The notification listener previously loaded the complete active financial snapshot and rebuilt historical merchant rules on connection and after the 60-second refresh interval.
- The common `MainActivity.saveExpenseCollection()` write path already refreshes historical rules from the exact successfully committed expense snapshot. That path is shared by ordinary expense edits, notification imports, recurring-payment expense confirmations, and undoable expense-ledger writes.
- Explicit user corrections are stored in the separate manual layer and continue to override history-derived rules.

**Change made**
- Keep one initial history hydration when the notification listener connects.
- After a successful hydration, skip further per-notification and time-based full-ledger reads.
- Serialize the listener's initial snapshot read and the app's post-write rule refresh through one process-local mutex, so an older listener snapshot cannot overwrite rules from a newer committed expense snapshot.
- If the initial read or rule persistence fails, keep the gate retryable so the next notification can make another best-effort attempt.
- Prevent overlapping notification callbacks from starting parallel initial history reads.
- Add unit tests for successful one-time hydration, retry after failure, and overlapping callbacks.

**Safety boundary**
- No change to the merchant-learning threshold, sample-count rules, category selection, manual-rule precedence, financial ledgers, or Room schema.
- Successful expense writes continue to refresh derived rules from the committed snapshot through the existing common UI write path.
- A new listener service instance performs its own one-time hydration, which recovers rules after process/service restart.

**Expected effect**
- Remove repeated full-budget snapshot reads from steady-state notification capture.
- Keep the latest app-owned expense corrections reflected because they are applied at the successful write boundary, not by polling.
- Refresh remains local and offline.

**Priority:** P1 — notification pipeline.

### OPT-006 — MainActivity is a large stateful Compose entry point

**Evidence**
At the baseline commit, `MainActivity.kt` is approximately 9,368 lines and contains 26 `@Composable` declarations, 50 `remember` calls, 11 `LaunchedEffect` calls, and 4 `DisposableEffect` calls.

**Risk**
A large state owner can make dependencies and recomposition boundaries hard to reason about. This is a maintainability and potential recomposition risk, not proof that all state changes currently redraw the entire screen.

**Action**
Use Compose recomposition tracing/profiling on the Pixel 8 before extracting components. Extract only well-bounded state/logic owners with explicit inputs; do not perform a full UI rewrite or change approved layout/design.

**Priority:** P2 — structural cleanup only when profiling identifies a boundary.

## Findings — functional gaps relevant to the next stages

### BANK-001 — Active history import flow is already connected to the financial ledger

**Evidence**
- `MainActivity` does not instantiate `NotificationReviewQueueScreen`; the active History tab uses `BankNotificationHistorySection`.
- Its primary action calls `importBankNotification`, which validates the candidate, writes an expense or income through the existing financial data source, and calls `markImported(...)` only after the ledger write succeeds.
- Expense and income imports use stable IDs derived from the queue item and check for an existing ledger row before writing.
- Internal transfers use a separate acknowledgement path and are intentionally not counted as income or expense.
- The standalone `NotificationReviewQueueScreen` is an unreferenced legacy component; its “Пометить проверенным” button only changes the queue state. It must not be mistaken for the active production flow.
- Refunds and reversals are classified as `REVIEW` by the parser rather than being silently imported as ordinary income.

**Action**
Do not build a second import flow. During the banking-notification stage, accept the active flow on the Pixel 8 with tests for expense, income, edited amount/category, duplicate delivery, retry after a successful ledger write, internal transfer, refund, and reversal. Verify that a failed write leaves the queue item actionable and that a successful write is eventually reflected as `IMPORTED`. Consider removing or clearly deprecating the unused legacy screen in a separate cleanup.

**Priority:** P1 — acceptance and edge-case hardening of the existing import flow, not a missing core feature.

### VOICE-001 — On-device speech recognizer availability is platform-dependent

**Evidence**
- `MainActivity` creates `SpeechRecognizer.createOnDeviceSpeechRecognizer` only on Android S (API 31) or later when the device reports on-device recognition available.
- On lower API levels or unsupported devices, the inspected path sets the offline recognizer to null.
- Parser tests cover spoken amounts and date expressions, but they do not prove on-device speech recognition quality on a physical Pixel 8 or compatibility across Android versions.

**Action**
During the voice stage, test the actual recognizer availability and Russian-language behavior on the primary Pixel 8. Define the offline fallback for older API levels explicitly; do not silently substitute network recognition when offline privacy is a product requirement.

**Priority:** P1 for the voice stage.


### BANK-003 — Legacy Latin-labelled card-alert templates

**Evidence**
- Bank Orange's published SMS information memo documents explicit `Auth:` card-operation messages with the merchant, operation amount, masked card, cardholder, balance, and event date.
- The same memo documents `Not enough money`, `Invalid PIN Code`, `Otmena pokupki`, and `Unlock amount` status styles.
- This is a documented SMS structure (the memo contains 2014 examples), not proof that a current Android banking app emits the same text in push notifications.

**Action**
- Treat `Auth:` as a completed purchase only when the message also contains a masked-card marker and a balance field.
- Extract the merchant before the amount and never mistake the cardholder, card digits, balance, or credit-limit amount for the merchant/transaction sum.
- Reject insufficient-funds, invalid-PIN, and authorization-unlock notices as non-final; keep purchase cancellation in REVIEW rather than importing it as a new expense.
- Keep this as synthetic regression coverage until a real, sanitized Android push fixture is available.

**Source:** https://www.bankorange.ru/download/new/BankOrange_Pamyatka%20SMS.PDF

### BANK-004 — Use only explicitly labelled bank transaction references for cross-delivery deduplication

**Change made**
- Extract `ID операции`, `ID транзакции`, `Номер операции`, `Transaction ID`, `Operation ID`, and `RRN` only when explicitly labelled and followed by a sufficiently long identifier.
- A supplied structured bank reference remains authoritative over a reference found in the text.
- The extracted reference is namespaced by the source application through the existing adapter and becomes the stable deduplication identity ahead of the Android delivery key.
- Authorization codes, masked card tails, amounts, dates and unlabelled numeric strings are explicitly excluded.

**Tests**
- Russian and English operation-reference labels.
- RRN extraction.
- Structured input reference precedence.
- Authorization code/card-tail rejection.
- Same generic-bank transaction replayed with different Android delivery keys is queued once.
- Existing same-merchant/same-amount transactions without stable IDs remain separate.



**Cross-restart validation added after CI run #1559**
- A new end-to-end repository test extracts a VTB operation ID from notification text, persists it, recreates the queue repository, and verifies a new Android delivery key is treated as the same pending transaction.
- The same test marks that row imported, recreates the repository again, and verifies the stable bank ID prevents the same operation from being reintroduced after the ledger commit.
- A second test verifies that identical raw reference values from VTB and Alfa remain separate because the source package is part of the deduplication namespace.



**Crash/persistence recovery coverage added after CI run #1560**
- Corrected the malformed-row test so it creates a fresh repository after corrupting the persisted payload; this now exercises actual decode/recovery rather than the old instance's in-memory cache.
- Added a failure scenario where the finance ledger has already accepted an expense but persisting the queue's `IMPORTED` status fails.
- The test verifies that the last durable `PENDING` row and its stable bank reference survive repository recreation, a redelivery is not inserted again, and the `IMPORTED` transition can be retried later and remains durable after another restart.
- This validates the queue-side half of the two-phase import guard. The UI/ledger side still relies on the stable ledger ID derived from the queue row ID and remains part of Pixel 8 practical acceptance.

**Evidence boundary**
- This is a conservative label-based extraction rule, not a claim that every bank emits these labels. A bank-specific fixture is still required before adding any new reference format.
- Public SMS-template rules distinguish actual account operations from card authorization notifications; authorization codes are therefore not promoted into transaction IDs or used as evidence that an operation completed. Sources: [MTS transaction and service SMS rules](https://support.mts.ru/mts_omnichannel/pravila-soglasovaniya-shablonov-soobschenii/poryadok-soglasovaniya-shablonov-mts), [Rostelecom SMS rules](https://support.mts.ru/mts_omnichannel/pravila-soglasovaniya-shablonov-soobschenii/poryadok-soglasovaniya-shablonov-rostelekom).

**Next validation**
Run full CI and verify that stable bank references collapse only true re-deliveries while different references, different packages and same-amount/same-merchant operations remain separate.

### BANK-002 — Bank-source support must be verified by real notification fixtures

**Evidence**
The current source adapter registry contains a dedicated T-Bank adapter, a Sber adapter, and a conservative generic adapter. No separate Alpha-specific adapter was identified in the registry. This does not prove that Alpha notifications fail; the generic adapter may support some patterns.

**Action**
Build a sanitized fixture set from real Sber, T-Bank, Alpha, and other supported bank notification templates. Verify amount, currency, direction, merchant, transaction date, duplicate key, confidence, and review reasons independently. Do not expose raw banking payloads in external telemetry.

**Priority:** P1 for the notification stage.

## Existing test coverage to preserve and extend

- CI run #1499 passed its configured unit, Room instrumentation compile/schema, emulator integration, Release assembly, and persistent-signature verification gates.
- `VoiceInputUtilsTest` covers spoken thousands, decimal amounts, dates, and category matching.
- `AssistantLocalParserTest` covers representative Russian natural-language queries.
- `NotificationReviewQueueRepositoryTest` has broad coverage for duplicate delivery, concurrent enqueue, review states, and Sber redelivery.
- Room integration tests cover repository behavior, automatic backup rotation, restoration, and corruption recovery.
- Bank statement parsing and Room write integration tests already exist.

These checks do not replace manual Pixel 8 acceptance or real notification fixtures from the installed bank apps.

## Measurement protocol before optimization

Use synthetic data only; never export or send the user's real transactions to benchmarks.

| Scenario | Data size | Measurements |
|---|---:|---|
| Cold app start | 100 / 1k / 5k / 10k expenses | first frame, financial data ready, peak memory |
| Return to app | same | time to refreshed overview, number of Room reads |
| Add/edit/delete expense | same | total write time, before/after snapshot time, backup time |
| Forecast/backtest | same + 5 / 10 / 20 categories | elapsed time per call, allocations, duplicate invocations |
| Notification queue | 100 / 500 / 1k / 5k records | load, enqueue, edit, confirm, serialization time |
| Merchant learning | same history sizes | refresh duration, rows scanned, rule count |

Primary manual device: Google Pixel 8. Automated emulator checks remain useful for regression, but are not a substitute for the physical-device measurements.

## Work rules for this phase

1. Preserve commit #1499 as the recovery point.
2. Do not change financial formulas, Room schema, backup/restore semantics, signing, or approved visual design during the initial measurement cycle.
3. Fix the smallest proven bottleneck first.
4. Separate optimization commits from banking-notification and voice-input feature commits.
5. Every completed optimization requires a regression test and Pixel 8 verification where the behavior is user-visible.
