/**
 * JungleMan — Telegram sales bot, running on a Cloudflare Worker (free plan).
 *
 * What it does
 *   1. shows the plans, takes card-to-card payment, asks for the receipt
 *   2. sends the order to YOU (the seller) with ✅ / ❌ buttons
 *   3. on ✅ it mints a code, stores it in KV (private) and rewrites
 *      users.json in your public repo with SHA-256 hashes only
 *   4. hands the code to the buyer with 4 simple steps
 *   5. /renew extends the same code, /ban kills it instantly
 *
 * Bindings / variables (Workers → Settings → Variables)
 *   KV namespace   DB               (required)
 *   Secret  BOT_TOKEN              from @BotFather
 *   Secret  ADMIN_ID               your numeric Telegram id
 *   Secret  WEBHOOK_SECRET         any random string (also used by /init)
 *   Secret  GH_TOKEN               GitHub fine-grained PAT, Contents: read & write
 *   Var     GH_REPO                biologyism/myvpn
 *   Var     GH_PATH                users.json
 *   Var     CARD                   6037-XXXX-XXXX-XXXX
 *   Var     CARD_NAME              owner name on the card
 *   Var     PANEL_PASS             password for /export and /import
 *   Var     PRICES (optional)      {"30":250000,...} — otherwise the defaults
 *
 * Worker routes
 *   GET  /            health text
 *   GET  /ping        {"pong":true} — the reachability test
 *   GET  /init?secret=WEBHOOK_SECRET   registers the webhook, prints the result
 *   POST /tg          Telegram webhook (checks X-Telegram-Bot-Api-Secret-Token)
 *
 *   HARD LAYER (the app talks to these two, nothing else)
 *   POST /ingest      the collector uploads the tested list here (x-ingest-secret)
 *                     → KV only. Nothing plaintext is ever published on GitHub.
 *   GET  /check?code= → {state:"ok"|"revoked"|"expired"|"unknown", exp}
 *   GET  /sub?code=   → the config list, plain text, only for a live code
 */

const API = 'https://api.telegram.org/bot';

export const DAYS = [1, 5, 10, 15, 20, 30, 60, 90, 120, 180, 365];
const ALPHA = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';         // no 0/O/1/I

const DEFAULT_PRICES = {
  '1': 20000, '5': 60000, '10': 100000, '15': 140000, '20': 170000,
  '30': 250000, '60': 450000, '90': 600000, '120': 750000, '180': 1000000, '365': 1700000,
};

/** the owner's own key — always kept, never published away, never bannable */
const OWNER = {
  code: 'JM-MYFH-CBQ9-LSLY',
  h: '42d83d9055bf9cc1f0473941263695f105de733ded1321d3a233b4fe2708f472',
  exp: '2099-12-31',
  name: 'owner',
};

// ---------------------------------------------------------------- helpers
const jr = (o, status = 200) => new Response(JSON.stringify(o), {
  status, headers: { 'content-type': 'application/json; charset=utf-8' },
});
/** Telegram renders mixed Persian/Latin lines from the left, which looks broken.
 *  Prefixing every line with a RIGHT-TO-LEFT MARK keeps the whole bubble tidy. */
const RLM = '\u200F';
export function rtl(text) {
  return String(text == null ? '' : text)
    .split('\n')
    .map((line) => (line.trim() ? RLM + line.replace(/^\u200F+/, '') : line))
    .join('\n');
}
const esc = (s) => String(s == null ? '' : s)
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

export function todayNoon() {
  const d = new Date();
  return new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), 12));
}
export const iso = (d) => d.toISOString().slice(0, 10);
export function addDaysIso(days, fromIso) {
  const d = fromIso ? new Date(fromIso + 'T12:00:00Z') : todayNoon();
  d.setUTCDate(d.getUTCDate() + Number(days || 0));
  return iso(d);
}
export function daysLeft(expIso) {
  if (!expIso) return null;
  const t = new Date(String(expIso) + 'T12:00:00Z').getTime();
  if (isNaN(t)) return null;
  return Math.round((t - todayNoon().getTime()) / 86400000);
}
export async function sha256(str) {
  const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(str));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, '0')).join('');
}
export function faNum(n) {
  return String(n).replace(/[0-9]/g, (d) => '۰۱۲۳۴۵۶۷۸۹'[+d]);
}
const money = (n) => faNum(Number(n || 0).toLocaleString('en-US').replace(/,/g, '٬')) + ' تومان';

function b64utf8(s) {
  const bytes = new TextEncoder().encode(s);
  let bin = '';
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin);
}

function randStr(n) {
  const buf = new Uint8Array(n);
  crypto.getRandomValues(buf);
  let out = '';
  for (let i = 0; i < n; i++) out += ALPHA[buf[i] % ALPHA.length];
  return out;
}
export const newCode = () => 'JM-' + randStr(4) + '-' + randStr(4) + '-' + randStr(4);

// ---------------------------------------------------------------- storage
async function getJSON(env, key, dflt) {
  const raw = await env.DB.get(key);
  if (!raw) return dflt;
  try { return JSON.parse(raw); } catch { return dflt; }
}
const putJSON = (env, key, val) => env.DB.put(key, JSON.stringify(val));

async function listKeys(env, prefix) {
  const out = [];
  let cursor;
  for (let i = 0; i < 20; i++) {
    const page = await env.DB.list({ prefix, cursor, limit: 1000 });
    out.push(...page.keys.map((k) => k.name));
    if (page.list_complete || !page.cursor) break;   // no cursor = nothing left
    cursor = page.cursor;
  }
  return out;
}
const custKey = (h) => 'c:' + h;

async function allCustomers(env) {
  const keys = await listKeys(env, 'c:');
  const rows = [];
  for (const k of keys) {
    const c = await getJSON(env, k, null);
    if (c) rows.push(c);
  }
  return rows;
}

