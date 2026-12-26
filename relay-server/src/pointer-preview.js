import { check, fields, id, json } from "./common.js";
import { turnAvailable } from "./direct-control.js";

// Phones send a 1280px-wide JPEG; base64 of the 190 KB byte cap fits in this many characters.
export const PREVIEW_BASE64_LIMIT = 260000;

export function requestPreview(relay, job, data, now) {
  fields(data, ["turnId"]);
  const turn = job.directTurn, turnId = id(data.turnId);
  check(job.operator && job.controlScope === "phone" && job.state === "RUNNING" && turn?.pointer === true &&
    turn.turnId === turnId && turnAvailable(turn,now), 409, "REFRESH_DIRECT_SCREEN");
  const ws = relay.socket(job.deviceId);
  check(ws,409,"DIRECT_WORKER_UNAVAILABLE");
  check(!relay.previews.has(job.deviceId) && now - (job.pointerReceipt?.at || 0) >= 1500, 409, "PREVIEW_BUSY");
  const requestId = crypto.randomUUID();
  const previewWait = new Promise(resolve => {
    const finish = response => {
      clearTimeout(timer);
      relay.previews.delete(job.deviceId);
      resolve(response);
    };
    const timer = setTimeout(() => finish(json({code:"PREVIEW_UNAVAILABLE"}, 408)), 7500);
    relay.previews.set(job.deviceId, {requestId, turnId, jobId:job.id, ws, finish});
    try {
      job.pointerReceipt = {id:requestId, turnId, at:now};
      relay.write(job);
      ws.send(JSON.stringify({type:"PREVIEW_REQUEST", commandId:job.id, requestId, turnId}));
    } catch {
      finish(json({code:"PREVIEW_UNAVAILABLE"}, 409));
    }
  });
  return {previewWait};
}

export function receivePreview(relay, ws, device, packet, now) {
  const pending = relay.previews.get(device);
  if (!pending || ws !== pending.ws || packet.requestId !== pending.requestId || packet.commandId !== pending.jobId || packet.turnId !== pending.turnId) return;
  const job = relay.expire(relay.one("SELECT * FROM jobs WHERE id=?",pending.jobId), now);
  const grant = job?.delegateId && relay.one("SELECT expires FROM delegates WHERE id=?",job.delegateId);
  const live = job?.state === "RUNNING" && job.directTurn?.turnId === pending.turnId &&
    turnAvailable(job.directTurn,now) && (!job.delegateId || grant && (grant.expires === null || grant.expires > now));
  if (live && ["SECURE_WINDOW","SECURITY_WARNING"].includes(packet.blocked)) {
    // Retire every control from this turn, including on other tabs and reloads.
    const {turnId,expiresAt}=job.directTurn;
    job.directTurn={turnId,expiresAt,inApp:true,captureBlocked:packet.blocked,controls:[],text:[]};
    delete job.pointerReceipt;
    const secure=packet.blocked==="SECURE_WINDOW";
    job.summary=job.display_status=job.language==="ko"
      ? (secure ? "보안 창이 화면 캡처를 차단했어요." : "화면을 가져올 수 없고 보안 경고 문구가 감지됐어요.")
      : (secure ? "A protected window blocked the picture." : "Picture unavailable. The phone detected a security warning.");
    relay.write(job);
    pending.finish(json({code:"PREVIEW_PROTECTED",reason:packet.blocked},409));
    return;
  }
  if (live && packet.appChanged===true) {
    delete job.pointerReceipt;
    delete job.directTurn;
    job.summary=job.display_status=job.language==="ko" ? "전환된 앱의 화면을 읽고 있어요." : "Reading the newly opened app.";
    relay.write(job);
    pending.finish(json({code:"PREVIEW_APP_CHANGED"},409));
    return;
  }
  const image = packet.jpeg;
  if (!live || typeof image !== "string" || image.length > PREVIEW_BASE64_LIMIT || !image.startsWith("/9j/") ||
      !/^[A-Za-z0-9+/]+={0,2}$/.test(image) || image.length % 4 !== 0) {
    pending.finish(json({code:"PREVIEW_UNAVAILABLE"},409));
    return;
  }
  pending.finish(json({previewId:pending.requestId, turnId:pending.turnId, jpeg:image}));
}
