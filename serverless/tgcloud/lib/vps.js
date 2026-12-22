// Zapravka boti: VPS'dagi kassa serverini kuzatish (BotFather > Serverless > Library, fayl nomi: vps.js)
import { db, api, fetch } from 'sdk';
import { eq } from 'sdk/db';
import { kv } from '../schema.js';

// Kassa serverining manzili. Boshqa manzil bo'lsa shu qatorni o'zgartiring.
export const VPS_URL = 'https://id597.vps.doliyev.uz';

// Ketma-ket shuncha tekshiruv javobsiz qolsa ogohlantiradi (har tekshiruv 5 daqiqada)
const ALERT_AFTER = 2;

export async function get(key) {
  const row = await db.select().from(kv).where(eq(kv.key, key)).get();
  return row ? row.value : null;
}
export async function set(key, value) {
  if (value === null || value === undefined) {
    await db.delete(kv).where(eq(kv.key, key)).run();
    return;
  }
  const v = String(value);
  await db.insert(kv).values({ key, value: v }).onConflictDoUpdate({ target: kv.key, set: { value: v } }).run();
}

export async function owner() {
  return await get('owner');
}
export async function isOwner(userId) {
  const o = await owner();
  return !!o && String(userId) === o;
}

export async function say(chatId, text, extra) {
  return await api.sendMessage(Object.assign({ chat_id: chatId, text, disable_web_page_preview: true }, extra || {}));
}

// VPS'dan holatni so'raydi. Natija: { ok, kind, status, data }
//   kind: 'ok' | 'token' (token mos emas) | 'app' (VPS bor, kassa dasturi javob bermadi) | 'net' (VPS'ga ulanib bo'lmadi)
export async function probe(token) {
  const tok = token || (await get('token'));
  if (!tok) return { ok: false, kind: 'notoken' };
  let r;
  try {
    r = await fetch(VPS_URL + '/api/kuzatuv', { headers: { authorization: 'Bearer ' + tok } });
  } catch (e) {
    return { ok: false, kind: 'net', error: String((e && e.message) || e).slice(0, 120) };
  }
  if (r.status === 401 || r.status === 404 || r.status === 429) return { ok: false, kind: 'token', status: r.status };
  if (!r.ok) return { ok: false, kind: 'app', status: r.status };
  let data = null;
  try { data = await r.json(); } catch (e) { return { ok: false, kind: 'app', status: r.status }; }
  if (!data || typeof data !== 'object' || !data.version) return { ok: false, kind: 'app', status: r.status };
  return { ok: true, kind: 'ok', status: r.status, data };
}

export async function restart() {
  const tok = await get('token');
  if (!tok) return { ok: false, error: 'Token yo\'q' };
  try {
    const r = await fetch(VPS_URL + '/api/kuzatuv/qayta', { method: 'POST', headers: { authorization: 'Bearer ' + tok } });
    let j = {};
    try { j = await r.json(); } catch (e) {}
    return r.ok ? { ok: true } : { ok: false, error: j.error || ('HTTP ' + r.status) };
  } catch (e) {
    return { ok: false, error: 'VPS\'ga ulanib bo\'lmadi' };
  }
}

const gb = n => (n / 1073741824).toFixed(1) + ' GB';
const mb = n => Math.round(n / 1048576) + ' MB';
function dur(sec) {
  sec = Math.max(0, Math.round(sec));
  const d = Math.floor(sec / 86400), h = Math.floor(sec % 86400 / 3600), m = Math.floor(sec % 3600 / 60);
  if (d) return d + ' kun ' + h + ' soat';
  if (h) return h + ' soat ' + m + ' daqiqa';
  return m + ' daqiqa';
}
const ago = t => t ? dur(Date.now() / 1000 - Number(t)) + ' oldin' : 'hali yo\'q';

