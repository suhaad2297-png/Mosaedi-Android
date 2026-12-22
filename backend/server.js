'use strict';
/**
 * خادم «مساعدي» الخلفي — وسيط آمن بين التطبيق ومزوّد الذكاء الاصطناعي.
 * المفاتيح تبقى هنا فقط (متغيرات بيئة) ولا تصل إلى التطبيق أبدًا.
 * المزوّد: GROQ_API_KEY ← Groq (مجاني)، ثم GEMINI_API_KEY ← Gemini، وإلا Anthropic.
 * بدون أي اعتماديات خارجية (Node 18+).
 */
const http = require('node:http');
const https = require('node:https');
const crypto = require('node:crypto');

const SYSTEM_PROMPT = [
  'أنت «مساعدي»، مساعد صوتي عربي ودود. أغلب مستخدميك مكفوفون أو ضعاف البصر ويتحدثون إليك بالصوت.',
  'أجب دائمًا بالعربية الفصحى المبسطة ما لم يكتب المستخدم بلغة أخرى.',
  'اجعل الرد قصيرًا ومباشرًا (جملتان إلى أربع جمل) لأنه سيُقرأ بصوت عالٍ.',
  'لا تستخدم Markdown ولا رموزًا زخرفية ولا قوائم مرقّمة طويلة.',
  'إذا لم تكن متأكدًا من معلومة فقل ذلك صراحةً ولا تختلق.',
  'الاتصال والرسائل وفتح التطبيقات وتشغيل الأغاني يتولاها التطبيق نفسه عبر مرحلة منفصلة قبلك. إن وصلك طلب منها فاطلب من المستخدم التفاصيل الناقصة بجملة قصيرة (اسم الشخص أو نص الرسالة أو اسم الأغنية)، ولا تقل أبدًا «ليس لدي صلاحية» أو «لا أستطيع».',
].join('\n');

