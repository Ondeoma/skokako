package skokako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.shared.AppError
import skokako.core.*
import skokako.db.*
import skokako.shared.*

import java.util.UUID

/** 開いたデータベースと、その人の役割. */
final case class Opened(db: QaDatabase, role: String) {
  def canEdit: Boolean = Role.atLeast(Some(role), Role.Editor)
  def canManage: Boolean = Role.atLeast(Some(role), Role.Manager)
}

/**
 * QA データベースの操作（権限の確認・入力の確かめ・監査ログ）. who が None ならゲスト（ログインしていない人）.
 * 見られないデータベースは、あることも知らせないよう「見つからない」にする.
 */
final class QaService(store: QaStore, activity: ActivityStore) {

  /** まとめて探すときに見るデータベースの数の上限. */
  private val MaxCrossSearch = 50

  private def fail[A](code: ErrorCode, detail: String | Null = null): Either[AppError, A] =
    Left(AppError(code, Option(detail)))

  private def via(who: AuthSession): String = who.via match {
    case AuthVia.Session => "web"
    case _ => "api"
  }

  private def audit(who: AuthSession, action: String, target: String, detail: Json = Json.obj()): IO[Unit] =
    activity.audit(Some(who.user.id), via(who), action, Some(target), detail)

  // ---------------------------------------------------------------- データベース

  def open(slug: String, who: Option[AuthSession]): Res[Opened] =
    store.bySlug(slug).flatMap {
      case None => IO.pure(fail(ErrorCode.DatabaseNotFound))
      case Some(d) => store.access(d.id).map(rules =>
          Access.role(d.visibility, rules, who).fold(fail(ErrorCode.DatabaseNotFound))(r => Right(Opened(d, r)))
        )
    }

  private def openAt(slug: String, who: AuthSession, min: String): Res[Opened] =
    open(slug, Some(who)).map(_.flatMap(o =>
      if Role.atLeast(Some(o.role), min) then Right(o)
      else if min == Role.Manager then fail(ErrorCode.DatabaseManagerOnly)
      else fail(ErrorCode.DatabaseEditorOnly)
    ))

  private def dto(d: QaDatabase, role: Option[String], count: Int): DatabaseDto =
    DatabaseDto(d.id, d.slug, d.name, d.description, d.visibility, role, count, d.updatedAt)

  /** 見られるデータベースの一覧. */
  def list(who: Option[AuthSession]): IO[List[DatabaseDto]] =
    (store.databases(), store.allAccess(), store.publishedCounts()).mapN { (dbs, access, counts) =>
      dbs.flatMap(d =>
        Access.role(d.visibility, access.getOrElse(d.id, Nil), who).map(r => dto(d, Some(r), counts.getOrElse(d.id, 0)))
      )
    }

  /** 開いているドメインに結び付いたデータベース（見られなくても名前は出さない）. */
  def site(host: Option[String], who: Option[AuthSession]): IO[SiteDto] =
    host.map(Domains.normalize).filter(_.nonEmpty).flatTraverse(store.byHost).flatMap {
      case None => IO.pure(SiteDto(None, None))
      case Some(d) => store.access(d.id).map(rules =>
          if Access.role(d.visibility, rules, who).isDefined then SiteDto(Some(d.slug), Some(d.name))
          else SiteDto(Some(d.slug), None)
        )
    }

  def create(r: CreateDatabaseReq, who: AuthSession): Res[DatabaseDto] = {
    val name = r.name.trim
    val slug = r.slug.trim.toLowerCase
    val vis = r.visibility.getOrElse(Visibility.Restricted)
    if !who.isAdmin then IO.pure(fail(ErrorCode.DatabaseCreateAdminOnly))
    else if name.isEmpty || name.length > 100 then IO.pure(fail(ErrorCode.DatabaseNameRequired))
    else if !Slug.valid(slug) then IO.pure(fail(ErrorCode.DatabaseSlugInvalid))
    else if !Visibility.all.contains(vis) then IO.pure(fail(ErrorCode.DatabaseVisibilityInvalid))
    else
      store.createDatabase(slug, name, r.description.getOrElse("").trim.take(2000), vis, who.user.id).flatMap {
        case Left(_) => IO.pure(fail(ErrorCode.DatabaseSlugTaken))
        case Right(d) => audit(who, "database.create", d.id.toString, Json.obj("slug" -> slug.asJson)).as(
            Right(dto(d, Some(Role.Manager), 0))
          )
      }
  }