export function problemText(p) {
  if (p.kind === 'notoken') return 'Kuzatuv ulanmagan. VPS\'da bash ~/zapravka/kuzatuv.sh ni ishga tushirib, chiqqan /ulash buyrug\'ini shu yerga yuboring.';
  if (p.kind === 'token') return 'VPS tokenni qabul qilmadi (javob ' + p.status + '). VPS\'da bash ~/zapravka/kuzatuv.sh ni ishga tushirib, /ulash ni qayta yuboring. Server 2.9 dan eski bo\'lsa, avval uni yangilang.';
  if (p.kind === 'app') return 'VPS ishlayapti, lekin kassa dasturi javob bermadi (javob ' + p.status + ').';
  return 'VPS\'ga ulanib bo\'lmadi: mashina o\'chgan yoki internetda uzilish bor.';
}

export function statusText(d) {
  const memUsed = d.mem.total - d.mem.free;
  const lines = [
    '✅ Kassa serveri ishlayapti (versiya ' + d.version + ')',
    'Dastur yoqilganiga: ' + dur(d.uptime),
    'VPS yoqilganiga: ' + dur(d.osUptime),
    'Yuklama: ' + d.load.join(' / ') + ' (' + d.cpus + ' yadro)',
    'RAM: ' + gb(memUsed) + ' / ' + gb(d.mem.total) + ' band, kassa ' + mb(d.mem.app),
  ];
  if (d.disk) lines.push('Disk: ' + gb(d.disk.free) + ' bo\'sh (' + Math.round(d.disk.free / d.disk.total * 100) + '%)');
  lines.push('MySQL: ' + (d.mysql === 'yoq' ? 'ulanmagan' : d.mysql || 'noma\'lum'));
  if (d.tgQueue) lines.push('Navbatdagi hisobotlar: ' + d.tgQueue);
  return lines.join('\n');
}

// Bitta tekshiruv: holat o'zgarsa egasiga yozadi. Jadval yoki /kuzat zanjiri chaqiradi.
export async function checkAndAlert() {
  const own = await owner();
  if (!own) return;
  const p = await probe();
  await set('last_check', Math.floor(Date.now() / 1000));
  const fails = Number(await get('fails')) || 0;
  const down = (await get('down')) === '1';
  if (p.ok) {
    await set('fails', 0);
    await set('last_ok', Math.floor(Date.now() / 1000));
    if (down) {
      const since = Number(await get('down_since')) || 0;
      await set('down', null);
      await set('down_since', null);
      await say(own, '✅ Kassa serveri yana ishlayapti' + (since ? ' (' + dur(Date.now() / 1000 - since) + ' javob bermadi)' : '') + '.\nDastur yoqilganiga: ' + dur(p.data.uptime) + ', VPS yoqilganiga: ' + dur(p.data.osUptime) + '.');
    }
    // disk deyarli to'lsa bir marta ogohlantiradi
    const d = p.data.disk;
    const low = d && d.total && d.free / d.total < 0.05;
    const warned = (await get('disk_warned')) === '1';
    if (low && !warned) { await set('disk_warned', '1'); await say(own, '⚠️ VPS diskida joy kam qoldi: ' + gb(d.free) + ' bo\'sh.'); }
    if (!low && warned) await set('disk_warned', null);
    return;
  }
  if (p.kind === 'notoken') return;
  const n = fails + 1;
  await set('fails', n);
  if (n === 1) await set('down_since', Math.floor(Date.now() / 1000));
  if (!down && n >= ALERT_AFTER) {
    await set('down', '1');
    const tip = p.kind === 'token' ? '' : '\n\nVPS\'ga SSH bilan kirib: bash ~/zapravka/yoq.sh\nHolatini ko\'rish: /holat';
    await say(own, '⚠️ ' + problemText(p) + tip);
  }
}

export async function statusReport() {
  const p = await probe();
  const extra = '\n\nOxirgi avtomatik tekshiruv: ' + ago(await get('last_check')) + '\nKuzatuv zanjiri (/kuzat): ' + ((await get('gen')) ? 'yoqilgan' : 'o\'chiq');
  if (p.ok) return statusText(p.data) + extra;
  return '⚠️ ' + problemText(p) + extra;
}
