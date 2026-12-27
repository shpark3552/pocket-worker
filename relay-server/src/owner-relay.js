import { requestPreview, receivePreview } from "./pointer-preview.js";
import { parseDiag, readDiag } from "./diag.js";
import { attachMirror, endMirror, revokeMirror, signalMirror } from "./mirror.js";
import { migrateDelegates, manage, authorization, budget, delegateView, serveDelegate } from "./delegates.js";
import { CANCEL_GRACE_MS, DIRECT_TURN_TTL, cancelDue, readTurn, sessionRoute, submitAction } from "./direct-control.js";
import { DurableObject } from "cloudflare:workers";
import { Usage, nextReset } from "./usage.js";
import { DAY, DIRECT_SESSION_LIFETIME, JOB_LIFETIME, PHOTO_LIMIT, PHOTO_TYPES, TERMINAL, Fault, bodyText, check, failure, fields, id, json, parse, photoName, photoSignature, string } from "./common.js";

const PHOTO_KEEP = 24 * 60 * 60_000;
// A direct session on a phone that supports resume runs without a time or step cap: the owner stops
// it with 직접 제어 중지, or finishes it with 완료. 2000 is the extended limit an older job may carry.
const DIRECT_STEPS = [50, 200, 2000];

const REPORT_STATES = ["RUNNING", "PENDING_APPROVAL", "PENDING_INPUT", "DEVICE_LOCKED", "REAUTH_REQUIRED",
  "DONE", "FAILED", "CANCELLED", "OUTCOME_UNKNOWN"];
const receipt = job => json({ commandId: job.id }, 202);
const iso = value => new Date(value).toISOString();
const isDirect = job => Boolean(job && (job.directApp || job.controlScope==="phone"));

const phrase = (job,en,ko) => job.language === "ko" ? ko : en;
function transition(job, state, summary, now, display = summary) {
  const elapsed = Math.max(0, now - (job.updated || now));
  if (state !== "RUNNING") delete job.directTurn;
  job.state = state;
  job.summary = summary;
  job.updated = now;
  job.display_status = display.slice(0,180);
  job.history.push({ state, step: job.step, at: now, elapsed_ms: elapsed, display_status: job.display_status });
  job.history = job.history.slice(-48);
}

function status(job, now) {
  const result = { commandId: job.id, deviceId: job.deviceId, state: job.state, step: job.step,
    goal: job.goal, summary: job.summary, display_status: job.display_status || job.summary, language: job.language || "en", updatedAt: iso(job.updated), history: job.history };
  if (job.state === "PENDING_APPROVAL") result.pendingApproval = job.pending;
  if (job.state === "PENDING_INPUT") result.pendingQuestion = job.pending;
  if (job.controlScope==="phone") result.controlScope="phone";
  if (job.stepLimit && job.deadline!==null) result.stepLimit=job.stepLimit;
  if (job.operator) result.operator=true;
  if (job.recovery && job.state==="RUNNING") result.reconnecting=true;
  if (job.reviewer === "delegate") result.reviewer = "delegate";
  if (job.state === "DONE") result.result = job.result;
  if (!TERMINAL.has(job.state)) result.retryAfterSeconds = now - job.updated < 60_000 ? 15 : 60;
  return result;
}

function due(job) {
  if (TERMINAL.has(job.state)) return job.updated + DAY;
  const expires = job.pending?.expiresAt || job.control?.expiresAt || job.directTurn?.expiresAt;
  if (expires) return Math.min(job.deadline ?? Infinity, Date.parse(expires));
  if (job.state === "CANCEL_REQUESTED") {
    // Stopping a direct session must not wait indefinitely for a phone that is stuck confirming
    // an action. After a short grace the job ends so the device is free for a new session.
    if (isDirect(job)) return cancelDue(job) ?? job.updated + CANCEL_GRACE_MS;
    if (job.deadline === null) return job.updated + 30_000;
  }
  return job.deadline ?? 0;
}

