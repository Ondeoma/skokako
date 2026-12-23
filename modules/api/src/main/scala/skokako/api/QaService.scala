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
final class QaService(store: QaStore, activity: ActivityStore, cfg: ApiConfig) {

  /** まとめて探すときに見るデータベースの数の上限. */
  private val MaxCrossSearch = 50

  private val index = new EntryIndex(store)

  /** 独自のドメインに使えないホスト（本来の URL のホスト. 開発用のログインのとき以外は localhost も）. */
  private val reservedHosts: Set[String] =
    cfg.publicHost.toSet ++ Option.when(!cfg.devLogin)("localhost")

  /** PostgreSQL の text は NUL 文字を受け付けないので外す（500 にしない）. */
  private def clean(s: String): String = s.replace("\u0000", "")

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

  /** 見られるデータベースと、その人の役割. */
  private def visible(who: Option[AuthSession]): IO[List[(QaDatabase, String)]] =
    (store.databases(), store.allAccess()).mapN((dbs, access) =>
      dbs.flatMap(d => Access.role(d.visibility, access.getOrElse(d.id, Nil), who).map(d -> _))
    )

  /** 見られるデータベースの一覧. */
  def list(who: Option[AuthSession]): IO[List[DatabaseDto]] =
    (visible(who), store.publishedCounts()).mapN((ds, counts) =>
      ds.map((d, r) => dto(d, Some(r), counts.getOrElse(d.id, 0)))
    )

  /** データベース 1 つの概要. */
  def database(slug: String, who: Option[AuthSession]): Res[DatabaseDto] =
    open(slug, who).flatMap(_.traverse(o => store.publishedCount(o.db.id).map(c => dto(o.db, Some(o.role), c))))

  /** 開いているドメインに結び付いたデータベース（見られないものは、あることも知らせない）. */
  def site(host: Option[String], who: Option[AuthSession]): IO[SiteDto] =
    host.map(Domains.normalize).filter(_.nonEmpty).flatTraverse(store.byHost).flatMap {
      case None => IO.pure(SiteDto(None, None))
      case Some(d) => store.access(d.id).map(rules =>
          if Access.role(d.visibility, rules, who).isDefined then SiteDto(Some(d.slug), Some(d.name))
          else SiteDto(None, None)
        )
    }

  /** 公開範囲の相手の候補（ユーザー・グループの一覧）を見られるか. Cookie のセッションで、システムの管理者か、どこかのデータベースの管理者. */
  def canPickPrincipals(who: AuthSession): IO[Boolean] =
    if !who.isSession then IO.pure(false)
    else if who.isAdmin then IO.pure(true)
    else store.managesAny(who.user.id, who.groups.map(_.name))

  def create(r: CreateDatabaseReq, who: AuthSession): Res[DatabaseDto] = {
    val name = clean(r.name).trim
    val slug = r.slug.trim.toLowerCase
    val vis = r.visibility.getOrElse(Visibility.Restricted)
    if !who.canAdmin then IO.pure(fail(ErrorCode.DatabaseCreateAdminOnly))
    else if name.isEmpty || name.length > 100 then IO.pure(fail(ErrorCode.DatabaseNameRequired))
    else if !Slug.valid(slug) then IO.pure(fail(ErrorCode.DatabaseSlugInvalid))
    else if !Visibility.all.contains(vis) then IO.pure(fail(ErrorCode.DatabaseVisibilityInvalid))
    else
      store.createDatabase(slug, name, clean(r.description.getOrElse("")).trim.take(2000), vis, who.user.id).flatMap {
        case Left(_) => IO.pure(fail(ErrorCode.DatabaseSlugTaken))
        case Right(d) => audit(who, "database.create", d.id.toString, Json.obj("slug" -> slug.asJson)).as(
            Right(dto(d, Some(Role.Manager), 0))
          )
      }
  }

  def settings(slug: String, who: AuthSession): Res[DatabaseSettingsDto] =
    openAt(slug, who, Role.Manager).flatMap(_.traverse(settingsOf))

