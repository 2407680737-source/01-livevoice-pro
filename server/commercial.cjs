// v9.0.0 (112) 代码节选。登录、存储、计费与私有服务配置已省略。
const crypto = require('crypto');

const ALIYUN_API_KEY = (process.env.ALIYUN_API_KEY || '').trim();
const ALIYUN_WORKSPACE_ID = (process.env.ALIYUN_WORKSPACE_ID || '').trim();
const ALIYUN_TTS_MODEL = 'cosyvoice-v3.5-flash';

function setting(name, fallback, min=1) {
  const s = process.env[name]?.trim();
  if (!s) return fallback;
  const val = Number(s);
  if (!Number.isSafeInteger(val) || val < min) throw Error('无效限额 '+name);
  return val;
}
const limits = {
  perMin: setting('SPEECH_PER_MIN',120),
  parallel: setting('SPEECH_PARALLEL',4),
  clone: setting('CLONE_PER_10MIN',5),
  llm: setting('REPLY_PER_MIN',30),
  draft: setting('DRAFT_PER_MIN',4),
  draftDay: setting('DRAFT_DAILY_MAX',50),
  prepare: setting('HOST_PREPARE_PER_MIN',8),
  prepareDay: setting('HOST_PREPARE_DAILY_MAX',80),
  direct: setting('HOST_DIRECT_PER_MIN',30),
  directDay: setting('HOST_DIRECT_DAILY_MAX',3000),
  warn: setting('SPEECH_DAILY_WARN',50000),
  dayMax: setting('SPEECH_DAILY_MAX',0,0),
  switches: setting('SWITCH_DAILY_WARN',3),
};

const windows = new Map(), seen = new Map(), active = new WeakMap();
function prune(map,now) { for (const [k,v] of map) if(v.until<=now) map.delete(k); }
setInterval(()=>{const now=Date.now();prune(windows,now);prune(seen,now);},30000).unref();
function take(key,max,ms=60000) {
  const now=Date.now();
  let win=windows.get(key);
  if (!win || win.until<=now) {
    if (!win && windows.size>=25000) return false;
    win={until:now+ms,count:0};
    windows.set(key,win);
  }
  if (win.count>=max) return false;
  win.count++;
  return true;
}

function dayOfUse(u) {
  const date=new Date(Date.now()+8*3600000).toISOString().slice(0,10);
  if (u.daily?.date!==date) u.daily={date,chars:0,billed:0,estimated:0,switches:0,clones:0,limited:0};
  return u.daily;
}
function usage(u) {
  const d=dayOfUse(u), flags=[];
  if (d.chars>=limits.warn) flags.push('今日语音量高');
  if (d.switches>=limits.switches) flags.push('今日换机频繁');
  if (u.monthlyLimit>0 && u.usedChars>=0.8*u.monthlyLimit) flags.push('月额度已用八成以上');
  if (d.limited) flags.push('今日触发保护 '+d.limited+' 次');
  return {...d,flags};
}
function busy(u,msg='操作频繁，请稍后再试') {
  dayOfUse(u).limited++;
  saveDb();
  return voiceError(429,msg);
}

const voiceBase = 'https://voice.example.invalid/';
const presetRefs = {}, presetIds = new Map();

