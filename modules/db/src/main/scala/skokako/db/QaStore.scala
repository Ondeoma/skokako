package skokako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import doobie.postgres.circe.jsonb.implicits.*
import doobie.postgres.sqlstate
import io.circe.Json
import io.circe.syntax.*
import skokako.core.*
import skokako.shared.*

import java.time.Instant
import java.util.UUID

/** 一意の制約に引っかかった（同じ URL の名前・ドメイン・分類やタグの名前）. */
final case class Duplicate(what: String)

/** QA データベース・公開範囲・ドメイン・分類・タグ・QA・変更の履歴. */
final class QaStore(xa: Transactor[IO]) extends TxStore(xa) {

  // ---------------------------------------------------------------- データベース

  private val dbCols = fr"d.id, d.slug, d.name, d.description, d.visibility, d.updated_at"

  def databases(): IO[List[QaDatabase]] =
    tx((fr"select" ++ dbCols ++ fr"from qa_database d order by d.name").query[QaDatabase].to[List])

  def bySlug(slug: String): IO[Option[QaDatabase]] =
    tx((fr"select" ++ dbCols ++ fr"from qa_database d where d.slug = $slug").query[QaDatabase].option)

  def byHost(host: String): IO[Option[QaDatabase]] = tx(
    (fr"select" ++ dbCols ++ fr"from qa_database d join qa_domain h on h.database_id = d.id where h.host = $host")
      .query[QaDatabase].option
  )

  /** 公開した QA の数（1 つのデータベース）. */
  def publishedCount(dbId: UUID): IO[Int] = tx(
    sql"select count(*)::int from qa_entry where database_id = $dbId and status = 'published'".query[Int].unique
  )

  /** 公開した QA の数（データベースごと）. */
  def publishedCounts(): IO[Map[UUID, Int]] = tx(
    sql"select database_id, count(*)::int from qa_entry where status = 'published' group by database_id"
      .query[(UUID, Int)].to[List].map(_.toMap)
  )

  /** すべてのデータベースの公開範囲（一覧で、見られるものを選ぶため）. */
  def allAccess(): IO[Map[UUID, List[AccessRule]]] = tx(
    sql"select database_id, kind, principal, role from qa_access".query[(UUID, String, String, String)].to[List]
      .map(_.groupMap(_._1)(r => AccessRule(r._2, r._3, r._4)))
  )

  def access(dbId: UUID): IO[List[AccessRule]] = tx(accessC(dbId))

  private def accessC(dbId: UUID): ConnectionIO[List[AccessRule]] =
    sql"select kind, principal, role from qa_access where database_id = $dbId order by kind, principal"
      .query[AccessRule].to[List]

  /** 公開範囲を、画面に出す名前（ユーザーの名前）付きで. 消えたユーザーは ID のまま. */
  def accessDtos(dbId: UUID): IO[List[AccessDto]] = tx(
    sql"""select a.kind, a.principal, coalesce(u.name, a.principal), a.role, u.avatar_url
          from qa_access a left join app_user u on a.kind = 'user' and u.id::text = a.principal
          where a.database_id = $dbId order by a.kind desc, 3""".query[AccessDto].to[List]
  )

  def domains(dbId: UUID): IO[List[String]] =
    tx(sql"select host from qa_domain where database_id = $dbId order by host".query[String].to[List])

