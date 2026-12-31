'use strict';

const $ = id => document.getElementById(id);
const paths = {
  calendar:'M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2M3 10h18M8 3v4m8-4v4M8 14h2m4 0h2',
  spark:'M10 3Q10 11 2 12Q10 13 10 21Q11 13 19 12Q11 11 10 3ZM18 2v6m-3-3h6M19 17v4m-2-2h4',
  list:'M8 5H5v16h14V5h-3M9 3h6v4H9ZM9 12h6m-6 4h4',
  user:'M16 8a4 4 0 1 1-8 0a4 4 0 0 1 8 0ZM4 21a8 6 0 0 1 16 0',
  down:'M5 9l7 7 7-7', left:'M15 5l-7 7 7 7', right:'M9 5l7 7-7 7',
  up:'M12 20V4M5 11l7-7 7 7', close:'M6 6l12 12M6 18L18 6',
  search:'M17 10a7 7 0 1 1-14 0a7 7 0 0 1 14 0ZM15 15l6 6',
  grid:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  refresh:'M20 10a8 8 0 1 0-1 7M20 4v6h-6'
};
document.querySelectorAll('[data-icon]').forEach(el => {
  el.outerHTML = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="1.8" aria-hidden="true"><path d="${paths[el.dataset.icon]}"/></svg>`;
});

// All API and visitor text goes through text nodes.
function node(tag, cls, ...children) {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  el.append(...children);
  return el;
}
const div = (cls,...parts) => node('div',cls,...parts);
const button = (label,handler,cls='') => {
  const b = node('button',cls,label);
  b.type = 'button';
  b.onclick = handler;
  return b;
};
const active = (b, isActive) => {
  b.classList.toggle('active',isActive);
  b.setAttribute('aria-pressed',String(isActive));
  return b;
};
const content = $('content'), panel = $('panel');
let busy = false, toastTimer;
function show(title,...children) {
  $('panelTitle').textContent = title;
  content.replaceChildren(...children);
  if (!panel.open) panel.showModal();
}
function notify(message) {
  if (panel.open) {
    content.querySelector('.error')?.remove();
    content.append(div('error',message));
    return;
  }
  clearTimeout(toastTimer);
  $('toast').textContent = message;
  $('toast').hidden = false;
  toastTimer = setTimeout(()=> $('toast').hidden=true,3500);
}
async function run(action) {
  if (busy) return;
  busy = true;
  panel.setAttribute('aria-busy','true');
  try { await action(); }
  catch (e) { notify(e.message); }
  finally { busy=false; panel.removeAttribute('aria-busy'); }
}
$('close').onclick = ()=> {
  if (busy) return;
  if (dialogChat.busy) resetChat();
  panel.close();
};
panel.oncancel = e => {
  if (busy) e.preventDefault();
  else if (dialogChat.busy) resetChat();
};
$('account').onclick = ()=>show('演示用户',div('summary','测试用户 '+uid,'当前为本地演示环境。仅使用模拟数据，请勿输入真实个人信息。'),
  button('查看我的预约',goOrders,'solid'));

const uid = sessionStorage.clinicUid ||= String(1000000 + crypto.getRandomValues(new Uint32Array(1))[0] % 1900000000);
let login;
async function identity() {
  const response = await fetch('/api/auth/dev-token?userId='+uid,{method:'POST',signal:AbortSignal.timeout(8000)});
  const {token} = await response.json();
  if (!token) throw Error('无法获取演示身份，请检查 demo 配置。');
  return token;
}
async function api(path, body, key, signal) {
  const headers = {'Content-Type':'application/json'};
  if (key) headers['Idempotency-Key']=key;
  if (!path.startsWith('/clinic/doctors')) {
    login ??= identity().catch(e=>{ login=null; throw e; });
    headers.Authorization='Bearer '+await login;
  }
  let result;
  try {
    const deadline=AbortSignal.timeout(path==='/agent/chat'?35000:10000);
    const response = await fetch('/api'+path,{
      method:body ? 'POST':'GET',headers,body:JSON.stringify(body),
      cache:'no-store',signal:signal ? AbortSignal.any([signal,deadline]) : deadline
    });
    result = response.status===429 ? {code:429,msg:'请求过于频繁，请稍后再试。'} : await response.json();
  } catch {
    throw Error('暂时无法获取结果，请检查网络或刷新预约记录。');
  }
  if (result.code===401) login=null;
  if (result.code!==0) throw Object.assign(Error(result.msg||'服务暂不可用，请稍后重试。'),{code:result.code});
  return result.data;
}

// Schedule dates are clinic calendar dates, independent of browser timezone.
const currentDate = () => new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Shanghai'}).format(new Date());
function day(n) {
  const d = new Date(currentDate()+'T00:00:00Z');
  d.setUTCDate(d.getUTCDate()+n);
  return d.toISOString().slice(0,10);
}
const clock = slot=>slot.slice(11,16);
const stamp = slot=>slot.slice(0,10)+' '+clock(slot);
const fee = slot=>'¥'+Number(slot.price).toFixed(2);
const titles = ['','住院医师','主治医师','副主任医师','主任医师'];
let offset=0, selected=1, department='', doctors=[], requestId=0;
function dates() {
  $('days').replaceChildren();
  for(let n=offset;n<offset+7;n++){
    const date=day(n);
    const week=['今天','明天','后天'][n] || '周'+'日一二三四五六'[new Date(date).getUTCDay()];
    const b=button(week,()=>{selected=n; loadDoctors();});
    b.append(node('b','',date.slice(5).replace('-','/')));
    b.title=date;
    $('days').append(active(b,selected===n));
  }
  $('prev').disabled=offset===0;
  $('next').disabled=offset>=24;
}
function shift(step) {
  offset+=step;
  selected=Math.min(offset+6,Math.max(offset,selected));
  loadDoctors();
}
$('prev').onclick=()=>shift(-1);
$('next').onclick=()=>shift(1);
$('search').oninput=renderDoctors;
$('available').onchange=renderDoctors;
async function query(date,signal) {
  const rows=await api('/clinic/doctors?date='+date,undefined,undefined,signal);
  const grouped=new Map();
  for(const row of rows){
    if(!grouped.has(row.doctorId)) grouped.set(row.doctorId,{...row,slots:[]});
    if(row.scheduleId && row.remain>0) grouped.get(row.doctorId).slots.push(row);
  }
  return [...grouped.values()];
}
async function loadDoctors() {
  const seq=++requestId;
  dates();
  $('cards').replaceChildren(div('empty','正在查询排班…'));
  try {
    const data=await query(day(selected));
    if(seq!==requestId) return;
    doctors=data;
    renderDoctors();
  } catch(e) {
    if(seq===requestId) $('cards').replaceChildren(div('empty',e.message,button('重新加载',loadDoctors,'outline')));
  }
}
function person(d) {
  return div('person',portrait(d.doctorId),div('',node('h3','',d.doctorName,
    node('span','badge',titles[d.title]||'医师')),node('p','',d.deptName+' · '+(d.location||'门诊'))));
}
function renderDoctors() {
  const departments=['',...new Set(doctors.map(d=>d.deptName))];
  if(!departments.includes(department)) department='';
  $('departments').replaceChildren(...departments.map(name=>active(button(name||'全部科室',()=>{
    department=name;renderDoctors();
  }),department===name)));
  const keyword=$('search').value.trim();
  const list=doctors.filter(d=>(!department||d.deptName===department) &&
    (!$('available').checked||d.slots.length) && [d.doctorName,d.deptName,d.specialty].some(t=>t?.includes(keyword)));
  $('count').textContent=list.length+' 位';
  $('cards').replaceChildren(...list.map(d=>{
    const reserve=button('预约挂号',()=>pick(d),'solid');
    reserve.disabled=!d.slots.length;
    const sum=d.slots.reduce((s,r)=>s+r.remain,0);
    const info=sum?div('','余号 ',node('b','',String(sum)),' 个'):div('muted',d.scheduleId?'已约满':'暂无可约时段');
    return node('article','card',person(d),node('p','','擅长：'+(d.specialty||'暂无介绍')),div('bottom',info,reserve));
  }));
  if (!list.length) $('cards').append(div('empty','未找到符合条件的医生，请尝试其他日期或科室。',
    button('重置筛选',()=>{department='';$('search').value='';$('available').checked=false;offset=0;selected=1;loadDoctors();},'outline')));
}
function pick(d) {
  show('选择就诊时段',person(d),div('muted',d.slots[0].slotStart.slice(0,10)+'　北京时间'),
    ...d.slots.map(slot=>{
      const b=button(clock(slot.slotStart)+'　'+(slot.slotStart.slice(11,13)<12?'上午':'下午'),()=>preview(slot),'option');
      b.append(node('span','',fee(slot)+'　余 '+slot.remain+' 个'));
      return b;
    }));
}
function preview(slot, selection) {
  const hold=createHoldRequest(api,slot,selection);
  const submit=button('确认占号',()=>run(async()=>{
    try {
      const held=await hold();
      await openOrder(held.appointmentNo);
      loadDoctors();
    } catch(e) {
      if(e.code===1007 || e.code===1001) {
        submit.disabled=true;
        loadDoctors();
        content.append(button('重新查号',()=>{
          panel.close();
          location.hash='home';
        },'outline'));
      }
      throw e;
    }
  }),'solid');
  show('核对预约信息',div('summary',node('h3','',slot.deptName+' · '+slot.doctorName),
    stamp(slot.slotStart),'挂号费 '+fee(slot)),div('muted','占号后需在倒计时结束前确认预约，超时将自动释放号源。'),
    submit,button('查看我的预约',goOrders));
}

const labels={PENDING:'待确认',CONFIRMED:'已预约',CANCELLED:'已取消',EXPIRED:'已超时',COMPLETED:'已完成',NO_SHOW:'已爽约'};
const orderUrl=no=>'/booking/appointments/'+encodeURIComponent(no);
let records=[],tab='',orderSeq=0,expiryRefresh;
// Give the asynchronous worker a short window to release the hold, then leave manual refresh available.
function awaitingExpiry(order) {
  return order.status==='PENDING' && !order.canConfirm &&
    Date.parse(order.serverTime)-Date.parse(order.confirmDeadline)<30000;
}
function goOrders() {
  panel.close();
  tab='';
  if(location.hash==='#orders') loadOrders();
  else location.hash='orders';
}
function orderCard(order,detail=false) {
  const {appointmentNo:no,status}=order;
  const badge=node('span','badge '+(status==='PENDING'?'warn':status==='CONFIRMED'?'':'gray'),labels[status]||status);
  const actions=div('actions');
  const card=div(detail?'summary':'record',div('between',node('h3','',order.departmentName+' · '+order.doctorName),badge),
    div('',stamp(order.slotStart)),node('small','','预约单号 '+no));
  if(order.canConfirm){
    const confirm=button('确认预约',()=>change(no,'confirm'),'solid');
    const timer=node('span','');
    const end=performance.now()+Date.parse(order.confirmDeadline)-Date.parse(order.serverTime);
    const tick=()=>{
      const seconds=Math.max(0,Math.ceil((end-performance.now())/1000));
      timer.textContent='请在 '+Math.floor(seconds/60)+':'+String(seconds%60).padStart(2,'0')+' 内确认';
      if(!seconds){
        confirm.disabled=true;
        timer.textContent='确认时间已到，正在核对状态';
        if(!busy && (detail || !panel.open)){
          // 超时任务异步写入最终状态，倒计时本身无权释放库存。
          if(detail) run(()=>openOrder(no));
          else loadOrders();
          loadDoctors();
          return;
        }
      }
      setTimeout(()=>{if(timer.isConnected) tick();},500);
    };
    actions.append(timer,confirm);
    setTimeout(()=>{if(timer.isConnected) tick();},0);
  } else if(status==='PENDING'){
    actions.append('已到期，等待系统回收',button('刷新',()=>run(()=>openOrder(no)),'outline'));
    if(detail && awaitingExpiry(order)) setTimeout(()=>{
      if(card.isConnected && !busy) run(()=>openOrder(no));
    },3000);
  }
  if(order.canCancel){
    actions.prepend(button('取消预约',()=>show('取消这次预约？',
      div('summary',order.doctorName+' · '+stamp(order.slotStart),'取消后号源将释放，重新预约需再次查号。'),
      div('actions',button('保留预约',()=>run(()=>openOrder(no)),'outline'),button('确定取消',()=>change(no,'cancel'),'solid'))),'outline danger'));
  }
  if(!detail && !actions.children.length) actions.append(button('查看详情',()=>run(()=>openOrder(no)),'outline'));
  if(actions.childNodes.length) card.append(actions);
  return card;
}
function showOrder(order) {
  show(labels[order.status],orderCard(order,true),button('查看我的预约',goOrders,'outline'));
  if(order.status==='EXPIRED') loadDoctors();
}
async function openOrder(no) {showOrder(await api(orderUrl(no)));}
function change(no,action) {
  run(async()=>{
    try {showOrder(await api(orderUrl(no)+'/'+action,{}));}
    catch(e) {await openOrder(no);notify(e.message);}
    finally {loadDoctors();if(!$('orders').hidden) loadOrders();}
  });
}
function renderOrders() {
  $('tabs').replaceChildren(...['','PENDING','CONFIRMED','CANCELLED','EXPIRED'].map(s=>
    active(button(labels[s]||'全部',()=>{tab=s;renderOrders();}),s===tab)));
  const list=records.filter(o=>!tab||o.status===tab);
  $('records').replaceChildren(div('muted','展示最近 30 条预约记录'),...list.map(o=>orderCard(o)));
  if(!list.length) $('records').append(div('empty','暂时没有符合条件的预约',button('去预约',()=>location.hash='home','solid')));
}
async function loadOrders() {
  clearTimeout(expiryRefresh);
  const seq=++orderSeq;
  try {
    const data=await api('/clinic/appointments');
    if(seq!==orderSeq) return;
    records=data;
    renderOrders();
    if(data.some(awaitingExpiry)) expiryRefresh=setTimeout(loadOrders,3000);
  } catch(e){if(seq===orderSeq) $('records').replaceChildren(div('empty',e.message));}
}
$('reload').onclick=loadOrders;
function navigate(){
  const orders=location.hash==='#orders';
  $('home').hidden=orders;
  $('orders').hidden=!orders;
  $('homeLink').classList.toggle('active',!orders);
  $('ordersLink').classList.toggle('active',orders);
  document.title='青禾门诊 · '+(orders?'我的预约':'预约挂号');
  if(orders) loadOrders();
  else {
    ++orderSeq;
    clearTimeout(expiryRefresh);
    $('records').replaceChildren();
    loadDoctors();
  }
  window.scrollTo(0,0);
}
window.addEventListener('hashchange',navigate);
panel.onclose=()=>{
  if(panel.open) return;
  if(dialogChat.busy) resetChat();
  content.replaceChildren();
  if(!$('orders').hidden)loadOrders();
};
navigate();

// Agent responses can only offer a preview. A second, explicit click authorizes the hold.
const thread=div('');
thread.id='thread';
thread.setAttribute('role','log');
const dialogChat=createClinicChat({
  ask:(body,signal)=>api('/agent/chat',body,undefined,signal),
  query,directory:()=>doctors,today:currentDate
});
function resetChat() {
  dialogChat.reset();
  thread.replaceChildren();
}
function bubble(text,mine=false){
  thread.append(div('bubble'+(mine?' mine':''),text));
  thread.scrollTop=thread.scrollHeight;
}
function answerOptions({schedules:slots=[],offerId,conversationId,local}) {
  for(const slot of slots) {
    const label=slot.deptName+' · '+slot.doctorName+'　'+stamp(slot.slotStart)+'　余 '+slot.remain+' 个';
    if(!local && !offerId){
      thread.append(div('summary',label));
      continue;
    }
    thread.append(button(label,()=>run(async()=>{
      if(local){preview(slot);return;}
      const chosen=await api('/agent/booking/select',{conversationId,offerId,scheduleId:slot.scheduleId});
      preview(chosen.schedule,{conversationId,token:chosen.token,requestKey:chosen.requestKey,expiresAt:chosen.expiresAt});
    }),'option'));
  }
  if(slots.length && !local && !offerId) bubble('本次仅查询排期。如需预约，请明确告诉我想挂哪位医生的号。');
  thread.scrollTop=thread.scrollHeight;
}
async function send(text,form) {
  const message=text.trim();
  if(!message||busy||dialogChat.busy) return;
  // A slow model must not disable close, manual scheduling or a new conversation.
  const submit=form.querySelector('button');
  form.setAttribute('aria-busy','true');
  submit.disabled=true;
  thread.querySelectorAll('button').forEach(b=>b.disabled=true);
  bubble(message,true);
  const pending=div('muted','正在查询…');
  thread.append(pending);
  thread.scrollTop=thread.scrollHeight;
  try {
    const reply=await dialogChat.send(message);
    if(!reply||!form.isConnected||!panel.open) return;
    if(reply.notice) bubble(reply.notice);
    bubble(reply.answer);
    answerOptions(reply);
  } finally {
    pending.remove();
    form.removeAttribute('aria-busy');
    submit.disabled=false;
  }
}
function chat(initial='') {
  if(!thread.childNodes.length) bubble('您好，我是小禾。请告诉我想预约的科室、医生和时间。');
  const form=$('ask').cloneNode(true);
  form.id='chatForm';
  const input=form.querySelector('input');
  input.value='';
  form.onsubmit=e=>{e.preventDefault();if(!busy&&!dialogChat.busy){send(input.value,form);input.value='';}};
  const reset=button('新对话',()=>{
    if(busy) return;
    resetChat();
    chat();
  },'outline');
  const manual=button('手动查号',()=>{
    if(busy) return;
    if(dialogChat.busy) resetChat();
    panel.close();
    const focusSearch=()=>$('search').focus();
    if(!$('home').hidden) focusSearch();
    else {
      window.addEventListener('hashchange',focusSearch,{once:true});
      location.hash='home';
    }
  },'outline');
  show('小禾 · 智能导诊',thread,form,div('between',node('small','','请勿输入个人隐私。'),manual,reset));
  thread.scrollTop=thread.scrollHeight;
  if(initial) send(initial,form);
  else input.focus();
}
$('ask').onsubmit=e=>{e.preventDefault();const input=e.target.querySelector('input');chat(input.value);input.value='';};
$('chatLink').onclick=()=>chat();
$('suggestions').onclick=e=>{if(e.target.matches('button')) chat(e.target.textContent);};
