#!/usr/bin/env bash
# 開発環境（DEV_LOGIN=true）で API を一通り呼ぶ確認用スクリプト。使い方: scripts/smoke.sh [BASE_URL]
set -euo pipefail
B=${1:-http://localhost:8136}
# sbirds-lib の CSRF は、Cookie 付きで出どころのヘッダーが無い POST を断る. 画面からの要求と同じく Sec-Fetch-Site を付ける
curl() { command curl -H 'Sec-Fetch-Site: same-origin' "$@"; }
J=$(mktemp -d)
CA="$J/a" CB="$J/b" CG="$J/g"
req() { # cookie method path [json]
  local c=$1 m=$2 p=$3 d=${4:-}
  if [ -n "$d" ]; then curl -sS -b "$c" -c "$c" -X "$m" -H 'Content-Type: application/json' -d "$d" "$B$p"
  else curl -sS -b "$c" -c "$c" -X "$m" "$B$p"; fi
}
jqv() { python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }
enc() { python3 -c "import urllib.parse,sys; print(urllib.parse.quote(sys.argv[1]))" "$1"; }
echo "== login";          req $CA POST /auth/dev-login '{"name":"山田 太郎","email":"yamada@example.com","admin":true}' >/dev/null
                          req $CB POST /auth/dev-login '{"name":"佐藤 花子","email":"sato@example.com"}' >/dev/null
S="smoke-$(date +%H%M%S)"
echo "== create $S";      req $CA POST /api/databases "{\"name\":\"スモーク $S\",\"slug\":\"$S\",\"visibility\":\"restricted\"}" | jqv "(d['slug'], d['role'])"
echo "== 限定は見えない";    req $CB GET /api/databases/$S/search | jqv "d.get('error')"
echo "== 分類・タグ";       C=$(req $CA POST /api/databases/$S/categories '{"name":"経費"}' | jqv "d['id']")
                          T=$(req $CA POST /api/databases/$S/tags '{"name":"よくある","color":"#33B679"}' | jqv "d['id']")
echo "== QA";             req $CA POST /api/databases/$S/entries "{\"questions\":[\"交通費の精算方法は？\",\"電車代の申請\"],\"answer\":\"月末までに経費の画面から申請します\",\"internalNote\":\"担当: 経理\",\"categoryId\":\"$C\",\"tagIds\":[\"$T\"]}" | jqv "(d['no'], d['questions'])"
                          req $CA POST /api/databases/$S/entries '{"questions":["有給休暇の申請は？"],"answer":"前日までに勤怠の画面から","status":"draft"}' | jqv "d['status']"
echo "== 公開にする";       req $CA PATCH /api/databases/$S/settings '{"visibility":"public"}' | jqv "d['database']['visibility']"
echo "== ゲストが探す";      req $CG GET "/api/databases/$S/search?q=$(enc 'コウツウヒ 精算')" | jqv "(d['total'], [e['internalNote'] for e in d['exact'] + d['fuzzy'] + d['loose']])"
                          req $CG GET "/api/databases/$S/search?q=$(enc '精算申請')" | jqv "[(len(d['exact']), len(d['fuzzy']), len(d['loose']))]"
echo "== 編集者は下書きも";   req $CA GET "/api/databases/$S/search?status=draft" | jqv "d['total']"
echo "== 書き出し";         req $CG GET /api/databases/$S/export.csv | sed -n 1,2p
echo "== 取り込み（確かめ）";  printf '番号,分類,質問1,回答,タグ1\n1,経費,交通費は？,取り込みで変えた,よくある\n,勤怠,残業の申請は？,上長の承認をもらいます,\n' > "$J/in.csv"
                          curl -sS -b $CA -X POST --data-binary @"$J/in.csv" "$B/api/databases/$S/import?dryRun=true" | jqv "(d['created'], d['updated'], d['dryRun'])"
echo "== 取り込み";         curl -sS -b $CA -X POST --data-binary @"$J/in.csv" "$B/api/databases/$S/import" | jqv "(d['created'], d['updated'], d['dryRun'])"
echo "== mcp";            KEY=$(req $CA POST /api/me/api-keys '{"name":"smoke","scopes":["read","write"]}' | jqv "d['key']")
mcp() { curl -sS -X POST $B/mcp -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' -d "$1"; }
mcp '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' | jqv "[t['name'] for t in d['result']['tools']]"
mcp "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"search_qa\",\"arguments\":{\"database\":\"$S\",\"query\":\"残業\"}}}" | jqv "d['result']['content'][0]['text']"
echo "== delete";         req $CA DELETE /api/databases/$S
echo "ok"
