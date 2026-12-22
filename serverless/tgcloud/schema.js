// Zapravka boti: Serverless bazasi (BotFather > Serverless > Database ga shu matnni qo'yib Save bosing)
import { table, text } from 'sdk/db';

// Oddiy kalit-qiymat jadvali: token, egasi, kuzatuv holati
export const kv = table('kv', {
  key: text('key').primaryKey(),
  value: text('value'),
});
