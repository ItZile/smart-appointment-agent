'use strict';

// Pure keyword fallback. The caller supplies the clinic's Shanghai calendar date.
function parseClinicIntent(message, previous, doctors, today) {
  const origin = Date.parse(today + 'T00:00:00Z');
  const day = n => new Date(origin + n * 86400000).toISOString().slice(0, 10);
  const weekdays = '一二三四五六日';
  const weekday = (new Date(origin).getUTCDay() + 6) % 7;
  const dates = {今天: 0, 今日: 0, 明天: 1, 明日: 1, 后天: 2, 大后天: 3};
  const periods = {早上: 1, 早晨: 1, 上午: 1, 下午: 2, 全天: 0, 不限: 0, 晚上: -1, 晚间: -1, 夜间: -1, 傍晚: -1};
  const state = {
    deptName: previous.deptName || '', doctorName: previous.doctorName || '',
    date: previous.date ?? day(1), period: previous.period ?? 0
  };
  const result = question => ({state, question});
  const departments = [...new Set(doctors.map(d => d.deptName))];
  const choices = departments.length ? '可选科室有' + departments.join('、') + '。' : '暂未获取到科室，请刷新后再试。';

  function dateOf(token) {
    if (Object.hasOwn(dates, token)) return day(dates[token]);
    const week = token.match(/^(本|这|下)?(?:周|星期|礼拜)([一二三四五六日天])$/);
    if (week) {
      const delta = weekdays.indexOf(week[2].replace('天', '日')) - weekday;
      return day(week[1] === '下' ? delta + 7 : week[1] ? delta : (delta + 7) % 7);
    }
    // Compare to actual calendar dates to reject nonexistent dates such as 2月30日.
    const parts = token.match(/\d+/g);
    const year = parts.length === 3 ? parts.shift() : '';
    const suffix = parts.map(n => n.padStart(2, '0')).join('-');
    for (let i = 0; i <= 30; i++) {
      const date = day(i);
      if ((!year || year === date.slice(0, 4)) && suffix === date.slice(5)) return date;
    }
    return '';
  }

  // Match whole directory entries, longest first. Never accept a partial department
  // name such as 内科 inside 心内科 when the rest of the phrase is unexplained.
  const names = new Set(doctors.flatMap(d => [d.deptName, d.doctorName]).filter(Boolean));
  const words = [...names, ...Object.keys(dates), ...Object.keys(periods)]
    .sort((a, b) => b.length - a.length).map(w => w.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  const calendar = /(?:\d{4}[-/年])?\d{1,2}[-/月]\d{1,2}[日号]?|[本这下]?(?:周|星期|礼拜)[一二三四五六日天]/;
  const prefix = /(?:不要|不用|不想|不是|不|别)(?:看|挂|查|选)?|改成|换成|改为|换为/;
  const matcher = new RegExp('(' + prefix.source + ')?(' + calendar.source + '|' + words.join('|') + ')', 'g');
  const found = {department: new Set(), doctor: new Set(), date: new Set(), period: new Set()};
  const denied = new Set();
  const text = message.normalize('NFKC').replace(/\s+/g, '')
    .replace(/([今明])([早晚])/g, (_, d, p) => d + '天' + (p === '早' ? '上午' : '晚上'));
  const rest = text.replace(matcher, (_, change, token) => {
    const field = departments.includes(token) ? 'department' : names.has(token) ? 'doctor'
      : Object.hasOwn(periods, token) ? 'period' : 'date';
    const value = field === 'date' ? dateOf(token) : field === 'period' ? periods[token] : token;
    if (/^[不别]/.test(change)) denied.add(field);
    else {
      if (change) found[field].clear();
      found[field].add(value);
    }
    return '';
  }).replace(/挂号|预约|排班|号源|时段|医生|大夫|主任|请问|能否|可以|一下|还有|有没有|改成|换成|改为|换为|[我想要帮请查挂看约有号的了吗呢呀吧是和或，。、！？,.!?]/g, '');

  const {department, doctor, date, period} = found;
  let question = '';
  if (department.size || doctor.size || denied.has('department') || denied.has('doctor')) {
    const [dept] = department;
    const [who] = doctor;
    const matches = doctors.filter(d => d.doctorName === who && (!dept || d.deptName === dept));
    if (department.size > 1 || doctor.size > 1 || (who && matches.length !== 1) || (!dept && !who)) {
      state.deptName = state.doctorName = '';
      question = '请指定一位医生或一个科室。' + choices;
    } else {
      state.deptName = dept || matches[0].deptName;
      state.doctorName = who || '';
    }
  }
  if (date.size || denied.has('date')) state.date = date.size === 1 ? [...date][0] : '';
  if (period.size || denied.has('period')) {
    const [value] = period;
    if (period.size !== 1 || value < 0) {
      state.period = 0;
      question = '演示排班仅覆盖上午和下午，请选择上午、下午或全天。';
    } else state.period = value;
  }
  if (/点|时|[:：]/.test(rest)) {
    state.period = 0;
    return result('请先选择上午或下午，再从排期中选择具体时间。');
  }
  if (/[昨周星期礼拜年月日天\d]/.test(rest) || /下下(?:周|星期|礼拜)/.test(text)) state.date = '';
  if (/[科医诊]/.test(rest) || (rest && state.date && /科|医生|大夫/.test(text))) {
    state.deptName = state.doctorName = '';
    return result('未能匹配该科室或医生。' + choices);
  }
  if (!state.date || state.date < today || state.date > day(30)) {
    state.date = '';
    return result('请选择从今天起 30 天内的有效日期，例如明天或下周一。');
  }
  if (question) return result(question);
  if (rest || !Object.values(found).some(values => values.size)) {
    return result('请说明科室或医生、日期和时段，例如“明天上午内科”。' + choices);
  }
  if (!state.deptName) return result('您想预约哪个科室或哪位医生？' + choices);
  return result('');
}
