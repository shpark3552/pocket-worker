import test from "node:test";
import assert from "node:assert/strict";
import { randomBytes, randomUUID } from "node:crypto";
import { spawn, execFileSync } from "node:child_process";
import { on, once } from "node:events";
import { mkdtemp } from "node:fs/promises";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import WebSocket from "ws";

async function freePort() {
  const server=createServer();
  await new Promise(ready=>server.listen(0,"127.0.0.1",ready));
  const {port}=server.address();
  await new Promise(done=>server.close(done));
  return port;
}
const secret=()=>randomBytes(32).toString("base64url");
const cookies=r=>r.headers.getSetCookie().map(c=>c.split(";")[0]).join("; ");
const auth=token=>({Authorization:"Bearer "+token});
async function data(response,status=200) {
  const r=await response;
  if(!r.headers.get("Content-Type")?.includes("application/json"))assert.fail("HTTP "+r.status+" "+(await r.text()).slice(0,190));
  const body=await r.json();
  assert.equal(r.status,status,body.code);
  return body;
}

test("device-code login replaces the old identity and opens only direct phone controls", {timeout:90000},async t=>{
  const port=await freePort(), base="http://127.0.0.1:"+port, proof=secret();
  const dir=await mkdtemp(join(tmpdir(),"pocket-direct-"));
  const cli=spawn(process.execPath,[resolve("node_modules/wrangler/bin/wrangler.js"),"dev","--local","--ip","127.0.0.1",
    "--port",String(port),"--inspector-port",String(await freePort()),"--persist-to",dir,"--var","SETUP_CODE:"+proof],
    {windowsHide:true,stdio:"ignore",env:{...process.env,WRANGLER_SEND_METRICS:"false",CI:"true"}});
  t.after(async()=>{
    if(cli.exitCode!==null)return;
    const exit=once(cli,"exit");
    if(process.platform==="win32")execFileSync("taskkill",["/pid",String(cli.pid),"/t","/f"],{windowsHide:true,stdio:"ignore"});
    else cli.kill("SIGTERM");
    await exit;
  });
  const get=(path,headers={})=>fetch(base+path,{headers,redirect:"manual"});
  const post=(path,body,headers={})=>fetch(base+path,{method:"POST",redirect:"manual",headers:{Origin:base,"Content-Type":"application/json",...headers},body:JSON.stringify(body)});
  const form=(path,values,headers={})=>fetch(base+path,{method:"POST",redirect:"manual",headers:{Origin:base,...headers},body:new URLSearchParams(values)});
  for(let i=0;i<120;i++){try{if((await get("/health")).ok)break;}catch{}await sleep(200);}
  const configured=await form("/setup",{proof,password:secret()});assert.equal(configured.status,303);
  const admin={Cookie:cookies(configured)};
  const landing=await get("/");
  assert.equal(landing.headers.get("Referrer-Policy"),"same-origin");
  const home=await landing.text();
  assert.match(home,/action="\/web\/pair"/);assert.doesNotMatch(home,/id="commandform"/);
  const page=await get("/control");assert.equal(page.status,200);
  const markup=await page.text();assert.match(markup,/id="screen-controls"/);assert.doesNotMatch(markup,/<textarea|Run on Spare Phone|id="approve"/i);

  async function register(name){
    const {payload}=await data(post("/web/worker-invites",{},admin),201);
    const ticket=new URLSearchParams(new URL(payload).hash.slice(1)).get("ticket");
    return data(post("/device/register",{name,ticket,verifier:secret()}));
  }
  async function pair(peer,old,qr){
    const p=await data(post("/device/pairings",{name:"Test phone"},auth(peer.access_token)),201);
    const fields={digits:p.code,language:"ko",...(qr?{ticket:p.ticket}:{})};
    assert.equal((await form("/web/pair",fields,{...old,Origin:"https://unrelated.invalid"})).status,403);
    const login=await form("/web/pair",fields,old);assert.equal(login.status,303);
    assert.equal(login.headers.get("location"),"/oauth/pair/status");
    const flow={Cookie:cookies(login)+"; "+old.Cookie};
    const before=await get("/oauth/pair/status",flow);assert.equal(before.status,200);
    const offered=await data(get("/device/pairings/"+p.pairingId,auth(p.secret)));
    assert.ok((await before.text()).includes(offered.phrase));
    await data(post("/device/pairings/"+p.pairingId+"/confirm",{},auth(p.secret)));
    const grant=await get("/oauth/pair/status",flow);assert.equal(grant.status,302);
    const cb=new URL(grant.headers.get("location"),base);
    const loggedIn=await get(cb.pathname+cb.search,flow);assert.equal(loggedIn.status,303);
    assert.equal(loggedIn.headers.get("location"),"/control#paired");
    return {Cookie:cookies(loggedIn)};
  }
  const a=await register("First"), b=await register("Second");
  const first=await pair(a,admin,false), second=await pair(b,first,true);
  const endpoint="/v1/direct-sessions";
  const list=await data(get(endpoint,second));
  assert.equal(list.can_manage,false);assert.deepEqual(list.devices.map(d=>d.deviceId),[b.deviceId]);
  assert.deepEqual(await data(get("/status",second)),{direct_session:true});
  const refreshed=await post("/web/refresh",{},second);assert.equal(refreshed.status,204);
  const controller={Cookie:cookies(refreshed)};
  assert.deepEqual((await data(get(endpoint,controller))).devices.map(d=>d.deviceId),[b.deviceId]);
  assert.equal((await post("/jobs",{goal:"A command"},controller)).status,403);
  assert.equal((await get("/delegates",controller)).status,403);
  const open={deviceId:b.deviceId,requestId:randomUUID(),language:"ko"};
  assert.equal((await data(post(endpoint,open,first),403)).code,"DEVICE_SCOPE");
  assert.equal((await post(endpoint,open,{...controller,Origin:"https://unrelated.invalid"})).status,403);
  assert.equal((await post(endpoint,{...open,goal:"Use another executor"},controller)).status,400);
  const ws=new WebSocket(base.replace("http:","ws:")+"/v1/worker/socket",{headers:{...auth(b.access_token),
    "X-Pocket-Direct":"1","X-Pocket-Phone-Control":"1","X-Pocket-Operator":"1","X-Pocket-Direct-Steps":"50"}});
  const frames=on(ws,"message",{signal:AbortSignal.timeout(22000)});
  t.after(()=>ws.terminate());await once(ws,"open");
  async function take(type){const frame=JSON.parse((await frames.next()).value[0]);assert.equal(frame.type,type,frame.code);return frame;}
  function report(commandId,state,seq,extra={}){ws.send(JSON.stringify({type:"REPORT",commandId,state,seq,step:seq,summary:state,...extra}));}
  const prior=await data(post("/v1/commands",{...open,requestId:randomUUID(),goal:"An older task",executor:"worker"},admin),202);
  assert.equal((await take("COMMAND")).stepLimit,undefined);
  report(prior.commandId,"RUNNING",1,{step:21});
  assert.equal((await take("ERROR")).code,"INVALID_PROGRESS");
  report(prior.commandId,"PENDING_INPUT",1,{pending:{questionId:randomUUID(),prompt:"Continue?"}});await take("ACK");
  assert.ok((await data(post(endpoint,open,controller),202)).closing);
  assert.equal((await take("CANCEL")).commandId,prior.commandId);
  report(prior.commandId,"CANCELLED",2);await take("ACK");
  const job=await data(post(endpoint,open,controller),201), path=endpoint+"/"+job.commandId;
  const command=await take("COMMAND");
  assert.equal(command.stepLimit,50);
  assert.equal(job.stepLimit,50);
  assert.equal(command.directSession,true);assert.equal(command.controlScope,"phone");assert.equal(command.operator,true);assert.equal(command.supportsBodyRetry,true);assert.equal(command.supportsBodyInspection,true);
  assert.equal((await data(post(endpoint,open,controller))).commandId,job.commandId);
  assert.equal((await data(post(endpoint,{...open,requestId:randomUUID()},controller))).commandId,job.commandId);
  assert.equal((await get(path,first)).status,404);
  ws.send(JSON.stringify({type:"MODEL_CALL",commandId:job.commandId,callId:randomUUID()}));
  assert.equal((await take("ERROR")).code,"DIRECT_NO_MODEL");
  const turnId=randomUUID();
  report(job.commandId,"RUNNING",1,{directTurn:{turnId,inApp:true,currentApp:"Blog",controls:[{id:"r.1",kind:"tap",label:"등록"}],text:[]}});
  await take("ACK");
  const bodyAction={type:"TYPE_BODY",text:"글".repeat(3997)+"\n📝"};
  assert.equal((await data(post(path+"/actions",{turnId,action:bodyAction},controller),409)).code,"CONTROL_NOT_OFFERED");
  const act={turnId,action:{type:"CLICK",nodeId:"r.1"}};
  assert.equal((await post(path+"/actions",act,first)).status,404);
  assert.equal((await post(path+"/actions",{...act,turnId:randomUUID()},controller)).status,409);
  const grant=await data(post("/delegates/link",{deviceIds:[b.deviceId],controlScope:"phone",operator:true},admin),201);
  const external=auth(grant.token);
  assert.equal((await get("/delegates",{...admin,...external})).status,403);
  await data(post(path+"/actions",act,controller),202);assert.deepEqual((await take("DIRECT_ACTION")).action,act.action);
  assert.equal((await data(post(endpoint,{...open,requestId:randomUUID()},external),409)).code,"DEVICE_BUSY");
  const bodyTurn=randomUUID(), cursorRequest={turnId:bodyTurn,action:bodyAction};
  report(job.commandId,"RUNNING",2,{directTurn:{turnId:bodyTurn,inApp:true,currentApp:"Blog",controls:[{id:"r.1",kind:"field",label:"제목"}],text:["작성취소"],bodyInput:true}});
  await take("ACK");
  const screen=(await data(get(path,controller))).directTurn;
  assert.equal(screen.bodyInput,true);
  assert.deepEqual(screen.controls.map(c=>c.label),["제목"]);
  assert.equal((await post(path+"/actions",{...cursorRequest,turnId:randomUUID()},controller)).status,409);
  assert.equal((await post(path+"/actions",{...cursorRequest,action:{...bodyAction,nodeId:"r.1"}},controller)).status,400);
  const oversized={...cursorRequest,action:{...bodyAction,text:bodyAction.text+"끝"}};
  assert.equal((await data(post(path+"/actions",oversized,controller),400)).code,"INVALID_TEXT");
  await data(post(path+"/actions",cursorRequest,controller),202);
  assert.deepEqual((await take("DIRECT_ACTION")).action,bodyAction);
  await data(post(path+"/actions",cursorRequest,controller),202);
  const retry={turnId:randomUUID(),inApp:true,currentApp:"Blog",controls:[],text:[],bodyInput:true,pointer:true};
  report(job.commandId,"RUNNING",3,{directTurn:{...retry,retryBodyTurnId:randomUUID()}});
  assert.equal((await take("ERROR")).code,"INVALID_BODY_RETRY");
  report(job.commandId,"RUNNING",3,{directTurn:{...retry,retryBodyTurnId:bodyTurn}});await take("ACK");
  assert.equal((await data(get(path,controller))).directTurn.retryBodyTurnId,bodyTurn);
  const sample="/9j/4AAQ".repeat(20000);
  const point={x:4600,y:5700,previewId:randomUUID()};
  assert.equal((await post(path+"/preview",{turnId:retry.turnId},first)).status,404);
  assert.equal((await post(path+"/preview",{turnId:retry.turnId},external)).status,404);
  assert.equal((await post(path+"/preview",{turnId},controller)).status,409);
  assert.equal((await post(path+"/actions",{turnId:retry.turnId,action:{...bodyAction,...point}},controller)).status,409);
  const pending=post(path+"/preview",{turnId:retry.turnId},controller);
  const ask=await take("PREVIEW_REQUEST");
  assert.equal(ask.turnId,retry.turnId);
  assert.equal((await post(path+"/preview",{turnId:retry.turnId},controller)).status,409);
  const androidFrame=JSON.stringify({commandId:job.commandId,turnId:ask.turnId,requestId:ask.requestId,jpeg:sample,type:"POINTER_FRAME"}).replaceAll("/","\\/");
  assert.ok(androidFrame.length > 161000);
  ws.send(androidFrame);
  const response=await pending;
  assert.equal(response.headers.get("cache-control"),"no-store");
  const preview=await response.json();
  assert.equal(preview.jpeg,sample);assert.equal(preview.previewId,ask.requestId);
  assert.ok(!JSON.stringify(await data(get(path,controller))).includes(sample));
  const action={...bodyAction,...point,previewId:ask.requestId};
  assert.equal((await post(path+"/actions",{turnId:retry.turnId,action:{...action,x:10000}},controller)).status,400);
  const retryAction={turnId:retry.turnId,action};
  await data(post(path+"/actions",retryAction,controller),202);assert.deepEqual((await take("DIRECT_ACTION")).action,action);
  await data(post(path+"/actions",retryAction,controller),202);
  const inspect={turnId:randomUUID(),inApp:true,currentApp:"Blog",controls:[],text:[],bodyInput:true,pointer:true};
  report(job.commandId,"RUNNING",4,{directTurn:{...inspect,inspectBodyTurnId:randomUUID()}});
  assert.equal((await take("ERROR")).code,"INVALID_BODY_INSPECTION");
  report(job.commandId,"RUNNING",4,{directTurn:{...inspect,inspectBodyTurnId:retry.turnId}});await take("ACK");
  const reviewed=await data(get(path,controller));
  assert.equal(reviewed.state,"RUNNING");assert.equal(reviewed.check_last_action,true);
  assert.equal(reviewed.directTurn.inspectBodyTurnId,retry.turnId);assert.equal(reviewed.directTurn.retryBodyTurnId,undefined);
  await data(post(path+"/actions",retryAction,controller),202);
  await sleep(1550);
  const verifyPicture=post(path+"/preview",{turnId:inspect.turnId},controller);
  const verifyAsk=await take("PREVIEW_REQUEST");
  ws.send(JSON.stringify({type:"POINTER_FRAME",commandId:job.commandId,turnId:inspect.turnId,requestId:verifyAsk.requestId,jpeg:"/9j/4AAQ"}));
  assert.equal((await data(verifyPicture)).previewId,verifyAsk.requestId);
  for(let seq=5;seq<=100;seq++) {
    report(job.commandId,"RUNNING",seq,{step:Math.max(4,Math.ceil(seq/2))});
    await take("ACK");
  }
  report(job.commandId,"RUNNING",101,{step:51});
  assert.equal((await take("ERROR")).code,"INVALID_PROGRESS");
  report(job.commandId,"DONE",101,{step:50,result:"Registered"});await take("ACK");
  assert.equal((await data(get(path,controller))).result,"Registered");

  const limited=await data(post("/delegates",{duration:"1h",deviceIds:[b.deviceId]},admin),201);
  assert.equal((await get(endpoint,auth(limited.token))).status,403);
  const idle=await data(post(endpoint,{...open,requestId:randomUUID()},controller),201);await take("COMMAND");
  const claim={...open,requestId:randomUUID()};
  assert.ok((await data(post(endpoint,claim,external),202)).closing);
  assert.equal((await take("CANCEL")).commandId,idle.commandId);
  assert.ok((await data(post(endpoint,claim,external),202)).closing);
  report(idle.commandId,"CANCELLED",1);await take("ACK");
  const own=await data(post(endpoint,claim,external),201);
  const direct=await take("COMMAND");assert.equal(direct.directSession,true);
  assert.equal((await get(endpoint+"/"+own.commandId,controller)).status,404);
  report(own.commandId,"PENDING_APPROVAL",1,{pending:{approvalId:randomUUID(),observationId:randomUUID(),actionDigest:"a".repeat(64),summary:"Protected",button_label:"송금"}});
  assert.equal((await take("ACK")).state,"CANCELLED");await take("CANCEL");
  const stopped=await data(get(endpoint+"/"+own.commandId,external));
  assert.equal(stopped.state,"CANCELLED");assert.equal(stopped.pendingApproval,undefined);
  await frames.return();
  await t.test("reconnect keeps the same direct session, drops stale positions, and never resends an interrupted edit",async t=>{
    async function connect(){
      const sock=new WebSocket(base.replace("http:","ws:")+"/v1/worker/socket",{headers:{...auth(b.access_token),
        "X-Pocket-Direct":"1","X-Pocket-Phone-Control":"1","X-Pocket-Operator":"1","X-Pocket-Resume":"1"}});
      const stream=on(sock,"message",{signal:AbortSignal.timeout(22000)});
      const actions=[];sock.on("message",m=>{const f=JSON.parse(m);if(f.type==="DIRECT_ACTION")actions.push(f);});
      t.after(()=>{stream.return();sock.terminate();});
      await once(sock,"open");
      return {sock,actions,async take(kind){const frame=JSON.parse((await stream.next()).value[0]);assert.equal(frame.type,kind,frame.code);return frame;}};
    }
    let peer=await connect();
    const task=await data(post(endpoint,{...open,requestId:randomUUID()},controller),201);
    const cmd=await peer.take("COMMAND");
    const route=endpoint+"/"+task.commandId;
    const read=()=>data(get(route,controller));
    async function screen(seq,step,extra={}){
      const turn={turnId:randomUUID(),inApp:true,currentApp:"Blog",controls:[],text:[],bodyInput:true,pointer:true,...extra};
      peer.sock.send(JSON.stringify({type:"REPORT",commandId:task.commandId,state:"RUNNING",summary:"Screen",seq,step,directTurn:turn}));
      await peer.take("ACK");return turn;
    }
    async function disconnected(clean){
      const closed=once(peer.sock,"close");if(clean)peer.sock.close(1000,"renew session");else peer.sock.terminate();await closed;
      for(let i=0;i<40;i++){
        const view=await read();
        if(view.reconnecting){assert.equal(view.state,"RUNNING");assert.equal(view.device_connection,"offline");assert.equal(view.directTurn,undefined);return view;}
        await sleep(50);
      }
      assert.fail("Session did not enter reconnect wait");
    }
    const first=await screen(1,1);
    const body={type:"TYPE_BODY",text:"one paragraph"};
    await data(post(route+"/actions",{turnId:first.turnId,action:body},controller),202);await peer.take("DIRECT_ACTION");
    const refused=await screen(2,2,{retryBodyTurnId:first.turnId});
    const waiting=post(route+"/preview",{turnId:refused.turnId},controller);
    const ask=await peer.take("PREVIEW_REQUEST");
    peer.sock.send(JSON.stringify({type:"POINTER_FRAME",commandId:task.commandId,turnId:refused.turnId,requestId:ask.requestId,jpeg:"/9j/4AAQ"}));
    await data(waiting);
    assert.equal((await disconnected(true)).check_last_action,undefined);
    peer=await connect();
    const resumed=await peer.take("RESUME_DIRECT");
    assert.equal(resumed.commandId,task.commandId);assert.equal(resumed.deadline,cmd.deadline);assert.equal(resumed.reuseStep,true);
    assert.equal(resumed.retryBodyTurnId,first.turnId);assert.equal(resumed.seq,2);assert.equal(resumed.step,2);
    assert.equal(resumed.controlScope,"phone");assert.equal(resumed.operator,true);
    const newTurn=await screen(3,2,{retryBodyTurnId:first.turnId});
    const resumedView=await read();
    assert.equal(resumedView.reconnecting,undefined);assert.equal(resumedView.directTurn.replacesTurnId,refused.turnId);
    assert.equal((await get(route,external)).status,404);
    const point={...body,previewId:ask.requestId,x:2000,y:5000};
    assert.equal((await post(route+"/actions",{turnId:refused.turnId,action:point},controller)).status,409);
    assert.equal((await post(route+"/actions",{turnId:newTurn.turnId,action:point},controller)).status,409);
    const writing={turnId:newTurn.turnId,action:body};
    await data(post(route+"/actions",writing,controller),202);await peer.take("DIRECT_ACTION");
    assert.equal((await disconnected(false)).check_last_action,true);
    peer=await connect();
    const doubtful=await peer.take("RESUME_DIRECT");
    assert.equal(doubtful.commandId,task.commandId);assert.equal(doubtful.checkLastAction,true);assert.equal(doubtful.reuseStep,false);
    assert.equal(doubtful.retryBodyTurnId,undefined);
    const fresh=await screen(4,3);
    await data(post(route+"/actions",writing,controller),202);
    assert.equal((await read()).directTurn.turnId,fresh.turnId);
    assert.equal((await read()).check_last_action,true);
    assert.deepEqual(peer.actions,[]);
    await disconnected(true);
    await data(post(route+"/cancel",{},controller),202);
    assert.equal((await read()).state,"OUTCOME_UNKNOWN");
    const last=await connect();
    const scoped=await data(post("/delegates",{duration:"1h",deviceIds:[b.deviceId],controlScope:"phone",operator:true},admin),201);
    const actor=auth(scoped.token);
    const another=await data(post(endpoint,{...open,requestId:randomUUID()},actor),201);
    assert.notEqual(another.commandId,task.commandId);assert.equal((await last.take("COMMAND")).commandId,another.commandId);
    last.sock.send(JSON.stringify({type:"REPORT",commandId:another.commandId,state:"RUNNING",seq:1,step:1,summary:"Screen",
      directTurn:{turnId:randomUUID(),inApp:true,currentApp:"Blog",text:[],controls:[]}}));await last.take("ACK");
    const joined=await connect();
    const switched=await joined.take("RESUME_DIRECT");assert.equal(switched.commandId,another.commandId);assert.equal(switched.operator,true);
    const scopedPath=endpoint+"/"+another.commandId;
    assert.equal((await get(scopedPath,controller)).status,404);assert.equal((await get(scopedPath,actor)).status,200);
    const revoked=await fetch(base+"/delegates/"+scoped.id,{method:"DELETE",headers:{Origin:base,...admin}});assert.equal(revoked.status,200);
    assert.equal((await joined.take("CANCEL")).commandId,another.commandId);assert.equal((await get(scopedPath,actor)).status,401);
  });
});

