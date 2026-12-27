import { DAY, TERMINAL, UUID, check, fields, id, json, seal } from "./common.js";

import { sessionRoute, submitAction, turnAvailable } from "./direct-control.js";

const jobPath = /^\/jobs\/([^/]+)(?:\/(cancel|actions|approve|answer))?$/;
export const prefix = "pwd1.";
const perMinute = 12, requestsPerDay = 600, jobsPerDay = 10, callsPerDay = 40;
const periods = new Map([["1h",3600000],["24h",DAY],["manual",null]]);
const iso = n => new Date(n).toISOString();

export function migrateDelegates(sql) {
  sql.exec("CREATE TABLE IF NOT EXISTS delegates(id TEXT PRIMARY KEY, devices TEXT NOT NULL, issued INTEGER NOT NULL, expires INTEGER, hits TEXT NOT NULL DEFAULT '[]', request_day INTEGER DEFAULT 0, requests INTEGER DEFAULT 0, day INTEGER DEFAULT 0, jobs INTEGER DEFAULT 0, calls INTEGER DEFAULT 0)");
  const columns=new Set(sql.exec("PRAGMA table_info(delegates)").toArray().map(c=>c.name));
  if (!columns.has("direct_app")) sql.exec("ALTER TABLE delegates ADD COLUMN direct_app TEXT");
  if (!columns.has("reviewer")) sql.exec("ALTER TABLE delegates ADD COLUMN reviewer TEXT NOT NULL DEFAULT 'owner' CHECK(reviewer IN ('owner','delegate'))");
  if (!columns.has("reusable")) sql.exec("ALTER TABLE delegates ADD COLUMN reusable INTEGER NOT NULL DEFAULT 0");
  if (!columns.has("phone_scope")) sql.exec("ALTER TABLE delegates ADD COLUMN phone_scope INTEGER NOT NULL DEFAULT 0");
  if (!columns.has("phone_operator")) sql.exec("ALTER TABLE delegates ADD COLUMN phone_operator INTEGER NOT NULL DEFAULT 0");
  sql.exec("CREATE UNIQUE INDEX IF NOT EXISTS reusable_link ON delegates(devices,direct_app,reviewer) WHERE reusable=1");
  sql.exec("CREATE UNIQUE INDEX IF NOT EXISTS reusable_phone ON delegates(devices,reviewer) WHERE reusable=1 AND phone_scope=1");
  if (!sql.exec("PRAGMA table_info(jobs)").toArray().some(c=>c.name==="delegate_id")) {
    sql.exec("ALTER TABLE jobs ADD COLUMN delegate_id TEXT");
  }
  sql.exec("CREATE UNIQUE INDEX IF NOT EXISTS delegate_active ON jobs(delegate_id) WHERE delegate_id IS NOT NULL AND active=1");
}

function metadata(row) {
  return {id:row.id,directApp:row.direct_app??null,...(row.phone_scope===1?{controlScope:"phone",operator:row.phone_operator===1}:{}),reviewer:row.reviewer,reusable:row.reusable===1,deviceIds:JSON.parse(row.devices),createdAt:iso(row.issued),expiresAt:row.expires===null?null:iso(row.expires)};
}

