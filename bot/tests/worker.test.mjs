/**
 * Runs the whole Worker without Cloudflare: fake KV, fake Telegram, fake GitHub.
 *
 *     node bot/tests/worker.test.mjs
 *
 * No dependencies. Exit code 0 = everything green.
 */
import worker, { sha256, rtl, DAYS, newCode, normalizeCode, addDaysIso, daysLeft } from '../worker.js';

// ---------------------------------------------------------------- fake KV
class KV {
  constructor() { this.m = new Map(); }
  async get(k) { return this.m.has(k) ? this.m.get(k) : null; }
  async put(k, v) { if (v == null) { this.m.delete(k); return; } this.m.set(k, String(v)); }
  async delete(k) { this.m.delete(k); }
  async list({ prefix = '', cursor, limit = 1000 } = {}) {
    const all = [...this.m.keys()].filter((k) => k.startsWith(prefix)).sort();
    const start = Number(cursor || 0);
    const slice = all.slice(start, start + limit);
    const next = start + limit;
    return { keys: slice.map((name) => ({ name })), list_complete: next >= all.length, cursor: String(next) };
  }
}

// ---------------------------------------------------------------- fake network
const calls = [];
let ghFile = null;
let importPayload = '{}';
globalThis.fetch = async (url, opts = {}) => {
  const u = String(url);
  const body = opts.body && typeof opts.body === 'string' ? (() => { try { return JSON.parse(opts.body); } catch { return null; } })() : null;
  if (u.startsWith('https://api.telegram.org/file/')) return new Response(importPayload);
  if (u.startsWith('https://api.telegram.org/')) {
    const method = u.split('/').pop();
    const b = body || {};
    calls.push({ method, body: b, url: u });
    if (method === 'getFile') return new Response(JSON.stringify({ ok: true, result: { file_path: 'documents/x.json' } }));
    if (method === 'sendPhoto') {
      return new Response(JSON.stringify({ ok: true, result: { message_id: calls.length, photo: [{ file_id: 'p_small' }, { file_id: 'p_' + calls.length }] } }), { headers: { 'content-type': 'application/json' } });
    }
    return new Response(JSON.stringify({ ok: true, result: { message_id: calls.length } }), { headers: { 'content-type': 'application/json' } });
  }
  if (u.includes('api.github.com')) {
    if (!opts.method || opts.method === 'GET') {
      return ghFile ? new Response(JSON.stringify({ sha: 'sha' + ghFile.length })) : new Response('{"message":"Not Found"}', { status: 404 });
    }
    if (opts.method === 'PUT') {
      ghFile = Buffer.from(body.content, 'base64').toString('utf8');
      return new Response('{"content":{}}', { headers: { 'content-type': 'application/json' } });
    }
  }
  throw new Error('unexpected fetch ' + u);
};

const env = {
  BOT_TOKEN: 'TEST', ADMIN_ID: '999', WEBHOOK_SECRET: 's3cret', GH_TOKEN: 'gh',
  GH_REPO: 'biigprojject/myvpn', GH_PATH: 'users.json', INGEST_SECRET: 'ing3st',
  CARD: '6037-1111-2222-3333', CARD_NAME: 'Ali', PANEL_PASS: 'pp', DB: new KV(),
};

let pass = 0, fail = 0;
const ok = (name, cond, extra) => {
  cond ? pass++ : fail++;
  console.log((cond ? 'PASS' : 'FAIL') + ' | ' + name + (extra !== undefined ? '  [' + extra + ']' : ''));
};
const post = (update, secret = 's3cret') => worker.fetch(new Request('https://bot.example/tg', {
  method: 'POST', headers: { 'content-type': 'application/json', 'x-telegram-bot-api-secret-token': secret },
  body: JSON.stringify(update),
}), env);
const GET = (p) => worker.fetch(new Request('https://bot.example' + p), env);
const POST = (p, body, h = {}) => worker.fetch(new Request('https://bot.example' + p, { method: 'POST', body, headers: h }), env);
const msg = (chat, text, extra = {}) => ({ message: { message_id: 1, chat: { id: chat }, from: { id: chat, username: 'u' + chat }, text, ...extra } });
const doc = (chat, name, fid = 'DOC1') => ({ message: { message_id: 3, chat: { id: chat }, from: { id: chat }, document: { file_id: fid, file_name: name } } });
const cb = (chat, data, fromId = chat) => ({ callback_query: { id: 'cb', from: { id: fromId }, data, message: { message_id: 5, chat: { id: chat } } } });
const last = (m) => [...calls].reverse().find((c) => c.method === m);
const lastText = (m = 'sendMessage') => (last(m) || {}).body?.text || '';
const kbFlat = (b) => (b?.reply_markup?.inline_keyboard || []).flat();
const codeRe = /JM-[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}/;

