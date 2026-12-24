package skokako.api

/** REST API の一覧（MCP の list_api_endpoints と GET /api/endpoints）。 */
object ApiCatalog {
  final case class Endpoint(method: String, path: String, description: String)
  private val Db = "/api/databases/{slug}"
  val all: List[Endpoint] = List(
    Endpoint("GET", "/api/me", "自分の情報"),
    Endpoint("GET", "/api/users?q=", "ユーザーを探す（公開範囲の相手の候補. 画面から、データベースの管理者だけ）"),
    Endpoint("GET", "/api/groups?q=", "IdP のグループを探す（公開範囲の相手の候補. 画面から、データベースの管理者だけ）"),
    Endpoint("GET", "/api/site", "開いているドメインに結び付いたデータベース"),
    Endpoint("GET", "/api/databases", "見られる QA データベースの一覧（role は自分の役割）"),
    Endpoint(
      "POST",
      "/api/databases",
      "データベースを作る {name, slug, description?, visibility?: public|login|restricted}（管理者. 画面か admin スコープのキー）"
    ),
    Endpoint("GET", Db, "データベースの概要"),
    Endpoint("DELETE", Db, "データベースを QA ごと削除する（データベースの管理者. 画面か admin スコープのキー）"),
    Endpoint("GET", s"$Db/settings", "設定（公開範囲の相手・ドメイン. データベースの管理者）"),
    Endpoint(
      "PATCH",
      s"$Db/settings",
      "設定を変える {name?, slug?, description?, visibility?, access?: [{kind: user|group, principal: ユーザーの ID かグループの名前, role: viewer|editor|manager}]（全体を置き換え）, domains?: [ホスト名]}（データベースの管理者. 画面か admin スコープのキー）"
    ),
    Endpoint(
      "GET",
      "/api/search?q=&limit=",
      "見られるデータベースをまとめて QA を探す（公開した QA だけ. データベースごとに limit 件まで. 見つかったデータベースだけを返す）"
    ),
    Endpoint("GET", s"$Db/categories", "分類の一覧（count は見られる QA の数）"),
    Endpoint("POST", s"$Db/categories", "分類を作る {name, sort?}（編集者）"),
    Endpoint("PUT", s"$Db/categories/{id}", "分類を変える {name, sort?}"),
    Endpoint("DELETE", s"$Db/categories/{id}", "分類を削除する（QA は分類なしになる）"),
    Endpoint("GET", s"$Db/tags", "タグの一覧"),
    Endpoint("POST", s"$Db/tags", "タグを作る {name, color?: #rrggbb}（編集者）"),
    Endpoint("PUT", s"$Db/tags/{id}", "タグを変える {name, color?}"),
    Endpoint("DELETE", s"$Db/tags/{id}", "タグを削除する"),
    Endpoint(
      "GET",
      s"$Db/search?q=&category=&tag=&status=&limit=",
      "QA を探す（語はすべて含むもの. exact・fuzzy・loose の順に一致が弱くなる. category・tag は ID でくり返し指定できる）"
    ),
    Endpoint(
      "POST",
      s"$Db/entries",
      "QA を作る {questions: [文字列], answer, note?, internalNote?, categoryId?, tagIds?, status?: published|draft}（編集者）"
    ),
    Endpoint("GET", s"$Db/entries/{id}", "QA を読む"),
    Endpoint("PUT", s"$Db/entries/{id}", "QA を変える（作るときと同じ形で全体を置き換える）"),
    Endpoint("DELETE", s"$Db/entries/{id}", "QA を削除する"),
    Endpoint("GET", s"$Db/entries/{id}/revisions", "QA の変更の履歴（編集者）"),
    Endpoint("GET", s"$Db/export.xlsx", "QA を Excel で書き出す（export.csv なら CSV）"),
    Endpoint("POST", s"$Db/import?dryRun=true", "Excel・CSV を取り込む（本文はファイルそのもの. 番号が同じ QA は書き換える. 表に無い列の項目は今の値を残す. 編集者）"),
    Endpoint("GET", "/api/admin/users", "ユーザーの一覧（管理者）"),
    Endpoint("GET", "/api/admin/databases", "すべてのデータベースの名前と公開範囲（管理者。自分に見えないものも。中身は返さない）"),
    Endpoint("GET", "/api/admin/databases/{slug}/access", "公開範囲と相手（管理者。自分に見えないものも）"),
    Endpoint(
      "PUT",
      "/api/admin/databases/{slug}/access",
      "公開範囲と相手を変える {visibility, access: [{kind, principal, role}]}（管理者の画面からだけ。API キー・トークンでは使えない）"
    ),
    Endpoint("PATCH", "/api/admin/users/{userId}", "ユーザーを変える {isAdmin?, disabled?}（管理者）"),
    Endpoint("GET", "/api/admin/audit", "監査ログ（管理者）")
  )
}
