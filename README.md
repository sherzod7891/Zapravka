# Zapravka
Zapravka uchun app

Yoqilg'i quyish shoxobchasi uchun sotuv va kassa hisobi ilovasi (Android).

- APKni GitHub Actions o'zi yig'adi: "Actions" bo'limida "APK yig'ish".
- Tayyor fayl: "Releases" bo'limida zapravka-kassa.apk.
- Ilova ochilganda server telefonining manzilini yozasiz yoki "Shu telefonda ishlash" ni tanlaysiz.

## Server: MySQL baza (ixtiyoriy)
Server ma'lumotlarni sukut bo'yicha JSON fayllarda saqlaydi. MySQL/MariaDB'da saqlash uchun VPS'da:

    bash ~/zapravka/mysql.sh

Skript host, baza nomi, login va parolni so'raydi. Keyin `mysql2` paketini o'rnatadi va serverni qayta yoqadi.
Birinchi ishga tushishda mavjud ma'lumotlar MySQL'ga o'zi ko'chiriladi. JSON fayllar esa zaxira bo'lib yozilishda davom etadi.
Jadvallar: `zapravka_users` (xodimlar, login, parol xeshi), `zapravka_smenalar` (smenalar, Z hisobot),
`zapravka_kirimlar` (yoqilg'i kirimlari), `zapravka_docs` (barcha yozuvlarning asl nusxasi), `zapravka_kv` (sessiya va sozlamalar).
