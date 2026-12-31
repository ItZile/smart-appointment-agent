'use strict';
// Run with node --test scripts/verify/clinic-intent.test.cjs (no packages needed).
const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {runInNewContext} = require('node:vm');

const source = readFileSync(resolve(__dirname, '../../src/main/resources/clinic/intent.js'), 'utf8');
const parse = runInNewContext(source + '\nparseClinicIntent');
const doctors = [
  {deptName:'内科',doctorName:'张三'}, {deptName:'骨科',doctorName:'李四'},
  {deptName:'儿科',doctorName:'王五'}
];
const today = '2026-12-31'; // Thursday in Shanghai
function query(message, previous={}, anchor=today) {
  const {state, question} = parse(message, Object.freeze(previous), doctors, anchor);
  assert.equal(question, '', message);
  return {...state};
}
function clarify(message, previous={}) {
  const {state, question} = parse(message, Object.freeze(previous), doctors, today);
  assert.ok(question.trim(), message);
  return {...state};
}

test('all homepage shortcuts work with no conversation history', () => {
  assert.equal(query('明天内科有号吗？').deptName, '内科');
  assert.equal(query('查一下骨科排班').deptName, '骨科');
  assert.equal(query('我想挂儿科').deptName, '儿科');
  assert.deepEqual(query('想挂明天上午的内科号'), {deptName:'内科',doctorName:'',date:'2027-01-01',period:1});
});

test('unsupported departments clear stale doctor and department before follow-ups', () => {
  const initial = query('明天上午内科');
  const unknown = clarify('改成明天上午外科', initial);
  assert.equal(unknown.deptName, '');
  assert.equal(unknown.doctorName, '');
  clarify('后天', unknown);
  for (const correction of ['明天上午心内科','神经内科','换成王医生','李四医生内科']) {
    assert.equal(clarify(correction, query('张三')).deptName, '', correction);
  }
});

test('change to a different department without carrying over an old doctor', () => {
  const first = query('明天下午张三医生');
  assert.equal(first.doctorName, '张三');
  const next = query('不要内科，我想看儿科', first);
  assert.deepEqual(next, {deptName:'儿科',doctorName:'',date:'2027-01-01',period:2});
  assert.equal(query('内科换成骨科').deptName,'骨科');
  assert.equal(query('不是内科，是儿科').deptName,'儿科');
  clarify('不想挂内科', first);
  clarify('内科还是儿科', first);
});

test('multi-turn search preserves explicit time and doctor and allows corrections', () => {
  let s = clarify('我想挂号');
  s = clarify('后天下午',s);
  s = query('儿科',s);
  s = query('王五',s);
  s = query('改成上午',s);
  assert.deepEqual(s, {deptName:'儿科',doctorName:'王五',date:'2027-01-02',period:1});
  assert.equal(query('全天',s).period,0);
  clarify('随便说点别的',s);
});

test('week starts Monday, bare weekday includes today, explicit past weekdays are rejected', () => {
  assert.equal(query('下周一骨科').date,'2027-01-04');
  assert.equal(query('周四儿科').date,today);
  assert.equal(query('下星期天李四').date,'2027-01-10');
  assert.equal(query('下周一骨科',{},'2027-01-03').date,'2027-01-04');
  assert.equal(query('下周一骨科',{},'2027-01-04').date,'2027-01-11');
  clarify('本周一骨科');
  clarify('下下周一内科');
});

test('calendar boundaries and multiple date candidates are handled without guessing', () => {
  assert.equal(query('1月2日骨科').date,'2027-01-02');
  assert.equal(query('2028-02-29内科',{},'2028-02-27').date,'2028-02-29');
  assert.equal(query('2027年1月30日儿科').date,'2027-01-30');
  for (const value of ['2027-01-31','2026-12-30','2月30日','昨天','下周','明天或后天']) {
    const invalid = clarify(value + '内科');
    assert.equal(invalid.date,'',value);
    clarify('上午',invalid);
    assert.equal(query('明天',invalid).date,'2027-01-01');
  }
});

test('evening, exact clock time and ambiguous periods do not yield daytime offers', () => {
  const next = clarify('明天晚上内科',query('内科上午'));
  assert.equal(query('下午',next).period,2);
  for(const text of ['今晚儿科','明天夜间骨科','上午或下午内科','明早九点内科','明天下午 3:00 内科']) clarify(text);
});

test('doctor names are literal and ambiguous names require the department', () => {
  const directory = [{doctorName:'李(一)',deptName:'内科'},{doctorName:'李(一)',deptName:'骨科'}];
  assert.ok(parse('李(一)医生',{},directory,today).question);
  assert.equal(parse('骨科李(一)医生',{},directory,today).state.doctorName,'李(一)');
});
