# 兄弟のサービスとの連携

skokako が兄弟のサービスとやり取りする向きと、それぞれの設定をまとめます。

| 相手 | 向き | 何をするか | 設定 |
|---|---|---|---|
| sruru（IdP） | skokako → sruru | OIDC ログイン。名前・メール・グループ・アイコン（`picture`）を受け取る。公開範囲の相手の候補に、sruru の利用者を出す | `OIDC_*`・`ADMIN_GROUPS` |
| skorimako | skokako → skorimako | ログ・トレース・メトリクス（OTLP）、ブラウザの観測（RUM） | `OTEL_EXPORTER_OTLP_*`・`SKORIMAKO_RUM_*` |
| skiwi など | 相手 → skokako | 見ている本人の権限で QA を探して読む（OAuth + 読み取りの API） | `OAUTH_CLIENTS` |

## 1. sruru（OIDC・アイコン・グループ）

- 認可コード + PKCE。state・nonce・code_verifier は DB（`login_state`）に置き、state はブラウザの Cookie とも照合する。
- ID トークンの `sub`・`name`・`email`・`groups`・`picture` を使う。ログインのたびに `app_user` を更新し、所属するグループ（`groups`。名前は `OIDC_GROUPS_CLAIM`）を
  `user_group`・`group_member` に写す。
- **公開範囲のグループ**: データベースの「許した人・グループ」には、IdP のグループの名前で相手を足せる。だれがそのグループかは、ログインしたときの `groups` で決まる
  （sruru でグループを変えたら、その人が次にログインしたときに反映される）。候補に出るグループは、だれかがログインしたときに知ったものだけ（名前を直接入れてもよい）。
- **ユーザーの候補**: 公開範囲の相手を探すとき、sruru の利用者のディレクトリ（`GET /api/directory/users`）も探し、まだ skokako にログインしたことのない人も先に登録して候補に出す
  （`sbirds.auth.IdpDirectory`）。
- **アイコン**: `picture` を `avatar_url` にそのまま写す（sruru でアイコンを外すと、次のログインで skokako でも外れる）。
- `ADMIN_GROUPS` のグループに入っている人は管理者（データベースを作れ、すべてのデータベースの管理者になる）。

## 2. skorimako（観測）

`OTEL_EXPORTER_OTLP_ENDPOINT` がなければ何も送らない（`sbirds.observe`）。

- **ログ**: logback から OTLP へ。トレースの ID と操作したユーザーが付く。標準出力は `LOG_FORMAT=text|json`。エラーはコード（`SKOKAKO-xxxx`）付き。
- **トレース**: HTTP の要求（`/api`・`/auth`・`/mcp`・`/oauth`）、SQL、外への呼び出し（`traceparent` を付ける）。
- **メトリクス**: JVM・HTTP・SQL に加えて、
  - カウンター: `skokako.logins{via}`
  - DB から読むゲージ: `skokako.users.total`・`skokako.users.active_24h`・`skokako.sessions.active`・`skokako.databases.total`・`skokako.entries.total`・
    `skokako.entries.updated_24h`
- **ブラウザ（RUM）**: `SKORIMAKO_RUM_URL`・`SKORIMAKO_RUM_TOKEN` があれば、画面が `{URL}/rum.js` を読み込む。

## 3. skiwi など（OAuth で QA を読む）

skokako が OAuth 2.0 の認可サーバー、相手のサービスがクライアントになる（`sbirds.oauth.OAuthProvider`）。

- `OAUTH_CLIENTS` に相手を登録する。
  ```json
  [{"id":"skiwi","secret":"(16文字以上のランダムな値)","redirectUri":"https://skiwi.example.com/api/integrations/skokako/callback","name":"skiwi","scopes":["read"]}]
  ```
- `GET /oauth/authorize`（許可画面。CSRF 対策つき）・`POST /oauth/token`（Basic 認証。PKCE S256）・`POST /oauth/revoke`。
  発行するトークンは、そのユーザーの API キー（「<相手の名前> 連携」。個人設定の API キーの一覧から失効できる）。
- 相手が呼ぶ API（本人の権限。見られないデータベースは 404）:
  - `GET /api/databases` → 見られるデータベースの一覧
  - `GET /api/databases/{slug}/search?q=…&limit=…` → `{"exact": [...], "fuzzy": [...], "loose": [...], "total"}`（QA は `questions`・`answer`・`note`・`category`・`tags`・`no`）
  - `GET /api/databases/{slug}/entries/{ID}` → QA を 1 件

## 4. qa-manager からの移行

qa-manager の「エクスポート」で書き出した Excel（列: 内部ID・システム・質問1〜5・回答・備考・タグ1〜5）を、データベースの「設定」→「取り込み・書き出し」で取り込む。

- 内部ID は QA の番号（No.）、システムは分類、備考は補足になる。分類とタグは、名前が同じものがなければ作る。
- 同じファイルをもう一度取り込むと、番号が同じ QA を書き換える（重ならない）。
- 対象システム（qa-manager の target）ごとにデータベースを分けたいときは、Excel をシステムで絞ってから、それぞれのデータベースに取り込む。
