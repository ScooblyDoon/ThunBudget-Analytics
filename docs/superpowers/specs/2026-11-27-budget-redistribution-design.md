# Automatic Reporting-Period Budget Redistribution

**Status:** Updated implementation direction for ThunBudget Analytics 1.3.82 / versionCode 95.

## Intent

Automatically identify categories that are forecast to exceed their current reporting-period budget and prepare a transparent proposal to cover those deficits using genuinely available funds in other categories. The user confirms the complete proposal once. Existing expenses and income entries remain immutable.

## User-visible behavior

- Keep **“Рассчитывать доли по истории периодов”** responsible only for selecting the saved percentage plan for each reporting period.
- The independent **“Автоматическая компенсация новых превышений”** setting enables/disables automatic compensation. It does not change saved category shares or create cash transactions.
- When enabled, recalculate after an expense has been successfully persisted, then atomically apply a new budget-transfer proposal. A cancelled Compose effect is not an application failure and must not be shown as an error.
- Report the amount redistributed and any uncovered remainder. When automatic compensation is enabled, provide an on-demand **“Диагностика распределения”** view showing the period, income input, detected deficits, eligible donor balance, proposed transfers, uncovered amount, each category's eligibility reason, duplicate-fingerprint status and last persistence error. Do not add static explanatory paragraphs beneath the switches.
- Repeated recompositions, app resume or recalculations must not duplicate an already-applied proposal. A failed or partial proposal must not invent funds.
- Applied transfers remain in the selected reporting period when the automation setting is switched off. They can be undone through the existing Undo mechanism.
- Applied transfer history is visible for the selected reporting period.
- Do not create, edit or delete expense/income transactions to represent budget-only transfers.

## Financial definitions

For category *i* in reporting period *p*:

- **Base budget** = saved category share for that exact reporting period × the same effective period income already used by the Overview (period income plus the existing carryover calculation). Preserve the current distinction between a defined zero/negative period balance and a missing period income; never substitute monthly income when period income is defined.
- **Applied adjustment** = incoming confirmed budget transfers minus outgoing confirmed budget transfers for that category and period.
- **Current planned budget** = base budget + applied adjustment.
- **Actual-to-date** = expense transactions from the period start through min(today, period end). Future-dated expenses are not actuals.
- **Known future expenses** = explicitly entered expense transactions dated after today and no later than period end.
- **Unpaid recurring commitments** = active recurring payments due inside the selected period, not completed, and not already represented by a matching transaction. Match one-to-one by normalized category, due date and amount so a scheduled payment is counted once.
- **Expected spend** = actual-to-date + known future expenses + unpaid recurring commitments + central variable-expense forecast for the remaining dates.
- **Conservative donor spend** = actual-to-date + known future expenses + unpaid recurring commitments + upper variable-expense forecast for the remaining dates.
- **Recipient deficit** = max(0, expected spend − current planned budget).
- **Donor free balance** = max(0, current planned budget − conservative donor spend).

The forecasting engine's future-only forecast fields are used; actual-to-date is added exactly once. Future-dated expenses are also added exactly once. Do not count transactions that already cover recurring payments again as unpaid commitments.

## Donor protection and priority

1. Explicitly protected categories are never automatic donors.
2. “Накопления” is always protected.
3. The virtual **“Нераспределённые средства”** buffer is used first. It is the unassigned remainder of the period budget, not a real expense category and not a transaction. The separately assigned **“Резервные средства”** manual share is protected from automation; only the user can transfer from it manually. “Непредвиденные расходы” is an ordinary user category unless the user explicitly protects it.
4. An ordinary category is eligible when it has historical evidence or current-period activity/commitments and has any positive conservative free balance after actuals, known future expenses, unpaid recurring commitments and its configured protection floor. There is no 5% minimum donor threshold.
5. Preserve priority bands: at least 20%, at least 15%, at least 10%, then any positive balance below 10%. Exhaust higher-priority bands before moving to the next band.
6. Within the same priority band, pool available balances and split the required compensation proportionally across participating categories. Use deterministic largest-remainder rounding so transfer totals match exactly to the kopeck.
7. Do not subtract another global percentage of total period income. Category balances already deduct actual spending and known obligations; an additional 2% of total income can exceed all visible leftovers and incorrectly block compensation.
8. Donor amounts remain limited to forecast-safe balances and configured minimum protection floors. Recipient deficits are processed from largest to smallest. If the total eligible balance is insufficient, show the remaining uncovered amount.

