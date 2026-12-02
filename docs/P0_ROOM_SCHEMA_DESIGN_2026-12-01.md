# P0 — проектирование Room-схемы и перехода с SharedPreferences

**Дата:** 2026-12-01  
**Ветка:** `feature/p0-data-foundation`  
**База для схемы:** commit `27c6a33dadf4a54b8169bdeb5a799ef26f4768a7`  
**Статус документа:** историческая проектная база от 2026-12-01; актуальный статус реализации приведён в разделе 37.

**Актуальное состояние на 2026-12-02:** первый запуск уже выполняет защищённый перенос SharedPreferences → Room; Room выбирается только после сверки импортированных данных через рабочий Repository. Основные экраны, финансовые операции, виджет, уведомления и резервирование используют выбранный backend. Разделы 1–35 ниже сохраняют ход реализации на дату соответствующего шага; в вопросах текущего статуса приоритет имеет раздел 37.

## 1. Цель текущего инкремента

Добавить Room 2.x слой локальной базы, сущности и DAO, не подключая его к действующему `BudgetStore`. До отдельного PR с миграцией все пользовательские данные продолжают читаться и записываться через текущие SharedPreferences/JSON. Новая база пока не открывается приложением.

## 2. Совместимость сборки и региона

- Room 2.8.5, Kotlin 2.3.10 и KSP 2.3.10; AGP 8.13.2, Gradle 8.13, JDK 17.
- Сохранять JDK 17, compileSdk/minSdk/targetSdk; AGP/Kotlin/KSP/Gradle версии зафиксированы и обновляются согласованно после CI-проверки.
- Использовать существующие `google()` и `mavenCentral()` в Gradle settings.
- Не использовать Firebase, Google Play Services, Google аккаунт, облачную базу или сетевую передачу финансовых данных.
- Сборка остаётся в GitHub Actions; Gradle dependency cache помогает последующим сборкам при кратковременной недоступности репозиториев.
- Экспорт Room schema JSON включён (`exportSchema = true`, `room.schemaLocation`). Сбой `FieldBundle$serializer` при KSP с Kotlin 2.0.21 устраняется согласованным обновлением Kotlin Gradle Plugin и KSP до 2.3.10; AGP 8.13.2 и Gradle 8.13 используются для поддержки API KSP. Требуется подтвердить генерацию схемы чистой CI-сборкой и сохранить JSON в Git. AutoMigration не использовать до отдельной проверки исторических миграций.
- Не подменять репозиторий зависимостей непроверенным зеркалом. Резервный mirror может быть добавлен только после сверки checksum и юридической/операционной пригодности.

## 3. Целевой принцип хранения денег

Все фактические денежные суммы в Room должны быть `Long` в копейках. В целевой схеме не должно быть денежных колонок типа `Double`.

Дробными остаются:
- проценты категорий и накоплений;
- процентные планы и доли;
- статистические метрики, коэффициенты и параметры модели прогноза;
- дневные/помесячные средние, рассчитанные из денежных агрегатов (результат округляется только на границе отображения/денежного действия).

Временные адаптеры `Money.fromLegacyRubles(Double)` и `Money.toLegacyRubles()` используются только на границе существующего SharedPreferences-кода. Не применять Double для арифметики внутри новой БД/Repository.

## 4. Таблицы

### expenses
- `id: Long` — сохранить старый ID;
- `title`, `categoryName`, `dateIso`;
- `amountMinorUnits: Long`;
- индексы по дате и категории.
- Не создавать FK на категории: строковые названия хранятся как денормализованные значения. Явное пользовательское переименование может переклассифицировать расходы и активные ссылки через один repository transaction; удаление категории не запускает каскадное изменение записей.

### income_entries
- `id: String` — сохранить существующие ID;
- `title`, `amountMinorUnits: Long`, `dateIso`;
- `periodStartIso`, `periodEndIso`;
- `isLegacyAggregate`, `isCarryover`, `isAdditional`;
- `linkedExpenseId: Long?` без обязательного FK, чтобы старые/частичные записи и backup не терялись.
- `period_incomes` не мигрируется как второй доходный ledger. Сначала выполняется существующая идемпотентная legacy migration, затем переносится canonical `income_entries`. Старый aggregate и подробный журнал нельзя складывать.

### categories
- `name: String` primary key;
- `percent: Double`;
- `protectedFromRedistribution: Boolean?`.

### period_category_plans
- `periodStartIso`, `periodEndIso`, `categoryName` — составной первичный ключ;
- `percent: Double`.
- Исторические доли периода хранятся отдельно от текущих долей категории.

### recurring_payments
- `id: String` primary key;
- `title`, `amountMinorUnits: Long`, `categoryName`;
- `dayOfMonth`, `active`.

### recurring_payment_completions
- составной первичный ключ `paymentId + yearMonth`;
- FK к `recurring_payments.id` с CASCADE при удалении самого шаблона.
- Каждая дата/месяц подтверждения сохраняется как отдельная строка; не терять старый `completedMonths`.

### flexible_periods
- `id`, `name`, `startDateIso`, `endDateIso`.

### manual_category_allocations
- `categoryName` primary key;
- `percent`, `protectedFromRedistribution`.

### budget_redistribution_transfers
- отдельная таблица только для внутренних переводов бюджета между категориями;
- сумма `amountMinorUnits: Long`;
- даты, категории from/to, `proposalFingerprint`, `appliedAtIso`;
- не смешивать их с расходами/доходами и не учитывать как cash outflow.
- Источник миграции — существующий `BudgetRedistributionLedgerCodec` v1; он проверяет формат и fingerprint.

### budget_settings
- singleton row `settingsId = 1`;
- базовый доход в копейках (nullable до фактической настройки), процент накоплений;
- настройки границ отчётного периода, текущие даты периода и выбранный индекс отчётного периода;
- флаги распределения бюджета.
- UI-тема, порядок навигации, разрешения Android, collapsed-state и notification delivery-state остаются в SharedPreferences/отдельном device-local state.

### legacy_migration_markers
- `migrationKey` primary key;
- `sourceFingerprint`;
- `completedAtEpochMillis`.
- Маркер и импортированные строки должны записываться в одной Room-транзакции.

## 5. Правила миграции (следующий отдельный этап)

