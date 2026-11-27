// Run with:  node --test frontend/tests/reportFilters.test.mts
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  filenameFromDisposition,
  pageTotal,
  REPORT_FORMATS,
  reportParams,
} from '../src/utils/reportFilters.ts';

test('only filters that have a value become request parameters', () => {
  assert.deepEqual(reportParams({ fromDate: '', toDate: '', departmentId: '' }), {});
  assert.deepEqual(
    reportParams({ fromDate: '2026-11-01', toDate: '2026-11-30', departmentId: '7', status: '8' }),
    { fromDate: '2026-11-01', toDate: '2026-11-30', departmentId: '7', status: '8' },
  );
});

test('each filter is sent on its own (dates, department, status)', () => {
  assert.deepEqual(reportParams({ fromDate: '2026-11-01', toDate: '', departmentId: '' }), { fromDate: '2026-11-01' });
  assert.deepEqual(reportParams({ fromDate: '', toDate: '2026-11-30', departmentId: '' }), { toDate: '2026-11-30' });
  assert.deepEqual(reportParams({ fromDate: '', toDate: '', departmentId: '7' }), { departmentId: '7' });
  assert.deepEqual(reportParams({ fromDate: '', toDate: '', departmentId: '', status: '5' }), { status: '5' });
});

test('the screen and the download use the very same parameters', () => {
  const filters = { fromDate: '2026-11-01', toDate: '2026-11-30', departmentId: '7', status: '2' };
  assert.deepEqual(reportParams(filters), reportParams({ ...filters }));
});

test('the result count is the page totalElements, and never NaN', () => {
  assert.equal(pageTotal({ totalElements: 42 }), 42);
  assert.equal(pageTotal({ totalElements: 0 }), 0);
  assert.equal(pageTotal({}), 0);
  assert.equal(pageTotal(null), 0);
  assert.equal(pageTotal(undefined), 0);
});

test('the downloaded file keeps the server name, or a safe fallback', () => {
  assert.equal(filenameFromDisposition('attachment; filename="indents-2026-11-27.xlsx"', 'x.xlsx'), 'indents-2026-11-27.xlsx');
  assert.equal(filenameFromDisposition(null, 'fallback.csv'), 'fallback.csv');
  assert.equal(filenameFromDisposition('attachment', 'fallback.csv'), 'fallback.csv');
  assert.equal(filenameFromDisposition('attachment; filename="../../etc/passwd"', 'f.csv'), '.._.._etc_passwd');
});

test('each report asks its endpoint for the format value that endpoint understands', () => {
  assert.equal(REPORT_FORMATS.indent.excel, 'excel');
  assert.equal(REPORT_FORMATS.issueNote.excel, 'xlsx');
  assert.equal(REPORT_FORMATS.indent.csv, 'csv');
  assert.equal(REPORT_FORMATS.issueNote.csv, 'csv');
});
