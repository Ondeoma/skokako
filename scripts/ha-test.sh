#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、データベースの作成・QA の作成・検索が続けられるか（流れは lib.sh の ha_check）
# 作成・QA の作成・読み出しは、ラウンドロビンでそれぞれ別のノードに当たる
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
PREFIX="ha-$(date +%s)"
ha_create() {
  local slug="$PREFIX-$1"
  ha_api POST /api/databases "{\"name\":\"HA 試験 $1\",\"slug\":\"$slug\",\"visibility\":\"login\"}" >/dev/null
  ha_api POST "/api/databases/$slug/entries" "{\"questions\":[\"$1 の質問\"],\"answer\":\"$1 の回答\"}" >/dev/null
  echo "$slug"
}
# データベースと、作った QA（1 件）が探せれば成功
ha_read() {
  [ "$(ha_api GET "/api/databases/$1/search" | ha_json "d['total']")" = 1 ]
}
ha_count() {
  ha_api GET "/api/databases" | ha_json "len([x for x in d if x['slug'].startswith('$PREFIX-') and x['entryCount'] == 1])"
}
ha_check
