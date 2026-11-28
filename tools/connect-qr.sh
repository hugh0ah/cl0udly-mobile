#!/bin/sh
# Connect a phone to OpenCode v2 on this computer with the OFFICIAL pairing QR.
# Starts `opencode serve` on the local network, mints a one-time code with
# POST /api/pair and prints the QR the app scans (or an opencodepair://remote link).
#
#   curl -fsSL https://raw.githubusercontent.com/hugh0ah/cl0udly-mobile/main/tools/connect-qr.sh | sh
#   PORT=4500 NAME=Laptop sh connect-qr.sh
#
# Requires OpenCode v2.0.25+ on PATH (e.g. /usr/bin/opencode). No 1.x download.
set -e

PORT="${PORT:-4096}"
NAME="${NAME:-$(hostname 2>/dev/null || echo Computer)}"

OC="$(command -v opencode || true)"
[ -z "$OC" ] && OC=/usr/bin/opencode
if [ ! -x "$OC" ]; then
  echo "OpenCode v2 is not installed. Install it from https://opencode.ai/docs/install"
  exit 1
fi
V="$($OC --version 2>/dev/null | awk '{print $2}')"
case "$V" in
  2.*) ;;
  *) echo "This script needs OpenCode v2.0.25+ (found: ${V:-unknown}). The app no longer speaks 1.x."; exit 1 ;;
esac

# this computer's address on the local network
IP=""
if command -v ip >/dev/null 2>&1; then
  IP=$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i < NF; i++) if ($i == "src") { print $(i + 1); exit }}')
fi
[ -z "$IP" ] && command -v ipconfig >/dev/null 2>&1 && IP=$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true)
[ -z "$IP" ] && IP=$(hostname -I 2>/dev/null | awk '{print $1}')
if [ -z "$IP" ]; then
  echo "Couldn't find this computer's address on the local network."
  exit 1
fi

# a new password on every run
PASS=$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')

# start the server; stop it on Ctrl+C
OPENCODE_SERVER_PASSWORD="$PASS" "$OC" serve --hostname 0.0.0.0 --port "$PORT" >/dev/null 2>&1 &
SERVER=$!
trap 'kill $SERVER 2>/dev/null || true' INT TERM EXIT

URL="http://$IP:$PORT"
# wait for the API, then mint a one-time pairing code (valid 5 min, works once)
for i in $(seq 1 60); do
  curl -fsS -u "opencode:$PASS" "$URL/api/info" >/dev/null 2>&1 && break
  sleep 0.5
done
PAIR=$(curl -fsS -u "opencode:$PASS" -X POST "$URL/api/pair")
CODE=$(printf '%s' "$PAIR" | sed -n 's/.*"code"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')
if [ -z "$CODE" ]; then
  echo "Could not create a pairing code. Response: $PAIR"
  exit 1
fi

# the payload the official app expects: {"code":"…","urls":[…]}
PAYLOAD="{\"code\":\"$CODE\",\"urls\":[\"$URL\"]}"
# ...and the equivalent deep link, handy when the camera isn't available
LINK="opencodepair://remote?u=$(printf '%s' "$URL" | od -An -tx1 -v | tr -d '\n ' | sed 's/../%&/g')&code=$CODE&n=$(printf '%s' "$NAME" | od -An -tx1 -v | tr -d '\n ' | sed 's/../%&/g')"

echo
if command -v qrencode >/dev/null 2>&1; then
  qrencode -t ansiutf8 -m 2 "$PAYLOAD"
elif command -v python3 >/dev/null 2>&1 && python3 -c 'import qrcode' 2>/dev/null; then
  python3 -c 'import sys, qrcode; q = qrcode.QRCode(border=2); q.add_data(sys.argv[1]); q.print_ascii(invert=True)' "$PAYLOAD"
else
  echo "(Install 'qrencode' to see a QR code here.)"
fi
echo
echo "  OpenRemote → Remote devices → Add device → Scan QR code"
echo "  Or paste this link: $LINK"
echo "  Pairing code: $CODE (5 minutes, one use)"
echo "  Server: $URL — password $PASS"
echo "  Stop with Ctrl+C."
echo

wait $SERVER