export class OwnerRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.previews = new Map();
    this.meter = new Usage(ctx.storage);
    this.sql = this.meter.sql;
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
    if (!this.sql.exec("SELECT name FROM sqlite_master WHERE name='jobs'").toArray().length) {
      ctx.storage.transactionSync(() => {
        this.sql.exec("CREATE TABLE devices (id TEXT PRIMARY KEY, name TEXT NOT NULL, generation TEXT NOT NULL)");
        this.sql.exec("CREATE TABLE jobs (id TEXT PRIMARY KEY, request_id TEXT UNIQUE NOT NULL, device TEXT NOT NULL, active INTEGER NOT NULL, due INTEGER NOT NULL, data TEXT NOT NULL)");
        this.sql.exec("CREATE INDEX jobs_due ON jobs(due)");
        this.sql.exec("CREATE UNIQUE INDEX active_job ON jobs(device) WHERE active=1");
      });
    }
    if (!this.sql.exec("SELECT name FROM sqlite_master WHERE name='photos'").toArray().length) {
      ctx.storage.transactionSync(() => {
        this.sql.exec("CREATE TABLE photos (id TEXT PRIMARY KEY, device TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL, created INTEGER NOT NULL, state TEXT NOT NULL, reason TEXT, data BLOB NOT NULL)");
        this.sql.exec("CREATE INDEX photos_device ON photos(device, created)");
      });
    }
    if (!this.sql.exec("PRAGMA table_info(devices)").toArray().some(column => column.name === "last_active")) {
      this.sql.exec("ALTER TABLE devices ADD COLUMN last_active INTEGER");
    }
    if (!this.sql.exec("PRAGMA table_info(devices)").toArray().some(column => column.name === "diag")) {
      this.sql.exec("ALTER TABLE devices ADD COLUMN diag TEXT");
      this.sql.exec("ALTER TABLE devices ADD COLUMN diag_at INTEGER");
    }
    migrateDelegates(this.sql);
  }

  one(query, ...args) { return this.sql.exec(query, ...args).toArray()[0]; }

  // A photo uploaded from the dashboard waits here until the phone fetches it into its gallery.
  async savePhoto(request, now) {
    const url = new URL(request.url);
    const device = id(url.searchParams.get("deviceId") || "");
    const scoped = request.headers.get("X-Scope-Device");
    check(!scoped || scoped === device, 403, "DEVICE_SCOPE");
    check(this.one("SELECT id FROM devices WHERE id=?", device), 404, "NOT_FOUND");
    const mime = String(url.searchParams.get("mime") || "").toLowerCase();
    check(PHOTO_TYPES.has(mime), 415, "PHOTO_TYPE");
    const declared = Number(request.headers.get("Content-Length") || 0);
    check(declared > 0 && declared <= PHOTO_LIMIT, declared > PHOTO_LIMIT ? 413 : 415, declared > PHOTO_LIMIT ? "PHOTO_TOO_LARGE" : "PHOTO_TYPE");
    const bytes = new Uint8Array(await request.arrayBuffer());
    check(bytes.byteLength <= PHOTO_LIMIT, 413, "PHOTO_TOO_LARGE");
    check(photoSignature(mime, bytes), 415, "PHOTO_TYPE");
    const name = photoName(url.searchParams.get("name"), mime);
    this.sql.exec("DELETE FROM photos WHERE created < ?", now - PHOTO_KEEP);
    const photoId = crypto.randomUUID();
    this.sql.exec("INSERT INTO photos(id,device,name,mime,size,created,state,data) VALUES(?,?,?,?,?,?,?,?)",
      photoId, device, name, mime, bytes.byteLength, now, "queued", bytes);
    const ws = this.socket(device);
    let state = "queued";
    if (ws) {
      try {
        ws.send(JSON.stringify({ type: "PHOTO", id: photoId, name, mime, size: bytes.byteLength }));
        state = "sent";
        this.sql.exec("UPDATE photos SET state='sent' WHERE id=?", photoId);
      } catch { ws.close(1011, "delivery interrupted"); }
    }
    return json({ id: photoId, deviceId: device, name, mime, size: bytes.byteLength, state }, 202);
  }

  deliverPhotos(device) {
    const ws = this.socket(device);
    if (!ws) return;
    const rows = this.sql.exec("SELECT id,name,mime,size FROM photos WHERE device=? AND state='queued' ORDER BY created LIMIT 8", device).toArray();
    for (const row of rows) {
      try {
        ws.send(JSON.stringify({ type: "PHOTO", id: row.id, name: row.name, mime: row.mime, size: row.size }));
        this.sql.exec("UPDATE photos SET state='sent' WHERE id=?", row.id);
      } catch { ws.close(1011, "delivery interrupted"); return; }
    }
  }

  photoContent(photoId, device) {
    const row = this.one("SELECT id,device,mime,size,data FROM photos WHERE id=?", photoId);
    check(row && device && row.device === device, 404, "NOT_FOUND");
    const data = row.data instanceof ArrayBuffer ? row.data : new Uint8Array(row.data);
    return new Response(data, { headers: { "Content-Type": row.mime, "Content-Length": String(row.size), "Cache-Control": "no-store" } });
  }

  photoList(request, now) {
    const url = new URL(request.url);
    const scoped = request.headers.get("X-Scope-Device");
    const requested = url.searchParams.get("deviceId");
    check(!requested || !scoped || requested === scoped, 403, "DEVICE_SCOPE");
    const device = requested || scoped || null;
    const rows = device
      ? this.sql.exec("SELECT id,device,name,mime,size,created,state,reason FROM photos WHERE device=? AND created>=? ORDER BY created DESC LIMIT 20", device, now - PHOTO_KEEP).toArray()
      : this.sql.exec("SELECT id,device,name,mime,size,created,state,reason FROM photos WHERE created>=? ORDER BY created DESC LIMIT 20", now - PHOTO_KEEP).toArray();
    return json({ photos: rows.map(r => ({ id: r.id, deviceId: r.device, name: r.name, mime: r.mime, size: r.size, state: r.state,
      ...(r.reason ? { reason: r.reason } : {}), createdAt: iso(r.created) })) });
  }

  async ensureAlarm(time) {
    if (!time) return;
    const current = await this.ctx.storage.getAlarm();
    if (current === null || time < current) await this.meter.setAlarm(time);
  }

  write(job) {
    this.sql.exec("INSERT INTO jobs(id,request_id,device,active,due,data,delegate_id) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET active=excluded.active,due=excluded.due,data=excluded.data",
      job.id, job.requestId, job.deviceId, Number(!TERMINAL.has(job.state)), due(job), JSON.stringify(job), job.delegateId || null);
  }

  async save(job) {
    await this.ensureAlarm(due(job));
    this.write(job);
    this.notifyControllers(job);
  }

  notifyControllers(job) {
    for (const ws of this.ctx.getWebSockets("controllers")) {
      const attached=ws.deserializeAttachment();
      if (attached?.onlyDevice && attached.onlyDevice!==job.deviceId) continue;
      if (attached?.exp <= Date.now()) { ws.close(1008, "session expired"); continue; }
      if (ws.readyState === 1) {
        try { ws.send(JSON.stringify({type:"STATUS",job:status(job,Date.now())})); }
        catch { ws.close(1011,"delivery interrupted"); }
      }
    }
  }

  expire(row, now) {
    if (!row) return null;
    const job = JSON.parse(row.data);
    // Rows written before the cancel grace existed still use the session deadline as their due time,
    // so a pending stop request is also finished here once its grace period has passed.
    const graceEnd = cancelDue(job);
    const dueAt = graceEnd !== null && isDirect(job) ? Math.min(row.due || Infinity, graceEnd) : row.due;
    if (dueAt === 0 || dueAt > now) return job;
    if (!row.active || dueAt + DAY <= now) {
      this.sql.exec("DELETE FROM jobs WHERE id=?", job.id);
      return null;
    }
    const waitingForApproval = job.state === "PENDING_APPROVAL" || job.control?.type === "APPROVAL_DECISION";
    job.pending = job.control = null;
    const uncertain=job.recovery && job.checkLastAction;
    const message=uncertain ? phrase(job,"The session expired. Check the last action on the phone.","작업 기한이 지났어요. 마지막 입력이나 클릭 결과를 공기계에서 확인하세요.") :
      job.recovery ? phrase(job,"The spare phone did not reconnect before the session expired.","작업 기한 안에 공기계가 다시 연결되지 않았어요.") :
      phrase(job,"The job or approval expired.","작업 또는 응답 기한이 지났습니다.");
    delete job.recovery;
    const stopping = job.state === "CANCEL_REQUESTED";
    // A stop request that ran out of time while an action was on its way to the phone leaves its
    // outcome unknown; otherwise the stop is simply complete.
    const inFlight = Boolean(job.directInFlight || job.checkLastAction);
    delete job.directInFlight;
    delete job.pointerReceipt;
    transition(job, (uncertain || stopping && inFlight) ? "OUTCOME_UNKNOWN" : stopping ? "CANCELLED" : "EXPIRED",
      stopping ? phrase(job,"Direct control stopped.","직접 제어를 중지했어요.") : message, dueAt);
    this.write(job);
    this.notifyControllers(job);
    if (waitingForApproval || isDirect(job)) {
      const ws=this.socket(job.deviceId);
      if (ws) try { ws.send(JSON.stringify({type:"CANCEL",commandId:job.id,reason:waitingForApproval?"APPROVAL_EXPIRED":"JOB_EXPIRED"})); } catch { ws.close(1011,"delivery interrupted"); }
    }
    return job;
  }

  async alarm() {
    await this.ctx.blockConcurrencyWhile(() => this.meter.event("alarm_invocations", async () => {
      const now = Date.now();
      const batch = this.sql.exec("SELECT * FROM jobs WHERE due>0 AND due<=? ORDER BY due LIMIT 64", now).toArray();
      for (const row of batch) this.expire(row, now);
      this.sql.exec("DELETE FROM delegates WHERE expires IS NOT NULL AND expires<=?",now);
      const next = this.one("SELECT MIN(t) AS due FROM (SELECT MIN(due) AS t FROM jobs WHERE due>0 UNION ALL SELECT MIN(expires) AS t FROM delegates)");
      if (next?.due != null) await this.ensureAlarm(Math.max(now + 1000, next.due));
    }));
  }

  socket(device) {
    return this.ctx.getWebSockets(device).find(s => s.readyState === 1 && s.deserializeAttachment()?.exp > Date.now());
  }

  // A worker socket whose access token expired while the phone slept is no longer usable, yet the
  // phone still thinks it is connected. Closing it (1008) tells the app to refresh its token and
  // reconnect right away instead of waiting for a message that never comes.
  closeStaleSockets(device) {
    for (const s of this.ctx.getWebSockets(device)) {
      if (s.readyState !== 1) continue;
      if (s.deserializeAttachment()?.exp > Date.now()) continue;
      try { s.close(1008, "session unavailable"); } catch { /* already closing */ }
    }
  }

  deliver(job, initial = false) {
    const ws = this.socket(job.deviceId);
    if (!ws) return;
    let message = job.control;
    const recovery = initial && job.canResume && ws.deserializeAttachment()?.resumeDirect && job.recovery;
    if (!message && (job.state === "QUEUED" || recovery)) {
      message = {type:recovery ? "RESUME_DIRECT" : "COMMAND", goal:job.goal, language:job.language || "en"};
      if (recovery) {
        message.reuseStep=Boolean(recovery.turnId);
        message.checkLastAction=Boolean(job.checkLastAction);
        if (recovery.retryBodyTurnId) message.retryBodyTurnId=recovery.retryBodyTurnId;
      }
      if (job.directApp) message.directApp=job.directApp;
      if (job.controlScope==="phone") message.controlScope="phone";
      if (job.operator) {message.operator=true;message.supportsBodyRetry=true;message.supportsPointer=true;message.supportsBodyInspection=true;}
      if (job.directSession) message.directSession=true;
      if (job.stepLimit && job.deadline!==null) message.stepLimit=job.stepLimit;
      if (job.operator && ws.deserializeAttachment()?.editorTools) message.supportsEditorTools=true;
      if (!job.delegateId && !isDirect(job) && ws.deserializeAttachment()?.phoneControl) message.appSelection="automatic";
    }
    if (!message && initial) message = { type: "RESUME", state: job.state };
    if (message) {
      if (job.deadline === null) {
        if (!ws.deserializeAttachment()?.persistentDirect) return;
        message={...message, persistentDirect:true, directSession:true, controlScope:"phone", operator:true};
        // A personal direct session with no time limit ends on 완료 as well as 직접 제어 중지.
        if (job.personalDirect) message.finishOnDone=true;
      }
      try { ws.send(JSON.stringify({ ...message, commandId: job.id, seq: job.seq, step: job.step, deadline: job.deadline === null ? null : iso(job.deadline) })); }
      catch { ws.close(1011, "delivery interrupted"); }
    }
  }

  async disconnectDirect(job,now,resumeSupported) {
    if (job.canResume && resumeSupported && ["QUEUED","RUNNING","DEVICE_LOCKED"].includes(job.state) && !job.control && !job.pending) {
      if (job.recovery) return;
      job.recovery={turnId:job.directTurn?.turnId || null};
      // Selecting text or moving the caret never changes the document, so an interrupted one of
      // those does not make the last action doubtful.
      const selectionOnly=["SELECT_TEXT","SELECT_RANGE","MOVE_CURSOR"].includes(job.lastDirect?.type);
      if (job.directInFlight && !selectionOnly) job.checkLastAction=true;
      if (!job.checkLastAction && job.directTurn?.retryBodyTurnId) job.recovery.retryBodyTurnId=job.directTurn.retryBodyTurnId;
      delete job.directInFlight;
      delete job.directTurn;
      delete job.pointerReceipt;
      transition(job,"RUNNING",phrase(job,"Waiting for the spare phone to reconnect.","공기계 재연결을 기다리고 있어요. 같은 작업에서 이어집니다."),now);
    } else {
      const stopping=job.state==="CANCEL_REQUESTED";
      const state=job.directInFlight || job.checkLastAction ? "OUTCOME_UNKNOWN" : stopping ? "CANCELLED" : "FAILED";
      job.pending=job.control=null;
      delete job.recovery;
      delete job.directInFlight;
      transition(job,state,state==="OUTCOME_UNKNOWN" ? phrase(job,"Direct control ended. Check the last action on the phone.","직접 제어가 끝났어요. 마지막 입력이나 클릭 결과를 공기계에서 확인하세요.") : stopping ? phrase(job,"Direct control stopped.","직접 제어를 중지했어요.") :
        phrase(job,"Direct control ended when the worker disconnected.","공기계 연결이 끊겨 직접 조작을 종료했습니다."),now);
    }
    await this.save(job);
  }

  async attach(device, generation, exp, direct, phoneControl, operator, resumeDirect, persistent, editorTools, steps, version) {
    const extendedSteps = direct && DIRECT_STEPS.includes(steps);
    check(this.one("SELECT id FROM devices WHERE id=? AND generation=?", device, generation), 403, "DEVICE_REVOKED");
    const previous = this.ctx.getWebSockets(device);
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server, [device]);
    // Diagnostic only. The version belongs to this connection, never to a pairing or a permission.
    const workerVersion=/^\d{1,4}\.\d{1,4}\.\d{1,4}(?:-(?:beta|alpha|rc)\.\d{1,4})?$/.test(version||"")?version:null;
    server.serializeAttachment({device,generation,exp,direct,workerVersion,extendedSteps,directSteps:extendedSteps ? steps : 0,phoneControl:direct && phoneControl,operator:direct && phoneControl && operator,
      resumeDirect:direct && resumeDirect,persistentDirect:direct && phoneControl && operator && resumeDirect && persistent,editorTools,lastActive:Date.now()});
    for (const old of previous) old.close(4001, "session replaced");
    const now=Date.now();
    const job=this.expire(this.one("SELECT * FROM jobs WHERE active=1 AND device=?",device),now);
    if (job && !TERMINAL.has(job.state)) {
      if (isDirect(job) && job.control?.type!=="CANCEL") {
        if (!direct || job.controlScope==="phone" && !phoneControl || job.operator && !operator) {
          job.pending=job.control=null;
          transition(job,"FAILED",phrase(job,"Update the worker for direct control.","직접 조작을 사용하려면 공기계 앱을 업데이트하세요."),now);
          await this.save(job);
        } else {
          if (server.deserializeAttachment().persistentDirect && job.deadline !== null && job.operator && job.delegateId &&
              this.one("SELECT id FROM delegates WHERE id=? AND reusable=1 AND phone_operator=1 AND expires IS NULL",job.delegateId)) {
            job.started??=job.deadline-JOB_LIFETIME;
            job.deadline=null;
            if(job.state==="QUEUED")job.canResume=true;
            this.write(job);
          }
          if (job.state!=="QUEUED") await this.disconnectDirect(job,now,job.deadline===null || resumeDirect);
        }
      }
      if (!TERMINAL.has(job.state)) this.deliver(job,true);
    }
    this.deliverPhotos(device);
    return new Response(null, { status: 101, webSocket: client });
  }

  directConnection(deviceId,now,previousActivity) {
    this.closeStaleSockets(deviceId);
    const ws=this.socket(deviceId), peer=ws?.deserializeAttachment(), last=peer?.lastActive || previousActivity;
    const connection=!ws?"offline":last && now-last>=60000?"hibernating":"online";
    return {connection,...(peer?.workerVersion?{worker_version:peer.workerVersion}:{})};
  }

  async directSession(route,data,now,delegate=null,scoped=null) {
    const allowed=delegate ? JSON.parse(delegate.devices) : scoped ? [scoped] : null;
    if(route.operation==="devices") {
      const rows=allowed ? allowed.map(key=>this.one("SELECT id,name,last_active FROM devices WHERE id=?",key)).filter(Boolean) :
        this.sql.exec("SELECT id,name,last_active FROM devices ORDER BY id").toArray();
      const devices=rows.map(d=>({deviceId:d.id,displayName:d.name,...this.directConnection(d.id,now,d.last_active)}));
      return json({server_time:iso(now),devices,can_manage:!delegate && !scoped,directApp:delegate?.direct_app||null,
        controlScope:!delegate || delegate.phone_scope===1?"phone":"app"});
    }
    const owns=job=>job && (!allowed || allowed.includes(job.deviceId)) &&
      (delegate ? job.delegateId===delegate.id : job.personalDirect===true && !job.delegateId);
    if(route.operation==="open") {
      fields(data,["deviceId","requestId","language"]);
      const device=id(data.deviceId), requestId=id(data.requestId), language=data.language??"en";
      check(["en","ko"].includes(language),400,"INVALID_LANGUAGE");
      check(!allowed || allowed.includes(device),403,"DEVICE_SCOPE");
      const previous=this.expire(this.one("SELECT * FROM jobs WHERE request_id=?",requestId),now);
      if(previous) {
        check(owns(previous) && previous.directSession && previous.deviceId===device,409,"REQUEST_ID_CONFLICT");
        return json(delegateView(previous,now));
      }
      const active=this.expire(this.one("SELECT * FROM jobs WHERE device=? AND active=1",device),now);
      if(active && !TERMINAL.has(active.state)) {
        const sameChannel=delegate ? active.delegateId===delegate.id : !active.delegateId || active.controllerDispatch;
        const idlePersonal=active.personalDirect && active.directSession &&
          ["QUEUED","RUNNING"].includes(active.state) &&
          (active.recovery || !active.lastDirect && !active.directInFlight);
        if(idlePersonal || (sameChannel && ["PENDING_INPUT","PENDING_APPROVAL"].includes(active.state))) {
          active.switchRequest=requestId;
          await this.cancel(active,now);
          return json({closing:true},202);
        }
        if(active.state==="CANCEL_REQUESTED" && ((active.switchRequest && (sameChannel || active.switchRequest===requestId)) || (isDirect(active) && owns(active)))) return json({closing:true},202);
        check(owns(active) && isDirect(active) && active.state!=="CANCEL_REQUESTED",409,"DEVICE_BUSY");
        if(!active.directSession) {active.directSession=true;this.write(active);}
        return json(delegateView(active,now));
      }
      const goal=language==="ko"?"직접 제어":"Direct control";
      const response=await this.create({deviceId:device,requestId,language,goal},now,delegate,true);
      const {commandId}=await response.json();
      return json(delegateView(this.expire(this.one("SELECT * FROM jobs WHERE id=?",commandId),now),now),201);
    }
    const job=this.expire(this.one("SELECT * FROM jobs WHERE id=?",route.id),now);
    check(owns(job) && isDirect(job) && job.directSession,404,"NOT_FOUND");
    if(route.operation==="read") {
      const {connection,...metadata}=this.directConnection(job.deviceId,now);
      return json({...delegateView(job,now),device_connection:connection,...metadata});
    }
    if(route.operation==="preview") return requestPreview(this,job,data,now);
    if(route.operation==="cancel") {fields(data,[]);return this.cancel(job,now);}
    return submitAction(this,job,data,now);
  }

  async create(data, now, delegate=null, directSession=false) {
    const fromController=delegate===null;
    fields(data, fromController ? ["requestId","deviceId","goal","language","executor"] : ["requestId","deviceId","goal","language"]);
    const executor=data.executor ?? "auto";
    check(["auto","pickle","worker"].includes(executor),400,"INVALID_EXECUTOR");
    const language = data.language ?? "en";
    check(["en","ko"].includes(language),400,"INVALID_LANGUAGE");
    const requestId = id(data.requestId), deviceId = id(data.deviceId), goal = string(data.goal, 2000);
    const prior = this.expire(this.one("SELECT * FROM jobs WHERE request_id=?", requestId), now);
    if (prior) {
      check(fromController ? (!prior.delegateId || prior.controllerDispatch) : prior.delegateId===delegate.id,403,"JOB_SCOPE");
      if (fromController) check((prior.requestedExecutor ?? "auto")===executor,409,"REQUEST_ID_CONFLICT");
      check(prior.deviceId === deviceId && prior.goal === goal && (prior.language || "en") === language, 409, "REQUEST_ID_CONFLICT");
      return receipt(prior);
    }
    if (fromController && !directSession && executor!=="worker") {
      delegate=this.one("SELECT * FROM delegates WHERE reusable=1 AND phone_scope=1 AND phone_operator=1 AND devices=?",JSON.stringify([deviceId]));
      if (executor==="pickle") check(delegate,409,"PICKLE_NOT_CONNECTED");
    }
    if (delegate) {
      const existing=this.expire(this.one("SELECT * FROM jobs WHERE delegate_id=? AND active=1",delegate.id),now);
      check(!existing || TERMINAL.has(existing.state),429,"DELEGATE_BUSY");
      budget(this,delegate.id,now,"jobs",false);
    }
    check(this.one("SELECT id FROM devices WHERE id=?", deviceId), 404, "NOT_FOUND");
    this.closeStaleSockets(deviceId);
    const worker=this.socket(deviceId);
    check(worker,409,"DEVICE_OFFLINE");
    if (delegate?.direct_app) check(worker.deserializeAttachment()?.direct===true,409,"UPDATE_WORKER_FOR_DIRECT_CONTROL");
    if (delegate?.phone_scope===1) check(worker.deserializeAttachment()?.phoneControl===true,409,"UPDATE_WORKER_FOR_PHONE_CONTROL");
    const personalDirect=directSession && fromController;
    if (delegate?.phone_operator===1 || personalDirect) check(worker.deserializeAttachment()?.operator===true,409,"UPDATE_WORKER_FOR_OPERATOR");
    const active = this.expire(this.one("SELECT * FROM jobs WHERE active=1 AND device=?", deviceId), now);
    check(!active || TERMINAL.has(active.state), 409, "DEVICE_BUSY");
    const persistentDirect=delegate?.reusable===1 && delegate.phone_operator===1 && delegate.expires===null && worker.deserializeAttachment()?.persistentDirect;
    // Personal direct control from the owner's /control page has no time limit either: the session
    // ends only when the owner stops it (직접 제어 중지) or presses 완료. A worker app that cannot
    // hold a persistent session (before beta.39) keeps the old hour-long cap.
    const unlimitedDirect=directSession && !delegate && worker.deserializeAttachment()?.persistentDirect===true;
    // Direct-control sessions edit a long draft in one job, so they last an hour instead of 15 minutes.
    const lifetime = directSession ? DIRECT_SESSION_LIFETIME : JOB_LIFETIME;
    const job = { id: crypto.randomUUID(), requestId, deviceId, goal, language, started:now, delegateId:delegate?.id ?? null, directApp:delegate?.direct_app ?? null, deadline:persistentDirect || unlimitedDirect ? null : Math.min(now + lifetime,delegate?.expires ?? Infinity),
      step: 0, seq: 0, history: [], decisions: [], pending: null, control: null };
    if (delegate?.direct_app && delegate.reviewer==="delegate") job.reviewer="delegate";
    if (delegate?.phone_scope===1 || personalDirect) job.controlScope="phone";
    if (delegate?.phone_operator===1 || personalDirect) job.operator=true;
    if (directSession || job.operator) job.directSession=true;
    if (isDirect(job) && !persistentDirect && !unlimitedDirect && worker.deserializeAttachment()?.extendedSteps) job.stepLimit=worker.deserializeAttachment().directSteps || 50;
    if (job.directSession && worker.deserializeAttachment()?.resumeDirect) job.canResume=true;
    if (personalDirect) job.personalDirect=true;
    if (fromController && delegate) job.controllerDispatch=true;
    if (fromController && executor!=="auto") job.requestedExecutor=executor;
    const queued=job.directSession ? phrase(job,"Opening the current phone screen.","공기계의 현재 화면을 열고 있어요.") : phrase(job,"Waiting for the worker.","공기계 전달 대기");
    transition(job,"QUEUED",queued,now);
    if(delegate) {
      await this.ensureAlarm(due(job));
      this.ctx.storage.transactionSync(()=>{this.write(job);budget(this,delegate.id,now,"jobs",true);});
      this.notifyControllers(job);
    } else await this.save(job);
    this.deliver(job);
    return receipt(job);
  }

  async decide(job, kind, interaction, data, now, actor="owner") {
    const approval = kind === "approvals";
    fields(data, approval ? ["decision", "observationId", "actionDigest"] : ["answer"]);
    if (approval) {
      check(["APPROVE", "DENY"].includes(data.decision), 400, "INVALID_DECISION");
      id(data.observationId);
      check(/^[a-f0-9]{64}$/.test(data.actionDigest), 400, "INVALID_DIGEST");
    } else string(data.answer, 500);
    const value = approval ? [data.decision, data.observationId, data.actionDigest] : [data.answer];
    const recorded = job.decisions.find(x => x.id === interaction && x.kind === kind);
    if (recorded) {
      check(JSON.stringify(recorded.value) === JSON.stringify(value), 409, "DECISION_CONFLICT");
      return receipt(job);
    }
    check(job.state !== "EXPIRED", 410, "EXPIRED");
    const p = job.pending;
    check(job.state === (approval ? "PENDING_APPROVAL" : "PENDING_INPUT") &&
      p?.[approval ? "approvalId" : "questionId"] === interaction, 409, "STALE_INTERACTION");
    if (approval) check(p.observationId === data.observationId && p.actionDigest === data.actionDigest, 409, "STALE_OBSERVATION");
    job.decisions.push({ id: interaction, kind, value, actor });
    job.pending = null;
    job.control = { type: approval ? "APPROVAL_DECISION" : "INPUT_ANSWER", ...p, ...data };
    if (approval && data.decision === "DENY") {
      transition(job, "CANCELLED", phrase(job,"You declined this action.","사용자가 거절했습니다."), now);
    } else if (actor==="delegate") {
      transition(job,"RUNNING",approval ? phrase(job,"The external agent approved this action.","외부 AI가 이 동작을 승인했습니다.") : phrase(job,"The external agent answered the worker.","외부 AI가 공기계의 질문에 답했습니다."),now);
    } else {
      transition(job, "RUNNING", phrase(job,"Sending your decision to the worker.","사용자 응답을 공기계에 전달합니다."), now);
    }
    await this.save(job);
    this.deliver(job);
    return receipt(job);
  }

  async cancel(job,now) {
    if (!TERMINAL.has(job.state) && job.state !== "CANCEL_REQUESTED") {
      job.pending=null;job.control={type:"CANCEL"};
      job.cancelRequestedAt=now;
      transition(job,"CANCEL_REQUESTED",phrase(job,"Stop requested.","중지 요청"),now);
      if ((job.recovery || job.deadline===null) && !this.socket(job.deviceId)) await this.disconnectDirect(job,now,false);
      else { await this.save(job);this.deliver(job); }
    }
    return receipt(job);
  }

  async fetch(request) {
    const delegateId=request.headers.get("X-Delegate-Id");
    if(delegateId) {
      let raw;
      try { raw=request.method==="POST"?await bodyText(request):""; } catch(e){return failure(e);}
      return this.ctx.blockConcurrencyWhile(async()=>{
        try {
          const now=Date.now(), row=authorization(this,delegateId,now,request);
          return await this.meter.event("daily_requests",async()=>{
            this.sql.exec("UPDATE delegates SET hits=?, request_day=?, requests=? WHERE id=?",row.hits,row.request_day,row.requests,row.id);
            return await serveDelegate(this,row,request,raw?parse(raw):{},now);
          });
        } catch(e){return failure(e);}
      }).then(result => result.previewWait ?? result);
    }
    let data;
    const uploadPath = new URL(request.url).pathname;
    const photoUpload = uploadPath === "/v1/photos" && request.method === "POST";
    if (!photoUpload) {
      try {
        if (request.method === "POST") {
          const raw = await bodyText(request);
          data = raw ? parse(raw) : {};
        }
      } catch (e) { return failure(e); }
    }
    const route = uploadPath;
    if (route === "/internal/usage" || route === "/v1/usage") return json(this.meter.snapshot());
    return this.ctx.blockConcurrencyWhile(() => this.meter.event(route.startsWith("/internal/") ? null : "daily_requests", async () => {
      try {
        const path = new URL(request.url).pathname;
        const now = Date.now();
        if (photoUpload) return await this.savePhoto(request, now);
        if (path === "/v1/photos" && request.method === "GET") return this.photoList(request, now);
        const photoContent = /^\/v1\/photos\/([0-9a-f-]{36})\/content$/.exec(path);
        if (photoContent && request.method === "GET") return this.photoContent(photoContent[1], request.headers.get("X-Device"));
        const manager=request.headers.get("X-Manage-Owner");
        const scoped=request.headers.get("X-Scope-Device");
        const session=sessionRoute(path,request.method);
        if(session) return await this.directSession(session,data,now,null,scoped);
        if(manager) {
          check(/^\/delegates(?:\/(?:[a-f0-9-]+|link))?$/.test(path),404,"NOT_FOUND");
          return await manage(this,request.method,path.split("/")[2],data,now,manager);
        }
        if (path === "/internal/check-device") return json({}, this.one("SELECT id FROM devices WHERE id=? AND generation=?", data.deviceId, data.generation) ? 200 : 403);
        if (path === "/internal/enroll") {
          this.sql.exec("INSERT INTO devices(id,name,generation) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,generation=excluded.generation",
            id(data.deviceId), string(data.name, 80), id(data.generation));
          return json({ ok: true });
        }
        if (path === "/v1/controller/mirror" || path === "/v1/worker/mirror") return await attachMirror(this,request,path === "/v1/worker/mirror" ? "worker" : "viewer");
        if (path === "/v1/worker/socket") return await this.attach(request.headers.get("X-Device"), request.headers.get("X-Generation"), Number(request.headers.get("X-Expires")),request.headers.get("X-Pocket-Direct")==="1",request.headers.get("X-Pocket-Phone-Control")==="1",request.headers.get("X-Pocket-Operator")==="1",request.headers.get("X-Pocket-Resume")==="1",request.headers.get("X-Pocket-Persistent")==="1",request.headers.get("X-Pocket-Editor")==="1", Number(request.headers.get("X-Pocket-Direct-Steps")),request.headers.get("X-Pocket-Version"));
        if (path === "/status") {
          const worker = request.headers.get("X-Device");
          const device = worker || scoped;
          if (worker) check(this.one("SELECT id FROM devices WHERE id=? AND generation=?", device, request.headers.get("X-Generation")),403,"DEVICE_REVOKED");
          const rows = device ? this.sql.exec("SELECT * FROM devices WHERE id=?",device) : this.sql.exec("SELECT * FROM devices ORDER BY name");
          const canManage=request.headers.get("X-Can-Manage-Delegates")==="1";
          const links=new Map();
          const phoneLinks="SELECT id,devices,phone_operator FROM delegates WHERE phone_scope=1 AND reusable=1";
          for (const row of (device ? this.sql.exec(phoneLinks+" AND devices=?",JSON.stringify([device])) : this.sql.exec(phoneLinks))) {
            links.set(JSON.parse(row.devices)[0], {id:row.id,operator:row.phone_operator===1});
          }
          const devices = rows.toArray().map(row => {
            this.closeStaleSockets(row.id);
            const socket = this.socket(row.id);
            const attachment = socket?.deserializeAttachment();
            const last = attachment?.lastActive || row.last_active;
            return {deviceId:row.id, displayName:row.name, connection:!socket ? "offline" : last && now-last>=60000 ? "hibernating" : "online",
              supports_direct_control:attachment?.direct===true, supports_phone_control:attachment?.phoneControl===true, supports_operator:attachment?.operator===true, default_executor:links.get(row.id)?.operator?"pickle":"worker", ...(canManage && links.has(row.id)?{pickle_link:links.get(row.id)}:{}), last_activity_at:last ? iso(last) : null, ...(row.diag_at ? {diag_updated_at: iso(row.diag_at)} : {})};
          });
          const jobs = (device ? this.sql.exec("SELECT * FROM jobs WHERE device=? ORDER BY active DESC,due DESC LIMIT 8",device)
            : this.sql.exec("SELECT * FROM jobs ORDER BY active DESC,due DESC LIMIT 16")).toArray()
            .map(r=>this.expire(r,now)).filter(Boolean).map(j=>status(j,now));
          const usage = this.meter.snapshot(now), reset = nextReset(usage.day);
          const percent = n => Math.round(n / 100000 * 10000) / 100;
          const diagRow = device ? this.one("SELECT id,diag,diag_at FROM devices WHERE id=?", device) : null;
          const diagnostics = diagRow?.diag ? { deviceId: diagRow.id, updatedAt: diagRow.diag_at ? iso(diagRow.diag_at) : null, entries: parseDiag(diagRow.diag).slice(-10) } : null;
          return json({...usage, can_register_worker:request.headers.get("X-Can-Register")==="1", can_manage_delegates:canManage, scope:"owner", server_time:iso(now), reset_at_utc:reset, seconds_until_reset:Math.ceil((Date.parse(reset)-now)/1000),
            limits:{daily_requests:100000,daily_sqlite_writes:100000}, estimated_percent:{daily_requests:percent(usage.daily_requests),daily_sqlite_writes:percent(usage.daily_sqlite_writes)}, devices,jobs, ...(diagnostics ? {diagnostics} : {})});
        }
        if (path === "/v1/controller/socket") {
          const older = this.ctx.getWebSockets("controllers").filter(s=>(s.deserializeAttachment()?.onlyDevice||null)===scoped);
          if (older.length >= 4) older[0].close(4001,"session replaced");
          const [client, server] = Object.values(new WebSocketPair());
          this.ctx.acceptWebSocket(server,["controllers"]);
          server.serializeAttachment({controller:true,onlyDevice:scoped,exp:Number(request.headers.get("X-Expires"))});
          for (const r of (scoped ? this.sql.exec("SELECT * FROM jobs WHERE device=? ORDER BY active DESC,due DESC LIMIT 12",scoped) : this.sql.exec("SELECT * FROM jobs ORDER BY active DESC,due DESC LIMIT 12")).toArray().reverse()) {
            const job = this.expire(r,now);
            if (job) server.send(JSON.stringify({type:"STATUS",job:status(job,now)}));
          }
          return new Response(null,{status:101,webSocket:client});
        }
        // Owner/dashboard push: wake the tablet's one-tap updater over its device socket.
        if (path === "/v1/update-notify" && request.method === "POST") {
          fields(data, ["deviceId"]);
          const device = id(data.deviceId);
          check(!scoped || scoped === device, 403, "DEVICE_SCOPE");
          check(this.one("SELECT id FROM devices WHERE id=?", device), 404, "NOT_FOUND");
          const ws = this.socket(device);
          let delivered = false;
          if (ws) {
            try { ws.send(JSON.stringify({ type: "UPDATE_NOTIFY" })); delivered = true; }
            catch { ws.close(1011, "delivery interrupted"); }
          }
          return json({ ok: true, deviceId: device, delivered }, 202);
        }
        // Owner-only diagnostic log of one device (or the newest device that has one).
        if (path === "/v1/diag-log" && request.method === "GET") {
          const wanted = new URL(request.url).searchParams.get("deviceId");
          check(!wanted || !scoped || wanted === scoped, 403, "DEVICE_SCOPE");
          const deviceId = wanted ? id(wanted) : scoped;
          const row = deviceId ? this.one("SELECT id,name,diag,diag_at FROM devices WHERE id=?", deviceId)
            : this.one("SELECT id,name,diag,diag_at FROM devices WHERE diag IS NOT NULL ORDER BY diag_at DESC LIMIT 1");
          check(row, 404, "NOT_FOUND");
          return json({ deviceId: row.id, displayName: row.name, server_time: iso(now), limit: 50,
            updatedAt: row.diag_at ? iso(row.diag_at) : null, entries: parseDiag(row.diag) });
        }
        if (path === "/v1/devices") return json({ devices: (scoped ? this.sql.exec("SELECT id,name FROM devices WHERE id=?",scoped) : this.sql.exec("SELECT id,name FROM devices ORDER BY id")).toArray()
          .map(d => ({ deviceId: d.id, displayName: d.name, online: !!this.socket(d.id) })) });
        if (path.startsWith("/v1/devices/")) {
          const device = id(path.split("/")[3]);
          check(!scoped || scoped===device,403,"DEVICE_SCOPE");
          this.sql.exec("DELETE FROM devices WHERE id=?", device);
          this.sql.exec("DELETE FROM delegates WHERE reusable=1 AND devices=?",JSON.stringify([device]));
          revokeMirror(this,device);
          for (const ws of this.ctx.getWebSockets(device)) ws.close(1008, "device revoked");
          const active = this.expire(this.one("SELECT * FROM jobs WHERE active=1 AND device=?", device), now);
          if (active && !TERMINAL.has(active.state)) {
            active.control = active.pending = null;
            transition(active, "CANCELLED", phrase(active,"Device disconnected.","기기 연결 해제"), now);
            await this.save(active);
          }
          return json({ ok: true });
        }
        if (path === "/v1/commands") {
          check(!scoped || scoped===data.deviceId,403,"DEVICE_SCOPE");
          return await this.create(data, now);
        }
        const [, , , command, kind, interaction] = path.split("/");
        const row = scoped ? this.one("SELECT * FROM jobs WHERE id=? AND device=?",id(command),scoped) : this.one("SELECT * FROM jobs WHERE id=?",id(command));
        const job=this.expire(row,now);
        check(job, 404, "NOT_FOUND");
        if (!kind) return json(status(job, now));
        if (kind === "cancel") return await this.cancel(job,now);
        return await this.decide(job, kind, id(interaction), data, now);
      } catch (e) { return failure(e); }
    })).then(result => result.previewWait ?? result);
  }

  async webSocketMessage(ws, frame) {
    await this.ctx.blockConcurrencyWhile(() => this.meter.event("websocket_messages", async () => {
      try {
        const peer = ws.deserializeAttachment(), now = Date.now();
        if (peer?.mirror) {
          try { signalMirror(this,ws,frame); } catch { endMirror(this,ws); ws.close(1008,"invalid screen signal"); }
          return;
        }
        if (!peer || peer.controller || peer.exp <= now || this.socket(peer.device) !== ws) { ws.close(1008, "session unavailable"); return; }
        check(typeof frame === "string" && frame.length <= 321_024, 413, "FRAME_SIZE");
        const pendingPicture = this.previews.has(peer.device);
        if (frame.length > 24_576 && !pendingPicture) {
          check(frame.includes('"POINTER_FRAME"'), 413, "FRAME_SIZE");
          return;
        }
        const e = parse(frame);
        if (e?.type === "POINTER_FRAME") {
          if (pendingPicture) receivePreview(this,ws,peer.device,e,now);
          return;
        }
        check(frame.length <= 24_576 && new TextEncoder().encode(frame).length <= 24_576, 413, "FRAME_SIZE");
        ws.serializeAttachment({...peer,lastActive:now});
        if (e?.type === "PING") { ws.send(JSON.stringify({ type: "PONG" })); return; }
        if (e?.type === "PHOTO_STATE") {
          fields(e, ["type", "photoId", "state", "reason"]);
          const photoId = id(e.photoId);
          const photo = this.one("SELECT id,device FROM photos WHERE id=?", photoId);
          check(photo?.device === peer.device, 404, "NOT_FOUND");
          check(e.state === "saved" || e.state === "failed", 400, "INVALID_STATE");
          this.sql.exec("UPDATE photos SET state=?, reason=? WHERE id=?", e.state, e.reason === undefined ? null : string(e.reason, 200), photoId);
          return;
        }
        // The worker's diagnostic ring (last 50 what-happened records). Stored for the owner-only
        // /v1/diag-log endpoint; no ack is sent so a lost update just waits for the next flush.
        if (e?.type === "DIAG_LOG") {
          const entries = readDiag(e.entries);
          this.sql.exec("UPDATE devices SET diag=?, diag_at=? WHERE id=? AND generation=?", JSON.stringify(entries), now, peer.device, peer.generation);
          return;
        }
        if (e.type === "MODEL_CALL") {
          fields(e, ["type", "commandId", "callId"]);
          const job = this.expire(this.one("SELECT * FROM jobs WHERE id=?", id(e.commandId)), now);
          check(job?.deviceId === peer.device && ["QUEUED","RUNNING"].includes(job.state), 409, "NOT_RUNNING");
          check(!isDirect(job),403,"DIRECT_NO_MODEL");
          const call = id(e.callId);
          job.calls ||= [];
          if (!job.calls.includes(call)) {
            check(job.calls.length < 40, 429, "CALL_LIMIT");
            if(job.delegateId)budget(this,job.delegateId,now,"calls",true);
            job.calls.push(call);
            await this.save(job);
            this.meter.delta.daily_gpt_calls++;
          }
          ws.send(JSON.stringify({ type:"MODEL_CALL_ACK", commandId:job.id, callId:call }));
          return;
        }
        fields(e, ["type", "commandId", "seq", "state", "step", "summary", "display_status", "result", "pending", "directTurn"]);
        check(e.type === "REPORT", 400, "UNKNOWN_FRAME");
        const job = this.expire(this.one("SELECT * FROM jobs WHERE id=?", id(e.commandId)), now);
        check(job?.deviceId === peer.device, 404, "NOT_FOUND");
        const stepLimit=isDirect(job) && DIRECT_STEPS.includes(job.stepLimit) ? job.stepLimit : 20;
        check(Number.isSafeInteger(e.seq) && e.seq >= 1 && (job.deadline===null || e.seq <= 3*stepLimit+4), 400, "INVALID_SEQUENCE");
        if (e.seq === job.seq + 1 && !TERMINAL.has(job.state)) {
          check(REPORT_STATES.includes(e.state) && Number.isSafeInteger(e.step) && e.step >= job.step && e.step <= (job.deadline===null ? job.step+1 : stepLimit), 400, "INVALID_PROGRESS");
          const blocked = ["PENDING_APPROVAL", "PENDING_INPUT", "CANCEL_REQUESTED"].includes(job.state);
          check(!blocked || ["FAILED", "CANCELLED", "OUTCOME_UNKNOWN"].includes(e.state), 409, "HUMAN_RESPONSE_REQUIRED");
          const summary = string(e.summary, 1000);
          let pending = null, result;
          if (e.state === "PENDING_APPROVAL" || e.state === "PENDING_INPUT") {
            const p = e.pending;
            if (e.state === "PENDING_APPROVAL") {
              if (job.reviewer==="delegate") check(peer.direct && job.directInFlight && job.lastDirect?.canRequestApproval && job.directStep===e.step,409,"DIRECT_ACTION_REQUIRED");
              fields(p, ["approvalId", "observationId", "actionDigest", "summary", "button_label"]);
              check(typeof p.actionDigest === "string" && /^[0-9a-f]{64}$/.test(p.actionDigest), 400, "INVALID_DIGEST");
              pending = { approvalId: id(p.approvalId), observationId: id(p.observationId), actionDigest: p.actionDigest, summary: string(p.summary, 600) };
              if (p.button_label !== undefined) pending.button_label = string(p.button_label,120);
            } else {
              fields(p, job.operator && peer.operator ? ["questionId","prompt","operatorMayAnswer"] : ["questionId","prompt"]);
              pending = { questionId: id(p.questionId), prompt: string(p.prompt, 500) };
              if (p.operatorMayAnswer!==undefined) {
                check(p.operatorMayAnswer===true && job.directInFlight && job.directStep===e.step,409,"DIRECT_ACTION_REQUIRED");
                pending.operatorMayAnswer=true;
              }
            }
            const interaction = pending.approvalId || pending.questionId;
            check(!job.decisions.some(x => x.id === interaction), 409, "INTERACTION_REUSED");
            pending.expiresAt = iso(Math.min(job.deadline ?? Infinity, now + (pending.approvalId ? 180_000 : 300_000)));
          } else check(e.pending === undefined, 400, "UNEXPECTED_PENDING");
          if (job.directSession && pending) {
            delete job.directInFlight;delete job.directTurn;
            Object.assign(job,{pending:null,control:null,step:e.step,seq:e.seq});
            transition(job,"CANCELLED",phrase(job,"Direct control stopped before the action requiring owner verification.","소유자 확인이 필요한 동작을 실행하기 전에 직접 제어를 멈췄어요."),now);
            await this.save(job);
            ws.send(JSON.stringify({type:"ACK",commandId:job.id,seq:job.seq,state:job.state}));
            ws.send(JSON.stringify({type:"CANCEL",commandId:job.id}));
            return;
          }
          if (e.state === "DONE") result = string(e.result, 4000);
          else check(e.result === undefined, 400, "UNEXPECTED_RESULT");
          const bodyInFlight=job.directInFlight && job.lastDirect?.bodyInput;
          delete job.directInFlight;
          delete job.directTurn;
          if (e.directTurn !== undefined) {
            check(isDirect(job) && peer.direct && (job.controlScope!=="phone" || peer.phoneControl) && (!job.operator || peer.operator) && e.state==="RUNNING" && (e.step>(job.directStep || 0) || job.recovery?.turnId && e.step===job.directStep),409,"DIRECT_TURN_UNAVAILABLE");
            const turn=readTurn(e.directTurn,now,job.deadline,job.controlScope==="phone",job.operator===true,peer.editorTools===true,job.directSession ? DIRECT_TURN_TTL : undefined);
            check(job.lastDirect?.turnId!==turn.turnId && job.recovery?.turnId!==turn.turnId,409,"TURN_ALREADY_USED");
            if (turn.retryBodyTurnId) check(job.lastDirect?.bodyInput && turn.retryBodyTurnId===job.lastDirect.turnId,409,"INVALID_BODY_RETRY");
            if (turn.inspectBodyTurnId) {
              check(job.directSession && bodyInFlight && turn.inspectBodyTurnId===job.lastDirect.turnId,409,"INVALID_BODY_INSPECTION");
              job.checkLastAction=true;
            }
            if (job.recovery?.turnId) turn.replacesTurnId=job.recovery.turnId;
            job.directTurn=turn; job.directStep=e.step;
            delete job.recovery;
          }
          Object.assign(job, { pending, control: null, result, step: e.step, seq: e.seq });
          transition(job, e.state, summary, now, e.display_status === undefined ? summary : string(e.display_status,180));
          await this.save(job);
        } else check(e.seq <= job.seq, 409, "OUT_OF_SEQUENCE");
        ws.send(JSON.stringify({ type: "ACK", commandId: job.id, seq: job.seq, state: job.state }));
      } catch (e) {
        if (!(e instanceof Fault)) throw e;
        ws.send(JSON.stringify({ type: "ERROR", code: e.code }));
      }
    }));
  }

  async webSocketClose(ws, code, reason, wasClean) {
    const peer = ws.deserializeAttachment();
    const pending = this.previews.get(peer?.device);
    if (pending?.ws === ws) pending.finish(json({code:"PREVIEW_UNAVAILABLE"},409));
    if (peer?.mirror) endMirror(this,ws);
    else if (peer?.device) await this.ctx.blockConcurrencyWhile(() => this.meter.event(null, async () => {
      if (!this.socket(peer.device)) {
        const now=Date.now();
        this.sql.exec("UPDATE devices SET last_active=? WHERE id=? AND generation=?",peer.lastActive || now,peer.device,peer.generation);
        if (peer.direct) {
          const job=this.expire(this.one("SELECT * FROM jobs WHERE active=1 AND device=?",peer.device),now);
          if(isDirect(job) && !TERMINAL.has(job.state)) await this.disconnectDirect(job,now,job.deadline===null || peer.resumeDirect);
        }
      }
    }));
    if (wasClean && code !== 1005 && code !== 1006 && code !== 1015) ws.close(code, reason);
    else ws.close();
  }

  webSocketError(ws) { endMirror(this,ws); ws.close(1011, "transport error"); }
}