// ---------------------------------------------------------------- basics
console.log('--- routes');
ok('wrong webhook secret is refused', (await post({}, 'nope')).status === 403);
ok('health route', (await (await GET('/')).text()).includes('running'));
ok('/ping', (await (await GET('/ping')).json()).pong === true);
let r = await GET('/init?secret=s3cret');
const initJson = await r.json();
ok('/init registers the webhook', initJson.ok === true && initJson.hook === 'https://bot.example/tg');

// ---------------------------------------------------------------- RTL hygiene
console.log('--- right-to-left text');
const sample = rtl('سلام ECU test\nSAVE ← UPDATE\n\nخط سوم');
ok('every non-empty line starts with a right-to-left mark',
  sample.split('\n').filter((l) => l.trim()).every((l) => l.startsWith('\u200F')), JSON.stringify(sample.slice(0, 12)));
await post(msg(555, '/start'));
const startText = lastText();
ok('/start is a tidy RTL bubble', startText.startsWith('\u200F') &&
  startText.split('\n').filter((l) => l.trim()).every((l) => l.startsWith('\u200F')));
ok('menu has 8 buttons', kbFlat(last('sendMessage').body).length === 8, kbFlat(last('sendMessage').body).length);
ok('buttons carry a right-to-left mark', kbFlat(last('sendMessage').body).every((b) => b.text.startsWith('\u200F')));

// ---------------------------------------------------------------- buy flow
console.log('--- /info (used by the app drawer)');
{
  const r = await GET('/info');
  const j = await r.json();
  ok('/info answers without a secret', r.status === 200 && j.ok === true, JSON.stringify(j).slice(0, 120));
  ok('/info has a bot field', typeof j.bot === 'string', String(j.bot));
  await env.DB.put('bot:username', 'jungleman_vpn_bot');
  const j2 = await (await GET('/info')).json();
  ok('/info prefers the cached handle', j2.bot === 'jungleman_vpn_bot', j2.bot);
  await env.DB.delete('bot:username');
}

console.log('--- purchase');
await post(cb(555, 'm:buy'));
const planBtns = kbFlat(last('editMessageText').body);
ok('11 durations offered', planBtns.length === DAYS.length, planBtns.length);
await post(cb(555, 'b:new:30'));
ok('asks for a username only', /نام کاربری/.test(lastText()) && !/شمارهٔ موبایل/.test(lastText()), lastText().replace(/\s+/g, ' ').slice(0, 60));
await post(msg(555, 'jungle_ali'));
const pay = lastText();
ok('payment shows card, name and amount', pay.includes('6037-1111-2222-3333') && /۲۵۰٬۰۰۰ تومان/.test(pay), pay.replace(/\s+/g, ' ').slice(0, 60));
const orderId = calls.filter((c) => c.method === 'sendMessage').pop().body.text.match(/<code>(o[a-z0-9]+)<\/code>/)[1];

await post({ message: { message_id: 2, chat: { id: 555 }, from: { id: 555 }, photo: [{ file_id: 'small' }, { file_id: 'BIG' }] } });
ok('receipt goes to the admin with two buttons', !!last('sendPhoto') && String(last('sendPhoto').body.chat_id) === '999' &&
  (last('sendPhoto').body.reply_markup.inline_keyboard[0] || []).length === 2);
ok('customer is told to wait', /رسید/.test(lastText()));