const voiceError = (status,error) => ({status,data:{ok:false,error}});
async function voiceApi(route, input, signal = AbortSignal.timeout(25000)) {
  const model = route === 'customization' ? 'voice-enrollment' : ALIYUN_TTS_MODEL;
  const response = await fetch(voiceBase+route, {
    method:'POST', redirect:'error', signal,
    headers:{'Authorization':'Bearer '+ALIYUN_API_KEY,'Content-Type':'application/json'},
    body:JSON.stringify({model,input})
  });
  if (!response.ok) throw Error('upstream declined');
  const result = await response.json();
  if (!result.output) throw Error('empty response');
  return {...result.output, billed:result.usage?.characters};
}
async function audioBytes(audio, signal = AbortSignal.timeout(15000)) {
  if (audio?.data) return Buffer.from(audio.data,'base64');
  const u = new URL(audio?.url);
  if (!['http:','https:'].includes(u.protocol) || u.username || u.password || u.port ||
      !u.hostname.endsWith('.audio.example.invalid')) throw Error('unexpected audio URL');
  u.protocol = 'https:';
  const file = await fetch(u,{signal,redirect:'error'});
  if (!file.ok) throw Error('audio unavailable');
  return Buffer.from(await file.arrayBuffer());
}
// Reserve characters while requests overlap. Failed audio never consumes a store's allowance.
const pending = new WeakMap();
const awaitingSpeech = new WeakMap();
async function proxySpeech(body) {
  const auth = authSession(body.token,body.deviceId);
  if (!auth.ok) return {status:auth.code,data:{ok:false,kicked:Boolean(auth.kicked),error:auth.error}};
  if (!ALIYUN_API_KEY) return voiceError(503,'云端语音服务未就绪');
  const text = String(body.text||'').trim(), requested = String(body.voiceId||'').trim();
  const voice = requested.startsWith('example-voice-') ? presetIds.get(requested) : requested;
  if (!text) return voiceError(400,'合成文本不能为空');
  if (!voice || !/^[\w.-]{1,128}$/.test(voice)) return voiceError(400,'此音色暂不可用，请重新登录后选择音色');
  const rate = Math.min(2,Math.max(0.5,Number(body.rate)||1));
  const u=auth.user, reserved=pending.get(u)||0;
  if (text.length>10000) return voiceError(400,'单段过长，请将文字分段');
  if ((active.get(u)||0)>=limits.parallel || !take('speech/'+u.phone,limits.perMin)) return busy(u);
  if (limits.dayMax && dayOfUse(u).chars+(awaitingSpeech.get(u)||0)+text.length>limits.dayMax) return busy(u,'今日语音额度已用完，请联系客服');
  if (u.monthlyLimit>0 && u.usedChars+reserved+text.length>u.monthlyLimit) return voiceError(429,'本月语音额度不足，请查看账号状态');
  pending.set(u,reserved+text.length);
  active.set(u,(active.get(u)||0)+1);
  awaitingSpeech.set(u,(awaitingSpeech.get(u)||0)+text.length);
  let released=false;
  let bytes;
  try {
    // Opt in on 8.7.4+ live playback only. Use one deadline across synthesis
    // and the separate download. Older clients and previews keep their limits.
    const deadline = body.liveTts===true && Number(body.appVersion)>=98 ? AbortSignal.timeout(5000) : undefined;
    const out = await voiceApi('SpeechSynthesizer',{text,voice,format:'mp3',sample_rate:24000,rate,volume:65},deadline);
    const daily=dayOfUse(u);
    daily.chars+=text.length;
    u.totalTtsChars=(u.totalTtsChars??u.totalChars??0)+(Number.isSafeInteger(out.billed)&&out.billed>=0?out.billed:text.length);
    if (Number.isSafeInteger(out.billed) && out.billed>=0) daily.billed+=out.billed;
    else { daily.billed+=text.length; daily.estimated+=text.length; }
    awaitingSpeech.set(u,awaitingSpeech.get(u)-text.length);
    released=true;
    bytes = await audioBytes(out.audio,deadline);
    if (bytes.length < 100) throw Error('short audio');
  } catch (_) {
    if (released) saveDb();
    return voiceError(502,'云端语音暂不可用，请检查音色或稍后重试');
  } finally {
    pending.set(u,(pending.get(u)||text.length)-text.length);
    if (!released) awaitingSpeech.set(u,awaitingSpeech.get(u)-text.length);
    active.set(u,Math.max(0,(active.get(u)||1)-1));
  }
  normalizeUser(u);
  u.usedChars += text.length;
  u.totalChars = (u.totalChars || 0)+text.length;
  saveDb();
  return {status:200,data:{ok:true,audioB64:bytes.toString('base64')}};
}

const liveModel = 'qwen3.7-plus';
const liveUrl = 'https://chat.example.invalid/';
const liveReady = Boolean(ALIYUN_API_KEY && /^[a-z0-9][a-z0-9-]{1,79}$/i.test(ALIYUN_WORKSPACE_ID));
const recentReplies = new WeakMap();
const liveInstructions = '[EXAMPLE_SYSTEM_PROMPT]';

function countReply(u,key,value=1) {
  const d=dayOfUse(u);
  if (Number.isSafeInteger(value) && value>0) d[key]=(d[key]||0)+value;
}
async function askLiveQwen(u,fields) {
  const failed=()=>voiceError(502,'弹幕答疑暂不可用，请稍后再试');
  countReply(u,'replyCalls');
  try {
    chargeQwen(u);
    const response=await fetch(liveUrl,{
      method:'POST',redirect:'error',signal:AbortSignal.timeout(9000),
      headers:{'Authorization':'Bearer '+ALIYUN_API_KEY,'Content-Type':'application/json'},
      body:JSON.stringify({model:liveModel,enable_thinking:false,stream:false,
        messages:[{role:'system',content:liveInstructions},{role:'user',content:JSON.stringify(fields)}],
        max_tokens:110,temperature:0.35})
    });
    if (!response.ok) return failed();
    const result=await response.json();
    countReply(u,'replyInput',result?.usage?.prompt_tokens??0);
    countReply(u,'replyOutput',result?.usage?.completion_tokens??0);
    const choice=result?.choices?.[0],raw=choice?.message?.content;
    if (choice?.finish_reason!=='stop' || typeof raw!=='string') return failed();
    const text=raw.replace(/\s+/g,' ').trim();
    if (!text || Array.from(text).length>90 || /<\/?think\b|https?:\/\/|[<>]|[a-z]+:\/\/|sk-[\w-]{10,}/i.test(text)) return failed();
    return {status:200,data:{ok:true,data:text}};
  } catch { return failed(); }
}
async function answerLive(u,body,fields) {
  if (!liveReady) return voiceError(503,'弹幕答疑尚未配置');
  if (!take('reply/'+u.phone,limits.llm)) return busy(u);
  const now=Date.now();
  let cache=recentReplies.get(u);
  if (!cache) {cache=new Map();recentReplies.set(u,cache);}
  prune(cache,now);
  const id=crypto.createHash('sha256').update(JSON.stringify([body.token,fields])).digest('hex');
  let entry=cache.get(id);
  if (entry) countReply(u,'replyMerged');
  else {
    entry={until:now+10000,task:askLiveQwen(u,fields)};
    cache.set(id,entry);
  }
  const result=await entry.task;
  if (!result.data.ok && cache.get(id)===entry) {
    countReply(u,'replyFailures');
    cache.delete(id);
  }
  saveDb();
  if (u.disabled || u.token!==body.token || (u.deviceId && u.deviceId!==body.deviceId) || (u.expiresAt && u.expiresAt<=Date.now())) {
    return {status:401,data:{ok:false,kicked:true,error:'请重新登录'}};
  }
  return result;
}
