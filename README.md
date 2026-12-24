# skokako

<p align="center"><img src="frontend/public/logo.svg" width="128" height="128" alt="skokako のロゴ"></p>

skokako（コーカコー）は、質問と回答をまとめて、すぐ探せるようにする QA データベースです（社内のヘルプデスク・製品の FAQ・セキュリティのチェックシートへの回答集など）。
ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **QA データベース**: QA をまとめる単位。データベースごとに、名前・URL（`/d/{URL の名前}`）・説明・公開範囲・分類・タグを持つ
- **QA**: 1つの回答に、同じ答えになる質問の言い回しをいくつでも付けられる（探す人の聞き方の違いを吸収する）。
  見る人にも出す「補足」と、編集者だけが見られる「メモ」（根拠・担当など）。公開と下書き。通し番号（No.）。変更の履歴（だれがいつ変えたか。前の版を入れ直せる）
- **探す**: 語を空白で区切ると、すべて含むものを探す。全角・半角、カタカナ・ひらがな、英字の大小、改行はそろえて比べる。
  一致の強い順に「そのまま含む」→「文字が順に出てくる（間に別の文字があってもよい）」→「2文字ずつのどれかが順に出てくる」の3段に分けて出す。
  分類とタグで絞れる。条件は URL に残るので、そのまま共有できる
- **公開範囲**: データベースごとに「公開（ゲスト〈ログインしていない人〉も見られる）」「ログインした人全員」「許した人・グループだけ」。
  ユーザーと IdP（sruru）のグループに、役割（閲覧・編集・管理）を付けられる。見られないデータベースは、あることも見せない
- **独自のドメイン**: データベースにドメインを結び付けると、そのドメインで開いたとき最初にそのデータベースを出す（ヘッダーの名前もそのデータベースになる）。
  ログインは本来の URL で行う
- **取り込み・書き出し**: Excel（.xlsx）と CSV。番号が同じ QA は書き換え、番号のない行は新しく作る。まず確かめるだけ（誤りは行番号つき）にしてから取り込む。
  表に無い列（メモ・状態など）は今の値を残し、中身が変わらない行は書き換えない。見出しの別名（内部ID → 番号、システム → 分類、備考 → 補足）でも読める
- **埋め込み**: 検索の画面を iframe で社内のポータルなどに埋め込める（`/d/{URL の名前}?embed=1`）
- **API・AI**: ユーザーごとのスコープ付き API キー、REST API、MCP（AI から QA を探す・読む・書く）
- **兄弟のサービスとの連携**: ログイン・アイコン・グループは **sruru**（IdP）、観測は **skorimako**。**skakapo**（AI エージェント）は OAuth と MCP で、
  利用者の権限で見られるデータベースをまとめて探し、QA を読み書きできる。**skiwi** なども OAuth で QA を読める（[docs/integrations.md](docs/integrations.md)）
- **PWA**: ホーム画面に追加できる
- **冗長化**: アプリはステートレスで、複数ノードで動く（下の「冗長構成」）
- レスポンシブ対応、ダークモード

