import { directControls } from "./direct-controls.js";
const el=id=>document.getElementById(id);
const personal=location.pathname.replace(/\/$/,"")==="/control", base="/v1/direct-sessions";
const terminal=new Set(["DONE","FAILED","CANCELLED","EXPIRED","OUTCOME_UNKNOWN"]);
const words={
  unknownVersion:["Version unavailable. Check the APK on the spare phone.","버전 정보 없음 · 공기계 APK를 확인하세요."],
  title:["Direct control","직접 제어"],connect:["Connect","연결"],device:["Spare phone","공기계"],screen:["Phone screen","공기계 화면"],
  start:["Start direct control","직접 제어 시작"],refresh:["Refresh screen status","화면 상태 새로고침"],stop:["Stop direct control","직접 제어 중지"],
  timeline:["Timeline","실행 기록"],manage:["Manage devices","기기 관리"],switch:["Sign in with device code","기기 코드로 로그인"],disconnect:["Disconnect","연결 끊기"],
  choose:["Select a phone","공기계를 선택하세요"],offline:["Open Pocket Worker on the paired spare phone and refresh.","페어링한 공기계에서 Pocket Worker를 열고 새로고침하세요."],
  closing:["Closing the waiting task and opening the current screen…","대기 중인 작업을 닫고 현재 화면을 열고 있어요."],
  scoped:["This link has no direct controls. Open a direct-control link from your controller.","이 링크에는 직접 제어 권한이 없어요. 원래 폰에서 직접 제어 링크를 열어 주세요."],
  busy:["Another session is using this phone.","다른 세션에서 이 공기계를 사용하고 있어요."],
  update:["Update and open Pocket Worker on the spare phone.","공기계의 Pocket Worker를 업데이트하고 열어 주세요."],
  expired:["This connection expired or was disconnected. Reopen your connection link.","연결이 만료되었거나 해제됐어요. 연결 링크를 다시 열어 주세요."],
  rate:["Request limit reached. Try again in a minute.","요청 한도에 도달했어요. 잠시 후 새로고침하세요."],
  dailyRate:["Daily request limit reached. Refresh after 00:00 UTC.","오늘 요청 한도에 도달했어요. 한국 시간 오전 9시 이후 새로고침하세요."],
  newPicture:["Choose a position in a fresh picture.","공기계의 새 화면에서 위치를 다시 선택하세요."],
  processing:["Waiting for the phone to confirm this action.","공기계에서 이번 동작을 확인하고 있어요."],
  switching:["Reading the newly opened app.","전환된 앱의 화면을 읽고 있어요."],
  unconfirmed:["Result unconfirmed. Refresh before trying again.","결과를 확인하지 못했어요. 다시 누르기 전에 상태를 새로고침하세요."],
  network:["Could not reach the relay. Refresh to retry.","중계 서버에 연결하지 못했어요. 새로고침으로 다시 시도하세요."],
  photoTitle:["Send photos to the tablet gallery","태블릿 갤러리로 사진 보내기"],
  photoHint:["Photos are saved on the spare phone in Pictures/PocketWorker, so the newest appear first in the app photo picker.","사진은 공기계의 Pictures/PocketWorker에 저장되어 앱 사진 선택기 맨 위에 뜨습니다."],
  photoSend:["Send to spare phone","사진 보내기"],
  photoSending:["Sending","보내는 중"],
  photoSent:["Sent","보냈어요"],
  photoSaved:["Saved to gallery","갤러리에 저장됨"],
  photoQueued:["Waiting for the spare phone","공기계 연결 대기"],
  photoFailed:["Photo failed","사진 전송 실패"],
  photoPick:["Choose photos first.","먼저 사진을 고르세요."]};