await post(cb(555, 'ap:' + orderId, 555));
ok('a customer cannot approve', /مدیر/.test(last('answerCallbackQuery').body.text || ''));

calls.length = 0;
await post(cb(999, 'ap:' + orderId, 999));
const delivered = calls.find((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '555');
const code = (delivered.body.text.match(codeRe) || [])[0];
ok('customer receives the code', !!code, code);
ok('message explains the 2.9 screen', /کد اشتراک/.test(delivered.body.text) && /CONNECT/.test(delivered.body.text) && /\/apk/.test(delivered.body.text));
const h = await sha256(code);
const published = JSON.parse(ghFile);
ok('users.json carries the hash only', published.keys.some((k) => k.h === h) && !codeRe.test(ghFile));
ok('owner key survives', published.keys.some((k) => k.h.startsWith('42d83d90')));

// ---------------------------------------------------------------- no GitHub round-trip needed
console.log('--- codes work instantly (no workflow run)');
let chk = await (await GET('/check?code=' + code)).json();
ok('/check says ok right away', chk.state === 'ok', JSON.stringify(chk));
await post(msg(999, '/ban ' + code));
chk = await (await GET('/check?code=' + code)).json();
ok('/ban takes effect immediately', chk.state === 'revoked');
ok('/sub is closed at once', (await GET('/sub?code=' + code)).status === 403);
await post(msg(999, '/unban ' + code));
ok('/unban restores it', (await (await GET('/check?code=' + code)).json()).state === 'ok');

// ---------------------------------------------------------------- list delivery
console.log('--- list gate');
ok('/ingest needs the secret', (await POST('/ingest', 'vless://x')).status === 403);
const list = 'vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?security=reality&sni=a.com#s1\nvless://66666666-7777-8888-9999-000000000000@5.6.7.8:443?security=tls&sni=b.com#s2\n';
ok('/ingest stores it', (await (await POST('/ingest', list, { 'x-ingest-secret': 'ing3st' })).json()).count === 2);
const sub = await GET('/sub?code=' + code);
ok('/sub serves a live code', sub.status === 200 && (await sub.text()).includes('vless://1111'));
ok('/sub forbids an unknown code', (await GET('/sub?code=JM-ZZZZ-ZZZZ-ZZZZ')).status === 403);
ok('/sub forbids no code', (await GET('/sub')).status === 403);

// ---------------------------------------------------------------- apk + guide
console.log('--- apk + picture guide');
await post(msg(555, '/apk'));
ok('no APK yet → friendly message', /آماده نیست/.test(lastText()), lastText().replace(/\s+/g, ' ').slice(0, 40));
await post(doc(999, 'JungleMan-2.9.apk', 'APKFILE'));
ok('admin upload registers the APK', /ثبت شد/.test(lastText()));
await post(msg(555, '/apk'));
ok('customer gets the stored APK', last('sendDocument')?.body?.document === 'APKFILE', last('sendDocument')?.body?.document);
ok('APK caption explains what to do', /نصب/.test(last('sendDocument').body.caption));

calls.length = 0;
await post(msg(555, '/guide'));
const photos = calls.filter((c) => c.method === 'sendPhoto');
ok('guide sends five pictures', photos.length === 5, photos.length);
ok('every step has a Persian caption', photos.every((p) => /قدم/.test(p.body.caption)));
ok('first run uses public URLs', String(photos[0].body.photo).includes('/bot/guide/step1.jpg'), photos[0].body.photo);
ok('file ids are cached for later', !!(await env.DB.get('g:v2:1')));
calls.length = 0;
await post(msg(556, '/guide'));
ok('second run reuses the cached file id', calls.filter((c) => c.method === 'sendPhoto')[0].body.photo === 'p_' + 23 ||
  String(calls.filter((c) => c.method === 'sendPhoto')[0].body.photo).startsWith('p_'),
  calls.filter((c) => c.method === 'sendPhoto')[0].body.photo);

// ---------------------------------------------------------------- admin tools
console.log('--- admin');
calls.length = 0; await post(msg(999, '/stats'));
ok('/stats', /کل/.test(lastText()), lastText().replace(/\s+/g, ' ').slice(0, 50));
calls.length = 0; await post(msg(999, '/new manual 5'));
const manual = lastText().match(codeRe)[0];
ok('/new mints a code', !!manual, manual);
calls.length = 0; await post(msg(999, '/prices'));
ok('/prices lists 11 durations', (lastText().match(/روز:/g) || []).length === 11);
calls.length = 0; await post(msg(999, '/export wrong'));
ok('/export needs the panel password', /رمز/.test(lastText()));
calls.length = 0; await post(msg(999, '/find ' + manual));
ok('/find', lastText().includes(manual));
calls.length = 0; await post(msg(555, '/ban ' + code));
ok('customers cannot ban', !/باطل شد/.test(lastText()));

// ---------------------------------------------------------------- import
console.log('--- migrate from the panel');
importPayload = JSON.stringify({
  version: 3,
  customers: [
    { name: 'panel one', code: 'JM-AAAA-BBBB-CCCD', exp: '2027-03-01', active: true, price: 120000 },
    { name: 'panel two', code: 'jm-eeee-ffff-ggg2', exp: '2027-04-01', active: false },
    { name: 'dup', code },
  ],
});
const hEEEE = await sha256(normalizeCode('jm-eeee-ffff-ggg2'));
calls.length = 0;
await post(doc(999, 'jungleman-backup.json', 'BK1'));
ok('import merges, skips duplicates', /<b>۲<\/b> کد تازه/.test(lastText()), lastText().replace(/\s+/g, ' ').slice(0, 50));
const afterImport = JSON.parse(ghFile);
ok('lowercase codes are normalized', afterImport.keys.some((k) => k.h === hEEEE));
ok('imported inactive stays inactive', afterImport.keys.find((k) => k.h === hEEEE).active === false);

// ---------------------------------------------------------------- wallet + instant delivery
console.log('--- wallet, top-up, instant pay');
await post(msg(600, '/start'));
await post(cb(600, 'm:wallet'));
ok('wallet shows balance', /موجودی/.test(lastText()));
await post(cb(600, 'w:top'));
await post(msg(600, '۵۰۰۰۰۰'));   // Persian digits accepted
const topPay = lastText();
ok('top-up asks for card payment', /۵۰۰٬۰۰۰/.test(topPay) && /6037-1111/.test(topPay), topPay.replace(/\s+/g, ' ').slice(0, 60));
const topId = topPay.match(/<code>(o[a-z0-9]+)<\/code>/)[1];
await post({ message: { message_id: 9, chat: { id: 600 }, from: { id: 600 }, photo: [{ file_id: 'TOP' }] } });
calls.length = 0;
await post(cb(999, 'ap:' + topId, 999));
const u600 = JSON.parse(await env.DB.get('u:600'));
ok('top-up credits the wallet', u600.wallet === 500000, u600.wallet);
ok('user is told the wallet is charged', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '600' && /شارژ شد/.test(c.body.text)));