兄弟のシステム: [skea](https://github.com/Ondeoma/skea)（タスク管理）、[skiwi](https://github.com/Ondeoma/skiwi)（Wiki）、
[skawau](https://github.com/Ondeoma/skawau)（ファイル共有）、[skuaka](https://github.com/Ondeoma/skuaka)（カレンダー）、[skaka](https://github.com/Ondeoma/skaka)（Web 会議）、
[stui](https://github.com/Ondeoma/stui)（チャット）、[skereru](https://github.com/Ondeoma/skereru)（メール）、[smohua](https://github.com/Ondeoma/smohua)（フォーム）、
[skorimako](https://github.com/Ondeoma/skorimako)（オブザーバビリティ）、[sruru](https://github.com/Ondeoma/sruru)（IdP）。

## 構成

| モジュール | 内容 |
|---|---|
| `modules/shared` | バックエンドと画面（Scala.js）で共有する API の型（circe） |
| `modules/core` | ドメインの純粋なロジック（検索・公開範囲の判定・取り込みと書き出しの表・CSV） |
| `modules/db` | doobie のストア、Flyway のマイグレーション、ジョブのリース |
| `modules/auth` | APIキー |
| `modules/api` | http4s のルート（REST・MCP・OAuth）と、QA データベースのサービス・Excel の読み書き（Apache POI） |
| `modules/app` | 起動・設定（環境変数）・画面の配信 |
| `modules/web` | 画面（[Scalactive](https://github.com/Ondeoma/scalactive) の `.st` 単一ファイルコンポーネント） |
| `frontend/` | Vite。Scala.js の出力をビルドする。Service Worker（`public/sw.js`）と PWA の manifest・アイコン |

共通の部品（OIDC のログイン・CSRF・回数の制限・MCP の枠・OAuth の提供側・観測）は [sbirds-lib](https://github.com/Ondeoma/sbirds-lib) にあります。

技術: Scala 3.9 LTS、Cats Effect 3、http4s 1.0（マイルストーン版）、doobie、Flyway、PostgreSQL 17、Scala.js + Scalactive。

## 開発

必要なもの: JDK 25、sbt、Node.js、Docker。

```bash
docker compose -f docker-compose.dev.yml up -d --wait   # PostgreSQL (:54475。テスト用の skokako_test も作る)
scripts/dev-restart.sh                                   # バックエンドを :8136 で起動（scripts/dev-env.sh の設定。DEV_LOGIN=true）
cd frontend && npm install && npm run dev                # 画面を :5211 で起動（/api などは :8136 へ中継）
```

http://localhost:5211 を開き、名前を入れてログインします（開発用のログイン。本番は OIDC）。データベースを作れるのは管理者です（開発用のログインで「管理者」に印を付ける）。

```bash
. scripts/dev-env.sh && sbt test          # テスト。TEST_DATABASE_URL がなければ DB を使うテストは飛ばす
sbt web/fastLinkJS                         # 画面（Scala.js）だけをコンパイル
(cd frontend && npm run build)             # 画面をビルド（frontend/dist）
scripts/smoke.sh                           # 起動したバックエンドで、データベースの作成 → QA → 公開 → 検索 → 取り込み → MCP を一通り呼ぶ
```

テストは `modules/core`（検索・公開範囲・表と CSV）、`modules/db`（ストア。公開範囲・ドメイン・通し番号・履歴・取り込み）、
`modules/api`（REST・MCP をルートを通して。守り・回数の制限）にあります。

ほかの兄弟と同時に動かせるよう、ポートは :5211（画面）・:8136（API）・:54475（DB）にしています。

## 配布・起動

```bash
scripts/dist.sh                                     # dist/lib/*.jar と dist/static（画面）を作る
STATIC_DIR=dist/static java -cp 'dist/lib/*' skokako.app.Main
```

### 環境変数

| 変数 | 内容 |
|---|---|
| `DATABASE_URL`・`DATABASE_USER`・`DATABASE_PASSWORD` | PostgreSQL（必須）。Patroni なら `jdbc:postgresql://db1,db2,db3/skokako?targetServerType=primary`。`DATABASE_POOL_SIZE`（既定 10） |
| `PUBLIC_URL` | 利用者から見た本来の URL（必須。例: `https://skokako.example.com`）。独自のドメインで開いたときも、ログインはここで行う |
| `HTTP_PORT` | 待ち受けるポート（既定 8080） |
| `BIND_HOST` | 待ち受けるアドレス（既定 `0.0.0.0`。`DEV_LOGIN` のときは既定 `127.0.0.1`） |
| `STATIC_DIR` | ビルドした画面（`dist/static`）。指定すると画面も配信する |
| `OIDC_ISSUER`・`OIDC_CLIENT_ID`・`OIDC_CLIENT_SECRET` | OIDC の IdP（sruru）。リダイレクト URI は `${PUBLIC_URL}/auth/callback`。`OIDC_GROUPS_CLAIM`（既定 `groups`。公開範囲のグループに使う）。sruru のアプリの設定で `user_update_uri` に `${PUBLIC_URL}/auth/user-events` を登録すると、sruru で使えなくなった人（無効化・グループから外れた・同意の取り消し・削除）を自動で止め、戻したら戻す（1 日 1 回の照らし合わせもある。APIキー・連携のトークンは消さずに断る） |
| `ADMIN_GROUPS` | 管理者にする IdP のグループ（カンマ区切り）。管理者はデータベースを作れ、管理画面ですべてのデータベースの公開範囲を変えられる（見られるのは、公開範囲で許されたものだけ） |
| `TIMEZONE` | 新しいユーザーの既定のタイムゾーン（既定 `Asia/Tokyo`） |
| `OAUTH_CLIENTS` | skokako を使う兄弟のサービス（skakapo・skiwi など）。JSON の配列 `[{"id":"skakapo","secret":"…(16文字以上)","redirectUri":"https://…/api/connections/callback","name":"skakapo","scopes":["read","write"]}]`（`scopes` を省くと read だけ） |
| `OTEL_EXPORTER_OTLP_ENDPOINT`・`OTEL_EXPORTER_OTLP_HEADERS` | skorimako へログ・トレース・メトリクスを送る |
| `SKORIMAKO_RUM_URL`・`SKORIMAKO_RUM_TOKEN` | ブラウザの観測（表示の速さ・JavaScript のエラー） |
| `RATE_LIMIT_AUTH`・`RATE_LIMIT_PUBLIC`・`RATE_LIMIT_SEARCH` | IP ごとの1分あたりの回数の上限（ログインと OAuth の認可の画面 20・OAuth のトークンとゲストの一覧・QA・分類・タグ 120・**ゲストの検索と書き出し 60**。0 なら制限しない。ノードごとに数える。ゲストは「認証できなかった要求」で、でたらめな Cookie・API キーを付けても数える） |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。ここから来た要求だけ `X-Forwarded-For`・`X-Forwarded-Host` を信じる |
| `LOG_FORMAT`（`text`・`json`）・`LOG_LEVEL` | 標準出力のログ |
| `NODE_ID` | ノードの名前（ログとリースに出る。省略するとホスト名から作る） |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ。OIDC と同時には指定できない）。`PUBLIC_URL` が手元か、sweka のプレビューのときだけ使える |

## 独自のドメイン（マルチドメイン）

1. データベースの「設定」→「独自のドメイン」に、ホスト名（例: `faq.example.com`）を入れて保存する（1つのドメインは1つのデータベースにだけ結び付く）。
2. DNS とリバースプロキシで、そのドメインをこのサーバーに向ける（`Host` をそのまま渡すか、`X-Forwarded-Host` を付ける。`X-Forwarded-Host` は `TRUSTED_PROXIES` から来たときだけ使う）。
   本来の URL（`PUBLIC_URL`）のホストと `localhost` は結び付けられない。見られないデータベースのドメインで開いた人には、そのデータベースのことを何も返さない。
3. そのドメインで開くと、最初の画面がそのデータベースになる。公開範囲は同じように効く（ゲストに見せるなら「公開」にする）。

ログインの Cookie は本来の URL（`PUBLIC_URL`）のものです。独自のドメインで「ログイン」を押すと本来の URL へ移り、ログインの後は本来の URL の同じ画面に戻ります。

## 冗長構成

アプリはステートレスで、同じ設定の複数ノードをロードバランサーの後ろに並べられます。状態はすべて PostgreSQL に置きます（検索のために各ノードが覚える QA は、データベースの更新日時で読み直すので、ほかのノードの変更もすぐに効きます）。

| もの | やり方 |
|---|---|
| セッション・OIDC のログイン途中の state・OAuth の認可コード | DB（どのノードに戻ってきてもよい） |
| QA の通し番号 | データベースの行の更新（`next_no`）で振る。同時に作っても重ならない |
| 取り込み | 1 つのトランザクションで行う（途中で失敗したら何も変わらない） |
| 掃除（期限切れのセッション・古い監査ログ・QA ごとに 100 件を超えた古い変更の履歴） | `job_lock` のリースを取れた1ノードだけが動かす |
| マイグレーション | 起動時に Flyway（同時に起動しても、Flyway のロックで1回だけ適用される） |

- ヘルスチェックは `GET /healthz`（DB のプライマリに書けなければ 503）。
- 試験用の3ノード構成は `scripts/ha-up.sh`（起動）・`scripts/ha-test.sh`（ノードを止めながら作成・検索）。

## API・MCP

- **API キー**: 個人設定で発行する（`skokako_…`。スコープは read・write・admin。DB にはハッシュだけを保存）。`Authorization: Bearer <キー>` で送る。
- **REST API**: 一覧は `GET /api/endpoints`。おもなもの:

| API | 内容 |
|---|---|
| `GET /api/databases`・`POST /api/databases` | 見られるデータベースの一覧・作成（管理者。画面か admin スコープのキー） |
| `GET /api/search?q=&limit=` | 見られるデータベースをまとめて探す（公開した QA だけ） |
| `GET /api/admin/databases`・`GET`・`PUT /api/admin/databases/{slug}/access` | すべてのデータベースの名前と公開範囲（管理者。自分に見えないものも。QA は返さない。変更は画面からだけ） |
| `GET`・`PATCH /api/databases/{slug}/settings` | 設定（公開範囲・相手・ドメイン。データベースの管理者。変更とデータベースの削除は画面か admin スコープのキー） |
| `GET /api/databases/{slug}/search?q=&category=&tag=` | QA を探す（ゲストも、公開範囲に応じて） |
| `POST /api/databases/{slug}/entries`・`GET`・`PUT`・`DELETE …/entries/{ID}` | QA の作成・読み出し・変更・削除 |
| `GET …/categories`・`…/tags` | 分類・タグ |
| `GET …/export.xlsx`・`…/export.csv`・`POST …/import?dryRun=true` | 書き出し・取り込み |

- **MCP**: `POST /mcp`（Streamable HTTP。認証は API キー）。ツールは `list_databases`・`search_qa`（`database` を省くとまとめて探す）・`get_qa`・`list_categories`・`create_qa`・`update_qa`・`get_me`・
  `list_api_endpoints`・`call_api`。各ツールは REST API をそのキーで内部から呼ぶので、権限・スコープ・監査は REST API と同じです。

```bash
claude mcp add --transport http skokako https://skokako.example.com/mcp --header "Authorization: Bearer <APIキー>"
```

## 安全のための決まり

- 見られないデータベースは、あることも見せません（404）。下書きとメモは、編集者にしか返しません（検索・書き出し・MCP も同じ）。
- 状態を変える要求は、別のサイト（Origin が違う）からなら断ります。本文は 2MB まで（取り込みのファイルは 20MB まで、5000 行・200 列まで）。
- 取り込みは、編集者であることを確かめてからファイルを読みます。Excel は流しながら読み、展開した部品の大きさと圧縮の比率に上限を置きます。取り込み・書き出しは同時に動く数を絞ります。
- データベースの作成・削除と、公開範囲などの設定の変更は、画面（Cookie のセッション）か admin スコープの API キーだけでできます（`write` のキー・OAuth の連携先・AI エージェントからは変えられない）。管理者でも、admin スコープの無いキーでは、ふつうの利用者と同じ役割で動きます。
- 公開範囲の相手の候補（ユーザー・グループの一覧）は、画面から、データベースの管理者だけが見られます。
- ゲスト・閲覧者への応答には、メモと、最後に変えた人（社員の名前・アイコン）を入れません。下書きにだけ使う分類・タグも出しません。
- CSV の書き出しは、表計算ソフトで式として動く値（`=`・`+`・`@`・タブ・CR で始まるもの、`-` のあとに空白が続かないもの）の前に `'` を付けます。
- 画面には CSP を付けます。ほかのサイトへの埋め込み（`frame-ancestors`）を許すのは、QA を探す画面の埋め込み（`/d/{URL の名前}?embed=1`）だけです。埋め込みの中では、編集・設定のボタンを出しません。
- ゲスト（認証できなかった要求）には、IP ごとの回数の制限があります（公開した QA の吸い出しを抑える。検索で一度に受け取れるのは 100 件まで。複数ノードでは前段でも流量を制限してください）。
- 変更（データベース・QA・取り込み）は監査ログに残し、QA の変更は版として残します（QA を消しても履歴は残る。QA ごとに新しい 100 件まで）。
