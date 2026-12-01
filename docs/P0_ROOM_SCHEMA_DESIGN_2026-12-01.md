# P0 — проектирование Room-схемы и перехода с SharedPreferences

**Дата:** 2026-12-01  
**Ветка:** `feature/p0-data-foundation`  
**База для схемы:** commit `27c6a33dadf4a54b8169bdeb5a799ef26f4768a7`  
**Статус:** проект схемы и слой хранения; live-переключение и перенос данных не входят в этот шаг.

## 1. Цель текущего инкремента

Добавить проверяемый Room 2.x слой локальной базы, схему, DAO и KSP генерацию, не подключая его к действующему `BudgetStore`. До отдельного PR с миграцией все пользовательские данные продолжают читаться и записываться через текущие SharedPreferences/JSON. Новая база пока не открывается приложением.

## 2. Совместимость сборки и региона

- Room 2.8.5 и KSP, согласованный с Kotlin 2.0.21.
- Не менять Kotlin 2.0.21, AGP 8.7.3, Gradle 8.9, JDK 17, compileSdk/minSdk/targetSdk.
- Использовать существующие `google()` и `mavenCentral()` в Gradle settings.
- Не использовать Firebase, Google Play Services, Google аккаунт, облачную базу или сетевую передачу финансовых данных.
- Сборка остаётся в GitHub Actions; Gradle dependency cache помогает последующим сборкам при кратковременной недоступности репозиториев.
- Включить Room Gradle Plugin и экспорт schema JSON в `app/schemas`; схемы хранить в Git.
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
- Не создавать FK на категории: строковые названия могут быть переименованы/удалены, а исторические операции должны остаться.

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

- Gradle resolves Room 2.8.5 + matching KSP with current Kotlin/AGP/Gradle.
- KSP generates Room implementation and versioned schema JSON.
- Debug unit-test and signed Release build succeed; established release certificate remains unchanged.
- All money columns are Long minor units; percentage/statistics fields remain Double.
- No live app code opens the new database at this stage.
- Schema JSON is uploaded in CI and committed into version control.
