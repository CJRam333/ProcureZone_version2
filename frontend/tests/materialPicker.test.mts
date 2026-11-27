// Run with:  node --test frontend/tests/materialPicker.test.mts   (Node 22.6+ strips the types itself)
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  companyLabel,
  isResultForCurrentTerm,
  NO_COMPANY_LABEL,
  normalizeTerm,
  pickerRowKey,
} from '../src/utils/materialPicker.ts';

test('terms compare trimmed and case-insensitively', () => {
  assert.equal(normalizeTerm('  KiT '), 'kit');
  assert.equal(normalizeTerm(null), '');
  assert.equal(normalizeTerm(undefined), '');
});

test('a list for an older term is never shown for the current one (S9)', () => {
  // user typed "kit", results arrived; now typing "tube" - the "kit" list must not render under "tube"
  assert.equal(isResultForCurrentTerm('kit', 'tube'), false);
  // debounce still pending: box says "tubes", the list on screen is for "tube"
  assert.equal(isResultForCurrentTerm('tube', 'tubes'), false);
  // the list that matches what is typed is shown (case and spaces do not matter)
  assert.equal(isResultForCurrentTerm('tube', '  TUBE '), true);
  // cleared box: only the empty-term list may show
  assert.equal(isResultForCurrentTerm('kit', ''), false);
  assert.equal(isResultForCurrentTerm('', ''), true);
  assert.equal(isResultForCurrentTerm(undefined, ''), true);
});

test('out-of-order responses: only the response for the latest term is accepted', () => {
  // simulate three requests; the slow first one resolves last
  const typedNow = 'master mix';
  const responses: { term: string; rows: string[] }[] = [
    { term: 'master mix', rows: ['current'] },
    { term: 'mas', rows: ['stale-1'] },
    { term: 'master', rows: ['stale-2'] },
  ];
  const shown = responses.filter((r) => isResultForCurrentTerm(r.term, typedNow)).flatMap((r) => r.rows);
  assert.deepEqual(shown, ['current']);
});

test('row keys are unique per material + company and stable', () => {
  const rows = [
    { materialId: 234, companyId: 1 },
    { materialId: 234, companyId: 2 },
    { materialId: 234, companyId: 3 },
    { materialId: 15, companyId: null },
  ];
  const keys = rows.map(pickerRowKey);
  assert.equal(new Set(keys).size, rows.length);
  assert.equal(pickerRowKey({ materialId: 234, companyId: 1 }), '234-1');
  assert.equal(pickerRowKey({ materialId: 15, companyId: null }), '15-none');
});

test('the company is always written, with a clear label when none is mapped (S11)', () => {
  assert.equal(companyLabel({ companyName: 'Pravardhan Seeds Pvt Ltd' }), 'Pravardhan Seeds Pvt Ltd');
  assert.equal(companyLabel({ companyName: '  Prabhat Agri Gentics Pvt Ltd ' }), 'Prabhat Agri Gentics Pvt Ltd');
  assert.equal(companyLabel({ companyName: null }), NO_COMPANY_LABEL);
  assert.equal(companyLabel({ companyName: '   ' }), NO_COMPANY_LABEL);
});