/** first-run defaults + the owner key (so publishing never locks you out) */
export async function ensureInit(env) {
  let cfg = await getJSON(env, 'cfg', null);
  if (!cfg) {
    cfg = {
      prices: DEFAULT_PRICES,
      card: env.CARD || '6037-0000-0000-0000',
      cardName: env.CARD_NAME || 'JungleMan',
      botOn: true,
    };
    await putJSON(env, 'cfg', cfg);
  }
  const owner = await getJSON(env, custKey(OWNER.h), null);
  if (!owner) {
    await putJSON(env, custKey(OWNER.h), {
      h: OWNER.h, code: OWNER.code, exp: OWNER.exp, active: true,
      name: OWNER.name, locked: true, created: iso(todayNoon()), price: 0, tg: '',
    });
  }
  return cfg;
}

// ---------------------------------------------------------------- codes
export function normalizeCode(input) {
  const raw = String(input || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
  const body = raw.startsWith('JM') ? raw.slice(2) : raw;
  if (body.length >= 12) return 'JM-' + body.slice(0, 4) + '-' + body.slice(4, 8) + '-' + body.slice(8, 12);
  if (body.length === 8) return 'JM-' + body.slice(0, 4) + '-' + body.slice(4);
  return '';
}

/** the single gate: every request for configs goes through here */
export async function lookup(env, rawCode) {
  const code = normalizeCode(rawCode);
  if (!code) return { state: 'unknown' };
  const h = await sha256(code);
  const c = await getJSON(env, custKey(h), null);
  if (!c) return { state: 'unknown' };                       // never issued
  if (c.active === false) return { state: 'revoked', exp: c.exp || '' };
  const left = daysLeft(c.exp);
  if (left !== null && left < 0) return { state: 'expired', exp: c.exp };
  return { state: 'ok', exp: c.exp || '', name: c.name || '', left };
}

// ---------------------------------------------------------------- telegram
async function tg(env, method, payload) {
  const r = await fetch(`${API}${env.BOT_TOKEN}/${method}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(payload),
  });
  let j = {};
  try { j = await r.json(); } catch { j = { ok: false }; }
  if (!j.ok) console.log('tg', method, JSON.stringify(j).slice(0, 300));
  return j;
}
const say = (env, chat, text, kb) =>
  tg(env, 'sendMessage', {
    chat_id: chat, text: rtl(text), parse_mode: 'HTML', disable_web_page_preview: true,
    ...(kb ? { reply_markup: { inline_keyboard: kb } } : {}),
  });
const edit = (env, chat, msgId, text, kb) =>
  tg(env, 'editMessageText', {
    chat_id: chat, message_id: msgId, text: rtl(text), parse_mode: 'HTML',
    disable_web_page_preview: true,
    ...(kb ? { reply_markup: { inline_keyboard: kb } } : {}),
  });
const answerCb = (env, id, text) =>
  tg(env, 'answerCallbackQuery', { callback_query_id: id, ...(text ? { text } : {}) });

// ---------------------------------------------------------------- github
export function usersJsonFrom(customers) {
  const lines = customers.map((c) => {
    const active = c.active !== false && (daysLeft(c.exp) ?? 0) >= 0;
    return '  { "h": "' + c.h + '", "exp": "' + c.exp + '", "active": ' + active +
      ', "name": ' + JSON.stringify(String(c.name || '').slice(0, 24)) + ' }';
  });
  return '{\n "keys_enforced": true,\n "keys": [\n' + lines.join(',\n') + '\n ]\n}\n';
}

/** Rewrites users.json in the public repo — hashes only, never a real code. */
export async function publish(env) {
  if (!env.GH_TOKEN || !env.GH_REPO) return { ok: false, why: 'GH_TOKEN/GH_REPO missing' };
  const customers = await allCustomers(env);
  const body = usersJsonFrom(customers);
  const url = `https://api.github.com/repos/${env.GH_REPO}/contents/${env.GH_PATH || 'users.json'}`;
  const headers = {
    authorization: `Bearer ${env.GH_TOKEN}`,
    accept: 'application/vnd.github+json',
    'user-agent': 'jungleman-bot',
    'content-type': 'application/json',
  };
  let sha;
  const g = await fetch(url, { headers });
  if (g.ok) { const j = await g.json(); sha = j.sha; }
  const payload = {
    message: `bot: ${customers.length} keys`,
    content: b64utf8(body),
    ...(sha ? { sha } : {}),
  };
  const put = await fetch(url, { method: 'PUT', headers, body: JSON.stringify(payload) });
  if (!put.ok) return { ok: false, why: `github ${put.status}: ${(await put.text()).slice(0, 200)}` };
  const after = await fetch(url, { headers });
  let shaNew = '';
  if (after.ok) shaNew = (await after.json()).sha || '';
  return { ok: true, count: customers.length, sha: shaNew, body };
}

// ---------------------------------------------------------------- messages
const KB = {
  menu: () => [[
    { text: RLM + '🛒 خرید اشتراک', callback_data: 'm:buy' },
    { text: RLM + '🎫 اشتراک من', callback_data: 'm:status' },
  ], [
    { text: RLM + '♻️ تمدید', callback_data: 'm:renew' },
    { text: RLM + '📥 دانلود اپلیکیشن', callback_data: 'm:apk' },
  ], [
    { text: RLM + '🎬 راهنمای تصویری', callback_data: 'm:guide' },
    { text: RLM + '❓ راهنما', callback_data: 'm:help' },
  ]],
};

const HELP = `<b>راهنمای کوتاه</b>

<b>۱.</b> «🛒 خرید اشتراک» را بزن و مدت را انتخاب کن.
<b>۲.</b> مبلغ را کارت‌به‌کارت کن و <b>عکس رسید</b> را همین‌جا بفرست.
<b>۳.</b> بعد از تأیید، کد اشتراکت می‌آید.
<b>۴.</b> اپ را از دکمهٔ «📥 دانلود اپلیکیشن» بگیر و نصب کن.
<b>۵.</b> اپ را باز کن، کد را در کادر <b>کد اشتراک</b> بچسبان، «ذخیره و بررسی کد» را بزن،
بعد دکمهٔ گرد <b>CONNECT</b> را بزن. تمام.

<b>تمدید:</b> «♻️ تمدید»؛ همان کد جلو می‌رود و لازم نیست چیزی را عوض کنی.
<b>وضعیت:</b> «🎫 اشتراک من».
<b>تصویری:</b> «🎬 راهنمای تصویری» پنج عکس ساده است.

<b>یادت باشد:</b> این سرویس برای کارهای حساس نیست. بانک، ایمیل اصلی و حساب‌های مهم را
با هیچ فیلترشکنی باز نکن. مسئولیت استفاده و رعایت قوانین محلی با خودت است.`;

function planRows(cfg, kind) {
  const rows = [];
  for (let i = 0; i < DAYS.length; i += 3) {
    rows.push(DAYS.slice(i, i + 3).map((d) => ({
      text: `${faNum(d)} روز · ${money(cfg.prices[String(d)] ?? DEFAULT_PRICES[String(d)])}`,
      callback_data: `b:${kind}:${d}`,
    })));
  }
  return rows;
}

function codeMessage(c, intro) {
  const left = daysLeft(c.exp);
  return `${intro}

🎫 <b>کد اشتراک:</b> <code>${c.code}</code>
📅 <b>اعتبار تا:</b> ${c.exp}${left === null ? '' : ' — ' + faNum(left) + ' روز'}

<b>سه قدم تا اتصال</b>
۱. اپ را نصب کن: /apk
۲. اپ را باز کن ← کادر «کد اشتراک» ← همین کد را بچسبان ← «ذخیره و بررسی کد»
۳. دکمهٔ گرد <b>CONNECT</b> را بزن.

گیر کردی؟ /guide پنج عکس ساده دارد.
هر وقت تمام شد همین‌جا «♻️ تمدید» را بزن؛ کد عوض نمی‌شود.`;
}

// ---------------------------------------------------------------- customer flow
async function startBuy(env, cfg, chat, msgId, kind) {
  const rows = planRows(cfg, kind);
  if (kind === 'renew') {
    const mine = await getJSON(env, 'tg:' + chat, []);
    if (!mine.length) {
      await say(env, chat, 'اول باید یک اشتراک داشته باشی. «🛒 خرید اشتراک» را بزن.', KB.menu());
      return;
    }
  }
  const text = kind === 'renew'
    ? '♻️ <b>تمدید اشتراک</b>\nچند روز به اشتراکت اضافه شود؟ کدت عوض نمی‌شود، فقط تاریخ جلو می‌رود.'
    : '🛒 <b>خرید اشتراک</b>\nمدت را انتخاب کن:';
  if (msgId) await edit(env, chat, msgId, text, rows);
  else await say(env, chat, text, rows);
}

async function askName(env, chat, kind, days) {
  await putJSON(env, 's:' + chat, { step: 'name', kind, days });
  const price = await planPrice(env, days);
  await say(env, chat,
    `<b>${faNum(days)} روز</b> — ${money(price)}\n\n` +
    'یک <b>نام کاربری</b> برای خودت بنویس (فقط اسم؛ شمارهٔ تماس لازم نیست).', null);
}

async function planPrice(env, days) {
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });
  return (cfg.prices && cfg.prices[String(days)]) ?? DEFAULT_PRICES[String(days)] ?? 0;
}

