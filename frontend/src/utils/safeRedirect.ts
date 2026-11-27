/**
 * Return-to-page after login (used by the direct links in workflow mails).
 *
 * Only RELATIVE IN-APP paths are accepted ("/indents/715", "/issue-notes/42?x=1"): anything that could leave this
 * site (a scheme, "//host", a backslash, control characters) is rejected and the caller falls back to the
 * dashboard, so a crafted value can never turn the login page into an open redirect. The link in the mail carries
 * only the document id, never a token; opening it still needs a login and still passes the same route guards.
 */

const STORAGE_KEY = 'postLoginPath';
const MAX_LENGTH = 2000;
const DEFAULT_TARGET = '/dashboard';

function hasControlOrSpace(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f) {
      return true;
    }
  }
  return false;
}

/** The path to return to, or null if {@code candidate} is not a safe in-app path (or is the login page itself). */
export function safeRedirectPath(candidate: unknown): string | null {
  let value: string | null = null;
  if (typeof candidate === 'string') {
    value = candidate;
  } else if (candidate && typeof candidate === 'object') {
    // a react-router Location: { pathname, search, hash }
    const loc = candidate as { pathname?: unknown; search?: unknown; hash?: unknown };
    if (typeof loc.pathname === 'string') {
      value = loc.pathname
        + (typeof loc.search === 'string' ? loc.search : '')
        + (typeof loc.hash === 'string' ? loc.hash : '');
    }
  }
  if (value === null || value.length === 0 || value.length > MAX_LENGTH) {
    return null;
  }
  // must be a single-slash absolute path: no "//host", no "/\host", no backslashes, no control chars or spaces
  if (value[0] !== '/' || value[1] === '/' || value[1] === '\\' || value.includes('\\') || hasControlOrSpace(value)) {
    return null;
  }
  try {
    const parsed = new URL(value, 'http://in-app.invalid');
    if (parsed.origin !== 'http://in-app.invalid') {
      return null;
    }
    const path = parsed.pathname + parsed.search + parsed.hash;
    if (path === '/login' || path.startsWith('/login/') || path.startsWith('/login?')) {
      return null;
    }
    return path;
  } catch {
    return null;
  }
}

/** Remember where the user was when a hard logout is about to send them to /login (session ended mid-use). */
export function rememberPostLoginPath(path: string): void {
  const safe = safeRedirectPath(path);
  if (!safe) {
    return;
  }
  try {
    sessionStorage.setItem(STORAGE_KEY, safe);
  } catch {
    // storage unavailable (private mode / blocked): the redirect is a convenience, so just skip it
  }
}

/**
 * Where to go after a successful login: the page the route guard sent the user away from
 * ({@code routerFrom}, the router state), else the page remembered at a forced logout, else the dashboard.
 * The remembered value is consumed (cleared) either way.
 */
export function takePostLoginTarget(routerFrom: unknown): string {
  let remembered: string | null = null;
  try {
    remembered = sessionStorage.getItem(STORAGE_KEY);
    sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    remembered = null;
  }
  return safeRedirectPath(routerFrom) ?? safeRedirectPath(remembered) ?? DEFAULT_TARGET;
}