test("cursor input requires a current in-app phone operator turn", async ()=>{
  const {readTurn}=await import("../src/direct-control.js");
  const now=Date.now(), view={turnId:randomUUID(),inApp:true,currentApp:"Notes",controls:[],text:[],bodyInput:true};
  assert.equal(readTurn(view,now,now+60000,true,true).bodyInput,true);
  assert.throws(()=>readTurn(view,now,now+60000,true,false));
  assert.throws(()=>readTurn({...view,inApp:false,currentApp:undefined},now,now+60000,true,true));
  assert.throws(()=>readTurn(view,now,now+60000,false,false));
  const edited={...view,editText:true};
  assert.equal(readTurn(edited,now,now+60000,true,true).editText,true);
  assert.throws(()=>readTurn(edited,now,now+60000,true,false));
  assert.throws(()=>readTurn(edited,now,now+60000,false,false));
  assert.throws(()=>readTurn({...view,editText:false},now,now+60000,true,true));
});

test("photo names and signatures stay inside the gallery folder", async ()=>{
  const {photoName,photoSignature}=await import("../src/common.js");
  assert.equal(photoName("IMG_1620.jpg","image/jpeg"),"IMG_1620.jpg");
  assert.equal(photoName("IMG_1620","image/jpeg"),"IMG_1620.jpg");
  assert.equal(photoName("../../etc/passwd.png","image/png"),"....etcpasswd.png");
  assert.equal(photoName("","image/webp"),"photo.webp");
  assert.ok(!photoName("a/b\\c.jpg","image/jpeg").includes("/"));
  assert.equal(photoSignature("image/jpeg",new Uint8Array([0xff,0xd8,0xff,0xe0])),true);
  assert.equal(photoSignature("image/jpeg",new Uint8Array([0x89,0x50,0x4e,0x47,0,0,0,0,0])),false);
  assert.equal(photoSignature("image/png",new Uint8Array([0x89,0x50,0x4e,0x47,0,0,0,0,0])),true);
  assert.equal(photoSignature("image/webp",new Uint8Array([0x52,0x49,0x46,0x46,0,0,0,0,0x57,0x45,0x42,0x50,0])),true);
  assert.equal(photoSignature("image/svg+xml",new Uint8Array(20)),false);
});

