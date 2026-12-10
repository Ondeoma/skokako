package skokako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import munit.CatsEffectSuite
import skokako.core.*
import skokako.shared.*

import java.util.UUID

/** DB を使うテストの共通部分。TEST_DATABASE_URL がなければ飛ばす（例: jdbc:postgresql://localhost:54475/skokako_test）。 */
trait DbSuite extends CatsEffectSuite {

  private val cfg: Option[DbConfig] = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "skokako"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "skokako")
    )
  )

  private val xaFixture = ResourceSuiteLocalFixture(
    "xa",
    cfg.fold(Resource.eval(IO.raiseError[doobie.Transactor[IO]](new RuntimeException("no db"))))(c =>
      Resource.eval(Database.migrate(c)) *> Database.transactor(c)
    )
  )

  override def munitFixtures = if cfg.isDefined then List(xaFixture) else Nil

  protected def withDb(name: String)(body: doobie.Transactor[IO] => IO[Unit]): Unit =
    test(name) {
      if cfg.isEmpty then IO(assume(false, "TEST_DATABASE_URL が未設定")) else body(xaFixture())
    }

  protected def newUser(users: UserStore, name: String, avatar: Option[String] = None): IO[User] =
    users.upsert(s"test:${UUID.randomUUID()}", name, Some(s"${UUID.randomUUID()}@example.com"), avatar)
}

class StoreSpec extends DbSuite {