export async function manage(relay, method, tokenId, data, now, owner) {
  const link=tokenId==="link";
  if(link)check(method==="POST",405,"METHOD");
  if (method==="GET" && !tokenId) {
    const tokens=relay.sql.exec("SELECT id,devices,issued,expires,direct_app,phone_scope,phone_operator,reviewer,reusable FROM delegates WHERE expires IS NULL OR expires>? ORDER BY issued DESC",now).toArray();
    return json({tokens:tokens.map(metadata)});
  }
  if (method==="DELETE" && tokenId) {
    check(relay.one("SELECT id FROM delegates WHERE id=?",id(tokenId)),404,"NOT_FOUND");
    relay.sql.exec("DELETE FROM delegates WHERE id=?",tokenId);
    const job=relay.expire(relay.one("SELECT * FROM jobs WHERE delegate_id=? AND active=1",tokenId),now);
    if (job && !TERMINAL.has(job.state)) await relay.cancel(job,now);
    return json({revoked:true});
  }
  check(method==="POST" && (!tokenId || link),405,"METHOD");
  fields(data,link?["deviceIds","directApp","controlScope","reviewer","operator","linkId"]:["duration","deviceIds","directApp","controlScope","reviewer","operator"]);
  const phone=data.controlScope==="phone";
  check(data.controlScope===undefined || (phone && data.directApp===undefined),400,"INVALID_CONTROL_SCOPE");
  check(data.operator===undefined || (phone && data.operator===true),400,"INVALID_OPERATOR_SCOPE");
  const rawApp=data.directApp===undefined?null:data.directApp;
  check((rawApp===null && (!link || phone)) || (typeof rawApp==="string" && rawApp.trim().length>0 && rawApp.length<=80 && !/[\u0000-\u001f\u007f]/u.test(rawApp)),400,"INVALID_APP");
  const directApp=rawApp?.trim() || null;
  const duration=link?"manual":data.duration;
  check(periods.has(duration),400,"INVALID_DURATION");
  const reviewer=data.reviewer===undefined?"owner":data.reviewer;
  check(reviewer==="owner" || (reviewer==="delegate" && directApp),400,"INVALID_REVIEWER");
  check(Array.isArray(data.deviceIds) && data.deviceIds.length>=1 && data.deviceIds.length<=16,400,"INVALID_DEVICES");
  const devices=[...new Set(data.deviceIds.map(id))];
  if (directApp || phone) check(devices.length===1,400,"SELECT_ONE_DEVICE");
  for (const device of devices) check(relay.one("SELECT id FROM devices WHERE id=?",device),404,"DEVICE_NOT_FOUND");
  const deviceScope=JSON.stringify(devices);
  const existing=link && relay.one("SELECT id,phone_operator FROM delegates WHERE reusable=1 AND devices=? AND direct_app IS ? AND phone_scope=? AND reviewer=?",deviceScope,directApp,Number(phone),reviewer);
  if(link && data.linkId!==undefined)check(existing?.id===id(data.linkId),410,"LINK_REVOKED");
  const lifetime=periods.get(duration), expires=lifetime===null?null:now+lifetime;
  const key=existing?.id || crypto.randomUUID();
  const operator = phone && (data.operator===true || existing?.phone_operator===1);
  if(!existing){
    relay.sql.exec("DELETE FROM delegates WHERE expires IS NOT NULL AND expires<=?",now);
    check(relay.one("SELECT COUNT(*) AS n FROM delegates").n<16,409,"ACTIVE_TOKEN_LIMIT");
  }
  const token=prefix+await seal(relay.env,"delegate",{owner,id:key},lifetime);
  if(!existing){
    relay.sql.exec("INSERT INTO delegates(id,devices,issued,expires,direct_app,reviewer,reusable,phone_scope,phone_operator) VALUES(?,?,?,?,?,?,?,?,?)",key,deviceScope,now,expires,directApp,reviewer,Number(link),Number(phone),Number(operator));
    if(expires!==null)await relay.ensureAlarm(expires);
  } else if (operator && !existing.phone_operator) {
    relay.sql.exec("UPDATE delegates SET phone_operator=1 WHERE id=?",key);
  }
  return json({id:key,token,directApp,...(phone?{controlScope:"phone",operator}:{}),reviewer,reusable:link,deviceIds:devices,expiresAt:expires===null?null:iso(expires)},existing?200:201);
}

export function authorization(relay,key,now,request) {
  const row=relay.one("SELECT * FROM delegates WHERE id=?",key);
  check(row && (row.expires===null || row.expires>now),401,"DELEGATE_REVOKED_OR_EXPIRED");
  const path=new URL(request.url).pathname;
  const item=jobPath.exec(path);
  if(item && ["approve","answer"].includes(item[2])) check((row.direct_app && row.reviewer==="delegate") || (item[2]==="answer" && row.phone_operator===1),403,"DELEGATE_REVIEW_NOT_GRANTED");
  const direct=sessionRoute(path,request.method);
  if(direct) check(row.direct_app || row.phone_scope===1,403,"DIRECT_GRANT_REQUIRED");
  const permitted=direct || (path==="/status" && request.method==="GET") || (path==="/jobs" && request.method==="POST") ||
    (item && UUID.test(item[1]) && (item[2]!=="actions" || row.direct_app || row.phone_scope===1) && request.method===(item[2]?"POST":"GET"));
  check(permitted,403,"DELEGATE_COMMANDS_ONLY");
  const hits=JSON.parse(row.hits).filter(at=>at>now-60000);
  check(hits.length<perMinute,429,"DELEGATE_RATE_LIMIT");
  const day=Math.floor(now/DAY);
  const requests=row.request_day===day?row.requests:0;
  check(requests<requestsPerDay,429,"DELEGATE_DAILY_REQUESTS");
  hits.push(now);
  row.request_day=day;row.requests=requests+1;row.hits=JSON.stringify(hits);
  return row;
}

export function budget(relay,key,now,kind,charge) {
  const row=relay.one("SELECT expires,day,jobs,calls FROM delegates WHERE id=?",key);
  check(row && (row.expires===null || row.expires>now),401,"DELEGATE_REVOKED_OR_EXPIRED");
  const day=Math.floor(now/DAY);
  const jobs=row.day===day?row.jobs:0, calls=row.day===day?row.calls:0;
  check(kind==="jobs"?jobs<jobsPerDay:calls<callsPerDay,429,kind==="jobs"?"DELEGATE_DAILY_JOBS":"DELEGATE_DAILY_GPT");
  if (charge) relay.sql.exec("UPDATE delegates SET day=?,jobs=?,calls=? WHERE id=?",day,jobs+Number(kind==="jobs"),calls+Number(kind==="calls"),key);
}

