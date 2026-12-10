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
  '- open_app: فتح تطبيق مثل إيمو أو تيليجرام أو سناب (app).',
  '- play_media: تشغيل أغنية أو قرآن أو مقطع أو بحث في يوتيوب (text هو اسم الأغنية أو المطرب أو موضوع البحث).',
  '- none: أي شيء آخر (أسئلة، دردشة، شكر...).',
  'contact هو الاسم أو الرقم كما نطقه المستخدم دون تغيير. text هو نص الرسالة فقط بصياغة سليمة ومهذبة دون إضافة ما لم يُطلب.',
  'إذا نقص اسم الشخص أو نص الرسالة أو اسم الأغنية فاترك الحقل فارغًا مع بقاء intent كما هو، والتطبيق سيسأل المستخدم.',
  'إذا طلب المستخدم الاتصال أو الرسالة عبر تطبيق غير واتساب (مثل إيمو) فاستخدم open_app مع اسم التطبيق.',
  'say جملة عربية قصيرة تلخص ما فهمته.',
  'أمثلة:',
  'المستخدم: اتصل بأمي ← {"intent":"call","contact":"أمي","text":"","app":"","say":"سأتصل بأمك"}',
  'المستخدم: اتصلي على خالد ← {"intent":"call","contact":"خالد","text":"","app":"","say":"سأتصل بخالد"}',
  'المستخدم: أرسل لخالد على واتساب أنني وصلت ← {"intent":"whatsapp_message","contact":"خالد","text":"وصلت","app":"","say":"سأرسل لخالد"}',
  'المستخدم: أرسل رسالة لأحمد ← {"intent":"sms","contact":"أحمد","text":"","app":"","say":"ماذا أكتب لأحمد؟"}',
  'المستخدم: شغل لي أغنية لأم كلثوم ← {"intent":"play_media","contact":"","text":"أم كلثوم","app":"","say":"سأشغل أم كلثوم"}',
  'المستخدم: افتح إيمو ← {"intent":"open_app","contact":"","text":"","app":"إيمو","say":"سأفتح إيمو"}',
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

const ACTION_TYPES = new Set(['call', 'sms', 'whatsapp_message', 'whatsapp_call', 'open_app', 'play_media']);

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

