/**
 * Owner rule (2026-11-29): every indent line, issue-note line and RM / HOD adjusted quantity is a whole number
 * of at least 1 (and at most 99999, the existing sanity ceiling). The server enforces the same rule; this module is
 * the browser side of it. No React, no network, so plain Node can test it (frontend/tests/quantity.test.mts).
 */
import { z } from 'zod';

export const WHOLE_QUANTITY_MESSAGE = 'Quantity must be a whole number';
export const MIN_QUANTITY_MESSAGE = 'Quantity must be at least 1';
export const MAX_QUANTITY_MESSAGE = 'Quantity cannot exceed 99999';

/** The least a line may hold, and what the arrow keys on a number input add or remove. */
export const QUANTITY_MIN = 1;
export const QUANTITY_STEP = 1;
export const QUANTITY_MAX = 99999;

/** Props every quantity number input spreads on, so the arrow step and the lower bound cannot drift apart. */
export const QUANTITY_INPUT_PROPS = { min: QUANTITY_MIN, step: QUANTITY_STEP } as const;

/** Zod schema for a form field holding a quantity (react-hook-form registers it with valueAsNumber). */
export const wholeQuantitySchema = z
  .number({ error: WHOLE_QUANTITY_MESSAGE })
  .int(WHOLE_QUANTITY_MESSAGE)
  .min(QUANTITY_MIN, MIN_QUANTITY_MESSAGE)
  .max(QUANTITY_MAX, MAX_QUANTITY_MESSAGE);

/**
 * The message to show for a quantity typed into a box that is not a form field (the RM / HOD adjust boxes), or
 * null when the value is acceptable. {@code max} is the per-line ceiling the box already shows ("max: 5").
 */
export function quantityError(value: number, max: number = QUANTITY_MAX): string | null {
  if (!Number.isFinite(value) || !Number.isInteger(value)) return WHOLE_QUANTITY_MESSAGE;
  if (value < QUANTITY_MIN) return MIN_QUANTITY_MESSAGE;
  if (value > max) return `Quantity cannot exceed ${max}`;
  return null;
}

/** The first problem across a map of edited quantities, or null when every one is acceptable. */
export function firstQuantityError(values: Iterable<number>, max: number = QUANTITY_MAX): string | null {
  for (const v of values) {
    const err = quantityError(v, max);
    if (err) return err;
  }
  return null;
}
