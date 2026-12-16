#!/usr/bin/env bash
# 演示数据重置：把 demo 账号的文档恢复到干净、可演示的状态。
#
# 用法（在服务器上执行）：
#   bash deploy/reset-demo.sh                 # 用默认地址 http://localhost:8080
#   BASE=http://192.168.88.50:8080 bash deploy/reset-demo.sh
#
# 为什么走 HTTP 接口而不是直接改数据库：
#   接口路径就是用户真实使用的路径，重置一次等于回归测试一次；
#   直接 TRUNCATE 表则绕过了业务逻辑，可能留下孤儿向量。

set -euo pipefail

BASE="${BASE:-http://localhost:8080}"
DEMO_USER="${DEMO_USER:-demo}"
DEMO_PASS="${DEMO_PASS:-demo12345}"
DOC_DIR="$(cd "$(dirname "$0")" && pwd)/demo-docs"

# 每次操作前重新登录：token 是轮换制的，拿新的最省事
login() {
    curl -s -X POST "$BASE/login" \
        -H 'Content-Type: application/json' \
        -d "{\"username\":\"$DEMO_USER\",\"password\":\"$DEMO_PASS\"}" \
        | sed -n 's/.*"token":"\([^"]*\)".*/\1/p'
}

echo "== 1/4 确保演示账号存在（$DEMO_USER）=="
curl -s -X POST "$BASE/register" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$DEMO_USER\",\"password\":\"$DEMO_PASS\"}" > /dev/null || true
TOKEN="$(login)"
if [ -z "$TOKEN" ]; then
    echo "登录失败，请检查账号密码或服务是否正常"
    exit 1
fi
echo "  登录成功"

echo "== 2/4 清空演示账号已有的文档 =="
IDS=$(curl -s "$BASE/api/kb/documents" -H "Authorization: Bearer $TOKEN" \
      | grep -o '"id":[0-9]*' | cut -d: -f2 || true)
if [ -z "$IDS" ]; then
    echo "  没有需要清理的文档"
else
    for id in $IDS; do
        TOKEN="$(login)"
        curl -s -X DELETE "$BASE/api/kb/document/$id" \
            -H "Authorization: Bearer $TOKEN" > /dev/null
        echo "  已删除文档 id=$id"
    done
fi

echo "== 3/4 重新上传演示文档 =="
shopt -s nullglob
count=0
for f in "$DOC_DIR"/*.txt; do
    TOKEN="$(login)"
    RESULT=$(curl -s -X POST "$BASE/api/kb/upload" \
        -H "Authorization: Bearer $TOKEN" \
        -F "file=@$f;type=text/plain")
    echo "  $(basename "$f") -> $RESULT"
    count=$((count + 1))
done
shopt -u nullglob

if [ "$count" -eq 0 ]; then
    echo "  警告：$DOC_DIR 下没有 .txt 文件"
fi

echo "== 4/4 当前状态 =="
TOKEN="$(login)"
curl -s "$BASE/api/kb/documents" -H "Authorization: Bearer $TOKEN"
echo
echo "完成。演示账号：$DEMO_USER / $DEMO_PASS"