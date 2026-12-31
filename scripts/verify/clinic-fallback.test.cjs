'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {runInNewContext} = require('node:vm');

const source = ['intent','chat'].map(name=>
  readFileSync(resolve(__dirname,'../../src/main/resources/clinic/'+name+'.js'),'utf8')).join('\n');
const create = runInNewContext(source+'\ncreateClinicChat',{AbortController});
const unavailable={kind:'UNAVAILABLE',conversationId:'offline'};
const offer={kind:'SCHEDULES',conversationId:'first',offerId:'a',schedules:[{scheduleId:10}]};
const directory=()=>[{deptName:'内科',doctorName:'张三'},{deptName:'骨科',doctorName:'李四'}];
const today=()=>'2026-12-31';
function deferred() {
  let resolve;
  const promise=new Promise(done=>{resolve=done;});
  return {promise,resolve};
}
function chatWith(...responses) {
  const calls=[],dates=[];
  const chat=create({
    directory,today,
    async ask(body,signal) {
      calls.push({...body,signal});
      const response=responses.shift();
      if(response instanceof Error) throw response;
      return response;
    },
    async query(date) {
      dates.push(date);
      return directory().map((d,i)=>({...d,slots:[
        {scheduleId:i+1,slotStart:date+'T09:00:00',previewVersion:'a'.repeat(64)},
        {scheduleId:i+3,slotStart:date+'T14:00:00',previewVersion:'b'.repeat(64)}
      ]}));
    }
  });
  return {chat,calls,dates};
}

test('模型不可用时用本条消息查号，后续沿用关键词模式，新对话恢复模型',async()=>{
  const {chat,calls,dates}=chatWith(unavailable,offer);
  const r=await chat.send('明天上午内科');
  assert.match(r.notice,/关键词查号.*未占号/);
  assert.equal(r.local,true);
  assert.equal(r.offerId,undefined);
  assert.deepEqual(r.schedules.map(s=>s.scheduleId),[1]);
  const next=await chat.send('改成下午');
  assert.deepEqual(next.schedules.map(s=>s.scheduleId),[3]);
  assert.deepEqual(dates,['2027-01-01','2027-01-01']);
  assert.equal(calls.length,1);
  chat.reset();
  assert.equal((await chat.send('明天上午骨科')).offerId,offer.offerId);
  assert.equal(calls[1].conversationId,undefined);
});

test('多轮中途降级不继承上一轮排期，也不把省略日期的改口当作明天',async()=>{
  const {chat,calls,dates}=chatWith(offer,unavailable);
  await chat.send('后天上午内科');
  const r=await chat.send('改成骨科');
  assert.equal(calls[1].conversationId,'first');
  assert.match(r.answer,/日期/);
  assert.equal(r.schedules,undefined);
  assert.equal(dates.length,0);
  const next=await chat.send('后天下午');
  assert.deepEqual(next.schedules.map(s=>s.scheduleId),[4]);
  assert.deepEqual(dates,['2027-01-02']);
});

test('限流和网络失败分别提示，不自动改走其他入口，不重试或复用旧条件',async()=>{
  for(const [error,pattern] of [[Object.assign(Error(),{code:429}),/过于频繁/],[Error(),/检查网络/]]) {
    const {chat,calls,dates}=chatWith(offer,error,offer);
    await chat.send('明天内科');
    const r=await chat.send('改成骨科');
    assert.match(r.answer,pattern);
    assert.equal(r.schedules,undefined);
    assert.equal(calls.length,2);
    assert.equal(dates.length,0);
    await chat.send('后天骨科');
    assert.equal(calls[2].conversationId,undefined);
  }
});

test('关闭慢对话后立即开始新查询，迟到回复不能更新会话或解除新请求的忙状态',async()=>{
  const old=deferred(),current=deferred();
  const {chat,calls}=chatWith(offer,old.promise,current.promise,offer);
  await chat.send('后天内科');
  const first=chat.send('改成明天');
  assert.equal(chat.busy,true);
  assert.equal(await chat.send('重复提交'),undefined);
  chat.reset();
  assert.equal(chat.busy,false);
  assert.equal(calls[1].signal.aborted,true);
  const second=chat.send('明天骨科');
  assert.equal(calls[2].conversationId,undefined);
  old.resolve(unavailable);
  assert.equal(await first,undefined);
  assert.equal(chat.busy,true);
  current.resolve({...offer,conversationId:'second'});
  assert.equal((await second).conversationId,'second');
  await chat.send('上午');
  assert.equal(calls[3].conversationId,'second');
});

test('本地查号中断后不向新对话展示迟到时段',async()=>{
  const request=deferred(),started=deferred();
  const chat=create({
    directory,today,ask:async()=>unavailable,
    query(date,signal){started.resolve(signal);return request.promise;}
  });
  const reply=chat.send('明天上午内科');
  const signal=await started.promise;
  chat.reset();
  assert.equal(signal.aborted,true);
  request.resolve([]);
  assert.equal(await reply,undefined);
});