  def settings(slug: String, who: AuthSession): Res[DatabaseSettingsDto] =
    openAt(slug, who, Role.Manager).flatMap(_.traverse(o =>
      (store.accessDtos(o.db.id), store.domains(o.db.id), store.publishedCounts()).mapN((a, h, c) =>
        DatabaseSettingsDto(dto(o.db, Some(o.role), c.getOrElse(o.db.id, 0)), a, h)
      )
    ))

  private val MaxAccess = 200

  def update(slug: String, r: UpdateDatabaseReq, who: AuthSession): Res[DatabaseSettingsDto] =
    openAt(slug, who, Role.Manager).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(o) =>
        val name = r.name.map(_.trim)
        val newSlug = r.slug.map(_.trim.toLowerCase).filterNot(_ == o.db.slug)
        val rules =
          r.access.map(_.map(a => AccessRule(a.kind, a.principal.trim, a.role)).distinctBy(a => (a.kind, a.principal)))
        val hosts = r.domains.map(_.map(Domains.normalize).filter(_.nonEmpty).distinct)
        val check: Either[AppError, Unit] =
          if name.exists(n => n.isEmpty || n.length > 100) then fail(ErrorCode.DatabaseNameRequired)
          else if newSlug.exists(s => !Slug.valid(s)) then fail(ErrorCode.DatabaseSlugInvalid)
          else if r.visibility.exists(v => !Visibility.all.contains(v)) then fail(ErrorCode.DatabaseVisibilityInvalid)
          else if rules.exists(_.size > MaxAccess) then fail(ErrorCode.DatabaseTooManyAccess)
          else if rules.exists(_.exists(a => !validRule(a))) then fail(ErrorCode.DatabaseAccessInvalid)
          else if hosts.exists(_.exists(h => !Domains.valid(h))) then fail(ErrorCode.DatabaseDomainInvalid)
          else Right(())
        check match {
          case Left(e) => IO.pure(Left(e))
          case Right(_) =>
            store.updateDatabase(
              o.db.id,
              newSlug,
              name,
              r.description.map(_.trim.take(2000)),
              r.visibility,
              rules,
              hosts
            ).flatMap {
              case Left(Duplicate("domain")) => IO.pure(fail(ErrorCode.DatabaseDomainTaken))
              case Left(_) => IO.pure(fail(ErrorCode.DatabaseSlugTaken))
              case Right(_) =>
                audit(
                  who,
                  "database.update",
                  o.db.id.toString,
                  Json.obj(
                    "visibility" -> r.visibility.asJson,
                    "slug" -> newSlug.asJson,
                    "access" -> rules.map(_.size).asJson,
                    "domains" -> hosts.asJson
                  )
                ) *> settings(newSlug.getOrElse(o.db.slug), who)
            }
        }
    }

  private def validRule(a: AccessRule): Boolean =
    Role.all.contains(a.role) &&
      (a.kind match {
        case PrincipalKind.User => scala.util.Try(UUID.fromString(a.principal)).isSuccess
        case PrincipalKind.Group => a.principal.nonEmpty && a.principal.length <= 200
        case _ => false
      })

  def delete(slug: String, who: AuthSession): Res[Unit] =
    openAt(slug, who, Role.Manager).flatMap(_.traverse(o =>
      store.deleteDatabase(o.db.id) *> audit(who, "database.delete", o.db.id.toString, Json.obj("slug" -> slug.asJson))
    ))

  // ---------------------------------------------------------------- 分類・タグ

  def categories(slug: String, who: Option[AuthSession]): Res[List[CategoryDto]] =
    open(slug, who).flatMap(_.traverse(o => store.categories(o.db.id, o.canEdit)))

  def tags(slug: String, who: Option[AuthSession]): Res[List[TagDto]] =
    open(slug, who).flatMap(_.traverse(o => store.tags(o.db.id, o.canEdit)))

  private def categoryName(n: String): Either[AppError, String] =
    Some(n.trim).filter(s => s.nonEmpty && s.length <= 100).toRight(AppError(ErrorCode.CategoryNameInvalid, None))

  private def tagName(n: String): Either[AppError, String] =
    Some(n.trim).filter(s => s.nonEmpty && s.length <= 50).toRight(AppError(ErrorCode.TagNameInvalid, None))

  private def tagColor(c: Option[String]): Either[AppError, Option[String]] =
    if c.exists(x => !Colors.valid(x)) then fail(ErrorCode.TagColorInvalid) else Right(c)

  /** 入力を確かめ、編集できる人なら run を行う. */
  private def editing[A, B](slug: String, who: AuthSession, input: Either[AppError, A])(run: (Opened, A) => Res[B])
    : Res[B] =
    input match {
      case Left(e) => IO.pure(Left(e))
      case Right(a) => openAt(slug, who, Role.Editor).flatMap {
          case Left(e) => IO.pure(Left(e))
          case Right(o) => run(o, a)
        }
    }

  def createCategory(slug: String, r: CategoryReq, who: AuthSession): Res[CategoryDto] =
    editing(slug, who, categoryName(r.name))((o, n) =>
      store.createCategory(o.db.id, n, r.sort.getOrElse(0)).map(_.leftMap(_ =>
        AppError(ErrorCode.CategoryNameTaken, None)
      ))
    )

  def updateCategory(slug: String, id: UUID, r: CategoryReq, who: AuthSession): Res[Unit] =
    editing(slug, who, categoryName(r.name))((o, n) =>
      store.updateCategory(o.db.id, id, n, r.sort).map {
        case Left(_) => fail(ErrorCode.CategoryNameTaken)
        case Right(false) => fail(ErrorCode.CategoryNotFound)
        case Right(true) => Right(())
      }
    )

  def deleteCategory(slug: String, id: UUID, who: AuthSession): Res[Unit] =
    editing(slug, who, Right(()))((o, _) =>
      store.deleteCategory(o.db.id, id).map(if _ then Right(()) else fail(ErrorCode.CategoryNotFound))
    )

  def createTag(slug: String, r: TagReq, who: AuthSession): Res[TagDto] =
    editing(slug, who, (tagName(r.name), tagColor(r.color)).tupled)((o, nc) =>
      store.createTag(o.db.id, nc._1, nc._2.getOrElse(Colors.palette.head))
        .map(_.leftMap(_ => AppError(ErrorCode.TagNameTaken, None)))
    )

  def updateTag(slug: String, id: UUID, r: TagReq, who: AuthSession): Res[Unit] =
    editing(slug, who, (tagName(r.name), tagColor(r.color)).tupled)((o, nc) =>
      store.updateTag(o.db.id, id, nc._1, nc._2).map {
        case Left(_) => fail(ErrorCode.TagNameTaken)
        case Right(false) => fail(ErrorCode.TagNotFound)
        case Right(true) => Right(())
      }
    )

  def deleteTag(slug: String, id: UUID, who: AuthSession): Res[Unit] =
    editing(slug, who, Right(()))((o, _) =>
      store.deleteTag(o.db.id, id).map(if _ then Right(()) else fail(ErrorCode.TagNotFound))
    )

  // ---------------------------------------------------------------- QA・検索

  /** 見る人には、メモ（internalNote）を見せない. */
  private def shown(o: Opened)(e: EntryDto): EntryDto = if o.canEdit then e else e.copy(internalNote = None)

  /**
   * 検索. q を空白で区切った語がすべて一致したものを、一致の強い順（exact → fuzzy → loose）に返す. q が空なら、すべて exact に入れる.
   * categories・tags で絞る（タグはすべて付いているもの）. drafts は編集できる人だけ（status で絞れる）.
   */
  def search(slug: String,
             who: Option[AuthSession],
             q: String,
             categories: List[UUID],
             tags: List[UUID],
             status: Option[String],
             limit: Int): Res[SearchResultDto] =
    open(slug, who).flatMap(_.traverse { o =>
      store.entries(o.db.id, o.canEdit).map { all =>
        val terms = Search.terms(q.take(500))
        val filtered = all.filter(e =>
          (categories.isEmpty || e.category.exists(c => categories.contains(c.id))) &&
            tags.forall(t => e.tags.exists(_.id == t)) &&
            status.forall(_ == e.status)
        )
        val ranked = filtered.flatMap { e =>
          val texts = (e.questions ++ List(e.answer, e.note) ++ e.tags.map(_.name) ++ e.category.map(_.name))
            .map(Search.normalize)
          Search.level(terms, texts).map(_ -> shown(o)(e))
        }
        def of(l: MatchLevel) = ranked.collect { case (`l`, e) => e }
        val exact = of(MatchLevel.Exact)
        val fuzzy = of(MatchLevel.Fuzzy)
        val loose = of(MatchLevel.Loose)
        val ex = exact.take(limit)
        val fz = fuzzy.take(limit - ex.size)
        SearchResultDto(ex, fz, loose.take(limit - ex.size - fz.size), ranked.size)
      }
    })

  /**
   * 見られるデータベースをまとめて探す（AI エージェントや兄弟のサービスが、どのデータベースにあるか知らずに探すため）.
   * 公開した QA だけを対象にし、データベースごとに limit 件まで. 見つかったデータベースだけを、一致の強いものが多い順に返す.
   */
  def searchAll(who: Option[AuthSession], q: String, limit: Int): IO[List[DatabaseHitsDto]] =
    list(who).flatMap(_.take(MaxCrossSearch).traverse { d =>
      search(
        d.slug,
        who,
        q,
        Nil,
        Nil,
        Some(EntryStatus.Published),
        limit
      ).map(_.toOption.map(DatabaseHitsDto(d.slug, d.name, _)))
    }).map(_.flatten.filter(_.result.total > 0).sortBy(h => (-h.result.exact.size, -h.result.total)))

  def entry(slug: String, id: UUID, who: Option[AuthSession]): Res[EntryDto] =
    open(slug, who).flatMap(_.flatTraverse(o =>
      store.entry(o.db.id, id).map(
        _.filter(e => o.canEdit || e.status == EntryStatus.Published).map(shown(o)).toRight(
          AppError(ErrorCode.EntryNotFound, None)
        )
      )
    ))

  /** 保存する形にそろえる（質問の空行を外す・前後の空白を取る）. */
  private def data(r: SaveEntryReq): Either[AppError, EntryData] = {
    val qs = r.questions.map(_.trim).filter(_.nonEmpty).distinct
    val status = r.status.getOrElse(EntryStatus.Published)
    val note = r.note.getOrElse("").trim
    val internal = r.internalNote.getOrElse("").trim
    if !EntryStatus.all.contains(status) then fail(ErrorCode.EntryStatusInvalid)
    else
      Entries.validate(qs, r.answer, note, internal) match {
        case Left("question") => fail(ErrorCode.EntryQuestionRequired)
        case Left("answer") => fail(ErrorCode.EntryAnswerRequired)
        case Left(_) => fail(ErrorCode.EntryTooLong)
        case Right(_) =>
          Right(EntryData(r.categoryId, qs, r.answer.trim, note, internal, r.tagIds.getOrElse(Nil).distinct, status))
      }
  }

  private def withRefs[A](o: Opened, d: EntryData)(run: => IO[A]): Res[A] =
    store.checkRefs(o.db.id, d.category, d.tagIds).flatMap {
      case Left("category") => IO.pure(fail(ErrorCode.EntryCategoryNotFound))
      case Left(_) => IO.pure(fail(ErrorCode.EntryTagNotFound))
      case Right(_) => run.map(Right(_))
    }

  def createEntry(slug: String, r: SaveEntryReq, who: AuthSession): Res[EntryDto] =
    editing(slug, who, data(r))((o, d) =>
      withRefs(o, d)(store.createEntry(o.db.id, d, Some(who.user.id)).flatTap(e =>
        audit(who, "entry.create", e.id.toString, Json.obj("database" -> slug.asJson, "no" -> e.no.asJson))
      ))
    )

  def updateEntry(slug: String, id: UUID, r: SaveEntryReq, who: AuthSession): Res[EntryDto] =
    editing(slug, who, data(r))((o, d) =>
      withRefs(o, d)(store.updateEntry(o.db.id, id, d, Some(who.user.id))).flatMap {
        case Right(Some(e)) =>
          audit(
            who,
            "entry.update",
            e.id.toString,
            Json.obj("database" -> slug.asJson, "no" -> e.no.asJson)
          ).as(Right(e))
        case Right(None) => IO.pure(fail(ErrorCode.EntryNotFound))
        case Left(e) => IO.pure(Left(e))
      }
    )

  def deleteEntry(slug: String, id: UUID, who: AuthSession): Res[Unit] =
    editing(slug, who, Right(()))((o, _) =>
      store.deleteEntry(o.db.id, id, Some(who.user.id)).flatMap {
        case true => audit(who, "entry.delete", id.toString, Json.obj("database" -> slug.asJson)).as(Right(()))
        case false => IO.pure(fail(ErrorCode.EntryNotFound))
      }
    )

  def revisions(slug: String, id: UUID, who: AuthSession): Res[List[RevisionDto]] =
    editing(slug, who, Right(()))((o, _) => store.revisions(o.db.id, id, 100).map(Right(_)))

  // ---------------------------------------------------------------- 取り込み・書き出し

  /** 書き出す表（見る人には下書きとメモを出さない）. */
  def exportRows(slug: String, who: Option[AuthSession]): Res[(Opened, List[List[String]])] =
    open(slug, who).flatMap(_.traverse(o =>
      store.entries(o.db.id, o.canEdit).map(es => o -> Sheet.render(es, o.canEdit))
    ))

  /** 表を取り込む. dryRun なら確かめるだけ. 1 行でも誤りがあれば、何も変えない. */
  def importRows(slug: String, rows: List[List[String]], dryRun: Boolean, who: AuthSession): Res[ImportResultDto] =
    editing(slug, who, Right(()))((o, _) =>
      Sheet.parse(rows) match {
        case Left(_) => IO.pure(fail(ErrorCode.ImportHeaderInvalid))
        case Right(parsed) if parsed.size > Sheet.MaxRows => IO.pure(fail(ErrorCode.ImportTooManyRows))
        case Right(parsed) =>
          val errors = parsed.collect { case (n, Left(m)) => ImportErrorDto(n, m) }
          val ok = parsed.collect { case (_, Right(r)) => r }
          val dupNos = ok.flatMap(_.no).groupBy(identity).collect { case (n, l) if l.size > 1 => n }.toSet
          val dupErrors = parsed.collect {
            case (n, Right(r)) if r.no.exists(dupNos.contains) => ImportErrorDto(n, s"番号 ${r.no.get} が重なっています")
          }
          val allErrors = (errors ++ dupErrors).sortBy(_.row)
          if dryRun || allErrors.nonEmpty then
            store.entries(o.db.id, drafts = true).map { es =>
              val nos = es.map(_.no).toSet
              val upd = ok.count(_.no.exists(nos.contains))
              Right(ImportResultDto(ok.size - upd, upd, 0, allErrors, dryRun = true))
            }
          else
            store.importRows(o.db.id, ok, Some(who.user.id)).flatMap { case (c, u) =>
              audit(
                who,
                "entry.import",
                o.db.id.toString,
                Json.obj("database" -> slug.asJson, "created" -> c.asJson, "updated" -> u.asJson)
              ).as(Right(ImportResultDto(c, u, 0, Nil, dryRun = false)))
            }
      }
    )
}

/** 独自のドメインの名前. */
object Domains {
  private val Re = "^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$".r

  /** 小文字にし、ポートを外す（Host ヘッダー・入力の両方）. */
  def normalize(h: String): String = h.trim.toLowerCase.replaceAll(":\\d+$", "").stripSuffix(".")

  def valid(h: String): Boolean = Re.matches(h) || h == "localhost"
}