1. До чтения исходного набора создать проверенный JSON backup и дополнительный safety snapshot в app-private файле.
2. Прочитать SharedPreferences в стабильный снимок; вычислить fingerprint исходных ключей/значений без отправки данных вовне.
3. Вызывать существующую `IncomeLedgerRepository.migrateLegacyIfNeeded()` и проверить успех. Не продолжать, если canonical ledger не получен.
4. Конвертировать каждый денежный Double в `Money.fromLegacyRubles`; считать контрольные суммы целыми копейками.
5. Импортировать все таблицы и marker в одной Room transaction; использовать сохранённые IDs и идемпотентные upsert/insert semantics.
6. Сравнить counts, суммы по датам/периодам/категориям, ID, флаги ledger, carryover и completedMonths.
7. Только после проверки записать migration marker. Старые SharedPreferences и legacy mirror пока не удалять.
8. Повторный запуск с тем же fingerprint должен быть no-op; другой fingerprint после завершённой миграции не перезаписывает Room молча — сначала диагностика и rollback/merge policy.
9. До пользовательской приёмки старое хранилище остаётся доступным для rollback. Отдельным релизом будет переключён Repository и будет принят план отката.

## 6. Backup/restore

- JSON backup v1 остаётся поддержанным.
- Текущая allowlist-политика экспортирует одни и те же поддерживаемые ключи, которые restore умеет восстановить.
- Device-only permission prompt и внутренние snapshots не переносятся между устройствами.
- Перед Room-live-миграцией подготовить новый backup schema v2 или versioned export, содержащий записи из Room, но оставить restore v1.
- Полный safety snapshot хранить атомарно в app-private files, а не в SharedPreferences; checksum перед применением.
- Внешние user-selected Document Tree backups остаются локальными файлами; никакой cloud sync не добавляется.

## 7. Что намеренно не входит в этот инкремент

- Не создавать Room instance из Application/Activity.
- Не переключать `BudgetStore`, widget, assistant, analytics, forecast или exporter на Room.
- Не менять SharedPreferences/JSON в приложении и не мигрировать пользовательские записи.
- Не изменять финансовые формулы, UI и релизную подпись.
- Не использовать destructive migration и не вызывать `fallbackToDestructiveMigration`.
- Не выдавать APK этого инкремента за готовый пользовательский выпуск с новой моделью хранения.

## 8. Критерии приёмки схемы

- Gradle resolves Room 2.8.5 with Kotlin 2.3.10 / KSP 2.3.10, AGP 8.13.2 and Gradle 8.13.
- KSP generates Room implementation and DAO code for Debug and Release, including versioned schema serialization.
- KSP must generate the versioned schema JSON under `app/schemas/`, and the generated file must be committed to version control. The schema must be reviewed alongside every future entity or database-version change; migrations require explicit regression tests before production use.
- Debug unit-test and signed Release build succeed; established release certificate remains unchanged.
- All money columns are Long minor units; percentage/statistics fields remain Double.
- No live app code opens the new database at this stage.
- Schema JSON is uploaded in CI and committed into version control.


## 9. Исправление Room schema export и KSP serializer classpath (2026-12-02)

Первоначальное включение экспорта схемы на Kotlin 2.0.21 / KSP 2.0.21-1.0.25 приводило к `AbstractMethodError` при вызове `FieldBundle$$serializer` из Room compiler. Ошибка возникала на `:app:kspReleaseKotlin`; unit-тесты, компиляция SQLite instrumentation tests и проверка постоянного release keystore проходили успешно.

Диагностика совпала с воспроизводимым конфликтом `kotlinx-serialization` в classpath Kotlin compiler/KSP. Попытка закрепить версию Serialization на обычной Gradle-конфигурации не является надёжным исправлением: KSP может загружать `GeneratedSerializer` из classpath самого Kotlin compiler.

Исправление сборочной цепочки:
- Kotlin Android plugin и Compose compiler plugin: `2.3.10`;
- KSP: `2.3.10`;
- Kotlin standard library: `2.3.10`;
- Room остаётся `2.8.5`;
- AGP `8.13.2`, Gradle `8.13`, JDK 17, compileSdk/minSdk/targetSdk и release signing configuration не меняются.

Проверка #1128 выявила следующую несовместимость: KSP 2.3.10 обращается к `AndroidComponentsExtension.addKspConfigurations(boolean)`, отсутствующему в AGP 8.7.3. Поэтому вместе с согласованным обновлением Kotlin/KSP обновлены AGP до 8.13.2 и Gradle до 8.13. Минимальный Gradle для AGP 8.13 — 8.13; AGP 8.13.2 включает R8 с поддержкой Kotlin 2.3.

Проверка #1129 показала, что Kotlin 2.3.10 выдаёт ошибку на устаревшем `android.kotlinOptions.jvmTarget`. Настройка перенесена в официальный `kotlin.compilerOptions.jvmTarget` DSL с типизированным значением `JvmTarget.JVM_17`; байткод по-прежнему компилируется под JVM 17.



После обновления обязательна чистая CI-проверка Debug/Release KSP, генерации JSON-схемы, unit-тестов, компиляции SQLite instrumentation tests и проверки установленного release-сертификата. До получения этих результатов экспорт считается включённым в исходниках, но **ещё не подтверждённым успешной сборкой**. Не запускать AutoMigration и не менять версию пользовательской базы до отдельного набора migration regression tests.
 

## 9.1 Generated Room schema baseline (2026-12-02)

- CI run #1130 successfully generated Room schema version 1 for all 11 entities.
- The generated JSON is committed at `app/schemas/ru.scooblydoon.thunbudget.ThunBudgetDatabase/1.json`.
- The baseline records the actual Room identity hash and indexes/foreign key metadata from the Room compiler; it is not hand-authored.
- The 398 JVM unit tests in run #1130 passed (0 failures, 0 errors, 0 skipped). CI also compiled Android instrumentation-test sources, but did not yet execute them on an emulator.
- The Android workflow now checks that the committed schema matches KSP output and runs Room SQLite instrumentation tests on an AOSP API 35 emulator. The first run of this added emulator gate is still pending.

## 9.2 First-start cutover gate (2026-12-02)

The application now establishes a durable migration-in-progress flag in `MainActivity.onCreate` before the budget UI is exposed. The first-start import runs under a process-wide financial-store write gate. The gate is shared with the widget quick-entry activity so its legacy write either finishes before the migration snapshot or is rejected after cutover. The Room-selected flag and removal of the in-progress flag are committed in one SharedPreferences editor transaction, only after the migration runner has verified the imported snapshot and marker. An interrupted or failed migration keeps the lock and can be retried; it does not silently revert to a potentially stale legacy writer. The legacy data and the app-private safety snapshot are retained.

The widget quick-entry screen checks the lock when opening and checks the selected backend again under the shared gate immediately before writing. A stale dialog cannot write to SharedPreferences after Room has become authoritative.

## 10. Repository layer progress (2026-12-01)

Added `RoomBudgetRepository` as the application-facing persistence boundary.

