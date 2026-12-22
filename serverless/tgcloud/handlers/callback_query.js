// Zapravka boti: tugmalar (BotFather > Serverless > Handlers > callback_query)
import { api } from 'sdk';
import { isOwner, restart } from '../lib/vps.js';

export default async function (q) {
  const data = q.data || '';
  if (data !== 'qayta_ha' && data !== 'qayta_yoq') { await api.answerCallbackQuery({ callback_query_id: q.id }); return; }
  if (!(await isOwner(q.from.id))) {
    await api.answerCallbackQuery({ callback_query_id: q.id, text: 'Ruxsat yo\'q' });
    return;
  }
  const msg = q.message;
  const edit = async text => {
    if (msg) { try { await api.editMessageText({ chat_id: msg.chat.id, message_id: msg.message_id, text }); } catch (e) {} }
  };
  if (data === 'qayta_yoq') {
    await api.answerCallbackQuery({ callback_query_id: q.id });
    await edit('Bekor qilindi.');
    return;
  }
  await api.answerCallbackQuery({ callback_query_id: q.id, text: 'Yuborilmoqda...' });
  const r = await restart();
  await edit(r.ok
    ? 'Kassa dasturi qayta yoqilmoqda. 10-15 soniyadan keyin /holat bilan tekshiring.'
    : 'Qayta yoqilmadi: ' + r.error + '\nVPS\'ga SSH bilan kirib: bash ~/zapravka/qayta.sh');
}
