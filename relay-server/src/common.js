import { signingKey } from "./bootstrap-key.js";
export const DAY = 86_400_000;
export const JOB_LIFETIME = 15 * 60_000;
// Direct-control sessions (phone operator) carry long editing work across one job.
export const DIRECT_SESSION_LIFETIME = 60 * 60_000;
export const PHOTO_LIMIT = 15 * 1024 * 1024;
export const PHOTO_TYPES = new Set(["image/jpeg", "image/png", "image/webp", "image/gif"]);

// The photo name is only a gallery display name; keep it a plain file name.
export function photoName(raw, mime) {
  const ext = mime === "image/png" ? ".png" : mime === "image/webp" ? ".webp" : mime === "image/gif" ? ".gif" : ".jpg";
  let base = String(raw || "").replace(/[\\/:*?"<>|\u0000-\u001f\u007f]/g, "").replace(/\.+$/, "").trim().slice(0, 96);
  if (!base) base = "photo";
  if (base.toLowerCase().endsWith(ext)) base = base.slice(0, -ext.length) || "photo";
  return base + ext;
}

export function photoSignature(mime, bytes) {
  if (mime === "image/jpeg") return bytes.length > 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff;
  if (mime === "image/png") return bytes.length > 8 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47;
  if (mime === "image/gif") return bytes.length > 6 && bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x38;
  if (mime === "image/webp") return bytes.length > 12 && bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 && bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50;
  return false;
}
export const TERMINAL = new Set(["DONE", "FAILED", "CANCELLED", "EXPIRED", "OUTCOME_UNKNOWN"]);
export const SCOPES = ["devices.read", "commands.read", "commands.write", "approvals.write"];
export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export class Fault extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

export function check(condition, status, code) {
  if (!condition) throw new Fault(status, code);
}

export function json(value, status = 200, extra = {}) {
  return Response.json(value, { status, headers: { "Cache-Control": "no-store", ...extra } });
}

export function failure(error) {
  if (!(error instanceof Fault)) throw error;
  return json({ code: error.code, message: error.message }, error.status,
    error.status === 429 ? { "Retry-After": "60" } : {});
}

export function fields(body, allowed) {
  check(body && typeof body === "object" && !Array.isArray(body) &&
    Object.keys(body).every(k => allowed.includes(k)), 400, "INVALID_FIELDS");
}

export function string(value, max, min = 1) {
  check(typeof value === "string" && value.trim().length >= min && value.length <= max, 400, "INVALID_TEXT");
  return value;
}

export function id(value) {
  check(typeof value === "string" && UUID.test(value), 400, "INVALID_ID");
  return value.toLowerCase();
}

export async function bodyText(request, limit = 24_576) {
  check(Number(request.headers.get("content-length") || 0) <= limit, 413, "BODY_TOO_LARGE");
  if (!request.body) return "";
  const reader = request.body.getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > limit) {
      await reader.cancel();
      throw new Fault(413, "BODY_TOO_LARGE");
    }
    chunks.push(value);
  }
  return new Blob(chunks).text();
}

export function parse(text) {
  try { return JSON.parse(text); } catch { throw new Fault(400, "INVALID_JSON"); }
}

export function b64(bytes) {
  return btoa(String.fromCharCode(...new Uint8Array(bytes))).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

export function unb64(value) {
  return Uint8Array.from(atob(value.replaceAll("-", "+").replaceAll("_", "/")), c => c.charCodeAt(0));
}

export const random = () => b64(crypto.getRandomValues(new Uint8Array(32)));
export const digest = async text => b64(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));

export async function seal(env, purpose, claims, lifetimeMs) {
  const exp = purpose === "delegate" && lifetimeMs === null ? null : Date.now() + lifetimeMs;
  const data = b64(new TextEncoder().encode(JSON.stringify({ ...claims, purpose, exp })));
  return data + "." + b64(await crypto.subtle.sign("HMAC", await signingKey(env), new TextEncoder().encode(data)));
}

export async function open(env, purpose, token) {
  const key = await signingKey(env);
  try {
    const [data, signature, extra] = token.split(".");
    if (!data || !signature || extra !== undefined || token.length > 8192) throw Error();
    if (!await crypto.subtle.verify("HMAC", key, unb64(signature), new TextEncoder().encode(data))) throw Error();
    const claims = JSON.parse(new TextDecoder().decode(unb64(data)));
    if (claims.purpose !== purpose || (!(purpose === "delegate" && claims.exp === null) &&
        (!Number.isSafeInteger(claims.exp) || claims.exp <= Date.now()))) throw Error();
    return claims;
  } catch { throw new Fault(401, "INVALID_OR_EXPIRED_TOKEN"); }
}

export function bearer(request) {
  const auth = request.headers.get("Authorization") || "";
  check(auth.startsWith("Bearer "), 401, "BEARER_REQUIRED");
  return auth.slice(7);
}
