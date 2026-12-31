import { check, digest, fields, id, json, string } from "./common.js";

export const sessionsPath="/v1/direct-sessions";
export function sessionRoute(path,method) {
  if(path===sessionsPath && ["GET","POST"].includes(method)) return {operation:method==="GET"?"devices":"open"};
  const match=/^\/v1\/direct-sessions\/([0-9a-f-]{36})(?:\/(actions|cancel|preview))?$/.exec(path);
  return match && method===(match[2]?"POST":"GET") ? {operation:match[2]||"read",id:id(match[1])} : null;
}

export const turnAvailable = (turn, now) => Boolean(turn && (turn.expiresAt === null || Date.parse(turn.expiresAt) > now));

const nodeId = value => {
  check(typeof value === "string" && /^r(?:~\d{1,2})?(?:\.\d{1,3}){0,25}$/.test(value),400,"INVALID_CONTROL");
  return value;
};

// Precise keys at the body cursor: line breaks, deletions and caret movement.
const cursorKeys = new Set(["ENTER","BACKSPACE","DELETE","LEFT","RIGHT","UP","DOWN"]);
export const BODY_TEXT_LIMIT = 4000;
// beta.46: a Chrome desktop editor screen exposes its toolbar, page and publish panel controls at
// once; the old cap of 32 cut the publish-panel controls off the turn.
export const MAX_DIRECT_CONTROLS = 96;
// A selected phrase can now span several paragraphs (a summary line and its bullet list), so the
// quote/format toolbar applies to all of those lines at once.
export const SELECT_TEXT_LIMIT = 2000;
// A single screen turn waits this long for the operator's next action. A direct session belongs to a
// remote operator who reads the phone picture before acting, so its turns last 10 minutes instead of
// the 3-minute limit of ordinary jobs (the session deadline still caps every turn).
export const TURN_TTL = 180_000;
export const DIRECT_TURN_TTL = 10 * 60_000;
// A stop request must not stay locked on a phone that never answers (for example while the
// accessibility gesture callback is lost). After this grace the stop finishes without the phone.
export const CANCEL_GRACE_MS = 12_000;
export function cancelDue(job) {
  if (!job || job.state !== "CANCEL_REQUESTED") return null;
  const requested = job.cancelRequestedAt ?? job.updated;
  if (!Number.isFinite(requested)) return null;
  return Math.min(job.deadline ?? Infinity, requested + CANCEL_GRACE_MS);
}

export function readTurn(raw, now, deadline, phone=false, operator=false, editorTools=false, turnTtl=TURN_TTL) {
  fields(raw,phone?["turnId","inApp","controls","text","currentApp","apps","bodyInput","editText","retryBodyTurnId","inspectBodyTurnId","pointer","pointText","enterKey"]:["turnId","inApp","controls","text"]);
  check(typeof raw.inApp==="boolean" && Array.isArray(raw.controls) && raw.controls.length<=MAX_DIRECT_CONTROLS &&
    Array.isArray(raw.text) && raw.text.length<=8,400,"INVALID_TURN");
  if (raw.pointer!==undefined) check(phone && operator && raw.inApp && raw.pointer===true,400,"INVALID_TURN");
  if (raw.pointText!==undefined) check(editorTools && raw.pointer===true && raw.pointText===true,400,"INVALID_TURN");
  if (raw.enterKey!==undefined) check(editorTools && phone && operator && raw.inApp && raw.enterKey===true,400,"INVALID_TURN");
  if (raw.bodyInput!==undefined) check(phone && operator && raw.inApp && raw.bodyInput===true,400,"INVALID_TURN");
  if (raw.editText!==undefined) check(phone && operator && raw.inApp && raw.editText===true,400,"INVALID_TURN");
  if (raw.retryBodyTurnId!==undefined) check(raw.bodyInput===true && id(raw.retryBodyTurnId)!==raw.turnId,400,"INVALID_TURN");
  if (raw.inspectBodyTurnId!==undefined) check(raw.pointer===true && raw.retryBodyTurnId===undefined && id(raw.inspectBodyTurnId)!==raw.turnId,400,"INVALID_TURN");
  const controls=raw.controls.map(c=>{
    fields(c,["id","label","kind"]);
    check(c.kind==="tap" || c.kind==="field",400,"INVALID_CONTROL");
    return {id:nodeId(c.id),label:string(c.label,80),kind:c.kind};
  });
  check(new Set(controls.map(c=>c.id)).size===controls.length,400,"DUPLICATE_CONTROL");
  const text=raw.text.map(line=>string(line,100));
  check(raw.inApp || (!controls.length && !text.length),400,"APP_SCOPE");
  if(phone)check(raw.inApp ? typeof raw.currentApp==="string" : raw.currentApp===undefined,400,"INVALID_TURN");
  if(raw.apps!==undefined)check(phone && !raw.inApp && Array.isArray(raw.apps) && raw.apps.length<=24,400,"INVALID_TURN");
  const apps=raw.apps?.map(name=>string(name,80));
  return {turnId:id(raw.turnId),...(apps?{apps}:{}),inApp:raw.inApp,controls,text,...(raw.enterKey?{enterKey:true}:{}),...(raw.pointText?{pointText:true}:{}),...(raw.pointer?{pointer:true}:{}),...(raw.bodyInput?{bodyInput:true}:{}),...(raw.editText?{editText:true}:{}),...(raw.retryBodyTurnId?{retryBodyTurnId:raw.retryBodyTurnId}:{}),...(raw.inspectBodyTurnId?{inspectBodyTurnId:raw.inspectBodyTurnId}:{}),...(phone && raw.inApp?{currentApp:string(raw.currentApp,80)}:{}),expiresAt:deadline===null ? null : new Date(Math.min(now+turnTtl,deadline)).toISOString()};
}