async function createOrder(env, chat, from, name, kind, days) {
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });
  const price = (cfg.prices && cfg.prices[String(days)]) ?? DEFAULT_PRICES[String(days)] ?? 0;
  const id = 'o' + Date.now().toString(36) + randStr(3).toLowerCase();
  const order = {
    id, tg: String(chat), uname: from.username || '', name: String(name).slice(0, 40),
    days: Number(days), price, kind, status: 'await_receipt', ts: Date.now(),
  };
  await putJSON(env, 'o:' + id, order);
  await putJSON(env, 's:' + chat, { step: 'receipt', order: id });
  await say(env, chat,
    '<b>پرداخت</b>\n\n' +
    `مبلغ: <b>${money(price)}</b>\n` +
    `کارت: <code>${cfg.card || '—'}</code>\n` +
    `به نام: <b>${esc(cfg.cardName || '')}</b>\n\n` +
    'پس از واریز، <b>عکس رسید</b> را همین‌جا بفرست؛ یا ۴ رقم آخر کارت و ساعت واریز را بنویس.\n' +
    `شمارهٔ سفارش: <code>${id}</code>`, null);
  return order;
}

async function customerStatus(env, chat) {
  const mine = await getJSON(env, 'tg:' + chat, []);
  if (!mine.length) {
    await say(env, chat, 'هنوز اشتراکی نداری. «🛒 خرید اشتراک» را بزن.', KB.menu());
    return;
  }
  const parts = ['🎫 <b>اشتراک‌های تو</b>', ''];
  for (const h of mine) {
    const c = await getJSON(env, custKey(h), null);
    if (!c) continue;
    const left = daysLeft(c.exp);
    const st = c.active === false ? '⛔️ باطل' : (left < 0 ? '⌛️ تمام شده' : '✅ فعال');
    parts.push(`<code>${c.code}</code>\n${st} — تا <b>${c.exp}</b>` +
      (left >= 0 && c.active !== false ? ` (${faNum(left)} روز)` : ''));
  }
  await say(env, chat, parts.join('\n'), KB.menu());
}

// ---------------------------------------------------------------- apk + guide
const guideBase = (env) =>
  env.GUIDE_BASE || `https://raw.githubusercontent.com/${env.GH_REPO}/main/bot/guide`;