await post(cb(600, 'm:buy'));
await post(cb(600, 'b:new:1'));
await post(msg(600, 'wallet_buyer'));
const payBtns = kbFlat(last('sendMessage').body);
ok('wallet-pay button offered when balance covers price', payBtns.some((b) => b.callback_data.startsWith('w:pay:')));
const wOrder = lastText().match(/<code>(o[a-z0-9]+)<\/code>/)[1];
calls.length = 0;
await post(cb(600, 'w:pay:' + wOrder));
ok('wallet pay delivers the code instantly', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '600' && codeRe.test(c.body.text)));
const u600b = JSON.parse(await env.DB.get('u:600'));
ok('wallet debited exactly the price', u600b.wallet === 480000, u600b.wallet);
ok('no open order left after instant pay', !(await env.DB.get('open:600')));

// ---------------------------------------------------------------- discounts
console.log('--- discount codes');
await post(msg(999, '/disc new TEST20 20% 5'));
ok('discount created', /TEST20/.test(lastText()));
await post(cb(610, 'm:buy'));
await post(cb(610, 'b:new:30'));
await post(msg(610, 'disc_buyer'));
const dOrder = lastText().match(/<code>(o[a-z0-9]+)<\/code>/)[1];
await post(cb(610, 'd:ask:' + dOrder));
calls.length = 0;
await post(msg(610, 'TEST20'));
ok('discount reduces the price 20%', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '610' && /۲۰۰٬۰۰۰/.test(c.body.text)));
ok('usage counted only after payment', (JSON.parse(await env.DB.get('disc:TEST20')).used || 0) === 0);
await post({ message: { message_id: 11, chat: { id: 610 }, from: { id: 610 }, photo: [{ file_id: 'DR' }] } });
await post(cb(999, 'ap:' + dOrder, 999));
ok('usage counted on approval', JSON.parse(await env.DB.get('disc:TEST20')).used === 1);

