/**
 * JungleMan — Telegram sales bot, running on a Cloudflare Worker (free plan).
 *
 * What it does
 *   1. registers every user by Telegram id, keeps a wallet + purchase history
 *   2. shows the plans, takes card-to-card payment OR instant wallet payment,
 *      asks for the receipt, sends the order to YOU with ✅ / ❌ buttons
 *   3. on ✅ it mints a code, stores it in KV (private) and serves users.json
 *   via GET /usersjson (secret header) — the collector pulls it from here,
 *   so no GitHub token is required
 *   4. hands the code to the buyer with 4 simple steps
 *   5. /renew extends the same code, /ban kills it instantly
 *   6. wallet top-ups, discount codes, refunds (wallet credit), tickets,
 *      FAQ auto-answers, expiry reminders, auto-renew, daily backups —
 *      the reminders/backups run on a Cron Trigger (add one, see below)
 *
 * Bindings / variables (Workers → Settings → Variables)
 *   KV namespace   DB               (required)
 *   Secret  BOT_TOKEN              from @BotFather
 *   Secret  ADMIN_ID               your numeric Telegram id (owner)
 *   Secret  WEBHOOK_SECRET         any random string (also used by /init)
 *   Secret  INGEST_SECRET          the collector pushes the list with this
 *   Secret  GH_TOKEN               OPTIONAL GitHub fine-grained PAT, Contents: write
 *   Var     GH_REPO                biigprojject/myvpn   (only used if GH_TOKEN is set)
 *   Var     GH_PATH                users.json         (only used if GH_TOKEN is set)
 *   Var     CARD                   6037-XXXX-XXXX-XXXX
 *   Var     CARD_NAME              owner name on the card
 *   Var     PANEL_PASS             password for /export and /import
 *   Var     PRICES (optional)      {"30":250000,...} — otherwise the defaults
 *   Var     HELPERS (optional)     "123,456" — staff ids: may approve orders
 *                                  and answer tickets, nothing dangerous
 *
 * Cron Trigger (Workers → Settings → Trigger Events → Cron Triggers)
 *   add  0 * * * *  (hourly): expiry reminders, auto-renew from wallet,
 *   and one encrypted-in-KV + sent-to-admin backup per day.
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
/** accepts Persian/Arabic digits too, so a typed «۲۵۰۰۰۰» just works */
const enDigits = (s) => String(s || '')
  .replace(/[۰-۹]/g, (d) => String('۰۱۲۳۴۵۶۷۸۹'.indexOf(d)))
  .replace(/[٠-٩]/g, (d) => String('٠١٢٣٤٥٦٧٨٩'.indexOf(d)));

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
const userKey = (id) => 'u:' + id;

async function allCustomers(env) {
  const keys = await listKeys(env, 'c:');
  const rows = [];
  for (const k of keys) {
    const c = await getJSON(env, k, null);
    if (c) rows.push(c);
  }
  return rows;
}

/** every Telegram user is registered once, by id — wallet and flags live here */
async function getUser(env, id) {
  return (await getJSON(env, userKey(id), null)) || {
    id: String(id), name: '', username: '', joined: iso(todayNoon()),
    wallet: 0, banned: false, autoRenew: false,
  };
}
async function ensureUser(env, from) {
  const id = String(from.id);
  const u = await getUser(env, id);
  const name = [from.first_name, from.last_name].filter(Boolean).join(' ').slice(0, 40);
  if (!u.name || u.username !== (from.username || '')) {
    u.name = u.name || name;
    u.username = from.username || u.username || '';
    await putJSON(env, userKey(id), u);
  } else if (!(await env.DB.get(userKey(id)))) {
    await putJSON(env, userKey(id), u);
  }
  return u;
}
const saveUser = (env, u) => putJSON(env, userKey(u.id), u);

/** every money movement is written down once, and indexed per user */
async function recordTx(env, { tg, kind, amount, days, code, order, method, note }) {
  const ts = Date.now();
  const key = 'tx:' + ts + ':' + randStr(3).toLowerCase();
  const tx = {
    ts, tg: String(tg || ''), kind, amount: Number(amount || 0),
    days: Number(days || 0), code: code || '', order: order || '',
    method: method || '', note: note || '',
  };
  await putJSON(env, key, tx);
  if (tg) {
    const idx = await getJSON(env, 'utx:' + tg, []);
    idx.push(key);
    while (idx.length > 60) idx.shift();
    await putJSON(env, 'utx:' + tg, idx);
  }
  return key;
}
async function userTxs(env, tg, n = 12) {
  const idx = await getJSON(env, 'utx:' + tg, []);
  const out = [];
  for (const k of idx.slice(-n).reverse()) {
    const t = await getJSON(env, k, null);
    if (t) out.push(t);
  }
  return out;
}
const TX_FA = {
  buy: '🛒 خرید', renew: '♻️ تمدید', topup: '💰 شارژ کیف پول',
  refund: '↩️ بازگشت وجه', credit: '🎁 اعتبار هدیه', 'wallet-auto': '🔁 تمدید خودکار',
};

/** admin activity log — who did what, kept to the last 300 entries */
async function logAdmin(env, who, act) {
  const log = await getJSON(env, 'alog', []);
  log.push({ ts: Date.now(), who: String(who), act: String(act).slice(0, 160) });
  while (log.length > 300) log.shift();
  await putJSON(env, 'alog', log);
}

