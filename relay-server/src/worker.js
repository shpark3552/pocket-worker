import { legacySetup } from "./setup.js";
import { isDeviceOwner } from "./pair-login.js";
const initialized = new WeakSet();

async function setupState(env) {
  if (legacySetup(env) || initialized.has(env)) return {ready:true};
  const result=await env.REGISTRY.getByName("registration").fetch("https://relay.internal/internal/setup-state");
  const state=await result.json();
  if (state.ready) initialized.add(env);
  return state;
}

import { bearer, bodyText, check, digest, failure, fields, id, open, parse, UUID } from "./common.js";
import { prefix as delegatePrefix } from "./delegates.js";
import { sessionRoute } from "./direct-control.js";
import actionSpec from "../openapi.yaml";
import { accessCookie, readCookie, sameOrigin } from "./browser-session.js";
export { OwnerRelay } from "./owner-relay.js";
export { Registry } from "./registry.js";

async function ownerRequest(env,owner,request,headers,withBody) {
  const body=withBody ? await bodyText(request) : undefined;
  headers.delete("Content-Length");headers.delete("Transfer-Encoding");
  return env.OWNERS.getByName(owner).fetch(new Request(request.url,{method:request.method,headers,body}));
}

// One-tap updater: the fork's latest GitHub Release manifest (release.json asset) for the tablet app.
const RELEASE_REPO = "shpark3552/pocket-worker";
const RELEASE_APK_PREFIX = `https://github.com/${RELEASE_REPO}/releases/download/`;
const RELEASE_TTL_MS = 300_000;
let releaseCache = { at: 0, body: null };

async function fetchReleaseFromApi(headers) {
  const list = await fetch(`https://api.github.com/repos/${RELEASE_REPO}/releases?per_page=10`, { headers });
  if (!list.ok) throw new Error("github releases " + list.status);
  const releases = await list.json();
  for (const rel of Array.isArray(releases) ? releases : []) {
    if (!rel || rel.draft) continue;
    const tag = String(rel.tag_name || "");
    if (!/^v\d+\.\d+\.\d+(?:-(?:beta|alpha|rc)\.\d+)?$/.test(tag)) continue;
    const assets = Array.isArray(rel.assets) ? rel.assets : [];
    const apk = assets.find(a => /\.apk$/.test(String(a.name)) && String(a.browser_download_url || "").startsWith(RELEASE_APK_PREFIX));
    if (!apk) continue;
    let manifest = null;
    const manifestAsset = assets.find(a => a.name === "release.json");
    if (manifestAsset) {
      try {
        const res = await fetch(manifestAsset.browser_download_url, { headers: { "User-Agent": "pocket-worker-relay" }, redirect: "follow" });
        if (res.ok) manifest = await res.json();
      } catch { manifest = null; }
    }
    const beta = /-(?:beta|alpha|rc)\.(\d+)$/.exec(tag);
    const versionName = typeof manifest?.versionName === "string" && manifest.versionName ? manifest.versionName : tag.slice(1);
    const versionCode = Number.isSafeInteger(manifest?.versionCode) ? manifest.versionCode : beta ? Number(beta[1]) : 0;
    let sha256 = typeof manifest?.sha256 === "string" ? manifest.sha256.toLowerCase() : "";
    if (!/^[0-9a-f]{64}$/.test(sha256)) sha256 = "";
    const size = Number.isFinite(manifest?.size) ? manifest.size : Number.isFinite(apk.size) ? apk.size : 0;
    return { versionName, versionCode, tag, apkUrl: apk.browser_download_url, size, sha256,
      publishedAt: rel.published_at || null, notes: String(rel.body || "").slice(0, 800) };
  }
  return null;
}