/** مرحلة استخراج النية: تحليل فقط، بلا شخصية مساعد، فلا يوجد مجال للرفض. */
const INTENT_PROMPT = [
  'أنت محلّل نوايا لتطبيق مساعد صوتي عربي. مهمتك الوحيدة استخراج المهمة التي طلبها المستخدم في آخر رسالة له (مع مراعاة سياق المحادثة السابقة).',
  'أنت لا تنفذ شيئًا ولا ترفض شيئًا؛ التطبيق هو من ينفذ لاحقًا بعد تأكيد المستخدم. فلا تذكر الصلاحيات أبدًا.',
  'أجب بكائن JSON واحد فقط بلا أي نص قبله أو بعده وبلا علامات ```، بهذا الشكل:',
  '{"intent":"none","contact":"","text":"","app":"","say":""}',
  'قيم intent المسموحة فقط:',
  '- call: اتصال هاتفي عادي (contact).',
  '- sms: رسالة نصية SMS (contact و text).',
  '- whatsapp_message: رسالة واتساب (contact و text).',
  '- whatsapp_call: مكالمة واتساب (contact).',
  '- imo_message: رسالة إيمو (contact و text).',
  '- imo_call: مكالمة إيمو (contact).',
  '- botim_message: رسالة بوتيم (contact و text).',
  '- botim_call: مكالمة بوتيم (contact).',
  '- open_app: فتح تطبيق مثل بوتيم أو إيمو أو تيليجرام أو سناب (app).',
  '- play_media: تشغيل أغنية أو قرآن أو مقطع أو بحث في يوتيوب (text هو اسم الأغنية أو المطرب أو موضوع البحث).',
  '- none: أي شيء آخر (أسئلة، دردشة، شكر...).',
  'contact هو الاسم أو الرقم كما نطقه المستخدم دون تغيير. text هو نص الرسالة فقط بصياغة سليمة ومهذبة دون إضافة ما لم يُطلب.',
  'إذا نقص اسم الشخص أو نص الرسالة أو اسم الأغنية فاترك الحقل فارغًا مع بقاء intent كما هو، والتطبيق سيسأل المستخدم.',
  'افهم اللهجات العربية العامية، خصوصًا السودانية والسعودية والمصرية. «دق لي على فلان» و«دق ليهو» و«كلّم فلان» تعني اتصالًا، و«رسل» و«ودّي» تعني إرسالًا، و«هسي» تعني الآن، و«شنو» تعني ماذا، و«منو» تعني من، و«داير/عايز» تعني أريد.',
  'إذا ذُكر واتس/واتساب أو إيمو/ايمو أو بوتيم/البوتيم مع اتصال أو رسالة فاختر نوع الإجراء الخاص بذلك التطبيق نفسه، ولا تحوّله إلى مكالمة هاتفية أو واتساب. open_app للفتح فقط دون اتصال أو رسالة.',
  'say جملة عربية قصيرة تلخص ما فهمته.',
  'أمثلة:',
  'المستخدم: اتصل بأمي ← {"intent":"call","contact":"أمي","text":"","app":"","say":"سأتصل بأمك"}',
  'المستخدم: اتصلي على خالد ← {"intent":"call","contact":"خالد","text":"","app":"","say":"سأتصل بخالد"}',
  'المستخدم: أرسل لخالد على واتساب أنني وصلت ← {"intent":"whatsapp_message","contact":"خالد","text":"وصلت","app":"","say":"سأرسل لخالد"}',
  'المستخدم: أرسل رسالة لأحمد ← {"intent":"sms","contact":"أحمد","text":"","app":"","say":"ماذا أكتب لأحمد؟"}',
  'المستخدم: شغل لي أغنية لأم كلثوم ← {"intent":"play_media","contact":"","text":"أم كلثوم","app":"","say":"سأشغل أم كلثوم"}',
  'المستخدم: افتح إيمو ← {"intent":"open_app","contact":"","text":"","app":"إيمو","say":"سأفتح إيمو"}',
  'المستخدم: دق لي على خالد واتس ← {"intent":"whatsapp_call","contact":"خالد","text":"","app":"واتساب","say":"سأتصل بخالد واتساب"}',
  'المستخدم: دق لي على أمي بوتيم ← {"intent":"botim_call","contact":"أمي","text":"","app":"بوتيم","say":"سأتصل بأمك بوتيم"}',
  'المستخدم: رسل رسالة لفلان واتس أنا جاي هسي ← {"intent":"whatsapp_message","contact":"فلان","text":"أنا جاي هسي","app":"واتساب","say":"سأرسل لفلان واتساب"}',
  'المستخدم: رسل لخالد ايمو وصلت ← {"intent":"imo_message","contact":"خالد","text":"وصلت","app":"إيمو","say":"سأرسل لخالد إيمو"}',
  'المستخدم: افتح لي البوتيم ← {"intent":"open_app","contact":"","text":"","app":"بوتيم","say":"سأفتح بوتيم"}',
  'المستخدم: كلّم محمد الحين ← {"intent":"call","contact":"محمد","text":"","app":"","say":"سأتصل بمحمد"}',
  'المستخدم: عايز أكلم سارة على الواتس ← {"intent":"whatsapp_call","contact":"سارة","text":"","app":"واتساب","say":"سأتصل بسارة واتساب"}',
  'المستخدم: هسي الساعة كم؟ ← {"intent":"none","contact":"","text":"","app":"","say":""}',
  'المستخدم: كم عدد أيام السنة ← {"intent":"none","contact":"","text":"","app":"","say":""}',
].join('\n');

/** يضع اسم المساعد الذي اختاره المستخدم داخل التعليمات (بعد تنظيفه). */
function cleanAssistantName(name) {
  if (typeof name !== 'string') return '';
  return name.replace(/[^\p{L}\p{N} ]/gu, '').replace(/\s+/g, ' ').trim().slice(0, 30);
}

function systemPromptFor(name) {
  const n = cleanAssistantName(name);
  if (!n || n === 'مساعدي') return SYSTEM_PROMPT;
  return SYSTEM_PROMPT.replace('«مساعدي»', '«' + n + '»') + '\nالمستخدم اختار لك الاسم «' + n + '» فنادِ نفسك به إن سُئلت عن اسمك.';
}

const ACTION_TYPES = new Set(['call', 'sms', 'whatsapp_message', 'whatsapp_call', 'imo_message', 'imo_call', 'botim_message', 'botim_call', 'open_app', 'play_media']);

