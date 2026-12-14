package skokako.api

import cats.effect.*
import cats.effect.std.Semaphore
import cats.syntax.all.*
import org.http4s.*
import org.http4s.headers.`Content-Type`
import sbirds.shared.Csv
import skokako.core.*
import skokako.shared.*

import java.nio.charset.StandardCharsets

/**
 * QA の取り込みと書き出し（Excel・CSV）. 書き出しはゲストにも公開範囲に応じて開く（見る人には下書きとメモを出さない）.
 * どちらも重いので、計算用のスレッドをふさがないよう IO.blocking で動かし、同時に動く数を絞る.
 */
final class SheetRoutes(svc: QaService,
                        val sessions: SessionAuth,
                        protected val guests: GuestLimit,
                        exports: Semaphore[IO],
                        imports: Semaphore[IO])
  extends GuestRoutes {

  private object DbSeg {
    def unapply(s: String): Option[String] = Some(s.toLowerCase).filter(Slug.valid)
  }

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "export.xlsx" => getExport(req, db, csv = false)
    case req @ GET -> Root / "api" / "databases" / DbSeg(db) / "export.csv" => getExport(req, db, csv = true)
    case req @ POST -> Root / "api" / "databases" / DbSeg(db) / "import" => postImport(req, db)
  }

  private val XlsxType =
    `Content-Type`(MediaType.unsafeParse("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))

  private def getExport(req: Request[IO], db: String, csv: Boolean): IO[Response[IO]] =
    viewer(req, heavy = true)(who =>
      respond(svc.exportRows(db, who)) { case (o, rows) =>
        val date = java.time.LocalDate.now().toString
        val name = s"${o.db.slug}-$date.${if csv then "csv" else "xlsx"}"
        exports.permit.use(_ =>
          IO.blocking(
            if csv then
              (Csv.render(rows).getBytes(StandardCharsets.UTF_8), `Content-Type`(MediaType.text.csv, Charset.`UTF-8`))
            else (Xlsx.write(o.db.name.take(31).replaceAll("[\\\\/*?:\\[\\]]", "_"), rows), XlsxType)
          )
        ).map { (bytes, ct) =>
          // 本文はバイト列のまま（JSON の符号化を通さない）
          Response[IO](Status.Ok).withBodyStream(fs2.Stream.emits(bytes)).putHeaders(
            ct,
            "Content-Disposition" -> sbirds.http.HttpParts.contentDisposition(name)
          )
        }
      }
    )

  /**
   * 本文はファイルそのもの（Excel か CSV. 中身で見分ける）. dryRun=true なら確かめるだけ.
   * 編集者かどうかを先に確かめ、通った人のファイルだけを読む.
   */
  private def postImport(req: Request[IO], db: String): IO[Response[IO]] =
    authed(req)(s =>
      respond(svc.importable(db, s))(o =>
        req.body.compile.to(Array).flatMap(bytes =>
          imports.permit.use(_ =>
            IO.blocking(rowsOf(bytes)).flatMap {
              case Left(code) => err(code)
              case Right(rs) => okJson(svc.importRows(o, rs, param(req, "dryRun").contains("true"), s))
            }
          )
        )
      )
    )

  private def rowsOf(bytes: Array[Byte]): Either[ErrorCode, List[List[String]]] =
    if Xlsx.looksLike(bytes) then Xlsx.read(bytes, Sheet.MaxRows, Sheet.MaxColumns)
    else
      scala.util.Try(new String(bytes, StandardCharsets.UTF_8)).toOption.filterNot(_.contains('\u0000'))
        .toRight(ErrorCode.ImportFileInvalid).flatMap { t =>
          val rows = Csv.parse(t).map(_.map(Csv.unprotect)) // 書き出したときに付けた数式の対策の ' は外す
          if rows.exists(_.size > Sheet.MaxColumns) then Left(ErrorCode.ImportTooManyColumns) else Right(rows)
        }
}

object SheetRoutes {

  /** 同時に動く書き出し・取り込みの数. */
  def apply(svc: QaService, sessions: SessionAuth, guests: GuestLimit): IO[SheetRoutes] =
    (Semaphore[IO](2), Semaphore[IO](1)).mapN(new SheetRoutes(svc, sessions, guests, _, _))
}
