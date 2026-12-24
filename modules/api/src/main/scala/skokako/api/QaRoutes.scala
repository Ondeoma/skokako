package skokako.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Host
import org.typelevel.ci.CIString
import skokako.core.*
import skokako.db.*
import skokako.shared.*

import java.util.UUID

/**
 * QA データベース・分類・タグ・QA・検索（取り込みと書き出しは SheetRoutes）.
 * 見るだけの経路（一覧・検索・QA）は、ログインしていない人（ゲスト）にも公開範囲に応じて開く.
 */
final class QaRoutes(svc: QaService,
                     users: UserStore,
                     val sessions: SessionAuth,
                     cfg: ApiConfig,
                     protected val guests: GuestLimit)
  extends GuestRoutes {

  private object DbSeg {
    def unapply(s: String): Option[String] = Some(s.toLowerCase).filter(Slug.valid)
  }

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "site" => getSite(req)
    case req @ GET -> Root / "api" / "groups" => getGroups(req)
    case req @ GET -> Root / "api" / "admin" / "databases" => getAdminDatabases(req)
    case req @ GET -> Root / "api" / "admin" / "databases" / DbSeg(db) / "access" => getAdminAccess(req, db)
    case req @ PUT -> Root / "api" / "admin" / "databases" / DbSeg(db) / "access" => putAdminAccess(req, db)
    case req @ GET -> Root / "api" / "databases" => getDatabases(req)
    case req @ POST -> Root / "api" / "databases" => postDatabase(req)
    case req @ GET -> Root / "api" / "search" => getSearchAll(req)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) => getDatabase(req, db)
    case req @ DELETE -> Root / "api" / "databases" / DbSeg(db) => deleteDatabase(req, db)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "settings" => getSettings(req, db)
    case req @ PATCH -> Root / "api" / "databases" / DbSeg(db) / "settings" => patchSettings(req, db)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "categories" => getCategories(req, db)
    case req @ POST -> Root / "api" / "databases" / DbSeg(db) / "categories" => postCategory(req, db)
    case req @ PUT -> Root / "api" / "databases" / DbSeg(db) / "categories" / UuidVar(id) => putCategory(req, db, id)
    case req @ DELETE -> Root / "api" / "databases" / DbSeg(db) / "categories" / UuidVar(id) =>
      deleteCategory(req, db, id)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "tags" => getTags(req, db)
    case req @ POST -> Root / "api" / "databases" / DbSeg(db) / "tags" => postTag(req, db)
    case req @ PUT -> Root / "api" / "databases" / DbSeg(db) / "tags" / UuidVar(id) => putTag(req, db, id)
    case req @ DELETE -> Root / "api" / "databases" / DbSeg(db) / "tags" / UuidVar(id) => deleteTag(req, db, id)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "search" => getSearch(req, db)
    case req @ POST -> Root / "api" / "databases" / DbSeg(db) / "entries" => postEntry(req, db)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "entries" / UuidVar(id) => getEntry(req, db, id)
    case req @ PUT -> Root / "api" / "databases" / DbSeg(db) / "entries" / UuidVar(id) => putEntry(req, db, id)
    case req @ DELETE -> Root / "api" / "databases" / DbSeg(db) / "entries" / UuidVar(id) => deleteEntry(req, db, id)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "entries" / UuidVar(id) / "revisions" =>
      getRevisions(req, db, id)
  }

  /** 前段のプロキシが付けた X-Forwarded-Host は、信じるプロキシ（TRUSTED_PROXIES）から来たときだけ使う. */
  private def fromTrustedProxy(req: Request[IO]): Boolean =
    req.remote.exists(r => cfg.rateLimit.trustedProxies.exists(_.contains(r.host)))

  private def getSite(req: Request[IO]): IO[Response[IO]] = {
    val forwarded = Option.when(fromTrustedProxy(req))(
      req.headers.get(CIString("X-Forwarded-Host")).map(_.head.value.split(',').head)
    ).flatten
    val host = forwarded.orElse(req.headers.get[Host].map(_.host))
    viewer(req)(who => svc.site(host, who).flatMap(Ok(_)))
  }

  /** 公開範囲の相手を選ぶための候補. 画面から、データベースの管理者（かシステムの管理者）だけ. */
  private def getGroups(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      svc.canPickPrincipals(s).ifM(
        users.groupNames(param(req, "q"), intParam(req, "limit", 50, 200)).flatMap(Ok(_)),
        err(ErrorCode.DatabaseManagerOnly)
      )
    )

  private def getAdminDatabases(req: Request[IO]): IO[Response[IO]] =
    admin(req)(s => svc.adminList(s).flatMap(Ok(_)))

  private def getAdminAccess(req: Request[IO], db: String): IO[Response[IO]] =
    admin(req)(s => okJson(svc.adminAccess(db, s)))

  private def putAdminAccess(req: Request[IO], db: String): IO[Response[IO]] =
    sessionAdmin(req)(s => body[DatabaseAccessReq](req)(r => okJson(svc.adminUpdateAccess(db, r, s))))

  private def getDatabases(req: Request[IO]): IO[Response[IO]] =
    viewer(req)(who => svc.list(who).flatMap(Ok(_)))

  private def postDatabase(req: Request[IO]): IO[Response[IO]] =
    manage(req)(s => body[CreateDatabaseReq](req)(r => respond(svc.create(r, s))(Created(_))))

  private def getDatabase(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req)(who => okJson(svc.database(db, who)))

  private def deleteDatabase(req: Request[IO], db: String): IO[Response[IO]] =
    manage(req)(s => respond(svc.delete(db, s))(_ => NoContent()))

  private def getSettings(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.settings(db, s)))

  private def patchSettings(req: Request[IO], db: String): IO[Response[IO]] =
    manage(req)(s => body[UpdateDatabaseReq](req)(r => okJson(svc.update(db, r, s))))

  private def getCategories(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req)(who => okJson(svc.categories(db, who)))

  private def postCategory(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => body[CategoryReq](req)(r => respond(svc.createCategory(db, r, s))(Created(_))))

  private def putCategory(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => body[CategoryReq](req)(r => respond(svc.updateCategory(db, id, r, s))(_ => NoContent())))

  private def deleteCategory(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.deleteCategory(db, id, s))(_ => NoContent()))

  private def getTags(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req)(who => okJson(svc.tags(db, who)))

  private def postTag(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => body[TagReq](req)(r => respond(svc.createTag(db, r, s))(Created(_))))

  private def putTag(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => body[TagReq](req)(r => respond(svc.updateTag(db, id, r, s))(_ => NoContent())))

  private def deleteTag(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.deleteTag(db, id, s))(_ => NoContent()))

  /** クエリの UUID の並び（category=…&category=… か、カンマ区切り）. */
  private def uuids(req: Request[IO], k: String): List[UUID] =
    req.multiParams.getOrElse(k, Nil).flatMap(_.split(',')).flatMap(Uuids.parse).toList.distinct.take(50)

  private def getSearchAll(req: Request[IO]): IO[Response[IO]] =
    viewer(req, heavy = true)(who =>
      svc.searchAll(who, param(req, "q").getOrElse(""), intParam(req, "limit", 10, 50)).flatMap(Ok(_))
    )

  private def getSearch(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req, heavy = true) { who =>
      val max = if who.isEmpty then svc.GuestMaxLimit else 1000
      okJson(svc.search(
        db,
        who,
        param(req, "q").getOrElse(""),
        uuids(req, "category"),
        uuids(req, "tag"),
        param(req, "status").filter(EntryStatus.all.contains),
        math.min(intParam(req, "limit", 200, 1000), max),
        param(req, "sort").filter(EntrySort.valid).getOrElse(EntrySort.Relevance)
      ))
    }

  private def postEntry(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => body[SaveEntryReq](req)(r => respond(svc.createEntry(db, r, s))(Created(_))))

  private def getEntry(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    viewer(req)(who => okJson(svc.entry(db, id, who)))

  private def putEntry(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => body[SaveEntryReq](req)(r => okJson(svc.updateEntry(db, id, r, s))))

  private def deleteEntry(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.deleteEntry(db, id, s))(_ => NoContent()))

  private def getRevisions(req: Request[IO], db: String, id: UUID): IO[Response[IO]] =
    authed(req)(s => okJson(svc.revisions(db, id, s)))
}