export function delegateView(job,now) {
  const view={commandId:job.id,deviceId:job.deviceId,goal:job.goal,state:job.state,step:job.step,startedAt:iso(job.started??(job.deadline-15*60_000)),
    elapsed_ms:Math.max(0,(TERMINAL.has(job.state)?job.updated:now)-(job.started??(job.deadline-15*60_000))),display_status:job.display_status||job.summary,
    history:job.history||[],result:job.result||""};
  if (job.lastDirect) view.action_turn_id=job.lastDirect.turnId;
  if (job.directInFlight && job.state==="RUNNING") view.action_pending=true;
  if (job.recovery && job.state==="RUNNING") view.reconnecting=true;
  if (job.checkLastAction && !TERMINAL.has(job.state)) view.check_last_action=true;
  if (job.directApp) view.directApp=job.directApp;
  if (job.controlScope==="phone") view.controlScope="phone";
  if (job.deadline===null) { view.persistentDirect=true; if (job.personalDirect) view.unlimited=true; }
  else if (job.stepLimit) view.stepLimit=job.stepLimit;
  if (job.state==="RUNNING" && turnAvailable(job.directTurn,now)) view.directTurn=job.directTurn;
  if (job.state==="PENDING_APPROVAL" && job.pending) {
    view.pendingApproval=job.reviewer==="delegate" ? job.pending : {button_label:job.pending.button_label||"",expiresAt:job.pending.expiresAt};
  }
  if (job.operator) view.operator=true;
  if (job.state==="PENDING_INPUT" && job.pending && (job.reviewer==="delegate" || (job.operator && job.pending.operatorMayAnswer))) view.pendingQuestion=job.pending;
  return view;
}

export async function serveDelegate(relay,row,req,data,now) {
  const path=new URL(req.url).pathname, method=req.method, devices=JSON.parse(row.devices);
  const route=sessionRoute(path,method);
  if(route) return relay.directSession(route,data,now,row);
  if(path==="/status" && method==="GET") {
    const available=[];
    for(const key of devices) {
      const d=relay.one("SELECT id,name,last_active FROM devices WHERE id=?",key);
      if(!d)continue;
      const ws=relay.socket(key),last=ws?.deserializeAttachment()?.lastActive||d.last_active;
      available.push({deviceId:key,displayName:d.name,connection:!ws?"offline":last && now-last>=60000?"hibernating":"online"});
    }
    const recent=relay.sql.exec("SELECT * FROM jobs WHERE delegate_id=? ORDER BY active DESC,due DESC LIMIT 8",row.id).toArray()
      .map(r=>relay.expire(r,now)).filter(j=>j && devices.includes(j.deviceId)).map(j=>delegateView(j,now));
    return json({server_time:iso(now),directApp:row.direct_app??null,...(row.phone_scope===1?{controlScope:"phone",operator:row.phone_operator===1}:{}),reviewer:row.reviewer,devices:available,jobs:recent});
  }
  if(path==="/jobs" && method==="POST") {
    check(devices.includes(data.deviceId),403,"DELEGATE_DEVICE_SCOPE");
    return relay.create(data,now,row);
  }
  const item=jobPath.exec(path);
  check(item && UUID.test(item[1]) && (item[2]?method==="POST":method==="GET"),403,"DELEGATE_COMMANDS_ONLY");
  const stored=relay.one("SELECT * FROM jobs WHERE id=? AND delegate_id=?",item[1],row.id);
  const job=relay.expire(stored,now);
  check(job && devices.includes(job.deviceId),404,"NOT_FOUND");
  if(item[2]==="approve" || item[2]==="answer"){
    const appReviewer=row.reviewer==="delegate" && job.reviewer==="delegate" && row.direct_app && job.directApp===row.direct_app;
    const answered=job.decisions.some(d=>d.kind==="questions" && d.actor==="delegate" && d.id===data?.questionId);
    const operatorAnswer=item[2]==="answer" && row.phone_operator===1 && job.operator && (job.pending?.operatorMayAnswer===true || answered);
    check(appReviewer || operatorAnswer,403,"DELEGATE_REVIEW_NOT_GRANTED");
    if(item[2]==="approve"){
      fields(data,["approvalId","observationId","actionDigest"]);
      await relay.decide(job,"approvals",id(data.approvalId),{decision:"APPROVE",observationId:data.observationId,actionDigest:data.actionDigest},now,"delegate");
    } else {
      fields(data,["questionId","answer"]);
      await relay.decide(job,"questions",id(data.questionId),{answer:data.answer},now,"delegate");
    }
    return json(delegateView(job,now),202);
  }
  if(item[2]==="actions"){
    check((row.phone_scope===1 && job.controlScope==="phone") || (row.direct_app && job.directApp===row.direct_app && !job.controlScope),403,"DIRECT_GRANT_REQUIRED");
    return submitAction(relay,job,data,now);
  }
  if(item[2]==="cancel"){fields(data,[]);await relay.cancel(job,now);}
  return json(delegateView(job,now));
}