/** five plain pictures; the wording travels in the captions so nothing is baked
 *  into an image and every line stays right-to-left and editable. */
const GUIDE_STEPS = [
  {
    file: 'step1.png',
    cap: '<b>قدم ۱ — نصب</b>\n' +
      'فایل اپ را از دکمهٔ «📥 دانلود اپلیکیشن» بگیر، بازش کن و «نصب» را بزن.\n' +
      'اگر گوشی پرسید «نصب از منبع ناشناس»، اجازه بده.',
  },
  {
    file: 'step2.png',
    cap: '<b>قدم ۲ — باز کردن اپ</b>\n' +
      'اپ را باز کن. کادر کد همین صفحهٔ اول است؛ لازم نیست دنبال منو بگردی.',
  },
  {
    file: 'step3.png',
    cap: '<b>قدم ۳ — زدن کد</b>\n' +
      'کد اشتراکت را در کادر بچسبان و «ذخیره و بررسی کد» را بزن.\n' +
      'اگر نوشت «کد فعال نیست»، یعنی هنوز پرداخت تأیید نشده.',
  },
  {
    file: 'step4.png',
    cap: '<b>قدم ۴ — اتصال</b>\n' +
      'دکمهٔ گرد <b>CONNECT</b> را بزن. گوشی یک پیام VPN نشان می‌دهد؛ <b>OK</b> بزن.',
  },
  {
    file: 'step5.png',
    cap: '<b>قدم ۵ — تمام</b>\n' +
      'بالای صفحه می‌نویسد <b>ONLINE ✓</b> و دکمه به DISCONNECT تغییر می‌کند.\n' +
      'برای قطع، همان دکمه را بزن.',
  },
];

async function sendApk(env, chat) {
  const id = await env.DB.get('apk:file');
  if (!id) {
    await say(env, chat, 'فایل اپ همین حالا آماده نیست. چند دقیقهٔ دیگر دوباره /apk را بزن.', null);
    return;
  }
  await tg(env, 'sendDocument', {
    chat_id: chat,
    document: id,
    caption: rtl('<b>اپلیکیشن جنگل‌من</b>\n' +
      'فایل را باز کن و «نصب» را بزن؛ روی نسخهٔ قبلی نصب می‌شود و لازم نیست حذف کنی.\n' +
      'بعد از نصب: /guide'),
  });
}

async function sendGuide(env, chat) {
  for (let i = 0; i < GUIDE_STEPS.length; i++) {
    const step = GUIDE_STEPS[i];
    const n = i + 1;
    const cached = await env.DB.get('g:' + n);
    const payload = { chat_id: chat, caption: rtl(step.cap), parse_mode: 'HTML' };
    const r = cached
      ? await tg(env, 'sendPhoto', Object.assign({ photo: cached }, payload))
      : await tg(env, 'sendPhoto', Object.assign({ photo: guideBase(env) + '/' + step.file }, payload));
    if (!cached && r.ok && r.result && Array.isArray(r.result.photo) && r.result.photo.length) {
      await env.DB.put('g:' + n, r.result.photo[r.result.photo.length - 1].file_id);
    }
  }
  await say(env, chat, 'همین پنج قدم کافی است. اگر جایی گیر کردی، همین‌جا بنویس 👇', KB.menu());
}

// ---------------------------------------------------------------- admin side
async function notifyAdmin(env, order, fileId, note) {
  if (!env.ADMIN_ID) return;
  const cfg = await getJSON(env, 'cfg', {});
  const head = order.kind === 'renew' ? '♻️ <b>سفارش تمدید</b>' : '🛒 <b>سفارش تازه</b>';
  const body = `${head}

شماره: <code>${order.id}</code>
اسم: <b>${esc(order.name)}</b>
یوزر: @${esc(order.uname || '—')} (id <code>${order.tg}</code>)
مدت: <b>${faNum(order.days)} روز</b> — مبلغ: <b>${money(order.price)}</b>
کارت مقصد: <code>${esc(cfg.card || '—')}</code>${note ? '\nیادداشت: ' + esc(note) : ''}`;
  const kb = [[
    { text: '✅ تأیید و ساخت کد', callback_data: 'ap:' + order.id },
    { text: '❌ رد', callback_data: 'rj:' + order.id },
  ]];
  if (fileId) {
    await tg(env, 'sendPhoto', {
      chat_id: env.ADMIN_ID, photo: fileId, caption: body, parse_mode: 'HTML',
      reply_markup: { inline_keyboard: kb },
    });
  } else {
    await say(env, env.ADMIN_ID, body, kb);
  }
}

async function approveOrder(env, order) {
  let customer;
  if (order.kind === 'renew' && order.code) {
    const h = await sha256(order.code);
    customer = await getJSON(env, custKey(h), null);
    if (!customer) return { ok: false, why: 'این کد پیدا نشد.' };
    const base = (daysLeft(customer.exp) ?? -1) > 0 ? customer.exp : iso(todayNoon());
    customer.exp = addDaysIso(order.days, base);
    customer.active = true;
    await putJSON(env, custKey(h), customer);
  } else {
    let code, h, guard = 0;
    do {
      code = newCode();
      h = await sha256(code);
      guard++;
    } while (await env.DB.get(custKey(h)) && guard < 20);
    const exp = addDaysIso(order.days);
    customer = {
      code, h, exp, active: true, name: order.name || 'user',
      tg: order.tg, price: order.price || 0, created: iso(todayNoon()), note: order.uname || '',
    };
    await putJSON(env, custKey(h), customer);
    const mine = await getJSON(env, 'tg:' + order.tg, []);
    if (!mine.includes(h)) {
      mine.push(h);
      await putJSON(env, 'tg:' + order.tg, mine);
    }
  }
  const pub = await publish(env);
  return { ok: true, customer, pub };
}