  private def settingsOf(o: Opened): IO[DatabaseSettingsDto] =
    (store.accessDtos(o.db.id), store.domains(o.db.id), store.publishedCount(o.db.id)).mapN((a, h, c) =>
      DatabaseSettingsDto(dto(o.db, Some(o.role), c), a, h)
    )

  private val MaxAccess = 200

  def update(slug: String, r: UpdateDatabaseReq, who: AuthSession): Res[DatabaseSettingsDto] =
    openAt(slug, who, Role.Manager).flatMap(change(_, r, who, "database.update")(s =>
      // 自分を相手から外しても、変えた後の設定は返す（保存はできているため）
      store.bySlug(s).flatMap(_.toRight(AppError(ErrorCode.DatabaseNotFound, None))
        .traverse(d => settingsOf(Opened(d, Role.Manager))))
    ))

  /** 開いたデータベースの設定を変える（result は、変えた後の URL の名前から応答を作る）. */
  private def change[A](opened: Either[AppError, Opened], r: UpdateDatabaseReq, who: AuthSession, action: String)(
    result: String => Res[A]): Res[A] =
    opened match {
      case Left(e) => IO.pure(Left(e))
      case Right(o) =>
        val name = r.name.map(n => clean(n).trim)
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
          else if hosts.exists(_.exists(h => !Domains.valid(h) || reservedHosts.contains(h))) then
            fail(ErrorCode.DatabaseDomainInvalid)
          else Right(())
        check match {
          case Left(e) => IO.pure(Left(e))
          case Right(_) =>
            store.updateDatabase(
              o.db.id,
              newSlug,
              name,
              r.description.map(d => clean(d).trim.take(2000)),
              r.visibility,
              rules,
              hosts
            ).flatMap {
              case Left(Duplicate("domain")) => IO.pure(fail(ErrorCode.DatabaseDomainTaken))
              case Left(_) => IO.pure(fail(ErrorCode.DatabaseSlugTaken))
              case Right(_) =>
                audit(
                  who,
                  action,
                  o.db.id.toString,
                  Json.obj(
                    "visibility" -> r.visibility.asJson,
                    "slug" -> newSlug.asJson,
                    "access" -> rules.map(_.size).asJson,
                    "domains" -> hosts.asJson
                  )
                ) *> result(newSlug.getOrElse(o.db.slug))
            }
        }
    }

  private def validRule(a: AccessRule): Boolean =
    Role.all.contains(a.role) &&
      (a.kind match {
        case PrincipalKind.User => Uuids.parse(a.principal).isDefined
        case PrincipalKind.Group => a.principal.nonEmpty && a.principal.length <= 200
        case _ => false
      })

  def delete(slug: String, who: AuthSession): Res[Unit] =
    openAt(slug, who, Role.Manager).flatMap(_.traverse(o =>
      store.deleteDatabase(o.db.id) *> audit(who, "database.delete", o.db.id.toString, Json.obj("slug" -> slug.asJson))
    ))

  // ---------------------------------------------------------------- 管理画面（システム管理者）

  /** システム管理者として開く（許されていないものも. 管理画面で公開範囲を変えるときだけに使う）. */
  private def openAny(slug: String, who: AuthSession): Res[Opened] =
    if !who.canAdmin then IO.pure(fail(ErrorCode.AdminOnly))
    else store.bySlug(slug).map(_.fold(fail(ErrorCode.DatabaseNotFound))(d => Right(Opened(d, Role.Manager))))

  /** すべてのデータベースの名前と公開範囲（中身は返さない）. */
  def adminList(who: AuthSession): IO[List[AdminDatabaseDto]] =
    (store.databases(), store.allAccess()).mapN((dbs, access) =>
      dbs.map { d =>
        val rules = access.getOrElse(d.id, Nil)
        AdminDatabaseDto(
          d.id,
          d.slug,
          d.name,
          d.visibility,
          rules.count(_.kind == PrincipalKind.User),
          rules.count(_.kind == PrincipalKind.Group),
          rules.exists(_.role == Role.Manager),
          Access.role(d.visibility, rules, Some(who)).isDefined
        )
      }
    )