export function readAction(input) {
  const type=input?.type;
  switch(type) {
    case "CLICK": fields(input,["type","nodeId"]); return {type,nodeId:nodeId(input.nodeId)};
    case "TYPE": fields(input,["type","nodeId","text"]); return {type,nodeId:nodeId(input.nodeId),text:string(input.text,BODY_TEXT_LIMIT)};
    // beta.47: type a field through the keyboard connection piece by piece so a chip/tag input gets
    // every separator (comma, space, Enter) as its own event.
    case "TYPE_KEYS": fields(input,["type","nodeId","text"]); return {type,nodeId:nodeId(input.nodeId),text:string(input.text,BODY_TEXT_LIMIT)};
    case "KEY": fields(input,["type","key"]);
      check(typeof input.key==="string" && cursorKeys.has(input.key),400,"INVALID_KEY");
      return {type,key:input.key};
    case "MOVE_CURSOR": {
      fields(input,["type","find","before"]);
      const find=string(input.find,200);
      check(input.before===undefined || input.before===true,400,"INVALID_FIELDS");
      return {type,find,...(input.before?{before:true}:{})};
    }
    case "SELECT_TEXT": {
      fields(input,["type","find"]);
      return {type,find:string(input.find,SELECT_TEXT_LIMIT)};
    }
    case "SELECT_RANGE": {
      fields(input,["type","from","to"]);
      return {type,from:string(input.from,200),to:string(input.to,200)};
    }
    case "TYPE_AT_POINT":
    case "POINTER_TAP":
    case "TYPE_BODY": {
      const body = type !== "POINTER_TAP";
      if (type==="TYPE_BODY" && input.previewId === undefined) { fields(input,["type","text"]); return {type,text:string(input.text,BODY_TEXT_LIMIT)}; }
      fields(input,body?["type","text","previewId","x","y"]:["type","previewId","x","y"]);
      check([input.x,input.y].every(n=>Number.isInteger(n) && n>=0 && n<=9999),400,"INVALID_POINT");
      return {type,previewId:id(input.previewId),x:input.x,y:input.y,...(body?{text:string(input.text,BODY_TEXT_LIMIT)}:{})};
    }
    case "SCROLL":
      fields(input,["type","dir"]);check(["UP","DOWN","LEFT","RIGHT"].includes(input.dir),400,"INVALID_DIRECTION");return {type,dir:input.dir};
    case "DELETE_CHARS":
      fields(input,["type","count"]);
      check(Number.isInteger(input.count) && input.count>=1 && input.count<=200,400,"INVALID_COUNT");
      return {type,count:input.count};
    case "REPLACE_TEXT": {
      fields(input,["type","find","replace"]);
      const find=string(input.find,200);
      check(typeof input.replace==="string" && input.replace.length<=2000,400,"INVALID_TEXT");
      return {type,find,replace:input.replace};
    }
    case "OPEN_APP": fields(input,["type","name"]);return {type,name:string(input.name,80).trim()};
    case "ENTER": case "HOME": case "OPEN": case "BACK": case "REFRESH": fields(input,["type"]);return {type};
    case "DONE": fields(input,["type","result"]);return {type,result:string(input.result,500)};
    default: check(false,400,"INVALID_DIRECT_ACTION");
  }
}