test("cursor text edit actions are bounded", async ()=>{
  const {readAction}=await import("../src/direct-control.js");
  assert.deepEqual(readAction({type:"DELETE_CHARS",count:3}),{type:"DELETE_CHARS",count:3});
  assert.deepEqual(readAction({type:"REPLACE_TEXT",find:"old",replace:"new"}),{type:"REPLACE_TEXT",find:"old",replace:"new"});
  assert.deepEqual(readAction({type:"REPLACE_TEXT",find:"old",replace:""}),{type:"REPLACE_TEXT",find:"old",replace:""});
  assert.throws(()=>readAction({type:"DELETE_CHARS",count:0}));
  assert.throws(()=>readAction({type:"DELETE_CHARS",count:201}));
  assert.throws(()=>readAction({type:"DELETE_CHARS",count:1.5}));
  assert.throws(()=>readAction({type:"DELETE_CHARS",count:1,nodeId:"r.1"}));
  assert.throws(()=>readAction({type:"REPLACE_TEXT",find:"",replace:"x"}));
  assert.throws(()=>readAction({type:"REPLACE_TEXT",find:"x",replace:"y".repeat(2001)}));
  assert.throws(()=>readAction({type:"REPLACE_TEXT",find:"x",replace:5}));
  assert.deepEqual(readAction({type:"KEY",key:"ENTER"}),{type:"KEY",key:"ENTER"});
  assert.deepEqual(readAction({type:"KEY",key:"BACKSPACE"}),{type:"KEY",key:"BACKSPACE"});
  assert.deepEqual(readAction({type:"MOVE_CURSOR",find:"공기밥 1,000원"}),{type:"MOVE_CURSOR",find:"공기밥 1,000원"});
  assert.deepEqual(readAction({type:"MOVE_CURSOR",find:"주류",before:true}),{type:"MOVE_CURSOR",find:"주류",before:true});
  assert.deepEqual(readAction({type:"SELECT_TEXT",find:"한눈 요약"}),{type:"SELECT_TEXT",find:"한눈 요약"});
  for(const key of ["ENTER","BACKSPACE","DELETE","LEFT","RIGHT","UP","DOWN"]) assert.equal(readAction({type:"KEY",key}).key,key);
  assert.throws(()=>readAction({type:"KEY",key:"F1"}));
  assert.throws(()=>readAction({type:"KEY",key:""}));
  assert.throws(()=>readAction({type:"KEY",key:"ENTER",nodeId:"r.1"}));
  assert.throws(()=>readAction({type:"MOVE_CURSOR",find:""}));
  assert.throws(()=>readAction({type:"MOVE_CURSOR",find:"x",before:false}));
  assert.throws(()=>readAction({type:"SELECT_TEXT",find:"x",before:true}));
  assert.throws(()=>readAction({type:"SELECT_TEXT",find:"x".repeat(2001)}));
  assert.equal(readAction({type:"TYPE_BODY",text:"가".repeat(4000)}).text.length,4000);
  assert.throws(()=>readAction({type:"TYPE_BODY",text:"가".repeat(4001)}));
  // beta.47: keyboard-typed field text (chip/tag separators) carries a nodeId and text like TYPE.
  assert.deepEqual(readAction({type:"TYPE_KEYS",nodeId:"r.2",text:"공정위문구,체험단 리뷰"}),{type:"TYPE_KEYS",nodeId:"r.2",text:"공정위문구,체험단 리뷰"});
  assert.throws(()=>readAction({type:"TYPE_KEYS",nodeId:"r.2"}));
  assert.throws(()=>readAction({type:"TYPE_KEYS",nodeId:"bad id",text:"x"}));
  assert.throws(()=>readAction({type:"TYPE_KEYS",nodeId:"r.2",text:"가".repeat(4001)}));
});