- Reads all Room collections under one database transaction into a consistent snapshot.
- Exposes domain adapters for expenses, income entries, categories, historical period plans, recurring payments and completions, flexible periods, manual allocations, and budget redistribution transfers.
- Replaces each collection atomically; recurring-payment completion rows are removed before their parent templates and inserted only after parent rows.
- Keeps money in integer kopecks in Room and converts to legacy `Double` only at the existing domain-model boundary.
- Preserves the distinction between an absent manual allocation snapshot and an intentionally empty snapshot.
- Blocks normal repository reads/writes until the single verified `shared_preferences_to_room_v1` migration marker exists.
- Adds JVM mapper tests and SQLite-backed instrumentation tests. CI now compiles Android instrumentation test sources; actual execution on a device remains deferred until the migration is complete, as planned.

**Current cutover state:** primary financial screens and write adapters are backend-routed; the first-start runner is now wired behind a blocking gate, and the widget quick-entry writer is serialized against migration. Assistant memory and device/UI preferences remain local SharedPreferences by design. Before release, the new emulator test gate must pass and the remaining persistence callers must be reviewed against this boundary.

### Required order before enabling Room in production

1. Complete backup v2 export/restore while retaining restore compatibility with v1.
2. Convert every application persistence caller to suspend repository access, including widgets and background workers.
3. Add a temporary read/write parity mechanism and reconcile legacy and Room snapshots after each controlled step.
4. Only after all callers use the repository, activate first-start preflight/import behind a UI-blocking migration gate.
5. Keep SharedPreferences and the verified safety snapshot intact until the first Room-backed release has passed acceptance and rollback checks.


## 11. Room backup v2 restore foundation (2026-12-01)

- Added `RoomBackupV2Codec` with an explicit JSON schema version, Room schema version, exact integer kopeck fields, portable device-preference allowlist, and SHA-256 integrity check.
- Decode validates the complete payload before it can reach the database: all required tables, unique IDs/keys, income dates and carryover flags, category and per-period allocations, recurring-payment parent/completion references, flexible-period sequence, redistribution fingerprints, settings, and the original source migration marker.
- Added `RoomBudgetRepository.restoreBackupV2`. It compares the live Room snapshot with the exact snapshot the caller captured before preparing its safety backup, then replaces every Room table in one transaction. Completion rows are cleared before recurring-payment parents; parent rows are inserted before completions.
- Restore creates a fresh local `shared_preferences_to_room_v1` marker from the backup payload hash. The source device's marker is validated but is not reused as proof that this installation completed a local import.
- After writing, all tables and the new marker are read back and reconciled before the transaction commits. A stale expected snapshot fails before any rows are changed.
- Portable preferences are returned by the repository restore method; it does not mutate SharedPreferences or Android permission/backup-folder state.
- The active v1 export/restore code is unchanged. The v2 codec and Room restore primitive are not connected to the settings UI or automatic backups yet; a v2 app-private safety-snapshot coordinator and UI/worker wiring remain required before user-facing cutover.
- CI 1060 passed 375 JVM unit tests, compiled SQLite instrumentation test sources, built the signed Release APK and verified its signature. The newly added SQLite restore integration test is compiled by CI but remains unexecuted pending the planned end-of-migration device acceptance gate.



## 12. App-private Room v2 rollback copies and coordinator (2026-12-01)

- Added `RoomBackupV2SafetySnapshotStore` for local rollback copies under the app-private files directory. It validates the v2 document before writing, stores a binary envelope with length and SHA-256, fsyncs a temporary file, and requires a same-directory atomic rename. There is no non-atomic fallback.
- A saved file is reopened and checked byte-for-byte before the save call succeeds. Reads re-check filename, canonical parent path, no-follow regular-file status, format version, exact length, SHA-256, UTF-8 round trip, and the complete v2 codec validation.
- Up to five rollback copies are retained by default. `latest()` returns only a valid copy and skips corrupted candidates; retention preserves the just-committed copy even if the device clock moves backwards.
- Added `RoomBackupV2Coordinator` to orchestrate export, restore, and rollback. Before applying an external v2 backup, it validates the input, snapshots the current Room state into the private safety store, re-reads Room to reject changes made during backup creation, and then delegates to the repository's in-transaction stale-state check and full-table reconciliation.
- `restoreLatestSafetyBackup()` is reversible: it writes the current Room state as a new safety copy before applying the previous valid rollback image.
- Portable UI preferences are injected as an allowlisted map and returned from the restore result; OS permission grants, external folder URI grants, and notification scheduling state are not mutated by this coordinator.
- The production factory places safety files under `Context.filesDir/room-backup-v2-safety`. The coordinator is not wired to Settings, automatic backup workers, or import/export UI yet. Those call sites remain on v1 until repository cutover is approved and complete.
- Added storage tests for tampering, metadata mismatch, path traversal, invalid payloads, latest-valid selection, and retention; added a Room SQLite instrumentation test for external backup restore followed by rollback. Current CI compiles the instrumentation test source but does not execute it on an emulator/device.



## 13. Legacy backup v1 to Room conversion adapter (2026-12-01)

- Added LegacyBackupV1RoomAdapter, a pure conversion boundary from the portable v1 JSON archive to the existing LegacyRoomMigrationSnapshot and deterministic LegacyRoomMigrationBatch.
- It accepts the v1 backup header, enforces the historical key/type allowlist, ignores the archived notification-permission prompt flag, and retains only preferences that are explicitly portable in v2.
- It converts expenses, categories, historical reporting-period allocation plans, recurring templates and completion months, flexible periods, manual allocation snapshots, budget redistribution history, and budget settings.
- income_entries is decoded as the canonical ledger. When an older archive has only period_incomes, the adapter uses IncomeLedgerMigration to reconstruct missing legacy aggregate rows. When both forms exist, the summary is reconciled against the canonical ledger; contradictory or duplicate income is rejected rather than imported twice.
- The adapter does not use a temporary SharedPreferences instance and does not modify the active v1 store. It does not create a Room migration marker or write to the database. The existing v1 restore UI remains unchanged.
- JVM tests cover a populated v1 archive, older summary-only archives, income reconciliation and no-double-counting, retained preferences/device-local exclusions, and rejection of unknown keys or invalid rows.
- Next: connect the validated batch to the v2 coordinator/import flow only after the remaining persistence callers, preflight and cutover/rollback orchestration are ready. Keep active SharedPreferences restore available until that point.


## 14. V1 archive restore bridge for the future Room-live phase (2026-12-01)

