#!/usr/bin/env node
/*
 * Zapravka kassasi: alohida server dasturi (2.0).
 * Ilova (Android APK yoki brauzer) barcha yozuvlarni shu serverga yuboradi. Server hammasini bitta bazada
 * saqlaydi va har bir xodimga o'z lavozimiga tegishli qismini beradi:
 *   admin, direktor, menejer, buxgalter  -> hamma smena, kirim va sozlamalar
 *   operator                             -> ochiq smena, oxirgi yopilgan smena, o'zi yozgan smenalar
 *                                           va bo'chka qoldig'ini hisoblash uchun kerakli yozuvlar
 * Faqat Node.js (18+) kerak, boshqa paket kerak emas. Telefonda (Termux), kompyuterda yoki
 * Oracle Cloud kabi internetdagi mashinada ishlaydi.
 *
 * Ilova sahifasi alohida faylda turadi (index.html). Server uni shu tartibda qidiradi:
 *   1) ZAPRAVKA_APP=/yo'l/index.html
 *   2) server fayli yonidagi index.html
 *   3) GitHub omboridan olingan nusxada: ../app/src/main/assets/index.html
 * Ilovani yangilash uchun index.html ni almashtirish kifoya, serverni qayta yoqish shart emas.
 *
 * Ishga tushirish:  node zapravka-server.js        (port 8080)
 *                   node zapravka-server.js 9000   (boshqa port)
 * Ma'lumotlar:      ~/zapravka-data  (ZAPRAVKA_DATA bilan o'zgartirish mumkin). 1.x versiyadagi baza o'zgarishsiz ishlaydi.
 * Internetdagi server uchun (HTTPS beradigan Caddy orqasida):
 *                   HOST=127.0.0.1 TRUST_PROXY=1 ZAPRAVKA_PUBLIC=1 node zapravka-server.js
 *   ZAPRAVKA_PUBLIC=1  birinchi admin va zaxiradan boshlash uchun sozlash kodini talab qiladi
 *   TRUST_PROXY=1      mijoz manzilini Caddy yuborgan X-Forwarded-For dan oladi
 */
'use strict';
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const net = require('net');

const VERSION = '2.9';
/* buyruq qatori: node zapravka-server.js [port] [--join MANZIL --token TOKEN --code KOD] [--name "NOM"] [--url OMMAVIY_MANZIL] [--leave] */
const ARGS = (() => {
  const a = process.argv.slice(2), o = {};
  for (let i = 0; i < a.length; i++) {
    if (a[i] === '--join') o.join = a[++i] || '';
    else if (a[i] === '--name') o.name = a[++i] || '';
    else if (a[i] === '--token') o.token = a[++i] || '';
    else if (a[i] === '--code') o.code = a[++i] || '';
    else if (a[i] === '--url') o.url = a[++i] || '';
    else if (a[i] === '--leave') o.leave = true;
    else if (/^\d+$/.test(a[i])) o.port = Number(a[i]);
  }
  return o;
})();
const PORT = Number(ARGS.port || process.env.PORT || 8080);
const HOST = process.env.HOST || '0.0.0.0';
const TRUST_PROXY = process.env.TRUST_PROXY === '1';
const PUBLIC = process.env.ZAPRAVKA_PUBLIC === '1';
const DIR = process.env.ZAPRAVKA_DATA || path.join(os.homedir(), 'zapravka-data');
const DB_FILE = path.join(DIR, 'db.json');
const SES_FILE = path.join(DIR, 'sessions.json');
const TG_FILE = path.join(DIR, 'telegram.json');
const TG_API = /^https?:\/\/[^\s]+$/.test(process.env.ZAPRAVKA_TG_API || '') ? process.env.ZAPRAVKA_TG_API.replace(/\/+$/, '') : 'https://api.telegram.org';
const BK_DIR = path.join(DIR, 'zaxira');
const APP_FILES = [process.env.ZAPRAVKA_APP, path.join(__dirname, 'index.html'), path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'index.html')].filter(Boolean);
const SESSION_MS = 16 * 3600e3;
const ROLES = ['admin', 'director', 'manager', 'accountant', 'operator'];
const ID_RE = /^[A-Za-z0-9_.~:@+-]{1,80}$/;

const ICONS = {"192": "iVBORw0KGgoAAAANSUhEUgAAAMAAAADACAYAAABS3GwHAAACtUlEQVR42u3dMU4yYRSG0cEQbFiEoaEjoaJyD2zHFbgd92BFRU3nImyosDVGgQEk8933nBWA3Ic7k39+vtFktjh0EOrBnwABgABAACAAEAAIAAQAAgABgABAACAAEAAIAAQAAgABgABAACAAEAAIAAQAAgABgABAACAAEAAIAAQAAgABgADg9sZJb3a33TTzWufLlem8g1HCIXktDb4QXAIZ/kKvXwCGx/sQgKHxfgRgWLwvAYAAfEt6fwIAAYAAQAAgABAACAAEAAIAAYAAuK/9dC0Asoe/egTj9A96CP/lcEgPuP028Pvpunv8fLMBcMkjAEoO/qnhrxqHAAx/9IYQQLi+1/bVIhAA0REIgGgCIHoLCIDoCARAdAQCIDoCAeAmGFK3gACIjkAA3DQCARAdQWtbQAC4CYbUSyEBYAOAAEAAIAAQAAgAiov/YSynLtoAIABwCcTgPT2/3uSBs+pPedoAHHXOzyEKgIgQBAACwBYQAAgAW0AAIABsAQFAWf4luDEf7y8XnWx57rd75RMhbYBgHn0QAO4FBGALIAAQAAgAAYAAQAAgABAACAAEAAIAAYAAQAAgABAACAAEAAIAAYAAQAAgABAACAAEAAIAAYAAQAAMz8+fSK/6k+kC4GQElc8LEAC9NoEAaNp/H5LR2iEcAsBNMLZA4re/AEQQPfwCEEH08AuAq4e39ZMnBYCbYGyBxG9/AXDxMFc5dFsA9B7qSifOC4Bew11p+Luu68Y+cv4a8u/PAVUbfAEQdanjEggEAAIAAYAAiDeazBaHIb/A3XbjU7rSfLnyR7ABQAAgABAACAABgABAACAAEAAIAAQApQ3+YTiwAUAAIAAQAAgABAACAAGAAEAAIAAQAAgABAACAAGAAEAAIAAEAAIAAYAAQAAgABAACAAEAAIAAUAVX72GnvQg/zT8AAAAAElFTkSuQmCC", "512": "iVBORw0KGgoAAAANSUhEUgAAAgAAAAIACAYAAAD0eNT6AAAJFklEQVR42u3dMW7qQBSGURNZ0HgREQ0dEhVV9uDtZAXZDntIRUVNl0XQuCJlaKIIAng8/zkrCBOL+811nt5svlyfGwAgyosjAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAAAgABwBAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAIyndQSM6XjYO4QJWW22DgEqMZsv12fHgIGPGAABAAY/YgAEABj8CAGojT8CxPDH7xxsAMAQwDYAbADA8MezAAIAfOHjmQABAL7o8WyAAMAXPHhGQADgix08KyAAAAABgBsdnhlAAOCLHM8OIAAAAAGAGxyeIUAAAAACADc3PEuAAAAABAAAIAAAAAHANbyzxTMFAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAUKeh6x0CAgAgcfiLAAQAQOjNXwRwT60jACh78IMAINZqs3UID3I87B3ChIb/0PXN4rRzUPybVwAAE7v52xAgAADChr8IQAAAVDL4bx3mIgABABBw6xcBCAAAwx8EAEDy8BcTCACAwgf/o4a1CEAAAATc+kUAAgDA8BcBCACA1OEPAgCggME/1vAXHQgAgNABLAIQAABPVsp/1iMCEAAAIgAEAEASEYAAAAjcAoAAAAiNAFsABACACAABACACEAAAiAAEAAB1EgEIAIDALQAIAIDQCLAFEAAAiAAEAAAiAAEAQPVEgAAAIHALgAAAIDQCbAEEAAAiAAEAgAhAAAAgAhAAANRJBAgAAAK3AAgAAEIjwBZAAAAgAhAAACRFAAIAgMAIsAUQAACAAAAgZQuAAAAgMAK8BhAAANgEIAAAEAEIAACq5TWAAADAFgABAIAIQAAAIAIQAACIAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAABSndQRMwfGwdwgANgAAgAAAAAQAACAAAAABAAAIAAAI5J8BAqN5fftohq6fxM+6OO38whAAAGkuQ0UMIAAAxIADYZL8DQDAnWIABABAWAQIAQQAgG0ACAAAQAAAVL8FsAlAAAAAAgAgaRMAAgAAEAAAtgAgAAAAAQBgCwACAAAQAAC2ACAAAAABAGALAAIAABAAALYAIAAAQAAAYAuAAAAABAAAtgAIAABAAABgC4AAAAAK1zoCYCxfn+/NarONvY0PXd8sTjsPAjYAAGMwhBEAADx9CwACACBsC2D7gAAAAAQAQMJt3CsABAAAIAAAUrYAIAAAAnkNgAAAsAUAAQAACAAAWwAQAACAAAAABAAAIAAAAAEAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAAASAIwAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAACAAAQAAAAAIAgHINXe8QEAAAgAAAqPoW7/aPAAAIiwDDHwEAEBYBhj8CACAsAgx/BABAWASMPfwXp51fjgAAoKTNAAgAgApuu5cDv4Th7/YvAABw60cAACACEAAAFbH2dg4CAMDwAwEAgABCAAAYgpXyNwgCAEAE+NwIAADD0OdFAABg+CMAAAxGnxEBAGBAggAAEAE+FwIAwLD0eRAAAIamz4EAAMDwRwAAGKB+dgQAgEFq+CMAAAxUwx8BAGCwggAAEAEiBQEAIE4QAADUPmgNfwQAQNjANfwRAABhg9fwRwAAhA1gwx8BABAWAYY/AgAAEAAAtW8B3P4RAABhEWD4IwAAwiLA8EcAAIRFgOGPAAAIiwDDn2u0jgCgjAgYut7gxwYAwDbA8McGACAuAn7bCBj6CAAAGwG4iVcAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAwJ9m8+X67BjKdzzsHQI8wGqzdQjYAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAOAms/lyfXYMAGADAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAD48Q0Kf4fUOCruGwAAAABJRU5ErkJggg=="};
const MANIFEST = JSON.stringify({
  name: 'Zapravka kassasi', short_name: 'Zapravka', start_url: '/', scope: '/', display: 'standalone',
  background_color: '#06222e', theme_color: '#06222e', lang: 'uz',
  icons: [{ src: '/icon-192.png', sizes: '192x192', type: 'image/png', purpose: 'any maskable' }, { src: '/icon-512.png', sizes: '512x512', type: 'image/png', purpose: 'any maskable' }]
});
const SW = "const C='zk-v1';self.addEventListener('install',e=>{self.skipWaiting();e.waitUntil(caches.open(C).then(c=>c.add('/')))});" +
  "self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));" +
  "self.addEventListener('fetch',e=>{const u=new URL(e.request.url);if(e.request.method!=='GET'||u.origin!==location.origin||u.pathname.startsWith('/api/'))return;" +
  "if(u.pathname==='/'){e.respondWith(fetch(e.request).then(r=>{const k=r.clone();caches.open(C).then(c=>c.put('/',k));return r}).catch(()=>caches.match('/')))}});";

if (typeof fetch !== 'function') {
  console.error('Node.js juda eski. Termuxda "pkg upgrade nodejs" buyrug\'ini bering (18 yoki undan yangi versiya kerak).');
  process.exit(1);
}

/* ---------- fayllar ---------- */
fs.mkdirSync(DIR, { recursive: true, mode: 0o700 });
fs.mkdirSync(BK_DIR, { recursive: true, mode: 0o700 });
/*
 * Baza fayllari buzilmasligi uchun:
 * - yangi nusxa avval .tmp ga yoziladi va diskka to'liq tushiriladi (fsync), keyin bir zumda almashtiriladi;
 * - oldingi to'g'ri nusxa .bak bo'lib qoladi;
 * - o'qishda fayl buzilgan bo'lsa, .bak, .tmp va oxirgi kunlik zaxiradan tiklanadi, buzilgan fayl alohida saqlab qo'yiladi.
 */