  withDb("ユーザー: IdP のアイコンを写し、外されたら外す") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    for {
      a <- users.upsert(sub, "山田", None, Some("https://idp.example/avatars/1.png"))
      _ = assertEquals(a.avatarUrl, Some("https://idp.example/avatars/1.png"))
      b <- users.upsert(sub, "山田 太郎", None, Some("https://idp.example/avatars/2.png"))
      _ = assertEquals((b.id, b.name, b.avatarUrl), (a.id, "山田 太郎", Some("https://idp.example/avatars/2.png")))
      c <- users.upsert(sub, "山田 太郎", None, None)
      _ = assertEquals(c.avatarUrl, None)
    } yield ()
  }

  withDb("ユーザー: IdP の利用者を先に登録すると候補に出て、ログインしたときに同じ利用者になる") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    val name = s"先に登録${UUID.randomUUID().toString.take(8)}"
    for {
      _ <- users.preRegister(sub, name, Some("pre@example.com"))
      _ <- users.preRegister(sub, "別の名前", None) // すでにあれば何もしない
      found <- users.list(Some(name), includeDisabled = false)
      _ = assertEquals(found.map(u => (u.name, u.lastLoginAt)), List((name, None)))
      u <- users.upsert(sub, name, Some("pre@example.com"), None)
      _ = assertEquals(u.id, found.head.id)
    } yield ()
  }

  private def data(qs: List[String],
                   a: String,
                   cat: Option[UUID] = None,
                   tags: List[UUID] = Nil,
                   st: String = EntryStatus.Published) =
    EntryData(cat, qs, a, "", "", tags, st)

  withDb("QA データベース: 作成・同じ URL の名前は断る・公開範囲とドメインの置き換え") { xa =>
    val users = new UserStore(xa); val qa = new QaStore(xa)
    val slug = s"db-${UUID.randomUUID().toString.take(8)}"
    val host = s"$slug.example.com"
    for {
      a <- newUser(users, "作った人")
      d <- qa.createDatabase(slug, "社内 FAQ", "", Visibility.Restricted, a.id).map(_.toOption.get)
      dup <- qa.createDatabase(slug, "別", "", Visibility.Public, a.id)
      _ = assert(dup.isLeft)
      // 作った人は manager
      r0 <- qa.access(d.id)
      _ = assertEquals(r0, List(AccessRule(PrincipalKind.User, a.id.toString, Role.Manager)))
      _ <- qa.updateDatabase(
        d.id,
        None,
        Some("社内 FAQ（新）"),
        None,
        Some(Visibility.Login),
        Some(List(
          AccessRule(PrincipalKind.Group, "sales", Role.Viewer),
          AccessRule(PrincipalKind.User, a.id.toString, Role.Manager)
        )),
        Some(List(host))
      ).map(r => assert(r.isRight))
      d2 <- qa.byHost(host)
      _ = assertEquals(d2.map(x => (x.name, x.visibility)), Some(("社内 FAQ（新）", Visibility.Login)))
      dtos <- qa.accessDtos(d.id)
      _ = assertEquals(dtos.map(x => (x.kind, x.label)).toSet, Set(("group", "sales"), ("user", "作った人")))
      // 別のデータベースは同じドメインを使えない
      other <- qa.createDatabase(slug + "-2", "別", "", Visibility.Public, a.id).map(_.toOption.get)
      taken <- qa.updateDatabase(other.id, None, None, None, None, None, Some(List(host)))
      _ = assertEquals(taken, Left(Duplicate("domain")))
      _ <- qa.deleteDatabase(other.id).map(assert(_))
      _ <- qa.deleteDatabase(d.id).map(assert(_))
      _ <- qa.byHost(host).map(x => assertEquals(x, None))
    } yield ()
  }

  withDb("QA: 通し番号・分類とタグ・下書き・変更の履歴・削除") { xa =>
    val users = new UserStore(xa); val qa = new QaStore(xa)
    val slug = s"db-${UUID.randomUUID().toString.take(8)}"
    for {
      a <- newUser(users, "編集者")
      d <- qa.createDatabase(slug, "FAQ", "", Visibility.Public, a.id).map(_.toOption.get)
      c <- qa.createCategory(d.id, "経費", 0).map(_.toOption.get)
      _ <- qa.createCategory(d.id, "経費", 1).map(r => assert(r.isLeft))
      t <- qa.createTag(d.id, "よくある", "#2E6FBF").map(_.toOption.get)
      e1 <- qa.createEntry(d.id, data(List("交通費は？", "電車代の精算"), "月末に申請します", Some(c.id), List(t.id)), Some(a.id))
      e2 <- qa.createEntry(d.id, data(List("下書きの質問"), "まだ", st = EntryStatus.Draft), Some(a.id))
      _ = assertEquals((e1.no, e2.no), (1, 2))
      _ = assertEquals((e1.category.map(_.name), e1.tags.map(_.name)), (Some("経費"), List("よくある")))
      pub <- qa.entries(d.id, drafts = false)
      _ = assertEquals(pub.map(_.id), List(e1.id))
      all <- qa.entries(d.id, drafts = true)
      _ = assertEquals(all.map(_.id).toSet, Set(e1.id, e2.id))
      cs <- qa.categories(d.id, drafts = false)
      _ = assertEquals(cs.map(x => (x.name, x.count)), List(("経費", 1)))
      // 別のデータベースの分類は使えない
      refs <- qa.checkRefs(d.id, Some(UUID.randomUUID()), Nil)
      _ = assertEquals(refs, Left("category"))
      u <- qa.updateEntry(d.id, e1.id, data(List("交通費は？"), "翌月5日までに申請します"), Some(a.id))
      _ = assertEquals(u.map(x => (x.answer, x.category, x.tags)), Some(("翌月5日までに申請します", None, Nil)))
      _ <- qa.deleteEntry(d.id, e2.id, Some(a.id)).map(assert(_))
      revs <- qa.revisions(d.id, e1.id, 10)
      _ = assertEquals(revs.map(_.action), List("update", "create"))
      _ = assertEquals(revs.head.snapshot.map(_.answer), Some("翌月5日までに申請します"))
      gone <- qa.revisions(d.id, e2.id, 10)
      _ = assertEquals(gone.map(r => (r.action, r.snapshot.isEmpty)), List(("delete", true), ("create", false)))
      // 分類を消すと、QA は分類なしになる
      _ <- qa.deleteCategory(d.id, c.id).map(assert(_))
      _ <- qa.deleteDatabase(d.id)
    } yield ()
  }

  withDb("取り込み: 番号が同じものは書き換え、ないものはその番号で作る。分類・タグは名前で作る。列が無い項目は残し、同じ中身は飛ばす") { xa =>
    val users = new UserStore(xa); val qa = new QaStore(xa)
    val slug = s"db-${UUID.randomUUID().toString.take(8)}"
    for {
      a <- newUser(users, "取り込む人")
      d <- qa.createDatabase(slug, "FAQ", "", Visibility.Public, a.id).map(_.toOption.get)
      e1 <- qa.createEntry(d.id, data(List("前の質問"), "前の回答"), Some(a.id))
      e2 <- qa.createEntry(
        d.id,
        EntryData(None, List("下書き"), "まだ", "補足", "内部のメモ", Nil, EntryStatus.Draft),
        Some(a.id)
      )
      res <- qa.importRows(
        d.id,
        List(
          ImportRow(Some(e1.no), List("新しい質問"), "新しい回答", Some(Some("勤怠")), tags = Some(List("新規", "人事"))),
          ImportRow(Some(10), List("十番"), "十", Some(None), tags = Some(Nil)),
          ImportRow(None, List("番号なし"), "次の番号", Some(Some("勤怠")), tags = Some(List("人事"))),
          // メモ・状態・補足の列が無い表: 今の値を残す
          ImportRow(Some(e2.no), List("下書き"), "まだ（直した）")
        ),
        Some(a.id)
      )
      _ = assertEquals(res, (2, 2, 0))
      es <- qa.entries(d.id, drafts = true)
      _ = assertEquals(
        es.sortBy(_.no).map(e => (e.no, e.questions.head, e.category.map(_.name), e.tags.map(_.name))),
        List(
          (1, "新しい質問", Some("勤怠"), List("人事", "新規")),
          (2, "下書き", None, Nil),
          (10, "十番", None, Nil),
          (11, "番号なし", Some("勤怠"), List("人事"))
        )
      )
      kept = es.find(_.no == e2.no).get
      _ = assertEquals(
        (kept.answer, kept.note, kept.internalNote, kept.status),
        ("まだ（直した）", "補足", Some("内部のメモ"), EntryStatus.Draft)
      )
      // 同じ中身をもう一度取り込んでも、書き換えず履歴も増やさない
      again <- qa.importRows(d.id, List(ImportRow(Some(e2.no), List("下書き"), "まだ（直した）")), Some(a.id))
      _ = assertEquals(again, (0, 0, 1))
      revs <- qa.revisions(d.id, e2.id, 10)
      _ = assertEquals(revs.map(_.action), List("import", "create"))
      _ <- qa.deleteDatabase(d.id)
    } yield ()
  }

  withDb("変更の履歴の掃除: QA ごとに新しいものだけ残す") { xa =>
    val users = new UserStore(xa); val qa = new QaStore(xa)
    val slug = s"db-${UUID.randomUUID().toString.take(8)}"
    for {
      a <- newUser(users, "編集者")
      d <- qa.createDatabase(slug, "FAQ", "", Visibility.Public, a.id).map(_.toOption.get)
      e <- qa.createEntry(d.id, data(List("q"), "0"), Some(a.id))
      _ <- (1 to 4).toList.traverse_(i => qa.updateEntry(d.id, e.id, data(List("q"), i.toString), Some(a.id)))
      _ <- qa.purgeRevisions(3)
      revs <- qa.revisions(d.id, e.id, 10)
      _ = assertEquals(revs.flatMap(_.snapshot.map(_.answer)), List("4", "3", "2"))
      _ <- qa.deleteDatabase(d.id)
    } yield ()
  }

  withDb("管理者の判定: 本人かグループに manager があれば、どこかのデータベースの管理者") { xa =>
    val users = new UserStore(xa); val qa = new QaStore(xa)
    val slug = s"db-${UUID.randomUUID().toString.take(8)}"
    val group = s"g-${UUID.randomUUID().toString.take(8)}"
    for {
      a <- newUser(users, "作った人")
      b <- newUser(users, "グループの人")
      c <- newUser(users, "ほかの人")
      d <- qa.createDatabase(slug, "FAQ", "", Visibility.Public, a.id).map(_.toOption.get)
      _ <- qa.updateDatabase(
        d.id,
        None,
        None,
        None,
        None,
        Some(List(
          AccessRule(PrincipalKind.User, a.id.toString, Role.Manager),
          AccessRule(PrincipalKind.Group, group, Role.Manager)
        )),
        None
      )
      r <- List(qa.managesAny(a.id, Nil), qa.managesAny(b.id, List(group)), qa.managesAny(c.id, List("other"))).sequence
      _ = assertEquals(r, List(true, true, false))
      _ <- qa.deleteDatabase(d.id)
    } yield ()
  }

  withDb("排他: 同じ名前のリースは1ノードだけが取れる") { xa =>
    import scala.concurrent.duration.*
    val name = s"test-${UUID.randomUUID()}"
    for {
      a <- new JobLock(xa, "node-a").acquire(name, 1.minute)
      b <- new JobLock(xa, "node-b").acquire(name, 1.minute)
      a2 <- new JobLock(xa, "node-a").acquire(name, 1.minute)
    } yield assertEquals((a, b, a2), (true, false, true))
  }
}