  def adminAccess(slug: String, who: AuthSession): Res[DatabaseAccessDto] =
    openAny(slug, who).flatMap(_.traverse(o =>
      store.accessDtos(o.db.id).map(DatabaseAccessDto(o.db.visibility, _))
    ))

  def adminUpdateAccess(slug: String, r: DatabaseAccessReq, who: AuthSession): Res[DatabaseAccessDto] =
    openAny(slug, who).flatMap(change(
      _,
      UpdateDatabaseReq(visibility = Some(r.visibility), access = Some(r.access)),
      who,
      "admin.database.access"
    )(adminAccess(_, who)))

  // ---------------------------------------------------------------- 分類・タグ

  // 見る人には、公開した QA に付いているものだけを出す（下書きにだけ使う名前を見せない）
  def categories(slug: String, who: Option[AuthSession]): Res[List[CategoryDto]] =
    open(slug, who).flatMap(_.traverse(o =>
      store.categories(o.db.id, o.canEdit).map(_.filter(c => o.canEdit || c.count > 0))
    ))

  def tags(slug: String, who: Option[AuthSession]): Res[List[TagDto]] =
    open(slug, who).flatMap(_.traverse(o =>
      store.tags(o.db.id, o.canEdit).map(_.filter(t => o.canEdit || t.count > 0))
    ))

  private def categoryName(n: String): Either[AppError, String] =
    Some(clean(n).trim).filter(s => s.nonEmpty && s.length <= 100).toRight(AppError(
      ErrorCode.CategoryNameInvalid,
      None
    ))

  private def tagName(n: String): Either[AppError, String] =
    Some(clean(n).trim).filter(s => s.nonEmpty && s.length <= 50).toRight(AppError(ErrorCode.TagNameInvalid, None))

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

  /** 見る人には、メモ（internalNote）と最後に変えた人（社員の ID・名前・アイコン）を見せない. */
  private def shown(canEdit: Boolean)(e: EntryDto): EntryDto =
    if canEdit then e else e.copy(internalNote = None, updatedBy = None)

