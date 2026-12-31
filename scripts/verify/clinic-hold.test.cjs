'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {runInNewContext} = require('node:vm');
const crypto = require('node:crypto');

const source = readFileSync(resolve(__dirname, '../../src/main/resources/clinic/hold.js'), 'utf8');
const create = runInNewContext(source + '\ncreateHoldRequest', {crypto});
const slot = {scheduleId:42, previewVersion:'a'.repeat(64)};
const selection = () => ({conversationId:'c', token:'t', requestKey:'agent:original', expiresAt:Date.now()+60000});
const order = {appointmentNo:'A123'};
const error = code => Object.assign(Error('request failed'), {code});
const grab = '/booking/grab';
const lookup = '/booking/grab/result';
const confirm = '/agent/booking/confirm';

function scenario(...replies) {
  const calls = [];
  const api = async (path, body, key) => {
    calls.push({path, body:body && {...body}, key});
    const response = replies.shift();
    assert.ok(response, 'unexpected request');
    if (response instanceof Error) throw response;
    return response;
  };
  return {calls, api};
}

test('手动占号携带核对版本，响应丢失后用原键查回，查看详情失败再试也不重复占号', async () => {
  const {calls,api} = scenario(Error('offline'), order);
  const submit = create(api,slot);
  assert.equal(await submit(),order);
  assert.equal(await submit(),order);
  assert.deepEqual(calls.map(c=>c.path),[grab,lookup]);
  assert.deepEqual(calls[0].body,slot);
  assert.ok(calls[0].key);
  assert.equal(calls[1].key,calls[0].key);
});

test('Agent 仅提交确认字段，服务端错误后用 select 返回的键查单', async () => {
  const {calls,api} = scenario(error(500),order);
  const selected = selection();
  assert.equal(await create(api,slot,selected)(),order);
  assert.deepEqual(calls,[
    {path:confirm,body:{conversationId:'c',token:'t',confirmed:true},key:undefined},
    {path:lookup,body:undefined,key:selected.requestKey}
  ]);
});

test('首次查无结果不自动重写，用户重试先查再用同一键提交', async () => {
  const {calls,api} = scenario(Error('offline'),error(1004),error(1004),order);
  const submit = create(api,slot);
  await assert.rejects(submit(),/暂未查到/);
  assert.deepEqual(calls.map(c=>c.path),[grab,lookup]);
  assert.equal(await submit(),order);
  assert.deepEqual(calls.map(c=>c.path),[grab,lookup,lookup,grab]);
  assert.equal(new Set(calls.map(c=>c.key)).size,1);
});

test('确认和查单先后超时，凭证过期后仍可查回已提交的预约', async () => {
  const {calls,api} = scenario(Error('timeout'),Error('lookup timeout'),order);
  const selected = selection();
  const submit = create(api,slot,selected);
  await assert.rejects(submit(),/lookup timeout/);
  selected.expiresAt = 0;
  assert.equal(await submit(),order);
  assert.deepEqual(calls.map(c=>c.path),[confirm,lookup,lookup]);
});

test('查无结果且凭证过期时不再次提交，缺少预览版本时阻止页面占号', async () => {
  const {calls,api} = scenario(Error('timeout'),error(1004),error(1004));
  const selected = selection();
  const submit = create(api,slot,selected);
  await assert.rejects(submit(),/暂未查到/);
  selected.expiresAt = 0;
  await assert.rejects(submit(),{code:1007});
  await assert.rejects(create(api,{scheduleId:42})(),{code:1007});
  assert.deepEqual(calls.map(c=>c.path),[confirm,lookup,lookup]);
});

test('明确的约满或版本失效直接交给界面重新查号', async () => {
  for (const code of [1001,1007]) {
    const {calls,api} = scenario(error(code));
    await assert.rejects(create(api,slot)(),{code});
    assert.deepEqual(calls.map(c=>c.path),[grab]);
  }
});