  def createDatabase(slug: String, name: String, description: String, visibility: String, creator: UUID)
    : IO[Either[Duplicate, QaDatabase]] = {
    val id = UUID.randomUUID()
    tx(
      (sql"""insert into qa_database (id, slug, name, description, visibility, created_by)
             values ($id, $slug, $name, $description, $visibility, $creator)""".update.run *>
        sql"""insert into qa_access (database_id, kind, principal, role)
              values ($id, 'user', ${creator.toString}, 'manager')""".update.run *>
        (fr"select" ++ dbCols ++ fr"from qa_database d where d.id = $id").query[QaDatabase].unique)
        .attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION => Duplicate("slug") }
    )
  }

  /** 名前・URL の名前・説明・公開範囲・相手・ドメインを変える（渡したものだけ）. */
  def updateDatabase(id: UUID,
                     slug: Option[String],
                     name: Option[String],
                     description: Option[String],
                     visibility: Option[String],
                     rules: Option[List[AccessRule]],
                     hosts: Option[List[String]]): IO[Either[Duplicate, Unit]] = {
    val sets = List(
      slug.map(v => fr"slug = $v"),
      name.map(v => fr"name = $v"),
      description.map(v => fr"description = $v"),
      visibility.map(v => fr"visibility = $v")
    ).flatten :+ fr"updated_at = now()"
    val run = for {
      _ <- (fr"update qa_database" ++ Sql.set(sets) ++ fr"where id = $id").update.run
      _ <- rules.traverse_(rs =>
        sql"delete from qa_access where database_id = $id".update.run *> rs.traverse_(r =>
          sql"""insert into qa_access (database_id, kind, principal, role) values ($id, ${r.kind}, ${r.principal}, ${r.role})
                on conflict (database_id, kind, principal) do update set role = excluded.role""".update.run
        )
      )
      _ <- hosts.traverse_(hs =>
        sql"delete from qa_domain where database_id = $id".update.run *>
          hs.traverse_(h => sql"insert into qa_domain (host, database_id) values ($h, $id)".update.run)
      )
    } yield ()
    // どの一意の制約に当たったか（ドメインか URL の名前か）は、制約の名前で見分ける
    tx(run.attemptSql.flatMap {
      case Right(_) => Right(()).pure[ConnectionIO]
      case Left(e) if e.getSQLState == sqlstate.class23.UNIQUE_VIOLATION.value =>
        Left(
          Duplicate(if constraintOf(e).exists(_.startsWith("qa_domain")) then "domain" else "slug")
        ).pure[ConnectionIO]
      case Left(e) => e.raiseError[ConnectionIO, Either[Duplicate, Unit]]
    })
  }

  private def constraintOf(e: java.sql.SQLException): Option[String] = e match {
    case p: org.postgresql.util.PSQLException => Option(p.getServerErrorMessage).flatMap(m => Option(m.getConstraint))
    case _ => None
  }

  def deleteDatabase(id: UUID): IO[Boolean] = tx(sql"delete from qa_database where id = $id".update.run.map(_ > 0))

  private def touch(dbId: UUID): ConnectionIO[Unit] =
    sql"update qa_database set updated_at = now() where id = $dbId".update.run.void

  // ---------------------------------------------------------------- 分類・タグ

  /** 分類（count は数える QA. drafts が false なら公開したものだけ）. */
  def categories(dbId: UUID, drafts: Boolean): IO[List[CategoryDto]] = tx(
    sql"""select c.id, c.name, c.sort,
            (select count(*)::int from qa_entry e where e.category_id = c.id and ($drafts or e.status = 'published'))
          from qa_category c where c.database_id = $dbId order by c.sort, c.name""".query[CategoryDto].to[List]
  )

  def createCategory(dbId: UUID, name: String, sort: Int): IO[Either[Duplicate, CategoryDto]] = {
    val id = UUID.randomUUID()
    tx(
      (sql"insert into qa_category (id, database_id, name, sort) values ($id, $dbId, $name, $sort)".update.run *> touch(
        dbId
      )).as(CategoryDto(id, name, sort)).attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION =>
        Duplicate("category")
      }
    )
  }

  def updateCategory(dbId: UUID, id: UUID, name: String, sort: Option[Int]): IO[Either[Duplicate, Boolean]] = tx(
    (sql"""update qa_category set name = $name, sort = coalesce($sort, sort)
           where id = $id and database_id = $dbId""".update.run.map(_ > 0) <* touch(dbId))
      .attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION => Duplicate("category") }
  )

  def deleteCategory(dbId: UUID, id: UUID): IO[Boolean] =
    tx(sql"delete from qa_category where id = $id and database_id = $dbId".update.run.map(_ > 0) <* touch(dbId))

  def tags(dbId: UUID, drafts: Boolean): IO[List[TagDto]] = tx(
    sql"""select t.id, t.name, t.color,
            (select count(*)::int from qa_entry_tag et join qa_entry e on e.id = et.entry_id
             where et.tag_id = t.id and ($drafts or e.status = 'published'))
          from qa_tag t where t.database_id = $dbId order by t.name""".query[TagDto].to[List]
  )

  def createTag(dbId: UUID, name: String, color: String): IO[Either[Duplicate, TagDto]] = {
    val id = UUID.randomUUID()
    tx(
      (sql"insert into qa_tag (id, database_id, name, color) values ($id, $dbId, $name, $color)".update.run *> touch(
        dbId
      )).as(TagDto(id, name, color)).attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION =>
        Duplicate("tag")
      }
    )
  }

  def updateTag(dbId: UUID, id: UUID, name: String, color: Option[String]): IO[Either[Duplicate, Boolean]] = tx(
    (sql"""update qa_tag set name = $name, color = coalesce($color, color)
           where id = $id and database_id = $dbId""".update.run.map(_ > 0) <* touch(dbId))
      .attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION => Duplicate("tag") }
  )

  def deleteTag(dbId: UUID, id: UUID): IO[Boolean] =
    tx(sql"delete from qa_tag where id = $id and database_id = $dbId".update.run.map(_ > 0) <* touch(dbId))

  // ---------------------------------------------------------------- QA

  private type EntryRow =
    (
      UUID,
      Int,
      Option[UUID],
      Option[String],
      List[String],
      String,
      String,
      String,
      String,
      Instant,
      Option[UUID],
      Option[String],
      Option[String],
      Instant
    )

  private def entrySelect(where: Fragment): Fragment =
    fr"""select e.id, e.no, c.id, c.name, e.questions, e.answer, e.note, e.internal_note, e.status, e.updated_at,
           u.id, u.name, u.avatar_url, e.created_at
         from qa_entry e left join qa_category c on c.id = e.category_id left join app_user u on u.id = e.updated_by
         where""" ++ where

  private def tagsOf(ids: List[UUID]): ConnectionIO[Map[UUID, List[TagDto]]] =
    if ids.isEmpty then Map.empty[UUID, List[TagDto]].pure[ConnectionIO]
    else
      sql"""select et.entry_id, t.id, t.name, t.color from qa_entry_tag et join qa_tag t on t.id = et.tag_id
            where et.entry_id = any($ids) order by t.name""".query[(UUID, UUID, String, String)].to[List]
        .map(_.groupMap(_._1)(r => TagDto(r._2, r._3, r._4)))

  private def toDtos(rows: List[EntryRow]): ConnectionIO[List[EntryDto]] =
    tagsOf(rows.map(_._1)).map(tags =>
      rows.map(r =>
        EntryDto(
          r._1,
          r._2,
          (r._3, r._4).mapN(NamedRef(_, _)),
          r._5,
          r._6,
          r._7,
          Some(r._8),
          tags.getOrElse(r._1, Nil),
          r._9,
          r._10,
          (r._11, r._12).mapN((i, n) => UserBrief(i, n, r._13)),
          Some(r._14)
        )
      )
    )

  /** データベースの QA（drafts が false なら公開したものだけ. 新しく変えた順）. メモ（internalNote）も入れて返す. */
  def entries(dbId: UUID, drafts: Boolean): IO[List[EntryDto]] = tx(
    (entrySelect(fr"e.database_id = $dbId and ($drafts or e.status = 'published')") ++ fr"order by e.updated_at desc")
      .query[EntryRow].to[List].flatMap(toDtos)
  )

  /** 番号で引く QA（取り込みで、同じ番号の今の中身と比べるため）. */
  def entriesByNo(dbId: UUID, nos: List[Int]): IO[Map[Int, EntryDto]] = tx(entriesByNoC(dbId, nos))

  private def entriesByNoC(dbId: UUID, nos: List[Int]): ConnectionIO[Map[Int, EntryDto]] =
    if nos.isEmpty then Map.empty[Int, EntryDto].pure[ConnectionIO]
    else
      entrySelect(fr"e.database_id = $dbId and e.no = any(${nos.distinct})").query[EntryRow].to[List].flatMap(toDtos)
        .map(_.map(e => e.no -> e).toMap)

  def entry(dbId: UUID, id: UUID): IO[Option[EntryDto]] = tx(entryC(dbId, id))

  private def entryC(dbId: UUID, id: UUID): ConnectionIO[Option[EntryDto]] =
    entrySelect(fr"e.database_id = $dbId and e.id = $id").query[EntryRow].to[List].flatMap(toDtos).map(_.headOption)

  /** 分類・タグがこのデータベースのものか（なければ、ないほうを返す）. */
  def checkRefs(dbId: UUID, category: Option[UUID], tagIds: List[UUID]): IO[Either[String, Unit]] = tx(
    for {
      c <- category.traverse(id =>
        sql"select count(*) from qa_category where id = $id and database_id = $dbId".query[Int].unique
      )
      t <- if tagIds.isEmpty then 0.pure[ConnectionIO]
      else sql"select count(*)::int from qa_tag where id = any($tagIds) and database_id = $dbId".query[Int].unique
    } yield
      if c.exists(_ == 0) then Left("category")
      else if t != tagIds.distinct.size then Left("tag")
      else Right(())
  )

  private def setTags(id: UUID, tagIds: List[UUID]): ConnectionIO[Unit] =
    sql"delete from qa_entry_tag where entry_id = $id".update.run *>
      tagIds.distinct.traverse_(t => sql"insert into qa_entry_tag (entry_id, tag_id) values ($id, $t)".update.run)

  private def revision(dbId: UUID, id: UUID, actor: Option[UUID], action: String, snap: Option[EntryDto])
    : ConnectionIO[Unit] =
    sql"""insert into qa_revision (database_id, entry_id, actor_id, action, snapshot)
          values ($dbId, $id, $actor, $action, ${snap.map(_.asJson)})""".update.run.void

  /** 作る. no を渡せばその番号で（取り込みで元の番号を残す. 次の番号はそれより後にする）. */
  private def createC(dbId: UUID, d: EntryData, actor: Option[UUID], action: String, fixedNo: Option[Int] = None)
    : ConnectionIO[EntryDto] = {
    val id = UUID.randomUUID()
    for {
      no <- fixedNo match {
        case Some(n) =>
          sql"update qa_database set next_no = greatest(next_no, ${n + 1}), updated_at = now() where id = $dbId"
            .update.run.as(n)
        case None =>
          sql"update qa_database set next_no = next_no + 1, updated_at = now() where id = $dbId returning next_no - 1"
            .query[Int].unique
      }
      _ <- sql"""insert into qa_entry (id, database_id, no, category_id, questions, answer, note, internal_note, status,
                   created_by, updated_by)
                 values ($id, $dbId, $no, ${d.category}, ${d.questions}, ${d.answer}, ${d.note}, ${d.internalNote},
                   ${d.status}, $actor, $actor)""".update.run
      _ <- setTags(id, d.tagIds)
      e <- entryC(dbId, id).map(_.get)
      _ <- revision(dbId, id, actor, action, Some(e))
    } yield e
  }

  /**
   * 書き換える. 今の中身と同じなら何もしない（最終更新日・更新した人を変えず、履歴も足さない. 一括の取り込みや、
   * 変えずに保存したとき）. 分類・タグは ID で比べる.
   */
  private def updateC(dbId: UUID, id: UUID, d: EntryData, actor: Option[UUID], action: String)
    : ConnectionIO[Option[EntryDto]] =
    entryC(dbId, id).flatMap {
      case Some(cur) if sameData(cur, d) => Option(cur).pure[ConnectionIO]
      case Some(_) => writeC(dbId, id, d, actor, action)
      case None => Option.empty[EntryDto].pure[ConnectionIO]
    }

  private def sameData(cur: EntryDto, d: EntryData): Boolean =
    cur.category.map(_.id) == d.category && cur.questions == d.questions && cur.answer == d.answer &&
      cur.note == d.note && cur.internalNote.contains(d.internalNote) && cur.status == d.status &&
      cur.tags.map(_.id).toSet == d.tagIds.toSet

  private def writeC(dbId: UUID, id: UUID, d: EntryData, actor: Option[UUID], action: String)
    : ConnectionIO[Option[EntryDto]] =
    sql"""update qa_entry set category_id = ${d.category}, questions = ${d.questions}, answer = ${d.answer},
            note = ${d.note}, internal_note = ${d.internalNote}, status = ${d.status}, updated_by = $actor, updated_at = now()
          where id = $id and database_id = $dbId""".update.run.flatMap {
      case 0 => Option.empty[EntryDto].pure[ConnectionIO]
      case _ =>
        for {
          _ <- setTags(id, d.tagIds)
          _ <- touch(dbId)
          e <- entryC(dbId, id)
          _ <- revision(dbId, id, actor, action, e)
        } yield e
    }

  def createEntry(dbId: UUID, d: EntryData, actor: Option[UUID]): IO[EntryDto] = tx(createC(dbId, d, actor, "create"))

  def updateEntry(dbId: UUID, id: UUID, d: EntryData, actor: Option[UUID]): IO[Option[EntryDto]] =
    tx(updateC(dbId, id, d, actor, "update"))

  def deleteEntry(dbId: UUID, id: UUID, actor: Option[UUID]): IO[Boolean] = tx(
    sql"delete from qa_entry where id = $id and database_id = $dbId".update.run.flatMap {
      case 0 => false.pure[ConnectionIO]
      case _ => revision(dbId, id, actor, "delete", None) *> touch(dbId).as(true)
    }
  )

  def revisions(dbId: UUID, id: UUID, limit: Int): IO[List[RevisionDto]] = tx(
    sql"""select r.id, r.at, u.id, u.name, u.avatar_url, r.action, r.snapshot
          from qa_revision r left join app_user u on u.id = r.actor_id
          where r.database_id = $dbId and r.entry_id = $id order by r.id desc limit $limit"""
      .query[(Long, Instant, Option[UUID], Option[String], Option[String], String, Option[Json])].to[List]
      .map(_.map(r =>
        RevisionDto(
          r._1,
          r._2,
          (r._3, r._4).mapN((i, n) => UserBrief(i, n, r._5)),
          r._6,
          r._7.flatMap(_.as[EntryDto].toOption)
        )
      ))
  )

  /** 古い変更の履歴を消す（QA ごとに新しい keep 件だけ残す. 画面に出すのも 100 件まで）. 消した数を返す. */
  def purgeRevisions(keep: Int): IO[Int] = tx(
    sql"""delete from qa_revision r using (
            select id from (select id, row_number() over (partition by entry_id order by id desc) as rn from qa_revision) x
            where x.rn > $keep) old
          where r.id = old.id""".update.run
  )

  /** どこかのデータベースの管理者か（本人か所属するグループに manager の役割がある）. */
  def managesAny(userId: UUID, groups: List[String]): IO[Boolean] = tx(
    sql"""select exists(select 1 from qa_access where role = 'manager' and
            ((kind = 'user' and principal = ${userId.toString}) or (kind = 'group' and principal = any($groups))))"""
      .query[Boolean].unique
  )

  // ---------------------------------------------------------------- 取り込み

  /**
   * まとめて取り込む（1 つのトランザクション）. 同じ番号の今の QA と合わせ（Imports.plan）、中身が変わらない行は飛ばす.
   * 分類・タグは名前で探し、なければまとめて作る. 戻り値は（作った数, 書き換えた数, 変わらなかった数）.
   */
  def importRows(dbId: UUID, rows: List[ImportRow], actor: Option[UUID]): IO[(Int, Int, Int)] = tx {
    for {
      existing <- entriesByNoC(dbId, rows.flatMap(_.no))
      steps = Imports.plan(rows, existing)
      writes = steps.collect {
        case Imports.Step.Create(_, e) => e
        case Imports.Step.Update(_, e) => e
      }
      cats <- idsByName(fr"qa_category", dbId, writes.flatMap(_.category).distinct)
      tags <- idsByName(fr"qa_tag", dbId, writes.flatMap(_.tags).distinct)
      withIds =
        (e: ImportEntry) => e.data.copy(category = e.category.flatMap(cats.get), tagIds = e.tags.flatMap(tags.get))
      _ <- steps.traverse_ {
        case Imports.Step.Create(no, e) => createC(dbId, withIds(e), actor, "import", no).void
        case Imports.Step.Update(id, e) => updateC(dbId, id, withIds(e), actor, "import").void
        case Imports.Step.Skip => ().pure[ConnectionIO]
      }
    } yield Imports.counts(steps)
  }

  /** 名前の ID（分類・タグ. なければまとめて作る）. */
  private def idsByName(table: Fragment, dbId: UUID, names: List[String]): ConnectionIO[Map[String, UUID]] =
    if names.isEmpty then Map.empty[String, UUID].pure[ConnectionIO]
    else
      (fr"insert into" ++ table ++ fr"""(id, database_id, name)
            select gen_random_uuid(), $dbId, n from unnest($names::text[]) n
            on conflict (database_id, name) do nothing""").update.run *>
        (fr"select name, id from" ++ table ++ fr"where database_id = $dbId and name = any($names)")
          .query[(String, UUID)].to[List].map(_.toMap)
}