- Added a deterministic conversion entry point that takes a fully validated v1 archive and produces a complete v2 document. All legacy money is normalized into integer kopecks through the existing migration mapper; period-income summaries are reconciled and never imported as a second ledger.
- The converted document carries a temporary validated migration marker so it satisfies the v2 portable document contract. The Room restore repository replaces it with a fresh marker for the receiving installation inside its restore transaction.
- Added LegacyBackupV1RoomRestoreCoordinator as the future live-Room bridge. It converts the archive and delegates to RoomBackupV2Coordinator, which saves and verifies the current Room state as an app-private safety copy before restore.
- The bridge returns the imported reconciliation summary and the metadata of the pre-restore safety image.
- This bridge is not connected to Settings, the current v1 restore action, app startup, or automatic backups. It is only valid after Room contains a verified migrated snapshot; the current SharedPreferences v1 path remains authoritative until the full call-site migration and cutover gate are complete.
- Added a JVM regression test for v1-to-v2 document conversion, integer-kopeck amounts, required Room settings/marker, portable preferences and exclusion of notification-permission state.


## 15. Atomic domain updates for the upcoming Room caller cutover (2026-12-01)

- Added `RoomBudgetRepository.updateDomainSnapshot` as a transaction boundary for one logical change that touches multiple budget collections or settings.
- The current snapshot is read and the migration marker is checked inside the same Room transaction. The callback receives the domain model and must be fast, deterministic, and side-effect free.
- Every collection is converted and validated before the first database write. Related rows are replaced in one transaction, recurring-payment completion children are cleared before their parent templates, and the migration marker is immutable through the normal update API.
- Budget settings are mandatory for a live migrated database. The manual-allocation presence flag is normalized from the nullable domain snapshot so that “not saved” remains distinct from an intentionally empty saved snapshot.
- The repository reads every table back and compares it with the requested rows before commit. Any callback, validation, SQL, or reconciliation failure aborts the transaction.
- Added a SQLite-backed integration test covering a combined expense/income/category/plan/manual-allocation/settings update, exact kopeck persistence, marker preservation, and rejection of attempted marker mutation.
- This is a repository capability only: no production caller is switched yet. SharedPreferences remains authoritative until the UI, widget, worker, assistant and backup call sites are migrated and cutover/rollback orchestration is ready.


## 16. Room income-ledger mutations and carryover consistency (2026-12-01)

- Added an indexed Room DAO lookup by income-entry ID and targeted repository operations for inserting, updating, deleting, and replacing income-ledger rows.
- A carryover with a linked expense is now updated or removed together with that expense in the same SQLite transaction. A missing linked expense or duplicate link is rejected before the transaction commits.
- Replacing the expense collection reconciles linked carryover entries: changing an expense amount updates the linked income amount, while removing the expense removes its generated carryover row. Deleting a linked expense through the repository likewise removes the carryover row.
- Replacing the income ledger removes expenses for carryover links that were removed, updates retained linked expenses to the ledger amount, and validates all new links against the current expense table.
- Added a Room implementation of the existing `IncomeLedgerRules.replacePrimaryIncome` behavior. Editing the base income for a period preserves additional income and carryover rows, rather than flattening or duplicating the ledger.
- Added SQLite-backed integration coverage for insert/update/delete, missing-link rollback, amount reconciliation, carryover deletion, and preservation of additional income when the period's primary income is edited.
- No UI, widget, worker, or backup caller is switched by this increment. SharedPreferences remains authoritative until the complete caller migration and cutover sequence is ready.


## 17. Atomic recurring-payment confirmation in Room (2026-12-01)

- Added a repository operation that checks the stored recurring template and completion marker, applies the existing due-date/active-state rules, and writes the generated expense together with the payment/month completion row in one SQLite transaction.
- Confirmation is idempotent: a missing, inactive, not-yet-due, or already-confirmed occurrence returns no result and cannot create another expense.
- Before creating an expense, the repository checks for an exact existing match by due date, title, category, and integer-kopeck amount. A matching manually entered expense is reused and only the completion marker is written, avoiding a duplicate transaction.
- Both the generated expense and completion marker are read back before commit. If either write or verification fails, the whole transaction is rolled back.
- Replacing recurring templates now preserves committed completion months for template IDs that remain present, even if a stale caller omits those months. Removing a template removes its child completion rows as required by the foreign key; already-recorded expenses remain independent history rows.
- Added SQLite-backed integration tests for atomic confirmation, duplicate retry suppression, inactive/future template rejection, reuse of a matching manual expense, and preservation of completion markers on template edits.
- The production UI, alarm/notification worker and widget are not switched yet. SharedPreferences remains authoritative until every caller is migrated and the cutover/rollback plan is complete.


## 18. Атомарное обновление и управление конфигурацией категорий (2026-12-01)

Добавлен метод RoomBudgetRepository.updateCategoriesAndReconcileRenames(...).

- Нормализует текущий набор категорий той же логикой, что и legacy BudgetStore.saveCategories(), сохраняя protectedFromRedistribution.
- В одной транзакции обновляет справочник категорий, наименования категорий в расходах, шаблонах регулярных платежей, ручном снимке распределения и обе стороны записей журнала бюджетного перераспределения.
- Существующие подтверждения регулярных платежей сохраняются, поскольку меняется только поле категории шаблона.
- Для текущего отчётного периода пересоздаёт снимок долей, когда список/доли категорий действительно изменились. Старые планы других периодов остаются неизменными.
- Переименование в уже существующую категорию не превращается в неявное объединение: операция отклоняется до записи. Проверка после преобразования также запрещает превращать перенос бюджета в перевод категории самой в себя.
- Использует общий updateDomainSnapshot: все таблицы валидируются до записи, сохраняются в одной SQLite-транзакции и проверяются обратным чтением; marker миграции остаётся неизменным.
- Добавлены SQLite-backed instrumentation tests на полную сверку переименования и rollback при конфликте имён. CI компилирует эти тесты; запуск на устройстве остаётся отложенным до окончания миграции и последующей приёмки.

Метод пока не подключён к UI. SharedPreferences остаётся действующим хранилищем, main не изменяется.


- Расширен общий контракт до RoomBudgetRepository.saveCategoryConfiguration(): он обслуживает добавление категорий, изменение долей, удаление из активного справочника и явное переименование через отдельный rename map.
- Удаление категории без rename map не переписывает фактические расходы и шаблоны регулярных платежей. Это соответствует текущему поведению legacy CategoryManagerDialog; изменение действующих ссылок требует явного переименования.
- Проверяется обновление снимка текущего периода для сценария одновременного удаления одной категории и добавления другой. Автоматически рассчитывается категория резерва через BudgetAllocationCalculator.withReserve(), старые планы и manual allocation snapshot сохраняются.
- Старый метод updateCategoriesAndReconcileRenames() оставлен как совместимый wrapper, чтобы не ломать уже добавленные тесты/переходные адаптеры.


