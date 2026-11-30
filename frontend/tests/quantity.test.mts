// Run with:  node --test frontend/tests/quantity.test.mts   (Node 22.6+ strips the types itself)
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { Form } from 'react-bootstrap';
import {
  MIN_QUANTITY_MESSAGE,
  QUANTITY_INPUT_PROPS,
  WHOLE_QUANTITY_MESSAGE,
  firstQuantityError,
  quantityError,
  wholeQuantitySchema,
} from '../src/utils/quantity.ts';

const accepted = [1, 2, 10, 99999];
const rejectedFraction = [0.01, 1.5, 2.5, 4.01];

test('1, 2 and 10 are accepted by the form schema and the adjust-box check', () => {
  for (const q of accepted) {
    assert.equal(wholeQuantitySchema.safeParse(q).success, true, `schema ${q}`);
    assert.equal(quantityError(q), null, `box ${q}`);
  }
});

test('0 and negatives are refused with the minimum message', () => {
  for (const q of [0, -1, -5]) {
    const r = wholeQuantitySchema.safeParse(q);
    assert.equal(r.success, false, `schema ${q}`);
    assert.equal(r.error?.issues[0].message, MIN_QUANTITY_MESSAGE);
    assert.equal(quantityError(q), MIN_QUANTITY_MESSAGE);
  }
});

test('0.01, 1.5, 2.5 and 4.01 are refused with "Quantity must be a whole number"', () => {
  assert.equal(WHOLE_QUANTITY_MESSAGE, 'Quantity must be a whole number');
  for (const q of rejectedFraction) {
    const r = wholeQuantitySchema.safeParse(q);
    assert.equal(r.success, false, `schema ${q}`);
    assert.equal(r.error?.issues[0].message, WHOLE_QUANTITY_MESSAGE, `schema message ${q}`);
    assert.equal(quantityError(q), WHOLE_QUANTITY_MESSAGE, `box ${q}`);
  }
});

test('an empty box (NaN) is refused, not silently accepted', () => {
  assert.equal(wholeQuantitySchema.safeParse(Number.NaN).success, false);
  assert.equal(quantityError(Number.NaN), WHOLE_QUANTITY_MESSAGE);
});

test('the upper ceiling stays 99999', () => {
  assert.equal(wholeQuantitySchema.safeParse(100000).success, false);
  assert.equal(quantityError(100000), 'Quantity cannot exceed 99999');
});

test('firstQuantityError finds the first bad value in a map of edits', () => {
  assert.equal(firstQuantityError([1, 2, 10]), null);
  assert.equal(firstQuantityError([1, 2.5, 0]), WHOLE_QUANTITY_MESSAGE);
  assert.equal(firstQuantityError([1, 0, 2.5]), MIN_QUANTITY_MESSAGE);
});

test('the rendered quantity input steps by 1 and starts at 1, so the arrow adds 1 (not 0.01)', () => {
  const html = renderToStaticMarkup(createElement(Form.Control, { type: 'number', ...QUANTITY_INPUT_PROPS, max: 99999 }));
  assert.match(html, /type="number"/);
  assert.match(html, /step="1"/);
  assert.match(html, /min="1"/);
  assert.doesNotMatch(html, /step="0\.01"/);
});

test('every quantity box on the four screens uses the shared props and keeps no 0.01 step or minimum', () => {
  const pages = [
    '../src/pages/indents/IndentFormPage.tsx',
    '../src/pages/issue-notes/IssueNoteFormPage.tsx',
    '../src/pages/indents/IndentDetailPage.tsx',
    '../src/pages/issue-notes/IssueNoteDetailPage.tsx',
  ];
  for (const rel of pages) {
    const src = readFileSync(new URL(rel, import.meta.url), 'utf8');
    assert.match(src, /\.\.\.QUANTITY_INPUT_PROPS/, `${rel} spreads QUANTITY_INPUT_PROPS`);
    assert.doesNotMatch(src, /step="0\.01"/, `${rel} has no step 0.01`);
    assert.doesNotMatch(src, /min=\{0\.01\}/, `${rel} has no min 0.01`);
  }
  for (const rel of ['../src/pages/indents/IndentFormPage.tsx', '../src/pages/issue-notes/IssueNoteFormPage.tsx']) {
    const src = readFileSync(new URL(rel, import.meta.url), 'utf8');
    assert.match(src, /wholeQuantitySchema/, `${rel} validates with the shared schema`);
    assert.match(src, /<Form noValidate /, `${rel} lets the schema, not the browser bubble, show the message`);
  }
});
