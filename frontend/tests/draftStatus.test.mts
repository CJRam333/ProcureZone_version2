// Run with:  node --test frontend/tests/draftStatus.test.mts
// The frontend never derives a status: every screen shows the backend's displayStatus. These tests pin the
// two frontend pieces of the "Draft" fix: the badge colour and the list-filter definitions.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { INDENT_STATUS_COLORS } from '../src/constants/indentStatus.ts';

const listPage = readFileSync(new URL('../src/pages/indents/IndentsListPage.tsx', import.meta.url), 'utf8');

test('Draft has its own badge colour, not the amber of a submitted indent', () => {
  assert.equal(INDENT_STATUS_COLORS['Draft'], 'secondary');
  assert.notEqual(INDENT_STATUS_COLORS['Draft'], INDENT_STATUS_COLORS['Pending RM Approval']);
});

test('a submitted indent keeps its colour', () => {
  assert.equal(INDENT_STATUS_COLORS['Pending RM Approval'], 'warning');
});

test('the Draft and Pending RM Approval filters differ only by indent_status (1 vs 2)', () => {
  assert.match(listPage, /'Draft':\s*\{ status: 1, approvedStatus: 1, finalStatus: 1, procurementStatus: 1 \}/);
  assert.match(listPage, /'Pending RM Approval':\s*\{ status: 2, approvedStatus: 1, finalStatus: 1, procurementStatus: 1 \}/);
});

test('the status dropdown offers Draft, and the handler sends the status column', () => {
  assert.match(listPage, /<option value="Draft">Draft<\/option>/);
  assert.match(listPage, /status: filters\.status as IndentSearchParams\['status'\]/);
});

test('the list page never relabels a status itself: it shows the backend displayStatus', () => {
  assert.match(listPage, /const ds: string \| undefined = \(item as any\)\.displayStatus;/);
  assert.doesNotMatch(listPage, /=== 'Pending RM Approval'/);
});