async function adminStats(env) {
  const list = await allCustomers(env);
  let active = 0, soon = 0, done = 0, banned = 0, money30 = 0;
  for (const c of list) {
    const left = daysLeft(c.exp);
    if (c.active === false) banned++;
    else if (left < 0) done++;
    else { active++; if (left <= 7) soon++; }
    if (c.price) money30 += Number(c.price) || 0;
  }
  return { total: list.length, active, soon, done, banned, money: money30 };
}

// ---------------------------------------------------------------- webhook
export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === '/' ) {
      return new Response('JungleMan bot is running\\n', { headers: { 'content-type': 'text/plain; charset=utf-8' } });
    }

    // one-time (or repeated) webhook registration: /init?secret=WEBHOOK_SECRET
    if (url.pathname === '/init') {
      if (!env.WEBHOOK_SECRET || url.searchParams.get('secret') !== env.WEBHOOK_SECRET) {
        return jr({ ok: false, why: 'bad secret' }, 403);
      }
      await ensureInit(env);
      const hook = `https://${url.hostname}/tg`;
      const set = await tg(env, 'setWebhook', {
        url: hook,
        secret_token: env.WEBHOOK_SECRET,
        allowed_updates: ['message', 'callback_query'],
        drop_pending_updates: false,
      });
      const info = await tg(env, 'getWebhookInfo', {});
      return jr({ ok: set.ok, hook, set, info: info.result || null });
    }

    if (url.pathname === '/ping') return jr({ pong: true, ts: Date.now() });

    // public: who sells this app. The Android drawer asks once and remembers,
    // so the SUPPORT / RENEW button never needs a new APK when the bot is renamed.
    if (url.pathname === '/info') {
      let bot = '';
      try { bot = (await env.DB.get('bot:username')) || ''; } catch { bot = ''; }
      if (!bot) {
        const me = await tg(env, 'getMe', {}).catch(() => null);
        bot = (me && me.result && me.result.username) || '';
        if (bot) { try { await env.DB.put('bot:username', bot); } catch {} }
      }
      return jr({ ok: true, bot, app: 'JungleMan' });
    }

    // the collector pushes the deep-tested list here; it never touches GitHub
    if (url.pathname === '/ingest') {
      if (request.method !== 'POST') return jr({ ok: false, why: 'POST only' }, 405);
      if (!env.INGEST_SECRET || request.headers.get('x-ingest-secret') !== env.INGEST_SECRET) {
        return jr({ ok: false, why: 'bad ingest secret' }, 403);
      }
      const text = await request.text();
      const lines = text.split('\n').map((l) => l.trim()).filter((l) => l.includes('://'));
      if (!lines.length) return jr({ ok: false, why: 'empty list' }, 400);
      if (lines.length > 5000) return jr({ ok: false, why: 'too many' }, 413);
      const body = lines.join('\n') + '\n';
      if (body.length > 400000) return jr({ ok: false, why: 'too big' }, 413);
      await env.DB.put('list:text', body);
      await putJSON(env, 'list:meta', { ts: Date.now(), count: lines.length, bytes: body.length });
      return jr({ ok: true, count: lines.length, bytes: body.length });
    }

    // the app asks: is this code alive?  (exp is returned so the app can show days left)
    if (url.pathname === '/check') {
      await ensureInit(env);
      const r = await lookup(env, url.searchParams.get('code'));
      return jr({ ok: r.state === 'ok', state: r.state, exp: r.exp || '' }, 200);
    }

    // the app asks for the list — only a live code gets it
    if (url.pathname === '/sub') {
      await ensureInit(env);
      const r = await lookup(env, url.searchParams.get('code'));
      if (r.state !== 'ok') {
        return jr({ ok: false, state: r.state, exp: r.exp || '' }, 403);
      }
      const list = await env.DB.get('list:text');
      if (!list) return jr({ ok: false, state: 'empty' }, 503);
      const meta = await getJSON(env, 'list:meta', {});
      return new Response(list, {
        status: 200,
        headers: {
          'content-type': 'text/plain; charset=utf-8',
          'cache-control': 'no-store',
          'x-list-count': String(meta.count || ''),
          'x-list-ts': String(meta.ts || ''),
        },
      });
    }

    if (url.pathname !== '/tg') return new Response('not found', { status: 404 });
    if (request.method !== 'POST') return new Response('ok', { status: 200 });

    const secret = request.headers.get('x-telegram-bot-api-secret-token') || '';
    if (env.WEBHOOK_SECRET && secret !== env.WEBHOOK_SECRET) {
      return new Response('forbidden', { status: 403 });
    }

    let update;
    try { update = await request.json(); } catch { return new Response('bad json', { status: 400 }); }

    try {
      await ensureInit(env);
      if (update.callback_query) await onCallback(env, update.callback_query);
      else if (update.message) await onMessage(env, update.message);
    } catch (e) {
      console.log('handler error', e && e.stack ? e.stack : String(e));
      if (env.ADMIN_ID) await say(env, env.ADMIN_ID, '⚠️ خطای ربات:\n<code>' + esc(String(e).slice(0, 300)) + '</code>');
    }
    return new Response('ok', { status: 200 });
  },
};