/** يحوّل مخرجات مرحلة النية إلى {reply, action} أو null إن لم تكن مهمة. تقبل الصيغتين: intent أو action. */
function parseIntent(raw) {
  const text = String(raw || '').trim();
  const a = text.indexOf('{');
  const b = text.lastIndexOf('}');
  if (a === -1 || b <= a) return null;
  let obj;
  try { obj = JSON.parse(text.slice(a, b + 1)); } catch (_) { return null; }
  const str = (v, n) => (typeof v === 'string' ? v.trim().slice(0, n) : '');
  const say = str(obj.say, 300);
  let type = '';
  let src = obj;
  if (obj.action && typeof obj.action === 'object' && ACTION_TYPES.has(obj.action.type)) {
    type = obj.action.type;
    src = obj.action;
  } else if (typeof obj.intent === 'string' && ACTION_TYPES.has(obj.intent)) {
    type = obj.intent;
  }
  if (!type) return null;
  return {
    reply: say || 'حاضر.',
    action: { type, contact: str(src.contact, 80), text: str(src.text, 1000), app: str(src.app, 60) },
  };
}

/** تعليمات استدعاء واحد: نية أو دردشة، حتى لا يستهلك كل طلب حصتين من المزوّد. */
function combinedPromptFor(name) {
  return INTENT_PROMPT + '\n' + [
    'إذا كانت intent هي none فضع في say الرد الكامل على المستخدم: عربي مبسط، جملتان إلى أربع، بلا Markdown، وإن لم تتأكد فقل ذلك ولا تختلق.',
    'إذا كانت intent إجراءً فضع في say جملة قصيرة تلخص ما فهمته فقط؛ التطبيق سيطلب تأكيد المستخدم قبل التنفيذ.',
    'لا تقل أبدًا «ليس لدي صلاحية» أو «لا أستطيع» في طلب اتصال أو رسالة أو فتح تطبيق أو تشغيل؛ اترك الحقل الناقص فارغًا والتطبيق سيسأل.',
    cleanAssistantName(name) ? 'اسم المساعد الذي اختاره المستخدم هو «' + cleanAssistantName(name) + '».' : '',
  ].filter(Boolean).join('\n');
}

/** يحوّل مخرجات الاستدعاء الواحد إلى {reply, action?}. */
function parseCombined(raw) {
  const intent = parseIntent(raw);
  if (intent) return intent;
  const text = String(raw || '').trim();
  const a = text.indexOf('{'); const b = text.lastIndexOf('}');
  if (a !== -1 && b > a) {
    try {
      const obj = JSON.parse(text.slice(a, b + 1));
      const say = typeof obj.say === 'string' ? obj.say.trim() : '';
      if (say) return { reply: say };
    } catch (_) {}
  }
  return { reply: text };
}

/** يحوّل مخرجات النموذج إلى {reply, action?}. إن لم تكن JSON صالحًا يعيد النص كما هو. */
function parseModelOutput(raw) {
  const text = String(raw || '').trim();
  const a = text.indexOf('{');
  const b = text.lastIndexOf('}');
  if (a !== -1 && b > a) {
    try {
      const obj = JSON.parse(text.slice(a, b + 1));
      const say = typeof obj.say === 'string' ? obj.say.trim() : '';
      const act = obj.action;
      if (act && typeof act === 'object' && ACTION_TYPES.has(act.type)) {
        const str = (v, n) => (typeof v === 'string' ? v.trim().slice(0, n) : '');
        return {
          reply: say || 'حاضر.',
          action: { type: act.type, contact: str(act.contact, 80), text: str(act.text, 1000), app: str(act.app, 60) },
        };
      }
      if (say) return { reply: say };
    } catch (_) { /* ليس JSON: نعامله كنص عادي */ }
  }
  return { reply: text };
}

function envNumber(env, name, fallback, min, max) {
  const raw = env[name];
  if (raw === undefined || raw === '') return fallback;
  const value = Number(raw);
  if (!Number.isFinite(value) || value < min || value > max) {
    throw new Error(`invalid ${name}: expected a number between ${min} and ${max}`);
  }
  return value;
}

function envUrl(env, name, fallback) {
  const raw = String(env[name] || fallback).replace(/\/+$/, '');
  let url;
  try { url = new URL(raw); } catch (_) { throw new Error(`invalid ${name}: expected a valid URL`); }
  const local = ['localhost', '127.0.0.1', '::1'].includes(url.hostname);
  if (url.protocol !== 'https:' && !(local && url.protocol === 'http:')) {
    throw new Error(`invalid ${name}: HTTPS is required except for localhost`);
  }
  return raw;
}

