package skokako.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.{`Content-Disposition`, `Content-Type`, Host}
import org.typelevel.ci.CIString
import skokako.core.*
import skokako.db.*
import skokako.shared.*

import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * QA データベース・分類・タグ・QA・検索・取り込みと書き出し.
 * 見るだけの経路（一覧・検索・QA・書き出し）は、ログインしていない人（ゲスト）にも公開範囲に応じて開く.
 */
final class QaRoutes(svc: QaService, users: UserStore, val sessions: SessionAuth) extends RouteSupport {

  private object DbSeg {
    def unapply(s: String): Option[String] = Some(s.toLowerCase).filter(Slug.valid)
  }

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "site" => getSite(req)
    case req @ GET -> Root / "api" / "groups" => getGroups(req)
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
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "export.xlsx" => getExport(req, db, csv = false)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "export.csv" => getExport(req, db, csv = true)
    case req @ POST -> Root / "api" / "databases" / DbSeg(db) / "import" => postImport(req, db)
  }

  /** ログインしていてもいなくてもよい経路. */
  private def viewer(req: Request[IO])(f: Option[AuthSession] => IO[Response[IO]]): IO[Response[IO]] =
    sessions.fromRequest(req).flatMap(f)

  private def getSite(req: Request[IO]): IO[Response[IO]] = {
    // 前段のプロキシが付けた X-Forwarded-Host を優先する
    val host = req.headers.get(CIString("X-Forwarded-Host")).map(_.head.value.split(',').head)
      .orElse(req.headers.get[Host].map(_.host))
    viewer(req)(who => svc.site(host, who).flatMap(Ok(_)))
  }

  private def getGroups(req: Request[IO]): IO[Response[IO]] =
    authed(req)(_ => users.groupNames(param(req, "q"), intParam(req, "limit", 50, 200)).flatMap(Ok(_)))

  private def getDatabases(req: Request[IO]): IO[Response[IO]] =
    viewer(req)(who => svc.list(who).flatMap(Ok(_)))

  private def postDatabase(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => body[CreateDatabaseReq](req)(r => respond(svc.create(r, s))(Created(_))))

  private def getDatabase(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req)(who =>
      okJson(svc.list(who).map(_.find(_.slug == db).toRight(sbirds.shared.AppError(ErrorCode.DatabaseNotFound, None))))
    )

  private def deleteDatabase(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => respond(svc.delete(db, s))(_ => NoContent()))

  private def getSettings(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.settings(db, s)))

  private def patchSettings(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s => body[UpdateDatabaseReq](req)(r => okJson(svc.update(db, r, s))))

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
    req.multiParams.getOrElse(k, Nil).flatMap(_.split(',')).flatMap(s =>
      scala.util.Try(UUID.fromString(s.trim)).toOption
    )
      .toList.distinct.take(50)

  private def getSearchAll(req: Request[IO]): IO[Response[IO]] =
    viewer(req)(who => svc.searchAll(who, param(req, "q").getOrElse(""), intParam(req, "limit", 10, 50)).flatMap(Ok(_)))

  private def getSearch(req: Request[IO], db: String): IO[Response[IO]] =
    viewer(req)(who =>
      okJson(svc.search(
        db,
        who,
        param(req, "q").getOrElse(""),
        uuids(req, "category"),
        uuids(req, "tag"),
        param(req, "status").filter(EntryStatus.all.contains),
        intParam(req, "limit", 200, 1000)
      ))
    )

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

  private def getExport(req: Request[IO], db: String, csv: Boolean): IO[Response[IO]] =
    viewer(req)(who =>
      respond(svc.exportRows(db, who)) { case (o, rows) =>
        val date = java.time.LocalDate.now().toString
        val name = s"${o.db.slug}-$date.${if csv then "csv" else "xlsx"}"
        val (bytes, ct) =
          if csv then
            (Csv.render(rows).getBytes(StandardCharsets.UTF_8), `Content-Type`(MediaType.text.csv, Charset.`UTF-8`))
          else
            (
              Xlsx.write(o.db.name.take(31).replaceAll("[\\\\/*?:\\[\\]]", "_"), rows),
              `Content-Type`(MediaType.unsafeParse("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            )
        // 本文はバイト列のまま（JSON の符号化を通さない）
        IO.pure(Response[IO](Status.Ok).withBodyStream(fs2.Stream.emits(bytes)).putHeaders(
          ct,
          `Content-Disposition`("attachment", Map(CIString("filename") -> name))
        ))
      }
    )

  /** 本文はファイルそのもの（Excel か CSV. 中身で見分ける）. dryRun=true なら確かめるだけ. */
  private def postImport(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s =>
      req.body.compile.to(Array).flatMap { bytes =>
        val rows =
          if Xlsx.looksLike(bytes) then Xlsx.read(bytes, Sheet.MaxRows).toEither
          else
            scala.util.Try(new String(bytes, StandardCharsets.UTF_8)).toEither.flatMap(t =>
              if t.contains('\u0000') then Left(new IllegalArgumentException("binary")) else Right(Csv.parse(t))
            )
        rows match {
          case Left(_) => err(ErrorCode.ImportFileInvalid)
          case Right(rs) => okJson(svc.importRows(db, rs, param(req, "dryRun").contains("true"), s))
        }
      }
    )
}
