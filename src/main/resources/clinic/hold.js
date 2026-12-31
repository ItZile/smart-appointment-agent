'use strict';

// One preview, one request key. Never start a second write automatically after a lost response.
function createHoldRequest(api, slot, selection) {
  const key = selection ? selection.requestKey : crypto.randomUUID();
  const invalid = () => Object.assign(Error('排期选择已失效，请重新查号并核对。'), {code:1007});
  let uncertain = false;
  let result;
  async function lookup() {
    try {
      result = await api('/booking/grab/result', undefined, key);
      return result;
    } catch (e) {
      if (e.code !== 1004) throw e;
      return null;
    }
  }
  return async function submit() {
    if (result) return result;
    if (!key || (!selection && !slot.previewVersion)) throw invalid();
    if (uncertain && await lookup()) return result;
    if (selection && Date.now() >= selection.expiresAt) throw invalid();
    try {
      result = selection
        ? await api('/agent/booking/confirm', {
            conversationId:selection.conversationId, token:selection.token, confirmed:true
          })
        : await api('/booking/grab', {scheduleId:slot.scheduleId, previewVersion:slot.previewVersion}, key);
      return result;
    } catch (e) {
      if (e.code && e.code !== 500) throw e;
      uncertain = true;
      if (await lookup()) return result;
      throw Error('暂未查到原预约。请稍后重试，将沿用本次占号请求。');
    }
  };
}