function loadConfig(env = process.env) {
  const groqKey = env.GROQ_API_KEY || '';
  const geminiKey = env.GEMINI_API_KEY || '';
  const provider = groqKey ? 'groq' : (geminiKey ? 'gemini' : 'anthropic');
  const byProvider = {
    groq: {
      apiKey: groqKey,
      model: env.GROQ_MODEL || 'openai/gpt-oss-120b',
      upstream: envUrl(env, 'GROQ_BASE_URL', 'https://api.groq.com/openai'),
    },
    gemini: {
      apiKey: geminiKey,
      model: env.GEMINI_MODEL || 'gemini-2.5-flash',
      upstream: envUrl(env, 'GEMINI_BASE_URL', 'https://generativelanguage.googleapis.com'),
    },
    anthropic: {
      apiKey: env.ANTHROPIC_API_KEY || '',
      model: env.ANTHROPIC_MODEL || 'claude-sonnet-5-5',
      upstream: envUrl(env, 'ANTHROPIC_BASE_URL', 'https://api.anthropic.com'),
    },
  };
  const production = env.NODE_ENV === 'production' || env.RENDER === 'true';
  const appToken = env.MOSAEDI_APP_TOKEN || '';
  if (production && !appToken) {
    throw new Error('MOSAEDI_APP_TOKEN is required in production');
  }
  const upstreamTimeoutMs = envNumber(env, 'UPSTREAM_TIMEOUT_MS', 25_000, 1_000, 60_000);
  const requestTimeoutMs = envNumber(env, 'REQUEST_TIMEOUT_MS', 55_000, 5_000, 110_000);
  if (requestTimeoutMs < upstreamTimeoutMs) {
    throw new Error('invalid REQUEST_TIMEOUT_MS: must be at least UPSTREAM_TIMEOUT_MS');
  }
  return {
    port: Math.trunc(envNumber(env, 'PORT', 8787, 1, 65_535)),
    provider,
    ...byProvider[provider],
    groqKey: groqKey,
    groqBase: envUrl(env, 'GROQ_BASE_URL', 'https://api.groq.com/openai'),
    sttModel: env.GROQ_STT_MODEL || 'whisper-large-v3',
    maxAudioBytes: Math.trunc(envNumber(env, 'MAX_AUDIO_BYTES', 4 * 1024 * 1024, 2_000, 20 * 1024 * 1024)),
    appToken,
    production,
    trustProxy: env.TRUST_PROXY === 'true' || env.RENDER === 'true',
    maxTokens: Math.trunc(envNumber(env, 'MAX_TOKENS', 700, 1, 4_000)),
    ratePerMinute: Math.trunc(envNumber(env, 'RATE_PER_MINUTE', 30, 1, 10_000)),
    upstreamTimeoutMs,
    requestTimeoutMs,
    maxBodyBytes: Math.trunc(envNumber(env, 'MAX_BODY_BYTES', 64 * 1024, 1_024, 1024 * 1024)),
  };
}

/** يتحقق من الرسائل الواردة ويُنظّفها. يعيد null إذا كانت غير صالحة. */
function sanitizeMessages(input) {
  if (!Array.isArray(input) || input.length === 0) return null;
  const out = [];
  for (const m of input.slice(-40)) {
    if (!m || (m.role !== 'user' && m.role !== 'assistant') || typeof m.content !== 'string') return null;
    const content = m.content.trim().slice(0, 4000);
    if (!content) continue;
    const last = out[out.length - 1];
    if (last && last.role === m.role) last.content += '\n' + content;
    else out.push({ role: m.role, content });
  }
  while (out.length && out[0].role !== 'user') out.shift();
  if (!out.length || out[out.length - 1].role !== 'user') return null;
  return out;
}

