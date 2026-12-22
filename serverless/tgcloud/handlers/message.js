// Zapravka boti: xabarlar (BotFather > Serverless > Handlers > message)
import { api, tasks } from 'sdk';
import { VPS_URL, set, isOwner, say, probe, problemText, statusText, statusReport } from '../lib/vps.js';

const HELP = [
  'Kuzatuv buyruqlari:',
  '/holat — kassa serveri, RAM, disk',
  '/kuzat — har 5 daqiqada tekshirishni yoqish',
  '/kuzatma — tekshirishni o\'chirish',
  '/qayta — kassa dasturini qayta yoqish',
].join('\n');

async function kassaButton(chatId) {
  await say(chatId, 'Zapravka kassasi. Kassani ochish uchun pastdagi tugmani bosing. Birinchi marta login va parolingizni kiritasiz, keyin o\'zi kiradi.', {
    reply_markup: { inline_keyboard: [[{ text: '⛽ Kassani ochish', web_app: { url: VPS_URL + '/' } }]] },
  });
}

export default async function (message) {
  if (!message.chat || message.chat.type !== 'private' || typeof message.text !== 'string') return;
  const chatId = message.chat.id;
  const from = message.from ? String(message.from.id) : '';
  const text = message.text.trim();
  const cmd = text.split(/\s+/)[0].split('@')[0].toLowerCase();

  if (cmd === '/ulash') {
    // token chatda qolmasin
    try { await api.deleteMessage({ chat_id: chatId, message_id: message.message_id }); } catch (e) {}
    const token = (text.split(/\s+/)[1] || '').trim();
    if (!/^[A-Za-z0-9_-]{32,128}$/.test(token)) {
      await say(chatId, 'Token noto\'g\'ri ko\'rinishda. VPS\'da bash ~/zapravka/kuzatuv.sh ni ishga tushirib, chiqqan qatorni to\'liq nusxalab yuboring.');
      return;
    }
    // egani faqat VPS tokenini bilgan odam o'rnata oladi: token VPS'da tekshiriladi
    const p = await probe(token);
    if (!p.ok) {
      await say(chatId, 'Ulanmadi. ' + problemText(p));
      return;
    }
    await set('token', token);
    await set('owner', from);
    await set('fails', 0);
    await set('down', null);
    await say(chatId, 'Ulandi. Endi kassa serveri haqidagi xabarlar sizga keladi.\n\n' + statusText(p.data) + '\n\n' + HELP);
    return;
  }

  if (await isOwner(from)) {
    if (cmd === '/holat') { await say(chatId, await statusReport()); return; }
    if (cmd === '/kuzat') {
      const gen = String(Date.now());
      await set('gen', gen);
      await tasks.enqueue('tekshir', { gen });
      await say(chatId, 'Kuzatuv yoqildi: kassa serveri har 5 daqiqada tekshiriladi. Ketma-ket 2 marta javob bermasa sizga yozaman, qayta ishlaganda ham xabar beraman.');
      return;
    }
    if (cmd === '/kuzatma') {
      await set('gen', null);
      await say(chatId, 'Kuzatuv zanjiri o\'chirildi. Qayta yoqish: /kuzat');
      return;
    }
    if (cmd === '/qayta') {
      await say(chatId, 'Kassa dasturi qayta yoqilsinmi? Ishlayotgan kassachilar bir necha soniya ulanmay turadi.', {
        reply_markup: { inline_keyboard: [[{ text: 'Ha, qayta yoq', callback_data: 'qayta_ha' }, { text: 'Yo\'q', callback_data: 'qayta_yoq' }]] },
      });
      return;
    }
    if (cmd === '/yordam' || cmd === '/help') { await say(chatId, HELP); return; }
  }

  // boshqa hamma xabarga: kassani ochish tugmasi (VPS'dagi bot ham shunday javob berardi)
  await kassaButton(chatId);
}
