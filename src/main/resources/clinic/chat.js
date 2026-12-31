'use strict';

// Keep only one read-only turn in flight. A cancelled turn may still finish on
// the server, so never resume its conversation or reuse its candidate list.
function createClinicChat({ask, query, directory, today}) {
  let conversationId, keywords, pending;

  function reset() {
    pending?.abort();
    pending=conversationId=keywords=undefined;
  }

  async function send(message) {
    if(pending) return;
    const turn=pending=new AbortController();
    const {signal}=turn;
    let notice;
    try {
      if(!keywords) {
        const r=await ask({message,conversationId},signal);
        if(signal.aborted) return;
        if(r.kind!=='UNAVAILABLE') {
          conversationId=r.conversationId;
          return {answer:r.answer||'请选择排期',schedules:r.schedules||[],conversationId,offerId:r.offerId};
        }
        // Do not carry model-provided conditions into manual search. A follow-up
        // without a date must not silently change a previously requested day.
        keywords=conversationId ? {date:''} : {};
        conversationId=undefined;
        notice='智能导诊暂不可用，已切换到关键词查号，从本条消息开始匹配。尚未占号，点击“新对话”可重试智能导诊。';
      }

      const anchor=today();
      const doctors=directory();
      const rows=doctors.length ? doctors : await query(anchor,signal);
      if(signal.aborted) return;
      const {state,question}=parseClinicIntent(message,keywords,rows,anchor);
      keywords=state;
      if(question) return {notice,answer:question};
      const {date,deptName,doctorName,period}=state;
      const list=await query(date,signal);
      if(signal.aborted) return;
      const schedules=list.filter(d=>d.deptName===deptName && (!doctorName||d.doctorName===doctorName))
        .flatMap(d=>d.slots).filter(s=>!period || (period===1)===(s.slotStart.slice(11,16)<'12:00'));
      const answer=date+' '+deptName+['','上午','下午'][period]+
        (schedules.length?'可约时段如下，请核对日期和医生。':'暂无匹配号源，请更换日期或时段。');
      return {notice,answer,schedules,local:true};
    } catch(e) {
      if(signal.aborted) return;
      conversationId=undefined;
      if(keywords) keywords={};
      const reason=e.code===429 ? '查询过于频繁，请稍后再试。'
        : e.code ? '查号服务暂不可用。' : '未收到查号结果，请检查网络。';
      return {notice,answer:reason+'本次未占号，请重新输入完整条件或手动查号。'};
    } finally {
      if(pending===turn) pending=undefined;
    }
  }
  return {send,reset,get busy(){return !!pending;}};
}
