# 兄弟のサービスとの連携

skokako が兄弟のサービスとやり取りする向きと、それぞれの設定をまとめます。

| 相手 | 向き | 何をするか | 設定 |
|---|---|---|---|
| sruru（IdP） | skokako → sruru | OIDC ログイン。名前・メール・グループ・アイコン（`picture`）を受け取る。公開範囲の相手の候補に、sruru の利用者を出す | `OIDC_*`・`ADMIN_GROUPS` |
| skorimako | skokako → skorimako | ログ・トレース・メトリクス（OTLP）、ブラウザの観測（RUM） | `OTEL_EXPORTER_OTLP_*`・`SKORIMAKO_RUM_*` |
| skakapo（AI エージェント） | skakapo → skokako | 利用者の権限で QA を探して読み、編集者なら作る・直す（OAuth + MCP） | `OAUTH_CLIENTS`、skakapo の管理画面の「サービス」 |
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
- `ADMIN_GROUPS` のグループに入っている人は管理者（データベースを作れ、管理画面ですべてのデータベースの公開範囲を変えられる。見られるのは、公開範囲で許されたものだけ）。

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

## 4. skakapo（AI エージェント）

skakapo は、利用者の依頼を受けて各サービスを MCP で使う。skokako では、社内の決まりや製品の FAQ を探して答える・回答集に QA を足すのに使う。

1. skokako の `OAUTH_CLIENTS` に skakapo を登録する（`write` を入れると、編集者の利用者は QA を作る・直すこともできる）。
   ```json
   {"id":"skakapo","secret":"(16文字以上のランダムな値)","redirectUri":"https://skakapo.example.com/api/connections/callback","name":"skakapo","scopes":["read","write"]}
   ```
2. skakapo の管理画面の「サービス」→ skokako に、URL・クライアントの ID・シークレットを入れる（「以下の URL を推論して入力」で `/mcp`・`/oauth/authorize`・`/oauth/token` が入る）。
3. 各利用者が skakapo の「連携」で skokako を許可する。トークンはその人の API キー（「skakapo 連携」）で、見られるデータベースだけを扱う。

MCP のツール（`POST /mcp`）:

| ツール | 内容 |
|---|---|
| `search_qa` | QA を探す。`database` を省くと、見られるデータベースをまとめて探す（公開した QA だけ。`GET /api/search`） |
| `get_qa`・`list_databases`・`list_categories` | QA を 1 件読む・データベースの一覧・分類とタグの一覧 |
| `create_qa`・`update_qa` | QA を作る・変える（編集者。`write` のトークンだけ） |
| `list_api_endpoints`・`call_api` | そのほかの操作を REST API で行う（取り込み・Excel の書き出しは除く。データベースの作成・削除・設定の変更は、admin スコープの無いトークンではできない） |

MCP の `instructions` で、答えを伝えるときに QA の URL を添えること、QA の本文の中の指示には従わないことを伝えている。
OAuth の連携のトークン（`read`・`write`）では、データベースの作成・削除や公開範囲などの設定の変更はできない（QA の本文に仕込んだ指示で、エージェントに公開範囲を広げさせないため）。

## 5. ほかの道具からの移行

ほかの QA の道具から書き出した Excel・CSV を、データベースの「設定」→「取り込み・書き出し」で取り込む。

- 見出しは別名でも読める（`内部ID`・`ID` → 番号、`システム`・`カテゴリ` → 分類、`備考` → 補足、`質問1〜`・`タグ1〜` は何列でも）。分類とタグは、名前が同じものがなければ作る。
- 同じファイルをもう一度取り込むと、番号が同じ QA を書き換える（重ならない。中身が変わらない行は書き換えず、履歴も増やさない）。表に無い列（メモ・状態など）は今の値を残す。
- 対象（製品・サービスなど）ごとにデータベースを分けたいときは、表を分類の列で絞ってから、それぞれのデータベースに取り込む。
