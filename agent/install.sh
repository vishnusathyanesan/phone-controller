#!/data/data/com.termux/files/usr/bin/sh
# Installs or updates phonectl in Termux. Safe to re-run: keeps config.json and parental.json.
# Usage (on the server phone, in Termux):  sh install.sh
set -e
DIR="$HOME/phonectl"
SRC="$(cd "$(dirname "$0")" && pwd)"
command -v python >/dev/null 2>&1 || pkg install -y python
mkdir -p "$DIR/lists" "$DIR/out" "$HOME/.termux/boot"
cp "$SRC/phonectl.py" "$DIR/phonectl.py"
if [ ! -f "$DIR/config.json" ]; then
  TOKEN=$(python -c 'import secrets; print(secrets.token_urlsafe(24))')
  sed "s/__TOKEN__/$TOKEN/" "$SRC/config.example.json" > "$DIR/config.json"
  chmod 600 "$DIR/config.json"
  echo "New access token (enter it in the app): $TOKEN"
else
  echo "Keeping existing config.json"
fi
cat > "$HOME/.termux/boot/50-phonectl.sh" <<BOOT
#!/data/data/com.termux/files/usr/bin/sh
termux-wake-lock 2>/dev/null
# ~/phonectl/bin may hold an su helper (root via local adb) when Termux has no su
[ -d "$DIR/bin" ] && export PATH="$DIR/bin:\$PATH"
cd "$DIR" && nohup python phonectl.py >> "$DIR/log.txt" 2>&1 &
BOOT
chmod 700 "$HOME/.termux/boot/50-phonectl.sh"
pkill -f 'python phonectl.py' 2>/dev/null || true
sleep 1
sh "$HOME/.termux/boot/50-phonectl.sh"
sleep 2
curl -s "http://127.0.0.1:$(python -c 'import json;print(json.load(open("'"$DIR"'/config.json"))["port"])')/api/ping" && echo " <- phonectl is running"
