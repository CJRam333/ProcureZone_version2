/**
 * Pure rules shared by the Indent Report and Issue Note Report pages (UAT round 2, R15 / R16): which filters become
 * request parameters, and how a downloaded file is named. No React, no network - tested with plain Node
 * (frontend/tests/reportFilters.test.mts).
 *
 * The SAME parameters drive the on-screen list and the file download, so a download is always exactly the filtered
 * result the user is looking at (the server applies the same role scope to both).
 */

export interface ReportFilters {
  fromDate: string;
  toDate: string;
  departmentId: string;
  /** issue notes only: issue_note_status as text ("8"), empty = all */
  status?: string;
}

/** The filters that have a value, as request parameters. Empty text means "no filter" and is left out. */
export function reportParams(filters: ReportFilters): Record<string, string> {
  const params: Record<string, string> = {};
  if (filters.fromDate) params.fromDate = filters.fromDate;
  if (filters.toDate) params.toDate = filters.toDate;
  if (filters.departmentId) params.departmentId = filters.departmentId;
  if (filters.status) params.status = filters.status;
  return params;
}

/** The result count: Spring's page object calls it totalElements (it was read as "totalItems", so it showed 0). */
export function pageTotal(page: { totalElements?: number } | null | undefined): number {
  const n = page?.totalElements;
  return typeof n === 'number' && Number.isFinite(n) && n >= 0 ? n : 0;
}

/** The file name from a Content-Disposition header, or {@code fallback}. */
export function filenameFromDisposition(header: string | null | undefined, fallback: string): string {
  if (!header) return fallback;
  const match = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(header);
  if (!match) return fallback;
  let name = match[1].trim();
  try {
    name = decodeURIComponent(name);
  } catch {
    // keep the raw value
  }
  // never let the server's value act as a path
  name = name.replace(/[\\/]/g, '_');
  return name.length > 0 ? name : fallback;
}

/** The file formats a report can be downloaded in, with the format value each endpoint expects. */
export const REPORT_FORMATS = {
  indent: { excel: 'excel', csv: 'csv' },
  issueNote: { excel: 'xlsx', csv: 'csv' },
} as const;

/** The most rows one download can hold (stated on the page; the server cuts the file off here). */
export const REPORT_MAX_ROWS = 50000;
