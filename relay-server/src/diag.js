// The worker sends its newest diagnostic records (last 50 what-happened entries) over the device
// socket so the owner can read them from /v1/diag-log without a device log. Only short scalar
// values are kept here; anything else (objects, long text, unknown keys) is dropped.

export const DIAG_LIMIT = 50;
export const DIAG_CHARS = 16_000;
const KEY = /^[A-Za-z][A-Za-z0-9_]{0,23}$/;
const MAX_VALUE = 96;

function scalar(value) {
  if (typeof value === "number" && Number.isFinite(value)) return value;
  if (typeof value === "boolean") return value;
  if (typeof value === "string") {
    return value.replace(/[\u0000-\u001f\u007f]/g, " ").trim().slice(0, MAX_VALUE);
  }
  return undefined;
}

export function readDiag(raw) {
  if (!Array.isArray(raw)) return [];
  const entries = [];
  for (const item of raw.slice(-DIAG_LIMIT)) {
    if (!item || typeof item !== "object" || Array.isArray(item)) continue;
    const entry = {};
    for (const [key, value] of Object.entries(item)) {
      if (!KEY.test(key)) continue;
      const clean = scalar(value);
      if (clean !== undefined) entry[key] = clean;
    }
    if (typeof entry.event !== "string" || !entry.event) continue;
    entries.push(entry);
  }
  // Keep the newest entries that fit the stored size budget.
  const kept = [];
  let size = 2;
  for (let i = entries.length - 1; i >= 0; i--) {
    const length = JSON.stringify(entries[i]).length + 1;
    if (kept.length && size + length > DIAG_CHARS) break;
    kept.unshift(entries[i]);
    size += length;
  }
  return kept;
}

export function parseDiag(stored) {
  if (typeof stored !== "string" || !stored) return [];
  try {
    const value = JSON.parse(stored);
    return Array.isArray(value) ? value : [];
  } catch {
    return [];
  }
}