// ---------------------------------------------------------------- messages in
export async function onMessage(env, msg) {
  const chat = msg.chat.id;
  const from = msg.from || {};
  const text = (msg.text || '').trim();
  const isAdmin = String(from.id) === String(env.ADMIN_ID);

  // admin drops the APK into the chat once → every customer can /apk it
  if (isAdmin && msg.document && !/\.json$/i.test(msg.document.file_name || '')) {
    await env.DB.put('apk:file', msg.document.file_id);
    await env.DB.put('apk:name', msg.document.file_name || 'jungleman.apk');
    await say(env, chat,
      '<b>فایل اپ ثبت شد ✅</b>\n' +
      esc(msg.document.file_name || 'apk') + '\n\n' +
      'از این به بعد هر مشتری که /apk بزند، همین فایل را می‌گیرد.\n' +
      'هر وقت نسخهٔ تازه ساختی، فقط فایل جدید را همین‌جا بفرست — خودش جای‌گزین می‌شود.', null);
    return;
  }

  // admin sends a panel backup → merge into KV (this is how you migrate)
  if (isAdmin && msg.document) {
    const gf = await tg(env, 'getFile', { file_id: msg.document.file_id });
    const path = gf.result && gf.result.file_path;
    if (!path) { await say(env, chat, 'فایل را نتوانستم بگیرم — دوباره بفرست.', null); return; }
    const fileUrl = `https://api.telegram.org/file/bot${env.BOT_TOKEN}/${path}`;
    const raw = await (await fetch(fileUrl)).text();
    let data;
    try { data = JSON.parse(raw); } catch { await say(env, chat, 'این فایل JSON نبود.', null); return; }
    const list = Array.isArray(data) ? data : (data.customers || []);
    let added = 0, dup = 0;
    for (const c of list) {
      if (!c || !c.code) { dup++; continue; }
      const code = String(c.code).toUpperCase().trim();
      const hh = /^[0-9a-f]{64}$/.test(String(c.h || '')) ? c.h : await sha256(code);
      if (await env.DB.get(custKey(hh))) { dup++; continue; }
      await putJSON(env, custKey(hh), {
        code, h: hh, exp: c.exp || addDaysIso(30), active: c.active !== false,
        name: String(c.name || 'user').slice(0, 24), tg: String(c.tg || ''),
        price: Number(c.price || 0), created: c.created || iso(todayNoon()), note: c.note || '',
      });
      added++;
    }
    const pub = await publish(env);
    await say(env, chat, `ورودی: <b>${faNum(added)}</b> کد تازه · ${faNum(dup)} تکراری/ناقص.` +
      (pub.ok ? `\nusers.json الان ${faNum(pub.count)} کلید دارد.` : '\n⚠️ انتشار نشد — /publish را بزن.'), null);
    return;
  }

  // receipts (photo or document)
  if (msg.photo || msg.document) {
    const st = await getJSON(env, 's:' + chat, null);
    if (!st || st.step !== 'receipt') {
      await say(env, chat, 'برای پرداخت اول «🛒 خرید اشتراک» را بزن.', KB.menu());
      return;
    }
    const order = await getJSON(env, 'o:' + st.order, null);
    if (!order) { await say(env, chat, 'سفارش پیدا نشد — دوباره شروع کن.', KB.menu()); return; }
    const fileId = msg.photo ? msg.photo[msg.photo.length - 1].file_id : msg.document.file_id;
    order.status = 'admin_check';
    order.receipt = fileId;
    await putJSON(env, 'o:' + order.id, order);
    await putJSON(env, 's:' + chat, null);
    await notifyAdmin(env, order, fileId, '');
    await say(env, chat, 'رسیدت رسید ✅\nتا چند دقیقه کد اشتراک را همین‌جا می‌فرستم.', null);
    return;
  }

  // admin commands
  if (isAdmin && text.startsWith('/')) {
    if (await adminCommand(env, chat, text)) return;
  }

  // free text: name step, or receipt note
  const st = await getJSON(env, 's:' + chat, null);

  if (!text || text.startsWith('/start') || text === '🏠 منو') {
    if (st && st.step === 'name') {
      await say(env, chat, 'یک نام کاربری برای خودت بنویس (فقط اسم، شماره لازم نیست).', null);
      return;
    }
    await say(env, chat,
      '🌿 <b>جنگل‌من</b>\n' +
      'اینترنت آزاد، بی‌سر و صدا، بدون ثبت‌نام.\n\n' +
      'کد اشتراک می‌گیری، اپ را نصب می‌کنی، یک دکمه می‌زنی و وصل می‌شوی.\n' +
      'از همین‌جا شروع کن 👇', KB.menu());
    return;
  }

  if (text === '/status') { await customerStatus(env, chat); return; }
  if (text === '/help') { await say(env, chat, HELP, KB.menu()); return; }
  if (text === '/apk') { await sendApk(env, chat); return; }
  if (text === '/guide') { await sendGuide(env, chat); return; }
  if (text === '/buy') { await startBuy(env, await getJSON(env, 'cfg', {}), chat, null, 'new'); return; }
  if (text === '/renew') { await startBuy(env, await getJSON(env, 'cfg', {}), chat, null, 'renew'); return; }

  if (st && st.step === 'name') {
    const name = text.slice(0, 40);
    if (st.kind === 'renew') {
      const mine = await getJSON(env, 'tg:' + chat, []);
      const h = mine[0];
      const c = h ? await getJSON(env, custKey(h), null) : null;
      const order = await createOrder(env, chat, from, name || (c ? c.name : 'user'), 'renew', st.days);
      order.code = c ? c.code : '';
      await putJSON(env, 'o:' + order.id, order);
      return;
    }
    await createOrder(env, chat, from, name, 'new', st.days);
    return;
  }

  if (!isAdmin) await say(env, chat, 'برای ادامه از دکمه‌های زیر استفاده کن 👇', KB.menu());
}

