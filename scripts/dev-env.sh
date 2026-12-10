# 開発用の環境変数（source scripts/dev-env.sh）。docker-compose.dev.yml の DB を使う
export DATABASE_URL=jdbc:postgresql://localhost:54475/skokako DATABASE_USER=skokako DATABASE_PASSWORD=skokako
export PUBLIC_URL=${PUBLIC_URL:-http://localhost:5211} HTTP_PORT=8136
export DEV_LOGIN=true
# 回数の制限（IP ごとの1分あたり）。Vite の開発サーバー経由ではすべての要求が 127.0.0.1 から来るので、開発中は緩める
export RATE_LIMIT_AUTH=${RATE_LIMIT_AUTH:-300} RATE_LIMIT_PUBLIC=${RATE_LIMIT_PUBLIC:-1000} RATE_LIMIT_SEARCH=${RATE_LIMIT_SEARCH:-1000}
# テスト（sbt test）で DB を使うもの
export TEST_DATABASE_URL=jdbc:postgresql://localhost:54475/skokako_test
# skokako を使う兄弟のサービス（skiwi のページに QA を出す・skakapo〈エージェント〉が利用者の権限で QA を探して読み書きする。
# 開発用の値。本番では secret をランダムな値にする）
export OAUTH_CLIENTS='[{"id":"skiwi","secret":"skiwi-dev-secret-0123456789","redirectUri":"http://localhost:5173/api/integrations/skokako/callback","name":"skiwi","scopes":["read"]},{"id":"skakapo","secret":"skakapo-dev-secret-0123456789","redirectUri":"http://localhost:5199/api/connections/callback","name":"skakapo","scopes":["read","write"]}]'