function loadConfig(env = process.env) {
  const groqKey = env.GROQ_API_KEY || '';
  const geminiKey = env.GEMINI_API_KEY || '';
  const provider = groqKey ? 'groq' : (geminiKey ? 'gemini' : 'anthropic');
  const byProvider = {
    groq: {
      apiKey: groqKey,
      model: env.GROQ_MODEL || 'openai/gpt-oss-120b',
      upstream: (env.GROQ_BASE_URL || 'https://api.groq.com/openai').replace(/\/+$/, ''),
    },
    gemini: {
      apiKey: geminiKey,
      model: env.GEMINI_MODEL || 'gemini-2.5-flash',
      upstream: (env.GEMINI_BASE_URL || 'https://generativelanguage.googleapis.com').replace(/\/+$/, ''),
    },
    anthropic: {
      apiKey: env.ANTHROPIC_API_KEY || '',
      model: env.ANTHROPIC_MODEL || 'claude-sonnet-5-5',
      upstream: (env.ANTHROPIC_BASE_URL || 'https://api.anthropic.com').replace(/\/+$/, ''),
    },
  };
  return {
    port: Number(env.PORT || 8787),
    provider,
    ...byProvider[provider],
    groqKey: groqKey,
    groqBase: (env.GROQ_BASE_URL || 'https://api.groq.com/openai').replace(/\/+$/, ''),
    sttModel: env.GROQ_STT_MODEL || 'whisper-large-v3',
    maxAudioBytes: Number(env.MAX_AUDIO_BYTES || 4 * 1024 * 1024),
    appToken: env.MOSAEDI_APP_TOKEN || '',
    maxTokens: Number(env.MAX_TOKENS || 700),
    ratePerMinute: Number(env.RATE_PER_MINUTE || 30),
    upstreamTimeoutMs: Number(env.UPSTREAM_TIMEOUT_MS || 45000),
    maxBodyBytes: 64 * 1024,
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
      max_completion_tokens: cfg.maxTokens * 3,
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

function callUpstream(cfg, messages, system = SYSTEM_PROMPT) {
  return new Promise((resolve, reject) => {
    const { url, payload, headers } = buildRequest(cfg, messages, system);
    const lib = url.protocol === 'https:' ? https : http;
    const req = lib.request(url, {
      method: 'POST',
      timeout: cfg.upstreamTimeoutMs,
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
      res.on('end', () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8') }));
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
async function transcribe(cfg, audio, hint) {
  const fields = { model: cfg.sttModel, language: 'ar', response_format: 'json', temperature: '0' };
  // تلميح قصير (أسماء وكلمات أوامر) يحسّن دقة كتابة الأسماء العربية
  if (hint) fields.prompt = hint;
  const mp = buildMultipart(
    fields,
    { name: 'audio.wav', type: 'audio/wav', data: audio }
  );
  const r = await httpPost(
    cfg.groqBase + '/v1/audio/transcriptions',
    { authorization: 'Bearer ' + cfg.groqKey, 'content-type': mp.contentType },
    mp.body,
    cfg.upstreamTimeoutMs
  );
  if (r.status < 200 || r.status >= 300) {
    const err = new Error('stt upstream status ' + r.status);
    err.upstreamStatus = r.status;
    throw err;
  }
  let data;
  try { data = JSON.parse(r.text); } catch (_) { throw new Error('bad stt body'); }
  return String(data.text || '').trim();
}

/** ينظّف تلميح التعرف على الكلام: حروف وأرقام ومسافات وفواصل فقط، وبطول محدود. */
function cleanHint(h) {
  if (typeof h !== 'string') return '';
  return h.replace(/[^\p{L}\p{N} ،,]/gu, ' ').replace(/\s+/g, ' ').trim().slice(0, 300);
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'content-length': Buffer.byteLength(body), 'cache-control': 'no-store' });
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

function createServer(cfg = loadConfig()) {
  const hits = new Map();
  const sweep = setInterval(() => {
    const now = Date.now();
    for (const [k, v] of hits) if (v.reset <= now) hits.delete(k);
  }, 60_000);
  sweep.unref();

  function limited(req) {
    const ip = req.socket.remoteAddress || 'unknown';
    const now = Date.now();
    let e = hits.get(ip);
    if (!e || e.reset <= now) { e = { count: 0, reset: now + 60_000 }; hits.set(ip, e); }
    e.count += 1;
    return e.count > cfg.ratePerMinute;
  }

  const server = http.createServer(async (req, res) => {
    try {
      const path = (req.url || '').split('?')[0];
      if (req.method === 'GET' && path === '/health') {
        return sendJson(res, 200, { ok: true, aiConfigured: Boolean(cfg.apiKey), sttConfigured: Boolean(cfg.groqKey), provider: cfg.provider, model: cfg.model, tokenRequired: Boolean(cfg.appToken) });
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
          // المرحلة 1: استخراج النية (اتصال/رسالة/تشغيل/فتح تطبيق). فشلها لا يمنع الدردشة العادية.
          let intent = null;
          try {
            intent = parseIntent(await callUpstream(cfg, messages.slice(-6), INTENT_PROMPT));
          } catch (e) {
            if (e.timeout) throw e;
            console.error('[intent]', e.message);
          }
          if (intent) return sendJson(res, 200, intent);
          // المرحلة 2: دردشة عادية
          const out = parseModelOutput(await callUpstream(cfg, messages, systemPromptFor(parsed && parsed.assistantName)));
          return sendJson(res, 200, out);
        } catch (e) {
          if (e.timeout) return sendJson(res, 504, { error: 'upstream_timeout' });
          console.error('[upstream]', e.message); // لا نطبع المفتاح ولا نصوص المستخدم
          return sendJson(res, 502, { error: 'upstream_error' });
        }
      }
      if (req.method === 'POST' && path === '/v1/transcribe') {
        if (!tokenOk(cfg, req)) return sendJson(res, 401, { error: 'unauthorized' });
        if (limited(req)) return sendJson(res, 429, { error: 'rate_limited' });
        if (!cfg.groqKey) return sendJson(res, 503, { error: 'stt_not_configured' });
        let audio;
        try { audio = await readBodyBuffer(req, cfg.maxAudioBytes); }
        catch (e) { return sendJson(res, e.status === 413 ? 413 : 400, { error: e.status === 413 ? 'too_large' : 'invalid_audio' }); }
        if (audio.length < 2000) return sendJson(res, 400, { error: 'invalid_audio' });
        try {
          const hint = cleanHint(new URL(req.url, 'http://x').searchParams.get('hint'));
          return sendJson(res, 200, { text: await transcribe(cfg, audio, hint) });
        } catch (e) {
          if (e.timeout) return sendJson(res, 504, { error: 'upstream_timeout' });
          console.error('[stt]', e.message);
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

module.exports = { createServer, loadConfig, sanitizeMessages, parseModelOutput, parseIntent, systemPromptFor, cleanHint, SYSTEM_PROMPT, INTENT_PROMPT };

if (require.main === module) {
  const cfg = loadConfig();
  if (!cfg.apiKey) console.warn('تحذير: لا يوجد GROQ_API_KEY ولا GEMINI_API_KEY ولا ANTHROPIC_API_KEY — سيرد /v1/chat بالخطأ 503 حتى يُضبط أحدها.');
  if (!cfg.appToken) console.warn('تحذير: MOSAEDI_APP_TOKEN غير مضبوط — أي شخص يعرف العنوان يستطيع استهلاك رصيدك.');
  createServer(cfg).listen(cfg.port, () => console.log('Mosaedi backend (' + cfg.provider + ') listening on :' + cfg.port));
}
