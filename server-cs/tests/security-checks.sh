#!/usr/bin/env bash
# 安全项回归（HttpRouter / Pairing）—— 对着一个跑着的 dev 实例打真请求。
#
#   MonitorX.exe --no-tray --port=8133 --ws-port=8134 --discovery-port=8135 \
#                --test-wall=some.jpg          # --test-wall 只是为了让 /api/game/wall 走 200 分支
#   BASE=http://<局域网IP>:8133 [TOKEN=<pairing.json 里的 token>] bash tests/security-checks.sh
#
# 必须用局域网 IP 而不是 127.0.0.1：HttpRouter.cs:67 对本机永远放行，
# 从回环地址打过去鉴权分支根本不会被执行（401 也就测不出来）。
# TOKEN 不传就从 %APPDATA%\MonitorX\pairing.json 里取第一个已配对客户端的 token。
set -u
BASE="${BASE:-http://127.0.0.1:8133}"
TOKEN="${TOKEN:-}"
if [ -z "$TOKEN" ]; then
  pf="$APPDATA/MonitorX/pairing.json"
  [ -f "$pf" ] && TOKEN="$(grep -o '"token": *"[0-9a-f]\{32\}"' "$pf" | head -1 | grep -o '[0-9a-f]\{32\}')"
fi

pass=0; fail=0
chk() { # chk <说明> <期望码> <实际码>
  if [ "$2" = "$3" ]; then pass=$((pass+1)); printf '  ok    %-52s %s\n' "$1" "$3";
  else fail=$((fail+1)); printf '  FAIL  %-52s 期望 %s 实得 %s\n' "$1" "$2" "$3"; fi
}
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

echo "BASE=$BASE  TOKEN=${TOKEN:0:6}…(${#TOKEN} 字符)"
echo
echo "[1] 定长时间 token 比较（HttpRouter.cs:67 鉴权分支）"
chk "无 token → 401"                401 "$(code "$BASE/api/stats")"
chk "空 token → 401"               401 "$(code -H 'X-Pair-Token;' "$BASE/api/stats")"
chk "全错 token → 401"             401 "$(code -H 'X-Pair-Token: 0000000000000000000000000000ff' "$BASE/api/stats")"
# 长度对、只差最后一字的错 token：老的 != 会一路比到底，而「只差第一个字」的
# 会立刻短路 —— 两者耗时差就是可猜前缀的时序旁路。现在都走定长时间比较。
chk "首字符不同的错 token → 401"    401 "$(code -H "X-Pair-Token: z${TOKEN:1}" "$BASE/api/stats")"
chk "末字符不同的错 token → 401"    401 "$(code -H "X-Pair-Token: ${TOKEN%?}z" "$BASE/api/stats")"
chk "长度不同的错 token → 401"      401 "$(code -H "X-Pair-Token: ${TOKEN%?}" "$BASE/api/stats")"
chk "正确 token → 200"             200 "$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/stats")"
chk "正确 token 取 selftest → 200"  200 "$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/selftest")"
chk "未配对时 /api/game/wall → 401" 401 "$(code "$BASE/api/game/wall")"
chk "/api/pair 免 token（错码 403）" 403 "$(code -X POST -H 'Content-Type: application/json' -d '{"code":"000000","name":"t"}' "$BASE/api/pair")"

echo
echo "[2] 海报 key 校验（Wall.KeyOk，HttpRouter.cs 的 /api/game/wall）"
chk "traversal ../../windows/win.ini → 400" 400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=../../../../windows/win.ini' "$BASE/api/game/wall")"
chk "绝对路径 C:\\...  → 400"                400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=C:\Windows\System32\config\sam' "$BASE/api/game/wall")"
chk "反斜杠穿越 ..\\..\\win.ini → 400"       400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=..\..\win.ini' "$BASE/api/game/wall")"
chk "保留名 NUL.jpg → 400"                   400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=NUL.jpg' "$BASE/api/game/wall")"
chk "编码分隔符 ..%2f..%2fetc → 400"         400 "$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/game/wall?k=..%2f..%2fboot.ini")"
chk "控制字符 a%00b → 400"                   400 "$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/game/wall?k=a%00b")"
chk "裸 .. → 400"                            400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=..' "$BASE/api/game/wall")"
chk "双重编码 ..%252f → 400"                 400 "$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/game/wall?k=..%252f..%252fwindows")"
chk "UNC \\\\host\\share → 400"               400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode 'k=\\host\share\wall.jpg' "$BASE/api/game/wall")"
chk "超长 80 字符 → 400"                     400 "$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode "k=$(printf 'a%.0s' $(seq 80)).exe" "$BASE/api/game/wall")"
# 合法值必须照旧放行（进程名带空格、连字符、中文都算合法）
for k in "league of legends.exe" "Valorant-Win64-Shipping.exe" "DOOM (1993).exe" "gta5 (1).exe"; do
  c=$(code -H "X-Pair-Token: $TOKEN" --get --data-urlencode "k=$k" "$BASE/api/game/wall")
  case "$c" in 400|401) fail=$((fail+1)); printf '  FAIL  合法 key 被拒: %-34s %s\n' "$k" "$c";;
             *) pass=$((pass+1)); printf '  ok    合法 key 放行 %-34s -> %s\n' "$k" "$c";; esac
done
# 中文名走写死的百分号编码：Git Bash 会把裸中文塞成 '?'（'?' 本来就该拒），
# 直接 encode 才能验到真机上 encodeURIComponent 发出来的那串字节。
c=$(code -H "X-Pair-Token: $TOKEN" "$BASE/api/game/wall?k=%E8%8D%92%E9%87%8E%E5%A4%A7%E9%95%96%E5%AE%A2.exe")
[ "$c" != 400 ] && [ "$c" != 401 ] \
  && { pass=$((pass+1)); echo "  ok    合法 key 放行 荒野大镖客.exe(utf8)              -> $c"; } \
  || { fail=$((fail+1)); echo "  FAIL  中文名 key 被拒 $c"; }

echo
echo "[3] 海报响应头（换了游戏不能还贴旧图）"
h=$(curl -sI -H "X-Pair-Token: $TOKEN" --get --data-urlencode "k=league of legends.exe" "$BASE/api/game/wall" | tr -d '\r')
echo "$h" | grep -qi '^Cache-Control: no-store' \
  && { pass=$((pass+1)); echo "  ok    Cache-Control: no-store"; } \
  || { fail=$((fail+1)); echo "  FAIL  缺 no-store：$(echo "$h" | grep -i cache-control || echo 无)"; }
echo "$h" | grep -qi 'max-age' \
  && { fail=$((fail+1)); echo "  FAIL  还在发 max-age"; } \
  || { pass=$((pass+1)); echo "  ok    已无 max-age=300"; }

echo
echo "[4] 时序观测（不判定，只看不该有悬崖）—— 每个 120 次取中位毫秒"
timing() { # timing <label> <token>
  local t="$2" best
  best=$(for i in $(seq 120); do
      curl -s -o /dev/null -w '%{time_total}\n' -H "X-Pair-Token: $t" "$BASE/api/stats"
    done | sort -n | sed -n '60p')
  printf '  %-26s %s s\n' "$1" "$best"
}
timing "首字符就错" "z${TOKEN:1}"
timing "末字符才错" "${TOKEN%?}z"
timing "长度差一位" "${TOKEN%?}"
timing "正确 token" "$TOKEN"

echo
echo "合计: $pass 通过 / $fail 失败"
[ "$fail" -eq 0 ]