// ---------------------------------------------------------------- buttons
export async function onCallback(env, cb) {
  const chat = cb.message ? cb.message.chat.id : cb.from.id;
  const msgId = cb.message ? cb.message.message_id : null;
  const data = cb.data || '';
  const from = cb.from || {};
  const isAdmin = String(from.id) === String(env.ADMIN_ID);
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });

  if (data.startsWith('m:')) {
    const what = data.slice(2);
    await answerCb(env, cb.id, '');
    if (what === 'buy') return startBuy(env, cfg, chat, msgId, 'new');
    if (what === 'renew') return startBuy(env, cfg, chat, msgId, 'renew');
    if (what === 'status') return customerStatus(env, chat);
    if (what === 'apk') return sendApk(env, chat);
    if (what === 'guide') return sendGuide(env, chat);
    if (what === 'help') return edit(env, chat, msgId, HELP, KB.menu());
    return;
  }

  if (data.startsWith('b:')) {
    const [, kind, daysRaw] = data.split(':');
    const days = Number(daysRaw);
    if (!DAYS.includes(days)) { await answerCb(env, cb.id, 'مدت نامعتبر'); return; }
    await answerCb(env, cb.id, '');
    return askName(env, chat, kind, days);
  }

  if (data.startsWith('ap:') || data.startsWith('rj:')) {
    if (!isAdmin) { await answerCb(env, cb.id, 'فقط مدیر'); return; }
    const id = data.slice(3);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order) { await answerCb(env, cb.id, 'سفارش پیدا نشد'); return; }
    if (order.status === 'done') { await answerCb(env, cb.id, 'قبلاً انجام شده'); return; }

    if (data.startsWith('rj:')) {
      order.status = 'rejected';
      await putJSON(env, 'o:' + id, order);
      await answerCb(env, cb.id, 'رد شد');
      if (msgId) await edit(env, chat, msgId, '❌ سفارش رد شد.\n<code>' + id + '</code>', null);
      await say(env, order.tg, 'پرداخت تأیید نشد ❌\nاگر مطمئنی مبلغ را فرستاده‌ای، رسید را دوباره با شمارهٔ سفارش بفرست.', KB.menu());
      return;
    }

    const res = await approveOrder(env, order);
    if (!res.ok) { await answerCb(env, cb.id, res.why || 'خطا'); return; }
    order.status = 'done';
    await putJSON(env, 'o:' + id, order);
    await answerCb(env, cb.id, 'ساخته شد ✅');
    if (msgId) {
      await edit(env, chat, msgId,
        `✅ تأیید شد — <code>${res.customer.code}</code>\n` +
        `تا ${res.customer.exp}\n` +
        (res.pub.ok ? `users.json منتشر شد (${res.pub.count} کلید)` : `⚠️ انتشار نشد: ${esc(res.pub.why || '')}`), null);
    }
    await say(env, order.tg, codeMessage(res.customer,
      order.kind === 'renew' ? '♻️ <b>تمدید انجام شد</b>' : '🎉 <b>اشتراک فعال شد</b>'), KB.menu());
    if (!res.pub.ok && env.ADMIN_ID) {
      await say(env, env.ADMIN_ID, '⚠️ کد ساخته شد ولی users.json منتشر نشد.\n' +
        'GitHub → Actions → <b>collect-configs</b> → Run workflow.\n<code>' + esc(res.pub.why || '') + '</code>');
    }
    return;
  }

  await answerCb(env, cb.id, '');
}