test("phone previews accept 1280px pictures and reject oversized frames", async ()=>{
  const {receivePreview,PREVIEW_BASE64_LIMIT}=await import("../src/pointer-preview.js");
  assert.equal(PREVIEW_BASE64_LIMIT,260000);
  const now=Date.now(), turnId=randomUUID(), ws={};
  const job={state:"RUNNING",directTurn:{turnId,expiresAt:new Date(now+60000).toISOString()}};
  function ask(jpeg){
    let done=null;
    const relay={previews:new Map(),one:()=>job,expire:()=>job,write(){}};
    relay.previews.set("dev",{requestId:"req-1",turnId,jobId:"job-1",ws,finish:value=>{done=value;}});
    receivePreview(relay,ws,"dev",{requestId:"req-1",commandId:"job-1",turnId,jpeg},now);
    return done;
  }
  const fits=PREVIEW_BASE64_LIMIT-PREVIEW_BASE64_LIMIT%4;
  const good="/9j/"+"A".repeat(fits-4);
  const ok=await ask(good).json();
  assert.equal(ok.previewId,"req-1");assert.equal(ok.jpeg,good);
  const big=await ask("/9j/"+"A".repeat(PREVIEW_BASE64_LIMIT)).json();
  assert.equal(big.code,"PREVIEW_UNAVAILABLE");
});

