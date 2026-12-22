package skokako.web

import io.circe.*
import io.circe.syntax.*
import org.scalajs.dom
import skokako.shared.*

import java.util.UUID
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

/** バックエンドの REST API（共通部分は sbirds-lib の ApiBase）. */
object Api extends sbirds.web.ApiBase {

  // 一覧と QA の画面はゲスト（ログインしていない人）にも開くので、401 でもログイン画面へ送らない
  // （ログインが要る画面は、画面の側でログインへ送る）
  override protected def stayOnUnauthorized: Boolean = {
    val p = dom.window.location.pathname
    super.stayOnUnauthorized || p == "/" || p.startsWith("/d/")
  }

  // ---------------------------------------------------------------- 認証・自分

  def clientConfig(): Future[ClientConfigDto] = get[ClientConfigDto]("/api/client-config")
  def me(): Future[MeDto] = get[MeDto]("/api/me")
  def devLogin(name: String, email: String, admin: Boolean, returnTo: String): Future[Json] =
    post[Json](
      "/auth/dev-login",
      Json.obj("name" -> name.asJson, "email" -> email.asJson, "admin" -> admin.asJson, "returnTo" -> returnTo.asJson)
    )

  /** ログアウトして、次に開く URL（IdP のログアウト画面か「/」）を返す. */
  def logout(): Future[String] = post[Json]("/auth/logout").map(_.hcursor.get[String]("redirect").getOrElse("/"))
  def users(q: String, limit: Int = 20): Future[List[UserBrief]] =
    get[List[UserBrief]]("/api/users" + query("q" -> Some(q), "limit" -> Some(limit.toString)))
  def groups(q: String): Future[List[String]] = get[List[String]]("/api/groups" + query("q" -> Some(q)))

  // ---------------------------------------------------------------- データベース

  def site(): Future[SiteDto] = get[SiteDto]("/api/site")
  def databases(): Future[List[DatabaseDto]] = get[List[DatabaseDto]]("/api/databases")
  def database(slug: String): Future[DatabaseDto] = get[DatabaseDto](db(slug))
  def createDatabase(r: CreateDatabaseReq): Future[DatabaseDto] =
    post[DatabaseDto]("/api/databases", r.asJson.dropNullValues)
  def deleteDatabase(slug: String): Future[Unit] = delete(db(slug))
  def settings(slug: String): Future[DatabaseSettingsDto] = get[DatabaseSettingsDto](db(slug) + "/settings")
  def updateSettings(slug: String, r: UpdateDatabaseReq): Future[DatabaseSettingsDto] =
    patch[DatabaseSettingsDto](db(slug) + "/settings", r.asJson.dropNullValues)

  private def db(slug: String): String = "/api/databases/" + seg(slug)

  // ---------------------------------------------------------------- 分類・タグ

  def categories(slug: String): Future[List[CategoryDto]] = get[List[CategoryDto]](db(slug) + "/categories")
  def createCategory(slug: String, r: CategoryReq): Future[CategoryDto] =
    post[CategoryDto](db(slug) + "/categories", r.asJson.dropNullValues)
  def updateCategory(slug: String, id: UUID, r: CategoryReq): Future[Unit] =
    putUnit(db(slug) + s"/categories/$id", r.asJson.dropNullValues)
  def deleteCategory(slug: String, id: UUID): Future[Unit] = delete(db(slug) + s"/categories/$id")

  def tags(slug: String): Future[List[TagDto]] = get[List[TagDto]](db(slug) + "/tags")
  def createTag(slug: String, r: TagReq): Future[TagDto] = post[TagDto](db(slug) + "/tags", r.asJson.dropNullValues)
  def updateTag(slug: String, id: UUID, r: TagReq): Future[Unit] =
    putUnit(db(slug) + s"/tags/$id", r.asJson.dropNullValues)
  def deleteTag(slug: String, id: UUID): Future[Unit] = delete(db(slug) + s"/tags/$id")

  // ---------------------------------------------------------------- QA

  def search(slug: String,
             q: String,
             categories: List[UUID],
             tags: List[UUID],
             status: Option[String],
             limit: Int,
             sort: String = EntrySort.Relevance): Future[SearchResultDto] =
    get[SearchResultDto](db(slug) + "/search" +
      query(
        (List(
          "q" -> Some(q),
          "status" -> status,
          "limit" -> Some(limit.toString),
          "sort" -> Some(sort).filter(_.nonEmpty)
        ) ++
          categories.map(c => "category" -> Some(c.toString)) ++ tags.map(t => "tag" -> Some(t.toString)))*
      ))
  def entry(slug: String, id: UUID): Future[EntryDto] = get[EntryDto](db(slug) + s"/entries/$id")
  def createEntry(slug: String, r: SaveEntryReq): Future[EntryDto] =
    post[EntryDto](db(slug) + "/entries", r.asJson.dropNullValues)
  def updateEntry(slug: String, id: UUID, r: SaveEntryReq): Future[EntryDto] =
    put[EntryDto](db(slug) + s"/entries/$id", r.asJson.dropNullValues)
  def deleteEntry(slug: String, id: UUID): Future[Unit] = delete(db(slug) + s"/entries/$id")
  def revisions(slug: String, id: UUID): Future[List[RevisionDto]] =
    get[List[RevisionDto]](db(slug) + s"/entries/$id/revisions")

  // ---------------------------------------------------------------- 取り込み・書き出し

  def exportUrl(slug: String, csv: Boolean): String = db(slug) + (if (csv) "/export.csv" else "/export.xlsx")
  def importFile(slug: String, file: dom.Blob, dryRun: Boolean): Future[ImportResultDto] =
    postRaw[ImportResultDto](db(slug) + "/import" + query("dryRun" -> Option.when(dryRun)("true")), file)
}
