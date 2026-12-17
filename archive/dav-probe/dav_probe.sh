#!/usr/bin/env bash
# WebDAV 能力探针 —— 对照架构文档 §8 的协议依赖逐项验证
# 用法: dav_probe.sh <baseurl> <user> <pass> [label]
# baseurl 例: http://127.0.0.1:8191/dav/saves
set -u

BASE="${1%/}"; U="$2"; P="$3"; LABEL="${4:-$1}"
R="_syncprobe"
TMP=$(mktemp); trap 'rm -f "$TMP"' EXIT
printf 'hello-savesync-v1' > "$TMP"

P_=0; F_=0; W_=0
ok(){ echo "  PASS  $1"; P_=$((P_+1)); }
ng(){ echo "  FAIL  $1  -> $2"; F_=$((F_+1)); }
wk(){ echo "  WARN  $1  -> $2"; W_=$((W_+1)); }

c(){ curl -s -o /dev/null -w '%{http_code}' --max-time 20 -u "$U:$P" "$@"; }
b(){ curl -s --max-time 20 -u "$U:$P" "$@"; }

echo "=================================================="
echo "## $LABEL"
echo "   $BASE"
echo "=================================================="

# 清理
c -X DELETE "$BASE/$R" >/dev/null 2>&1

# 1. MKCOL
s=$(c -X MKCOL "$BASE/$R"); case "$s" in 201|200) ok "MKCOL 建目录 [$s]";; *) ng "MKCOL 建目录" "$s";; esac

# 2. 逐级 MKCOL（一次建多级通常会 409，这里测逐级是否可行）
c -X MKCOL "$BASE/$R/a" >/dev/null; c -X MKCOL "$BASE/$R/a/b" >/dev/null
s=$(c -X MKCOL "$BASE/$R/a/b/c")
case "$s" in 201|200) ok "逐级 MKCOL (a/b/c) [$s]";; *) ng "逐级 MKCOL" "$s";; esac

# 3. PUT
s=$(c -T "$TMP" "$BASE/$R/f1.srm"); case "$s" in 201|204|200) ok "PUT 上传 [$s]";; *) ng "PUT 上传" "$s";; esac

# 4. GET 内容回读
got=$(b "$BASE/$R/f1.srm")
[ "$got" = "hello-savesync-v1" ] && ok "GET 内容一致" || ng "GET 内容不一致" "${got:0:30}"

# 5. If-None-Match: * 防覆盖（期望 412）
s=$(c -H 'If-None-Match: *' -T "$TMP" "$BASE/$R/f1.srm")
case "$s" in 412) ok "If-None-Match:* 拒绝覆盖 [412]";; 201|204|200) ng "If-None-Match:* 未生效（会静默覆盖）" "$s";; *) wk "If-None-Match:* 非标准响应" "$s";; esac

# 6. PROPFIND Depth:1
body=$(b -X PROPFIND -H 'Depth: 1' "$BASE/$R/" 2>/dev/null)
s=$(c -X PROPFIND -H 'Depth: 1' "$BASE/$R/")
if [ "$s" = "207" ]; then
  echo "$body" | grep -q 'f1\.srm' && ok "PROPFIND Depth:1 列出条目 [207]" || ng "PROPFIND 未列出 f1.srm" "$s"
else
  ng "PROPFIND Depth:1" "$s"
fi

# 7. PROPFIND 返回的 href 是否百分号编码（重建清单依赖）
enc=$(echo "$body" | grep -o '%[0-9A-Fa-f]\{2\}' | head -1)
[ -n "$enc" ] && ok "PROPFIND href 为百分号编码 ($enc)" || wk "PROPFIND href 未见百分号编码" "需确认原始字节"

# 8. PROPFIND 是否给 getcontentlength / getlastmodified
echo "$body" | grep -qi 'getcontentlength' && ok "PROPFIND 含 getcontentlength" || ng "PROPFIND 缺 getcontentlength" "无法比对大小"
echo "$body" | grep -qi 'getlastmodified' && ok "PROPFIND 含 getlastmodified" || ng "PROPFIND 缺 getlastmodified" "无法判新"

