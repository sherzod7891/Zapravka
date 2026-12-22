# Zapravka boti: VPS kuzatuvi (Telegram Serverless)

Bot VPS'dagi kassa serverini har 5 daqiqada tekshiradi. Ketma-ket 2 marta javob bo'lmasa sizga yozadi, qayta ishlaganda ham xabar beradi.
Buyruqlar (faqat sizda ishlaydi): /holat, /kuzat, /kuzatma, /qayta. Boshqa hammaga bot avvalgidek "Kassani ochish" tugmasini beradi.

## 1. VPS'ni yangilash (SSH)

```
curl -fsSL https://raw.githubusercontent.com/sherzod7891/Zapravka/main/server/vps-setup.sh -o vps.sh
bash vps.sh
bash ~/zapravka/kuzatuv.sh
```

Oxirgi buyruq `/ulash ...` bilan boshlanadigan qatorni chiqaradi. Uni to'liq nusxalang. Bu maxfiy kalit, boshqa joyga yozmang.

## 2. BotFather > Zapravka > Serverless

Har bir faylni ochib, matnini to'liq joylang va saqlang:

1. **Database**: `tgcloud/schema.js` ni joylang, Save. O'zgarishni qo'llashni so'rasa, tasdiqlang.
2. **Library**: yangi fayl `vps.js`, ichiga `tgcloud/lib/vps.js`.
3. **Handlers**: `message` ga `tgcloud/handlers/message.js`, `callback_query` ga `tgcloud/handlers/callback_query.js`.
4. **Tasks**: yangi task `tekshir`, ichiga `tgcloud/tasks/tekshir.js`. Jadval qo'yish joyi bo'lsa: `*/5 * * * *`.

## 3. Botda

1. 1-qadamda nusxalagan `/ulash ...` qatorini botga yuboring. Bot uni darhol o'chiradi va "Ulandi" deb javob beradi.
2. Tasks bo'limida jadval qo'yib bo'lmagan bo'lsa, `/kuzat` yuboring.
3. `/holat` bilan tekshiring.

## Bilish kerak

- Serverless yoqilganda botning xabarlarini Telegram o'zi qabul qiladi, VPS'dagi kassa endi xabarlarni olmaydi. /start ga Serverless javob beradi (o'sha "Kassani ochish" tugmasi). Kassa Telegram ichida VPS'dan ochilaveradi, smena hisobotlari ham avvalgidek keladi.
- Kassa sozlamalaridagi "Chat raqamini topish" tugmasi Serverless yoqilganda ishlamaydi. Chat allaqachon sozlangan bo'lsa, bunga ehtiyoj yo'q.
- /qayta faqat kassa dasturini qayta yoqadi. VPS mashinasi o'chgan bo'lsa, bot buni sizga xabar qiladi, lekin uni yoqa olmaydi.
- Kalitni almashtirish: `bash ~/zapravka/kuzatuv.sh yangi`, keyin yangi `/ulash` qatorini botga yuboring.
