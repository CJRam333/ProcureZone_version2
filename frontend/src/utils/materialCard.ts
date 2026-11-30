/**
 * The one card a material is shown as: in a picker result row AND on the selected line of the indent and issue-note
 * forms. Owner rule (2026-11-29): same four elements, same order, whichever place it is in:
 *
 *   1. description  - big, bold, blue heading (the code, with "No description" in grey, when there is none)
 *   2. code | name  - one grey line (just the code when name is empty or the same as the code)
 *   3. company      - as before ("No company mapped" when there is none)
 *   4. stock        - as before: zero or unknown stays red; a fractional stock is shown exactly as it was stored
 *
 * No React and no network, so plain Node can test it (frontend/tests/materialCard.test.mts). Everything comes from
 * the material object passed in; nothing is looked up here.
 */
import { companyLabel } from './materialPicker.ts';

/** What the card needs from a material. A MaterialPickerItem fits as it is. */
export interface MaterialCardSource {
  materialCode?: string | null;
  materialName?: string | null;
  materialDescription?: string | null;
  companyName?: string | null;
  /** Stock as the server sent it. A string is shown untouched; null / undefined means unknown. */
  stockQuantity?: number | string | null;
}

export interface MaterialCardModel {
  /** Element 1: the description, or the code when there is no description. */
  heading: string;
  /** False when the heading is only the code; the card then shows {@link NO_DESCRIPTION_TEXT} in grey under it. */
  hasDescription: boolean;
  /** Element 2: "Code | Name", or just the code when the two are the same (or one is missing). */
  codeLine: string;
  /** Element 3: "Company: <name>" (or "Company: No company mapped"). */
  companyLine: string;
  /** Element 4: "Stock: <value>"; "Stock: N/A" when the stock is unknown. */
  stockLine: string;
  /** True when the stock is zero or unknown: the card draws it red, otherwise green. */
  stockIsZero: boolean;
}

export const NO_DESCRIPTION_TEXT = 'No description';
export const UNKNOWN_STOCK_TEXT = 'N/A';
export const UNNAMED_MATERIAL_TEXT = 'Unnamed material';

function clean(value: string | null | undefined): string {
  return (value ?? '').trim();
}

/** The stock as written: a number is printed as is (3.5 stays 3.5, 0 stays 0); no rounding, no thousands commas. */
export function stockText(stock: number | string | null | undefined): string {
  if (stock === null || stock === undefined) return UNKNOWN_STOCK_TEXT;
  const text = typeof stock === 'number' ? String(stock) : stock.trim();
  if (text === '' || text === 'NaN') return UNKNOWN_STOCK_TEXT;
  return text;
}

function isZeroOrUnknown(stock: number | string | null | undefined): boolean {
  if (stock === null || stock === undefined) return true;
  const n = Number(stock);
  return !Number.isFinite(n) || n <= 0;
}

export function buildMaterialCardModel(source: MaterialCardSource): MaterialCardModel {
  const code = clean(source.materialCode);
  const name = clean(source.materialName);
  const description = clean(source.materialDescription);

  const hasDescription = description.length > 0;
  const heading = hasDescription ? description : code || name || UNNAMED_MATERIAL_TEXT;

  let codeLine: string;
  if (code && name && code.toLowerCase() !== name.toLowerCase()) {
    codeLine = `${code} | ${name}`;
  } else {
    codeLine = code || name;
  }

  return {
    heading,
    hasDescription,
    codeLine,
    companyLine: `Company: ${companyLabel({ companyName: source.companyName ?? null })}`,
    stockLine: `Stock: ${stockText(source.stockQuantity)}`,
    stockIsZero: isZeroOrUnknown(source.stockQuantity),
  };
}