// GitHub's REST API allows 60 unauthenticated requests per hour per IP and Cloudflare Workers share
// egress IPs, so the API often answers 403 (rate limited). The releases atom feed has no such limit,
// lists prereleases too, and every build publishes release.json next to the APK, so the tag from the
// feed is enough to build the same answer.
async function fetchReleaseFromFeed() {
  const feed = await fetch(`https://github.com/${RELEASE_REPO}/releases.atom`, { headers: { "Accept": "application/atom+xml", "User-Agent": "pocket-worker-relay" } });
  if (!feed.ok) throw new Error("github releases feed " + feed.status);
  const xml = await feed.text();
  for (const entry of xml.split("<entry>").slice(1)) {
    const link = /<link[^>]*href="https:\/\/github\.com\/shpark3552\/pocket-worker\/releases\/tag\/(v\d+\.\d+\.\d+(?:-(?:beta|alpha|rc)\.\d+)?)"/.exec(entry);
    if (!link) continue;
    const tag = link[1];
    const assetBase = `${RELEASE_APK_PREFIX}${tag}/`;
    let manifest = null;
    try {
      const res = await fetch(`${assetBase}release.json`, { headers: { "User-Agent": "pocket-worker-relay" }, redirect: "follow" });
      if (res.ok) manifest = await res.json();
    } catch { manifest = null; }
    if (!manifest || typeof manifest.apk !== "string" || typeof manifest.sha256 !== "string") continue;
    const apkName = String(manifest.apk).replace(/[^0-9A-Za-z._-]/g, "");
    const sha256 = String(manifest.sha256).toLowerCase();
    const beta = /-(?:beta|alpha|rc)\.(\d+)$/.exec(tag);
    const versionName = typeof manifest.versionName === "string" && manifest.versionName ? manifest.versionName : tag.slice(1);
    const versionCode = Number.isSafeInteger(manifest.versionCode) ? manifest.versionCode : beta ? Number(beta[1]) : 0;
    if (!apkName.endsWith(".apk") || !/^[0-9a-f]{64}$/.test(sha256) || !(versionCode > 0)) continue;
    const size = Number.isFinite(manifest.size) ? manifest.size : 0;
    const published = /<updated>([^<]+)<\/updated>/.exec(entry);
    return { versionName, versionCode, tag, apkUrl: assetBase + apkName, size, sha256,
      publishedAt: published ? published[1] : null, notes: "" };
  }
  return null;
}

async function fetchRelease() {
  const headers = { "Accept": "application/vnd.github+json", "User-Agent": "pocket-worker-relay", "X-GitHub-Api-Version": "2022-11-28" };
  let viaApi = null;
  try { viaApi = await fetchReleaseFromApi(headers); } catch { viaApi = null; }
  if (viaApi) return viaApi;
  return await fetchReleaseFromFeed();
}

function releaseResponse(body) {
  return new Response(JSON.stringify(body), { headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "public, max-age=60" } });
}

async function appRelease(request, ctx) {
  const now = Date.now();
  if (releaseCache.body && now - releaseCache.at < RELEASE_TTL_MS) return releaseResponse(releaseCache.body);
  const key = new Request(new URL("/app-release", request.url).toString(), { method: "GET" });
  let cache = null;
  try { cache = caches.default; } catch { cache = null; }
  if (cache) {
    try {
      const hit = await cache.match(key);
      if (hit) { const body = await hit.json(); releaseCache = { at: now, body }; return releaseResponse(body); }
    } catch { /* cache unavailable */ }
  }
  let body = null;
  try { body = await fetchRelease(); } catch { body = null; }
  if (!body) {
    if (releaseCache.body) return releaseResponse(releaseCache.body);
    return Response.json({ code: "RELEASE_UNAVAILABLE", message: "RELEASE_UNAVAILABLE" }, { status: 503, headers: { "Cache-Control": "no-store" } });
  }
  releaseCache = { at: now, body };
  if (cache) {
    try { ctx.waitUntil(cache.put(key, new Response(JSON.stringify(body), { headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "public, max-age=300" } }))); } catch { /* cache unavailable */ }
  }
  return releaseResponse(body);
}