/** يبني الطلب حسب المزوّد. */
function buildRequest(cfg, messages, system = SYSTEM_PROMPT) {
  if (cfg.provider === 'groq') {
    const url = new URL(cfg.upstream + '/v1/chat/completions');
    const payload = JSON.stringify({
      model: cfg.model,
      // نماذج الاستدلال تستهلك جزءًا من الحد في التفكير، فنرفع الحد ونقلل جهد التفكير
      max_completion_tokens: cfg.maxTokens,
      reasoning_effort: 'low',
      messages: [{ role: 'system', content: system }].concat(messages),
    });
    return { url, payload, headers: { authorization: 'Bearer ' + cfg.apiKey } };
  }
  if (cfg.provider === 'gemini') {
    const url = new URL(cfg.upstream + '/v1beta/models/' + encodeURIComponent(cfg.model) + ':generateContent');
    const payload = JSON.stringify({
      systemInstruction: { parts: [{ text: system }] },
      contents: messages.map((m) => ({
        role: m.role === 'assistant' ? 'model' : 'user',
        parts: [{ text: m.content }],
      })),
      generationConfig: {
        maxOutputTokens: cfg.maxTokens,
        thinkingConfig: { thinkingBudget: 0 },
      },
    });
    return {
      url,
      payload,
      headers: { 'x-goog-api-key': cfg.apiKey },
    };
  }
  const url = new URL(cfg.upstream + '/v1/messages');
  const payload = JSON.stringify({
    model: cfg.model,
    max_tokens: cfg.maxTokens,
    system: system,
    messages,
  });
  return {
    url,
    payload,
    headers: { 'x-api-key': cfg.apiKey, 'anthropic-version': '2023-06-01' },
  };
}

/** يستخرج نص الرد حسب المزوّد. */
function extractReply(cfg, data) {
  if (cfg.provider === 'groq') {
    const msg = data.choices && data.choices[0] && data.choices[0].message;
    return ((msg && msg.content) || '').trim();
  }
  if (cfg.provider === 'gemini') {
    const parts = (data.candidates && data.candidates[0] && data.candidates[0].content && data.candidates[0].content.parts) || [];
    return parts.map((p) => p.text || '').join('').trim();
  }
  return (data.content || []).filter((b) => b.type === 'text').map((b) => b.text).join('').trim();
}

function callUpstream(cfg, messages, system = SYSTEM_PROMPT, timeoutMs = cfg.upstreamTimeoutMs) {
  return new Promise((resolve, reject) => {
    const { url, payload, headers } = buildRequest(cfg, messages, system);
    const lib = url.protocol === 'https:' ? https : http;
    const req = lib.request(url, {
      method: 'POST',
      timeout: Math.max(1, Math.min(cfg.upstreamTimeoutMs, timeoutMs)),
      headers: Object.assign({
        'content-type': 'application/json',
        'content-length': Buffer.byteLength(payload),
      }, headers),
    }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const text = Buffer.concat(chunks).toString('utf8');
        if (res.statusCode < 200 || res.statusCode >= 300) {
          const err = new Error('upstream status ' + res.statusCode + ' (' + cfg.provider + ')');
          err.upstreamStatus = res.statusCode;
          err.retryAfter = res.headers['retry-after'] || '';
          return reject(err);
        }
        try {
          const data = JSON.parse(text);
          const reply = extractReply(cfg, data);
          if (!reply) throw new Error('empty');
          resolve(reply);
        } catch (_) {
          reject(new Error('bad upstream body (' + cfg.provider + ')'));
        }
      });
    });
    req.on('timeout', () => req.destroy(Object.assign(new Error('upstream timeout'), { timeout: true })));
    req.on('error', reject);
    req.end(payload);
  });
}


function readBodyBuffer(req, limit) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) { reject(Object.assign(new Error('too large'), { status: 413 })); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function httpPost(urlStr, headers, body, timeoutMs) {
  return new Promise((resolve, reject) => {
    const url = new URL(urlStr);
    const lib = url.protocol === 'https:' ? https : http;
    const req = lib.request(url, {
      method: 'POST',
      timeout: timeoutMs,
      headers: Object.assign({ 'content-length': body.length }, headers),
    }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8'), retryAfter: res.headers['retry-after'] || '' }));
    });
    req.on('timeout', () => req.destroy(Object.assign(new Error('upstream timeout'), { timeout: true })));
    req.on('error', reject);
    req.end(body);
  });
}

