// Run with:  node --test frontend/tests/pendingWork.test.mts
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { pendingCountText, pendingDetailPath, pendingTilePath } from '../src/utils/pendingWork.ts';

test('a clickable tile opens its list; a monitoring-only tile opens nothing', () => {
  assert.equal(pendingTilePath({ key: 'rm-indents', clickable: true }), '/dashboard/pending/rm-indents');
  assert.equal(pendingTilePath({ key: 'admin-rm-indents', clickable: false }), null);
});

test('the tile key is encoded so it can never change the route', () => {
  assert.equal(pendingTilePath({ key: 'a/../b', clickable: true }), '/dashboard/pending/a%2F..%2Fb');
});

test('a pending document opens its detail page', () => {
  assert.equal(pendingDetailPath({ type: 'INDENT', id: 715 }), '/indents/715');
  assert.equal(pendingDetailPath({ type: 'ISSUE_NOTE', id: 42 }), '/issue-notes/42');
});

test('the tile number is always a plain non-negative whole number', () => {
  assert.equal(pendingCountText(0), '0');
  assert.equal(pendingCountText(7), '7');
  assert.equal(pendingCountText(null), '0');
  assert.equal(pendingCountText(undefined), '0');
  assert.equal(pendingCountText(NaN), '0');
  assert.equal(pendingCountText(-3), '0');
});