export default {
  async fetch(request, env, ctx) {
    try {
      const path = new URL(request.url).pathname;
      if (request.method === "GET" && path === "/openapi.yaml") {
        const sourceOrigin = actionSpec.match(/^\s*-\s+url:\s*(https:\/\/[^\s]+)\s*$/m)[1];
        return new Response(actionSpec.replaceAll(sourceOrigin, new URL(request.url).origin),
          {headers:{"Content-Type":"application/yaml; charset=utf-8","Cache-Control":"public, max-age=300"}});
      }

      const headers = new Headers(request.headers);
      for (const k of ["X-Device", "X-Generation", "X-Expires", "X-Peer","X-Delegate-Id","X-Manage-Owner","X-Scope-Device","X-Can-Register","X-Can-Manage-Delegates"]) headers.delete(k);
      const explicit = headers.get("Authorization") || "";
      if(path==="/setup") {
        check(!explicit,403,"SETUP_LOCKED");
        headers.set("X-Peer",request.headers.get("CF-Connecting-IP") || "local");
        return env.REGISTRY.getByName("registration").fetch(new Request(request,{headers}));
      }
      const ready=await setupState(env);
      if(path==="/health" && request.method==="GET") return Response.json({app:"pocket-worker",version:1,setup:ready.ready?"ready":ready.canSetup?"required":"deployment_incomplete"},{headers:{"Cache-Control":"no-store"}});
      if(path==="/" && request.method==="GET") return ready.ready ? env.ASSETS.fetch(request) : new Response(null,{status:303,headers:{Location:"/setup","Cache-Control":"no-store"}});
      check(ready.ready,503,"SETUP_REQUIRED");
      if (path === "/app-release" && request.method === "GET") return await appRelease(request, ctx);
      if(path==="/control" && request.method==="GET") return env.ASSETS.fetch(new Request(new URL("/delegate",request.url),request));
      if (explicit.startsWith("Bearer " + delegatePrefix)) {
        const claims = await open(env,"delegate",explicit.slice(7 + delegatePrefix.length));
        headers.delete("Authorization");headers.delete("Cookie");
        headers.set("X-Delegate-Id",claims.id);
        const jobWrite=path==="/jobs" || /^\/jobs\/[^/]+\/(cancel|actions|approve|answer)$/.test(path) || sessionRoute(path,request.method);
        return await ownerRequest(env,claims.owner,request,headers,request.method==="POST" && jobWrite);
      }
      if (path === "/delegates" || path.startsWith("/delegates/")) {
        check(!explicit,403,"ADMIN_WEB_ONLY");
        const claims=await open(env,"controller",readCookie(request,accessCookie));
        check(claims.client === "pocket-worker-web",401,"WEB_LOGIN_REQUIRED");
        check(!claims.onlyDevice,403,"ACCOUNT_ADMIN_REQUIRED");
        if(request.method!=="GET")sameOrigin(request);
        headers.delete("Cookie"); headers.set("X-Manage-Owner",claims.owner);
        return await ownerRequest(env,claims.owner,request,headers,request.method==="POST" && (path==="/delegates" || path==="/delegates/link"));
      }
      if (!headers.has("Authorization") && (path.startsWith("/v1/") || path === "/status" || path === "/controller/pairings/claim" || path === "/jobs" || path.startsWith("/jobs/"))) {
        const token = readCookie(request, accessCookie);
        if (token) {
          if (request.method !== "GET" || headers.get("Upgrade")) sameOrigin(request);
          headers.set("Authorization", "Bearer " + token);
          request = new Request(request, { headers });
        }
      }
      if (path === "/admin/usage" && request.method === "GET") {
        check(env.USAGE_ADMIN_KEY?.length >= 32 && await digest(bearer(request)) === await digest(env.USAGE_ADMIN_KEY), 403, "ADMIN_ONLY");
        return env.REGISTRY.getByName("registration").fetch(request);
      }
      if (path.startsWith("/oauth/") || path.startsWith("/web/") || path.startsWith("/device/") || path === "/setup/gpt" || path === "/controller/pairings/claim" || path.startsWith("/controller/pairings/native/")) {
        headers.set("X-Peer", request.headers.get("CF-Connecting-IP") || "local");
        return env.REGISTRY.getByName("registration").fetch(new Request(request, { headers }));
      }
      if (path === "/jobs" || path.startsWith("/jobs/")) {
        const claims=await open(env,"controller",bearer(request));
        check(!claims.webDirect,403,"DIRECT_SESSION_REQUIRED");
        if(claims.onlyDevice) headers.set("X-Scope-Device",claims.onlyDevice);
        const pieces=path.split("/");
        let dest, needed, body;
        if(path==="/jobs" && request.method==="POST"){dest="/v1/commands";needed="commands.write";}
        else if(UUID.test(pieces[2]) && pieces.length===3 && request.method==="GET"){dest="/v1/commands/"+pieces[2];needed="commands.read";}
        else if(UUID.test(pieces[2]) && pieces.length===4 && pieces[3]==="cancel" && request.method==="POST"){dest="/v1/commands/"+pieces[2]+"/cancel";needed="commands.write";}
        else if(UUID.test(pieces[2]) && pieces.length===4 && pieces[3]==="approve" && request.method==="POST"){
          needed="approvals.write";
          check(claims.scopes.includes(needed),403,"SCOPE");
          const vote=parse(await bodyText(request));
          fields(vote,["approvalId","observationId","actionDigest"]);
          dest="/v1/commands/"+pieces[2]+"/approvals/"+id(vote.approvalId);
          body=JSON.stringify({decision:"APPROVE",observationId:vote.observationId,actionDigest:vote.actionDigest});
        }
        check(dest,404,"NOT_FOUND");check(claims.scopes.includes(needed),403,"SCOPE");
        headers.delete("Authorization");headers.delete("Cookie");
        if(request.method==="POST" && body===undefined)body=await bodyText(request);
        headers.delete("Content-Length");headers.delete("Transfer-Encoding");
        return env.OWNERS.getByName(claims.owner).fetch(new Request(new URL(dest,request.url),{method:request.method,headers,body}));
      }
      const [, version, group, item, action, interaction, ...rest] = path.split("/");
      check((version === "v1" && !rest.length) || path === "/status", 404, "NOT_FOUND");
      let claims;
      if (path === "/v1/worker/socket" || path === "/v1/worker/mirror" || (path === "/status" && headers.get("X-Pocket-Role") === "worker") ||
          (request.method === "GET" && /^\/v1\/photos\/[0-9a-f-]{36}\/content$/.test(path))) {
        check(request.method === "GET" && (path === "/status" || path.endsWith("/content") || request.headers.get("Upgrade")?.toLowerCase() === "websocket"), 426, "UPGRADE_REQUIRED");
        claims = await open(env, "worker", bearer(request));
        headers.set("X-Device", claims.deviceId);
        headers.set("X-Generation", claims.generation);
        headers.set("X-Expires", String(claims.exp));
      } else {
        claims = await open(env, "controller", bearer(request));
        const direct=sessionRoute(path,request.method);
        if (direct) {
          check(!explicit && claims.client==="pocket-worker-web",403,"PERSONAL_WEB_REQUIRED");
          check(claims.scopes.includes("devices.read") && claims.scopes.includes(request.method==="POST"?"commands.write":"commands.read"),403,"SCOPE");
          if(claims.onlyDevice) headers.set("X-Scope-Device",claims.onlyDevice);
          headers.delete("Authorization");headers.delete("Cookie");
          return await ownerRequest(env,claims.owner,request,headers,request.method==="POST");
        }
        if (claims.webDirect) {
          check(path==="/status" && request.method==="GET",403,"DIRECT_SESSION_REQUIRED");
          return Response.json({direct_session:true},{headers:{"Cache-Control":"no-store"}});
        }
        if(claims.onlyDevice) headers.set("X-Scope-Device",claims.onlyDevice);
        if(claims.client==="pocket-worker-web" && !claims.onlyDevice && !isDeviceOwner(claims.owner)) headers.set("X-Can-Register","1");
        let scope;
        if (path === "/status" && request.method === "GET") {
          check(claims.scopes.includes("devices.read"),403,"SCOPE");
          if (!explicit && claims.client==="pocket-worker-web" && !claims.onlyDevice) headers.set("X-Can-Manage-Delegates","1");
          scope = "commands.read";
        }
        if (path === "/v1/controller/socket" && request.method === "GET") {
          check(request.headers.get("Upgrade")?.toLowerCase() === "websocket", 426, "UPGRADE_REQUIRED");
          scope = "commands.read";
          headers.set("X-Expires", String(claims.exp));
        }
        if (path === "/v1/controller/mirror" && request.method === "GET") {
          check(request.headers.get("Upgrade")?.toLowerCase() === "websocket",426,"UPGRADE_REQUIRED");
          check(["pocket-worker-android","pocket-worker-web"].includes(claims.client),403,"PERSONAL_CONTROLLER_REQUIRED");
          headers.set("X-Expires",String(claims.exp));
          scope = "devices.read";
        }
        if (path === "/v1/usage" && request.method === "GET") scope = "commands.read";
        // Owner-only diagnostic log of the worker's last 50 events (no device log needed).
        if (path === "/v1/diag-log" && request.method === "GET") scope = "commands.read";
        // Dashboard/owner push that tells a tablet to fetch and install the latest release.
        if (path === "/v1/update-notify" && request.method === "POST") scope = "commands.write";
        if (group === "devices" && !action && !interaction) {
          if (!item && request.method === "GET") scope = "devices.read";
          if (UUID.test(item) && request.method === "DELETE") scope = "commands.write";
        }
        if (group === "commands") {
          if (!item && request.method === "POST") scope = "commands.write";
          if (UUID.test(item) && !action && request.method === "GET") scope = "commands.read";
          if (UUID.test(item) && request.method === "POST") {
            if ((action === "cancel" && !interaction) || (action === "questions" && UUID.test(interaction))) scope = "commands.write";
            if (action === "approvals" && UUID.test(interaction)) scope = "approvals.write";
          }
        }
        if (group === "photos" && !action && !interaction && !rest.length) {
          if (!item && request.method === "POST") scope = "commands.write";
          if (!item && request.method === "GET") scope = "commands.read";
        }
        check(scope, 404, "NOT_FOUND");
        check(claims.scopes.includes(scope), 403, "SCOPE");
      }
      headers.delete("Authorization");
      headers.delete("Cookie");
      return env.OWNERS.getByName(claims.owner).fetch(new Request(request, { headers }));
    } catch (e) {
      if(request.body && !request.bodyUsed && Number(request.headers.get("Content-Length"))<=24576){
        try{await bodyText(request);}catch{}
      }
      if (!(request.headers.get("Authorization") || "").startsWith("Bearer " + delegatePrefix)) {
        ctx.waitUntil(env.REGISTRY.getByName("registration").fetch("https://relay.internal/internal/count-rejected"));
      }
      return failure(e);
    }
  },
};
// ops: touch to trigger Cloudflare Workers Builds redeploy and refresh the device socket (2026-12-26 KST)
