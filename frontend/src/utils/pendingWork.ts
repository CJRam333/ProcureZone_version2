/**
 * Small pure rules for the dashboard "pending work" tiles (D13). No React, no network, so they are tested with
 * plain Node (frontend/tests/pendingWork.test.mts).
 */

export interface PendingTileLike {
  key: string;
  label: string;
  count: number;
  clickable: boolean;
}

export interface PendingItemLike {
  type: string; // "INDENT" | "ISSUE_NOTE"
  id: number;
}

/** Where a tile opens, or null for a monitoring-only tile (it shows a number and opens nothing). */
export function pendingTilePath(tile: Pick<PendingTileLike, 'key' | 'clickable'>): string | null {
  return tile.clickable ? `/dashboard/pending/${encodeURIComponent(tile.key)}` : null;
}

/** The detail page of a pending document. */
export function pendingDetailPath(item: PendingItemLike): string {
  return item.type === 'INDENT' ? `/indents/${item.id}` : `/issue-notes/${item.id}`;
}

/** The number shown on a tile: a whole non-negative number, never blank or NaN. */
export function pendingCountText(count: number | null | undefined): string {
  return typeof count === 'number' && Number.isFinite(count) && count >= 0 ? String(Math.trunc(count)) : '0';
}
