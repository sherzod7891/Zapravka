#!/usr/bin/env bash
# Zapravka serverini oddiy VPS'ga o'rnatish (root, sudo, systemd va Caddy shart emas).
# HTTPS'ni xosting o'zi beradi va so'rovni shu mashinadagi portga uzatadi.
#
# Ishlatish (SSH orqali kirgach):
#   curl -fsSL https://raw.githubusercontent.com/sherzod7891/Zapravka/main/server/vps-setup.sh -o vps.sh
#   bash vps.sh 10597 https://id597.vps.doliyev.uz
#
# Keyin:
#   ~/zapravka/holat.sh       server ishlayaptimi, sozlash kodi
#   ~/zapravka/qayta.sh       qayta yoqish
#   ~/zapravka/toxtat.sh      to'xtatish
#   ~/zapravka/mysql.sh       ma'lumotlarni MySQL bazada saqlash (ixtiyoriy)
#   bash vps.sh ...           yangilash (ma'lumotlar qoladi)
set -eu

PORT="${1:-10597}"
URL="${2:-}"
BASE="${ZS_DIR:-$HOME/zapravka}"
RAW="${ZS_RAW:-https://raw.githubusercontent.com/sherzod7891/Zapravka/main}"
DATA="$BASE/data"
LOGF="$BASE/server.log"

die() { echo "XATO: $*" >&2; exit 1; }
case "$PORT" in ''|*[!0-9]*) die "Port raqam bo'lishi kerak, masalan: bash vps.sh 10597 https://id597.vps.doliyev.uz" ;; esac
case "$URL" in ''|https://*|http://*) ;; *) URL="https://$URL" ;; esac
command -v curl >/dev/null || die "curl yo'q. Xosting yordamiga yozing."
mkdir -p "$BASE/bin" "$DATA"
cd "$BASE"

# 1. Node.js (tizimda 18 yoki yangisi bo'lsa shuni oladi, bo'lmasa shu papkaga yuklaydi)
NODE=""
for c in "$BASE/node/bin/node" "$(command -v node 2>/dev/null || true)"; do
  [ -n "$c" ] && [ -x "$c" ] || continue
  v=$("$c" -v 2>/dev/null | sed 's/^v\([0-9]*\).*/\1/') || continue
  if [ "${v:-0}" -ge 18 ]; then NODE="$c"; break; fi