let lang;try{lang=localStorage.getItem("pw-lang");}catch{}
if(!["en","ko"].includes(lang))lang=navigator.language.toLowerCase().startsWith("ko")?"ko":"en";
const t=key=>words[key][lang==="ko"?1:0];
let token="",connected=false,busy=false,devices=[],selected="",app=null,phone=false,job=null,requestId="",closing=false,offset=0,retryAt=0;
let photoBusy=false,photos=[];
const now=()=>Date.now()+offset;
const note=message=>{el("notice").textContent=message;};
const active=()=>job && !terminal.has(job.state);
const selectedDevice=()=>devices.find(d=>d.deviceId===selected);
const wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const tabKey="pw-direct-tab-v1";
function remember(){
  if(personal || !job?.persistentDirect || !token)return;
  try{sessionStorage.setItem(tabKey,JSON.stringify({token,selected,name:selectedDevice()?.displayName,requestId,commandId:job.commandId}));}catch{}
}
function clear(){
  if(!personal)try{sessionStorage.removeItem(tabKey);}catch{}
  token="";connected=false;devices=[];selected="";app=null;phone=false;job=null;requestId="";closing=false;retryAt=0;
}
async function api(path,body,renew=true){
  if(Date.now()<retryAt)throw Error(t("rate"));
  const r=await fetch(path,{method:body===undefined?"GET":"POST",credentials:personal?"same-origin":"omit",cache:"no-store",referrerPolicy:"no-referrer",
    headers:{...(!personal?{Authorization:"Bearer "+token}:{}),...(body===undefined?{}:{"Content-Type":"application/json"})},body:body===undefined?undefined:JSON.stringify(body)});
  if(r.status===401 && personal && renew && (await fetch("/web/refresh",{method:"POST",credentials:"same-origin",cache:"no-store"})).ok)return api(path,body,false);
  if(r.status===401){clear();if(personal)location.replace("/?pair=1");throw Error(t("expired"));}
  const data=await r.json();
  if(!r.ok){
    const code=data.code||"";
    if(r.status===429){
      const day=86400000;
      retryAt=code==="DELEGATE_DAILY_REQUESTS" ? Date.now()+day-(now()%day) : Date.now()+1000*(Number(r.headers.get("Retry-After"))||60);
    }
    const key=code==="DIRECT_GRANT_REQUIRED"?"scoped":code==="DEVICE_BUSY" || code==="DELEGATE_BUSY"?"busy":code==="DEVICE_OFFLINE" || code==="DIRECT_WORKER_UNAVAILABLE"?"offline":
      code.startsWith("UPDATE_WORKER")?"update":code==="DELEGATE_DAILY_REQUESTS"?"dailyRate":r.status===429?"rate":"network";
    throw Object.assign(Error(t(key)),{code,reason:data.reason});
  }
  return data;
}
async function loadDevices(){
  const result=await api(base);
  connected=true;devices=result.devices;app=result.directApp;phone=result.controlScope==="phone";canManage=result.can_manage===true;offset=Date.parse(result.server_time)-Date.now();
  const requested=new URLSearchParams(location.search).get("device");
  if(!selectedDevice())selected=devices.some(d=>d.deviceId===requested)?requested:devices.length===1?devices[0].deviceId:"";
}
async function readJob(){
  if(job){
    job=await api(base+"/"+job.commandId);
    const device=selectedDevice();
    if(device && job.device_connection){
      device.connection=job.device_connection;
      device.worker_version=job.worker_version;
    }
  }
}
async function nextScreen(opening=false){
  // An Android launch can take 11 seconds to return. Only poll once more if no new turn arrived.
  for(const delay of (opening ? [900,2000,3500,7500] : [900,2000,3500])){
    if(!active() || job.directTurn || document.hidden)return;
    await wait(delay);
    if(!active() || job.directTurn || document.hidden)return;
    await readJob();draw();
  }
}
async function openSession(){
  if(!selectedDevice())return;
  requestId ||= crypto.randomUUID();
  // Show the latest photos for this phone when a session opens.
  if(phone) refreshPhotos().catch(()=>{});
  const payload={deviceId:selected,requestId,language:lang};
  let result=await api(base,payload);
  for(const delay of [800,1800,3200]){
    if(!result.closing)break;
    closing=true;note(t("closing"));await wait(delay);
    if(document.hidden)return;
    result=await api(base,payload);
  }
  if(result.closing)return;
  closing=false;job=result;remember();note("");await nextScreen();
}
async function refresh(){
  if(active()){await readJob();return;}
  await loadDevices();
  if(!job && selected)await openSession();
}
async function run(fn){
  if(busy)return;
  busy=true;note("");draw();
  try{await fn();}catch(e){note(e instanceof TypeError?t("network"):e.message);}
  finally{busy=false;draw();}
}
const renderControls=directControls((jobId,turnId,action)=>run(async()=>{
  if(job?.commandId!==jobId || job?.directTurn?.turnId!==turnId)return;
  job.display_status=t("processing");
  delete job.directTurn;
  draw();
  try{await api(base+"/"+jobId+"/actions",{turnId,action});}
  catch(e){
    if(job?.commandId!==jobId)throw e;
    job.display_status=t("unconfirmed");
    if(!["REFRESH_DIRECT_SCREEN","PREVIEW_PROTECTED","PREVIEW_BUSY","TURN_ALREADY_USED","CONTROL_NOT_OFFERED","DIRECT_WORKER_UNAVAILABLE","DIRECT_DELIVERY_INTERRUPTED"].includes(e.code))throw e;
    await readJob();
    if(action.previewId && job.directTurn?.pointer && !job.check_last_action)note(t("newPicture"));
    return;
  }
  await nextScreen(action.type==="OPEN_APP");
}),now,async(jobId,turnId)=>{
  try{return await api(base+"/"+jobId+"/preview",{turnId});}
  catch(e){
    if(e.code==="PREVIEW_APP_CHANGED" && job?.commandId===jobId && job.directTurn?.turnId===turnId){
      delete job.directTurn;
      job.display_status=t("switching");
      draw();
      await run(nextScreen);
      if(job?.commandId===jobId && job.directTurn?.pointer)e.nextTurn=job.directTurn.turnId;
    }
    if(e.code==="PREVIEW_PROTECTED" && job?.commandId===jobId && job.directTurn?.turnId===turnId){
      const {expiresAt}=job.directTurn;
      job.directTurn={turnId,expiresAt,inApp:true,captureBlocked:e.reason,controls:[],text:[]};
      job.display_status="";
      draw();
    }
    if(job?.commandId===jobId && ["REFRESH_DIRECT_SCREEN","PREVIEW_UNAVAILABLE","DIRECT_WORKER_UNAVAILABLE"].includes(e.code)){
      await readJob();draw();
    }
    throw e;
  }
});
let reconnectTimer=null, reconnectDelay=2000;
function watchReconnect(){
  const rateWait=retryAt-Date.now();
  // A personal /control page also follows a session that waits for the spare phone to come back
  // (job.reconnecting), so the resumed screen appears by itself instead of waiting for a click.
  const scoped=personal || Boolean(job?.persistentDirect);
  const waiting=Boolean(job?.reconnecting) || Boolean(job?.persistentDirect) && rateWait>0;
  if(!scoped || !waiting || document.hidden){clearTimeout(reconnectTimer);reconnectTimer=null;reconnectDelay=2000;return;}
  if(reconnectTimer!==null || busy)return;
  const waitingFor=job.commandId;
  reconnectTimer=setTimeout(()=>{
    reconnectTimer=null;reconnectDelay=Math.min(10000,Math.max(2000,reconnectDelay+2000));
    if(!document.hidden && job?.commandId===waitingFor)run(refresh);
  },Math.max(reconnectDelay,rateWait+150));
}
function keyToolsAvailable(){
  // Precise key and cursor actions exist from Pocket Worker 0.1.0-beta.39.
  const version=selectedDevice()?.worker_version||"";
  const m=/^(\d+)\.(\d+)\.(\d+)(?:-(?:alpha|beta|rc)\.(\d+))?/.exec(version);
  if(!m)return false;
  const major=Number(m[1]),minor=Number(m[2]),patch=Number(m[3]),beta=Number(m[4]||0);
  return major>0 || minor>1 || (minor===1 && (patch>0 || beta>=39));
}
function rangeToolsAvailable(){
  // Multi-line selections and start-to-end range selections exist from Pocket Worker 0.1.0-beta.44.
  const version=selectedDevice()?.worker_version||"";
  const m=/^(\d+)\.(\d+)\.(\d+)(?:-(?:alpha|beta|rc)\.(\d+))?/.exec(version);
  if(!m)return false;
  const major=Number(m[1]),minor=Number(m[2]),patch=Number(m[3]),beta=Number(m[4]||0);
  return major>0 || minor>1 || (minor===1 && (patch>0 || beta>=44));
}
function draw(){
  watchReconnect();
  document.documentElement.lang=lang;el("lang").textContent=lang==="en"?"한국어":"English";
  for(const tag of document.querySelectorAll("[data-label]"))tag.textContent=t(tag.dataset.label);
  el("auth").hidden=personal || connected;el("key").disabled=busy;el("auth").querySelector("button").disabled=busy;
  el("switch").hidden=!personal;el("manage").hidden=!personal || !connected || !canManage;
  el("disconnect").hidden=personal || !connected;
  el("device-panel").hidden=!connected;
  el("device").replaceChildren(...(!selected?[new Option(t("choose"),"")]:[]),...devices.map(d=>new Option(d.displayName,d.deviceId)));
  el("device").value=selected;el("device").disabled=busy || !!active() || devices.length<=1;
  el("device-state").textContent=(selectedDevice()?.connection||"offline").toUpperCase();
  const phoneInfo=selectedDevice();
  el("worker-version").textContent=phoneInfo?.worker_version || (phoneInfo && phoneInfo.connection!=="offline"?t("unknownVersion"):"—");
  el("job-id").textContent=job?.commandId||"—";el("job-state").textContent=job?.state==="CANCELLED"?"CANCELED":job?.state||"IDLE";
  const budget=job && !job.persistentDirect ? " / "+(job.stepLimit||20) : "";
  el("progress").textContent=(job?.step||0)+budget+" · "+Math.floor((job?.elapsed_ms||0)/1000)+"s";
  renderControls(job,app,busy,phone,keyToolsAvailable(),rangeToolsAvailable());
  el("action").textContent=job?.directTurn?.captureBlocked?el("screen-state").textContent:
    job?.action_pending?t("processing"):job?.display_status||"—";
  el("result").textContent=job?.result||(job && terminal.has(job.state)?job.display_status:"")||"—";
  el("history").replaceChildren(...(job?.history||[]).map(h=>{const item=document.createElement("li");item.textContent=h.step+" · "+h.display_status;return item;}));
  el("start").hidden=!connected || !selected || !job || !!active() || closing;el("start").disabled=busy || selectedDevice()?.connection==="offline";
  el("refresh").disabled=busy || !connected;el("cancel").disabled=busy || !active() || job?.state==="CANCEL_REQUESTED";
  const photoPanel=el("photo-panel");
  if(photoPanel){
    photoPanel.hidden=!connected || !phone || !personal;
    el("photo-send").disabled=busy || photoBusy || !el("photo-file").files.length;
    renderPhotos();
  }
}
const photoOrigin=()=>base.replace(/\/v1\/direct-sessions$/,"");
function photoAuth(extra={}){return personal?{...extra}:{...extra,Authorization:"Bearer "+token};}
async function uploadPhoto(deviceId,file){
  const mime=(file.type||"").toLowerCase();
  if(!["image/jpeg","image/png","image/webp","image/gif"].includes(mime))throw Object.assign(Error(t("photoFailed")),{code:"PHOTO_TYPE"});
  const r=await fetch(photoOrigin()+"/v1/photos?deviceId="+encodeURIComponent(deviceId)+"&name="+encodeURIComponent(file.name)+"&mime="+encodeURIComponent(mime),
    {method:"POST",credentials:personal?"same-origin":"omit",cache:"no-store",referrerPolicy:"no-referrer",headers:photoAuth({"Content-Type":mime}),body:file});
  const data=await r.json().catch(()=>({}));
  if(!r.ok)throw Object.assign(Error(t("photoFailed")+(data.code?" · "+data.code:"")),{code:data.code,status:r.status});
  return data;
}
async function refreshPhotos(){
  if(!connected || !phone || !selected)return;
  const r=await fetch(photoOrigin()+"/v1/photos?deviceId="+encodeURIComponent(selected),{credentials:personal?"same-origin":"omit",cache:"no-store",headers:photoAuth()});
  if(!r.ok)return;
  const data=await r.json();
  photos=Array.isArray(data.photos)?data.photos:[];
  renderPhotos();
}
function renderPhotos(){
  const list=el("photo-list");
  if(!list)return;
  const items=photos.map(p=>{
    const li=document.createElement("li");
    const state=p.state==="saved"?t("photoSaved"):p.state==="failed"?t("photoFailed")+(p.reason?" · "+p.reason:""):p.state==="queued"?t("photoQueued"):t("photoSent");
    li.textContent=p.name+" · "+state;
    return li;
  });
  list.replaceChildren(...items);
}
async function waitForPhotos(){
  for(let i=0;i<15;i++){
    await wait(2500);
    await refreshPhotos();
    if(photos.length && photos.slice(0,9).every(p=>p.state==="saved"||p.state==="failed"))break;
  }
}
el("photo-file").onchange=()=>draw();
el("photo-send").onclick=()=>run(async()=>{
  const files=[...el("photo-file").files];
  if(!files.length){note(t("photoPick"));return;}
  if(!selected)return;
  photoBusy=true;draw();
  try{
    let ok=0;
    for(const file of files){
      note(t("photoSending")+" · "+file.name);
      try{await uploadPhoto(selected,file);ok++;}
      catch(e){note(e.message);}
    }
    el("photo-file").value="";
    note(t("photoSent")+" · "+ok+" / "+files.length);
    await refreshPhotos();
    photoBusy=false;draw();
    waitForPhotos().catch(()=>{});
  }finally{photoBusy=false;draw();}
});
let canManage=false;
async function connect(){
  await loadDevices();
  if(selected)await openSession();
}
function enter(){
  if(personal){
    if(location.hash==="#paired"){try{sessionStorage.removeItem("pw-pair");}catch{}history.replaceState(null,"",location.pathname+location.search);}
    run(connect);return;
  }
  const fragment=new URLSearchParams(location.hash.slice(1)), value=fragment.get("link")||fragment.get("delegate_token");
  if(value && busy){location.reload();return;}
  if(location.hash)history.replaceState(null,"",location.pathname);
  if(!value){
    let saved;try{saved=JSON.parse(sessionStorage.getItem(tabKey));}catch{}
    if(!saved?.token || !saved.commandId){draw();return;}
    token=saved.token;selected=saved.selected;requestId=saved.requestId;
    connected=true;phone=true;
    devices=[{deviceId:selected,displayName:saved.name||t("device"),connection:"offline"}];
    job={commandId:saved.commandId,state:"RUNNING",persistentDirect:true,reconnecting:true};
    run(async()=>{
      try{await readJob();}catch(e){if(e.code==="NOT_FOUND"){clear();throw Error(t("expired"));}throw e;}
    });return;
  }
  clear();token=value;run(connect);
}
el("auth").onsubmit=e=>{e.preventDefault();const value=el("key").value.trim();clear();token=value;el("key").value="";run(connect);};
el("device").onchange=()=>{selected=el("device").value;job=null;requestId="";run(openSession);};
el("refresh").onclick=()=>run(refresh);
el("start").onclick=()=>{if(job && terminal.has(job.state))requestId="";run(openSession);};
el("cancel").onclick=()=>run(async()=>{if(active()){await api(base+"/"+job.commandId+"/cancel",{});await readJob();}});
el("disconnect").onclick=()=>run(async()=>{
  if(active() && job.persistentDirect)await api(base+"/"+job.commandId+"/cancel",{});
  clear();
});
el("lang").onclick=()=>{lang=lang==="en"?"ko":"en";try{localStorage.setItem("pw-lang",lang);}catch{}draw();};
// Keep the remaining turn time current while a screen turn is open (the controls are only re-drawn
// when the turn itself changes, so an open text field keeps what was typed).
setInterval(()=>{if(!document.hidden && !busy && job?.state==="RUNNING" && job.directTurn)draw();},15000);
document.addEventListener("visibilitychange",()=>{if(document.hidden)watchReconnect();else if(connected)run(refresh);});
window.addEventListener("online",()=>{if(connected && !document.hidden)run(refresh);});
window.addEventListener("hashchange",enter);
enter();