Existing categories whose names clearly represent housing/rent, utilities, loans/credit, insurance, taxes or savings default to protected when no protection field exists in an older backup. The user can explicitly configure ordinary categories as protected in category settings. Explicit stored false/true overrides the name-based default. “Накопления” remains protected regardless of the override.

## Persistence and consistency

- Store confirmed budget transfers in a separate versioned local ledger, keyed by exact period dates. A row records period, source category, destination category, amount, proposal fingerprint and timestamp.
- The ledger is included in local automatic backups, manual JSON backup/restore and Undo snapshots.
- Ledger writes are atomic. Validate category names, period dates, positive finite amounts, fingerprints and duplicate rows before saving.
- The same proposal fingerprint cannot be applied twice. Fingerprints are deterministic from the exact selected period, current planned category amounts, spending/commitment/forecast inputs and protection state, and include a model-version prefix. A new algorithm version may retry a still-uncovered deficit after an older partial transfer; it must calculate from the already-adjusted current category budgets so previously moved money is not duplicated.
- Switching automated recommendations off never deletes ledger rows. Editing/deleting transactions or changing income does not rewrite old expense records. Current-period proposals are recalculated from the latest actual inputs and existing applied adjustments.
- Overview category budget/percent, relevant analytics figures and exported period/month plan amounts must reconcile with the same base plan + ledger adjustments. Expense charts and transaction history must remain actual transaction data and must not include budget-only transfers.

## Non-goals

- No bank sync, cloud service, account creation, network dependency or remote analytics.
- No automatic changes to recorded expense/income rows; automatic budget-only transfers are permitted only when the user has enabled the compensation switch and only after a successful expense write.
- No changes to reporting-period definitions/carryover formulas.
- No changes to approved themes, dialogs or navigation beyond the minimum space needed to present the proposal and donor-protection setting.

## Approaches considered

1. **Represent budget moves as synthetic expense transactions — rejected.** This would pollute actual spending, category charts, history and Excel exports and could be confused with real cash transfers.
2. **Rewrite category percentages when the switch is toggled — rejected.** This couples saved period shares to automation, makes repeated toggles destructive and can restore an outdated plan.
3. **Separate period-scoped budget-transfer ledger with automatic application after a successful expense write — selected.** It changes only category budget availability, leaves real transactions immutable, supports repeat-safe application, Undo, backup/restore and reconciliation across views.

## Acceptance criteria

- The Pixel 8 screenshot scenario (Personal expenses deficit 316 ₽; Products 384 ₽, Transport 93 ₽, Housing 19 ₽, Cafes 14 ₽ and Health 33 ₽ remaining) pools eligible balances across these five categories and fully covers the 316 ₽ deficit, leaving approximately 227 ₽ in total category balances.
- Small positive remainders below 5% are eligible when current activity or history supports the category; no extra 2% of total income is withheld.
- A donor with upcoming rent/utilities/credit/insurance/tax obligations retains those amounts and any explicitly configured minimum protection floor.
- A future expense that matches a recurring commitment is counted once.
- A category with neither usable history nor current-period activity/commitments is not silently treated as a free donor.
- Same-band donors contribute proportionally; priority bands 20% / 15% / 10% / below 10% remain ordered.
- Partial coverage and uncovered remainder are visible.
- The production forecast assembler and category-protection rules, not a calculator-only fixture with all donors forced to unprotected, reproduce the Pixel 8 316 ₽ scenario.
- On-device diagnostics state whether the app detected the 316 ₽ deficit, which categories qualify as donors, what amount each has after commitments/protection floors, whether an old ledger fingerprint blocks application, and any persistence error.
- Applying a proposal updates category budget availability in Overview; actual expenses/income and their totals do not change.
- Reopening the app or toggling the automation setting cannot duplicate or reverse an already-confirmed transfer. The automatic apply effect must be keyed by the calculated proposal itself so persisted-data refreshes cannot change the proposal without re-running the apply decision.
- Undo restores the previous period ledger and category protection settings.
- Backup export/restore preserves the new settings and ledger.
- Unit tests, Release build and established signing-certificate verification pass. Pixel 8 manual acceptance remains required before production merge.