# 9. MOVE（归档到 _trash 的基础）
s=$(c -X MOVE -H "Destination: $BASE/$R/moved.srm" "$BASE/$R/f1.srm")
case "$s" in 201|204|200) ok "MOVE 改名/移动 [$s]";; *) ng "MOVE" "$s";; esac

# 10. MOVE 到不存在目录（跨目录，_trash 需要）
c -X MKCOL "$BASE/$R/_trash" >/dev/null
s=$(c -X MOVE -H "Destination: $BASE/$R/_trash/moved.srm" "$BASE/$R/moved.srm")
case "$s" in 201|204|200) ok "MOVE 跨目录 [$s]";; *) ng "MOVE 跨目录" "$s";; esac

# 11. LOCK
lockbody='<?xml version="1.0" encoding="utf-8"?><D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype><D:owner><D:href>savesync</D:href></D:owner></D:lockinfo>'
hdr=$(curl -s -D - -o /dev/null --max-time 20 -u "$U:$P" -X LOCK -H 'Content-Type: application/xml; charset=utf-8' --data "$lockbody" "$BASE/$R/_trash/moved.srm" 2>/dev/null)
ls=$(echo "$hdr" | head -1 | grep -oE '[0-9]{3}')
tok=$(echo "$hdr" | grep -i '^Lock-Token:' | tr -d '\r')
case "$ls" in
  200|201) [ -n "$tok" ] && ok "LOCK 可用 [$ls] $(echo "$tok"|cut -c1-40)" || wk "LOCK 返回 $ls 但无 Lock-Token" "可能不完全实现";;
  405|501) wk "LOCK 未实现 [$ls]" "需走无锁降级路径";;
  *) wk "LOCK 异常 [$ls]" "需实测降级";;
esac

# 12. 中文文件名（UTF-8 + 百分号编码两种）
cn=$(python3 -c 'import urllib.parse;print(urllib.parse.quote("存档-测试.srm"))' 2>/dev/null || echo "%E5%AD%98%E6%A1%A3-%E6%B5%8B%E8%AF%95.srm")
s=$(c -T "$TMP" "$BASE/$R/$cn")
case "$s" in 201|204|200) ok "中文名 PUT（百分号编码）[$s]";; *) ng "中文名 PUT（百分号编码）" "$s";; esac
body2=$(b -X PROPFIND -H 'Depth: 1' "$BASE/$R/" 2>/dev/null)
echo "$body2" | grep -q '存档-测试' && ok "中文名回读一致（未乱码）" || { echo "$body2" | grep -qE '%E5%AD%98|%e5%ad%98' && ok "中文名回读为编码形式（可解析）" || wk "中文名回读未找到" "需查编码一致性"; }

# 13. ETag / Last-Modified 头
h=$(curl -s -I --max-time 20 -u "$U:$P" "$BASE/$R/_trash/moved.srm" 2>/dev/null | tr -d '\r')
echo "$h" | grep -qi '^etag:' && ok "HEAD 含 ETag" || wk "HEAD 无 ETag" "只能靠 Last-Modified"
echo "$h" | grep -qi '^last-modified:' && ok "HEAD 含 Last-Modified" || wk "HEAD 无 Last-Modified" "无法判新"

# 14. 大文件（1MB 分片上传稳健性）
dd if=/dev/urandom of="$TMP.big" bs=1M count=1 2>/dev/null
s=$(c -T "$TMP.big" "$BASE/$R/big.bin"); sz=$(b "$BASE/$R/big.bin" | wc -c)
if [ "$s" = "201" ] || [ "$s" = "204" ]; then
  [ "$sz" -eq 1048576 ] && ok "1MB PUT 完整（$sz 字节）" || ng "1MB PUT 大小不符" "$sz"
else ng "1MB PUT" "$s"; fi
rm -f "$TMP.big"

# 15. DELETE
s=$(c -X DELETE "$BASE/$R")
case "$s" in 200|204|207) ok "DELETE 清理 [$s]";; *) wk "DELETE 清理" "$s";; esac

echo "--------------------------------------------------"
echo "   小计: PASS=$P_  FAIL=$F_  WARN=$W_"
echo