  /** ゲストが一度に受け取れる件数の上限（ログインした人は 1000）. */
  val GuestMaxLimit = 100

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
             limit: Int,
             sort: String = EntrySort.Relevance): Res[SearchResultDto] =
    open(slug, who).flatMap(_.traverse { o =>
      index.items(o.db.id, o.db.updatedAt, o.canEdit).map { all =>
        val filtered = all.filter { x =>
          val e = x.entry
          (categories.isEmpty || e.category.exists(c => categories.contains(c.id))) &&
          tags.forall(t => e.tags.exists(_.id == t)) &&
          status.forall(_ == e.status)
        }
        val r = rank(filtered, q, if sort == EntrySort.Relevance then limit else Int.MaxValue, shown(o.canEdit))
        if sort == EntrySort.Relevance then r else sorted(r, sort, limit)
      }
    })

  /** 一致の強さで分けず、1 つの並び（exact）にまとめて sort で並べる（同じなら番号の小さい順）. */
  private def sorted(r: SearchResultDto, sort: String, limit: Int): SearchResultDto = {
    val all = r.exact ++ r.fuzzy ++ r.loose
    def created(e: EntryDto) = e.createdAt.getOrElse(e.updatedAt)
    val byNo = all.sortBy(_.no)
    val list = sort match {
      case EntrySort.UpdatedDesc => byNo.sortWith((a, b) => a.updatedAt.isAfter(b.updatedAt))
      case EntrySort.UpdatedAsc => byNo.sortWith((a, b) => a.updatedAt.isBefore(b.updatedAt))
      case EntrySort.CreatedDesc => byNo.sortWith((a, b) => created(a).isAfter(created(b)))
      case EntrySort.CreatedAsc => byNo.sortWith((a, b) => created(a).isBefore(created(b)))
      case EntrySort.NoDesc => byNo.reverse
      case _ => byNo
    }
    SearchResultDto(list.take(limit), Nil, Nil, r.total)
  }

  private def rank(items: Vector[Indexed], q: String, limit: Int, show: EntryDto => EntryDto): SearchResultDto = {
    val terms = Search.terms(q.take(500))
    val ranked = items.flatMap(x => Search.level(terms, x.texts).map(_ -> x.entry))
    def of(l: MatchLevel) = ranked.collect { case (`l`, e) => e }
    val ex = of(MatchLevel.Exact).take(limit)
    val fz = of(MatchLevel.Fuzzy).take(limit - ex.size)
    val lo = of(MatchLevel.Loose).take(limit - ex.size - fz.size)
    SearchResultDto(ex.map(show).toList, fz.map(show).toList, lo.map(show).toList, ranked.size)
  }

  /**
   * 見られるデータベースをまとめて探す（AI エージェントや兄弟のサービスが、どのデータベースにあるか知らずに探すため）.
   * 公開した QA だけを対象にし、データベースごとに limit 件まで. 見つかったデータベースだけを、一致の強いものが多い順に返す.
   * 役割は一覧（visible）で決めたものを使い、データベースごとに開き直さない.
   */
  def searchAll(who: Option[AuthSession], q: String, limit: Int): IO[List[DatabaseHitsDto]] =
    visible(who).flatMap(_.take(MaxCrossSearch).traverse { (d, role) =>
      index.items(d.id, d.updatedAt, drafts = false).map(items =>
        DatabaseHitsDto(d.slug, d.name, rank(items, q, limit, shown(Role.atLeast(Some(role), Role.Editor))))
      )
    }).map(_.filter(_.result.total > 0).sortBy(h => (-h.result.exact.size, -h.result.total)))

  def entry(slug: String, id: UUID, who: Option[AuthSession]): Res[EntryDto] =
    open(slug, who).flatMap(_.flatTraverse(o =>
      store.entry(o.db.id, id).map(
        _.filter(e => o.canEdit || e.status == EntryStatus.Published).map(shown(o.canEdit)).toRight(
          AppError(ErrorCode.EntryNotFound, None)
        )
      )
    ))

  /** 保存する形にそろえる（質問の空行を外す・前後の空白を取る）. */
  private def data(r: SaveEntryReq): Either[AppError, EntryData] = {
    val qs = r.questions.map(q => clean(q).trim).filter(_.nonEmpty).distinct
    val answer = clean(r.answer)
    val status = r.status.getOrElse(EntryStatus.Published)
    val note = clean(r.note.getOrElse("")).trim
    val internal = clean(r.internalNote.getOrElse("")).trim
    if !EntryStatus.all.contains(status) then fail(ErrorCode.EntryStatusInvalid)
    else
      Entries.validate(qs, answer, note, internal) match {
        case Left("question") => fail(ErrorCode.EntryQuestionRequired)
        case Left("answer") => fail(ErrorCode.EntryAnswerRequired)
        case Left(_) => fail(ErrorCode.EntryTooLong)
        case Right(_) =>
          Right(EntryData(r.categoryId, qs, answer.trim, note, internal, r.tagIds.getOrElse(Nil).distinct, status))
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

  /** 取り込める人か（ファイルを読む前に確かめる）. */
  def importable(slug: String, who: AuthSession): Res[Opened] = openAt(slug, who, Role.Editor)

  /** 表を取り込む（o は importable で開いたもの）. dryRun なら確かめるだけ. 1 行でも誤りがあれば、何も変えない. */
  def importRows(o: Opened, rows: List[List[String]], dryRun: Boolean, who: AuthSession): Res[ImportResultDto] =
    Sheet.parse(rows.map(_.map(clean))) match {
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
          store.entriesByNo(o.db.id, ok.flatMap(_.no)).map { existing =>
            val (c, u, k) = Imports.counts(Imports.plan(ok, existing))
            Right(ImportResultDto(c, u, k, allErrors, dryRun = true))
          }
        else
          store.importRows(o.db.id, ok, Some(who.user.id)).flatMap { case (c, u, k) =>
            audit(
              who,
              "entry.import",
              o.db.id.toString,
              Json.obj(
                "database" -> o.db.slug.asJson,
                "created" -> c.asJson,
                "updated" -> u.asJson,
                "skipped" -> k.asJson
              )
            ).as(Right(ImportResultDto(c, u, k, Nil, dryRun = false)))
          }
    }
}