/** first-run defaults + the owner key (so publishing never locks you out) */
export async function ensureInit(env) {
  let cfg = await getJSON(env, 'cfg', null);
  if (!cfg) {
    cfg = {
      prices: DEFAULT_PRICES,
      card: env.CARD || '6037-0000-0000-0000',
      cardName: env.CARD_NAME || 'JungleMan',
      botOn: true, hidden: [], outage: '',
    };
    await putJSON(env, 'cfg', cfg);
  }
  if (!cfg.hidden) cfg.hidden = [];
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

/**
 * Builds users.json — hashes only, never a real code.
 * The collector fetches this from GET /usersjson on THIS worker, so no token
 * is needed by default. If GH_TOKEN/GH_REPO are set, it is mirrored to the
 * public repo as a best-effort extra and its failure is NOT an error.
 */
export async function publish(env) {
  const customers = await allCustomers(env);
  const body = usersJsonFrom(customers);
  let github = '';
  if (env.GH_TOKEN && env.GH_REPO) {
    try {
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
      if (!put.ok) github = `github ${put.status}: ${(await put.text()).slice(0, 160)}`;
    } catch (e) {
      github = String((e && e.message) || e);
    }
  }
  return { ok: true, count: customers.length, why: github, body };
}

// ---------------------------------------------------------------- messages
const KB = {
  menu: () => [[
    { text: RLM + '🛒 خرید اشتراک', callback_data: 'm:buy' },
    { text: RLM + '🎫 اشتراک‌های من', callback_data: 'm:status' },
  ], [
    { text: RLM + '♻️ تمدید', callback_data: 'm:renew' },
    { text: RLM + '💰 کیف پول', callback_data: 'm:wallet' },
  ], [
    { text: RLM + '📥 دانلود اپ', callback_data: 'm:apk' },
    { text: RLM + '🎬 راهنمای تصویری', callback_data: 'm:guide' },
  ], [
    { text: RLM + '🎧 پشتیبانی', callback_data: 'm:support' },
    { text: RLM + '❓ راهنما', callback_data: 'm:help' },
  ]],
};

const HELP = `<b>راهنمای کوتاه</b>

<b>۱.</b> «🛒 خرید اشتراک» را بزن و مدت را انتخاب کن.
<b>۲.</b> یا از <b>کیف پول</b> آنی پرداخت کن، یا کارت‌به‌کارت کن و <b>عکس رسید</b> را بفرست.
<b>۳.</b> بعد از تأیید، کد اشتراکت می‌آید.
<b>۴.</b> اپ را از «📥 دانلود اپ» بگیر و نصب کن.
<b>۵.</b> در اپ دکمهٔ <b>PASTE</b> را بزن (کد را از پیام ربات کپی کن)، بعد <b>UPDATE</b>،
بعد دکمهٔ گرد <b>CONNECT</b>. تمام.

<b>تمدید:</b> «♻️ تمدید»؛ همان کد جلو می‌رود.
<b>کیف پول:</b> «💰 کیف پول» — شارژ کن تا خریدها آنی تحویل شوند.
<b>تمدید خودکار:</b> در کیف پول روشنش کن؛ روز آخر از موجودی تمدید می‌شود.
<b>تصویری:</b> «🎬 راهنمای تصویری» پنج عکس از خودِ اپ است.

<b>سؤال‌های پرتکرار</b>
🔹 <b>وصل نمی‌شود؟</b> اول UPDATE را بزن، بعد CONNECT. اگر نشد، FULL TEST و بعد-mode را عوض کن.
🔹 <b>کد کار نمی‌کند؟</b> یعنی هنوز پرداخت تأیید نشده یا کد منقضی/باطل شده — «🎫 اشتراک‌های من».
🔹 <b>سرعت کم است؟</b> UPDATE لیست تازه می‌گیرد؛ اپ خودش بهترین سرور را انتخاب می‌کند.
🔹 <b>قطع شد؟</b> چند دقیقه صبر کن یا UPDATE؛ اختلال سراسری را همین‌جا اعلام می‌کنیم.
🔹 <b>تمدید کردم، کد عوض می‌شود؟</b> نه؛ همان کد فقط جلو می‌رود.

<b>یادت باشد:</b> این سرویس برای کارهای حساس نیست. بانک، ایمیل اصلی و حساب‌های مهم را
با هیچ فیلترشکنی باز نکن. مسئولیت استفاده و رعایت قوانین محلی با خودت است.`;

/** the plan ladder = the fixed DAYS plus any custom duration you priced */
function planDays(cfg) {
  const set = new Set(DAYS);
  for (const k of Object.keys(cfg.prices || {})) {
    const d = Number(k);
    if (Number.isFinite(d) && d >= 1 && d <= 3650) set.add(d);
  }
  return [...set].sort((a, b) => a - b);
}
const visibleDays = (cfg) => planDays(cfg).filter((d) => !(cfg.hidden || []).includes(d));

function planRows(cfg, kind) {
  const days = visibleDays(cfg);
  const rows = [];
  for (let i = 0; i < days.length; i += 3) {
    rows.push(days.slice(i, i + 3).map((d) => ({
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
۲. کد را از همین پیام کپی کن ← در اپ دکمهٔ <b>PASTE</b> را بزن (خودش ذخیره و بررسی می‌کند)
۳. <b>UPDATE</b> را بزن، بعد دکمهٔ گرد <b>CONNECT</b>.

گیر کردی؟ /guide پنج عکس از خودِ اپ دارد.
هر وقت تمام شد همین‌جا «♻️ تمدید» را بزن؛ کد عوض نمی‌شود.`;
}

/** the card-to-card payment bubble, with wallet / discount / cancel underneath */
async function payMessage(env, cfg, chat, order, u) {
  const kb = [];
  if (env.ZARINPAL_MERCHANT && (await env.DB.get('self:url'))) {
    kb.push([{ text: RLM + '💳 پرداخت آنلاین (آنی)', callback_data: 'o:online:' + order.id }]);
  }
  if (order.kind !== 'topup' && u && u.wallet >= order.price) {
    kb.push([{ text: RLM + `💰 پرداخت آنی از کیف پول (${money(u.wallet)})`, callback_data: 'w:pay:' + order.id }]);
  }
  if (order.kind !== 'topup') {
    kb.push([{ text: RLM + '🏷 کد تخفیف دارم', callback_data: 'd:ask:' + order.id }]);
  }
  kb.push([{ text: RLM + '❌ لغو سفارش', callback_data: 'x:order:' + order.id }]);
  const head = order.kind === 'topup' ? '<b>شارژ کیف پول</b>' : '<b>پرداخت</b>';
  await say(env, chat,
    head + '\n\n' +
    `مبلغ: <b>${money(order.price)}</b>\n` +
    `کارت: <code>${cfg.card || '—'}</code>\n` +
    `به نام: <b>${esc(cfg.cardName || '')}</b>\n\n` +
    'پس از واریز، <b>عکس رسید</b> را همین‌جا بفرست؛ یا ۴ رقم آخر کارت و ساعت واریز را بنویس.\n' +
    `شمارهٔ سفارش: <code>${order.id}</code>` +
    (order.discount ? `\n🏷 تخفیف اعمال شد: <code>${order.discount}</code>` : ''), kb);
}

async function walletMessage(env, chat, u) {
  await say(env, chat,
    '💰 <b>کیف پول</b>\n\n' +
    `موجودی: <b>${money(u.wallet)}</b>\n` +
    `تمدید خودکار: <b>${u.autoRenew ? 'روشن 🔁' : 'خاموش'}</b>\n\n` +
    'با موجودی کیف پول، خرید و تمدید <b>آنی</b> تحویل می‌شود — بدون انتظار برای تأیید.\n' +
    'تمدید خودکار: روز آخرِ هر اشتراک، اگر موجودی برسد خودش تمدید می‌شود.',
    [[
      { text: RLM + '➕ افزایش موجودی', callback_data: 'w:top' },
      { text: RLM + '📜 سوابق خرید', callback_data: 'm:history' },
    ], [
      { text: RLM + (u.autoRenew ? '🔁 تمدید خودکار: خاموش کن' : '🔁 تمدید خودکار: روشن کن'), callback_data: 'w:auto' },
    ]]);
}

// ---------------------------------------------------------------- customer flow
async function openOrder(env, chat) {
  const id = await env.DB.get('open:' + chat);
  if (!id) return null;
  const o = await getJSON(env, 'o:' + id, null);
  if (!o || o.status === 'done' || o.status === 'rejected' || o.status === 'cancelled') {
    await env.DB.delete('open:' + chat);
    return null;
  }
  return o;
}

async function startBuy(env, cfg, chat, msgId, kind) {
  // one open order per customer — no duplicate receipts, no double payments
  const open = await openOrder(env, chat);
  if (open) {
    const t = '🧾 <b>یک سفارش باز داری</b>\n' +
      `شماره: <code>${open.id}</code> — ${money(open.price)}\n` +
      'تا وقتی این سفارش تأیید یا لغو نشده، سفارش تازه نمی‌شود ساخت.';
    const kb = [[
      { text: RLM + '🧾 ادامه همان سفارش', callback_data: 'go:order:' + open.id },
      { text: RLM + '❌ لغو سفارش باز', callback_data: 'x:order:' + open.id },
    ]];
    if (msgId) await edit(env, chat, msgId, t, kb); else await say(env, chat, t, kb);
    return;
  }
  if (kind === 'renew') {
    const mine = await getJSON(env, 'tg:' + chat, []);
    if (!mine.length) {
      await say(env, chat, 'اول باید یک اشتراک داشته باشی. «🛒 خرید اشتراک» را بزن.', KB.menu());
      return;
    }
  }
  const rows = planRows(cfg, kind);
  const text = kind === 'renew'
    ? '♻️ <b>تمدید اشتراک</b>\nچند روز به اشتراکت اضافه شود؟ کدت عوض نمی‌شود، فقط تاریخ جلو می‌رود.'
    : '🛒 <b>خرید اشتراک</b>\nمدت را انتخاب کن:';
  if (msgId) await edit(env, chat, msgId, text, rows);
  else await say(env, chat, text, rows);
}

async function askName(env, chat, kind, days, code) {
  await putJSON(env, 's:' + chat, { step: 'name', kind, days, code: code || '' });
  const price = await planPrice(env, days);
  await say(env, chat,
    `<b>${faNum(days)} روز</b> — ${money(price)}\n\n` +
    'یک <b>نام کاربری</b> برای خودت بنویس (فقط اسم؛ شمارهٔ تماس لازم نیست).', null);
}

async function planPrice(env, days) {
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });
  return (cfg.prices && cfg.prices[String(days)]) ?? DEFAULT_PRICES[String(days)] ?? 0;
}

async function createOrder(env, chat, from, name, kind, days, code) {
  const open = await openOrder(env, chat);
  if (open) return { blocked: true, order: open };
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });
  const price = kind === 'topup' ? Number(days) : ((cfg.prices && cfg.prices[String(days)]) ?? DEFAULT_PRICES[String(days)] ?? 0);
  const id = 'o' + Date.now().toString(36) + randStr(3).toLowerCase();
  const order = {
    id, tg: String(chat), uname: from.username || '', name: String(name).slice(0, 40),
    days: kind === 'topup' ? 0 : Number(days), price, basePrice: price,
    kind, status: 'await_receipt', ts: Date.now(), code: code || '',
  };
  await putJSON(env, 'o:' + id, order);
  await env.DB.put('open:' + chat, id);
  await putJSON(env, 's:' + chat, { step: 'receipt', order: id });
  const u = await ensureUser(env, from);
  await payMessage(env, cfg, chat, order, u);
  return { blocked: false, order };
}

async function customerStatus(env, chat) {
  const mine = await getJSON(env, 'tg:' + chat, []);
  const cfg = await getJSON(env, 'cfg', {});
  const banner = cfg.outage ? '⚠️ <b>اختلال اعلام‌شده:</b> ' + esc(cfg.outage) + '\n\n' : '';
  if (!mine.length) {
    await say(env, chat, banner + 'هنوز اشتراکی نداری. «🛒 خرید اشتراک» را بزن.', KB.menu());
    return;
  }
  const parts = [banner + '🎫 <b>اشتراک‌های تو</b>', ''];
  for (const h of mine) {
    const c = await getJSON(env, custKey(h), null);
    if (!c) continue;
    const left = daysLeft(c.exp);
    const st = c.active === false ? '⛔️ باطل' : (left < 0 ? '⌛️ تمام شده' : '✅ فعال');
    parts.push(`<code>${c.code}</code>\n${st} — از <b>${c.created || '—'}</b> تا <b>${c.exp}</b>` +
      (left >= 0 && c.active !== false ? ` (${faNum(left)} روز مانده)` : ''));
  }
  await say(env, chat, parts.join('\n'), KB.menu());
}

// ---------------------------------------------------------------- apk + guide
const guideBase = (env) =>
  env.GUIDE_BASE || `https://raw.githubusercontent.com/${env.GH_REPO}/main/bot/guide`;

/** five highlights drawn on the REAL app screenshot (bot/guide/app-source.png);
 *  the wording travels in the captions so nothing is baked into an image.
 *  Cache keys are versioned (g:v2:…) so a new picture set replaces the old one
 *  on every phone without anyone clearing anything. */
const GUIDE_STEPS = [
  {
    file: 'step1.jpg',
    cap: '<b>قدم ۱ — نصب و باز کردن اپ</b>\n' +
      'فایل اپ را از «📥 دانلود اپ» بگیر، بازش کن و «نصب» را بزن.\n' +
      'اگر گوشی پرسید «نصب از منبع ناشناس»، اجازه بده. بعد اپ را باز کن — همین صفحه می‌آید.',
  },
  {
    file: 'step2.jpg',
    cap: '<b>قدم ۲ — زدن کد</b>\n' +
      'کد اشتراکت را از پیام ربات <b>کپی</b> کن، بعد در اپ دکمهٔ <b>PASTE</b> را بزن.\n' +
      'خودش کد را ذخیره و بررسی می‌کند. (اگر دستی تایپ کردی، دکمهٔ GO کیبورد ذخیره‌اش می‌کند.)\n' +
      'فقط کد واقعی JM-… قبول می‌شود؛ متن‌های دیگر کلیپ‌بورد رد می‌شوند.',
  },
  {
    file: 'step3.jpg',
    cap: '<b>قدم ۳ — گرفتن سرورها</b>\n' +
      'دکمهٔ <b>UPDATE</b> را بزن تا لیست تازهٔ سرورها بیاید.\n' +
      'هر وقت سرعت کم شد یا سروری قطع بود، همین UPDATE را بزن.',
  },
  {
    file: 'step4.jpg',
    cap: '<b>قدم ۴ — اتصال</b>\n' +
      'دکمهٔ گرد وسط را بزن (وقتی قطع باشد نوشته <b>TAP TO CONNECT</b>).\n' +
      'گوشی یک پیام VPN نشان می‌دهد؛ <b>OK</b> بزن.',
  },
  {
    file: 'step5.jpg',
    cap: '<b>قدم ۵ — تمام</b>\n' +
      'بالای صفحه می‌نویسد <b>CONNECTED</b> و پایینش سرعت و IP خروجی می‌آید — یعنی وصلی ✅\n' +
      'برای قطع، همان دکمهٔ گرد را بزن. <b>FULL TEST</b> هم کل مسیر را بررسی می‌کند.',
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
    const ck = 'g:v2:' + n;
    const cached = await env.DB.get(ck);
    const payload = { chat_id: chat, caption: rtl(step.cap), parse_mode: 'HTML' };
    const r = cached
      ? await tg(env, 'sendPhoto', Object.assign({ photo: cached }, payload))
      : await tg(env, 'sendPhoto', Object.assign({ photo: guideBase(env) + '/' + step.file }, payload));
    if (!cached && r.ok && r.result && Array.isArray(r.result.photo) && r.result.photo.length) {
      await env.DB.put(ck, r.result.photo[r.result.photo.length - 1].file_id);
    }
  }
  await say(env, chat, 'همین پنج قدم کافی است. اگر جایی گیر کردی، «🎧 پشتیبانی» را بزن 👇', KB.menu());
}

// ---------------------------------------------------------------- admin side
async function notifyAdmin(env, order, fileId, note) {
  if (!env.ADMIN_ID) return;
  const cfg = await getJSON(env, 'cfg', {});
  const head = order.kind === 'renew' ? '♻️ <b>سفارش تمدید</b>'
    : order.kind === 'topup' ? '💰 <b>شارژ کیف پول</b>' : '🛒 <b>سفارش تازه</b>';
  const body = `${head}

شماره: <code>${order.id}</code>
اسم: <b>${esc(order.name)}</b>
یوزر: @${esc(order.uname || '—')} (id <code>${order.tg}</code>)
${order.kind === 'topup' ? 'مبلغ شارژ' : `مدت: <b>${faNum(order.days)} روز</b> — مبلغ`}: <b>${money(order.price)}</b>
کارت مقصد: <code>${esc(cfg.card || '—')}</code>${order.discount ? '\n🏷 تخفیف: <code>' + esc(order.discount) + '</code>' : ''}${note ? '\nیادداشت: ' + esc(note) : ''}`;
  const kb = [[
    { text: '✅ تأیید', callback_data: 'ap:' + order.id },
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
    customer.lastDays = order.days;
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
      tg: order.tg, price: order.price || 0, created: iso(todayNoon()),
      note: order.uname || '', lastDays: order.days,
    };
    await putJSON(env, custKey(h), customer);
    const mine = await getJSON(env, 'tg:' + order.tg, []);
    if (!mine.includes(h)) {
      mine.push(h);
      await putJSON(env, 'tg:' + order.tg, mine);
    }
    // optional: give this customer a personal, traffic-limited config on the panel
    if (env.MARZBAN_URL && await marzbanCreate(env, customer, order.days || 30)) {
      customer.panel = customer.code;
      await putJSON(env, custKey(h), customer);
    }
  }
  if (order.discount) {
    const d = await getJSON(env, 'disc:' + order.discount, null);
    if (d) { d.used = (d.used || 0) + 1; await putJSON(env, 'disc:' + order.discount, d); }
  }
  const pub = await publish(env);
  return { ok: true, customer, pub };
}

async function finishOrder(env, order) {
  order.status = 'done';
  await putJSON(env, 'o:' + order.id, order);
  await env.DB.delete('open:' + order.tg);
  await putJSON(env, 's:' + order.tg, null);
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

async function salesReport(env) {
  const keys = await listKeys(env, 'tx:');
  const now = Date.now();
  const periods = { 'امروز': 86400000, '۷ روز': 7 * 86400000, '۳۰ روز': 30 * 86400000 };
  const sums = {};
  for (const p of Object.keys(periods)) sums[p] = { sale: 0, topup: 0, refund: 0, n: 0 };
  for (const k of keys) {
    const t = await getJSON(env, k, null);
    if (!t) continue;
    for (const [p, ms] of Object.entries(periods)) {
      if (now - t.ts > ms) continue;
      const s = sums[p];
      s.n++;
      if (t.kind === 'buy' || t.kind === 'renew' || t.kind === 'wallet-auto') s.sale += t.amount;
      else if (t.kind === 'topup') s.topup += t.amount;
      else if (t.kind === 'refund') s.refund += t.amount;
    }
  }
  return sums;
}

// ------------------------------------------- online payment + server panel
// Both are OPTIONAL and env-gated: with no keys the bot behaves exactly as
// before (card-to-card + shared list). Add the keys and they switch on.
//   ZARINPAL_MERCHANT            → real online payment, auto-verified
//   MARZBAN_URL/USER/PASS/INBOUNDS, GB_PER_DAY → per-user config + traffic quota
const rial = (toman) => Number(toman || 0) * 10;
const panelBase = (env) => String(env.MARZBAN_URL || '').replace(/\/$/, '');

async function zarinRequest(env, order, callback) {
  const r = await fetch('https://payment.zarinpal.com/pg/v4/payment/request.json', {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({
      merchant_id: env.ZARINPAL_MERCHANT, amount: rial(order.price),
      description: 'JungleMan ' + order.kind + ' ' + order.id,
      callback_url: callback, metadata: { order_id: order.id },
    }),
  });
  const j = await r.json().catch(() => null);
  return j && j.data && j.data.code === 100 ? j.data.authority : null;
}
async function zarinVerify(env, authority, amount) {
  const r = await fetch('https://payment.zarinpal.com/pg/v4/payment/verify.json', {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ merchant_id: env.ZARINPAL_MERCHANT, amount: rial(amount), authority }),
  });
  const j = await r.json().catch(() => null);
  return !!(j && j.data && (j.data.code === 100 || j.data.code === 101));
}

async function marzbanToken(env) {
  const cached = await getJSON(env, 'mb:token', null);
  if (cached && cached.exp > Date.now()) return cached.t;
  const r = await fetch(panelBase(env) + '/api/admin/token', {
    method: 'POST', body: new URLSearchParams({ username: env.MARZBAN_USER, password: env.MARZBAN_PASS }),
  });
  const j = await r.json().catch(() => null);
  if (!j || !j.access_token) return null;
  await putJSON(env, 'mb:token', { t: j.access_token, exp: Date.now() + 20 * 60 * 1000 });
  return j.access_token;
}
async function marzbanCreate(env, customer, days) {
  if (!panelBase(env) || !env.MARZBAN_INBOUNDS) return false;
  const t = await marzbanToken(env);
  if (!t) return false;
  const inbounds = {};
  String(env.MARZBAN_INBOUNDS).split(',').map((s) => s.trim()).filter(Boolean)
    .forEach((tag) => { inbounds[tag] = ['vless']; });
  const gb = Number(env.GB_PER_DAY || 5);
  const expire = Math.floor(new Date(customer.exp + 'T12:00:00Z').getTime() / 1000);
  const r = await fetch(panelBase(env) + '/api/user', {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: 'Bearer ' + t },
    body: JSON.stringify({
      username: customer.code, status: 'active',
      proxies: { vless: {} }, inbounds,
      data_limit: days * gb * 1024 * 1024 * 1024,
      data_limit_reset_strategy: 'no_reset', expire,
    }),
  });
  return r.ok;
}
async function marzbanSub(env, username) {
  const r = await fetch(panelBase(env) + '/sub/' + encodeURIComponent(username));
  if (!r.ok) return '';
  const raw = (await r.text()).trim();
  // Marzban returns base64 of the link list; decode to plain lines
  try {
    const dec = atob(raw);
    if (dec.includes('://')) return dec;
  } catch { /* already plain */ }
  return raw.includes('://') ? raw : '';
}

// ---------------------------------------------------------------- cron
/** hourly: expiry reminders (3/1/0 days, once each), auto-renew from wallet,
 *  and one backup per day (JSON document to the admin + a KV snapshot). */
export async function runCron(env) {
  const cfg = await ensureInit(env);
  const today = iso(todayNoon());
  const customers = await allCustomers(env);
  for (const c of customers) {
    if (!c.tg || c.locked || c.active === false) continue;
    const left = daysLeft(c.exp);
    if (left === null) continue;
    const u = await getUser(env, c.tg);
    if (u.banned) continue;

    if (left >= 0 && left <= 1 && u.autoRenew) {
      const days = c.lastDays || 30;
      const price = (cfg.prices && cfg.prices[String(days)]) ?? DEFAULT_PRICES[String(days)] ?? 0;
      if (u.wallet >= price && price > 0) {
        u.wallet -= price;
        await saveUser(env, u);
        c.exp = addDaysIso(days, c.exp);
        c.notifiedFor = '';
        await putJSON(env, custKey(c.h), c);
        await recordTx(env, { tg: c.tg, kind: 'wallet-auto', amount: price, days, code: c.code, method: 'wallet' });
        await say(env, c.tg,
          `🔁 <b>تمدید خودکار انجام شد</b>\n<code>${c.code}</code> تا <b>${c.exp}</b> تمدید شد.\n` +
          `${money(price)} از کیف پول کم شد — موجودی: ${money(u.wallet)}`, KB.menu());
        continue;
      }
      await say(env, c.tg,
        `⚠️ تمدید خودکار نتوانست انجام شود — موجودی کیف پول (${money(u.wallet)}) کمتر از ${money(price)} است.\n` +
        '«💰 کیف پول» را شارژ کن یا دستی تمدید کن.', KB.menu());
      continue;
    }

    if (left === 3 || left === 1 || left === 0) {
      const mark = c.exp + ':' + left;
      if (c.notifiedFor !== mark) {
        c.notifiedFor = mark;
        await putJSON(env, custKey(c.h), c);
        await say(env, c.tg,
          left === 0
            ? `⌛️ <b>اشتراکت امروز تمام می‌شود!</b>\n<code>${c.code}</code>\nهمین حالا «♻️ تمدید» را بزن تا قطع نشوی.`
            : `⏳ <b>${faNum(left)} روز</b> به پایان اشتراکت مانده.\n<code>${c.code}</code> — تا ${c.exp}\n«♻️ تمدید» همان کد را جلو می‌برد.`,
          [[{ text: RLM + '♻️ تمدید', callback_data: 'm:renew' }]]);
      }
    } else if (left < 0 && c.expiryNotified !== c.exp) {
      c.expiryNotified = c.exp;
      await putJSON(env, custKey(c.h), c);
      await say(env, c.tg,
        `⌛️ اشتراک <code>${c.code}</code> تمام شد.\nهر وقت خواستی «♻️ تمدید» را بزن — همان کد برمی‌گردد.`, KB.menu());
    }
  }

  if ((await env.DB.get('backup:last')) !== today) {
    const users = [];
    for (const k of await listKeys(env, 'u:')) {
      const u = await getJSON(env, k, null);
      if (u) users.push(u);
    }
    const doc = JSON.stringify({ version: 4, saved: new Date().toISOString(), customers, users }, null, 1);
    await env.DB.put('snapshot', doc);
    const fd = new FormData();
    fd.append('chat_id', env.ADMIN_ID);
    fd.append('document', new Blob([doc], { type: 'application/json' }), 'jungleman-backup-' + today + '.json');
    await fetch(`${API}${env.BOT_TOKEN}/sendDocument`, { method: 'POST', body: fd });
    await env.DB.put('backup:last', today);
  }
}

// ---------------------------------------------------------------- webhook
export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === '/' ) {
      await env.DB.put('self:url', url.origin);
      return new Response('JungleMan bot is running\n', { headers: { 'content-type': 'text/plain; charset=utf-8' } });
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

    // permanent public download for the LATEST APK.
    // Streams GitHub Releases through this Worker, so the audience only ever
    // sees this Worker's own URL — never a github.com address.
    if (url.pathname === '/dl') {
      const src = 'https://github.com/biigprojject/myvpn/releases/latest/download/JungleMan.apk';
      try {
        const upstream = await fetch(src, { redirect: 'follow' });
        if (!upstream.ok || !upstream.body) throw new Error('upstream HTTP ' + upstream.status);
        return new Response(upstream.body, {
          status: 200,
          headers: {
            'content-type': 'application/vnd.android.package-archive',
            'content-disposition': 'attachment; filename="JungleMan.apk"',
            'content-length': upstream.headers.get('content-length') || undefined,
            'cache-control': 'public, max-age=3600',
          },
        });
      } catch (e) {
        // best effort: only if the upstream is unreachable from the edge
        return Response.redirect(src, 302);
      }
    }

    if (url.pathname === '/ping') {
      await env.DB.put('self:url', url.origin);
      return jr({ pong: true, ts: Date.now() });
    }

    // ZarinPal return URL: verify, then deliver automatically
    if (url.pathname === '/paycb') {
      const authority = url.searchParams.get('Authority') || '';
      const status = url.searchParams.get('Status') || '';
      const html = (t) => new Response(
        '<html><body style="font-family:sans-serif;text-align:center;padding:40px">' + t + '</body></html>',
        { headers: { 'content-type': 'text/html; charset=utf-8' } });
      const oid = await env.DB.get('auth:' + authority);
      const order = oid ? await getJSON(env, 'o:' + oid, null) : null;
      if (!order || status !== 'OK') return html('پرداخت ناموفق ❌ به ربات برگرد.');
      if (order.status === 'done') return html('این پرداخت قبلاً انجام شده ✅');
      if (!(await zarinVerify(env, authority, order.price))) return html('تأیید درگاه ناموفق ❌');
      if (order.kind === 'topup') {
        const u = await getUser(env, order.tg);
        u.wallet += order.price;
        await saveUser(env, u);
        await finishOrder(env, order);
        await recordTx(env, { tg: order.tg, kind: 'topup', amount: order.price, order: order.id, method: 'gateway' });
        await say(env, order.tg, '💰 کیف پول شارژ شد ✅ موجودی: ' + money(u.wallet), KB.menu());
      } else {
        const res = await approveOrder(env, order);
        if (res.ok) {
          await finishOrder(env, order);
          await recordTx(env, {
            tg: order.tg, kind: order.kind === 'renew' ? 'renew' : 'buy', amount: order.price,
            days: order.days, code: res.customer.code, order: order.id, method: 'gateway',
          });
          await say(env, order.tg, codeMessage(res.customer, '🎉 <b>پرداخت آنلاین تأیید شد</b>'), KB.menu());
        }
      }
      await env.DB.delete('auth:' + authority);
      return html('پرداخت موفق ✅ کد در ربات فرستاده شد.');
    }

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
      const cfg = await getJSON(env, 'cfg', {});
      return jr({ ok: true, bot, app: 'JungleMan', outage: cfg.outage || '' });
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

    // iOS path: the same curated free list, served as a Marzban-style
    // subscription (base64 of the plain link list) so Hiddify / sing-box
    // on iPhone can import it with one paste.
    if (url.pathname === '/free-sub') {
      const list = await env.DB.get('list:text');
      if (!list) return jr({ ok: false, state: 'empty' }, 503);
      return new Response(btoa(list) + '\n', {
        status: 200,
        headers: {
          'content-type': 'text/plain; charset=utf-8',
          'cache-control': 'no-store',
          'profile-title': 'Jungle VPN (Free)',
          'profile-update-interval': '24',
        },
      });
    }

    // free era: anyone can fetch the curated list — no code required
    if (url.pathname === '/free') {
      const list = await env.DB.get('list:text');
      if (!list) return jr({ ok: false, state: 'empty' }, 503);
      return new Response(list, {
        status: 200,
        headers: { 'content-type': 'text/plain; charset=utf-8', 'cache-control': 'no-store' },
      });
    }

    // the collector pulls the key list from HERE — no GitHub PAT needed
    if (url.pathname === '/usersjson') {
      if (url.searchParams.get('secret') !== env.INGEST_SECRET
          && request.headers.get('x-ingest-secret') !== env.INGEST_SECRET) {
        return jr({ ok: false, why: 'bad ingest secret' }, 403);
      }
      const customers = await allCustomers(env);
      return new Response(usersJsonFrom(customers), {
        status: 200,
        headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' },
      });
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
      // panel customers get their OWN traffic-limited config, not the shared list
      if (panelBase(env)) {
        const hh = await sha256(normalizeCode(url.searchParams.get('code')));
        const cc = await getJSON(env, custKey(hh), null);
        if (cc && cc.panel) {
          const p = await marzbanSub(env, cc.panel);
          if (p) {
            return new Response(p, {
              status: 200,
              headers: { 'content-type': 'text/plain; charset=utf-8', 'cache-control': 'no-store' },
            });
          }
        }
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

  /** Cron Trigger entry point — add "0 * * * *" in Workers → Trigger Events */
  async scheduled(event, env, ctx) {
    try { await runCron(env); } catch (e) {
      console.log('cron error', e && e.stack ? e.stack : String(e));
    }
  },
};

// ---------------------------------------------------------------- staff roles
const isOwner = (env, id) => String(id) === String(env.ADMIN_ID);
const isStaff = (env, id) => isOwner(env, id) ||
  String(env.HELPERS || '').split(',').map((s) => s.trim()).filter(Boolean).includes(String(id));

// ---------------------------------------------------------------- messages in
export async function onMessage(env, msg) {
  const chat = msg.chat.id;
  const from = msg.from || {};
  const text = (msg.text || '').trim();
  const owner = isOwner(env, from.id);
  const staff = isStaff(env, from.id);

  // admin drops the APK into the chat once → every customer can /apk it
  if (owner && msg.document && !/\.json$/i.test(msg.document.file_name || '')) {
    await env.DB.put('apk:file', msg.document.file_id);
    await env.DB.put('apk:name', msg.document.file_name || 'jungleman.apk');
    await logAdmin(env, from.id, 'apk registered: ' + (msg.document.file_name || ''));
    await say(env, chat,
      '<b>فایل اپ ثبت شد ✅</b>\n' +
      esc(msg.document.file_name || 'apk') + '\n\n' +
      'از این به بعد هر مشتری که /apk بزند، همین فایل را می‌گیرد.\n' +
      'هر وقت نسخهٔ تازه ساختی، فقط فایل جدید را همین‌جا بفرست — خودش جای‌گزین می‌شود.', null);
    return;
  }

  // admin sends a panel backup → merge into KV (this is how you migrate)
  if (owner && msg.document) {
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
        lastDays: c.lastDays || 30,
      });
      added++;
    }
    let usersIn = 0;
    for (const u of (data.users || [])) {
      if (!u || !u.id) continue;
      if (await env.DB.get(userKey(u.id))) continue;
      await putJSON(env, userKey(u.id), u);
      usersIn++;
    }
    const pub = await publish(env);
    await logAdmin(env, from.id, `import: +${added} codes, +${usersIn} users`);
    await say(env, chat, `ورودی: <b>${faNum(added)}</b> کد تازه · ${faNum(dup)} تکراری/ناقص · ${faNum(usersIn)} کاربر.` +
      (pub.ok ? `\nusers.json الان ${faNum(pub.count)} کلید دارد.` : '\n⚠️ انتشار نشد — /publish را بزن.'), null);
    return;
  }

  // admin answers a ticket by REPLYING to the forwarded ticket message
  if (staff && text && msg.reply_to_message) {
    const target = await env.DB.get('tk:' + msg.reply_to_message.message_id);
    if (target) {
      await say(env, target, '🎧 <b>پاسخ پشتیبانی:</b>\n\n' + esc(text), KB.menu());
      await say(env, chat, 'پاسخ فرستاده شد ✅', null);
      await logAdmin(env, from.id, 'ticket reply to ' + target);
      return;
    }
  }

  // receipts (photo or document)
  if (msg.photo || (msg.document && !owner)) {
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

  // blocked users get one clear sentence and nothing else
  if (!staff) {
    const u = await getJSON(env, userKey(from.id), null);
    if (u && u.banned) {
      await say(env, chat, '⛔️ دسترسی تو به این ربات مسدود شده است.', null);
      return;
    }
  }

  // staff commands
  if (staff && text.startsWith('/')) {
    if (await adminCommand(env, chat, text, owner, from)) return;
  }

  const st = await getJSON(env, 's:' + chat, null);

  if (!text || text.startsWith('/start') || text === '🏠 منو') {
    await ensureUser(env, from);
    await putJSON(env, 's:' + chat, null);
    const cfg = await getJSON(env, 'cfg', {});
    const banner = cfg.outage ? '⚠️ <b>اختلال:</b> ' + esc(cfg.outage) + '\n\n' : '';
    await say(env, chat,
      banner + '🌿 <b>جنگل‌من</b>\n' +
      'اینترنت آزاد، بی‌سر و صدا، بدون ثبت‌نام.\n\n' +
      'کد اشتراک می‌گیری، اپ را نصب می‌کنی، یک دکمه می‌زنی و وصل می‌شوی.\n' +
      'از همین‌جا شروع کن 👇', KB.menu());
    return;
  }

  if (text === '/status') { await customerStatus(env, chat); return; }
  if (text === '/help' || text === '/faq') { await say(env, chat, HELP, KB.menu()); return; }
  if (text === '/apk') { await sendApk(env, chat); return; }
  if (text === '/guide') { await sendGuide(env, chat); return; }
  if (text === '/buy') { await startBuy(env, await getJSON(env, 'cfg', {}), chat, null, 'new'); return; }
  if (text === '/renew') { await startBuy(env, await getJSON(env, 'cfg', {}), chat, null, 'renew'); return; }
  if (text === '/wallet') { await walletMessage(env, chat, await getUser(env, chat)); return; }
  if (text === '/cancel') {
    const open = await openOrder(env, chat);
    if (open) {
      open.status = 'cancelled';
      await putJSON(env, 'o:' + open.id, open);
      await env.DB.delete('open:' + chat);
    }
    await putJSON(env, 's:' + chat, null);
    await say(env, chat, open ? 'سفارش باز لغو شد ✅' : 'چیزی برای لغو نبود.', KB.menu());
    return;
  }

  // ---- multi-step states
  if (st && st.step === 'name') {
    const name = text.slice(0, 40);
    if (st.kind === 'renew') {
      const mine = await getJSON(env, 'tg:' + chat, []);
      const h = st.code ? await sha256(st.code) : mine[0];
      const c = h ? await getJSON(env, custKey(h), null) : null;
      const res = await createOrder(env, chat, from, name || (c ? c.name : 'user'), 'renew', st.days, c ? c.code : '');
      if (res.blocked) {
        await say(env, chat, 'یک سفارش باز داری — اول همان را تمام یا لغو کن (/cancel).', KB.menu());
      }
      return;
    }
    const res = await createOrder(env, chat, from, name, 'new', st.days);
    if (res.blocked) {
      await say(env, chat, 'یک سفارش باز داری — اول همان را تمام یا لغو کن (/cancel).', KB.menu());
    }
    return;
  }

  if (st && st.step === 'topup') {
    const amount = Number(enDigits(text).replace(/[^0-9]/g, ''));
    if (!amount || amount < 10000 || amount > 20000000) {
      await say(env, chat, 'یک مبلغ درست بفرست — بین ۱۰٬۰۰۰ تا ۲۰٬۰۰۰٬۰۰۰ تومان (فقط عدد).', null);
      return;
    }
    const u = await ensureUser(env, from);
    const res = await createOrder(env, chat, from, u.name || 'user', 'topup', amount);
    if (res.blocked) {
      await say(env, chat, 'یک سفارش باز داری — اول همان را تمام یا لغو کن (/cancel).', KB.menu());
    }
    return;
  }

  if (st && st.step === 'discount') {
    const code = enDigits(text).toUpperCase().replace(/[^A-Z0-9_-]/g, '').slice(0, 24);
    const d = await getJSON(env, 'disc:' + code, null);
    const order = await getJSON(env, 'o:' + st.order, null);
    if (!order || order.status !== 'await_receipt') {
      await putJSON(env, 's:' + chat, null);
      await say(env, chat, 'سفارش پیدا نشد — دوباره شروع کن.', KB.menu());
      return;
    }
    if (!d || d.active === false || (d.maxUses && d.used >= d.maxUses)) {
      await putJSON(env, 's:' + chat, { step: 'receipt', order: order.id });
      await say(env, chat, '🏷 این کد تخفیف معتبر نیست (یا تمام شده). بدون تخفیف ادامه بده یا /cancel.', null);
      return;
    }
    const base = order.basePrice || order.price;
    const newPrice = d.type === 'percent'
      ? Math.max(0, Math.round(base * (100 - d.value) / 100))
      : Math.max(0, base - d.value);
    order.price = newPrice;
    order.discount = code;
    await putJSON(env, 'o:' + order.id, order);
    await putJSON(env, 's:' + chat, { step: 'receipt', order: order.id });
    const cfg = await getJSON(env, 'cfg', {});
    const u = await getUser(env, chat);
    await say(env, chat, `🏷 تخفیف اعمال شد ✅ — مبلغ تازه: <b>${money(newPrice)}</b>`, null);
    await payMessage(env, cfg, chat, order, u);
    return;
  }

  if (st && st.step === 'ticket') {
    await putJSON(env, 's:' + chat, null);
    const u = await ensureUser(env, from);
    const r = await say(env, env.ADMIN_ID,
      `🎧 <b>تیکت پشتیبانی</b>\nاز: <b>${esc(u.name || text.slice(0, 20))}</b> @${esc(from.username || '—')} (id <code>${chat}</code>)\n\n` +
      esc(text.slice(0, 1500)) + '\n\n↩️ برای پاسخ، روی همین پیام <b>ریپلای</b> کن.', null);
    if (r.ok && r.result) await env.DB.put('tk:' + r.result.message_id, String(chat));
    await say(env, chat, 'پیامت به پشتیبانی رسید 🎧\nپاسخ همین‌جا برایت می‌آید.', KB.menu());
    return;
  }

  // ---- FAQ auto-answers for free text
  if (!staff) {
    const t = text.toLowerCase();
    if (/وصل|اتصال|connect|کار نمی/.test(t)) {
      await say(env, chat, '🔹 اول <b>UPDATE</b> را بزن، بعد <b>CONNECT</b>. اگر نشد FULL TEST را بزن و از منوی کشویی mode را عوض کن. هنوز مشکل داری؟ «🎧 پشتیبانی».', KB.menu());
      return;
    }
    if (/سرعت|کنده|slow/.test(t)) {
      await say(env, chat, '🔹 <b>UPDATE</b> لیست تازه می‌گیرد و اپ خودش بهترین سرور را انتخاب می‌کند. سرعت به ساعت و اینترنت خودت هم بستگی دارد.', KB.menu());
      return;
    }
    if (/قیمت|پلن|تعرفه|چند/.test(t)) {
      await startBuy(env, await getJSON(env, 'cfg', {}), chat, null, 'new');
      return;
    }
    await say(env, chat, 'برای ادامه از دکمه‌های زیر استفاده کن 👇', KB.menu());
  }
}

// ---------------------------------------------------------------- buttons
export async function onCallback(env, cb) {
  const chat = cb.message ? cb.message.chat.id : cb.from.id;
  const msgId = cb.message ? cb.message.message_id : null;
  const data = cb.data || '';
  const from = cb.from || {};
  const owner = isOwner(env, from.id);
  const staff = isStaff(env, from.id);
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });

  if (data.startsWith('m:')) {
    const what = data.slice(2);
    await answerCb(env, cb.id, '');
    if (what === 'buy') return startBuy(env, cfg, chat, msgId, 'new');
    if (what === 'renew') return startBuy(env, cfg, chat, msgId, 'renew');
    if (what === 'status') return customerStatus(env, chat);
    if (what === 'apk') return sendApk(env, chat);
    if (what === 'guide') return sendGuide(env, chat);
    if (what === 'wallet') return walletMessage(env, chat, await getUser(env, chat));
    if (what === 'support') {
      await putJSON(env, 's:' + chat, { step: 'ticket' });
      return say(env, chat, '🎧 <b>پشتیبانی</b>\nپیامت را همین‌جا بنویس (مشکل، سؤال، یا هر چیز دیگر).\nپاسخ را همین چت می‌گیری.', null);
    }
    if (what === 'history') {
      const txs = await userTxs(env, chat, 12);
      if (!txs.length) return say(env, chat, 'هنوز خریدی ثبت نشده. «🛒 خرید اشتراک» را بزن.', KB.menu());
      const lines = txs.map((t) => {
        const d = new Date(t.ts).toISOString().slice(0, 10);
        return `${TX_FA[t.kind] || t.kind} — ${money(t.amount)}${t.days ? ' — ' + faNum(t.days) + ' روز' : ''} — ${d}`;
      });
      return say(env, chat, '📜 <b>سوابق خرید و پرداخت</b>\n\n' + lines.join('\n'), KB.menu());
    }
    if (what === 'help') return edit(env, chat, msgId, HELP, KB.menu());
    return;
  }

  if (data.startsWith('b:')) {
    const [, kind, daysRaw] = data.split(':');
    const days = Number(daysRaw);
    if (!visibleDays(cfg).includes(days)) { await answerCb(env, cb.id, 'مدت نامعتبر'); return; }
    await answerCb(env, cb.id, '');
    if (kind === 'renew') {
      const mine = await getJSON(env, 'tg:' + chat, []);
      if (mine.length > 1) {
        // several subscriptions → let the customer pick which one to extend
        const rows = [];
        for (let i = 0; i < mine.length; i++) {
          const c = await getJSON(env, custKey(mine[i]), null);
          if (!c) continue;
          rows.push([{ text: RLM + `…${c.code.slice(-4)} — تا ${c.exp}`, callback_data: 'r:pick:' + i + ':' + days }]);
        }
        await putJSON(env, 's:' + chat, { step: 'renewPick', days, mine });
        return say(env, chat, 'کدام اشتراک تمدید شود؟', rows);
      }
    }
    return askName(env, chat, kind, days);
  }

  if (data.startsWith('r:pick:')) {
    const [, , iRaw, daysRaw] = data.split(':');
    const st = await getJSON(env, 's:' + chat, null);
    const mine = (st && st.mine) || (await getJSON(env, 'tg:' + chat, []));
    const h = mine[Number(iRaw)];
    const c = h ? await getJSON(env, custKey(h), null) : null;
    if (!c) { await answerCb(env, cb.id, 'پیدا نشد'); return; }
    await answerCb(env, cb.id, '');
    return askName(env, chat, 'renew', Number(daysRaw), c.code);
  }

  if (data.startsWith('w:')) {
    const what = data.slice(2);
    if (what === 'top') {
      await answerCb(env, cb.id, '');
      await putJSON(env, 's:' + chat, { step: 'topup' });
      return say(env, chat, '💰 چه مبلغی به کیف پولت اضافه شود؟\nفقط عدد بفرست (تومان، حداقل ۱۰٬۰۰۰).', null);
    }
    if (what === 'auto') {
      const u = await getUser(env, chat);
      u.autoRenew = !u.autoRenew;
      await saveUser(env, u);
      await answerCb(env, cb.id, u.autoRenew ? 'تمدید خودکار روشن شد 🔁' : 'خاموش شد');
      return walletMessage(env, chat, u);
    }
    if (what.startsWith('pay:')) {
      const id = what.slice(4);
      const order = await getJSON(env, 'o:' + id, null);
      if (!order || String(order.tg) !== String(chat) || order.status !== 'await_receipt') {
        return answerCb(env, cb.id, 'سفارش پیدا نشد');
      }
      const u = await getUser(env, chat);
      if (u.wallet < order.price) {
        return answerCb(env, cb.id, 'موجودی کافی نیست — کیف پول را شارژ کن');
      }
      u.wallet -= order.price;
      await saveUser(env, u);
      const res = await approveOrder(env, order);
      if (!res.ok) {
        u.wallet += order.price;
        await saveUser(env, u);
        return answerCb(env, cb.id, res.why || 'خطا');
      }
      await finishOrder(env, order);
      await recordTx(env, {
        tg: chat, kind: order.kind === 'renew' ? 'renew' : 'buy', amount: order.price,
        days: order.days, code: res.customer.code, order: order.id, method: 'wallet',
      });
      await answerCb(env, cb.id, 'پرداخت شد ✅');
      await say(env, chat, codeMessage(res.customer,
        order.kind === 'renew' ? '♻️ <b>تمدید آنی انجام شد</b>' : '🎉 <b>اشتراک آنی فعال شد</b>'), KB.menu());

      return;
    }
    return answerCb(env, cb.id, '');
  }

  if (data.startsWith('o:online:')) {
    const id = data.slice(9);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order || String(order.tg) !== String(chat) || order.status !== 'await_receipt') {
      return answerCb(env, cb.id, 'سفارش پیدا نشد');
    }
    const base = await env.DB.get('self:url');
    if (!base) return answerCb(env, cb.id, 'درگاه تنظیم نشده');
    const authority = await zarinRequest(env, order, base + '/paycb');
    if (!authority) return answerCb(env, cb.id, 'درگاه پاسخ نداد — کارت‌به‌کارت کن');
    order.status = 'await_pay';
    order.authority = authority;
    await putJSON(env, 'o:' + id, order);
    await env.DB.put('auth:' + authority, id);
    await answerCb(env, cb.id, '');
    return say(env, chat,
      '💳 <b>پرداخت آنلاین</b>\nروی دکمه بزن و پرداخت کن؛ به‌محض تأیید درگاه، کد خودکار همین‌جا می‌آید.',
      [[{ text: RLM + '💳 رفتن به درگاه', url: 'https://payment.zarinpal.com/pg/StartPay/' + authority }]]);
  }

  if (data.startsWith('d:ask:')) {
    const id = data.slice(6);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order || String(order.tg) !== String(chat)) return answerCb(env, cb.id, 'سفارش پیدا نشد');
    await answerCb(env, cb.id, '');
    await putJSON(env, 's:' + chat, { step: 'discount', order: id });
    return say(env, chat, '🏷 کد تخفیف را بفرست:', null);
  }

  if (data.startsWith('go:order:')) {
    const id = data.slice(9);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order || String(order.tg) !== String(chat)) return answerCb(env, cb.id, 'پیدا نشد');
    await answerCb(env, cb.id, '');
    await putJSON(env, 's:' + chat, { step: 'receipt', order: id });
    return payMessage(env, cfg, chat, order, await getUser(env, chat));
  }

  if (data.startsWith('x:order:')) {
    const id = data.slice(8);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order || (String(order.tg) !== String(chat) && !staff)) return answerCb(env, cb.id, 'پیدا نشد');
    order.status = 'cancelled';
    await putJSON(env, 'o:' + id, order);
    await env.DB.delete('open:' + order.tg);
    await putJSON(env, 's:' + order.tg, null);
    await answerCb(env, cb.id, 'لغو شد');
    return say(env, chat, 'سفارش لغو شد ✅ هر وقت خواستی دوباره شروع کن.', KB.menu());
  }

  if (data.startsWith('ap:') || data.startsWith('rj:')) {
    if (!staff) { await answerCb(env, cb.id, 'فقط مدیر'); return; }
    const id = data.slice(3);
    const order = await getJSON(env, 'o:' + id, null);
    if (!order) { await answerCb(env, cb.id, 'سفارش پیدا نشد'); return; }
    if (order.status === 'done') { await answerCb(env, cb.id, 'قبلاً انجام شده'); return; }

    if (data.startsWith('rj:')) {
      order.status = 'rejected';
      await putJSON(env, 'o:' + id, order);
      await env.DB.delete('open:' + order.tg);
      await logAdmin(env, from.id, 'rejected ' + id);
      await answerCb(env, cb.id, 'رد شد');
      if (msgId) await edit(env, chat, msgId, '❌ سفارش رد شد.\n<code>' + id + '</code>', null);
      await say(env, order.tg, 'پرداخت تأیید نشد ❌\nاگر مطمئنی مبلغ را فرستاده‌ای، رسید را دوباره با شمارهٔ سفارش بفرست.', KB.menu());
      return;
    }

    // wallet top-up: credit the wallet, no code involved
    if (order.kind === 'topup') {
      const u = await getUser(env, order.tg);
      u.wallet += order.price;
      await saveUser(env, u);
      await finishOrder(env, order);
      await recordTx(env, { tg: order.tg, kind: 'topup', amount: order.price, order: order.id, method: 'card' });
      await logAdmin(env, from.id, `topup +${order.price} for ${order.tg}`);
      await answerCb(env, cb.id, 'شارژ شد ✅');
      if (msgId) await edit(env, chat, msgId, `✅ کیف پول شارژ شد — ${money(order.price)}\nموجودی: ${money(u.wallet)}`, null);
      await say(env, order.tg, `💰 <b>کیف پولت شارژ شد</b>\n+${money(order.price)}\nموجودی: <b>${money(u.wallet)}</b>\nحالا خریدها آنی تحویل می‌شوند 🚀`, KB.menu());
      return;
    }

    const res = await approveOrder(env, order);
    if (!res.ok) { await answerCb(env, cb.id, res.why || 'خطا'); return; }
    await finishOrder(env, order);
    await recordTx(env, {
      tg: order.tg, kind: order.kind === 'renew' ? 'renew' : 'buy', amount: order.price,
      days: order.days, code: res.customer.code, order: order.id, method: 'card',
    });
    await logAdmin(env, from.id, `approved ${id} → ${res.customer.code}`);
    await answerCb(env, cb.id, 'ساخته شد ✅');
    if (msgId) {
      await edit(env, chat, msgId,
        `✅ تأیید شد — <code>${res.customer.code}</code>\n` +
        `تا ${res.customer.exp}\n` +
        `کلیدها آزاد شد (${res.pub.count} کلید)`, null);
    }
    await say(env, order.tg, codeMessage(res.customer,
      order.kind === 'renew' ? '♻️ <b>تمدید انجام شد</b>' : '🎉 <b>اشتراک فعال شد</b>'), KB.menu());
    return;
  }

  await answerCb(env, cb.id, '');
}