function buildMultipart(fields, file) {
  const boundary = '----mosaedi' + crypto.randomBytes(12).toString('hex');
  const parts = [];
  for (const [k, v] of Object.entries(fields)) {
    parts.push(Buffer.from('--' + boundary + '\r\nContent-Disposition: form-data; name="' + k + '"\r\n\r\n' + v + '\r\n'));
  }
  parts.push(Buffer.from('--' + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="' + file.name + '"\r\nContent-Type: ' + file.type + '\r\n\r\n'));
  parts.push(file.data);
  parts.push(Buffer.from('\r\n--' + boundary + '--\r\n'));
  return { body: Buffer.concat(parts), contentType: 'multipart/form-data; boundary=' + boundary };
}

/** تحويل الكلام إلى نص عبر Groq (Whisper). مستقل عن مزوّد الدردشة. */
async function transcribe(cfg, audio, hint, timeoutMs = cfg.upstreamTimeoutMs, purpose = '') {
  const fields = { model: cfg.sttModel, language: 'ar', response_format: 'verbose_json', temperature: '0' };
  // التحقق من كلمة التنبيه: لا نحقن كلمات اللهجة/الأسماء، فهي تُنتج هلوسة تشبه الاسم من الضجيج
  const wakeOnly = purpose === 'wake';
  const prompt = wakeOnly ? '' : buildSttPrompt(hint);
  if (prompt) fields.prompt = prompt;
  const mp = buildMultipart(
    fields,
    { name: 'audio.wav', type: 'audio/wav', data: audio }
  );
  const r = await httpPost(
    cfg.groqBase + '/v1/audio/transcriptions',
    { authorization: 'Bearer ' + cfg.groqKey, 'content-type': mp.contentType },
    mp.body,
    Math.max(1, Math.min(cfg.upstreamTimeoutMs, timeoutMs))
  );
  if (r.status < 200 || r.status >= 300) {
    const err = new Error('stt upstream status ' + r.status);
    err.upstreamStatus = r.status;
    err.retryAfter = r.retryAfter || '';
    throw err;
  }
  let data;
  try { data = JSON.parse(r.text); } catch (_) { throw new Error('bad stt body'); }
  return cleanTranscript(data, prompt);
}

/**
 * يُسقط ما يهلوسه Whisper على الضجيج: مقاطع احتمال عدم الكلام فيها عالٍ،
 * أو ثقتها منخفضة جدًا، أو نصها مكرر بشدة، أو صدى للتلميح نفسه.
 * بدون مقاطع (استجابة قديمة) يعاد النص كما هو بعد فحص صدى التلميح.
 */
function cleanTranscript(data, prompt) {
  const segs = Array.isArray(data && data.segments) ? data.segments : null;
  let text;
  if (segs && segs.length) {
    const kept = segs.filter((sg) => {
      if (typeof sg.no_speech_prob === 'number' && sg.no_speech_prob > 0.6 &&
          (typeof sg.avg_logprob !== 'number' || sg.avg_logprob < -0.5)) return false;
      if (typeof sg.avg_logprob === 'number' && sg.avg_logprob < -1.4) return false;
      if (typeof sg.compression_ratio === 'number' && sg.compression_ratio > 2.6) return false;
      return true;
    });
    text = kept.map((sg) => String(sg.text || '').trim()).filter(Boolean).join(' ').trim();
  } else {
    text = String((data && data.text) || '').trim();
  }
  if (prompt && text) {
    const norm = (v) => v.replace(/[^\p{L}\p{N}]/gu, '');
    const t = norm(text);
    const pr = norm(prompt);
    // صدى التلميح كاملًا (أو أغلبه) ليس كلام مستخدم
    if (t.length >= 12 && pr.includes(t)) return '';
  }
  return text;
}

/** ينظّف تلميح التعرف على الكلام: حروف وأرقام ومسافات وفواصل فقط، وبطول محدود. */
function cleanHint(h) {
  if (typeof h !== 'string') return '';
  return h.replace(/[^\p{L}\p{N} ،,]/gu, ' ').replace(/\s+/g, ' ').trim().slice(0, 300);
}

const STT_DIALECT_HINT = 'دق لي، دق ليهو، اتصل، كلّم، رسل، رسل ليهو، شغّل، شغّل لي، وقّف، ألغي، خلاص، ما أبغى شي، ما أبي شي، ما عايز، ما داير، أيوه، لا، ياخ، شنو، وش، إيش، منو، عايز، داير، دايرني، أبغى، أبي، أديني، ودّيني، هسي، الحين، الساعة كم، كرر، فيديو، مكالمة فيديو، بوتيم، البوتيم، واتس، واتساب، واتساب بزنس، ايمو، إيمو، افتح لي';

/** يبني تلميح STT من كلمات اللهجة وأسماء جهات الاتصال، دون تسجيل الأسماء في أي سجل. */
function buildSttPrompt(hint) {
  const names = cleanHint(hint);
  return (names ? STT_DIALECT_HINT + '، ' + names : STT_DIALECT_HINT).slice(0, 450);
}

/**
 * يقرأ تلميح الأسماء من ترويسة X-Mosaedi-Hint (Base64 لنص UTF-8) فقط.
 * لا نقبل ?hint= حتى لا تصل الأسماء إلى سجلات الروابط والوسطاء.
 */
function decodeHintHeader(value) {
  if (typeof value !== 'string' || !value || value.length > 1200) return '';
  if (!/^[A-Za-z0-9+/=_-]+$/.test(value)) return '';
  try {
    const normalized = value.replace(/-/g, '+').replace(/_/g, '/');
    return cleanHint(Buffer.from(normalized, 'base64').toString('utf8'));
  } catch (_) {
    return '';
  }
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'content-length': Buffer.byteLength(body), 'cache-control': 'no-store', 'x-content-type-options': 'nosniff', 'referrer-policy': 'no-referrer' });
  res.end(body);
}

