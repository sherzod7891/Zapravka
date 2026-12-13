#!/usr/bin/env bash
# Zapravka kassasi serverini Oracle Cloud (Ubuntu 22.04 yoki 24.04) mashinasiga o'rnatadi.
#
# Ishlatish (mashinaga SSH bilan kirgandan keyin):
#   curl -fsSL https://raw.githubusercontent.com/sherzod7891/Zapravka/main/server/oracle-setup.sh -o zs.sh
#   sudo bash zs.sh
#
# Nima qiladi:
#   - Node.js 24 va Caddy (avtomatik HTTPS) o'rnatadi
#   - kassa serverini va ilova sahifasini (index.html) /opt/zapravka ga qo'yadi, ma'lumotlar /var/lib/zapravka/data da turadi
#   - serverni tizim xizmati qiladi: mashina qayta yonsa ham o'zi ishga tushadi
#   - 80 va 443 portlarni mashinaning ichki to'sig'ida (iptables) ochadi
#   - https://<IP-manzil>.sslip.io manzilini sozlaydi
# Qayta ishga tushirsangiz, server va ilova fayllarini yangilaydi, ma'lumotlarga tegmaydi.
# O'z domeningiz bo'lsa: sudo DOMAIN=kassa.misol.uz bash zs.sh

set -euo pipefail
RAW="https://raw.githubusercontent.com/sherzod7891/Zapravka/main/server"
RAW_APP="https://raw.githubusercontent.com/sherzod7891/Zapravka/main/app/src/main/assets/index.html"
APP_DIR=/opt/zapravka
DATA_DIR=/var/lib/zapravka/data
PORT=8080

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
die() { printf '\n\033[31mXATO: %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || die "sudo bilan ishga tushiring: sudo bash zs.sh"
[ -f /etc/debian_version ] || die "Bu skript Ubuntu uchun. Mashinani Ubuntu bilan yarating."
export DEBIAN_FRONTEND=noninteractive

# 1 GB xotirali kichik mashinada o'rnatish yiqilmasin deb 1 GB swap qo'shamiz
mem_mb=$(awk '/MemTotal/{print int($2/1024)}' /proc/meminfo)
if [ "$mem_mb" -lt 2000 ] && ! swapon --show | grep -q .; then
  say "Xotira kam ($mem_mb MB), 1 GB swap qo'shilmoqda"
  fallocate -l 1G /swapfile || dd if=/dev/zero of=/swapfile bs=1M count=1024
  chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

say "Kerakli paketlar"
echo iptables-persistent iptables-persistent/autosave_v4 boolean true | debconf-set-selections
echo iptables-persistent iptables-persistent/autosave_v6 boolean true | debconf-set-selections
apt-get update -q
apt-get install -y -q curl ca-certificates gnupg debian-keyring debian-archive-keyring apt-transport-https iptables-persistent

node_major=$(node -v 2>/dev/null | sed 's/^v\([0-9]*\).*/\1/' || true)
if [ -z "$node_major" ] || [ "$node_major" -lt 20 ]; then
  say "Node.js 24 o'rnatilmoqda"
  curl -fsSL https://deb.nodesource.com/setup_24.x | bash -
  apt-get install -y -q nodejs
fi
NODE=$(command -v node) || die "Node.js o'rnatilmadi"
echo "Node.js: $($NODE -v)"

if ! command -v caddy >/dev/null; then
  say "Caddy o'rnatilmoqda"
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --batch --yes --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' > /etc/apt/sources.list.d/caddy-stable.list
  chmod o+r /usr/share/keyrings/caddy-stable-archive-keyring.gpg /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -q
  apt-get install -y -q caddy
fi

say "Kassa serveri va ilova fayllari"
id zapravka >/dev/null 2>&1 || useradd --system --home /var/lib/zapravka --shell /usr/sbin/nologin zapravka
mkdir -p "$APP_DIR" "$DATA_DIR"
chown -R zapravka:zapravka /var/lib/zapravka
chmod 700 /var/lib/zapravka "$DATA_DIR"
curl -fsSL "$RAW/zapravka-server.js" -o "$APP_DIR/zapravka-server.new.js"
"$NODE" --check "$APP_DIR/zapravka-server.new.js" || die "Yuklangan server fayli buzuq"
mv "$APP_DIR/zapravka-server.new.js" "$APP_DIR/zapravka-server.js"
chmod 644 "$APP_DIR/zapravka-server.js"
curl -fsSL "$RAW_APP" -o "$APP_DIR/index.html.new"
grep -q '</head>' "$APP_DIR/index.html.new" || die "Yuklangan ilova fayli buzuq"
mv "$APP_DIR/index.html.new" "$APP_DIR/index.html"
chmod 644 "$APP_DIR/index.html"

cat > /etc/systemd/system/zapravka.service <<EOF
[Unit]
Description=Zapravka kassasi serveri
After=network-online.target
Wants=network-online.target

[Service]
User=zapravka
Group=zapravka
Environment=HOST=127.0.0.1 TRUST_PROXY=1 ZAPRAVKA_PUBLIC=1 ZAPRAVKA_DATA=$DATA_DIR
ExecStart=$NODE $APP_DIR/zapravka-server.js $PORT
Restart=always
RestartSec=3
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
ReadWritePaths=/var/lib/zapravka

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable zapravka >/dev/null 2>&1
systemctl restart zapravka

say "Portlar 80 va 443 (mashina ichidagi to'siq)"
for p in 443 80; do
  if ! iptables -C INPUT -p tcp -m state --state NEW --dport "$p" -j ACCEPT 2>/dev/null; then
    n=$(iptables -L INPUT --line-numbers -n | awk '$2=="REJECT"{print $1; exit}')
    if [ -n "$n" ]; then iptables -I INPUT "$n" -p tcp -m state --state NEW --dport "$p" -j ACCEPT
    else iptables -A INPUT -p tcp -m state --state NEW --dport "$p" -j ACCEPT; fi
  fi
done
netfilter-persistent save >/dev/null 2>&1 || iptables-save > /etc/iptables/rules.v4

if [ -z "${DOMAIN:-}" ]; then
  ip=$(curl -fsS -4 --max-time 10 https://checkip.amazonaws.com | tr -d '[:space:]' || true)
  [[ "$ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "Tashqi IP manzil aniqlanmadi. Qayta urinib ko'ring yoki DOMAIN=... bering"
  DOMAIN="${ip//./-}.sslip.io"
fi

# boshqa serverlar (masalan zapravkadagi telefonlar) shu manzil orqali ulanadi
mkdir -p /etc/systemd/system/zapravka.service.d
printf '[Service]\nEnvironment=ZAPRAVKA_URL=https://%s\n' "$DOMAIN" > /etc/systemd/system/zapravka.service.d/url.conf
systemctl daemon-reload
systemctl restart zapravka

say "Caddy: https://$DOMAIN"
cat > /etc/caddy/Caddyfile <<EOF
$DOMAIN {
	encode gzip
	reverse_proxy 127.0.0.1:$PORT
}
EOF
systemctl enable caddy >/dev/null 2>&1
systemctl restart caddy

say "Tekshirish"
ok=""
for i in $(seq 1 30); do
  if curl -fsS --max-time 5 "https://$DOMAIN/api/public" >/dev/null 2>&1; then ok=1; break; fi
  sleep 3
done

echo
echo "  Manzil:  https://$DOMAIN"
if [ -n "$ok" ]; then echo "  HTTPS ishlayapti."
else
  echo "  HTTPS hali javob bermadi. Odatda sabab: Oracle sahifasida 80 va 443 portlar ochilmagan."
  echo "  Portlarni ochib, 2-3 daqiqa kutib, skriptni qayta ishga tushiring."
  echo "  Caddy xabarlari: sudo journalctl -u caddy -n 30"
fi
if [ -f "$DATA_DIR/sozlash-kodi.txt" ]; then
  echo
  echo "  SOZLASH KODI: $(cat "$DATA_DIR/sozlash-kodi.txt")"
  echo "  Birinchi admin yaratishda yoki zaxiradan boshlashda shu kod so'raladi."
fi
echo
echo "  Server holati: sudo systemctl status zapravka"
echo "  Yangilash:     shu skriptni qayta ishga tushiring (ma'lumotlar saqlanib qoladi)"
echo