## 19. Coroutine-safe lazy Room access gate (2026-12-01)

Added RoomBudgetRepositoryProvider as the single asynchronous entry point for future UI, widget and worker callers.

- Constructing the provider does not open the database. Database creation is deferred until a caller explicitly invokes suspend withReadyRepository from a lifecycle or background coroutine.
- Database creation, migration-marker verification, initial Room domain snapshot validation and the supplied repository operation execute on Dispatchers.IO by default.
- The database factory is the final constructor parameter so Kotlin trailing-lambda syntax is unambiguous. Production and instrumentation-test call sites also use the named `databaseFactory` argument to make the factory binding explicit.
- The provider caches a repository only after the migration marker is valid, the complete domain snapshot can be decoded, and required budget settings are present. Failed attempts are not cached; the legacy SharedPreferences source remains authoritative.
- A Mutex and a volatile cache prevent duplicate initialization when a screen, widget and worker attempt first access concurrently.
- This is infrastructure only. It is not created in Application/Activity, does not alter the manifest, and is not yet called by production screens, widgets, alarms, backup workers or import/export actions.
- SQLite integration tests check IO-thread execution, singleton initialization, refusal before the migration marker, retry after a verified marker is written, and non-execution of a gated operation.


## 20. Unified main-screen read contract (2026-12-01)

Added BudgetScreenDataSource and BudgetScreenDataSnapshot as the common read contract for the main screen.

- SharedPreferencesBudgetScreenDataSource reads the current BudgetStore through Dispatchers.IO and preserves legacy income-journal migration/fallback behavior.
- RoomBudgetScreenDataSource reads one verified RoomBudgetDomainSnapshot through RoomBudgetRepositoryProvider. It cannot run until the migration marker and required settings pass the provider gate.
- Both sources return the same DTO: expenses, canonical income entries, period income aggregates, categories, historical plans, recurring templates, flexible periods, manual allocation snapshot, redistribution ledger and structured budget settings.
- Room period-income aggregates are derived from canonical income entries using integer kopecks and converted to the UI Double model only once. Carryover and additional income are reported separately, matching the existing screen model.
- Device-local UI state (theme, navigation/dashboard order, collapsed sections, OS permission state and undo availability) remains outside the financial snapshot.
- Added JVM tests for complete Room-to-screen mapping, null-vs-empty manual allocation semantics, settings, and period-income aggregation.
- This is an adapter seam only. MainActivity, widget, alarm/worker, assistant, import/export and backup callers are not switched. SharedPreferences remains authoritative until the complete write/read caller migration and cutover checks are in place.

## 21. Main-screen asynchronous SharedPreferences snapshot refresh (2026-12-01)

- Connected the main screen's first-load and lifecycle resume refresh to `SharedPreferencesBudgetScreenDataSource`. The source receives the already-created `BudgetStore` instance, avoiding a second constructor run and a second legacy income-journal migration attempt during refresh.
- The first composition now starts with non-financial placeholders for the budget domain; it no longer calls `loadIncome`, `loadSavingsGoal`, `loadCategories`, `loadExpenses`, `loadRecurringPayments`, `loadPeriodIncomes`, `loadIncomeEntries`, `loadFlexiblePeriods`, `loadManualAllocationSnapshot`, `loadBudgetRedistributionLedger`, `loadReportingPeriodCategoryPlans`, or the financial budget-setting getters on the Compose/UI thread.
- An initial `LaunchedEffect` starts the async load even if the Activity's first `ON_RESUME` event occurred before the lifecycle observer was attached. The observer uses the same refresh operation for later foreground returns; an active job suppresses duplicate concurrent loads.
- One IO-dispatched load hydrates expenses, canonical income entries and period aggregates, categories, historical plans, recurring templates, flexible periods, manual allocation snapshot, redistribution ledger, base income, savings goal, reporting-period boundaries/selection, and automatic-budget flags. Undo availability is read separately on IO because it remains device-local.
- A blocking progress surface prevents placeholder values from being mistaken for actual budget data. A failed initial or resume read keeps the screen blocked and offers an explicit retry; it never exposes an empty or fabricated budget as a successful load.
- The previous partial resume refresh is removed. Theme, navigation/dashboard order, collapsed UI state, and OS permission state remain outside the financial DTO.
- `BudgetStore` is still constructed synchronously and the action handlers still perform legacy SharedPreferences reads/writes. This increment moves the main Compose screen's financial hydration to the async source; moving store construction/backup preflight and converting action-handler persistence are separate steps.
- SharedPreferences remains authoritative. The Room source is gated and is not selected by production. No widget, notification worker, assistant, import/export, or backup caller is switched.


## 22. Flexible-period writes through the shared persistence contract (2026-12-01)

- Added `FlexiblePeriodWriteDataSource` with two implementations: the active SharedPreferences adapter and a future Room adapter that uses `RoomBudgetRepositoryProvider` and therefore refuses writes until the verified migration marker/settings gate is satisfied.
- The active Flexible Periods screen now submits writes through the suspend contract. Validation and SharedPreferences persistence, including the existing automatic backup, run on `Dispatchers.IO`; UI state is optimistically updated and serialized writes prevent rapid edits from being persisted out of order.
- On persistence failure, the latest UI state is restored from the legacy store and the user receives an error message. The existing screen rules (continuous dates, no overlaps/gaps, maximum two touched months) remain the single validation authority.
- Strengthened `RoomBudgetRepository.replaceFlexiblePeriods` with in-transaction read-back verification. A mismatch aborts the transaction instead of allowing an unverified list to commit.
- Added SQLite-backed integration coverage for valid replacement, rejected non-contiguous periods without losing the last good sequence, and clearing all flexible periods. CI compiles this instrumentation source; device/emulator execution remains deferred until the end-of-migration acceptance gate.
- Only flexible-period writes use this contract in this increment. SharedPreferences remains authoritative for production, and no global Room cutover is performed.

## 23. Unified recurring-payment persistence contract (2026-12-01)