done
if [ -z "$NODE" ]; then
  case "$(uname -m)" in
    x86_64|amd64) ARCH=x64 ;;
    aarch64|arm64) ARCH=arm64 ;;
    *) die "Bu protsessor turi ($(uname -m)) uchun Node.js topilmadi" ;;
  esac
  echo "Node.js yuklanmoqda ($ARCH)…"
  D="https://nodejs.org/dist/latest-v22.x"
  F=$(curl -fsSL "$D/SHASUMS256.txt" | grep " node-v[0-9.]*-linux-$ARCH.tar.gz\$" | head -1) || true
  [ -n "$F" ] || die "Node.js ro'yxatini olib bo'lmadi (internetni tekshiring)"
  SUM=${F%% *}; NAME=${F##* }
  curl -fsSL "$D/$NAME" -o "$BASE/node.tar.gz"
  echo "$SUM  $BASE/node.tar.gz" | sha256sum -c - >/dev/null || die "Node.js fayli buzilgan, qayta urinib ko'ring"
  rm -rf "$BASE/node" && mkdir -p "$BASE/node"
  tar xzf "$BASE/node.tar.gz" -C "$BASE/node" --strip-components=1
  rm -f "$BASE/node.tar.gz"
  NODE="$BASE/node/bin/node"
fi
echo "Node.js: $("$NODE" -v)"
NPM="$(dirname "$NODE")/npm"
[ -x "$NPM" ] || NPM="$(command -v npm 2>/dev/null || true)"

# 2. Server fayllari
curl -fsSL --retry 3 --retry-delay 2 "$RAW/server/zapravka-server.js" -o "$BASE/zapravka-server.new.js" \
  || die "Server faylini GitHub'dan yuklab bo'lmadi (internetni tekshirib, qayta urinib ko'ring)"
[ -s "$BASE/zapravka-server.new.js" ] || die "Server fayli bo'sh yuklandi, qayta urinib ko'ring"
"$NODE" --check "$BASE/zapravka-server.new.js" || die "Yuklangan server fayli buzuq ($("$NODE" -v), $(wc -c <"$BASE/zapravka-server.new.js") bayt). Qayta urinib ko'ring"
curl -fsSL --retry 3 --retry-delay 2 "$RAW/app/src/main/assets/index.html" -o "$BASE/index.html.new" \
  || die "Sahifa faylini GitHub'dan yuklab bo'lmadi (internetni tekshirib, qayta urinib ko'ring)"
grep -q "</html>" "$BASE/index.html.new" || die "Yuklangan sahifa to'liq emas"
mv "$BASE/zapravka-server.new.js" "$BASE/zapravka-server.js"
mv "$BASE/index.html.new" "$BASE/index.html"

# MySQL sozlangan bo'lsa, unga kerakli paket (yangilashda ham tekshiriladi)
if [ -f "$BASE/mysql.env" ] && [ ! -d "$BASE/node_modules/mysql2" ]; then
  [ -n "$NPM" ] || die "MySQL uchun npm kerak, lekin topilmadi"
  echo "mysql2 paketi o'rnatilmoqda…"
  [ -f "$BASE/package.json" ] || echo '{"private":true}' > "$BASE/package.json"
  ( cd "$BASE" && "$NPM" install --no-audit --no-fund mysql2 >/dev/null ) || die "mysql2 paketini o'rnatib bo'lmadi"
fi

# 3. Sozlamalar va boshqaruv skriptlari
[ -f "$BASE/sozlama.sh" ] && . "$BASE/sozlama.sh" 2>/dev/null || true
[ -n "$URL" ] || URL="${ZS_URL:-}"
cat > "$BASE/sozlama.sh" <<EOF
ZS_PORT='$PORT'
ZS_URL='$URL'
EOF

cat > "$BASE/ishla.sh" <<EOF
#!/usr/bin/env bash
# Server to'xtab qolsa 5 soniyadan keyin o'zi qayta yoqiladi
cd "$BASE"
. "$BASE/sozlama.sh"
export ZAPRAVKA_DATA="$DATA" ZAPRAVKA_APP="$BASE/index.html" ZAPRAVKA_PUBLIC=1 TRUST_PROXY=1 HOST=0.0.0.0
[ -n "\$ZS_URL" ] && export ZAPRAVKA_URL="\$ZS_URL"
# Telegram bot tokeni (bot.sh yozadi, faqat shu foydalanuvchi o'qiy oladi)
[ -f "$BASE/bot-token" ] && export ZAPRAVKA_BOT_TOKEN="\$(cat "$BASE/bot-token")"
# MySQL sozlamalari (mysql.sh yozadi, faqat shu foydalanuvchi o'qiy oladi)
[ -f "$BASE/mysql.env" ] && { set -a; . "$BASE/mysql.env"; set +a; }
while [ ! -f "$BASE/toxtatilgan" ]; do
  "$NODE" "$BASE/zapravka-server.js" "\$ZS_PORT" >>"$LOGF" 2>&1 || true
  [ -f "$BASE/toxtatilgan" ] && break
  echo "\$(date '+%F %T') server to'xtadi, qayta yoqilmoqda" >>"$LOGF"
  sleep 5
done
EOF

cat > "$BASE/toxtat.sh" <<EOF
#!/usr/bin/env bash
touch "$BASE/toxtatilgan"
[ -f "$BASE/pid" ] && kill -- -\$(cat "$BASE/pid") 2>/dev/null || kill \$(cat "$BASE/pid" 2>/dev/null) 2>/dev/null || true
pkill -f "$BASE/zapravka-server.js" 2>/dev/null || true
rm -f "$BASE/pid"
echo "Server to'xtatildi"
EOF

cat > "$BASE/yoq.sh" <<EOF
#!/usr/bin/env bash
# Server yoqilmagan bo'lsa yoqadi (cron ham shuni har 5 daqiqada chaqiradi)
rm -f "$BASE/toxtatilgan"
if [ -f "$BASE/pid" ] && kill -0 \$(cat "$BASE/pid") 2>/dev/null; then exit 0; fi
# log juda katta bo'lsa qisqartiriladi
[ -f "$LOGF" ] && [ \$(wc -c <"$LOGF") -gt 5000000 ] && tail -n 2000 "$LOGF" >"$LOGF.1" && mv "$LOGF.1" "$LOGF"
if command -v setsid >/dev/null; then setsid nohup bash "$BASE/ishla.sh" >/dev/null 2>&1 < /dev/null &
else nohup bash "$BASE/ishla.sh" >/dev/null 2>&1 < /dev/null & fi
echo \$! > "$BASE/pid"
EOF

cat > "$BASE/qayta.sh" <<EOF
#!/usr/bin/env bash
bash "$BASE/toxtat.sh" >/dev/null; sleep 2; bash "$BASE/yoq.sh"; sleep 3; bash "$BASE/holat.sh"
EOF

cat > "$BASE/bot.sh" <<EOF
#!/usr/bin/env bash
# Telegram bot tokenini serverga yozadi. Token ekranda ko'rinmaydi va chatga yozilmaydi.
#   bash ~/zapravka/bot.sh         token kiritish yoki almashtirish
#   bash ~/zapravka/bot.sh ochir   botni serverdan uzish
if [ "\$1" = "ochir" ]; then rm -f "$BASE/bot-token"; echo "Bot tokeni o'chirildi"; bash "$BASE/qayta.sh"; exit 0; fi
printf "BotFather bergan tokenni joylang (ekranda ko'rinmaydi) va Enter bosing: "
read -rs T; echo
T="\$(printf %s "\$T" | tr -d '[:space:]')"
if ! printf %s "\$T" | grep -Eq '^[0-9]+:[A-Za-z0-9_-]{20,}\$'; then echo "XATO: bu bot tokeniga o'xshamaydi. Token 123456:ABC... ko'rinishida bo'ladi."; exit 1; fi
J="\$(curl -s --max-time 15 "https://api.telegram.org/bot\$T/getMe" || true)"
if printf %s "\$J" | grep -q '"ok":true'; then
  echo "Bot topildi: @\$(printf %s "\$J" | sed -n 's/.*"username":"\([^"]*\)".*/\1/p')"
elif [ -z "\$J" ]; then echo "Telegramga ulanib bo'lmadi, token tekshirilmadi, lekin saqlanadi."
else echo "XATO: Telegram bu tokenni qabul qilmadi. BotFather'dan tokenni qayta nusxalang."; exit 1; fi
umask 077; printf %s "\$T" > "$BASE/bot-token"; chmod 600 "$BASE/bot-token"
echo "Token saqlandi. Server qayta yoqilmoqda..."
bash "$BASE/qayta.sh"
EOF

cat > "$BASE/admin-parol.sh" <<EOF
#!/usr/bin/env bash
# Tizim admini parolini unutsa: yangi parol qo'yadi. Parol ekranda ko'rinmaydi.
. "$BASE/sozlama.sh"
printf "Admin logini (admin bitta bo'lsa, shunchaki Enter bosing): "
read -r L
printf "Yangi parol (kamida 6 belgi, ekranda ko'rinmaydi): "; read -rs P1; echo
printf "Yangi parolni takrorlang: "; read -rs P2; echo
if [ "\$P1" != "\$P2" ]; then echo "XATO: parollar bir xil emas"; exit 1; fi
if [ \${#P1} -lt 6 ]; then echo "XATO: parol kamida 6 belgi bo'lsin"; exit 1; fi
bash "$BASE/toxtat.sh" >/dev/null; sleep 2
[ -f "$BASE/mysql.env" ] && { set -a; . "$BASE/mysql.env"; set +a; }
ZAPRAVKA_DATA="$DATA" ZAPRAVKA_NEW_PASS="\$P1" ZAPRAVKA_ADMIN_LOGIN="\$L" "$NODE" "$BASE/zapravka-server.js" --admin-parol
R=\$?
bash "$BASE/yoq.sh"; sleep 3; bash "$BASE/holat.sh"
exit \$R
EOF

cat > "$BASE/holat.sh" <<EOF
#!/usr/bin/env bash
. "$BASE/sozlama.sh"
H="\$(curl -fsS --max-time 5 "http://127.0.0.1:\$ZS_PORT/api/health" 2>/dev/null)"
if [ -n "\$H" ]; then
  echo "Server ishlayapti (port \$ZS_PORT)"
  case "\$H" in *'"storage":"mysql"'*) echo "Baza: MySQL" ;; *'"storage":"mysql-xato"'*) echo "Baza: MySQL ga yozib bo'lmayapti! Ma'lumot JSON faylda saqlanmoqda. Log: tail $LOGF" ;; *) echo "Baza: JSON fayllar ($DATA)" ;; esac
else echo "Server javob bermayapti. Oxirgi yozuvlar:"; tail -n 15 "$LOGF" 2>/dev/null; fi
[ -n "\$ZS_URL" ] && echo "Manzil: \$ZS_URL"
echo "Mashina yoqilganiga: \$(uptime -p 2>/dev/null || uptime)"
grep "to'xtadi" "$LOGF" 2>/dev/null | tail -n 3
[ -f "$BASE/bot-token" ] && echo "Telegram bot: token sozlangan" || echo "Telegram bot: token yo'q (bash $BASE/bot.sh bilan kiritiladi)"
[ -f "$DATA/sozlash-kodi.txt" ] && echo "SOZLASH KODI: \$(cat "$DATA/sozlash-kodi.txt")"
true
EOF
cat > "$BASE/mysql.sh" <<EOF
#!/usr/bin/env bash
# Ma'lumotlarni MySQL (MariaDB) bazada saqlashni yoqadi. Parol ekranda ko'rinmaydi.
#   bash ~/zapravka/mysql.sh         MySQL ni ulash yoki sozlamani almashtirish
#   bash ~/zapravka/mysql.sh ochir   MySQL ni uzish (server yana faqat JSON fayllar bilan ishlaydi)
# Birinchi ulanganda mavjud ma'lumotlar MySQL ga o'zi ko'chiriladi. JSON fayllar zaxira bo'lib yozilishda davom etadi.
if [ "\$1" = "ochir" ]; then rm -f "$BASE/mysql.env"; echo "MySQL uzildi"; bash "$BASE/qayta.sh"; exit 0; fi
printf "MySQL host [127.0.0.1]: "; read -r MH; MH="\${MH:-127.0.0.1}"
printf "Port [3306]: "; read -r MP; MP="\${MP:-3306}"
printf "Baza nomi: "; read -r MD
printf "Foydalanuvchi [\$MD]: "; read -r MU; MU="\${MU:-\$MD}"
printf "Parol (ekranda ko'rinmaydi): "; read -rs MW; echo
[ -n "\$MD" ] || { echo "XATO: baza nomi kerak"; exit 1; }
case "\$MP" in *[!0-9]*) echo "XATO: port raqam bo'lsin"; exit 1 ;; esac
if [ ! -d "$BASE/node_modules/mysql2" ]; then
  echo "mysql2 paketi o'rnatilmoqda…"
  cd "$BASE" && { [ -f package.json ] || echo '{"private":true}' > package.json; } && "$NPM" install --no-audit --no-fund mysql2 >/dev/null || { echo "XATO: mysql2 o'rnatilmadi"; exit 1; }
fi
T="$BASE/mysql.env.new"
umask 077
{ printf 'ZAPRAVKA_MYSQL_HOST=%q\n' "\$MH"; printf 'ZAPRAVKA_MYSQL_PORT=%q\n' "\$MP"; printf 'ZAPRAVKA_MYSQL_DATABASE=%q\n' "\$MD"; printf 'ZAPRAVKA_MYSQL_USER=%q\n' "\$MU"; printf 'ZAPRAVKA_MYSQL_PASSWORD=%q\n' "\$MW"; } > "\$T"
chmod 600 "\$T"
# ulanishni tekshirish
if ! ( set -a; . "\$T"; set +a; cd "$BASE" && "$NODE" -e "require('mysql2/promise').createConnection({host:process.env.ZAPRAVKA_MYSQL_HOST,port:+process.env.ZAPRAVKA_MYSQL_PORT,user:process.env.ZAPRAVKA_MYSQL_USER,password:process.env.ZAPRAVKA_MYSQL_PASSWORD,database:process.env.ZAPRAVKA_MYSQL_DATABASE,connectTimeout:10000}).then(c=>c.end()).catch(e=>{console.error(e.message);process.exit(1)})" ); then
  rm -f "\$T"; echo "XATO: MySQL ga ulanib bo'lmadi. Ma'lumotlarni tekshirib qayta urinib ko'ring."; exit 1
fi
mv "\$T" "$BASE/mysql.env"
echo "MySQL ga ulandi. Server qayta yoqilmoqda..."
bash "$BASE/qayta.sh"
EOF

chmod +x "$BASE"/*.sh

# 4. Avtomatik yoqish: cron bo'lsa mashina qayta yoqilganda va har 5 daqiqada tekshiradi
if command -v crontab >/dev/null 2>&1; then
  ( crontab -l 2>/dev/null | grep -v "$BASE/yoq.sh" ; echo "@reboot bash $BASE/yoq.sh"; echo "*/5 * * * * bash $BASE/yoq.sh" ) | crontab - 2>/dev/null \
    && echo "Avtomatik yoqish sozlandi (cron)" || echo "DIQQAT: cron'ga yozib bo'lmadi. Mashina qayta yoqilsa: bash $BASE/yoq.sh"
else
  echo "DIQQAT: bu mashinada cron yo'q. Mashina qayta yoqilsa: bash $BASE/yoq.sh"
fi
# Cron bo'lmasa ham: SSH yoki panel terminaliga har kirganda server o'chiq bo'lsa o'zi yoqiladi
for rc in "$HOME/.bashrc" "$HOME/.profile"; do
  [ -f "$rc" ] || continue
  grep -q "zapravka/yoq.sh" "$rc" 2>/dev/null && continue
  printf '\n# Zapravka serveri o'"'"'chiq bo'"'"'lsa yoqiladi\n[ -x "%s/yoq.sh" ] && bash "%s/yoq.sh" >/dev/null 2>&1\n' "$BASE" "$BASE" >> "$rc"
done

# 5. Ishga tushirish (yangilashda eski jarayon almashtiriladi)
bash "$BASE/toxtat.sh" >/dev/null 2>&1 || true
sleep 1
bash "$BASE/yoq.sh"
ok=0
for i in $(seq 1 30); do
  if curl -fsS --max-time 3 "http://127.0.0.1:$PORT/api/health" >/dev/null 2>&1; then ok=1; break; fi
  sleep 1
done
echo
echo "=============================================="
if [ $ok = 1 ]; then echo "  Zapravka serveri ishlayapti (port $PORT)"; else echo "  Server yoqilmadi. Sababi:"; tail -n 20 "$LOGF" 2>/dev/null; fi
[ -n "$URL" ] && echo "  Manzil: $URL"
if [ -f "$DATA/sozlash-kodi.txt" ]; then
  echo "  SOZLASH KODI: $(cat "$DATA/sozlash-kodi.txt")"
  echo "  Bu kodni telefon serverdan \"Internet serverni ulash\" da yoki birinchi kirishda kiritasiz."
fi
echo "=============================================="
