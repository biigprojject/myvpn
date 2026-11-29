#!/bin/bash
# ============================================================
#  نصب خودکار Xray با VLESS + Reality روی سرور (Ubuntu/Debian)
#  بعد از اجرا یک لینک vless:// می‌دهد که در اپ بچسبانی.
#  آی‌پی این سرور (Reserved IP در Oracle) برای همیشه ثابت می‌ماند.
# ============================================================
set -e

PORT=443
SNI="www.microsoft.com"   # دامنه‌ای که Reality از آن تقلید می‌کند

echo "==> نصب Xray..."
bash -c "$(curl -L https://github.com/XTLS/Xray-install/raw/main/install.sh)" @ install

XRAY=/usr/local/bin/xray

echo "==> ساخت کلیدها..."
UUID=$($XRAY uuid)
KEYS=$($XRAY x25519)
PRIV=$(echo "$KEYS" | grep -i PrivateKey | awk '{print $2}')
PUB=$(echo "$KEYS" | grep -i PublicKey | awk '{print $2}')
SHORTID=$(openssl rand -hex 8)

echo "==> نوشتن کانفیگ..."
cat > /usr/local/etc/xray/config.json <<EOF
{
  "inbounds": [{
    "port": $PORT,
    "protocol": "vless",
    "settings": {
      "clients": [{"id": "$UUID", "flow": "xtls-rprx-vision"}],
      "decryption": "none"
    },
    "streamSettings": {
      "network": "tcp",
      "security": "reality",
      "realitySettings": {
        "show": false,
        "dest": "$SNI:443",
        "xver": 0,
        "serverNames": ["$SNI"],
        "privateKey": "$PRIV",
        "minClientVer": "",
        "maxClientVer": "",
        "maxTimeDiff": 0,
        "shortIds": ["$SHORTID"]
      }
    },
    "sniffing": { "enabled": true, "destOverride": ["http", "tls", "quic"] }
  }],
  "outbounds": [{ "protocol": "freedom" }]
}
EOF

echo "==> راه‌اندازی سرویس..."
systemctl enable xray >/dev/null 2>&1 || true
systemctl restart xray

echo "==> باز کردن پورت $PORT در فایروال..."
ufw allow $PORT/tcp >/dev/null 2>&1 || true
iptables -I INPUT -p tcp --dport $PORT -j ACCEPT 2>/dev/null || true
netfilter-persistent save >/dev/null 2>&1 || true

IP=$(curl -s ifconfig.me || curl -s ipinfo.io/ip)

echo ""
echo "============================================================"
echo "  لینک کانفیگ سرور شما (کپی کن و در اپ بچسبان):"
echo ""
echo "vless://$UUID@$IP:$PORT?security=reality&encryption=none&type=tcp&flow=xtls-rprx-vision&sni=$SNI&fp=chrome&pbk=$PUB&sid=$SHORTID#MyServer"
echo ""
echo "  آی‌پی سرور: $IP"
echo "============================================================"