// ---------------------------------------------------------------- admin commands
async function adminCommand(env, chat, text) {
  const [cmd, ...args] = text.split(/\s+/);
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });

  switch (cmd) {
    case '/admin':
    case '/helpadmin': {
      await say(env, chat, `<b>دستورهای مدیر</b>

<b>فروش</b>
/new &lt;اسم&gt; &lt;روز&gt; — کد دستی (بدون پرداخت)
/renew &lt;code&gt; &lt;روز&gt; — تمدید دستی
/ban &lt;code&gt; — باطل فوری
/unban &lt;code&gt; — برگرداندن
/setexp &lt;code&gt; &lt;YYYY-MM-DD&gt;
/find &lt;code|اسم&gt;

<b>پول و تنظیمات</b>
/price &lt;روز&gt; &lt;تومان&gt;
/card &lt;شماره&gt; | /cardname &lt;اسم&gt;
/prices — جدول قیمت‌ها

<b>اپ و راهنما</b>
فایل APK را همین‌جا بفرست → ثبت می‌شود؛ مشتری با /apk می‌گیرد
/guide — پنج عکس راهنما برای مشتری

<b>سیستم</b>
/stats — آمار
/list [n] — آخرین مشتری‌ها
/publish — ساخت و ارسال users.json به گیت‌هاب
/export — پشتیبان JSON (برای پنل)
/import (فایل JSON را بفرست) — بازگردانی
/broadcast &lt;متن&gt; — پیام به همه`, null);
      return true;
    }

    case '/stats': {
      const s = await adminStats(env);
      await say(env, chat, `📊 <b>آمار</b>

کل: <b>${faNum(s.total)}</b>
فعال: <b>${faNum(s.active)}</b>
تا ۷ روز: <b>${faNum(s.soon)}</b>
تمام‌شده: <b>${faNum(s.done)}</b>
باطل: <b>${faNum(s.banned)}</b>
جمع فروش ثبت‌شده: <b>${money(s.money)}</b>`, null);
      return true;
    }

    case '/new': {
      const name = args[0] || 'user';
      const days = Number(args[1] || 30);
      if (!DAYS.includes(days)) { await say(env, chat, 'روزها: ' + DAYS.join(', '), null); return true; }
      const res = await approveOrder(env, { kind: 'new', name, days, tg: '', price: 0 });
      await say(env, chat, `کد: <code>${res.customer.code}</code>\nتا <b>${res.customer.exp}</b>\n` +
        (res.pub.ok ? `users.json: ${res.pub.count} کلید` : '⚠️ انتشار نشد — collect-configs را Run کن.'), null);
      return true;
    }

    case '/renew': {
      const code = (args[0] || '').toUpperCase();
      const days = Number(args[1] || 30);
      const res = await approveOrder(env, { kind: 'renew', code, days, tg: '', price: 0 });
      if (!res.ok) await say(env, chat, res.why || 'خطا', null);
      else await say(env, chat, `تمدید شد: <code>${res.customer.code}</code> تا <b>${res.customer.exp}</b>`, null);
      return true;
    }

    case '/ban':
    case '/unban': {
      const code = (args[0] || '').toUpperCase();
      const h = await sha256(code);
      const c = await getJSON(env, custKey(h), null);
      if (!c) { await say(env, chat, 'کد پیدا نشد.', null); return true; }
      if (c.locked) { await say(env, chat, 'کلید خودت را باطل نمی‌کنم.', null); return true; }
      c.active = cmd === '/unban';
      await putJSON(env, custKey(h), c);
      const pub = await publish(env);
      await say(env, chat, (c.active ? '✅ فعال شد: ' : '⛔️ باطل شد: ') + `<code>${c.code}</code>` +
        (pub.ok ? '' : '\n⚠️ انتشار نشد — collect-configs.'));
      return true;
    }

    case '/setexp': {
      const code = (args[0] || '').toUpperCase();
      const exp = args[1] || '';
      if (!/^\d{4}-\d{2}-\d{2}$/.test(exp)) { await say(env, chat, 'قالب: /setexp JM-XXXX-XXXX-XXXX 2027-01-01', null); return true; }
      const h = await sha256(code);
      const c = await getJSON(env, custKey(h), null);
      if (!c) { await say(env, chat, 'کد پیدا نشد.', null); return true; }
      c.exp = exp; c.active = true;
      await putJSON(env, custKey(h), c);
      const pub = await publish(env);
      await say(env, chat, `تا <b>${exp}</b> تنظیم شد.` + (pub.ok ? '' : '\n⚠️ انتشار نشد.'), null);
      return true;
    }

    case '/find': {
      const q = (args.join(' ') || '').toLowerCase();
      const list = await allCustomers(env);
      const hits = list.filter((c) =>
        c.code.toLowerCase().includes(q) || String(c.name || '').toLowerCase().includes(q) ||
        String(c.tg || '') === q).slice(0, 10);
      if (!hits.length) { await say(env, chat, 'چیزی پیدا نشد.', null); return true; }
      await say(env, chat, hits.map((c) =>
        `<code>${c.code}</code> — ${esc(c.name)} — تا ${c.exp}` +
        (c.active === false ? ' ⛔️' : '') + (c.locked ? ' 🔒' : '')).join('\n'), null);
      return true;
    }

    case '/list': {
      const n = Math.min(30, Number(args[0] || 10));
      const list = (await allCustomers(env)).sort((a, b) => String(b.created || '').localeCompare(String(a.created || ''))).slice(0, n);
      await say(env, chat, list.map((c) =>
        `<code>${c.code}</code> — ${esc(c.name)} — تا ${c.exp}` +
        (c.active === false ? ' ⛔️' : '') + (c.locked ? ' 🔒' : '')).join('\n') || 'خالی', null);
      return true;
    }

    case '/price': {
      const days = Number(args[0]);
      const amount = Number(args[1]);
      if (!DAYS.includes(days) || !amount) { await say(env, chat, 'قالب: /price 30 250000', null); return true; }
      cfg.prices = cfg.prices || {};
      cfg.prices[String(days)] = amount;
      await putJSON(env, 'cfg', cfg);
      await say(env, chat, `قیمت ${faNum(days)} روز = ${money(amount)}`, null);
      return true;
    }

    case '/prices': {
      const rows = DAYS.map((d) => `${faNum(d)} روز: ${money(cfg.prices[String(d)] ?? DEFAULT_PRICES[String(d)])}`);
      await say(env, chat, '<b>قیمت‌ها</b>\n' + rows.join('\n') +
        `\n\nکارت: <code>${esc(cfg.card || '—')}</code> — ${esc(cfg.cardName || '')}`, null);
      return true;
    }

    case '/card': {
      cfg.card = args.join(' ');
      await putJSON(env, 'cfg', cfg);
      await say(env, chat, 'کارت ثبت شد: <code>' + esc(cfg.card) + '</code>', null);
      return true;
    }

    case '/cardname': {
      cfg.cardName = args.join(' ');
      await putJSON(env, 'cfg', cfg);
      await say(env, chat, 'به نام: <b>' + esc(cfg.cardName) + '</b>', null);
      return true;
    }

    case '/publish': {
      const pub = await publish(env);
      await say(env, chat, pub.ok
        ? `users.json ساخته شد — ${faNum(pub.count)} کلید.\nحالا GitHub → Actions → <b>collect-configs</b> → Run workflow.`
        : '⚠️ ' + esc(pub.why || 'خطا'), null);
      return true;
    }

    case '/export': {
      if (args[0] !== env.PANEL_PASS) { await say(env, chat, 'رمز پنل لازم است: /export &lt;PANEL_PASS&gt;', null); return true; }
      const list = await allCustomers(env);
      const doc = JSON.stringify({ version: 3, saved: new Date().toISOString(), customers: list }, null, 1);
      const fd = new FormData();
      fd.append('chat_id', chat);
      fd.append('document', new Blob([doc], { type: 'application/json' }), 'jungleman-backup.json');
      await fetch(`${API}${env.BOT_TOKEN}/sendDocument`, { method: 'POST', body: fd });
      return true;
    }

    case '/broadcast': {
      const text2 = args.join(' ');
      if (!text2) { await say(env, chat, 'قالب: /broadcast متن', null); return true; }
      const keys = await listKeys(env, 'tg:');
      let sent = 0;
      for (const k of keys) {
        const chatId = k.slice(3);
        const r = await say(env, chatId, '📣 ' + esc(text2), null);
        if (r.ok) sent++;
      }
      await say(env, chat, `به ${faNum(sent)} نفر فرستادم.`, null);
      return true;
    }

    default:
      return false;
  }
}

export { HELP, KB, DEFAULT_PRICES, OWNER };
