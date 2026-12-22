// Zapravka boti: serverni tekshirish (BotFather > Serverless > Tasks, nomi: tekshir)
// Ikki yo'l bilan ishlaydi:
//  1) jadval (cron "*/5 * * * *") bilan, input bo'sh;
//  2) /kuzat buyrug'i boshlagan zanjir: har safar o'zini 5 daqiqadan keyinga qo'yadi.
import { tasks } from 'sdk';
import { get, set, owner, say, checkAndAlert } from '../lib/vps.js';

const EVERY = 300; // soniya

export default async function (input, ctx) {
  const gen = input && input.gen;
  if (gen) {
    // eski zanjir bo'lsa (/kuzat qayta bosilgan yoki /kuzatma) to'xtaydi
    if ((await get('gen')) !== gen) return;
    try {
      await tasks.enqueue('tekshir', { gen }, { delay: EVERY });
    } catch (e) {
      await set('gen', null);
      const own = await owner();
      if (own) await say(own, '⚠️ Kuzatuv zanjiri to\'xtab qoldi. Qayta yoqish: /kuzat');
    }
  }
  await checkAndAlert();
}