- Added `RecurringPaymentWriteDataSource` for template updates and single-occurrence confirmation. The active SharedPreferences adapter and future Room adapter implement the same suspend contract.
- The legacy confirmation path prepares undo state, then commits the expense ledger and the recurring template's completion-month set through one SharedPreferences editor. The two financial keys share the same preference file, so they become visible together rather than through two sequential commits.
- Confirmation is idempotent and uses the same eligibility rules as the Room repository: missing, inactive, future-due, or already-completed occurrences are rejected. An identical manually entered expense is reused using exact integer-kopeck comparison; it is not inserted again.
- The result identifies the recorded expense whether newly created or reused. The UI reconciles that expense and the completed template from the committed result; template CRUD and confirmation are serialized through one coroutine mutex.
- A backup-rotation failure after the financial commit is returned as a warning rather than reporting the already-committed payment as failed. The previous good backup is not deleted by the normal backup writer on failure.
- The Room confirmation result now also returns the matching manual expense so both backends expose the same write result. SQLite coverage asserts both newly created and reused expense paths while retaining the existing retry/idempotency and completion-preservation coverage.
- Active application persistence remains on SharedPreferences. Room templates and confirmation are implemented behind `RoomBudgetRepositoryProvider`; they are not selected in production until the remaining persistence callers, backup/cutover orchestration and acceptance checks are complete.


## 24. Expense-ledger write contract for direct user operations (2026-12-01)

- Added `ExpenseWriteDataSource` with active SharedPreferences and gated Room implementations. Both return the unified main-screen snapshot after persistence so the UI reconciles expenses and the income ledger together.
- Routed direct expense add/edit/delete actions in the Add Expense dialog, selected-expense editor, and voice assistant through the suspend write contract. Validation, persistence and backup work execute off the Compose main thread; serialized writes prevent out-of-order commits.
- On successful persistence, the UI refreshes expenses and canonical/period income from the same returned snapshot. This matters because the Room repository reconciles carryover income rows linked to expenses within the same transaction.
- On failure, the UI reloads the last persisted legacy snapshot and reports the error instead of leaving optimistic state visible as saved.
- Excel import, category rename/configuration, carryover creation, and other compound workflows remain on their existing paths in this increment; they must be migrated as coordinated multi-entity operations rather than blindly redirected through a single-table save.
- SharedPreferences remains the active backend. Room writes are only available through the verified provider gate; this change does not activate Room for users.

## 25. Unified income and carryover write contract (2026-12-02)

- Added `IncomeWriteDataSource` for adding, editing and deleting income entries, setting the primary income for a reporting period, and creating a linked carryover.
- The active SharedPreferences adapter runs persistence off the UI thread and commits the canonical income journal, legacy period-summary mirror and (for linked carryovers) the expense ledger through one editor commit. It also prepares the existing undo snapshot before the mutation and reports backup-rotation failure as a warning after the financial commit.
- Updating a carryover changes its linked expense amount in the same commit. Deleting a carryover removes its linked expense when no remaining income entry references it. Primary-income replacement preserves additional receipts and carryovers according to `IncomeLedgerRules`.
- Creating a carryover now inserts the source-period expense and destination-period income record atomically, with a matching integer-kopeck amount and a unique expense link.
- The Room adapter uses existing transaction-safe repository methods for add/update/delete/period-total operations and a new `addCarryover` transaction for the two-row transfer.
- Main-screen entry points migrated in this increment: voice assistant income edit/add, period income editor, additional-income editor, carryover confirmation, and income-entry edit/delete.
- SharedPreferences remains the active backend. Room methods are still behind `RoomBudgetRepositoryProvider`; global cutover, backup/undo orchestration for Room, other compound mutations and external callers remain pending.

## 26. Atomic category and manual-allocation configuration writes (2026-12-02)

- Extended the category write contract to optionally persist the manual allocation baseline together with the proposed active category shares.
- Allocation Proposal and Dynamic Allocation now save the new category configuration, its current-period plan (when shares materially change), and the previous manual baseline through one repository operation.
- The SharedPreferences implementation writes the category list, manual baseline, and current-period plan through one editor commit; the Room implementation updates these fields in one `updateDomainSnapshot` transaction.
- Explicit category renames continue to reconcile expense labels, recurring-payment templates, manual allocation names and redistribution endpoints in the same transaction. Historical period plans remain unchanged.
- Added the manual allocation snapshot to the existing undo snapshot key set so this configuration can be restored together with the category and budget data.
- The exact-manual-snapshot restore action and Excel import remain separate compatibility flows for the next migration pass.

## 27. Unified budget settings and exact allocation restore (2026-12-02)

- Extended the category/configuration write contract to persist structured budget settings in the same backend transaction as category changes.
- The mutation covers base monthly income, savings goal, first reporting-window boundaries, current period bounds, selected period, automatic redistribution, and analytics auto-allocation.
- SettingsDialog saves category configuration, category renames and all structured budget settings as one operation. Reporting-boundary edits and both automatic-allocation switches use the same path.
- Enabling auto-allocation stores the manual baseline with its flag in one write. Disabling restores the baseline exactly, without recalculating or injecting a reserve category, while updating the flag and active-period plan atomically.
- SharedPreferences uses one editor commit; Room applies categories, manual baseline, period plan and BudgetSettingsEntity through a single `updateDomainSnapshot` transaction.
- The undo snapshot now preserves typed Boolean and integer preferences as well as strings, including reporting-window bounds, selected period and the two automatic-allocation flags.
- Added SQLite integration coverage for settings + category + manual baseline consistency and exact-share restoration. Device/emulator execution remains part of final acceptance after migration.

## 28. Compound Excel import and reporting-period selection writes (2026-12-02)

- Extended the category/configuration transaction with an optional replacement expense collection. Excel imports can add missing categories and imported expenses together; the Room repository applies both inside one domain-snapshot transaction, while the active SharedPreferences adapter uses one editor commit.
- Excel file parsing now runs on `Dispatchers.IO`. Duplicate operations are still filtered before the transaction, and the UI message is shown only after the combined write succeeds.
- The two standard reporting-period selectors and manual period editor now persist current bounds and selected-period state through the structured budget settings contract, removing paired synchronous `savePeriod` / `saveSelectedPeriod` writes from those direct UI actions.
- Added SQLite coverage proving that imported expenses, category configuration, budget settings and manual allocation baseline are visible together after one Room transaction.
- Backup restore, undo, reset and the automatic redistribution ledger remain separate workflows and are not switched by this increment.


## 29. Automatic budget-redistribution ledger write contract (2026-12-02)

- Added a suspend `BudgetRedistributionWriteDataSource` boundary for applying and removing one proposal fingerprint.
- The active SharedPreferences adapter preserves the existing undo snapshot and automatic-backup behavior while moving disk work off the Compose main thread.
- The Room adapter applies/removes ledger rows through `updateDomainSnapshot`, so the ledger replacement is validated, committed and read back with the same SQLite transaction boundary as the rest of the financial domain.
- Automatic redistribution in the Overview now uses the write contract and shares the financial-write mutex with expense, income, recurring-payment and category operations. The calculation, proposal fingerprint and presentation are unchanged.
- Added SQLite-backed integration coverage for appending a proposal, preventing duplicate application, retaining historical transfers, undoing the proposal and rejecting a repeated undo.
- The active app still selects SharedPreferences. Room access remains protected by the migration marker gate; Room-specific undo/restore and the rest of the remaining callers must be completed before the production backend can be switched.