test("controls from another window of the app are accepted as node paths", async ()=>{
  const {readTurn,readAction}=await import("../src/direct-control.js");
  const now=Date.now(), turnId=randomUUID();
  const view={turnId,inApp:true,currentApp:"Blog",text:[],controls:[
    {id:"r.1",label:"대표",kind:"tap"},{id:"r~1.2",label:"텍스트 설정",kind:"tap"},{id:"r~2.0.4",label:"제목",kind:"field"}
  ]};
  const turn=readTurn(view,now,now+60000,true,true);
  assert.deepEqual(turn.controls.map(c=>c.id),["r.1","r~1.2","r~2.0.4"]);
  assert.deepEqual(readAction({type:"CLICK",nodeId:"r~1.2"}),{type:"CLICK",nodeId:"r~1.2"});
  assert.throws(()=>readTurn({...view,controls:[{id:"r~.1",label:"x",kind:"tap"}]},now,now+60000,true,true));
  assert.throws(()=>readTurn({...view,controls:[{id:"r.1.2.3~",label:"x",kind:"tap"}]},now,now+60000,true,true));
  assert.throws(()=>readAction({type:"CLICK",nodeId:"w.1"}));
});

test("a direct turn accepts up to 96 controls and rejects 97", async ()=>{
  const {readTurn,MAX_DIRECT_CONTROLS}=await import("../src/direct-control.js");
  const now=Date.now(), turnId=randomUUID();
  assert.equal(MAX_DIRECT_CONTROLS,96);
  const controls=Array.from({length:MAX_DIRECT_CONTROLS},(_,i)=>({id:`r.${i}`,label:`항목 ${i}`,kind:"tap"}));
  const view={turnId,inApp:true,currentApp:"Chrome",text:[],controls};
  assert.equal(readTurn(view,now,now+60000,true,true).controls.length,96);
  assert.throws(()=>readTurn({...view,controls:[...controls,{id:"r.999",label:"넘침",kind:"tap"}]},now,now+60000,true,true));
});