// ---------------------------------------------------------------- duplicate orders
console.log('--- duplicate orders blocked');
await post(cb(620, 'm:buy'));
await post(cb(620, 'b:new:30'));
await post(msg(620, 'first'));
const openId = lastText().match(/<code>(o[a-z0-9]+)<\/code>/)[1];
calls.length = 0;
await post(cb(620, 'm:buy'));
const blockedTxt = (last('editMessageText') || last('sendMessage')).body.text;
ok('second buy is blocked while an order is open', /سفارش باز/.test(blockedTxt), blockedTxt.replace(/\s+/g, ' ').slice(0, 50));
await post(cb(620, 'x:order:' + openId));
ok('cancel clears the open order', !(await env.DB.get('open:620')));

// ---------------------------------------------------------------- tickets
console.log('--- support tickets');
await post(cb(630, 'm:support'));
calls.length = 0;
await post(msg(630, 'سلام، وصل نمیشه'));
const tk = calls.find((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '999' && /تیکت/.test(c.body.text));
ok('ticket forwarded to admin', !!tk);
const tkMsgId = calls.indexOf(tk) + 1;   // fake Telegram: message_id = calls.length
calls.length = 0;
await post({ message: { message_id: 50, chat: { id: 999 }, from: { id: 999 }, text: 'UPDATE را بزن دوست من', reply_to_message: { message_id: tkMsgId } } });
ok('admin reply reaches the customer', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '630' && /پاسخ پشتیبانی/.test(c.body.text)));

// ---------------------------------------------------------------- user ban + money admin
console.log('--- user ban + money admin');
await post(msg(999, '/banuser 640'));
calls.length = 0;
await post(msg(640, '/start'));
ok('banned user gets one clear sentence', /مسدود/.test(lastText()) && !/جنگل‌من/.test(lastText()));
await post(msg(999, '/unbanuser 640'));
calls.length = 0;
await post(msg(640, '/start'));
ok('unban restores the menu', kbFlat(last('sendMessage').body).length === 8);
await post(msg(999, '/refund 600 10000'));
ok('refund credits wallet', JSON.parse(await env.DB.get('u:600')).wallet === 490000);
calls.length = 0; await post(msg(999, '/report'));
ok('/report sums sales', /گزارش فروش/.test(lastText()) && /فروش/.test(lastText()));
calls.length = 0; await post(msg(999, '/txs'));
ok('/txs lists transactions', /شارژ کیف پول|خرید/.test(lastText()));
calls.length = 0; await post(msg(999, '/users'));
ok('/users lists registered users', /کاربر/.test(lastText()));
calls.length = 0; await post(msg(999, '/log'));
ok('/log shows admin activity', /approved|topup|refund/.test(lastText()));

// ---------------------------------------------------------------- outage + plans
console.log('--- outage + plan management');
await post(msg(999, '/outage سرورهای ترکیه قطع است'));
ok('/info carries the outage notice', /ترکیه/.test((await (await GET('/info')).json()).outage || ''));
await post(msg(999, '/outage off'));
ok('outage cleared', ((await (await GET('/info')).json()).outage || '') === '');
await post(msg(999, '/price 45 320000'));
await post(cb(650, 'm:buy'));
ok('custom 45-day plan appears', kbFlat(last('editMessageText').body).some((b) => b.callback_data === 'b:new:45'));
await post(msg(999, '/plan 45 off'));
await post(cb(650, 'm:buy'));
ok('hidden plan disappears', !kbFlat(last('editMessageText').body).some((b) => b.callback_data === 'b:new:45'));
await post(msg(999, '/plan 45 on'));

