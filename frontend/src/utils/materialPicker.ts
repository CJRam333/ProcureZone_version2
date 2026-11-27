/**
 * Pure rules for the material picker on the indent and issue-note forms. No React, no network, so they can be
 * tested with plain Node (frontend/tests/materialPicker.test.mts).
 *
 * The backend returns ONE row per material + company, already ranked (description first, then code). These helpers
 * only decide (a) when a result list may be shown at all, (b) the stable React key of a row, and (c) how the
 * company is written.
 */

/** The shape the picker needs from a result row (a subset of MaterialDropdownItem). */
export interface PickerRowLike {
  materialId: number;
  companyId: number | null;
  companyName: string | null;
}

/** Terms are compared trimmed and case-insensitively, the same way the server matches them. */
export function normalizeTerm(term: string | null | undefined): string {
  return (term ?? '').trim().toLowerCase();
}

/**
 * Whether a result list belongs to what the user has typed RIGHT NOW.
 *
 * {@code resultTerm} is the term the list was fetched for; {@code typedTerm} is the text currently in the box.
 * While the user is still typing (debounce pending) or the newer request is in flight, the list on screen
 * belongs to an older term; showing it is exactly the "previously searched materials still appear" fault, so the
 * picker shows "Searching..." instead until the list for the current term arrives.
 */
export function isResultForCurrentTerm(resultTerm: string | null | undefined, typedTerm: string | null | undefined): boolean {
  return normalizeTerm(resultTerm) === normalizeTerm(typedTerm);
}

/** Stable, unique key for a result row: one row per material + company. */
export function pickerRowKey(row: Pick<PickerRowLike, 'materialId' | 'companyId'>): string {
  return `${row.materialId}-${row.companyId ?? 'none'}`;
}

export const NO_COMPANY_LABEL = 'No company mapped';

/** The company as written in the picker row and on the selected line. */
export function companyLabel(row: Pick<PickerRowLike, 'companyName'>): string {
  const name = (row.companyName ?? '').trim();
  return name.length > 0 ? name : NO_COMPANY_LABEL;
}
