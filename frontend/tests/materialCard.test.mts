// Run with:  node --test frontend/tests/materialCard.test.mts   (Node 22.6+ strips the types itself)
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  buildMaterialCardModel,
  NO_DESCRIPTION_TEXT,
  stockText,
  UNKNOWN_STOCK_TEXT,
} from '../src/utils/materialCard.ts';
import { NO_COMPANY_LABEL } from '../src/utils/materialPicker.ts';

const base = {
  materialCode: 'BEP-CRY-1AC-ELISA',
  materialName: 'Cry1Ac ELISA kit',
  materialDescription: 'Cry1Ac ELISA kit, 96 well plate',
  companyName: 'NSL Seeds',
  stockQuantity: 12,
};

test('description present: it is the heading and there is no "No description" line', () => {
  const m = buildMaterialCardModel(base);
  assert.equal(m.heading, 'Cry1Ac ELISA kit, 96 well plate');
  assert.equal(m.hasDescription, true);
});

test('description empty: the code is the heading and the card says "No description"', () => {
  for (const empty of [null, undefined, '', '   ']) {
    const m = buildMaterialCardModel({ ...base, materialDescription: empty });
    assert.equal(m.heading, 'BEP-CRY-1AC-ELISA');
    assert.equal(m.hasDescription, false);
  }
  assert.equal(NO_DESCRIPTION_TEXT, 'No description');
});

test('code equals name: one grey line with the code only, not "X | X"', () => {
  const m = buildMaterialCardModel({ ...base, materialName: 'BEP-CRY-1AC-ELISA' });
  assert.equal(m.codeLine, 'BEP-CRY-1AC-ELISA');
  const sameButCase = buildMaterialCardModel({ ...base, materialName: 'bep-cry-1ac-elisa' });
  assert.equal(sameButCase.codeLine, 'BEP-CRY-1AC-ELISA');
});

test('code differs from name: "Code | Name"', () => {
  assert.equal(buildMaterialCardModel(base).codeLine, 'BEP-CRY-1AC-ELISA | Cry1Ac ELISA kit');
});

test('a missing code or name leaves the other one alone', () => {
  assert.equal(buildMaterialCardModel({ ...base, materialName: '' }).codeLine, 'BEP-CRY-1AC-ELISA');
  assert.equal(buildMaterialCardModel({ ...base, materialCode: '' }).codeLine, 'Cry1Ac ELISA kit');
});

test('company present is shown, company missing says so', () => {
  assert.equal(buildMaterialCardModel(base).companyLine, 'Company: NSL Seeds');
  for (const missing of [null, undefined, '', '  ']) {
    assert.equal(buildMaterialCardModel({ ...base, companyName: missing }).companyLine, `Company: ${NO_COMPANY_LABEL}`);
  }
});

test('stock zero stays red and is shown as 0', () => {
  const m = buildMaterialCardModel({ ...base, stockQuantity: 0 });
  assert.equal(m.stockLine, 'Stock: 0');
  assert.equal(m.stockIsZero, true);
});

test('stock above zero is not red', () => {
  const m = buildMaterialCardModel({ ...base, stockQuantity: 12 });
  assert.equal(m.stockLine, 'Stock: 12');
  assert.equal(m.stockIsZero, false);
});

test('fractional stock is shown exactly as stored (no rounding, no commas)', () => {
  assert.equal(buildMaterialCardModel({ ...base, stockQuantity: 3.5 }).stockLine, 'Stock: 3.5');
  assert.equal(buildMaterialCardModel({ ...base, stockQuantity: 5.1 }).stockLine, 'Stock: 5.1');
  assert.equal(buildMaterialCardModel({ ...base, stockQuantity: 0.25 }).stockLine, 'Stock: 0.25');
  assert.equal(buildMaterialCardModel({ ...base, stockQuantity: 12345.5 }).stockLine, 'Stock: 12345.5');
  assert.equal(buildMaterialCardModel({ ...base, stockQuantity: 3.5 }).stockIsZero, false);
  // a stock that arrives as text is shown untouched
  assert.equal(stockText('2.50'), '2.50');
});

test('unknown stock reads N/A and is red', () => {
  for (const unknown of [null, undefined]) {
    const m = buildMaterialCardModel({ ...base, stockQuantity: unknown });
    assert.equal(m.stockLine, `Stock: ${UNKNOWN_STOCK_TEXT}`);
    assert.equal(m.stockIsZero, true);
  }
});

test('the picker row and the selected line are the same model for the same material', () => {
  // the picker passes the result row; the selected line passes the same fields kept in form state
  const pickerRow = { ...base, materialId: 9, companyId: 2, plantId: null, plantName: null };
  const selected = {
    materialCode: pickerRow.materialCode,
    materialName: pickerRow.materialName,
    materialDescription: pickerRow.materialDescription,
    companyName: pickerRow.companyName,
    stockQuantity: pickerRow.stockQuantity,
  };
  assert.deepEqual(buildMaterialCardModel(pickerRow), buildMaterialCardModel(selected));
});

test('both forms show a material only through <MaterialCard>, and the form state keeps the real description', () => {
  for (const rel of ['../src/pages/indents/IndentFormPage.tsx', '../src/pages/issue-notes/IssueNoteFormPage.tsx']) {
    const src = readFileSync(new URL(rel, import.meta.url), 'utf8');
    const cards = src.match(/<MaterialCard\b/g) ?? [];
    assert.equal(cards.length, 2, `${rel}: one card in the picker row, one on the selected line`);
    // the old fault: the NAME was written into the field called materialDescription on selection
    assert.doesNotMatch(src, /materialDescription`?\}?,\s*item\.materialName/, `${rel} must not store the name as the description`);
    assert.match(src, /materialName/, `${rel} keeps materialName in form state`);
  }
});
