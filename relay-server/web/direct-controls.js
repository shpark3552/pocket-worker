const directTextLimit = 4000;

export function directControls(send,serverNow,readPreview) {
  const panel=document.getElementById("direct"), controls=document.getElementById("screen-controls");
  let rendered=null, pendingBody=null, locked=false, clearPreview=()=>{}, nextPreviewAt=0;
  let picturedJob=null, resumePreview=null;
  // The last phone picture of the running job. It stays on screen while the phone confirms an
  // action and is refreshed automatically, so a tap aimed at the picture never lands on a field.
  let held=null, queuedLoad=null;
  document.addEventListener("visibilitychange",()=>{if(document.hidden)clearPreview();});
  const text=(en,ko)=>document.documentElement.lang==="ko"?ko:en;
  function turnRemaining(expiresAt) {
    const left=Math.max(0,Date.parse(expiresAt)-serverNow());
    if(left<=0)return text("screen turn expired","화면 유효 시간 지남");
    const min=Math.ceil(left/60000);
    return min>=1 ? text(`${min} min left to act`,`남은 시간 ${min}분`) : text(`${Math.max(1,Math.ceil(left/1000))} sec left to act`,`남은 시간 ${Math.max(1,Math.ceil(left/1000))}초`);
  }
  // A direct session without a deadline keeps every screen turn open: it ends only when the owner stops it.
  function turnTime(expiresAt) {
    return expiresAt ? turnRemaining(expiresAt) : text("no time limit · stop manually","시간 제한 없음 · 수동 종료");
  }
  function button(label,fn,container=controls) {
    const b=document.createElement("button");b.type="button";b.textContent=label;b.onclick=fn;container.append(b);return b;
  }
  function group(name) {
    const box=document.createElement("fieldset"),label=document.createElement("legend");label.textContent=name;
    box.append(label);controls.append(box);return box;
  }
  function entry(label,parent,max) {
    const text=document.createElement("label"),input=document.createElement("textarea");
    text.textContent=label;if(max!==undefined)input.maxLength=max;input.rows=2;text.append(input);parent.append(text);return input;
  }
  function bindPhoneText(input, countId, buttons, sendText) {
    const counter=document.createElement("p");
    counter.className="text-count";
    counter.id=countId;
    counter.setAttribute("role","status");
    input.setAttribute("aria-describedby",countId);
    input.parentElement.after(counter);
    const format=new Intl.NumberFormat(document.documentElement.lang);
    function update() {
      const remaining=directTextLimit-input.value.length;
      const count=format.format(Math.abs(remaining));
      const limit=format.format(directTextLimit);
      const over=remaining<0;
      counter.textContent=over
        ? text(`${count} over the ${limit}-character limit. Split the text before sending.`,`한 번에 보낼 수 있는 ${limit}자보다 ${count}자 많아요. 글을 나눠서 보내세요.`)
        : text(`${count} of ${limit} characters remaining.`,`이번 전송에 ${limit}자 중 ${count}자 남았어요.`);
      input.setAttribute("aria-invalid",String(over));
      for(const b of buttons) {
        b.toggleAttribute("data-over-limit",over);
        b.disabled=locked || over;
      }
      return !over;
    }
    input.addEventListener("input",update);
    for(const b of buttons) b.onclick=()=>{
      if(locked || !update()) return;
      if(!input.value.trim()) { input.focus(); return; }
      sendText(input.value);
    };
    update();
  }
  return function render(job,app,busy,phone,keyTools=false,rangeTools=false) {
    locked=busy;
    panel.hidden=!app && !phone;document.getElementById("shared-app").textContent=phone?text("Spare phone","공기계"):app||"";
    const turn=job?.state==="RUNNING" && job.directTurn && (job.directTurn.expiresAt===null || Date.parse(job.directTurn.expiresAt)>serverNow())?job.directTurn:null;
    if (pendingBody && (job?.commandId!==pendingBody.job || !["RUNNING","DEVICE_LOCKED"].includes(job.state) || job.check_last_action ||
      turn && (!(turn.bodyInput || turn.pointText) || turn.currentApp!==pendingBody.app || turn.turnId!==pendingBody.turn &&
        turn.retryBodyTurnId!==pendingBody.turn && turn.replacesTurnId!==pendingBody.turn))) pendingBody=null;
    if (turn && pendingBody) pendingBody.turn=turn.turnId;
    let hint=text("Open direct control to see the phone screen.","직접 제어를 열면 공기계 화면이 표시돼요.");
    if(turn)hint="CURRENT_SCREEN · "+(turn.inApp ? turn.currentApp||app : text("Choose an app to open","열 앱을 선택하세요"))+" · "+turnTime(turn.expiresAt);
    else if(job)hint=job.display_status||text("Reading the phone screen…","공기계 화면을 읽고 있어요.");
    if(job?.state==="DEVICE_LOCKED") hint+=" "+text("Wake and unlock the spare phone, then refresh its status.", "공기계 화면을 켜고 잠금을 해제한 뒤 상태를 새로고침하세요.");
    if (turn?.inspectBodyTurnId && job.display_status) hint=job.display_status;
    else if (job?.check_last_action) hint+=" "+text("Check the phone before repeating the last action. Its outcome is unknown.","직전 입력이나 클릭의 결과를 확인할 수 없어요. 다시 보내기 전에 공기계 화면을 확인하세요.");
    const state=document.getElementById("screen-state");
    if(turn?.captureBlocked) {
      pendingBody=null;
      state.setAttribute("role","alert");
      hint=turn.captureBlocked==="SECURE_WINDOW"
        ? text("Secure window · Android blocked screen capture.","보안 창 · Android에서 화면 캡처를 차단했어요.")
        : text("Possible security popup · Picture unavailable and a security warning was detected.","보안 팝업 의심 · 화면을 가져올 수 없고 보안 경고 문구가 감지됐어요.");
      hint+=" "+text("Check the spare phone, then select Read phone screen again.","공기계에서 확인한 뒤 ‘현재 화면 다시 읽기’를 누르세요.");
    } else state.removeAttribute("role");
    if(state.textContent!==hint)state.textContent=hint;
    if(job?.commandId!==picturedJob || job?.state!=="RUNNING")picturedJob=null;
    const follows=Boolean(phone && readPreview);
    if(held && (!job || held.job!==job.commandId || job.state!=="RUNNING" || (turn && !(turn.pointer && follows)))) {
      URL.revokeObjectURL(held.url);held=null;
    }
    const waiting=!turn && Boolean(job && job.state==="RUNNING" && phone && follows && held && held.job===job.commandId);
    const key=turn?[job.commandId,turn.turnId,turn.captureBlocked,document.documentElement.lang].join(":")
      :waiting?["waiting",job.commandId,document.documentElement.lang].join(":"):null;
    if (rendered!==key) {
      // Keep the scroll range while waiting for the phone to return a new turn.
      controls.style.minHeight=(!turn && picturedJob && !waiting) ? controls.getBoundingClientRect().height+"px" : "";
      clearPreview();clearPreview=()=>{};resumePreview=null;queuedLoad=null;
      controls.replaceChildren();rendered=key;
      if(waiting) {
        const box=group(text("Phone screen","공기계 화면"));
        const picture=document.createElement("div"),surface=document.createElement("div"),img=document.createElement("img");
        picture.className="touch-picture held-picture";surface.className="touch-surface";img.className="touch-preview";
        img.alt=text("Last phone screen while this action is confirmed","이번 동작을 확인하는 동안 보여 주는 직전 공기계 화면");
        img.draggable=false;img.src=held.url;surface.style.setProperty("--ratio",held.ratio);
        surface.append(img);picture.append(surface);
        const hint=document.createElement("p");hint.setAttribute("role","status");
        hint.textContent=text("Waiting for the phone to confirm this action. The last picture stays here until the new screen is ready.","공기계가 이번 동작을 확인하는 중이에요. 새 화면이 준비될 때까지 직전 화면을 그대로 보여 줄게요.");
        box.append(picture,hint);
      } else if(turn?.captureBlocked) {
        button(text("Read phone screen again","현재 화면 다시 읽기"),()=>send(job.commandId,turn.turnId,{type:"REFRESH"}));
      } else if (turn) {
        const act=action=>send(job.commandId,turn.turnId,action);
        if(turn.inApp) {
          const bodyInput=turn.bodyInput || turn.pointText;
          let selectedPoint=null, pickBody=Boolean(turn.retryBodyTurnId), needsPoint=Boolean(turn.pointText), bodyHint=null, submitHere=null;
          if(turn.pointer && readPreview) {
            const box=group(text("Tap the phone screen","화면에서 직접 누르기"));
            const hint=document.createElement("p"), img=document.createElement("img");
            hint.setAttribute("role","status");
            img.className="touch-preview";img.alt=text("Current app on the spare phone","공기계에 열린 앱 화면");
            const picture=document.createElement("div"), mark=document.createElement("span");
            picture.className="touch-picture";mark.className="touch-mark";mark.hidden=true;mark.setAttribute("aria-hidden","true");
            const surface=document.createElement("div");
            surface.className="touch-surface";
            picture.hidden=picturedJob!==job.commandId;
            let preview=null, url=null, fetching=false, generation=0, press=null;
            const carry=held && held.job===job.commandId ? held : null;
            if(carry)picture.hidden=false;
            const instructions=()=>{hint.textContent=pickBody
              ? (preview ? text("Click the first line in the picture, then type the post body below.","그림에서 본문 첫 줄을 누른 뒤 아래에서 본문을 입력하세요.")
                : text("Use Choose post body position on this page to click the line yourself.","이 페이지에서 ‘본문 위치 선택’을 열고 그림 속 첫 줄을 직접 누르세요."))
              : text("Click the spot you want to tap, including buttons missing from the list.","누를 위치를 그림에서 선택하세요. 목록에 없는 버튼도 누를 수 있어요.");};
            const reset=()=>{
              generation++;press=null;preview=null;selectedPoint=null;mark.hidden=true;if(submitHere)submitHere.hidden=true;
              if(needsPoint && bodyHint)bodyHint.textContent=text("Choose the body line in the current picture.","현재 화면에서 본문을 넣을 줄을 선택하세요.");
              if(url && !(held && held.url===url))URL.revokeObjectURL(url);url=null;img.hidden=true;img.removeAttribute("src");
            };
            clearPreview=reset;
            const load=async(followSwitch=true)=>{
              if(fetching||document.hidden||locked||rendered!==key)return;
              picturedJob=job.commandId;picture.hidden=false;
              generation++;press=null;preview=null;selectedPoint=null;mark.hidden=true;if(submitHere)submitHere.hidden=true;
              const current=generation;fetching=true;
              hint.textContent=text("Reading the current app picture…","현재 앱 화면을 가져오고 있어요.");
              try{
                const valid=()=>rendered===key && current===generation && !document.hidden;
                const request=async()=>{
                  const wait=nextPreviewAt-performance.now();
                  if(wait>0)await new Promise(resolve=>setTimeout(resolve,wait));
                  if(!valid())return;
                  nextPreviewAt=performance.now()+1550;
                  return readPreview(job.commandId,turn.turnId);
                };
                let response=null, lastError=null;
                // A single missed capture (a window transition, a busy preview slot) is retried quietly
                // before the operator is told the picture could not be fetched.
                for(let attempt=0;attempt<3;attempt++){
                  const wait=nextPreviewAt-performance.now();
                  if(wait>0)await new Promise(resolve=>setTimeout(resolve,wait));
                  if(!valid())return;
                  nextPreviewAt=performance.now()+1550;
                  try { response=await readPreview(job.commandId,turn.turnId); lastError=null; break; }
                  catch(error){
                    lastError=error;
                    const retryable=!error?.code || ["PREVIEW_BUSY","PREVIEW_UNAVAILABLE","REFRESH_DIRECT_SCREEN"].includes(error.code);
                    if(!retryable || !valid())break;
                    if(current===generation && attempt===0 && hint.textContent)hint.textContent=text("Reading the current app picture… Retrying.","현재 앱 화면을 다시 가져오는 중이에요…");
                    await new Promise(resolve=>setTimeout(resolve,700));
                  }
                }
                if(lastError)throw lastError;
                if(!valid() || response?.turnId!==turn.turnId)return;
                const bytes=Uint8Array.from(atob(response.jpeg),c=>c.charCodeAt(0));
                const previous=url, next=URL.createObjectURL(new Blob([bytes],{type:"image/jpeg"}));
                url=next;img.src=url;
                await img.decode();
                if(!valid() || !img.naturalHeight || !img.naturalWidth)return;
                const ratio=String(img.naturalWidth/img.naturalHeight);
                surface.style.setProperty("--ratio",ratio);
                if(previous && !(held && held.url===previous))URL.revokeObjectURL(previous);
                if(held && held.url!==url)URL.revokeObjectURL(held.url);
                held={job:job.commandId,url,ratio};
                preview=response.previewId;img.hidden=false;instructions();
              }catch(error){
                // Continue a user-requested picture at most once. Never carry a tap or body position across apps.
                if(error?.code==="PREVIEW_APP_CHANGED" && followSwitch && error.nextTurn && job.commandId===picturedJob){
                  await resumePreview?.(error.nextTurn);
                  return;
                }
                if(current===generation) hint.textContent=error?.code==="DELEGATE_RATE_LIMIT" || error?.code==="DELEGATE_DAILY_REQUESTS" ? error.message :
                  error?.code==="PREVIEW_BUSY" ? text("Wait a moment, then open the picture again.","잠시 뒤 현재 공기계 화면 보기를 다시 누르세요.") :
                  text("The app picture is unavailable. Read the current screen and try again.","현재 앱 화면을 가져오지 못했어요. 화면을 다시 읽어 주세요.");
              }
              finally{fetching=false;}
            };
            resumePreview=id=>id===turn.turnId && load(false);
            // While the picture is already on screen, a new turn refreshes it by itself.
            if(carry)queuedLoad=()=>load(false);
            button(text("View current phone screen","현재 공기계 화면 보기"),()=>load(),box);
            if(bodyInput)button(text("Choose post body position","본문 위치 선택"),()=>{pickBody=true;needsPoint=true;instructions();if(!preview)load();},box);
            button(text("Tap an app control","화면 항목 누르기"),()=>{pickBody=false;needsPoint=Boolean(turn.pointText);selectedPoint=null;mark.hidden=true;if(submitHere)submitHere.hidden=true;instructions();if(!preview)load();},box);
            img.hidden=true;img.draggable=false;
            surface.append(img,mark);picture.append(surface);box.append(picture,hint);
            if(carry){img.src=carry.url;img.hidden=false;surface.style.setProperty("--ratio",carry.ratio);}
            if(bodyInput){submitHere=button(text("Type body at selected position","선택한 위치에 본문 입력"),null,box);submitHere.hidden=true;}
            // A press must start and end on the same decoded picture, outside the padding.
            img.onpointerdown=e=>{
              press=e.isPrimary && e.button===0 && preview && !locked
                ? {preview,rect:img.getBoundingClientRect()} : null;
            };
            img.onpointercancel=()=>{press=null;};
            img.onclick=e=>{
              const start=press;press=null;
              if(!preview||start?.preview!==preview||document.hidden||locked||rendered!==key)return;
              const rect=img.getBoundingClientRect();
              if(!rect.width || !rect.height || ["left","top","width","height"].some(k=>Math.abs(start.rect[k]-rect[k])>0.5) ||
                  e.clientX<rect.left || e.clientX>=rect.right || e.clientY<rect.top || e.clientY>=rect.bottom)return;
              const unit=n=>Math.min(9999,Math.max(0,Math.floor(n*10000)));
              const point={previewId:preview,x:unit((e.clientX-rect.left)/rect.width),y:unit((e.clientY-rect.top)/rect.height)};
              if(pickBody && bodyInput){
                needsPoint=true;selectedPoint=point;mark.style.left=(point.x/99.99)+"%";mark.style.top=(point.y/99.99)+"%";mark.hidden=false;submitHere.hidden=false;
                hint.textContent=text("Body position selected. Type body at selected position will send your text to this line.","본문 위치를 선택했어요. ‘선택한 위치에 본문 입력’을 누르면 표시한 줄에 글을 보냅니다.");
                if(bodyHint)bodyHint.textContent=hint.textContent;
              }else act({type:"POINTER_TAP",...point});
            };
            instructions();
          }
          if(turn.text.length) {
            const lines=document.createElement("ul");
            for(const line of turn.text){const item=document.createElement("li");item.textContent=line;lines.append(item);}
            controls.append(lines);
          }
          const taps=turn.controls.filter(c=>c.kind==="tap");
          if(taps.length) {
            const box=group(text("Tap on phone","누를 항목"));
            for(const c of taps) {
              const label=taps.filter(other=>other.label===c.label).length>1 ? c.label+" ("+c.id+")" : c.label;
              const b=button(label,()=>act({type:"CLICK",nodeId:c.id}),box);b.dataset.nodeId=c.id;
              // 취소 in an editor leaves to the feed without the save dialog and drops the edits.
              // Ask for one more press, and point to the 저장 button at the bottom right.
              const cancelLabel=/^(?:취소|작성\s*취소|글\s*쓰기\s*취소|나가기|cancel|discard(?:\s+draft)?|cancel\s+(?:writing|post|editing))$/i;
              if(turn.editText && cancelLabel.test(c.label.trim())) {
                let armed=false, timer=null;
                const original=b.textContent;
                b.onclick=()=>{
                  if(locked)return;
                  if(!armed){
                    armed=true;b.dataset.cancelWarning="1";
                    b.textContent=text("Press again to leave without saving · Save is “저장” at bottom right","한 번 더 누르면 저장 없이 나갑니다 · 저장은 하단 우측 ‘저장’");
                    timer=setTimeout(()=>{armed=false;delete b.dataset.cancelWarning;b.textContent=original;},6000);
                    return;
                  }
                  clearTimeout(timer);armed=false;delete b.dataset.cancelWarning;b.textContent=original;
                  act({type:"CLICK",nodeId:c.id});
                };
              }
            }
          }
          for(const c of turn.controls.filter(c=>c.kind==="field")){
            const box=group(text("Enter text on phone","텍스트 입력")),input=entry(c.label,box);
            const submit=button(text("Type in "+c.label,c.label+" 입력"),null,box);
            // beta.47: tag/chip inputs turn each comma, space or Enter into a chip. Typing through the
            // keyboard connection sends those separators as their own input events.
            let keys=null;
            if(/태그|tag|키워드|keyword|chip|칩/i.test(c.label)){
              const wrap=document.createElement("label"),box2=document.createElement("input");
              box2.type="checkbox";wrap.append(box2,document.createTextNode(text(" Type with keys (each , or space makes a chip)"," 키 입력으로 입력 (, 또는 공백마다 칩)")));
              box.append(wrap);keys=box2;
              const keysHint=document.createElement("p");keysHint.className="keys-hint";
              keysHint.textContent=text("Put a , or a space after the last tag too — the last word only turns into a chip when a separator follows it.","마지막 태그 뒤에도 , 또는 공백을 넣어야 마지막 단어가 칩으로 변환돼요.");
              box.append(keysHint);
            }
            bindPhoneText(input,"field-count-"+c.id,[submit],value=>act(keys?.checked?{type:"TYPE_KEYS",nodeId:c.id,text:value}:{type:"TYPE",nodeId:c.id,text:value}));
          }
          if(bodyInput) {
            const box=group(text("Enter text on phone","텍스트 입력"));
            const input=entry(text("Post body","본문"),box);
            input.rows=4;
            if(pendingBody) input.value=pendingBody.text;
            input.oninput=()=>{pendingBody=input.value?{job:job.commandId,turn:turn.turnId,app:turn.currentApp,text:input.value}:null;};
            const hint=document.createElement("p");
            hint.textContent=(turn.retryBodyTurnId || turn.inspectBodyTurnId) && job.display_status ? job.display_status : turn.pointText ? text("Choose the body line in the phone picture, then send your text.","공기계 그림에서 본문 줄을 선택한 뒤 입력하세요.") : text("Pocket Worker focuses the body and types at its cursor.","공기계가 본문에 커서를 놓고 그 위치에 입력해요.");
            bodyHint=hint;box.append(hint);
            const submit=button(text("Type in post body","본문 입력"),null,box);
            bindPhoneText(input,"body-count",submitHere ? [submit,submitHere] : [submit],value=>{
              if(needsPoint && !selectedPoint){hint.textContent=text("Choose the body line in the current picture.","현재 화면에서 본문을 넣을 줄을 선택하세요.");return;}
              pendingBody={job:job.commandId,turn:turn.turnId,app:turn.currentApp,text:value};
              act({type:turn.pointText?"TYPE_AT_POINT":"TYPE_BODY",text:value,...(selectedPoint||{})});
            });
          }
          if(turn.editText) {
            const box=group(text("Fix text at the cursor","커서 위치의 글 고치기"));
            const note=document.createElement("p");
            note.textContent=text("Type a phrase in “Text to find”, then move the cursor before or after it, or select it for a toolbar format. The key buttons press Enter, Backspace, Delete and the arrow keys at the cursor; “Fix text at the cursor” changes only the text right before the cursor. The picture is what confirms a selection before formatting. Saving: tap “저장” (Save) at the bottom right of the editor — the top-left 취소 leaves to the feed without the save dialog and drops the edits, so this page asks twice before pressing 취소. Never press 등록/발행 here.","‘찾을 문구’에 문장을 넣고 커서 옮기기·문구 선택으로 그 위치를 잡으세요. 키 버튼은 커서 자리에서 Enter·백스페이스·삭제·방향키를 누릅니다. ‘커서 앞 N글자 지우기·찾아 바꾸기’는 커서 바로 앞의 글자만 바꿉니다. 저장은 편집기 하단 오른쪽 ‘저장’을 탭하세요. 상단 ‘취소’는 대화상자 없이 피드로 나가며 편집분이 사라져요 — 이 페이지는 ‘취소’를 누르면 한 번 더 확인합니다. ‘등록·발행’은 여기서 누르지 않습니다.");
            box.append(note);
            const countLabel=document.createElement("label"),count=document.createElement("input");
            countLabel.textContent=text("Characters to delete (1–200)","지울 글자 수 (1~200)");
            count.type="number";count.min="1";count.max="200";count.value="1";count.inputMode="numeric";
            countLabel.append(count);box.append(countLabel);
            button(text("Delete before cursor","커서 앞 N글자 지우기"),()=>{
              const n=Math.floor(Number(count.value));
              if(!Number.isFinite(n)||n<1||n>200){count.focus();return;}
              act({type:"DELETE_CHARS",count:n});
            },box);
            const findLabel=document.createElement("label"),find=document.createElement("input");
            findLabel.textContent=text("Text to find (right before the cursor)","찾을 문구 (커서 바로 앞)");
            find.type="text";find.maxLength=200;
            findLabel.append(find);box.append(findLabel);
            const replaceLabel=document.createElement("label"),replace=document.createElement("input");
            replaceLabel.textContent=text("Replace with (empty deletes it)","바꿀 문구 (비우면 삭제)");
            replace.type="text";replace.maxLength=2000;
            replaceLabel.append(replace);box.append(replaceLabel);
            button(text("Find and replace","찾아 바꾸기"),()=>{
              if(!find.value){find.focus();return;}
              act({type:"REPLACE_TEXT",find:find.value,replace:replace.value});
            },box);
            if(keyTools){
              const keyRow=document.createElement("div");
              keyRow.className="key-row";
              for(const [key,en,ko] of [["ENTER","Line break (Enter)","줄바꿈 (Enter)"],["BACKSPACE","Backspace","백스페이스"],["DELETE","Delete after cursor","커서 뒤 글자 삭제"],["LEFT","Cursor ←","커서 ←"],["RIGHT","Cursor →","커서 →"],["UP","Cursor ↑","커서 ↑"],["DOWN","Cursor ↓","커서 ↓"]])button(text(en,ko),()=>act({type:"KEY",key}),keyRow);
              box.append(keyRow);
              const moveRow=document.createElement("div");
              moveRow.className="key-row";
              button(text("Move cursor before phrase","문구 앞으로 커서 옮기기"),()=>{if(!find.value){find.focus();return;}act({type:"MOVE_CURSOR",find:find.value,before:true});},moveRow);
              button(text("Move cursor after phrase","문구 뒤로 커서 옮기기"),()=>{if(!find.value){find.focus();return;}act({type:"MOVE_CURSOR",find:find.value});},moveRow);
              button(text("Select phrase","문구 선택"),()=>{if(!find.value){find.focus();return;}act({type:"SELECT_TEXT",find:find.value});},moveRow);
              box.append(moveRow);
            }
            if(rangeTools){
              const multiLabel=document.createElement("label"),multi=document.createElement("textarea");
              multiLabel.textContent=text("Lines to select — several paragraphs, up to 2,000 characters, line breaks as they are","여러 줄 문구 선택 (문단 여러 개 · 2,000자까지 · 줄바꿈 그대로)");
              multi.maxLength=2000;multi.rows=3;
              multiLabel.append(multi);box.append(multiLabel);
              button(text("Select all those lines","여러 줄 문구 선택"),()=>{if(!multi.value.trim()){multi.focus();return;}act({type:"SELECT_TEXT",find:multi.value});},box);
              const fromLabel=document.createElement("label"),from=document.createElement("input");
              fromLabel.textContent=text("Start phrase (first line of the selection)","시작 문구 (선택 시작 줄)");
              from.type="text";from.maxLength=200;
              fromLabel.append(from);box.append(fromLabel);
              const toLabel=document.createElement("label"),to=document.createElement("input");
              toLabel.textContent=text("End phrase (last line of the selection)","끝 문구 (선택 끝 줄)");
              to.type="text";to.maxLength=200;
              toLabel.append(to);box.append(toLabel);
              button(text("Select from start phrase to end phrase","시작~끝 문구 범위 선택"),()=>{
                if(!from.value.trim()){from.focus();return;}
                if(!to.value.trim()){to.focus();return;}
                act({type:"SELECT_RANGE",from:from.value,to:to.value});
              },box);
              const multiNote=document.createElement("p");
              multiNote.textContent=text("Select several lines at once, then tap the toolbar format (for example 인용구) — it applies to all of the selected lines.","여러 줄을 한 번에 선택한 뒤 도구막대의 서식(예: 인용구)을 누르면 선택한 모든 줄에 적용돼요.");
              box.append(multiNote);
            }
          }
          if(turn.enterKey)button(text("Send Enter / Go / Search","Enter · 이동 · 검색 보내기"),()=>act({type:"ENTER"}));
          const nav=group(text("Navigate","화면 이동"));
          for(const dir of ["UP","DOWN","LEFT","RIGHT"])button(text("Scroll "+dir.toLowerCase(),({UP:"위",DOWN:"아래",LEFT:"왼쪽",RIGHT:"오른쪽"})[dir]+"로 스크롤"),()=>act({type:"SCROLL",dir}),nav);
          button(text("Go back","뒤로"),()=>act({type:"BACK"}),nav);
          if(phone)button(text("Go Home","홈 화면"),()=>act({type:"HOME"}),nav);
        }else if(!phone) button(text("Open shared app","공유된 앱 열기"),()=>act({type:"OPEN"}));
        if(phone){
          const box=group(text("Open another app","다른 앱 열기"));
          for(const name of turn.apps||[])button(name,()=>act({type:"OPEN_APP",name}),box);
          const input=entry(text("Installed app name","설치된 앱 이름"),box,80);
          button(text("Open app","앱 열기"),()=>{if(input.value.trim())act({type:"OPEN_APP",name:input.value.trim()});},box);
        }
        button(text("Read phone screen again","현재 화면 다시 읽기"),()=>act({type:"REFRESH"}));
        button(job.persistentDirect && !job.unlimited ? text("Mark task complete","현재 작업 완료") : text("Finish direct control","직접 제어 완료"),()=>act({type:"DONE",result:job.persistentDirect && !job.unlimited ? text("Task complete.","현재 작업을 마쳤어요.") : text("Direct control finished.","직접 제어를 마쳤어요.")}));
      }
    }
    for(const element of controls.querySelectorAll("button, textarea"))element.disabled=busy || element.hasAttribute("data-over-limit");
    if(!busy && queuedLoad){const start=queuedLoad;queuedLoad=null;start();}
  };
}