// ---------------------------------------------------------------- helper roles
console.log('--- helper roles');
env.HELPERS = '700';
await post(cb(660, 'm:buy'));
await post(cb(660, 'b:new:5'));
await post(msg(660, 'helper_test'));
const hOrder = lastText().match(/<code>(o[a-z0-9]+)<\/code>/)[1];
calls.length = 0;
await post(cb(700, 'ap:' + hOrder, 700));
ok('helper can approve orders', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '660' && codeRe.test(c.body.text)));
calls.length = 0;
await post(msg(700, '/ban JM-AAAA-BBBB-CCCD'));
ok('helper cannot ban codes', /فقط برای مالک/.test(lastText()));
delete env.HELPERS;

// ---------------------------------------------------------------- cron
console.log('--- cron: reminders, auto-renew, backup');
const code777 = newCode();
const h777 = await sha256(code777);
await env.DB.put('c:' + h777, JSON.stringify({ code: code777, h: h777, exp: addDaysIso(1), active: true, name: 'cron777', tg: '777', price: 0, created: '2026-11-01', lastDays: 30 }));
await env.DB.put('u:777', JSON.stringify({ id: '777', name: 'cron', wallet: 0, banned: false, autoRenew: false, joined: '2026-11-01' }));
const code888 = newCode();
const h888 = await sha256(code888);
await env.DB.put('c:' + h888, JSON.stringify({ code: code888, h: h888, exp: addDaysIso(1), active: true, name: 'cron888', tg: '888', price: 0, created: '2026-11-01', lastDays: 30 }));
await env.DB.put('u:888', JSON.stringify({ id: '888', name: 'auto', wallet: 300000, banned: false, autoRenew: true, joined: '2026-11-01' }));
await env.DB.delete('backup:last');
calls.length = 0;
await worker.scheduled({ cron: '0 * * * *' }, env, { waitUntil: () => {} });
ok('expiry reminder sent', calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '777' && /روز/.test(c.body.text)));
ok('auto-renew extended the code', daysLeft(JSON.parse(await env.DB.get('c:' + h888)).exp) >= 30);
ok('auto-renew debited the wallet', JSON.parse(await env.DB.get('u:888')).wallet === 50000);
ok('daily backup document sent to admin', calls.some((c) => c.method === 'sendDocument'));
ok('snapshot kept in KV', !!(await env.DB.get('snapshot')));
calls.length = 0;
await worker.scheduled({ cron: '0 * * * *' }, env, { waitUntil: () => {} });
ok('reminder is not repeated', !calls.some((c) => c.method === 'sendMessage' && String(c.body.chat_id) === '777'));
ok('backup is once per day', !calls.some((c) => c.method === 'sendDocument'));

// ---------------------------------------------------------------- scale
console.log('--- scale');
const t0 = Date.now();
for (let i = 0; i < 1000; i++) {
  const c = newCode();
  const hh = await sha256(c);
  await env.DB.put('c:' + hh, JSON.stringify({ code: c, h: hh, exp: '2027-01-01', active: true, name: 'bulk ' + i, tg: '', price: 0, created: '2026-11-29' }));
}
ok('1000 codes hashed quickly', Date.now() - t0 < 4000, (Date.now() - t0) + 'ms');
calls.length = 0;
await post(msg(999, '/publish'));
const big = JSON.parse(ghFile);
ok('users.json holds every key', big.keys.length >= 1003, big.keys.length);
ok('users.json stays small', ghFile.length < 400000, (ghFile.length / 1024).toFixed(0) + ' KB');

console.log('\n' + pass + ' passed, ' + fail + ' failed');
process.exit(fail ? 1 : 0);