test("a stop request ends a direct session after the grace period", async ()=>{
  const {cancelDue,CANCEL_GRACE_MS}=await import("../src/direct-control.js");
  const now=Date.now();
  assert.equal(cancelDue({state:"RUNNING",updated:now,deadline:now+3600000}),null);
  assert.equal(cancelDue({state:"CANCEL_REQUESTED",updated:now,cancelRequestedAt:now,deadline:now+3600000}),now+CANCEL_GRACE_MS);
  assert.equal(cancelDue({state:"CANCEL_REQUESTED",updated:now,deadline:now+1000}),now+1000);
  assert.equal(cancelDue({state:"CANCEL_REQUESTED",updated:now,deadline:null}),now+CANCEL_GRACE_MS);
  assert.equal(cancelDue({state:"CANCEL_REQUESTED",updated:now-500}),now-500+CANCEL_GRACE_MS);
  assert.equal(cancelDue(null),null);
});

test("a direct session turn stays valid for ten minutes and is capped by the session deadline", async ()=>{
  const {readTurn,DIRECT_TURN_TTL,TURN_TTL}=await import("../src/direct-control.js");
  const now=Date.now(), turnId=randomUUID();
  const view={turnId,inApp:true,currentApp:"Blog",text:[],controls:[]};
  assert.equal(TURN_TTL,180000);
  assert.equal(DIRECT_TURN_TTL,600000);
  assert.equal(readTurn(view,now,now+3600000,true,true).expiresAt,new Date(now+180000).toISOString());
  assert.equal(readTurn(view,now,now+3600000,true,true,false,DIRECT_TURN_TTL).expiresAt,new Date(now+600000).toISOString());
  assert.equal(readTurn(view,now,now+60000,true,true,false,DIRECT_TURN_TTL).expiresAt,new Date(now+60000).toISOString());
  assert.equal(readTurn(view,now,null,true,true,false,DIRECT_TURN_TTL).expiresAt,null);
});