## 30. Manual backup export/restore contract for v2 (2026-12-02)

- Added a common suspend `BudgetBackupDataSource` contract for manual JSON export and restore.
- The active SharedPreferences adapter preserves the existing v1 format and executes file/JSON work off the Compose main thread.
- Added the post-cutover Room adapter: export uses the checksummed Room v2 codec; restore accepts both v2 and legacy v1 archives. The v1 adapter validates and converts the archive to v2 before the Room coordinator performs its verified app-private rollback snapshot and atomic restore transaction.
- Portable UI preferences are filtered by one explicit allowlist. OS notification permission, selected external-folder URI grants, automatic-backup worker state and internal recovery metadata never enter a Room v2 archive.
- Wired the Settings manual export/import launchers through the common contract and made UI reconciliation consume one returned screen snapshot. The active adapter remains SharedPreferences until global cutover; Room backup is not enabled for users in this increment.
- Automatic/external backup workers, automatic backup rotation, previous-restore undo, action Undo and Reset remain separate migration tasks.

## 31. Fail-closed validation of portable device preferences (2026-12-02)

- Room v2 backup capture now distinguishes unknown/device-only keys from known portable keys with invalid stored types.
- Unknown and device-specific keys remain intentionally excluded. A known portable key with an unexpected type stops backup capture with an explicit error instead of being silently omitted.
- Added JVM regression coverage for Boolean, String and numeric type mismatches across the portable preference allowlist.
- This is a validation hardening step only: it does not change the active SharedPreferences backend, activate Room, or alter user-facing settings.

## 32. External automatic-backup worker uses the selected storage backend (2026-12-02)

- Added a common suspend snapshot-source boundary for the external automatic-backup worker.
- The legacy adapter still produces a validated schema v1 snapshot from the current SharedPreferences store.
- Added a Room adapter that uses the gated Room repository and the checksummed schema v2 backup codec. It validates the produced v2 payload again at the worker boundary before writing it to the selected document folder.
- Added an explicit, device-local storage backend selector. Existing installations default to SharedPreferences; the Room path is selected only when the future cutover flag is explicitly committed.
- The worker never falls back to legacy data when Room has been selected but the Room migration/readiness gate fails. It records the error and retries instead of exporting a potentially stale snapshot.
- URI grants and worker status remain device-local and are not exported with the financial backup. External file naming, byte-for-byte read-back verification, retention policy and scheduling debounce are unchanged.
- The cutover flag is not written by this increment. SharedPreferences remains the active production backend until every foreground/background caller and the migration reconciliation gate are ready.
- Added JVM coverage for default legacy routing and explicit Room routing.

## 33. Internal automatic backup rotation contract (2026-12-02)

- Added BudgetAutomaticBackupDataSource for saving, counting, restoring the latest automatic backup and undoing the latest restore.
- The SharedPreferences adapter delegates to the existing six-slot, validated v1 rotation and preserves current restore behavior.
- The Room adapter writes six checksummed schema-v2 snapshots under the app-private room-automatic-backups directory. It does not write financial data into legacy SharedPreferences backup keys.
- Room automatic restore is performed through the verified Room backup coordinator; before applying the selected archive, a separate app-private pre-restore safety snapshot is created. The previous-restore action applies that safety snapshot through the same verified restore path.
- The snapshot store now exposes a validated count that skips corrupted/unrelated files. Added JVM coverage for corrupt-file filtering and SQLite-backed instrumentation coverage for rotation, latest restore and restore undo.
- A common factory resolves the already-defined storage-backend selector. Existing installations remain on SharedPreferences by default. The factory does not activate the Room flag and is not yet substituted into startup or all Room write callers.
- Remaining integration work is to route post-write Room changes through this automatic snapshot contract and move startup recovery, Undo and Reset entry points behind their respective contracts before the final cutover.

## 34. Automatic Room backup after successful financial writes (2026-12-02)

- Added the withWriteRepository operation to the verified Room provider. It serializes Room writes, captures the persisted snapshot before and after the operation, and rotates an automatic backup only when the persisted state actually changes.
- Routed the Room expense, income/carryover, category/settings, recurring-payment, flexible-period, redistribution and restore adapters through this write path. Read-only repository consumers remain on withReadyRepository.
- The production provider now writes a checksummed schema-v2 archive to the same six-entry app-private rotation used by the Room automatic-backup data source. It reads portable preferences from the device-local allowlist and does not put financial records into SharedPreferences.
- A backup failure is recorded separately in device-local status preferences and does not turn an already committed financial write into a reported transaction failure.
- Added SQLite-backed integration coverage: reads do not rotate a backup, a changed write does, an identical replacement does not create a duplicate, and a rejected write does not rotate.
- The backend selector remains off by default. This completes post-write automatic backup wiring for the Room data-source contracts but does not yet switch MainActivity, widget, startup recovery, Undo or Reset to Room.

## 35. One-shot Room action undo contract (2026-12-02)

- Extended the verified Room write gate with a before-state hook. A durable, checksummed schema-v2 snapshot of the exact pre-write state is stored only after the operation is confirmed to have changed the database.
- The action-undo slot is separate from the six-entry automatic backup rotation and from restore safety copies. Repeated no-op writes and failed transactions do not replace the undo point.
- Added a one-shot Room undo adapter. It serializes undo with writes, restores the exact pre-action Room snapshot through the restore coordinator, applies only allowlisted portable UI preferences, updates the automatic backup, and consumes the undo file after successful restoration.
- The regular restore safety snapshot remains available independently, so undoing an action is not conflated with undoing a manual backup restore.
- Added SQLite-backed integration coverage for capturing pre-write state, exact restoration, and one-shot consumption. Production MainActivity still uses the legacy undo flow until the remaining UI and reset call sites are migrated and the Room cutover is approved.


## 9.3 Exact schema baseline refresh (2026-12-02)

The committed schema baseline is refreshed exactly once through the guarded GitHub Actions step when a push commit message contains `[refresh-room-schema]`. The workflow commits the KSP-generated JSON verbatim, then parses both the workspace and committed copies and requires structural equality. Ordinary pushes only verify the committed baseline and never rewrite it.


## 9.4 Regenerate damaged schema baseline (2026-12-02)

The first manually transferred schema baseline was found malformed by KSP (`JsonDecodingException`) before compilation. The invalid JSON was removed from the branch. CI now generates the baseline from the Room compiler in a clean workspace, validates the 11-table structure and monetary INTEGER affinities, commits the exact generated file through the one-time `[refresh-room-schema]` step, and verifies the committed file before running SQLite instrumentation tests. No manual reconstruction of the schema JSON is used.