function parseFile(f) { try { return JSON.parse(fs.readFileSync(f, 'utf8')); } catch (e) { return undefined; } }
function readJson(f, def, valid = o => o && typeof o === 'object', extra = []) {
  const exists = fs.existsSync(f);
  const main = exists ? parseFile(f) : undefined;
  if (main !== undefined && valid(main)) return main;
  for (const alt of [f + '.bak', f + '.tmp', ...extra]) {
    const o = fs.existsSync(alt) ? parseFile(alt) : undefined;
    if (o === undefined || !valid(o)) continue;
    if (exists) {
      try { fs.renameSync(f, f + '.buzilgan-' + Date.now()); } catch (e) {}
      console.error('DIQQAT: ' + path.basename(f) + ' buzilgan edi, ' + path.basename(alt) + ' nusxasidan tiklandi.');
    }
    try { writeJson(f, o); } catch (e) {}
    return o;
  }
  if (exists) { try { fs.renameSync(f, f + '.buzilgan-' + Date.now()); } catch (e) {} console.error('DIQQAT: ' + path.basename(f) + ' buzilgan va tiklab bo\'lmadi.'); }
  return def;
}
function fsyncDir(d) { try { const fd = fs.openSync(d, 'r'); try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); } } catch (e) {} }
function writeJson(f, o) {
  const tmp = f + '.tmp';
  const fd = fs.openSync(tmp, 'w', 0o600);
  try { fs.writeSync(fd, JSON.stringify(o)); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  try { if (fs.existsSync(f)) fs.copyFileSync(f, f + '.bak'); } catch (e) {}
  fs.renameSync(tmp, f);
  /* birinchi yozuvda ham zaxira nusxa bo'lsin */
  try { if (!fs.existsSync(f + '.bak')) fs.copyFileSync(f, f + '.bak'); } catch (e) {}
  fsyncDir(path.dirname(f));
}
function lastDailyBackups() {
  try { return fs.readdirSync(BK_DIR).filter(n => /^db-\d{4}-\d\d-\d\d\.json$/.test(n)).sort().reverse().slice(0, 7).map(n => path.join(BK_DIR, n)); } catch (e) { return []; }
}
let db = readJson(DB_FILE, null, o => o && typeof o === 'object' && o.docs && typeof o.docs === 'object', lastDailyBackups());
if (!db || typeof db !== 'object' || !db.docs) db = { seq: 0, docs: {}, deleted: {} };
db.deleted = db.deleted || {};
db.sent = db.sent || {};
/* kim yozgani: smena id -> xodim id (operatorga o'z smenalarini ko'rsatish uchun) */
db.owner = db.owner || {};
/* o'chirilgan yozuv qachon o'chirilgani (serverlar orasida sinxron uchun) */
db.delAt = db.delAt || {};
/* serverlar ro'yxati: id -> { id, name, device, version, keyHash, urls, via, createdAt, updatedAt, status, stAt, lastSeen } */
db.servers = db.servers || {};
/* yangi server qo'shish uchun takliflar (token va kodning faqat xeshi saqlanadi) */
db.invites = db.invites || {};
let sessions = readJson(SES_FILE, {});
let tgc = readJson(TG_FILE, { token: '', chat: '', chatName: '', auto: true, queue: [] });
tgc.queue = tgc.queue || [];

let lastBackupDay = '';
function dayStr(d = new Date()) { return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0'); }
function dailyBackup() {
  const day = dayStr();
  if (day === lastBackupDay) return;
  lastBackupDay = day;
  try {
    const f = path.join(BK_DIR, 'db-' + day + '.json');
    if (!fs.existsSync(f) && fs.existsSync(DB_FILE)) fs.copyFileSync(DB_FILE, f);
    const old = fs.readdirSync(BK_DIR).filter(n => /^db-\d{4}-\d\d-\d\d\.json$/.test(n)).sort();
    while (old.length > 60) fs.unlinkSync(path.join(BK_DIR, old.shift()));
  } catch (e) { console.error('Kunlik zaxira olinmadi:', e.message); }
}
function saveDb() { dailyBackup(); writeJson(DB_FILE, db); myQueue(); }
function saveSessions() { writeJson(SES_FILE, sessions); }
function saveTg() { writeJson(TG_FILE, tgc); }

/* ---------- MySQL / MariaDB (ixtiyoriy) ----------
   data/mysql.json bo'lsa (bash ~/zapravka/mysql.sh yozadi), barcha yozuvlar MySQL bazasiga ham saqlanadi.
   db.json qoladi: MySQL vaqtincha ishlamasa ham server to'xtamaydi, ulanganda hammasini o'zi yetkazadi.
   Tashqi kutubxona kerak emas: kichik o'zimizning ulanish kodi (mysql_native_password). */
const MY_FILE = path.join(DIR, 'mysql.json');
const MY_TIMEOUT = Number(process.env.ZAPRAVKA_MYSQL_TIMEOUT) || 30000;
class MyConn {
  constructor(o) { this.o = o; this.buf = Buffer.alloc(0); this.waits = []; this.err = null; this.seq = 0; }
  connect(timeoutMs = 10000) {
    return new Promise((resolve, reject) => {
      const s = this.sock = net.createConnection({ host: this.o.host, port: this.o.port || 3306 });
      const t = setTimeout(() => { s.destroy(new Error('ulanish vaqti tugadi (' + this.o.host + ':' + (this.o.port || 3306) + ')')); }, timeoutMs);
      s.setNoDelay(true);
      s.on('data', d => { this.buf = Buffer.concat([this.buf, d]); this._pump(); });
      const fail = e => { clearTimeout(t); this.err = e || new Error('ulanish uzildi'); this.closed = true; const w = this.waits.splice(0); w.forEach(x => x.reject(this.err)); reject(this.err); };
      s.on('error', fail); s.on('close', () => fail(this.err || new Error('ulanish uzildi')));
      this._handshake().then(() => { clearTimeout(t); resolve(this); }, e => { clearTimeout(t); s.destroy(); reject(e); });
    });
  }
  _pump() {
    while (this.waits.length) {
      /* bir nechta 16MB bo'laklardan iborat paketni ham yig'amiz */
      let off = 0, parts = [], done = false, seq = 0;
      while (this.buf.length >= off + 4) {
        const len = this.buf.readUIntLE(off, 3); seq = this.buf[off + 3];
        if (this.buf.length < off + 4 + len) break;
        parts.push(this.buf.subarray(off + 4, off + 4 + len)); off += 4 + len;
        if (len < 0xffffff) { done = true; break; }
      }
      if (!done) return;
      this.buf = this.buf.subarray(off); this.seq = (seq + 1) & 255;
      this.waits.shift().resolve(Buffer.concat(parts));
    }
  }
  _read() { if (this.closed) return Promise.reject(this.err); return new Promise((resolve, reject) => { this.waits.push({ resolve, reject }); this._pump(); }); }
  _write(payload) {
    let off = 0;
    do {
      const n = Math.min(0xffffff, payload.length - off), h = Buffer.alloc(4);
      h.writeUIntLE(n, 0, 3); h[3] = this.seq; this.seq = (this.seq + 1) & 255;
      this.sock.write(Buffer.concat([h, payload.subarray(off, off + n)])); off += n;
      if (n < 0xffffff) break;
    } while (true);
  }
  static err(p) { const code = p.readUInt16LE(1); let m = p.subarray(3).toString('utf8'); if (m[0] === '#') m = m.slice(6); const e = new Error(m + ' (' + code + ')'); e.code = code; return e; }
  static scramble(pw, salt) {
    if (!pw) return Buffer.alloc(0);
    const s1 = crypto.createHash('sha1').update(pw, 'utf8').digest(), s2 = crypto.createHash('sha1').update(s1).digest();
    const s3 = crypto.createHash('sha1').update(Buffer.concat([salt, s2])).digest();
    for (let i = 0; i < s3.length; i++) s3[i] ^= s1[i];
    return s3;
  }
  async _handshake() {
    const p = await this._read();
    if (p[0] === 0xff) throw MyConn.err(p);
    if (p[0] !== 10) throw new Error('bu MySQL serveri emas');
    let i = 1; while (p[i]) i++; i++;
    i += 4; const s1 = p.subarray(i, i + 8); i += 9;
    i += 2 + 1 + 2 + 2; const alen = p[i]; i += 11;
    const n2 = Math.max(13, alen - 8), s2 = p.subarray(i, i + n2 - 1); i += n2;
    let j = i; while (j < p.length && p[j]) j++;
    const plugin = p.subarray(i, j).toString();
    const salt = Buffer.concat([s1, s2]).subarray(0, 20);
    const CAPS = 1 | 4 | 8 | 0x200 | 0x2000 | 0x8000 | 0x20000 | 0x80000;
    const head = Buffer.alloc(32); head.writeUInt32LE(CAPS, 0); head.writeUInt32LE(0x1000000, 4); head[8] = 45;
    const auth = plugin === 'mysql_native_password' || !plugin ? MyConn.scramble(this.o.password || '', salt) : Buffer.alloc(0);
    this._write(Buffer.concat([head, Buffer.from(this.o.user + '\0'), Buffer.from([auth.length]), auth, Buffer.from((this.o.database || '') + '\0'), Buffer.from('mysql_native_password\0')]));
    let r = await this._read();
    if (r[0] === 0xfe) {
      let k = 1; while (k < r.length && r[k]) k++;
      const pl = r.subarray(1, k).toString(), data = r.subarray(k + 1);
      if (pl !== 'mysql_native_password') throw new Error('bazaning parol usuli (' + pl + ') qo\'llanmaydi; foydalanuvchini mysql_native_password bilan yarating');
      this._write(MyConn.scramble(this.o.password || '', data.subarray(0, 20)));
      r = await this._read();
    }
    if (r[0] === 0xff) throw MyConn.err(r);
    if (r[0] !== 0) throw new Error('kutilmagan javob');
  }
  static lenc(p, o) {
    const b = p[o.i++];
    if (b < 0xfb) return b;
    if (b === 0xfb) return null;
    if (b === 0xfc) { const v = p.readUInt16LE(o.i); o.i += 2; return v; }
    if (b === 0xfd) { const v = p.readUIntLE(o.i, 3); o.i += 3; return v; }
    const v = Number(p.readBigUInt64LE(o.i)); o.i += 8; return v;
  }
  static lstr(p, o) { const n = MyConn.lenc(p, o); if (n === null) return null; const s = p.subarray(o.i, o.i + n).toString('utf8'); o.i += n; return s; }
  query(sql) {
    const run = async () => {
      if (this.closed) throw this.err;
      this.seq = 0; this._write(Buffer.concat([Buffer.from([3]), Buffer.from(sql, 'utf8')]));
      const p = await this._read();
      if (p[0] === 0xff) throw MyConn.err(p);
      if (p[0] === 0) { const o = { i: 1 }; return { affected: MyConn.lenc(p, o), rows: [] }; }
      const n = MyConn.lenc(p, { i: 0 }), cols = [];
      for (let c = 0; c < n; c++) { const d = await this._read(), o = { i: 0 }; for (let k = 0; k < 4; k++) MyConn.lstr(d, o); cols.push(MyConn.lstr(d, o)); }
      await this._read(); /* EOF */
      const rows = [];
      for (;;) {
        const r = await this._read();
        if (r[0] === 0xff) throw MyConn.err(r);
        if (r[0] === 0xfe && r.length < 9) break;
        const o = { i: 0 }, row = {};
        for (const c of cols) row[c] = MyConn.lstr(r, o);
        rows.push(row);
      }
      return { rows };
    };
    /* so'rovlar navbat bilan ketadi; javob kelmasa ulanish uziladi va keyinroq qayta ulanadi */
    const timed = () => { const t = setTimeout(() => { try { this.sock.destroy(new Error('baza javob bermayapti')); } catch (e) {} }, MY_TIMEOUT); return run().finally(() => clearTimeout(t)); };
    const pr = (this.q || Promise.resolve()).then(timed, timed);
    this.q = pr.catch(() => {});
    return pr;
  }
  close() { try { this.seq = 0; this._write(Buffer.from([1])); } catch (e) {} try { this.sock.end(); } catch (e) {} }
}
/* qiymatni xavfsiz yozish: matn hex ko'rinishida yuboriladi, shuning uchun hech qanday belgi so'rovni buzolmaydi */
const myStr = s => "CONVERT(X'" + Buffer.from(String(s), 'utf8').toString('hex') + "' USING utf8mb4)";
const myNum = n => String(Math.floor(Number(n) || 0));
function myCfg() {
  const f = readJson(MY_FILE, null);
  if (!f || !f.host || !f.user || !f.database) return null;
  return { host: String(f.host), port: Number(f.port) || 3306, user: String(f.user), password: String(f.password || ''), database: String(f.database) };
}
const my = { cfg: null, conn: null, state: 'yoq', error: '', cache: new Map(), metaJson: '', busy: false, again: false, lastOk: 0, timer: null };
const docTur = id => id === 'settings' ? 'sozlama' : id.startsWith('k-') ? 'kirim' : 'smena';
function docTime(d) { const t = Number(d && (d.updatedAt || d.createdAt)) || 0; if (!t) return 'NULL'; const x = new Date(t); return isNaN(x) ? 'NULL' : "'" + x.toISOString().slice(0, 19).replace('T', ' ') + "'"; }
function dbMeta() { const m = {}; for (const k of Object.keys(db)) if (k !== 'docs') m[k] = db[k]; return JSON.stringify(m); }
/* bazada boshqa tuzilishdagi eski jadval bo'lsa (masalan, oldingi sinov versiyasidan), u o'chirilmaydi:
   nomi ..._eski_VAQT ga o'zgartiriladi va yangi jadval yaratiladi */
async function myOldAside(c, table, need) {
  const r = await c.query("SELECT COLUMN_NAME AS n FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = " + myStr(table));
  if (!r.rows.length) return;
  const have = new Set(r.rows.map(x => String(x.n).toLowerCase()));
  if (need.every(n => have.has(n))) return;
  const d = new Date(), z = n => String(n).padStart(2, '0');
  const to = table + '_eski_' + d.getFullYear() + z(d.getMonth() + 1) + z(d.getDate()) + z(d.getHours()) + z(d.getMinutes()) + z(d.getSeconds());
  await c.query('RENAME TABLE `' + table + '` TO `' + to + '`');
  console.log('MySQL: bazada boshqa tuzilishdagi ' + table + ' jadvali bor edi, u ' + to + ' deb qayta nomlandi (o\'chirilmadi).');
}
async function myTables(c) {
  await myOldAside(c, 'zapravka_docs', ['id', 'tur', 'seq', 'yangilangan', 'data']);
  await myOldAside(c, 'zapravka_meta', ['k', 'v']);
  await c.query('CREATE TABLE IF NOT EXISTS zapravka_docs (id VARCHAR(191) NOT NULL PRIMARY KEY, tur VARCHAR(16) NOT NULL, seq BIGINT NOT NULL, yangilangan DATETIME NULL, data LONGTEXT NOT NULL, KEY tur (tur), KEY yangilangan (yangilangan)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4');
  await c.query('CREATE TABLE IF NOT EXISTS zapravka_meta (k VARCHAR(64) NOT NULL PRIMARY KEY, v LONGTEXT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4');
}
async function myOpen() {
  const c = await new MyConn(my.cfg).connect();
  await c.query('SET NAMES utf8mb4');
  await myTables(c);
  c.sock.on('close', () => { if (my.conn === c) { my.conn = null; my.state = 'uzildi'; myLater(15000); } });
  return c;
}
/* bazadagi holatni o'qish: seq va hamma yozuvlar */
async function myLoad(c) {
  const m = await c.query("SELECT k, v FROM zapravka_meta WHERE k IN ('meta')");
  const meta = m.rows[0] ? JSON.parse(m.rows[0].v) : null;
  if (!meta) return null;
  const r = await c.query('SELECT id, seq, data FROM zapravka_docs');
  const docs = {};
  for (const x of r.rows) docs[x.id] = { seq: Number(x.seq), data: JSON.parse(x.data) };
  return { ...meta, docs };
}
async function myFlush() {
  if (!my.conn) return;
  if (my.busy) { my.again = true; return; }
  my.busy = true;
  try {
    do {
      my.again = false;
      const c = my.conn, ups = [], dels = [], next = new Map();
      for (const [id, d] of Object.entries(db.docs)) {
        const js = JSON.stringify(d.data), key = d.seq + ':' + js;
        next.set(id, key);
        if (my.cache.get(id) !== key) ups.push('(' + myStr(id) + ',' + myStr(docTur(id)) + ',' + myNum(d.seq) + ',' + docTime(d.data) + ',' + myStr(js) + ')');
      }
      for (const id of my.cache.keys()) if (!next.has(id)) dels.push(myStr(id));
      const meta = dbMeta();
      if (!ups.length && !dels.length && meta === my.metaJson) break;
      await c.query('START TRANSACTION');
      try {
        let part = [], size = 0;
        const put = async () => { if (!part.length) return; await c.query('INSERT INTO zapravka_docs (id, tur, seq, yangilangan, data) VALUES ' + part.join(',') + ' ON DUPLICATE KEY UPDATE tur=VALUES(tur), seq=VALUES(seq), yangilangan=VALUES(yangilangan), data=VALUES(data)'); part = []; size = 0; };
        for (const u of ups) { if (size + u.length > 4e6) await put(); part.push(u); size += u.length; }
        await put();
        for (let i = 0; i < dels.length; i += 500) await c.query('DELETE FROM zapravka_docs WHERE id IN (' + dels.slice(i, i + 500).join(',') + ')');
        if (meta !== my.metaJson) await c.query("INSERT INTO zapravka_meta (k, v) VALUES ('meta'," + myStr(meta) + "),('seq'," + myStr(String(db.seq)) + ") ON DUPLICATE KEY UPDATE v=VALUES(v)");
        await c.query('COMMIT');
      } catch (e) { try { await c.query('ROLLBACK'); } catch (x) {} throw e; }
      my.cache = next; my.metaJson = meta; my.lastOk = Date.now(); my.state = 'ulangan'; my.error = '';
    } while (my.again);
  } catch (e) {
    my.error = e.message; my.state = 'xato';
    console.error('MySQL: yozib bo\'lmadi: ' + e.message + '. Ma\'lumot db.json da saqlanib turibdi, keyinroq qayta urinaman.');
    if (my.conn) { try { my.conn.sock.destroy(); } catch (x) {} my.conn = null; }
    myLater(15000);
  } finally { my.busy = false; }
}
function myLater(ms) { if (my.timer || !my.cfg) return; my.timer = setTimeout(() => { my.timer = null; myStart(false).catch(() => {}); }, ms); }
/* boot=true: server ishga tushayotganda. Bazada ma'lumot ko'proq bo'lsa (masalan, db.json yo'qolgan), bazadan tiklanadi */
async function myStart(boot) {
  my.cfg = myCfg();
  if (!my.cfg) { my.state = 'yoq'; return; }
  try {
    const c = await myOpen();
    if (boot) {
      const there = await myLoad(c);
      if (there && Number(there.seq) > Number(db.seq || 0)) {
        for (const k of ['deleted', 'sent', 'owner', 'delAt', 'servers', 'invites']) there[k] = there[k] || {};
        try { fs.mkdirSync(BK_DIR, { recursive: true }); if (fs.existsSync(DB_FILE)) fs.copyFileSync(DB_FILE, path.join(BK_DIR, 'db-mysqldan-oldin-' + Date.now() + '.json')); } catch (e) {}
        db = there; writeJson(DB_FILE, db);
        console.log('MySQL: ma\'lumotlar bazadan tiklandi (' + Object.keys(db.docs).length + ' ta yozuv).');
      } else if (there) {
        /* bazadagilar keshga: faqat farq qilganlarini yozamiz */
        for (const [id, d] of Object.entries(there.docs)) my.cache.set(id, d.seq + ':' + JSON.stringify(d.data));
      } else console.log('MySQL: baza bo\'sh, hozirgi ma\'lumotlar ko\'chirilmoqda (' + Object.keys(db.docs).length + ' ta yozuv).');
    } else {
      /* qayta ulanganda: bazadagi holatni bilib olamiz, keyin farqlarni yuboramiz */
      my.cache = new Map();
      const r = await c.query('SELECT id, seq, data FROM zapravka_docs');
      for (const x of r.rows) my.cache.set(x.id, x.seq + ':' + x.data);
      const m = await c.query("SELECT v FROM zapravka_meta WHERE k='meta'");
      my.metaJson = m.rows[0] ? m.rows[0].v : '';
    }
    my.conn = c; my.state = 'ulangan'; my.error = '';
    await myFlush();
    if (my.state === 'ulangan') console.log('MySQL: ulandi (' + my.cfg.host + ':' + my.cfg.port + '/' + my.cfg.database + ').');
  } catch (e) {
    my.state = 'xato'; my.error = e.message;
    console.error('MySQL: ulanib bo\'lmadi: ' + e.message + '. Server db.json bilan ishlayveradi, 30 soniyadan keyin qayta urinaman.');
    myLater(30000);
  }
}
let myFlushT = null;
function myQueue() { if (!my.cfg || myFlushT) return; myFlushT = setTimeout(() => { myFlushT = null; myFlush(); }, 300); }


/* ---------- PIN (dasturdagi bilan bir xil usul) ---------- */
const sha = s => crypto.createHash('sha256').update(s, 'utf8').digest('hex');
function pinHash(pin, salt) { let h = sha(salt + ':' + pin); for (let i = 0; i < 2000; i++) h = sha(salt + h); return h; }
const pinOk = p => typeof p === 'string' && /^\d{4,8}$/.test(p);
/* login va parol: yangi xodimlar login (3-32: lotin harf, raqam, nuqta, pastki chiziq) va kamida 6 belgili parol bilan kiradi.
   Eski xodimlarda login bo'lmasa, ismi login o'rnida ishlaydi va eski PIN kodi parol bo'lib qoladi */
const passOk = p => typeof p === 'string' && p.length >= 6 && p.length <= 64;
const normLogin = x => String(x || '').trim().toLowerCase();
const loginOk = x => /^[a-z0-9._]{3,32}$/.test(x);
const nameKey = u => String(u.name || '').trim().toLowerCase();
function loginTaken(list, login, exceptId) { return list.some(u => u.id !== exceptId && (normLogin(u.login) === login || (!u.login && nameKey(u) === login))); }
function findByLogin(list, ident) {
  const k = normLogin(ident);
  if (!k) return [];
  const a = list.filter(u => normLogin(u.login) === k);
  return a.length ? a : list.filter(u => !u.login && nameKey(u) === k);
}
const LOGIN_ERR = 'Login 3-32 belgi bo\'lsin: lotin harflari, raqam, nuqta yoki pastki chiziq';
const PASS_ERR = 'Parol kamida 6 belgi bo\'lsin';
const rnd = n => crypto.randomBytes(n).toString('hex');
function sameHex(a, b) { try { const x = Buffer.from(String(a), 'hex'), y = Buffer.from(String(b), 'hex'); return x.length === y.length && x.length > 0 && crypto.timingSafeEqual(x, y); } catch (e) { return false; } }

/* ---------- ma'lumotlar ---------- */
const doc = id => db.docs[id] && db.docs[id].data;
const settings = () => doc('settings') || { users: [] };
const usersAll = () => Array.isArray(settings().users) ? settings().users : [];
const pub = u => ({ id: u.id, name: u.name, login: u.login || '', role: u.role, status: u.status, createdAt: u.createdAt });
function stripDoc(id, d) {
  if (d && db.sent[id] && id !== 'settings') return { ...d, tgSentAt: db.sent[id] };
  if (id !== 'settings' || !d) return d;
  return { ...d, users: (Array.isArray(d.users) ? d.users : []).map(pub) };
}
let batch = false;
function putDoc(id, data) {
  db.seq++;
  db.docs[id] = { seq: db.seq, data };
  delete db.deleted[id];
  delete db.delAt[id];
  if (!batch) saveDb();
}
function delDoc(id, at) {
  if (!db.docs[id]) return;
  db.seq++;
  delete db.docs[id];
  delete db.sent[id];
  delete db.owner[id];
  db.deleted[id] = db.seq;
  db.delAt[id] = at || Date.now();
  if (!batch) saveDb();
}
function setUsers(list) {
  const s = { ...settings() };
  s.users = list;
  s.updatedAt = Math.max(Date.now(), (s.updatedAt || 0) + 1);
  putDoc('settings', s);
}

/* ---------- sessiyalar ---------- */
function newSession(uid) {
  const tok = rnd(24);
  sessions[sha(tok)] = { uid, until: Date.now() + SESSION_MS };
  for (const [k, v] of Object.entries(sessions)) if (!v || v.until < Date.now()) delete sessions[k];
  saveSessions();
  return tok;
}
function auth(req) {
  const m = /^Bearer ([a-f0-9]{48})$/.exec(req.headers.authorization || '');
  if (!m) return null;
  const s = sessions[sha(m[1])];
  if (!s || s.off || s.until < Date.now()) return null;
  const u = usersAll().find(x => x.id === s.uid);
  if (!u || u.status !== 'active') return null;
  return { user: u, key: sha(m[1]) };
}
function dropSessionsOf(uid) {
  let ch = false;
  for (const v of Object.values(sessions)) if (v.uid === uid && !v.off) { v.off = true; ch = true; }
  if (ch) saveSessions();
}

/* Admin parolini tiklash (server to'xtatilgan holda VPS terminalidan, admin-parol.sh orqali):
   ZAPRAVKA_NEW_PASS=... [ZAPRAVKA_ADMIN_LOGIN=...] node zapravka-server.js --admin-parol */
if (process.argv.includes('--admin-parol')) {
  const pw = process.env.ZAPRAVKA_NEW_PASS || '';
  const list = usersAll(), admins = list.filter(u => u.role === 'admin');
  if (!passOk(pw)) { console.error('XATO: ' + PASS_ERR); process.exit(1); }
  if (!admins.length) { console.error('XATO: tizimda tizim admini topilmadi'); process.exit(1); }
  const want = normLogin(process.env.ZAPRAVKA_ADMIN_LOGIN || '');
  const pick = want ? admins.filter(u => normLogin(u.login) === want || (!u.login && nameKey(u) === want)) : admins;
  if (pick.length !== 1) {
    console.error(want ? 'XATO: bunday login bilan admin topilmadi.' : 'Tizimda bir nechta admin bor. Qaysi birining paroli tiklanishini login bilan yozing.');
    console.error('Adminlar: ' + admins.map(u => (u.login || u.name) + (u.status !== 'active' ? ' (' + u.status + ')' : '')).join(', '));
    process.exit(2);
  }
  const u = pick[0], nu = { ...u, salt: rnd(16), status: 'active' };
  nu.hash = pinHash(pw, nu.salt);
  setUsers(list.map(x => x.id === u.id ? nu : x));
  dropSessionsOf(u.id);
  console.log('Parol almashtirildi. Kirish uchun login: ' + (u.login || u.name));
  process.exit(0);
}

/* PIN taxminlashdan himoya: har 5 xatodan keyin blok, har safar ikki baravar uzayadi (1 daqiqa, 2, 4 ... 24 soatgacha) */
const fails = new Map();
const DAY = 24 * 3600e3;
function locked(key) { const f = fails.get(key); return f && f.until > Date.now() ? Math.ceil((f.until - Date.now()) / 1000) : 0; }
function failed(key, cap) {
  const now = Date.now();
  let f = fails.get(key);
  if (!f || now - f.last > DAY) f = { n: 0, until: 0, level: 0, last: now };
  f.n++; f.last = now;
  if (f.n >= 5) { f.n = 0; f.until = now + Math.min(60000 * 2 ** f.level, cap || DAY); f.level++; }
  fails.set(key, f);
  if (fails.size > 20000) for (const [k, v] of fails) if (now - v.last > DAY) fails.delete(k);
}
function waitTxt(sec) { return sec < 120 ? sec + ' soniyadan' : sec < 7200 ? Math.ceil(sec / 60) + ' daqiqadan' : Math.ceil(sec / 3600) + ' soatdan'; }
function clientIp(req) {
  if (TRUST_PROXY) {
    const xf = String(req.headers['x-forwarded-for'] || '').split(',').map(x => x.trim()).filter(Boolean);
    if (xf.length) return xf[xf.length - 1];
  }
  return req.socket.remoteAddress || '';
}
/* Internetdagi serverda birinchi adminni faqat sozlash kodini bilgan odam yaratadi */
let setupCode = '';
function ensureSetupCode() {
  if (!PUBLIC || usersAll().length) { setupCode = ''; return; }
  const f = path.join(DIR, 'sozlash-kodi.txt');
  if (!setupCode) {
    try { setupCode = fs.readFileSync(f, 'utf8').trim(); } catch (e) {}
    if (!/^\d{8}$/.test(setupCode)) { setupCode = String(crypto.randomInt(10000000, 100000000)); fs.writeFileSync(f, setupCode + '\n', { mode: 0o600 }); }
  }
}
function setupDone() {
  setupCode = '';
  try { fs.unlinkSync(path.join(DIR, 'sozlash-kodi.txt')); } catch (e) {}
}
function codeOk(req, code) {
  if (!PUBLIC) return '';
  const ip = clientIp(req);
  const w = locked('setup:' + ip);
  if (w) return 'Ko\'p marta xato kiritildi. ' + waitTxt(w) + ' keyin urinib ko\'ring.';
  ensureSetupCode();
  const a = Buffer.from(String(code || '').trim()), b = Buffer.from(setupCode);
  if (a.length === b.length && crypto.timingSafeEqual(a, b)) return '';
  failed('setup:' + ip);
  return 'Sozlash kodi noto\'g\'ri. U serverni birinchi ishga tushirganda ekranda chiqqan.';
}
const regs = new Map();

/* ---------- yozish huquqlari ---------- */
const MANAGER_FIELDS = ['pumps', 'tanks', 'priceLog'];
const OPERATOR_FIELDS = ['attendants'];
function mergeUsers(incoming, stored, actor, removed) {
  if (!Array.isArray(incoming)) return { error: 'Xodimlar ro\'yxati noto\'g\'ri' };
  const out = [];
  const seen = new Set();
  for (const u of incoming) {
    if (!u || typeof u.id !== 'string' || !ID_RE.test(u.id) || seen.has(u.id)) continue;
    seen.add(u.id);
    const old = stored.find(x => x.id === u.id);
    const name = String(u.name || (old && old.name) || '').trim().slice(0, 80);
    const role = ROLES.includes(u.role) ? u.role : (old ? old.role : 'operator');
    const status = ['active', 'pending', 'blocked'].includes(u.status) ? u.status : (old ? old.status : 'active');
    let salt = old && old.salt, hash = old && old.hash;
    if (typeof u.hash === 'string' && /^[a-f0-9]{64}$/.test(u.hash) && typeof u.salt === 'string' && /^[a-f0-9]{8,64}$/.test(u.salt)) { salt = u.salt; hash = u.hash; }
    if (!name || !salt || !hash) continue;
    let login = 'login' in u ? normLogin(u.login) : normLogin(old && old.login);
    if (login && !loginOk(login)) login = normLogin(old && old.login);
    const nu = { id: u.id, name, role, status, salt, hash, createdAt: u.createdAt || (old && old.createdAt) || Date.now() };
    if (login) nu.login = login;
    out.push(nu);
  }
  const del = new Set(Array.isArray(removed) ? removed.map(String) : []);
  for (const u of stored) if (!seen.has(u.id) && !del.has(u.id)) out.push(u);
  for (const u of out) if (u.login && loginTaken(out, u.login, u.id)) return { error: 'Bu login band: ' + u.login };
  if (!out.some(u => u.role === 'admin' && u.status === 'active')) return { error: 'Kamida bitta faol tizim admini qolishi kerak' };
  if (!out.some(u => u.id === actor.id && u.role === 'admin' && u.status === 'active')) return { error: 'O\'zingizni admin ro\'yxatidan chiqarib bo\'lmaydi' };
  return { users: out };
}
function writeSettings(actor, data) {
  const cur = settings();
  const role = actor.role;
  let next;
  if (role === 'admin') {
    const r = mergeUsers(data.users, usersAll(), actor, data._delUsers);
    if (r.error) return { status: 400, error: r.error };
    next = { ...data, users: r.users };
    delete next._delUsers;
    const before = usersAll();
    for (const u of before) {
      const n = r.users.find(x => x.id === u.id);
      if (u.id !== actor.id && (!n || n.status !== 'active' || n.role !== u.role || n.hash !== u.hash)) dropSessionsOf(u.id);
    }
  } else {
    const allowed = role === 'manager' ? MANAGER_FIELDS : role === 'operator' ? OPERATOR_FIELDS : [];
    if (!allowed.length) return { status: 403, error: 'Sozlamalarni o\'zgartirishga ruxsat yo\'q' };
    next = { ...cur };
    for (const f of allowed) if (f in data) next[f] = data[f];
    next.users = usersAll();
  }
  next.updatedAt = data.updatedAt;
  putDoc('settings', next);
  return { ok: true };
}
function canWrite(actor, id, data, stored) {
  const r = actor.role;
  if (id === 'settings') return true;
  if (id.startsWith('k-')) return r === 'admin' || r === 'manager';
  if (r === 'admin') return true;
  if (r !== 'operator') return false;
  if (!data) return false;
  if (stored && stored.status === 'closed') return false;
  return true;
}

/* ---------- Telegram ---------- */
const tgReady = () => /^\d+:[\w-]{20,}$/.test(tgc.token || '') && /^-?\d+$/.test(String(tgc.chat || ''));
function chunks(text) {
  const out = []; let cur = '';
  for (const line of String(text).split('\n')) { if ((cur + '\n' + line).length > 3900 && cur) { out.push(cur); cur = line; } else cur = cur ? cur + '\n' + line : line; }
  if (cur) out.push(cur);
  return out;
}
async function tgCall(method, params) {
  const r = await fetch(TG_API + '/bot' + tgc.token + '/' + method, { method: 'POST', body: new URLSearchParams(params), signal: AbortSignal.timeout(15000) });
  let j = null; try { j = await r.json(); } catch (e) {}
  return j || { ok: false, description: 'HTTP ' + r.status };
}
async function tgPost(text) {
  try {
    for (const c of chunks(text)) {
      const j = await tgCall('sendMessage', { chat_id: String(tgc.chat), text: c });
      if (!j.ok) return 'err:' + (j.description || 'xato');
    }
    return 'ok';
  } catch (e) { return 'offline'; }
}
let flushing = false;
async function tgFlush() {
  if (flushing || !tgReady() || !tgc.queue.length) return;
  flushing = true;
  try {
    while (tgc.queue.length) {
      const q = tgc.queue[0];
      const r = await tgPost(q.text);
      if (r === 'offline') break;
      tgc.queue.shift(); saveTg();
      if (r === 'ok' && q.shiftId) markSent(q.shiftId);
    }
  } finally { flushing = false; }
}
function markSent(shiftId) {
  if (!db.docs[shiftId] || shiftId === 'settings' || shiftId.startsWith('k-')) return;
  db.sent[shiftId] = Date.now();
  db.seq++;
  db.docs[shiftId].seq = db.seq;
  saveDb();
}
setInterval(tgFlush, 60000);

/* ---------- Telegram bot va Mini App ----------
   Bot /start ga "Kassani ochish" tugmasini beradi, menyuga ham shu tugma qo'yiladi.
   Kassa Telegram ichida shu serverning https manzilidan ochiladi. Telegram yuborgan
   initData bot tokeni bilan tekshiriladi; xodim bir marta login qilgach, uning
   Telegram hisobi kassadagi foydalanuvchiga bog'lanadi va keyin o'zi kiradi. */
tgc.links = tgc.links && typeof tgc.links === 'object' ? tgc.links : {};
/* VPS'da bot.sh yozgan token (ZAPRAVKA_BOT_TOKEN) har ishga tushishda ustun turadi */
if (/^\d+:[\w-]{20,}$/.test(process.env.ZAPRAVKA_BOT_TOKEN || '') && process.env.ZAPRAVKA_BOT_TOKEN !== tgc.token) { tgc.token = process.env.ZAPRAVKA_BOT_TOKEN; tgc.offset = 0; saveTg(); }
tgc.offset = Number(tgc.offset) || 0;
const tgBot = { state: '', error: '', menuFor: '', lastChat: null, timer: null };
const tokOk = t => /^\d+:[\w-]{20,}$/.test(t || '');
const appUrl = () => /^https:\/\/[^/\s]+/.test(peer.url || '') ? String(peer.url).replace(/\/+$/, '') + '/' : '';
function tgInit(initData) {
  if (!tokOk(tgc.token) || typeof initData !== 'string' || !initData || initData.length > 8192) return null;
  let ps; try { ps = new URLSearchParams(initData); } catch (e) { return null; }
  const hash = ps.get('hash') || '';
  if (!/^[a-f0-9]{64}$/.test(hash)) return null;
  ps.delete('hash');
  const dcs = [...ps.entries()].sort((a, b) => a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0).map(([k, v]) => k + '=' + v).join('\n');
  const secret = crypto.createHmac('sha256', 'WebAppData').update(tgc.token).digest();
  const calc = crypto.createHmac('sha256', secret).update(dcs).digest();
  if (!crypto.timingSafeEqual(calc, Buffer.from(hash, 'hex'))) return null;
  const at = Number(ps.get('auth_date')) * 1000;
  if (!at || Date.now() - at > 7 * 86400e3) return null;
  let u; try { u = JSON.parse(ps.get('user') || ''); } catch (e) { return null; }
  if (!u || !/^\d{1,20}$/.test(String(u.id || ''))) return null;
  return { id: String(u.id), name: [u.first_name, u.last_name].filter(Boolean).join(' ').slice(0, 80) };
}
async function tgSetMenu() {
  const url = appUrl(), key = tgc.token + '|' + url;
  if (tgBot.menuFor === key) return;
  const mb = url ? { type: 'web_app', text: 'Kassa', web_app: { url } } : { type: 'default' };
  const j = await tgCall('setChatMenuButton', { menu_button: JSON.stringify(mb) });
  await tgCall('setMyCommands', { commands: JSON.stringify([{ command: 'start', description: 'Kassani ochish' }]) });
  if (j && j.ok) tgBot.menuFor = key;
}
async function tgOnUpdate(u) {
  const msg = u.message || u.channel_post || u.edited_message || (u.my_chat_member ? { chat: u.my_chat_member.chat } : null);
  if (!msg || !msg.chat) return;
  tgBot.lastChat = msg.chat;
  if (!u.message || msg.chat.type !== 'private' || typeof msg.text !== 'string') return;
  const url = appUrl();
  const text = url ? 'Zapravka kassasi. Kassani ochish uchun pastdagi tugmani bosing. Birinchi marta login va parolingizni kiritasiz, keyin o\'zi kiradi.'
    : 'Zapravka kassasi. Server manzili https bilan sozlanmagan, shuning uchun kassani Telegram ichida ochib bo\'lmaydi. Tizim adminiga ayting.';
  const params = { chat_id: String(msg.chat.id), text };
  if (url) params.reply_markup = JSON.stringify({ inline_keyboard: [[{ text: '⛽ Kassani ochish', web_app: { url } }]] });
  await tgCall('sendMessage', params);
}
async function tgPoll() {
  let wait = 1000;
  try {
    if (!tokOk(tgc.token)) { tgBot.state = ''; tgBot.error = ''; wait = 10000; return; }
    const tok = tgc.token;
    try { await tgSetMenu(); } catch (e) {}
    let j;
    try {
      const r = await fetch(TG_API + '/bot' + tok + '/getUpdates', { method: 'POST', body: new URLSearchParams({ offset: String(tgc.offset), timeout: '25', allowed_updates: JSON.stringify(['message', 'channel_post', 'my_chat_member']) }), signal: AbortSignal.timeout(40000) });
      j = await r.json().catch(() => null);
    } catch (e) { tgBot.state = 'offline'; tgBot.error = 'Telegramga ulanib bo\'lmadi'; wait = 15000; return; }
    if (tok !== tgc.token) return;
    if (!j || !j.ok) {
      const d = String(j && j.description || '');
      /* Botda Telegram Serverless (yoki boshqa webhook) yoqilgan: xabarlarni o'sha qabul qiladi.
         Hisobot yuborish va kassani Telegram ichida ochish bu serverda ishlayveradi. */
      if (/webhook/i.test(d)) {
        tgBot.state = 'webhook';
        tgBot.error = 'Bot xabarlarini Telegram Serverless qabul qilmoqda. Hisobotlar keladi va kassa Telegram ichida ochilaveradi.';
        wait = 300000; return;
      }
      tgBot.state = 'error';
      tgBot.error = /terminated by other/i.test(d) ? 'Shu bot boshqa joyda ham ishlayapti (boshqa server yoki dastur). Bot faqat bitta joyda ishlashi kerak.'
        : j && j.error_code === 401 ? 'Telegram bot tokenini qabul qilmadi.' : 'Telegram xatosi: ' + d.slice(0, 120);
      wait = 30000; return;
    }
    tgBot.state = 'ok'; tgBot.error = '';
    const list = Array.isArray(j.result) ? j.result : [];
    for (const u of list) {
      tgc.offset = Math.max(tgc.offset, Number(u.update_id) + 1);
      try { await tgOnUpdate(u); } catch (e) {}
    }
    if (list.length) saveTg();
    wait = 200;
  } finally { tgBot.timer = setTimeout(tgPoll, wait); }
}
function tgRestart() { clearTimeout(tgBot.timer); tgBot.menuFor = ''; tgBot.lastChat = null; tgBot.state = ''; tgBot.error = ''; tgc.offset = 0; tgBot.timer = setTimeout(tgPoll, 500); }

/* ---------- bir nechta server: taklif (token + kod), to'r shaklidagi sinxron ----------
 * Har bir server o'z bazasini saqlaydi va registrdagi har bir faol server bilan o'zgarishlarni almashadi.
 * Yangi server faqat tizim admini ilovada (Sozlamalar > Serverlar > Yangi server qo'shish) yaratgan
 * token va 6 raqamli kod bilan qo'shiladi:
 *   node zapravka-server.js --join MANZIL --token ZS-XXXX-XXXX-XXXX-XXXX --code 123456
 * Serverlar bir-birini API tokeni (har serverning maxfiy kaliti) bilan taniydi, javob beruvchi server esa
 * tizim kaliti bilan o'zini isbotlaydi. Bitta server o'chsa yoki internetdan uzilsa, qolganlari
 * bir-biri bilan almashishda davom etadi; u qaytganda yig'ilgan o'zgarishlar o'zi yetib boradi.
 * Har bir yozuvning eng yangi nusxasi (updatedAt bo'yicha) qoladi.
 */
const PEER_FILE = path.join(DIR, 'server.json');
const IS_TERMUX = String(process.env.PREFIX || '').includes('com.termux');
const DEVICE = IS_TERMUX ? 'Telefon (Termux)' : (process.platform === 'linux' ? 'Kompyuter yoki internet server (Linux)' : process.platform === 'win32' ? 'Kompyuter (Windows)' : process.platform === 'darwin' ? 'Kompyuter (Mac)' : 'Kompyuter (' + process.platform + ')');
const PROTO = 2;
function normUrl(u) {
  let a = String(u || '').trim().replace(/\/+$/, '');
  if (!a) return '';
  if (!/^https?:\/\//i.test(a)) {
    const host = a.split(/[\/:]/)[0];
    a = (/^[\d.]+$/.test(host) || host === 'localhost' ? 'http://' : 'https://') + a;
    if (/^http:\/\/[^/:]+$/i.test(a)) a += ':8080';
  }
  try { const x = new URL(a); return x.protocol + '//' + x.host; } catch (e) { return ''; }
}
let peer = readJson(PEER_FILE, null, o => o && typeof o === 'object' && typeof o.id === 'string' && typeof o.secret === 'string');
if (!peer || !peer.id || !peer.secret) peer = { id: 'srv-' + rnd(6), secret: rnd(32), name: '' };
peer.links = peer.links && typeof peer.links === 'object' ? peer.links : {};
peer.seeds = Array.isArray(peer.seeds) ? peer.seeds : [];
peer.seedIds = peer.seedIds && typeof peer.seedIds === 'object' ? peer.seedIds : {};
if (ARGS.name) peer.name = String(ARGS.name).trim().slice(0, 60);
if (process.env.ZAPRAVKA_NAME) peer.name = String(process.env.ZAPRAVKA_NAME).trim().slice(0, 60);
if (!peer.name) peer.name = IS_TERMUX ? 'Telefon ' + peer.id.slice(4, 8) : (os.hostname() || 'Server').slice(0, 60);
if (ARGS.url !== undefined || process.env.ZAPRAVKA_URL) peer.url = normUrl(ARGS.url !== undefined ? ARGS.url : process.env.ZAPRAVKA_URL);
if (ARGS.leave) { peer.seeds = []; peer.seedIds = {}; peer.links = {}; peer.cluster = ''; peer.joined = false; peer.synced = false; peer.blocked = false; }
let JOIN = null;
if (ARGS.join !== undefined) {
  const u = normUrl(ARGS.join);
  if (!u) { console.error('Server manzili noto\'g\'ri: ' + ARGS.join); process.exit(1); }
  if (!ARGS.token || !ARGS.code) { console.error('Ulanish uchun tizim admini bergan token va kod kerak:\n  node zapravka-server.js --join ' + u + ' --token ZS-XXXX-XXXX-XXXX-XXXX --code 123456'); process.exit(1); }
  if (peer.cluster && peer.joined) console.log('  Bu server allaqachon tizimga ulangan. --join e\'tiborga olinmadi.');
  else if (usersAll().length) { console.error('Bu serverda boshqa tizimning ma\'lumotlari bor. Yangi papka bilan ishga tushiring, masalan:\n  ZAPRAVKA_DATA=~/zapravka-yangi node zapravka-server.js --join ' + u + ' ...'); process.exit(1); }
  else JOIN = { url: u, token: String(ARGS.token).trim().toUpperCase(), code: String(ARGS.code).trim() };
}
/* birinchi (yangi tizim) server tizim kalitini o'zi yaratadi */
if (!peer.cluster && !JOIN) peer.cluster = rnd(32);
writeJson(PEER_FILE, peer);
const savePeer = () => writeJson(PEER_FILE, peer);
const keyHash = sha(peer.secret);
const hmac = (k, s) => crypto.createHmac('sha256', String(k)).update(String(s), 'utf8').digest('hex');
/* bu serverga boshqalar qaysi manzil orqali ulanadi */
function myUrls() {
  const out = [];
  if (peer.url) out.push(peer.url);
  if (HOST === '0.0.0.0' || HOST === '::') for (const ip of lanIps()) out.push('http://' + ip + ':' + PORT);
  else if (HOST !== '127.0.0.1' && HOST !== 'localhost') out.push('http://' + HOST + ':' + PORT);
  if (process.env.ZAPRAVKA_TEST_URL) out.push(process.env.ZAPRAVKA_TEST_URL);
  return [...new Set(out)].slice(0, 6);
}
const bump = o => Math.max(Date.now(), (Number(o) || 0) + 1);
function selfEntry() {
  const now = Date.now();
  let e = db.servers[peer.id];
  if (!e) e = db.servers[peer.id] = { id: peer.id, name: peer.name, device: DEVICE, version: VERSION, keyHash, urls: myUrls(), via: '', createdAt: now, updatedAt: now, status: 'active', stAt: now, lastSeen: now };
  const urls = myUrls();
  if (e.name !== peer.name || e.device !== DEVICE || e.version !== VERSION || e.keyHash !== keyHash || JSON.stringify(e.urls || []) !== JSON.stringify(urls)) {
    Object.assign(e, { name: peer.name, device: DEVICE, version: VERSION, keyHash, urls, updatedAt: bump(e.updatedAt) });
  }
  e.lastSeen = now;
  return e;
}
/* yangi qo'shilgan server birinchi sinxrongacha mijozlarni qabul qilmaydi */
function joinWait() {
  if (peer.blocked) return 'Bu server tizim admini tomonidan bloklangan.';
  if (JOIN) return 'Bu server tizimga ulanmoqda.';
  if (peer.joined && !peer.synced) return 'Bu server boshqa serverlardan ma\'lumot olmoqda. Bir oz kuting.';
  return '';
}
const okId = id => /^srv-[a-f0-9]{12}$/.test(String(id || ''));
const cleanUrls = a => (Array.isArray(a) ? a : []).map(normUrl).filter(Boolean).slice(0, 6);
/* registr: o'zi haqidagi maydonlar updatedAt bo'yicha, holat (ruxsat/blok) alohida stAt bo'yicha */
function mergeServers(list) {
  let ch = false;
  for (const r of Array.isArray(list) ? list : []) {
    if (!r || !okId(r.id) || !/^[a-f0-9]{64}$/.test(String(r.keyHash || ''))) continue;
    const l = db.servers[r.id];
    const self = { name: String(r.name || '').slice(0, 60), device: String(r.device || '').slice(0, 80), version: String(r.version || '').slice(0, 10), keyHash: r.keyHash, urls: cleanUrls(r.urls), via: String(r.via || '').slice(0, 20), createdAt: Number(r.createdAt) || 0, updatedAt: Number(r.updatedAt) || 0 };
    const st = ['active', 'blocked', 'removed'].includes(r.status) ? r.status : 'blocked', stAt = Number(r.stAt) || 0, seen = Number(r.lastSeen) || 0;
    if (!l) { db.servers[r.id] = { id: r.id, ...self, status: st, stAt, lastSeen: seen }; ch = true; continue; }
    if (r.id !== peer.id && self.updatedAt > (l.updatedAt || 0)) { Object.assign(l, self); ch = true; }
    if (stAt > (l.stAt || 0)) { l.status = st; l.stAt = stAt; ch = true; }
    if (seen > (l.lastSeen || 0)) l.lastSeen = seen;
  }
  if (ch && db.servers[peer.id]) setBlocked(db.servers[peer.id].status !== 'active');
  return ch;
}
/* takliflar: ishlatilgani yoki bekor qilingani ochiq taklifdan ustun */
function mergeInvites(list) {
  let ch = false;
  for (const r of Array.isArray(list) ? list : []) {
    if (!r || !/^inv-[a-f0-9]{8}$/.test(String(r.id)) || !/^[a-f0-9]{64}$/.test(String(r.tokHash)) || !/^[a-f0-9]{64}$/.test(String(r.codeHash))) continue;
    const c = { id: r.id, name: String(r.name || '').slice(0, 60), tokHash: r.tokHash, codeHash: r.codeHash, status: ['open', 'used', 'cancelled'].includes(r.status) ? r.status : 'cancelled',
      exp: Number(r.exp) || 0, usedBy: String(r.usedBy || '').slice(0, 20), by: String(r.by || '').slice(0, 40), createdAt: Number(r.createdAt) || 0, updatedAt: Number(r.updatedAt) || 0 };
    const l = db.invites[r.id];
    if (!l) { db.invites[r.id] = c; ch = true; continue; }
    if (l.status !== 'open' && c.status === 'open') continue;
    if (c.updatedAt > (l.updatedAt || 0) || (l.status === 'open' && c.status !== 'open')) { db.invites[r.id] = c; ch = true; }
  }
  const old = Date.now() - 30 * DAY;
  for (const [k, v] of Object.entries(db.invites)) if ((v.exp || 0) < old) { delete db.invites[k]; ch = true; }
  return ch;
}
/* sessiyalar ham tarqaladi: xodim boshqa serverga o'tganda qayta kirishi shart emas */
function sessionsOut() {
  const now = Date.now(), out = {};
  for (const [k, v] of Object.entries(sessions)) if (v && v.until > now) out[k] = { uid: v.uid, until: v.until, off: !!v.off };
  return out;
}
function mergeSessions(o) {
  if (!o || typeof o !== 'object') return false;
  let ch = false;
  const now = Date.now();
  for (const [k, v] of Object.entries(o)) {
    if (!/^[a-f0-9]{64}$/.test(k) || !v || typeof v.uid !== 'string' || !(Number(v.until) > now)) continue;
    const l = sessions[k], until = Math.min(Number(v.until), now + SESSION_MS + 60000), off = !!v.off;
    if (!l) { sessions[k] = { uid: v.uid, until, off }; ch = true; continue; }
    if (off && !l.off) { l.off = true; ch = true; }
    if (until > l.until) { l.until = until; ch = true; }
  }
  if (ch) saveSessions();
  return ch;
}
const tgOut = () => ({ token: tgc.token || '', chat: String(tgc.chat || ''), chatName: tgc.chatName || '', auto: tgc.auto !== false, updatedAt: tgc.updatedAt || 0 });
function mergeTg(o) {
  if (!o || typeof o !== 'object' || !(Number(o.updatedAt) > (tgc.updatedAt || 0))) return false;
  if (o.token && !/^\d+:[\w-]{20,}$/.test(String(o.token))) return false;
  if (o.chat && !/^-?\d+$/.test(String(o.chat))) return false;
  Object.assign(tgc, { token: String(o.token || ''), chat: String(o.chat || ''), chatName: String(o.chatName || '').slice(0, 80), auto: o.auto !== false, updatedAt: Number(o.updatedAt) });
  saveTg();
  return true;
}
function metaOut() { selfEntry(); return { servers: Object.values(db.servers), invites: Object.values(db.invites), sessions: sessionsOut(), tg: tgOut() }; }
function mergeMeta(j) { mergeServers(j.servers); mergeInvites(j.invites); mergeSessions(j.sessions); mergeTg(j.tg); }
/* yuborish uchun o'zgarishlar: seq > since, bir martada ko'pi bilan SYNC_LIMIT ta */
const SYNC_LIMIT = 400;
function outChanges(since) {
  const items = [];
  for (const [id, d] of Object.entries(db.docs)) if (d.seq > since) items.push({ seq: d.seq, id, data: d.data, sent: db.sent[id] || 0, owner: db.owner[id] || '' });
  for (const [id, sq] of Object.entries(db.deleted)) if (sq > since) items.push({ seq: sq, id, delAt: db.delAt[id] || 0 });
  items.sort((a, b) => a.seq - b.seq);
  const more = items.length > SYNC_LIMIT;
  const part = items.slice(0, SYNC_LIMIT);
  return { docs: part, seq: more ? part[part.length - 1].seq : db.seq, more };
}
/* kelgan o'zgarishlarni qo'llash: eng yangisi yutadi */
function applyChanges(docs) {
  let n = 0;
  batch = true;
  try {
    for (const r of Array.isArray(docs) ? docs : []) {
      if (!r || typeof r.id !== 'string' || !ID_RE.test(r.id)) continue;
      const cur = db.docs[r.id], curAt = cur ? (Number(cur.data && cur.data.updatedAt) || 0) : -1, delAt = db.delAt[r.id] || 0;
      if (r.data && typeof r.data === 'object' && !Array.isArray(r.data)) {
        const at = Number(r.data.updatedAt) || 0;
        if (at > curAt && at > delAt) {
          if (r.id === 'settings' && !Array.isArray(r.data.users)) continue;
          putDoc(r.id, r.data); n++;
        }
        if (r.owner && typeof r.owner === 'string' && !db.owner[r.id] && db.docs[r.id]) db.owner[r.id] = r.owner;
        const sentAt = Number(r.sent) || 0;
        if (sentAt > (db.sent[r.id] || 0) && db.docs[r.id] && r.id !== 'settings') { db.sent[r.id] = sentAt; db.seq++; db.docs[r.id].seq = db.seq; n++; }
      } else if (Number(r.delAt) > 0 && r.id !== 'settings') {
        const at = Number(r.delAt);
        if (cur && at >= curAt) { delDoc(r.id, at); n++; }
        else if (!cur && at > delAt) { db.seq++; db.deleted[r.id] = db.seq; db.delAt[r.id] = at; n++; }
      }
    }
  } finally { batch = false; }
  return n;
}
function peerAuth(req) {
  const m = /^Peer (srv-[a-f0-9]{12}):([a-f0-9]{64})$/.exec(req.headers.authorization || '');
  if (!m) return null;
  const e = db.servers[m[1]];
  if (!e || !sameHex(sha(m[2]), e.keyHash)) return null;
  return e;
}
/* taklif tokeni: ZS- va 16 ta harf/raqam (chalkashadigan 0, O, 1, I yo'q) */
const TOK_ABC = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
function newInviteToken() { const b = crypto.randomBytes(16); let s = ''; for (let i = 0; i < 16; i++) s += TOK_ABC[b[i] % 32] + (i % 4 === 3 && i < 15 ? '-' : ''); return 'ZS-' + s; }
const normTok = t => String(t || '').toUpperCase().replace(/[^A-Z0-9]/g, '').replace(/^ZS/, '');
const tokHashOf = t => sha('zs-token:' + normTok(t));
const codeHashOf = (t, c) => sha('zs-code:' + normTok(t) + ':' + String(c || '').replace(/\D/g, ''));
const INVITE_MS = 3 * DAY;
const joins = new Map();
const linkInfo = {};
async function peerApi(req, res, p, m) {
  /* javob beruvchi server o'zi tizimning a'zosi ekanini isbotlaydi */
  if (m === 'POST' && p === 'peer/hello') {
    const b = await readBody(req, 2000);
    if (!peer.cluster || JOIN) return send(res, 503, { error: 'Server hali tizimga ulanmagan' });
    const nonce = String(b.nonce || '');
    if (!/^[a-f0-9]{32,64}$/.test(nonce)) return send(res, 400, { error: 'So\'rov noto\'g\'ri' });
    return send(res, 200, { id: peer.id, name: peer.name, proto: PROTO, proof: hmac(peer.cluster, 'hello:' + nonce + ':' + peer.id) });
  }
  /*
   * Yangi bo'sh internet server (masalan Oracle) mavjud tizimga qo'shiladi.
   * Telefon serverlar mobil internetda bo'lsa, ularga tashqaridan ulanib bo'lmaydi, shuning uchun bu yerda
   * telefon (yoki boshqa server) o'zi internet serverga murojaat qiladi va uni sozlash kodi bilan o'z tizimiga oladi.
   * Keyin hamma serverlar internet server orqali ma'lumot almashadi (ulanish doim telefon tomonidan boshlanadi).
   */
  if (m === 'POST' && p === 'peer/adopt') {
    if (!PUBLIC) return send(res, 403, { error: 'Faqat internet server (ZAPRAVKA_PUBLIC=1) shu tarzda qo\'shiladi' });
    const b = await readBody(req, 20000);
    if (JOIN || peer.joined || usersAll().length || Object.keys(db.docs).length || Object.values(db.servers).some(e => e.id !== peer.id && e.status !== 'removed'))
      return send(res, 409, { error: 'Bu server bo\'sh emas: unda allaqachon ma\'lumot yoki boshqa tizim bor' });
    const ce = codeOk(req, b.code);
    if (ce) return send(res, 403, { error: ce });
    const id = String(b.id || ''), kh = String(b.keyHash || ''), cl = String(b.cluster || '');
    if (!okId(id) || id === peer.id || !/^[a-f0-9]{64}$/.test(kh) || !/^[a-f0-9]{64}$/.test(cl)) return send(res, 400, { error: 'So\'rov noto\'g\'ri' });
    const now = Date.now();
    peer.cluster = cl; peer.joined = true; peer.synced = false; peer.blocked = false; peer.seeds = []; peer.seedIds = {}; peer.links = {};
    savePeer();
    db.servers = {};
    db.servers[id] = { id, name: String(b.name || 'Server').trim().slice(0, 60) || 'Server', device: String(b.device || '').slice(0, 80), version: String(b.version || '').slice(0, 10),
      keyHash: kh, urls: cleanUrls(b.urls), via: '', createdAt: now, updatedAt: now, status: 'active', stAt: now, lastSeen: now };
    selfEntry();
    saveDb();
    setupDone();
    console.log('  Bu server ' + db.servers[id].name + ' tizimiga internet server sifatida qo\'shildi. Ma\'lumotlar kutilmoqda…');
    return send(res, 200, { status: 'active', id: peer.id, name: peer.name, keyHash, urls: myUrls(), proto: PROTO });
  }
  /* yangi server token va kod bilan qo'shiladi */
  if (m === 'POST' && p === 'peer/join') {
    if (!peer.cluster || JOIN || (peer.joined && !peer.synced)) return send(res, 503, { error: 'Bu server hali tayyor emas. Boshqa server manzilini kiriting' });
    if (peer.blocked) return send(res, 403, { error: 'Bu server bloklangan. Boshqa server manzilini kiriting' });
    const ip = clientIp(req), w = locked('join:' + ip);
    if (w) return send(res, 429, { error: 'Ko\'p marta xato kiritildi. ' + waitTxt(w) + ' keyin urinib ko\'ring.' });
    const b = await readBody(req, 20000);
    const id = String(b.id || ''), kh = String(b.keyHash || '');
    if (!okId(id) || !/^[a-f0-9]{64}$/.test(kh)) return send(res, 400, { error: 'So\'rov noto\'g\'ri' });
    if (id === peer.id || db.servers[id]) return send(res, 409, { error: 'Bu server allaqachon ro\'yxatda bor' });
    const th = tokHashOf(b.token), inv = Object.values(db.invites).find(x => x.tokHash === th);
    /* tokenni taxminlash IP bo'yicha cheklanadi, kodni taxminlash esa token bo'yicha (5 xatodan keyin token bekor) */
    const bad = (msg, ipFail = true) => { if (ipFail) failed('join:' + ip, 3600e3); return send(res, 403, { error: msg }); };
    if (!inv || normTok(b.token).length !== 16) return bad('Token noto\'g\'ri. Uni tizim admini Zapravka ilovasida (Sozlamalar > Serverlar) yaratadi.');
    if (inv.status === 'used') return bad('Bu token allaqachon ishlatilgan. Admin yangi token yaratsin.');
    if (inv.status !== 'open') return bad('Bu token bekor qilingan. Admin yangi token yaratsin.');
    if (inv.exp < Date.now()) return bad('Tokenning muddati o\'tgan. Admin yangi token yaratsin.');
    if (!sameHex(codeHashOf(b.token, b.code), inv.codeHash)) {
      inv.fails = (inv.fails || 0) + 1;
      if (inv.fails >= 5) { inv.status = 'cancelled'; inv.updatedAt = bump(inv.updatedAt); saveDb(); return bad('Kod 5 marta xato kiritildi, token bekor qilindi. Admin yangi token yaratsin.', false); }
      saveDb();
      return bad('Kod noto\'g\'ri.', false);
    }
    const now = Date.now();
    inv.status = 'used'; inv.usedBy = id; inv.updatedAt = bump(inv.updatedAt);
    db.servers[id] = { id, name: String(b.name || inv.name || 'Server').trim().slice(0, 60) || 'Server', device: String(b.device || '').slice(0, 80), version: String(b.version || '').slice(0, 10),
      keyHash: kh, urls: cleanUrls(b.urls), via: peer.id, createdAt: now, updatedAt: now, status: 'active', stAt: now, lastSeen: now };
    saveDb();
    console.log('  Yangi server qo\'shildi: ' + db.servers[id].name + ' (' + (db.servers[id].device || '') + ')');
    return send(res, 200, { status: 'active', id: peer.id, name: peer.name, cluster: peer.cluster, proto: PROTO });
  }
  if (m === 'POST' && p === 'peer/sync') {
    if (!peer.cluster || JOIN) return send(res, 503, { error: 'Server hali tizimga ulanmagan' });
    const e = peerAuth(req);
    if (!e) return send(res, 401, { error: 'Server tokeni noto\'g\'ri' });
    e.lastSeen = Date.now();
    if (e.status !== 'active') return send(res, 403, { status: 'you-blocked', error: 'Server bloklangan' });
    if (peer.blocked) return send(res, 403, { status: 'peer-blocked', error: 'Bu server bloklangan' });
    const b = await readBody(req, 50e6);
    const n = applyChanges(b.docs);
    mergeMeta(b);
    saveDb();
    if (n) console.log('  ' + e.name + ' serveridan ' + n + ' ta o\'zgarish olindi');
    /* internet server sifatida qo'shilgan bo'lsa: birinchi to'liq ma'lumot kelgach tayyor */
    if (peer.joined && !peer.synced && !b.more) { peer.synced = true; savePeer(); console.log('  ' + e.name + ' serveridan ma\'lumotlar olindi. Server ishga tayyor.'); }
    linkInfo[e.id] = { ...(linkInfo[e.id] || {}), inAt: Date.now() };
    const out = outChanges(Number(b.since) || 0);
    return send(res, 200, { status: 'active', id: peer.id, ...out, ...metaOut() });
  }
  return send(res, 404, { error: 'Topilmadi' });
}
/* ---------- boshqa serverlarga ulanish ---------- */
async function call(url, p, body, auth) {
  const r = await fetch(url + '/api/' + p, {
    method: 'POST', headers: { 'content-type': 'application/json', ...(auth ? { authorization: 'Peer ' + peer.id + ':' + peer.secret } : {}) },
    body: JSON.stringify(body), signal: AbortSignal.timeout(p === 'peer/sync' ? 60000 : 8000)
  });
  let j = null; try { j = await r.json(); } catch (e) {}
  return { status: r.status, j: j || {} };
}
/* manzildagi server haqiqatan tizim a'zosimi */
async function hello(url) {
  const nonce = rnd(16);
  const r = await call(url, 'peer/hello', { nonce });
  if (r.status !== 200 || !okId(r.j.id)) throw new Error(r.j.error || ('HTTP ' + r.status));
  if (!sameHex(hmac(peer.cluster, 'hello:' + nonce + ':' + r.j.id), r.j.proof)) throw new Error('bu manzilda boshqa tizimning serveri');
  return r.j.id;
}
function setBlocked(bl) {
  if (!!peer.blocked === bl) return;
  peer.blocked = bl; savePeer();
  console.log(bl ? '  DIQQAT: tizim admini bu serverni blokladi. Mijozlar qabul qilinmaydi.' : '  Bu serverga yana ruxsat berildi.');
}
function targets() {
  const t = {};
  for (const e of Object.values(db.servers)) if (e.id !== peer.id && e.status === 'active') t[e.id] = { id: e.id, name: e.name, urls: [...(e.urls || [])] };
  for (const s of peer.seeds) {
    const id = peer.seedIds[s];
    if (id === peer.id) continue;
    if (id && t[id]) { if (!t[id].urls.includes(s)) t[id].urls.push(s); }
    else if (!id || !db.servers[id]) t['seed:' + s] = { id: '', name: s, urls: [s] };
  }
  return Object.values(t).filter(x => x.urls.length);
}
async function syncWith(t) {
  const li = linkInfo[t.id || t.name] = linkInfo[t.id || t.name] || {};
  const urls = [...t.urls].sort((a, b) => (b === li.url) - (a === li.url));
  let lastErr = '';
  for (const url of urls) {
    let id;
    try { id = await hello(url); } catch (e) { lastErr = e.name === 'TimeoutError' ? 'javob kelmadi' : (e.cause && e.cause.code) || e.message; continue; }
    if (peer.seeds.includes(url) && peer.seedIds[url] !== id) { peer.seedIds[url] = id; savePeer(); }
    if (id === peer.id || (t.id && id !== t.id)) { lastErr = 'bu manzilda boshqa server'; continue; }
    const L = peer.links[id] = peer.links[id] || { in: 0, out: 0 };
    const LI = linkInfo[id] = linkInfo[id] || {};
    try {
      for (let guard = 0; guard < 50; guard++) {
        const out = outChanges(L.out || 0);
        const r = await call(url, 'peer/sync', { since: L.in || 0, docs: out.docs, more: out.more, ...metaOut() }, true);
        if (r.status === 403 && r.j.status === 'you-blocked') { setBlocked(true); LI.state = 'blocked'; return; }
        if (r.status !== 200) throw new Error(r.j.error || ('HTTP ' + r.status));
        const before = db.seq;
        const n = applyChanges(r.j.docs);
        mergeMeta(r.j);
        L.out = out.seq;
        if (L.out === before) L.out = db.seq; /* o'zimiz endi olgan yozuvlarni qaytarib yubormaymiz */
        L.in = r.j.seq || 0;
        saveDb();
        if (!peer.synced) { peer.synced = true; console.log('  Boshqa serverdan ma\'lumotlar olindi. Server ishga tayyor.'); }
        setBlocked(false);
        savePeer();
        if (n) console.log('  ' + (r.j.name || (db.servers[id] || {}).name || id) + ' serveridan ' + n + ' ta o\'zgarish olindi');
        Object.assign(LI, { state: 'ok', url, lastOk: Date.now(), err: '' });
        if (li !== LI) Object.assign(li, LI);
        if (!r.j.more && !out.more) break;
      }
      return;
    } catch (e) { lastErr = e.name === 'TimeoutError' ? 'javob kelmadi' : (e.cause && e.cause.code) || e.message; }
  }
  Object.assign(li, { state: 'offline', err: lastErr });
  if (t.id) Object.assign(linkInfo[t.id], { state: 'offline', err: lastErr });
}
const busy = new Set(), nextAt = {};
async function meshTick() {
  if (JOIN || !peer.cluster) return;
  const now = Date.now();
  await Promise.all(targets().map(async t => {
    const k = t.id || t.name;
    if (busy.has(k) || (nextAt[k] || 0) > now) return;
    busy.add(k);
    try { await syncWith(t); } catch (e) { console.error(e); } finally {
      busy.delete(k);
      const st = (linkInfo[k] || {}).state;
      nextAt[k] = Date.now() + (st === 'ok' ? 4000 : 20000);
    }
  }));
}
function meshLoop() { meshTick().finally(() => setTimeout(meshLoop, 1000)); }
/* buyruq qatoridagi --join: token va kod bilan tizimga qo'shilish */
async function doJoin() {
  const j = JOIN;
  console.log('  ' + j.url + ' serveriga ulanmoqda…');
  let r;
  try { r = await call(j.url, 'peer/join', { id: peer.id, keyHash, name: peer.name, device: DEVICE, version: VERSION, urls: myUrls(), token: j.token, code: j.code }); }
  catch (e) { console.error('  Serverga ulanib bo\'lmadi: ' + j.url + ' (' + ((e.cause && e.cause.code) || e.message) + '). Manzil va internetni tekshiring.'); process.exit(1); }
  if (r.status !== 200 || !/^[a-f0-9]{64}$/.test(String(r.j.cluster || ''))) { console.error('  Ulanib bo\'lmadi: ' + (r.j.error || ('HTTP ' + r.status))); process.exit(1); }
  peer.cluster = r.j.cluster; peer.joined = true; peer.synced = false; peer.seeds = [j.url]; peer.seedIds = { [j.url]: r.j.id }; peer.links = {};
  savePeer();
  JOIN = null;
  console.log('  Tizimga qo\'shildi. Ma\'lumotlar olinmoqda…');
}
/* admin uchun: serverlar, takliflar */
const pubServer = e => {
  const li = linkInfo[e.id] || {};
  return { id: e.id, name: e.name, device: e.device, version: e.version, status: e.status, urls: e.urls || [], lastSeen: e.lastSeen, createdAt: e.createdAt,
    link: e.id === peer.id ? 'self' : (li.state || (li.inAt && Date.now() - li.inAt < 60000 ? 'ok' : '')), lastOk: Math.max(li.lastOk || 0, li.inAt || 0) };
};
const pubInvite = x => ({ id: x.id, name: x.name, status: x.exp < Date.now() && x.status === 'open' ? 'expired' : x.status, exp: x.exp, createdAt: x.createdAt });
/* mijoz ilovasi uchun: boshqa serverlarning manzillari (biri uzilsa o'tish uchun) */
function clientServers() {
  selfEntry();
  return Object.values(db.servers).filter(e => e.status === 'active' && (e.urls || []).length).map(e => ({ id: e.id, name: e.name, urls: e.urls }));
}
async function serversApi(req, res, p, m, me) {
  if (me.role !== 'admin') return send(res, 403, { error: 'Ruxsat yo\'q' });
  if (m === 'GET' && p === 'servers') {
    selfEntry();
    const list = Object.values(db.servers).filter(e => e.status !== 'removed').map(pubServer).sort((a, b) => (a.id === peer.id ? -1 : b.id === peer.id ? 1 : 0) || (a.createdAt || 0) - (b.createdAt || 0));
    const invites = Object.values(db.invites).filter(x => x.status === 'open').map(pubInvite).sort((a, b) => b.createdAt - a.createdAt);
    return send(res, 200, { self: peer.id, blocked: !!peer.blocked, list, invites });
  }
  /* admin bo'sh internet serverni (Oracle va h.k.) tizimga qo'shadi: shu server o'zi unga ulanadi */
  if (m === 'POST' && p === 'servers/hub') {
    if (peer.blocked || !peer.cluster) return send(res, 409, { error: 'Bu server hozir boshqa serverni qo\'sha olmaydi' });
    const b = await readBody(req, 5000);
    let raw = String(b.url || '').trim();
    if (raw && !/^https?:\/\//i.test(raw)) raw = (/[a-z]/i.test(raw.split(/[\/:]/)[0]) ? 'https://' : 'http://') + raw;
    const url = normUrl(raw);
    if (!url) return send(res, 400, { error: 'Internet server manzilini to\'g\'ri yozing, masalan https://1-2-3-4.sslip.io' });
    let r;
    try { r = await call(url, 'peer/adopt', { code: String(b.code || '').trim(), cluster: peer.cluster, id: peer.id, keyHash, name: peer.name, device: DEVICE, version: VERSION, urls: myUrls() }); }
    catch (e) { return send(res, 502, { error: 'Internet serverga ulanib bo\'lmadi: ' + url + '. Manzilni va server yoqilganini tekshiring.' }); }
    if (r.status !== 200) return send(res, r.status >= 400 && r.status < 500 ? r.status : 502, { error: r.j.error || ('Internet server xatosi ' + r.status) });
    if (!okId(r.j.id) || !/^[a-f0-9]{64}$/.test(String(r.j.keyHash || '')) || r.j.id === peer.id) return send(res, 502, { error: 'Internet server noto\'g\'ri javob berdi' });
    const now = Date.now();
    db.servers[r.j.id] = { id: r.j.id, name: String(r.j.name || '').trim().slice(0, 60) || 'Internet server', device: 'Internet server', version: '', keyHash: r.j.keyHash,
      urls: cleanUrls([url, ...(Array.isArray(r.j.urls) ? r.j.urls : [])]), via: peer.id, createdAt: now, updatedAt: now, status: 'active', stAt: now, lastSeen: now };
    saveDb();
    console.log('  Admin ' + me.name + ' internet serverni qo\'shdi: ' + url);
    return send(res, 200, { server: pubServer(db.servers[r.j.id]) });
  }
  if (m === 'POST' && p === 'servers/invite') {
    if (Object.values(db.invites).filter(x => x.status === 'open' && x.exp > Date.now()).length >= 10) return send(res, 429, { error: 'Ochiq tokenlar juda ko\'p. Keraksizlarini bekor qiling' });
    const b = await readBody(req, 10000);
    const token = newInviteToken(), code = String(crypto.randomInt(0, 1000000)).padStart(6, '0'), now = Date.now();
    const id = 'inv-' + rnd(4);
    db.invites[id] = { id, name: String(b.name || '').trim().slice(0, 60), tokHash: tokHashOf(token), codeHash: codeHashOf(token, code), status: 'open', exp: now + INVITE_MS, usedBy: '', by: me.id, createdAt: now, updatedAt: now };
    saveDb();
    console.log('  Admin ' + me.name + ' yangi server uchun token yaratdi' + (db.invites[id].name ? ': ' + db.invites[id].name : ''));
    return send(res, 200, { id, token, code, exp: now + INVITE_MS, urls: clientServers().flatMap(x => x.urls) });
  }
  const mi = /^servers\/invite\/(inv-[a-f0-9]{8})$/.exec(p);
  if (m === 'POST' && mi) {
    const x = db.invites[mi[1]];
    if (!x) return send(res, 404, { error: 'Token topilmadi' });
    if (x.status === 'open') { x.status = 'cancelled'; x.updatedAt = bump(x.updatedAt); saveDb(); }
    return send(res, 200, { ok: true });
  }
  const mm = /^servers\/(srv-[a-f0-9]{12})$/.exec(p);
  if (m === 'POST' && mm) {
    const e = db.servers[mm[1]];
    if (!e) return send(res, 404, { error: 'Server topilmadi' });
    const b = await readBody(req, 10000);
    const st = { approve: 'active', unblock: 'active', block: 'blocked', remove: 'removed' }[b.action];
    if (!st) return send(res, 400, { error: 'Amal noto\'g\'ri' });
    if (e.id === peer.id) return send(res, 400, { error: 'Siz ulangan serverning o\'zini o\'zgartirib bo\'lmaydi' });
    e.status = st; e.stAt = bump(e.stAt);
    saveDb();
    console.log('  Admin ' + me.name + ': ' + e.name + ' serveri -> ' + st);
    return send(res, 200, { ok: true });
  }
  return send(res, 404, { error: 'Topilmadi' });
}
/* ---------- HTTP ---------- */
function send(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', 'x-content-type-options': 'nosniff' });
  res.end(body);
}
function readBody(req, limit) {
  return new Promise((ok, bad) => {
    let n = 0; const parts = [];
    req.on('data', c => { n += c.length; if (n > limit) { bad(Object.assign(new Error('Juda katta'), { status: 413 })); req.destroy(); } else parts.push(c); });
    req.on('end', () => { if (!n) return ok({}); try { ok(JSON.parse(Buffer.concat(parts).toString('utf8'))); } catch (e) { bad(Object.assign(new Error('JSON noto\'g\'ri'), { status: 400 })); } });
    req.on('error', bad);
  });
}
function lanIps() {
  const out = [];
  try {
    for (const list of Object.values(os.networkInterfaces())) for (const a of list || []) if (a.family === 'IPv4' && !a.internal) out.push(a.address);
  } catch (e) {}
  return out;
}
/* ---------- ilova sahifasi (alohida index.html fayli) ---------- */
let appCache = { file: '', mtime: 0, size: 0, html: '' };
function appFile() { for (const f of APP_FILES) { try { if (fs.statSync(f).isFile()) return f; } catch (e) {} } return ''; }
function appHtml() {
  const f = appFile();
  if (!f) return '';
  try {
    const stt = fs.statSync(f);
    if (appCache.file !== f || appCache.mtime !== stt.mtimeMs || appCache.size !== stt.size) {
      const html = fs.readFileSync(f, 'utf8');
      if (!html.includes('</head>') || !html.includes('<script>')) return '';
      appCache = { file: f, mtime: stt.mtimeMs, size: stt.size, html };
    }
    return appCache.html;
  } catch (e) { return ''; }
}
function page(res) {
  const base = appHtml();
  const head = { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'content-security-policy': "frame-ancestors 'self' https://web.telegram.org https://*.telegram.org", 'x-content-type-options': 'nosniff', 'referrer-policy': 'no-referrer' };
  if (!base) {
    res.writeHead(503, head);
    return res.end('<!DOCTYPE html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Zapravka kassasi</title>' +
      '<body style="font:16px/1.5 system-ui,sans-serif;padding:24px;max-width:520px;margin:auto"><h1>Ilova fayli topilmadi</h1>' +
      '<p>Server ishlayapti, lekin ilova sahifasi (index.html) yo\'q. Uni server fayli turgan papkaga qo\'ying:</p><p><code>' + path.join(__dirname, 'index.html').replace(/[&<>]/g, '') + '</code></p></body>');
  }
  const html = base
    .replace('</head>', '<link rel="manifest" href="/manifest.webmanifest"><meta name="theme-color" content="#06222e"><link rel="icon" href="/icon-192.png"><link rel="apple-touch-icon" href="/icon-192.png">\n</head>')
    .replace('<script>', '<script>window.ZSRV=1;if(\'serviceWorker\' in navigator&&window.isSecureContext)navigator.serviceWorker.register(\'/sw.js\').catch(function(){});</script>\n<script>');
  res.writeHead(200, head);
  res.end(html);
}

/* ---------- kim nimani ko'radi ---------- */
const SEES_ALL = ['admin', 'director', 'manager', 'accountant'];
const closedAt = d => d && d.status === 'closed' ? (Number(d.closedAt) || new Date((d.date || '1970-01-01') + 'T23:59').getTime() || 0) : Infinity;
/* operator ko'radigan yozuvlar: null = hammasi */
function visibleIds(u) {
  if (SEES_ALL.includes(u.role)) return null;
  const ids = new Set(['settings']);
  const shifts = [];
  const lastOlch = {};
  for (const [id, d] of Object.entries(db.docs)) {
    if (id === 'settings') continue;
    const v = d.data || {};
    if (id.startsWith('k-')) {
      ids.add(id); /* kirim va o'lchovlarda narx yo'q, bo'chka qoldig'i uchun kerak */
      if (v.type === 'olchov' && v.tank && (Number(v.at) || 0) > (lastOlch[v.tank] || 0)) lastOlch[v.tank] = Number(v.at) || 0;
      continue;
    }
    shifts.push([id, v]);
  }
  const olchTimes = Object.values(lastOlch);
  const since = olchTimes.length ? Math.min(...olchTimes) : Infinity;
  const myName = String(u.name || '').trim().toLowerCase();
  let last = null;
  for (const [id, v] of shifts) {
    const t = closedAt(v);
    if (t === Infinity) { ids.add(id); continue; }                      /* ochiq smena */
    if (!last || t > last[1]) last = [id, t];
    if (db.owner[id] === u.id) { ids.add(id); continue; }               /* o'zi ochgan */
    if (myName && String(v.attendant || '').trim().toLowerCase() === myName) { ids.add(id); continue; } /* navbatchi sifatida uning ismi yozilgan */
    if (t > since) ids.add(id);                                         /* bo'chka qoldig'i hisobi uchun */
  }
  if (last) ids.add(last[0]);                                           /* oxirgi yopilgan smena: schetchiklar shundan olinadi */
  return ids;
}
/* sessiya bo'yicha oxirgi yuborilgan ro'yxat: ko'rinmay qolgan yozuvni telefondan olib tashlash uchun */
const sentIds = new Map();
function changes(since, u, key) {
  const vis = u ? visibleIds(u) : null;
  const prev = sentIds.get(key);
  let full = !(since > 0) || since > db.seq || (vis && !prev);
  const docs = [];
  let deleted = [];
  for (const [id, d] of Object.entries(db.docs)) {
    if (vis && !vis.has(id)) continue;
    if (full || d.seq > since || (vis && !prev.has(id))) docs.push({ id, data: stripDoc(id, d.data) });
  }
  if (!full) {
    deleted = Object.entries(db.deleted).filter(([, s]) => s > since).map(([id]) => id);
    if (vis) for (const id of prev) if (!vis.has(id) && db.docs[id]) deleted.push(id);
  }
  if (vis) sentIds.set(key, vis); else sentIds.delete(key);
  if (sentIds.size > 5000) for (const k of sentIds.keys()) if (!sessions[k]) sentIds.delete(k);
  return { seq: db.seq, full, docs, deleted };
}

/* ---------- kuzatuv: Telegram bot (Serverless) serverning holatini so'raydi ----------
   Token VPS'da bash ~/zapravka/kuzatuv.sh bilan yaratiladi va ZAPRAVKA_KUZATUV_TOKEN orqali keladi.
   Token bo'lmasa bu API yopiq. So'rov: Authorization: Bearer TOKEN */
const KZ_TOKEN = /^[A-Za-z0-9_-]{32,128}$/.test(process.env.ZAPRAVKA_KUZATUV_TOKEN || '') ? process.env.ZAPRAVKA_KUZATUV_TOKEN : '';
const kz = { fails: 0, until: 0 };
function kuzatuvOk(req) {
  if (!KZ_TOKEN) return false;
  const m = /^Bearer\s+(\S+)$/i.exec(String(req.headers.authorization || ''));
  if (!m) return false;
  return sameHex(sha('kz:' + m[1]), sha('kz:' + KZ_TOKEN));
}
function diskInfo() {
  try {
    if (typeof fs.statfsSync !== 'function') return null;
    const st = fs.statfsSync(DIR);
    return { total: st.blocks * st.bsize, free: st.bavail * st.bsize };
  } catch (e) { return null; }
}
async function kuzatuvApi(req, res, p, m) {
  if (!KZ_TOKEN) return send(res, 404, { error: 'Topilmadi' });
  if (Date.now() < kz.until) return send(res, 429, { error: 'Juda ko\'p noto\'g\'ri urinish, keyinroq' });
  if (!kuzatuvOk(req)) {
    if (++kz.fails >= 20) { kz.fails = 0; kz.until = Date.now() + 10 * 60e3; }
    return send(res, 401, { error: 'Token noto\'g\'ri' });
  }
  kz.fails = 0;
  if (m === 'GET' && p === 'kuzatuv') {
    const mem = process.memoryUsage();
    return send(res, 200, {
      ok: !joinWait(), version: VERSION, server: peer.name, time: Date.now(),
      uptime: Math.round(process.uptime()), osUptime: Math.round(os.uptime()),
      load: os.loadavg().map(x => Math.round(x * 100) / 100), cpus: os.cpus().length,
      mem: { total: os.totalmem(), free: os.freemem(), app: mem.rss },
      disk: diskInfo(), mysql: my.state || '', bot: tgBot.state || '',
      tgQueue: Array.isArray(tgc.queue) ? tgc.queue.length : 0,
      restart: process.env.ZAPRAVKA_SUPERVISED === '1'
    });
  }
  if (m === 'POST' && p === 'kuzatuv/qayta') {
    /* faqat ishla.sh ichida ishlaganda: u jarayon tugasa 5 soniyada qayta yoqadi */
    if (process.env.ZAPRAVKA_SUPERVISED !== '1') return send(res, 409, { error: 'Bu serverni o\'zi qayta yoqib bo\'lmaydi (ishla.sh orqali ishlamayapti)' });
    send(res, 200, { ok: true });
    console.log(new Date().toISOString() + ' kuzatuv: Telegram bot buyrug\'i bilan qayta yoqilmoqda');
    /* MySQL'ga yozish tugashini 10 soniyagacha kutadi */
    const t0 = Date.now(), stop = () => (!my.busy && !myFlushT) || Date.now() - t0 > 10000 ? process.exit(0) : setTimeout(stop, 300);
    setTimeout(stop, 800);
    return;
  }
  return send(res, 405, { error: 'Ruxsat etilmagan' });
}

async function api(req, res, url) {
  const p = url.pathname.slice(5);
  const m = req.method;
  if (m === 'GET' && p === 'public') {
    const list = usersAll();
    return send(res, 200, { hasUsers: list.length > 0, needCode: PUBLIC && !list.length, station: settings().station || '', version: VERSION, app: !!appHtml(), joining: joinWait(), server: { id: peer.id, name: peer.name }, servers: clientServers() });
  }
  /* group: bitta tizimdagi serverlarning umumiy belgisi (kalitning o'zi emas). Kassa ilovasi o'z tizimining serverini shu bilan taniydi */
  if (m === 'GET' && p === 'health') return send(res, 200, { ok: !joinWait(), version: VERSION, app: !!appHtml(), docs: Object.keys(db.docs).length, mysql: my.state, id: peer.id, server: peer.name, blocked: !!peer.blocked, ready: !joinWait(), group: peer.cluster ? sha('group:' + peer.cluster).slice(0, 16) : '' });
  if (p === 'kuzatuv' || p === 'kuzatuv/qayta') return kuzatuvApi(req, res, p, m);
  if (p.startsWith('peer/')) return peerApi(req, res, p, m);
  if (joinWait() && p !== 'setup' && p !== 'import') return send(res, 503, { error: joinWait() });
  if ((p === 'setup' || p === 'import') && joinWait()) return send(res, 409, { error: joinWait() });
  if (m === 'POST' && p === 'setup') {
    if (usersAll().length) return send(res, 409, { error: 'Tizim allaqachon sozlangan' });
    const b = await readBody(req, 200000);
    const ce = codeOk(req, b.code);
    if (ce) return send(res, 403, { error: ce });
    const name = String(b.name || '').trim().slice(0, 80);
    const login = normLogin(b.login), newWay = b.password !== undefined, pw = newWay ? b.password : b.pin;
    if (!name) return send(res, 400, { error: 'Ismingizni yozing' });
    if (newWay && !loginOk(login)) return send(res, 400, { error: LOGIN_ERR });
    if (newWay ? !passOk(pw) : !pinOk(pw)) return send(res, 400, { error: newWay ? PASS_ERR : 'Ism va 4-8 raqamli PIN kerak' });
    const salt = rnd(16);
    const u = { id: 'u-' + rnd(6), name, role: 'admin', status: 'active', salt, hash: pinHash(pw, salt), createdAt: Date.now() };
    if (newWay) u.login = login;
    const base = b.settings && typeof b.settings === 'object' ? b.settings : {};
    putDoc('settings', { ...base, ...(settings()), users: [u], updatedAt: Date.now() });
    setupDone();
    return send(res, 200, { token: newSession(u.id), user: pub(u) });
  }
  if (m === 'POST' && p === 'import') {
    if (usersAll().length) return send(res, 409, { error: 'Tizimda xodimlar bor. Zaxirani admin sifatida Sozlamalardan tiklang' });
    const b = await readBody(req, 30e6);
    const ce = codeOk(req, b.code);
    if (ce) return send(res, 403, { error: ce });
    const o = b.backup;
    if (!o || o.app !== 'zapravka' || !Array.isArray(o.shifts)) return send(res, 400, { error: 'Bu zapravka zaxirasi emas' });
    const su = o.settings && Array.isArray(o.settings.users) ? o.settings.users : [];
    const good = su.filter(u => u && ID_RE.test(String(u.id)) && /^[a-f0-9]{64}$/.test(String(u.hash)) && /^[a-f0-9]{8,64}$/.test(String(u.salt)) && ROLES.includes(u.role));
    if (!good.some(u => u.role === 'admin' && u.status === 'active')) return send(res, 400, { error: 'Zaxirada faol tizim admini yo\'q. Avval admin yarating, keyin zaxirani Sozlamalardan tiklang' });
    let n = 0;
    for (const s of o.shifts) if (s && typeof s.id === 'string' && ID_RE.test(s.id) && s.id !== 'settings' && !s.id.startsWith('k-')) { delete db.owner[s.id]; putDoc(s.id, s); n++; }
    for (const k of Array.isArray(o.kirim) ? o.kirim : []) if (k && typeof k.id === 'string' && /^k-/.test(k.id) && ID_RE.test(k.id)) putDoc(k.id, k);
    const seenLogin = new Set();
    putDoc('settings', { ...o.settings, users: good.map(u => {
      const x = { id: u.id, name: String(u.name || '').slice(0, 80), role: u.role, status: ['active', 'pending', 'blocked'].includes(u.status) ? u.status : 'active', salt: u.salt, hash: u.hash, createdAt: u.createdAt || Date.now() };
      const l = normLogin(u.login);
      if (loginOk(l) && !seenLogin.has(l)) { seenLogin.add(l); x.login = l; }
      return x;
    }), updatedAt: Date.now() });
    console.log('Zaxira yuklandi: ' + n + ' ta smena');
    setupDone();
    return send(res, 200, { ok: true, shifts: n });
  }
  if (m === 'POST' && p === 'register') {
    const b = await readBody(req, 10000);
    const name = String(b.name || '').trim().slice(0, 80);
    const login = normLogin(b.login), newWay = b.password !== undefined, pw = newWay ? b.password : b.pin;
    if (!usersAll().length) return send(res, 409, { error: 'Avval tizim adminini yarating' });
    if (!name) return send(res, 400, { error: 'Ismingizni yozing' });
    if (newWay && !loginOk(login)) return send(res, 400, { error: LOGIN_ERR });
    if (newWay ? !passOk(pw) : !pinOk(pw)) return send(res, 400, { error: newWay ? PASS_ERR : 'Ism va 4-8 raqamli PIN kerak' });
    if (!['operator', 'manager', 'accountant', 'director'].includes(b.role)) return send(res, 400, { error: 'Lavozim noto\'g\'ri' });
    const list = usersAll();
    if (newWay && loginTaken(list, login)) return send(res, 409, { error: 'Bu login band, boshqasini tanlang' });
    if (!newWay && list.some(u => nameKey(u) === name.toLowerCase())) return send(res, 409, { error: 'Bu ism bilan xodim bor' });
    if (list.filter(u => u.status === 'pending').length >= 20) return send(res, 429, { error: 'Tasdiq kutayotganlar juda ko\'p. Admin avval ularni ko\'rib chiqsin' });
    const rip = clientIp(req), now = Date.now(), rr = (regs.get(rip) || []).filter(t => now - t < 3600e3);
    if (rr.length >= 5) return send(res, 429, { error: 'Bu manzildan ko\'p so\'rov keldi. Bir soatdan keyin urinib ko\'ring' });
    rr.push(now); regs.set(rip, rr);
    if (regs.size > 5000) for (const [k, v] of regs) if (!v.some(t => now - t < 3600e3)) regs.delete(k);
    const salt = rnd(16);
    const nu = { id: 'u-' + rnd(6), name, role: b.role, status: 'pending', salt, hash: pinHash(pw, salt), createdAt: Date.now() };
    if (newWay) nu.login = login;
    setUsers([...list, nu]);
    return send(res, 200, { ok: true });
  }
  if (m === 'POST' && p === 'login') {
    const b = await readBody(req, 10000);
    const byId = b.login === undefined;
    const key = byId ? String(b.id || '') : normLogin(b.login);
    const pw = b.password !== undefined ? b.password : b.pin;
    const ip = clientIp(req);
    const wait = Math.max(locked('u:' + key), locked('ip:' + ip));
    if (wait) return send(res, 429, { error: 'Ko\'p marta xato kiritildi. ' + waitTxt(wait) + ' keyin urinib ko\'ring.' });
    const cands = byId ? usersAll().filter(x => x.id === key) : findByLogin(usersAll(), key);
    const u = typeof pw === 'string' && pw ? cands.find(x => sameHex(pinHash(pw, x.salt), x.hash)) : null;
    if (u && u.status === 'active') {
      fails.delete('u:' + key);
      const tv = b.tgInit ? tgInit(b.tgInit) : null;
      if (tv) { tgc.links[tv.id] = u.id; saveTg(); }
      return send(res, 200, { token: newSession(u.id), user: pub(u) });
    }
    if (u) return send(res, 403, { error: u.status === 'pending' ? 'Tizim admini hali tasdiqlamagan. Tasdiqlangach kira olasiz.' : 'Hisobingiz bloklangan. Tizim adminiga murojaat qiling.' });
    failed('u:' + key, 3600e3); failed('ip:' + ip);
    return send(res, 401, { error: byId ? 'PIN noto\'g\'ri.' : 'Login yoki parol noto\'g\'ri.' });
  }

  if (m === 'POST' && p === 'tg/app') {
    const b = await readBody(req, 20000);
    const v = tgInit(b.initData);
    if (!v) return send(res, 401, { error: 'Telegram tasdig\'i noto\'g\'ri. Kassani bot tugmasidan qayta oching.' });
    const u = usersAll().find(x => x.id === tgc.links[v.id]);
    if (u && u.status === 'active') return send(res, 200, { token: newSession(u.id), user: pub(u) });
    return send(res, 200, { need: 'login', name: v.name });
  }

  const a = auth(req);
  if (!a) return send(res, 401, { error: 'Qaytadan kiring' });
  const me = a.user;

  if (m === 'POST' && p === 'account') {
    const b = await readBody(req, 10000);
    const w = locked('acc:' + me.id);
    if (w) return send(res, 429, { error: 'Ko\'p marta xato kiritildi. ' + waitTxt(w) + ' keyin urinib ko\'ring.' });
    if (typeof b.password !== 'string' || !sameHex(pinHash(b.password, me.salt), me.hash)) { failed('acc:' + me.id, 3600e3); return send(res, 403, { error: 'Hozirgi parol noto\'g\'ri' }); }
    fails.delete('acc:' + me.id);
    const list = usersAll(), nu = { ...me };
    if (b.login !== undefined) {
      const l = normLogin(b.login);
      if (!loginOk(l)) return send(res, 400, { error: LOGIN_ERR });
      if (loginTaken(list, l, me.id)) return send(res, 409, { error: 'Bu login band, boshqasini tanlang' });
      nu.login = l;
    }
    let token = '';
    if (b.newPassword !== undefined) {
      if (!passOk(b.newPassword)) return send(res, 400, { error: PASS_ERR });
      nu.salt = rnd(16); nu.hash = pinHash(b.newPassword, nu.salt);
    }
    setUsers(list.map(x => x.id === me.id ? nu : x));
    if (nu.hash !== me.hash) { dropSessionsOf(me.id); sentIds.delete(a.key); token = newSession(me.id); }
    return send(res, 200, { ok: true, user: pub(nu), token });
  }
  if (m === 'POST' && p === 'logout') {
    const b = await readBody(req, 20000).catch(() => ({}));
    const tv = b && b.tgInit ? tgInit(b.tgInit) : null;
    if (tv && tgc.links[tv.id] === me.id) { delete tgc.links[tv.id]; saveTg(); }
    sessions[a.key].off = true; sentIds.delete(a.key); saveSessions(); return send(res, 200, { ok: true }); }
  if (m === 'GET' && p === 'changes') {
    const r = changes(Number(url.searchParams.get('since') || 0), me, a.key);
    r.me = pub(me);
    r.servers = clientServers();
    return send(res, 200, r);
  }
  const dm = /^doc\/([^/]+)$/.exec(p);
  if (dm) {
    const id = decodeURIComponent(dm[1]);
    if (!ID_RE.test(id)) return send(res, 400, { error: 'Yozuv nomi noto\'g\'ri' });
    const stored = doc(id);
    if (m === 'PUT') {
      const b = await readBody(req, 2e6);
      const data = b.data;
      if (!data || typeof data !== 'object' || Array.isArray(data)) return send(res, 400, { error: 'Yozuv bo\'sh' });
      if (!canWrite(me, id, data, stored)) return send(res, 403, { error: 'Ruxsat yo\'q' });
      if (stored && (Number(data.updatedAt) || 0) < (stored.updatedAt || 0)) return send(res, 409, { error: 'Yangiroq yozuv bor', doc: stripDoc(id, stored) });
      data.updatedAt = Number(data.updatedAt) || Date.now();
      if (id === 'settings') {
        const r = writeSettings(me, data);
        if (r.error) return send(res, r.status, { error: r.error, doc: stripDoc(id, settings()) });
        return send(res, 200, { ok: true, seq: db.seq });
      }
      if (id !== 'settings' && data.id !== undefined && data.id !== id) return send(res, 400, { error: 'Yozuv nomi mos emas' });
      if (!stored && !id.startsWith('k-')) db.owner[id] = me.id;
      putDoc(id, data);
      return send(res, 200, { ok: true, seq: db.seq });
    }
    if (m === 'DELETE') {
      if (id === 'settings' || !(me.role === 'admin' || (id.startsWith('k-') && me.role === 'manager'))) return send(res, 403, { error: 'Ruxsat yo\'q' });
      delDoc(id);
      return send(res, 200, { ok: true, seq: db.seq });
    }
  }
  if (m === 'GET' && p === 'backup') {
    if (me.role !== 'admin') return send(res, 403, { error: 'Ruxsat yo\'q' });
    const shifts = [], kirim = [];
    for (const [id, d] of Object.entries(db.docs)) { if (id === 'settings') continue; (id.startsWith('k-') ? kirim : shifts).push(stripDoc(id, d.data)); }
    return send(res, 200, { app: 'zapravka', v: 1, at: new Date().toISOString(), settings: settings(), shifts, kirim });
  }
  if (p === 'servers' || p.startsWith('servers/')) return serversApi(req, res, p, m, me);
  if (m === 'GET' && p === 'info') {
    return send(res, 200, { ips: lanIps(), port: PORT, version: VERSION });
  }
  if (p === 'tg' && m === 'GET') return send(res, 200, { ready: tgReady(), auto: tgc.auto !== false, chatName: tgc.chatName || '', hasToken: !!tgc.token, chat: me.role === 'admin' ? String(tgc.chat || '') : '', queue: tgc.queue.length, bot: tgBot.state, botError: tgBot.error, app: appUrl(), linked: Object.values(tgc.links).filter(id => id === me.id).length, linkedAll: me.role === 'admin' ? Object.keys(tgc.links).length : undefined });
  if (p === 'tg/send' && m === 'POST') {
    const b = await readBody(req, 100000);
    const text = String(b.text || '').slice(0, 40000);
    if (!text) return send(res, 400, { error: 'Matn bo\'sh' });
    if (!tgReady()) return send(res, 200, { res: 'err:Telegram sozlanmagan' });
    const shiftId = typeof b.shiftId === 'string' && ID_RE.test(b.shiftId) ? b.shiftId : '';
    const r = await tgPost(text);
    if (r === 'offline') { tgc.queue.push({ text, shiftId, at: Date.now() }); saveTg(); return send(res, 200, { res: 'offline' }); }
    if (r === 'ok' && shiftId) markSent(shiftId);
    return send(res, 200, { res: r });
  }
  if (p.startsWith('tg/') && me.role !== 'admin') return send(res, 403, { error: 'Ruxsat yo\'q' });
  if (p === 'tg/config' && m === 'POST') {
    const b = await readBody(req, 10000);
    if (typeof b.token === 'string' && b.token.trim()) {
      if (!/^\d+:[\w-]{20,}$/.test(b.token.trim())) return send(res, 400, { error: 'Token noto\'g\'ri ko\'rinishda' });
      if (b.token.trim() !== tgc.token) { tgc.token = b.token.trim(); tgRestart(); }
    }
    if (typeof b.chat === 'string') { if (b.chat.trim() && !/^-?\d+$/.test(b.chat.trim())) return send(res, 400, { error: 'Chat raqami noto\'g\'ri' }); if (b.chat.trim() !== String(tgc.chat)) tgc.chatName = ''; tgc.chat = b.chat.trim(); }
    if (typeof b.auto === 'boolean') tgc.auto = b.auto;
    if (b.forget === true) { tgc.token = ''; tgc.chat = ''; tgc.chatName = ''; tgRestart(); }
    tgc.updatedAt = bump(tgc.updatedAt);
    saveTg();
    return send(res, 200, { ok: true, ready: tgReady() });
  }
  if (p === 'tg/find' && m === 'POST') {
    if (!/^\d+:[\w-]{20,}$/.test(tgc.token || '')) return send(res, 400, { error: 'Avval bot tokenini saqlang' });
    if (tgBot.state === 'ok' || tgBot.lastChat) {
      const c = tgBot.lastChat;
      if (!c) return send(res, 200, { error: 'Chat topilmadi. Botingizga /start yozing (guruh bo\'lsa, guruhga bitta xabar yozing) va qayta bosing.' });
      tgc.chat = String(c.id); tgc.chatName = String(c.title || [c.first_name, c.last_name].filter(Boolean).join(' ') || c.username || '').slice(0, 80); tgc.updatedAt = bump(tgc.updatedAt); saveTg();
      return send(res, 200, { chat: tgc.chat, chatName: tgc.chatName });
    }
    try {
      const j = await tgCall('getUpdates', {});
      if (!j.ok) return send(res, 200, { error: 'Telegram tokenni qabul qilmadi: ' + (j.description || '') });
      const chats = (j.result || []).map(u => (u.message || u.channel_post || u.edited_message || u.my_chat_member || {}).chat).filter(Boolean);
      const c = chats[chats.length - 1];
      if (!c) return send(res, 200, { error: 'Chat topilmadi. Botingizga /start yozing (guruh bo\'lsa, guruhga bitta xabar yozing) va qayta bosing.' });
      tgc.chat = String(c.id); tgc.chatName = String(c.title || [c.first_name, c.last_name].filter(Boolean).join(' ') || c.username || '').slice(0, 80); tgc.updatedAt = bump(tgc.updatedAt); saveTg();
      return send(res, 200, { chat: tgc.chat, chatName: tgc.chatName });
    } catch (e) { return send(res, 200, { error: 'Telegramga ulanib bo\'lmadi. Server telefonida internetni tekshiring.' }); }
  }
  if (p === 'tg/test' && m === 'POST') {
    if (!tgReady()) return send(res, 200, { res: 'err:Token va chat raqamini kiriting' });
    return send(res, 200, { res: await tgPost('Zapravka kassasi: sinov xabari. Smena hisobotlari shu yerga keladi.') });
  }
  return send(res, 404, { error: 'Topilmadi' });
}

const server = http.createServer(async (req, res) => {
  try {
    if (TRUST_PROXY && req.headers['x-forwarded-proto'] === 'https') res.setHeader('strict-transport-security', 'max-age=31536000');
    const url = new URL(req.url, 'http://x');
    if (url.pathname.startsWith('/api/')) return await api(req, res, url);
    if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '/index.html')) return page(res);
    if (url.pathname === '/manifest.webmanifest') { res.writeHead(200, { 'content-type': 'application/manifest+json', 'cache-control': 'no-cache' }); return res.end(MANIFEST); }
    if (url.pathname === '/sw.js') { res.writeHead(200, { 'content-type': 'text/javascript', 'cache-control': 'no-cache' }); return res.end(SW); }
    const ic = /^\/icon-(192|512)\.png$/.exec(url.pathname);
    if (ic) { res.writeHead(200, { 'content-type': 'image/png', 'cache-control': 'max-age=86400' }); return res.end(Buffer.from(ICONS[ic[1]], 'base64')); }
    if (url.pathname === '/favicon.ico') { res.writeHead(204); return res.end(); }
    res.writeHead(302, { location: '/' }); res.end();
  } catch (e) {
    if (!res.headersSent) send(res, e.status || 500, { error: e.status ? e.message : 'Server xatosi' });
    if (!e.status) console.error(e);
  }
});
server.on('error', e => {
  if (e.code === 'EADDRINUSE') console.error(PORT + '-port band. Server allaqachon ishlayapti yoki boshqa port bering: node zapravka-server.js 8081');
  else console.error(e.message);
  process.exit(1);
});
if (process.argv.includes('--mysql-test')) {
  my.cfg = myCfg();
  if (!my.cfg) { console.error('XATO: ' + MY_FILE + ' topilmadi'); process.exit(1); }
  new MyConn(my.cfg).connect().then(async c => {
    await myTables(c);
    const r = await c.query('SELECT VERSION() AS v');
    const n = await c.query('SELECT COUNT(*) AS n FROM zapravka_docs');
    console.log('MySQL ulanishi to\'g\'ri: ' + r.rows[0].v + ', bazada ' + n.rows[0].n + ' ta yozuv.');
    c.close(); process.exit(0);
  }, e => { console.error('XATO: MySQL ga ulanib bo\'lmadi: ' + e.message); process.exit(1); });
} else myStart(true).finally(() => server.listen(PORT, HOST, () => {
  const ips = lanIps();
  console.log('');
  console.log('  Zapravka kassasi serveri ishlayapti (v' + VERSION + ')');
  console.log('  Ma\'lumotlar: ' + DIR);
  const af = appFile();
  console.log(af ? '  Ilova sahifasi: ' + af : '  DIQQAT: ilova fayli (index.html) topilmadi. Uni ' + path.join(__dirname, 'index.html') + ' ga qo\'ying.');
  console.log('');
  if (PUBLIC) {
    console.log('  Internet rejimi: ' + HOST + ':' + PORT + (TRUST_PROXY ? ' (Caddy orqali HTTPS)' : ''));
    ensureSetupCode();
    if (setupCode && !peer.joined) {
      console.log('');
      console.log('  SOZLASH KODI: ' + setupCode);
      console.log('  Birinchi adminni yaratishda yoki zaxiradan boshlashda shu kodni kiriting.');
      console.log('  Kod ' + path.join(DIR, 'sozlash-kodi.txt') + ' faylida ham turibdi.');
    }
  } else {
    console.log('  Shu telefonda oching:   http://127.0.0.1:' + PORT);
    if (ips.length) ips.forEach(ip => console.log('  Boshqa telefonlarda:     http://' + ip + ':' + PORT));
    else console.log('  Boshqa telefonlar uchun manzil: Wi-Fi sozlamalaridagi IP manzil va :' + PORT + ' (hotspotda odatda http://192.168.43.1:' + PORT + ')');
    console.log('');
    console.log('  To\'xtatish: Ctrl+C. Termux yopilsa server ham to\'xtaydi.');
  }
  console.log('  Server nomi: ' + peer.name + ' (' + DEVICE + ')');
  if (peer.url) console.log('  Boshqa serverlar uchun manzil: ' + peer.url);
  const start = () => { selfEntry(); saveDb(); meshLoop(); };
  if (JOIN) doJoin().then(start);
  else {
    if (!peer.joined && !Object.keys(db.servers).some(k => k !== peer.id)) console.log('  Bu tizimning birinchi serveri. Yangi server qo\'shish uchun admin ilovada Sozlamalar > Serverlar > "Yangi server qo\'shish" ni bosib token va kod oladi.');
    start();
  }
  console.log('');
  setTimeout(tgFlush, 3000);
  tgBot.timer = setTimeout(tgPoll, 2000);
}));