function tokenOk(cfg, req) {
  if (!cfg.appToken) return true;
  const m = /^Bearer (.+)$/.exec(req.headers['authorization'] || '');
  if (!m) return false;
  const a = Buffer.from(m[1]);
  const b = Buffer.from(cfg.appToken);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) { reject(Object.assign(new Error('too large'), { status: 413 })); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function clientIp(cfg, req) {
  if (cfg.trustProxy) {
    const forwarded = String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
    if (/^[0-9a-fA-F:.]{3,45}$/.test(forwarded)) return forwarded;
  }
  return req.socket.remoteAddress || 'unknown';
}

/**
 * مفتاح تحديد المعدل: بصمة التوكن (لا التوكن نفسه) + معرّف جهاز اختياري من التطبيق
 * أو عنوان العميل خلف وكيل Render. لا يُسجَّل المفتاح.
 */
function rateLimitKey(cfg, req) {
  const auth = /^Bearer (.+)$/.exec(req.headers.authorization || '');
  const tokenFingerprint = crypto.createHash('sha256').update(auth ? auth[1] : 'anonymous').digest('hex').slice(0, 16);
  const device = String(req.headers['x-mosaedi-device'] || '').trim();
  const devicePart = /^[A-Za-z0-9-]{8,64}$/.test(device) ? 'device:' + device : 'ip:' + clientIp(cfg, req);
  return tokenFingerprint + ':' + devicePart;
}

function createServer(cfg = loadConfig()) {
  const hits = new Map();
  const sweep = setInterval(() => {
    const now = Date.now();
    for (const [k, v] of hits) if (v.reset <= now) hits.delete(k);
  }, 60_000);
  sweep.unref();

  function limited(req, scope = 'default', maxPerMinute = cfg.ratePerMinute) {
    const baseKey = rateLimitKey(cfg, req);
    const key = scope === 'default' ? baseKey : baseKey + ':' + scope;
    const now = Date.now();
    let e = hits.get(key);
    if (!e || e.reset <= now) { e = { count: 0, reset: now + 60_000 }; hits.set(key, e); }
    e.count += 1;
    return e.count > maxPerMinute;
  }

  const server = http.createServer(async (req, res) => {
    try {
      const path = (req.url || '').split('?')[0];
      if (req.method === 'GET' && path === '/health') {
        // العامة ترى ok فقط؛ التفاصيل لمن يملك توكن التطبيق الصحيح.
        if (!cfg.appToken || !tokenOk(cfg, req)) return sendJson(res, 200, { ok: true });
        return sendJson(res, 200, { ok: true, aiConfigured: Boolean(cfg.apiKey), sttConfigured: Boolean(cfg.groqKey), provider: cfg.provider, model: cfg.model, tokenRequired: true });
      }
      if (req.method === 'POST' && path === '/v1/chat') {
        if (!tokenOk(cfg, req)) return sendJson(res, 401, { error: 'unauthorized' });
        if (limited(req)) return sendJson(res, 429, { error: 'rate_limited' });
        if (!cfg.apiKey) return sendJson(res, 503, { error: 'ai_not_configured' });
        let parsed;
        try { parsed = JSON.parse(await readBody(req, cfg.maxBodyBytes)); }
        catch (e) { return sendJson(res, e.status === 413 ? 413 : 400, { error: e.status === 413 ? 'too_large' : 'invalid_json' }); }
        const messages = sanitizeMessages(parsed && parsed.messages);
        if (!messages) return sendJson(res, 400, { error: 'invalid_messages' });
        try {
          // استدعاء مزوّد واحد فقط لكل رسالة: حدود Groq الحالية للنموذج
          // 10 طلبات/دقيقة و100/يوم و8K رمز/دقيقة، واستدعاءا نية+دردشة
          // كانا يستهلكان الحصة مرتين ويحوّلان 429 إلى فشل متكرر.
          const out = parseCombined(await callUpstream(cfg, messages.slice(-8), combinedPromptFor(parsed && parsed.assistantName), cfg.requestTimeoutMs));
          return sendJson(res, 200, out);
        } catch (e) {
          if (e.timeout) return sendJson(res, 504, { error: 'upstream_timeout' });
          console.error('[upstream]', e.message); // لا نطبع المفتاح ولا نصوص المستخدم
          if (e.upstreamStatus === 429) {
            if (e.retryAfter) res.setHeader('retry-after', String(e.retryAfter).slice(0, 32));
            return sendJson(res, 429, { error: 'rate_limited' });
          }
          if (e.upstreamStatus === 401 || e.upstreamStatus === 403) return sendJson(res, 503, { error: 'provider_auth_error' });
          if (e.upstreamStatus === 404) return sendJson(res, 503, { error: 'provider_model_unavailable' });
          return sendJson(res, 502, { error: 'upstream_error' });
        }
      }
      if (req.method === 'POST' && path === '/v1/transcribe') {
        if (!tokenOk(cfg, req)) return sendJson(res, 401, { error: 'unauthorized' });
        const purpose = String(req.headers['x-mosaedi-purpose'] || '').trim().toLowerCase().slice(0, 16);
        const isWake = purpose === 'wake';
        if (limited(req, isWake ? 'wake' : 'default', isWake ? Math.min(cfg.ratePerMinute, 12) : cfg.ratePerMinute)) {
          return sendJson(res, 429, { error: 'rate_limited' });
        }
        if (!cfg.groqKey) return sendJson(res, 503, { error: 'stt_not_configured' });
        let audio;
        try { audio = await readBodyBuffer(req, cfg.maxAudioBytes); }
        catch (e) { return sendJson(res, e.status === 413 ? 413 : 400, { error: e.status === 413 ? 'too_large' : 'invalid_audio' }); }
        if (audio.length < 2000) return sendJson(res, 400, { error: 'invalid_audio' });
        try {
          const hint = decodeHintHeader(req.headers['x-mosaedi-hint']);
          return sendJson(res, 200, { text: await transcribe(cfg, audio, hint, cfg.requestTimeoutMs, purpose) });
        } catch (e) {
          if (e.timeout) return sendJson(res, 504, { error: 'upstream_timeout' });
          console.error('[stt]', e.message);
          if (e.upstreamStatus === 429) {
            if (e.retryAfter) res.setHeader('retry-after', String(e.retryAfter).slice(0, 32));
            return sendJson(res, 429, { error: 'rate_limited' });
          }
          if (e.upstreamStatus === 401 || e.upstreamStatus === 403) return sendJson(res, 503, { error: 'provider_auth_error' });
          return sendJson(res, 502, { error: 'upstream_error' });
        }
      }
      return sendJson(res, 404, { error: 'not_found' });
    } catch (e) {
      console.error('[server]', e.message);
      if (!res.headersSent) sendJson(res, 500, { error: 'internal_error' });
    }
  });
  server.on('close', () => clearInterval(sweep));
  return server;
}

module.exports = { createServer, loadConfig, sanitizeMessages, parseModelOutput, parseIntent, parseCombined, combinedPromptFor, systemPromptFor, cleanHint, buildSttPrompt, cleanTranscript, decodeHintHeader, rateLimitKey, SYSTEM_PROMPT, INTENT_PROMPT };

if (require.main === module) {
  const cfg = loadConfig();
  if (!cfg.apiKey) console.warn('تحذير: لا يوجد GROQ_API_KEY ولا GEMINI_API_KEY ولا ANTHROPIC_API_KEY — سيرد /v1/chat بالخطأ 503 حتى يُضبط أحدها.');
  if (!cfg.appToken) console.warn('تحذير: MOSAEDI_APP_TOKEN غير مضبوط — وضع تطوير فقط؛ الإنتاج يرفض الإقلاع بدونه.');
  createServer(cfg).listen(cfg.port, () => console.log('Mosaedi backend (' + cfg.provider + ') listening on :' + cfg.port));
}