## 36. Исторический статус миграции после CI #1149 (2026-12-02)

### Что уже подключено
- MainActivity.onCreate устанавливает долговременную блокировку финансовых записей до показа основного интерфейса. Под блокировкой выполняется только разрешённая нормализация legacy income-ledger, затем создаётся и повторно проверяется локальный safety snapshot, выполняется идемпотентный перенос в Room и сверяются marker/fingerprint, количество записей и точные суммы расходов/доходов по категориям и периодам.
- Переключатель ROOM_SELECTED_KEY фиксируется и migration lock снимается одной транзакцией SharedPreferences только после успешной проверки через тот же RoomBudgetRepositoryProvider, которым пользуются экраны и операции приложения. При ошибке исходные SharedPreferences и локальная safety-копия сохраняются, интерфейс остаётся заблокированным до безопасного повтора.
- Основной экран и финансовые записи используют единый BudgetMainDataSourceSet: расходы, доходы и переносы, категории/настройки/планы, регулярные платежи, гибкие периоды, перераспределение, выбор периода, ручной backup/restore, автоматические копии, Undo и Reset.
- Быстрый ввод из виджета сериализуется с миграцией и пишет через выбранный backend. Worker внешних копий и напоминания о регулярных платежах читают данные через выбранный backend; после выбора Room тихого отката на устаревшие SharedPreferences нет.
- Ручное восстановление через Settings поддерживает Room v2 и старые архивы v1. Для v1 данные валидируются и преобразуются до транзакционного восстановления Room; настройки устройства, разрешения Android и URI внешней папки не импортируются.
- Финансовые суммы в Room хранятся в целых копейках (Long). Старое хранилище не очищается при переносе; Room-снимки восстановления и автоматические backup хранятся в app-private файлах.

### Проверки CI #1149
- 406 JVM unit-тестов: 0 failures, 0 errors, 0 skipped.
- 45 Android instrumentation-тестов на AOSP API 35 emulator: 0 failures, 0 errors, 0 skipped. Включены реальные SQLite-проверки preflight/import, идемпотентного повторного запуска после прерывания, ручного восстановления v1 через Room adapter, rollback снимка, Undo, automatic-backup rotation, блокировки писателей и v1→v2 migration схемы.
- Схема Room сгенерирована KSP и сверена с зафиксированным baseline.
- Release APK собран, подпись проверена. SHA-256 сертификата: f8ac7d059a0bf9bb974b36d55247f356284f3d8d455d591fae43ef6a3467c5c8 — это закреплённый release certificate.
- В следующем CI-инкременте проверяется исправление внешних автокопий: успешное изменение Room должно планировать существующий debounced Worker, если папка настроена; no-op и отклонённые записи не должны инициировать новую задачу.

### Что остаётся до приёмки на устройстве
- CI использует AOSP API 35. Нужна проверка именно Release APK поверх установленной версии на Pixel 8 с текущими пользовательскими данными — без очистки данных и без удаления приложения.
- На устройстве нужно сверить итоговые суммы/количество записей и проверить ключевые сценарии чтения, добавления и редактирования расхода/дохода, связанного переноса, быстрого ввода из виджета, напоминаний, v1/v2 backup/restore и Undo.
- До этой ручной проверки миграция подтверждена CI-тестами на синтетических изолированных данных, но ещё не принята на реальной базе пользователя. Не удалять legacy preferences и safety snapshots; не выполнять сброс данных для теста.


## 37. Восстановление повреждённой Room и текущий статус перед тестом на Pixel 8 (2026-12-02)

### Защита до переключения источника
- Первый запуск устанавливает migration lock до показа финансового интерфейса и создаёт проверенный app-private safety snapshot исходного SharedPreferences.
- Импортёр проверяет fingerprint, выполняет атомарный импорт и read-back. Runner дополнительно проверяет SQLite quick_check и все доменные инварианты Room v2 до завершения cutover.
- Если Room повреждена во время создания, импорта или финальной проверки до фиксации ROOM_SELECTED_KEY, runner пересоздаёт только повреждённую Room и повторяет тот же импорт из неизменённого исходного снимка. Нормальные I/O/permission errors не считаются corruption и не приводят к удалению БД.
- Перед фиксацией ROOM_SELECTED_KEY создаётся первая проверенная Room v2 автокопия. Если она не сохраняется, selector не переключается, а миграция может быть повторена из исходного хранилища.

### Восстановление после cutover
- При подтверждённой структурной ошибке SQLite provider ищет валидные Room v2 snapshots в app-private каталогах автоматических копий, safety-копий ручного восстановления и одноразового Undo.
- Каждый кандидат проверяется по имени/пути, envelope version, длине, SHA-256 и полному декодированию RoomBackupV2Codec. Выбирается самая свежая валидная копия.
- Только после нахождения копии пересоздаётся БД. Данные и новый локальный migration marker восстанавливаются одной Room-транзакцией; после неё выполняются SQLite quick_check, повторное чтение всех таблиц и доменная проверка.
- Если валидной копии нет, приложение не запускает собственное удаление/пересоздание и не возвращается к потенциально устаревшим SharedPreferences. Пользователю требуется ручной restore из внешнего JSON.
- Обычные ошибки доступа/файловой системы и отмена coroutine не инициируют recovery. Финансовая операция, которая могла успеть завершиться до обнаружения corruption, автоматически не повторяется: это исключает дубли расходов/доходов.

### Результаты CI #1151
- 408 JVM unit-тестов и 50 Android instrumentation-тестов на AOSP API 35: 0 failures, 0 errors, 0 skipped.
- Интеграционные тесты подтвердили восстановление из самой свежей проверенной v2-копии, сохранение локальных настроек устройства, отказ без копии и отказ от перезаписи непустой БД.
- Release APK собран и проверен. SHA-256 постоянного сертификата: f8ac7d059a0bf9bb974b36d55247f356284f3d8d455d591fae43ef6a3467c5c8.

### Что остаётся до приёмки
- Выполнить контрольную CI-сборку с финальной проверкой Room quick_check внутри pre-cutover runner.
- Установить подписанный Release APK обновлением поверх текущей версии на Pixel 8 — не удалять приложение и не очищать app data.
- На Pixel 8 сверить суммы и число расходов/доходов, категории, отчётные периоды и проверить добавление/редактирование расходов и доходов, перенос, быстрый ввод, резервирование, ручное восстановление и Undo.
- До этой ручной проверки миграция подтверждена CI на изолированных синтетических данных, но ещё не принята на реальной базе пользователя.