// ---------------------------------------------------------------- admin commands
async function adminCommand(env, chat, text, owner, from) {
  const [cmd, ...args] = text.split(/\s+/);
  const cfg = await getJSON(env, 'cfg', { prices: DEFAULT_PRICES });
  const staffOnly = ['/stats', '/find', '/list', '/users', '/user', '/txs', '/reply', '/helpadmin', '/admin'];
  if (!owner && !staffOnly.includes(cmd)) {
    await say(env, chat, 'این دستور فقط برای مالک است. (همکار: تأیید سفارش، تیکت، /stats /find /list /users /txs)', null);
    return true;
  }

  switch (cmd) {
    case '/admin':
    case '/helpadmin': {
      await say(env, chat, `<b>دستورهای مدیر</b>

<b>فروش و کد</b>
/new &lt;اسم&gt; &lt;روز&gt; — کد دستی (بدون پرداخت)
/renew &lt;code&gt; &lt;روز&gt; — تمدید دستی
/ban &lt;code&gt; · /unban &lt;code&gt;
/setexp &lt;code&gt; &lt;YYYY-MM-DD&gt;
/find &lt;code|اسم&gt; · /list [n]

<b>پول</b>
/price &lt;روز&gt; &lt;تومان&gt; — قیمت/پلن تازه (مثلاً /price 45 320000)
/plan &lt;روز&gt; on|off — نمایش/پنهان کردن پلن
/prices — جدول قیمت‌ها
/card &lt;شماره&gt; · /cardname &lt;اسم&gt;
/credit &lt;id&gt; &lt;مبلغ&gt; — اعتبار هدیه به کیف پول
/refund &lt;id&gt; &lt;مبلغ&gt; — بازگشت وجه به کیف پول
/disc new &lt;CODE&gt; &lt;20%|50000&gt; [سقف] — کد تخفیف
/disc list · /disc del &lt;CODE&gt; · /disc off|on &lt;CODE&gt;
/txs [n] — تراکنش‌ها · /report — فروش امروز/۷/۳۰ روز

<b>کاربرها</b>
/users [n] · /user &lt;id&gt;
/banuser &lt;id&gt; · /unbanuser &lt;id&gt;
/reply &lt;id&gt; &lt;متن&gt; — پاسخ تیکت (یا روی پیام تیکت ریپلای کن)

<b>اپ و اطلاع‌رسانی</b>
فایل APK را بفرست → ثبت می‌شود؛ مشتری با /apk می‌گیرد
/outage &lt;متن&gt; — اعلام اختلال به همه · /outage off
/broadcast &lt;متن&gt; — پیام همگانی

<b>سیستم</b>
/stats — آمار · /log [n] — گزارش کار مدیرها
/publish — ارسال users.json به گیت‌هاب
/export &lt;PANEL_PASS&gt; — پشتیبان · /import (فایل JSON)
همکار‌ها: HELPERS را در Variables بگذار (id ها با کاما)`, null);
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
      if (!planDays(cfg).includes(days)) { await say(env, chat, 'روزها: ' + planDays(cfg).join(', '), null); return true; }
      const res = await approveOrder(env, { kind: 'new', name, days, tg: '', price: 0 });
      await logAdmin(env, from.id, `/new ${name} ${days} → ${res.customer.code}`);
      await say(env, chat, `کد: <code>${res.customer.code}</code>\nتا <b>${res.customer.exp}</b>\n` +
        (res.pub.ok ? `users.json: ${res.pub.count} کلید` : '⚠️ users.json ساخته نشد'), null);
      return true;
    }

    case '/renew': {
      const code = (args[0] || '').toUpperCase();
      const days = Number(args[1] || 30);
      const res = await approveOrder(env, { kind: 'renew', code, days, tg: '', price: 0 });
      if (!res.ok) await say(env, chat, res.why || 'خطا', null);
      else {
        await logAdmin(env, from.id, `/renew ${code} +${days}`);
        await say(env, chat, `تمدید شد: <code>${res.customer.code}</code> تا <b>${res.customer.exp}</b>`, null);
      }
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
      await logAdmin(env, from.id, `${cmd} ${code}`);
      await say(env, chat, (c.active ? '✅ فعال شد: ' : '⛔️ باطل شد: ') + `<code>${c.code}</code>`, null);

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
      await logAdmin(env, from.id, `/setexp ${code} ${exp}`);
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
      const amount = Number(enDigits(args[1] || ''));
      if (!days || days < 1 || days > 3650 || !amount) { await say(env, chat, 'قالب: /price 30 250000 (روز تازه هم می‌شود ساخت)', null); return true; }
      cfg.prices = cfg.prices || {};
      cfg.prices[String(days)] = amount;
      await putJSON(env, 'cfg', cfg);
      await logAdmin(env, from.id, `/price ${days} ${amount}`);
      await say(env, chat, `قیمت ${faNum(days)} روز = ${money(amount)}`, null);
      return true;
    }

    case '/plan': {
      const days = Number(args[0]);
      const onoff = args[1];
      if (!planDays(cfg).includes(days) || !['on', 'off'].includes(onoff)) {
        await say(env, chat, 'قالب: /plan 30 off (پنهان) یا /plan 30 on (نمایش)', null); return true;
      }
      cfg.hidden = (cfg.hidden || []).filter((d) => d !== days);
      if (onoff === 'off') cfg.hidden.push(days);
      await putJSON(env, 'cfg', cfg);
      await logAdmin(env, from.id, `/plan ${days} ${onoff}`);
      await say(env, chat, `پلن ${faNum(days)} روز ${onoff === 'off' ? 'پنهان شد 🙈' : 'نمایش داده می‌شود 👁'}`, null);
      return true;
    }

    case '/prices': {
      const rows = planDays(cfg).map((d) => `${faNum(d)} روز: ${money(cfg.prices[String(d)] ?? DEFAULT_PRICES[String(d)])}` +
        ((cfg.hidden || []).includes(d) ? ' (پنهان)' : ''));
      await say(env, chat, '<b>قیمت‌ها</b>\n' + rows.join('\n') +
        `\n\nکارت: <code>${esc(cfg.card || '—')}</code> — ${esc(cfg.cardName || '')}`, null);
      return true;
    }

    case '/card': {
      cfg.card = args.join(' ');
      await putJSON(env, 'cfg', cfg);
      await logAdmin(env, from.id, '/card changed');
      await say(env, chat, 'کارت ثبت شد: <code>' + esc(cfg.card) + '</code>', null);
      return true;
    }

    case '/cardname': {
      cfg.cardName = args.join(' ');
      await putJSON(env, 'cfg', cfg);
      await logAdmin(env, from.id, '/cardname changed');
      await say(env, chat, 'به نام: <b>' + esc(cfg.cardName) + '</b>', null);
      return true;
    }

    case '/credit':
    case '/refund': {
      const id = args[0];
      const amount = Number(enDigits(args[1] || ''));
      if (!id || !amount || amount <= 0) { await say(env, chat, `قالب: ${cmd} &lt;id&gt; &lt;مبلغ&gt;`, null); return true; }
      const u = await getUser(env, id);
      u.wallet += amount;
      await saveUser(env, u);
      await recordTx(env, {
        tg: id, kind: cmd === '/refund' ? 'refund' : 'credit', amount,
        method: 'admin', note: args.slice(2).join(' '),
      });
      await logAdmin(env, from.id, `${cmd} +${amount} for ${id}`);
      await say(env, chat, `${cmd === '/refund' ? '↩️ بازگشت وجه' : '🎁 اعتبار'}: ${money(amount)} به کیف پول <code>${id}</code> رفت.\nموجودی: ${money(u.wallet)}`, null);
      await say(env, id, `${cmd === '/refund' ? '↩️ <b>بازگشت وجه</b>' : '🎁 <b>اعتبار هدیه</b>'}: ${money(amount)} به کیف پولت اضافه شد.\nموجودی: <b>${money(u.wallet)}</b>`, KB.menu());
      return true;
    }

    case '/disc': {
      const sub = args[0];
      if (sub === 'new') {
        const code = (args[1] || '').toUpperCase().replace(/[^A-Z0-9_-]/g, '');
        const vRaw = args[2] || '';
        const maxUses = Number(args[3] || 0);
        const percent = vRaw.endsWith('%');
        const value = Number(enDigits(vRaw.replace('%', '')));
        if (!code || !value || value <= 0 || (percent && value > 90)) {
          await say(env, chat, 'قالب: /disc new NOROZ 20% 50 (درصدی) یا /disc new YALDA 50000 100 (مبلغی)', null);
          return true;
        }
        await putJSON(env, 'disc:' + code, { code, type: percent ? 'percent' : 'fixed', value, maxUses, used: 0, active: true });
        await logAdmin(env, from.id, `/disc new ${code} ${vRaw}`);
        await say(env, chat, `🏷 کد تخفیف <code>${code}</code> ساخته شد — ${percent ? faNum(value) + '٪' : money(value)}${maxUses ? ' · سقف ' + faNum(maxUses) + ' بار' : ''}`, null);
        return true;
      }
      if (sub === 'list') {
        const keys = await listKeys(env, 'disc:');
        if (!keys.length) { await say(env, chat, 'کد تخفیفی نیست.', null); return true; }
        const lines = [];
        for (const k of keys) {
          const d = await getJSON(env, k, null);
          if (d) lines.push(`<code>${d.code}</code> — ${d.type === 'percent' ? faNum(d.value) + '٪' : money(d.value)} — استفاده ${faNum(d.used || 0)}${d.maxUses ? '/' + faNum(d.maxUses) : ''}${d.active === false ? ' ⛔️' : ''}`);
        }
        await say(env, chat, lines.join('\n'), null);
        return true;
      }
      if (sub === 'del') {
        await env.DB.delete('disc:' + (args[1] || '').toUpperCase());
        await logAdmin(env, from.id, `/disc del ${args[1]}`);
        await say(env, chat, 'حذف شد.', null);
        return true;
      }
      if (sub === 'off' || sub === 'on') {
        const d = await getJSON(env, 'disc:' + (args[1] || '').toUpperCase(), null);
        if (!d) { await say(env, chat, 'پیدا نشد.', null); return true; }
        d.active = sub === 'on';
        await putJSON(env, 'disc:' + d.code, d);
        await logAdmin(env, from.id, `/disc ${sub} ${d.code}`);
        await say(env, chat, d.active ? 'فعال شد ✅' : 'غیرفعال شد ⛔️', null);
        return true;
      }
      await say(env, chat, '/disc new|list|del|off|on', null);
      return true;
    }

    case '/txs': {
      const n = Math.min(30, Number(args[0] || 10));
      const keys = (await listKeys(env, 'tx:')).slice(-n).reverse();
      if (!keys.length) { await say(env, chat, 'تراکنشی نیست.', null); return true; }
      const lines = [];
      for (const k of keys) {
        const t = await getJSON(env, k, null);
        if (!t) continue;
        const d = new Date(t.ts).toISOString().slice(0, 16).replace('T', ' ');
        lines.push(`${TX_FA[t.kind] || t.kind} — ${money(t.amount)} — id ${t.tg || '—'} — ${t.method || ''} — ${d}`);
      }
      await say(env, chat, lines.join('\n'), null);
      return true;
    }

    case '/report': {
      const sums = await salesReport(env);
      const lines = Object.entries(sums).map(([p, s]) =>
        `<b>${p}</b>: فروش ${money(s.sale)} · شارژ ${money(s.topup)} · بازگشت ${money(s.refund)} · ${faNum(s.n)} تراکنش`);
      await say(env, chat, '📈 <b>گزارش فروش</b>\n\n' + lines.join('\n'), null);
      return true;
    }

    case '/users': {
      const n = Math.min(30, Number(args[0] || 10));
      const keys = await listKeys(env, 'u:');
      const users = [];
      for (const k of keys) { const u = await getJSON(env, k, null); if (u) users.push(u); }
      users.sort((a, b) => String(b.joined || '').localeCompare(String(a.joined || '')));
      const lines = users.slice(0, n).map((u) =>
        `<code>${u.id}</code> — ${esc(u.name || '—')} — 💰 ${money(u.wallet)}${u.banned ? ' ⛔️' : ''}${u.autoRenew ? ' 🔁' : ''}`);
      await say(env, chat, `👥 <b>${faNum(users.length)} کاربر</b>\n\n` + (lines.join('\n') || 'خالی'), null);
      return true;
    }

    case '/user': {
      const id = args[0];
      if (!id) { await say(env, chat, 'قالب: /user &lt;id&gt;', null); return true; }
      const u = await getUser(env, id);
      const mine = await getJSON(env, 'tg:' + id, []);
      const codes = [];
      for (const h of mine) {
        const c = await getJSON(env, custKey(h), null);
        if (c) codes.push(`<code>${c.code}</code> — تا ${c.exp}${c.active === false ? ' ⛔️' : ''}`);
      }
      const txs = await userTxs(env, id, 5);
      await say(env, chat,
        `👤 <b>${esc(u.name || '—')}</b> @${esc(u.username || '—')}\nid: <code>${u.id}</code> — عضویت ${u.joined || '—'}\n` +
        `💰 ${money(u.wallet)} — ${u.banned ? '⛔️ مسدود' : '✅ آزاد'} — تمدید خودکار ${u.autoRenew ? '🔁' : '—'}\n\n` +
        (codes.join('\n') || 'اشتراکی ندارد') + '\n\n' +
        (txs.map((t) => `${TX_FA[t.kind] || t.kind} ${money(t.amount)}`).join('\n') || 'تراکنشی ندارد'), null);
      return true;
    }

    case '/banuser':
    case '/unbanuser': {
      const id = args[0];
      if (!id) { await say(env, chat, `قالب: ${cmd} &lt;id&gt;`, null); return true; }
      const u = await getUser(env, id);
      u.banned = cmd === '/banuser';
      await saveUser(env, u);
      await logAdmin(env, from.id, `${cmd} ${id}`);
      await say(env, chat, u.banned ? `⛔️ کاربر ${id} مسدود شد.` : `✅ کاربر ${id} آزاد شد.`, null);
      return true;
    }

    case '/reply': {
      const id = args[0];
      const body = args.slice(1).join(' ');
      if (!id || !body) { await say(env, chat, 'قالب: /reply &lt;id&gt; &lt;متن&gt;', null); return true; }
      await say(env, id, '🎧 <b>پاسخ پشتیبانی:</b>\n\n' + esc(body), KB.menu());
      await logAdmin(env, from.id, 'reply to ' + id);
      await say(env, chat, 'فرستاده شد ✅', null);
      return true;
    }

    case '/outage': {
      const body = args.join(' ');
      if (!body) { await say(env, chat, 'قالب: /outage &lt;متن&gt; یا /outage off', null); return true; }
      cfg.outage = body === 'off' ? '' : body.slice(0, 200);
      await putJSON(env, 'cfg', cfg);
      await logAdmin(env, from.id, '/outage ' + (cfg.outage || 'off'));
      const keys = await listKeys(env, 'tg:');
      let sent = 0;
      for (const k of keys) {
        const r = await say(env, k.slice(3), cfg.outage ? '⚠️ <b>اختلال:</b> ' + esc(cfg.outage) : '✅ اختلال برطرف شد.', null);
        if (r.ok) sent++;
      }
      await say(env, chat, `به ${faNum(sent)} نفر اطلاع داده شد.`, null);
      return true;
    }

    case '/log': {
      const n = Math.min(30, Number(args[0] || 12));
      const log = (await getJSON(env, 'alog', [])).slice(-n).reverse();
      if (!log.length) { await say(env, chat, 'گزارشی نیست.', null); return true; }
      await say(env, chat, log.map((e) => {
        const d = new Date(e.ts).toISOString().slice(5, 16).replace('T', ' ');
        return `${d} — ${e.who} — ${esc(e.act)}`;
      }).join('\n'), null);
      return true;
    }

    case '/publish': {
      const pub = await publish(env);
      await logAdmin(env, from.id, '/publish');
      await say(env, chat, pub.ok
        ? `users.json آماده شد — ${faNum(pub.count)} کلید.\ncollect-configs هر ۱۵ دقیقه خودکار آن را از خود ربات می‌گیرد؛ کاری لازم نیست.`
        : '⚠️ ' + esc(pub.why || 'خطا'), null);
      return true;
    }

    case '/export': {
      if (args[0] !== env.PANEL_PASS) { await say(env, chat, 'رمز پنل لازم است: /export &lt;PANEL_PASS&gt;', null); return true; }
      const list = await allCustomers(env);
      const users = [];
      for (const k of await listKeys(env, 'u:')) { const u = await getJSON(env, k, null); if (u) users.push(u); }
      const doc = JSON.stringify({ version: 4, saved: new Date().toISOString(), customers: list, users }, null, 1);
      const fd = new FormData();
      fd.append('chat_id', chat);
      fd.append('document', new Blob([doc], { type: 'application/json' }), 'jungleman-backup.json');
      await fetch(`${API}${env.BOT_TOKEN}/sendDocument`, { method: 'POST', body: fd });
      await logAdmin(env, from.id, '/export');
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
      await logAdmin(env, from.id, '/broadcast ' + text2.slice(0, 60));
      await say(env, chat, `به ${faNum(sent)} نفر فرستادم.`, null);
      return true;
    }

    default:
      return false;
  }
}

export { HELP, KB, DEFAULT_PRICES, OWNER };