test("a direct session without a deadline keeps every turn open until the owner stops it", async ()=>{
  const {readTurn,turnAvailable}=await import("../src/direct-control.js");
  const now=Date.now(), turnId=randomUUID();
  const view={turnId,inApp:true,currentApp:"Blog",text:["본문"],controls:[{id:"r.1",label:"저장",kind:"tap"}]};
  const turn=readTurn(view,now,null,true,true,false,600000);
  assert.equal(turn.expiresAt,null);
  assert.equal(turnAvailable(turn, now+12*60*60*1000), true);
  assert.equal(turnAvailable({turnId,expiresAt:new Date(now-1).toISOString()}, now), false);
});

test("a selection can span several paragraphs and a range uses start and end phrases", async ()=>{
  const {readAction,SELECT_TEXT_LIMIT}=await import("../src/direct-control.js");
  assert.equal(SELECT_TEXT_LIMIT,2000);
  const lines="한눈 요약\n• 첫째 줄\n• 둘째 줄";
  assert.deepEqual(readAction({type:"SELECT_TEXT",find:lines}),{type:"SELECT_TEXT",find:lines});
  assert.equal(readAction({type:"SELECT_TEXT",find:"가".repeat(2000)}).find.length,2000);
  assert.throws(()=>readAction({type:"SELECT_TEXT",find:"가".repeat(2001)}));
  assert.throws(()=>readAction({type:"SELECT_TEXT",find:"   "}));
  assert.deepEqual(readAction({type:"SELECT_RANGE",from:"한눈 요약",to:"• 마지막 줄"}),{type:"SELECT_RANGE",from:"한눈 요약",to:"• 마지막 줄"});
  assert.throws(()=>readAction({type:"SELECT_RANGE",from:"",to:"끝"}));
  assert.throws(()=>readAction({type:"SELECT_RANGE",from:"시작",to:""}));
  assert.throws(()=>readAction({type:"SELECT_RANGE",from:"시작"}));
  assert.throws(()=>readAction({type:"SELECT_RANGE",from:"시작",to:"끝",nodeId:"r.1"}));
  assert.throws(()=>readAction({type:"SELECT_RANGE",from:"x".repeat(201),to:"끝"}));
});

