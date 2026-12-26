import { liveScreen } from "./live-screen.js";
import { registrationPanel } from "./registration.js";
import { strings } from "./i18n.js";
import { mountBridge } from "./delegate-admin.js";
import { nextActivePoll } from "./poll-policy.js";

const $ = id => document.getElementById(id);
const terminal = new Set(["DONE", "FAILED", "CANCELLED", "EXPIRED", "OUTCOME_UNKNOWN"]);
const states = ["QUEUED","RUNNING","PENDING_APPROVAL","PENDING_INPUT","REAUTH_REQUIRED","DEVICE_LOCKED","CANCEL_REQUESTED","DONE","FAILED","CANCELLED","EXPIRED","OUTCOME_UNKNOWN"];
const read = (store, key) => { try { return store.getItem(key); } catch { return null; } };
const save = (store, key, value) => { try { if (value == null) store.removeItem(key); else store.setItem(key,value); } catch {} };
let lang = read(localStorage,"pw-lang") || (navigator.language.toLowerCase().startsWith("ko") ? "ko" : "en");
let data, selected = "", socket, timer, failures = 0, refreshing, pendingStatus, offset = 0;
let jobs = new Map(), busy = new Set(), enabled = false;
const lastSeen = new Map();
let activeTimer, polling = false, readGate = new AbortController(), retryAt = 0, pollErrors = 0;
const approvalControls = new Map();
const t = key => strings[lang][key];
const mirror=liveScreen(t);
const stateName = state => t("states").split("|")[states.indexOf(state)] || state;
const local = value => new Date(value).toLocaleTimeString(lang,{hour:"2-digit",minute:"2-digit"});
const duration = millis => { const seconds = Math.max(0, Math.ceil(millis/1000)); return [Math.floor(seconds/3600),Math.floor(seconds/60)%60,seconds%60].map(n=>String(n).padStart(2,"0")).join(":"); };
const node = (tag, text, cls) => { const el = document.createElement(tag); if(text != null) el.textContent = text; if(cls)el.className=cls; return el; };
const say = text => { $("notice").textContent = text; $("notice").hidden = !text; };
const isIos = /iPad|iPhone|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
const aTicket = value => /^\d{6}(?:\.[\w-]{20,80})?$/.test(value);
let wantsPair=new URLSearchParams(location.search).has("pair");
const manage=new URLSearchParams(location.search).has("manage");
function readPairLink() {
  const value=new URLSearchParams(location.hash.slice(1)).get("pair");
  if(location.hash==="#paired") {save(sessionStorage,"pw-pair",null);history.replaceState(null,"",location.pathname+location.search);}
  if(value && aTicket(value)) {
    save(sessionStorage,"pw-pair",value);wantsPair=true;
    history.replaceState(null,"","/?pair=1");
  }
  const ticket=wantsPair ? read(sessionStorage,"pw-pair")||"" : "";
  $("code").value=ticket.slice(0,6);$("pair-ticket").value=ticket.includes(".")?ticket:"";
  if(wantsPair){$("login").hidden=false;$("desk").hidden=true;}
}
readPairLink();window.addEventListener("hashchange",readPairLink);
$("code").oninput=()=>{$("code").value=$("code").value.replace(/[^0-9]/g,"").slice(0,6);$("pair-ticket").value="";save(sessionStorage,"pw-pair",null);};
$("connection-test").onclick=async()=>{
  const button=$("connection-test");button.disabled=true;
  try {
    const result=await fetch("/health",{cache:"no-store",credentials:"omit"});
    const health=await result.json().catch(()=>({}));
    $("connection-result").textContent=t(health.app==="pocket-worker" && health.setup==="ready"?"healthOk":
      health.setup==="required"?"healthSetup":result.status===403?"healthDenied":"healthDeploy");
  } catch {$("connection-result").textContent=t("offlineMsg");}
  finally {button.disabled=false;}
};
$("dismiss").onclick = () => { save(localStorage,"pw-ios","1"); $("ios").hidden=true; };
const standardApk = $("bridge-update").getAttribute("href");
function translate() {
  document.documentElement.lang=lang;
  document.querySelectorAll("[data-t]").forEach(el=>el.textContent=t(el.dataset.t));
  $("pair-language").value=lang;
  $("bridge-update").href=lang==="en" ? standardApk.replace(/\.apk$/, "-en.apk") : standardApk;
  $("lang").textContent=lang==="en"?"한국어":"English";
  $("lang").lang=lang==="en"?"ko":"en";
  $("admin-login").href="/web/login?lang="+lang;
  $("ios").hidden=!isIos || read(localStorage,"pw-ios")==="1";
  if(data)render();
}
$("lang").onclick=()=>{lang=lang==="en"?"ko":"en";save(localStorage,"pw-lang",lang);say("");translate();};
function stop() { mirror.stop(); clearTimeout(timer);clearTimeout(activeTimer);readGate.abort();readGate=new AbortController();pendingStatus=null; if(socket){const old=socket;socket=null;old.onclose=null;old.close();} }
function signedOut() { register.clear();bridge.clear();stop();enabled=false;data=null;jobs.clear();$("desk").hidden=true;$("live").hidden=true;$("logout").hidden=true;$("login").hidden=false; }
async function api(path, body, retry=true, method=body===undefined?"GET":"POST") {
  const r=await fetch(path,{method,signal:method==="GET"?readGate.signal:undefined,credentials:"same-origin",cache:"no-store",headers:body===undefined?{}:{"Content-Type":"application/json"},body:body===undefined?undefined:JSON.stringify(body)});
  if(r.status===401 && retry) {
    if(!refreshing) refreshing=fetch("/web/refresh",{method:"POST",credentials:"same-origin",cache:"no-store"}).finally(()=>refreshing=null);
    if((await refreshing).ok)return api(path,body,false,method);
  }
  if(r.status===401){signedOut();throw Error(t("privacy"));}
  if(!r.ok){const d=await r.json().catch(()=>({}));const error=Error(t(({PAIRING_UNAVAILABLE:"pairUnavailable",INVITE_EXPIRED:"qrExpired",INVITE_CONSUMED:"qrExpired",TRY_LATER:"slowDown",DEVICE_OFFLINE:"workerOffline",ACTIVE_TOKEN_LIMIT:"kitLimit",LINK_REVOKED:"linkGone",UPDATE_WORKER_FOR_OPERATOR:"phoneUpdate",DELEGATE_BUSY:"workerBusy",DEVICE_BUSY:"workerBusy",PICKLE_NOT_CONNECTED:"noOperator",ACCOUNT_ADMIN_REQUIRED:"ownerForKit"})[d.code] || (r.status===429?"slowDown":"error")));error.code=d.code;error.retryAfterMs=1000*(Number(r.headers.get("Retry-After"))||0);throw error;}
  return r.status===204 ? null : r.json();
}
const run = async action => { try {await action();} catch(e){if(e.name!=="AbortError")say(navigator.onLine?e.message:t("offlineMsg"));} };
$("logout").onclick=()=>run(async()=>{await api("/web/logout",{},false);save(sessionStorage,"pw-pair",null);signedOut();say("");});
async function update() {
  if(document.hidden)return;
  if(pendingStatus)return pendingStatus;
  const gate=readGate;
  const request=(async()=>{
    const snapshot=await api("/status");
    if(gate.signal.aborted || document.hidden)return;
    if(wantsPair){$("login").hidden=false;return;}
    if(snapshot.direct_session || (!manage && snapshot.devices.length)){location.replace("/control");return;}
    data=snapshot;offset=Date.parse(data.server_time)-Date.now();enabled=true;
    for(const job of snapshot.jobs) merge(job);
    const listed = new Set(snapshot.jobs.map(j=>j.commandId));
    for(const [id,j] of jobs) if(!listed.has(id) && Date.parse(j.updatedAt)<=Date.parse(snapshot.server_time)) jobs.delete(id);
    $("desk").hidden=false;$("live").hidden=false;$("logout").hidden=false;$("login").hidden=true;
    render();planActive();
  })();
  pendingStatus=request;
  try {return await request;} finally {if(pendingStatus===request)pendingStatus=null;}
}
function merge(job) {
  const prev=jobs.get(job.commandId);
  if(!prev || Date.parse(job.updatedAt)>=Date.parse(prev.updatedAt)) {jobs.set(job.commandId,job);lastSeen.set(job.commandId,Date.now());}
  if(jobs.size>32){const old=[...jobs.values()].filter(j=>terminal.has(j.state)).sort((a,b)=>a.updatedAt.localeCompare(b.updatedAt))[0];if(old)jobs.delete(old.commandId);}
}
function planActive() {
  clearTimeout(activeTimer);
  if(polling || !enabled || !navigator.onLine)return;
  const next=nextActivePoll(jobs.values(),document.visibilityState,Date.now(),lastSeen);
  if(!next)return;
  activeTimer=setTimeout(async()=>{
    if(document.visibilityState!=="visible" || !enabled)return;
    polling=true;
    try {
      const current=await api("/v1/commands/"+next.id);
      if(document.visibilityState==="visible"){const changed=jobs.get(next.id)?.updatedAt!==current.updatedAt;merge(current);if(changed){renderJobs();updateSelectedButton();}}
      pollErrors=0;retryAt=0;
    } catch(e) {
      if(e.name!=="AbortError")retryAt=Date.now()+Math.max(e.retryAfterMs||0,Math.min(120000,5000*2**Math.min(pollErrors++,5)));
    } finally {polling=false;planActive();}
  },Math.max(next.delay,retryAt-Date.now()));
}
function schedule(delay,task){clearTimeout(timer);if(enabled && !document.hidden)timer=setTimeout(()=>run(task),delay);}
function stream() {
  if(socket || !enabled || document.hidden)return;
  const ws=new WebSocket(location.origin.replace(/^http/,"ws")+"/v1/controller/socket");socket=ws;
  ws.onopen=()=>{if(ws!==socket)return;failures=0;renderLink();schedule(300000,async function refresh(){try{await update();}finally{schedule(300000,refresh);}});};
  ws.onmessage=e=>{if(ws!==socket)return;try{const msg=JSON.parse(e.data);if(msg.type==="STATUS"){merge(msg.job);renderJobs();if(data) updateSelectedButton();planActive();}}catch{}};
  ws.onclose=()=>{if(ws!==socket)return;socket=null;renderLink();const delay=Math.min(120000,15000*2**Math.min(failures++,3))*(0.85+Math.random()*.3);
    schedule(delay,recover);};
}
async function recover(){try{await update();if(enabled)stream();}catch(e){if(enabled)schedule(60000,recover);throw e;}}
function renderLink() {
  const live=socket?.readyState===WebSocket.OPEN;
  $("live").textContent=t(live?"live":"retry");$("live").className="chip "+(live?"ok":"warn");
}
function control(label, op, cls="") {
  const b=node("button",label,cls);b.type="button";
  b.onclick=()=>run(async()=>{b.disabled=true;try{await op();}finally{b.disabled=false;tick();}});return b;
}
function updateSelectedButton() {
  mirror.select(selected);
  $("open-direct").href=selected?"/control?device="+encodeURIComponent(selected):"/control";
}
const register=registrationPanel(api,t,update,say);
function render() {
  register.render(data);
  renderLink();$("devices").replaceChildren();
  if(!data.devices.some(d=>d.deviceId===selected))selected=data.devices[0]?.deviceId || "";
  bridge.devices(data.devices,selected,data.can_manage_delegates);
  if(!data.devices.length){$("devices").append(node("p",t("empty"),"muted"));}
  else {
    const select=node("select");select.setAttribute("aria-label",t("select"));
    data.devices.forEach(d=>{const option=node("option",d.displayName+" · "+t(d.connection));option.value=d.deviceId;select.append(option);});
    select.value=selected;select.onchange=()=>{selected=select.value;bridge.devices(data.devices,selected,data.can_manage_delegates);renderJobs();updateSelectedButton();};$("devices").append(select);
  }
  const meters=$("meters");meters.replaceChildren();
  for(const [key,label] of [["daily_requests","requests"],["daily_sqlite_writes","writes"]]){
    const percent=data.estimated_percent[key],box=node("div",null,"meter");
    box.append(node("div",t(label)+" · "+data[key].toLocaleString(lang)+" / "+data.limits[key].toLocaleString(lang)+" · "+percent+"%"));
    const bar=node("progress");bar.max=100;bar.value=Math.min(100,percent);bar.setAttribute("aria-label",t(label));box.append(bar);meters.append(box);
  }
  $("calls").textContent=data.daily_gpt_calls.toLocaleString(lang);updateSelectedButton();renderJobs();tick();
}
function decision(job,p,answer){
  return async()=>{
    if(busy.has(p.approvalId) || Date.parse(p.expiresAt)<=Date.now()+offset)return;
    busy.add(p.approvalId);tick();
    try{await api("/v1/commands/"+job.commandId+"/approvals/"+p.approvalId,{decision:answer,observationId:p.observationId,actionDigest:p.actionDigest});await update();}
    finally{busy.delete(p.approvalId);tick();}
  };
}
function renderJobs() {
  const top=$("approvals"), list=$("jobs");
  const answers=new Map([...list.querySelectorAll("input[data-question]")].map(i=>[i.dataset.question,i.value]));
  top.replaceChildren();list.replaceChildren();approvalControls.clear();
  const ordered=[...jobs.values()].sort((a,b)=>b.updatedAt.localeCompare(a.updatedAt));
  for(const j of ordered){
    const p=j.pendingApproval;
    if(j.state==="PENDING_APPROVAL" && p) {
      const card=node("section",null,"review"), actions=node("div",null,"actions"), expiry=node("small");
      card.append(node("h2",t(j.reviewer==="delegate"?"agentReview":"review")),node("small",data?.devices.find(d=>d.deviceId===j.deviceId)?.displayName || j.deviceId));
      if(j.goal)card.append(node("p",t("kitGoal")+" · "+j.goal));
      card.append(node("p",j.display_status),node("p",p.summary),node("p",t("button")+" · "+(p.button_label||t("untitled"))));
      const yes=control(t("approve"),decision(j,p,"APPROVE")), no=control(t("deny"),decision(j,p,"DENY"),"danger");
      actions.append(yes,no);card.append(expiry,actions);top.append(card);approvalControls.set(p.approvalId,{p,yes,no,expiry});
    }
    if(j.deviceId!==selected)continue;
    const box=node("article",null,"job"), events=node("div",null,"events");
    if(j.goal)box.append(node("p",j.goal,"user-turn"));
    box.append(node("h3",stateName(j.state)));
    for(const h of (j.history||[]).slice(-48).reverse()){
      const e=node("div",null,"event");e.append(node("small",t("step")+" "+h.step+" · "+local(h.at)+" · "+duration(h.elapsed_ms||0)),node("p",h.display_status || stateName(h.state)));events.append(e);
    }
    if(j.result)box.append(node("p",j.result));
    if(j.pendingQuestion){const q=j.pendingQuestion,i=node("input");i.dataset.question=q.questionId;i.value=answers.get(q.questionId)||"";i.maxLength=500;i.setAttribute("aria-label",t("answer"));
      if(j.reviewer==="delegate")box.append(node("small",t("agentQuestion")));
      box.append(node("p",q.prompt),i,control(t("reply"),async()=>{if(i.value.trim()){await api("/v1/commands/"+j.commandId+"/questions/"+q.questionId,{answer:i.value.trim()});await update();}}));}
    if(!terminal.has(j.state))box.append(control(t("cancel"),async()=>{await api("/v1/commands/"+j.commandId+"/cancel",{});await update();},"ghost"));
    box.append(events);const details=node("details");details.append(node("summary",t("logs")),node("pre",JSON.stringify({state:j.state,step:j.step,commandId:j.commandId},null,2)));box.append(details);list.append(box);
  }
  if(!list.children.length)list.append(node("p",t("nojobs"),"muted"));tick();
}
function tick(){
  if(!data || document.hidden)return;const now=Date.now()+offset;
  const reset=Date.parse(data.reset_at_utc);
  $("reset").textContent=t("reset")+" · "+new Date(reset).toLocaleString(lang,{month:"short",day:"numeric",hour:"2-digit",minute:"2-digit"})+" ("+t("local")+", 00:00 UTC) · "+duration(reset-now);
  for(const [id,{p,yes,no,expiry}] of approvalControls){const remaining=Date.parse(p.expiresAt)-now;yes.disabled=no.disabled=remaining<=0||busy.has(id);expiry.textContent=t("expires")+" · "+duration(remaining);}
}
$("refresh").onclick=()=>run(update);
$("dash-photo-send").onclick=()=>run(async()=>{
  if(!selected){say(t("error"));return;}
  const files=[...$("dash-photo").files];
  if(!files.length){$("dash-photo").focus();return;}
  let ok=0;
  for(const file of files){
    const mime=(file.type||"").toLowerCase();
    if(!["image/jpeg","image/png","image/webp","image/gif"].includes(mime)){say(t("photoFailed"));continue;}
    $("dash-photo-status").textContent=t("photoSending")+" · "+file.name;
    const r=await fetch("/v1/photos?deviceId="+encodeURIComponent(selected)+"&name="+encodeURIComponent(file.name)+"&mime="+encodeURIComponent(mime),
      {method:"POST",credentials:"same-origin",cache:"no-store",headers:{"Content-Type":mime},body:file});
    if(!r.ok){const d=await r.json().catch(()=>({}));say(t("photoFailed")+(d.code?" · "+d.code:""));continue;}
    ok++;
  }
  $("dash-photo").value="";
  $("dash-photo-status").textContent=t("photoSent")+" · "+ok+" / "+files.length;
});
document.addEventListener("visibilitychange",()=>{if(document.visibilityState==="hidden")stop();else if(enabled)run(recover);});
window.addEventListener("online",()=>{if(enabled)run(recover);});window.addEventListener("offline",()=>{stop();renderLink();say(t("offlineMsg"));});
setInterval(tick,1000);
function phoneLinkChanged(id,link) {
  const device=data?.devices.find(d=>d.deviceId===id);
  if (!device) return;
  device.pickle_link=link;
  device.default_executor=link?.operator ? "pickle" : "worker";
  updateSelectedButton();
}
const bridge=mountBridge({api,t,run,onPhoneLink:phoneLinkChanged});
translate();
run(async()=>{try{await update();stream();}catch(e){if(e.message!==t("privacy"))throw e;}});
if("serviceWorker" in navigator)navigator.serviceWorker.register("/sw.js").catch(()=>{});