export async function submitAction(relay,job,data,now) {
  fields(data,["turnId","action"]);
  const turnId=id(data.turnId), action=readAction(data.action);
  const actionHash=await digest(JSON.stringify(action));
  const receipt=()=>json({commandId:job.id,turnId,accepted:true},202);
  if (job.lastDirect?.turnId===turnId) {
    check(job.lastDirect.hash===actionHash,409,"TURN_ALREADY_USED");
    return receipt();
  }
  const turn=job.directTurn;
  check(job.state==="RUNNING" && turn?.turnId===turnId && turnAvailable(turn,Math.max(now,Date.now())),409,"REFRESH_DIRECT_SCREEN");
  if (!["REFRESH","DONE"].includes(action.type)) {
    check(!turn.captureBlocked,409,"PREVIEW_PROTECTED");
    check(!relay.previews.has(job.deviceId),409,"PREVIEW_BUSY");
  }
  const phone=job.controlScope==="phone";
  if(action.type==="OPEN_APP" || action.type==="HOME")check(phone,403,"PHONE_SCOPE_REQUIRED");
  if(action.type==="OPEN")check(!phone,403,"APP_SCOPE");
  if (action.type==="OPEN") check(!turn.inApp,409,"APP_ALREADY_OPEN");
  else if (action.type==="OPEN_APP") check(action.name.length>0 && !/[\u0000-\u001f\u007f]/u.test(action.name),400,"INVALID_APP");
  else if (!["DONE","REFRESH"].includes(action.type)) check(turn.inApp,403,"APP_SCOPE");
  if (action.previewId) check(phone && job.operator && turn.pointer && job.pointerReceipt?.id===action.previewId &&
    job.pointerReceipt.turnId===turnId && now-job.pointerReceipt.at<90000,409,"REFRESH_DIRECT_SCREEN");
  if (action.type==="TYPE_AT_POINT") check(phone && job.operator && turn.pointText===true,409,"CONTROL_NOT_OFFERED");
  if (action.type==="ENTER") check(phone && job.operator && turn.enterKey===true,409,"CONTROL_NOT_OFFERED");
  if (action.type==="TYPE_BODY") check(phone && job.operator && turn.bodyInput===true,409,"CONTROL_NOT_OFFERED");
  if (["DELETE_CHARS","REPLACE_TEXT","KEY","MOVE_CURSOR","SELECT_TEXT","SELECT_RANGE"].includes(action.type)) check(phone && job.operator && turn.editText===true,409,"CONTROL_NOT_OFFERED");
  if (action.nodeId) check(turn.controls.some(c=>c.id===action.nodeId && c.kind===((action.type==="TYPE"||action.type==="TYPE_KEYS")?"field":"tap")),409,"CONTROL_NOT_OFFERED");
  if (action.type==="TYPE_KEYS") check(phone && job.operator,409,"CONTROL_NOT_OFFERED");
  const ws=relay.socket(job.deviceId);
  const capabilities=ws?.deserializeAttachment();
  check(capabilities?.direct===true && (!phone || capabilities.phoneControl===true) && (!job.operator || capabilities.operator===true),409,"DIRECT_WORKER_UNAVAILABLE");
  job.lastDirect={turnId,hash:actionHash,...(["TYPE_BODY","TYPE_AT_POINT","DELETE_CHARS","REPLACE_TEXT","KEY","MOVE_CURSOR","SELECT_TEXT","SELECT_RANGE"].includes(action.type)?{bodyInput:true}:{})};
  if (job.reviewer==="delegate") job.lastDirect.canRequestApproval=turn.inApp && ["CLICK","TYPE","SCROLL","BACK"].includes(action.type);
  if (action.type!=="REFRESH") delete job.checkLastAction;
  job.directInFlight=true;
  job.summary=job.display_status=job.language==="ko" ? "공기계에서 이번 동작을 확인하고 있어요." : "Waiting for the phone to confirm this action.";
  delete job.pointerReceipt;
  delete job.directTurn;
  relay.write(job);
  try { ws.send(JSON.stringify({type:"DIRECT_ACTION",commandId:job.id,turnId,action})); }
  catch {
    await relay.disconnectDirect(job,Date.now(),capabilities.resumeDirect);
    ws.close(1011,"delivery interrupted");check(false,409,"DIRECT_DELIVERY_INTERRUPTED");
  }
  return receipt();
}