test("the device diagnostic log keeps only bounded scalar entries from known keys", async ()=>{
  const {readDiag,parseDiag,DIAG_LIMIT,DIAG_CHARS}=await import("../src/diag.js");
  assert.equal(DIAG_LIMIT,50);
  const raw=[
    {event:"observe",at:1700000000000,ms:120,ok:true,nodes:320,truncated:false,pkg:"com.nhn.android.blog",note:{nested:1}},
    {event:"select_range",reason:"from_not_found",windowLen:3999,caret:1234,startAbs:-1,deep:"x".repeat(300)},
    {event:" ",ms:1},{ms:5},{event:""},null,"text",{event:"pointer_blocked",label:"N Pay 결제",extra:["a"]}
  ];
  const diag=readDiag(raw);
  assert.equal(diag.length,3);
  assert.deepEqual(Object.keys(diag[0]).sort(),["at","event","ms","nodes","ok","pkg","truncated"]);
  assert.equal(diag[1].deep.length,96);
  assert.equal(diag[2].label,"N Pay 결제");
  assert.equal(diag[2].extra,undefined);
  assert.deepEqual(readDiag("not an array"),[]);
  assert.deepEqual(readDiag(null),[]);
  assert.deepEqual(parseDiag("{}"),[]);
  assert.deepEqual(parseDiag("broken"),[]);
  assert.deepEqual(parseDiag(JSON.stringify(diag)),diag);
  // only the newest fifty survive, and the stored text stays inside the size budget
  const many=Array.from({length:70},(_,i)=>({event:"step",ms:i,detail:"가".repeat(80)}));
  const newest=readDiag(many);
  assert.equal(newest.length,50);
  assert.equal(newest[0].ms,20);
  assert.equal(newest[49].ms,69);
  assert.ok(JSON.stringify(newest).length<=DIAG_CHARS);
});
