package skokako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import sbirds.auth.Crypto
import skokako.auth.ApiKeys
import skokako.core.User
import skokako.db.*
import skokako.shared.*

import java.util.UUID

/** REST API・MCP を、ルートを通して確かめる（DB が要る）. */
class ApiSpec extends DbSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "https://skokako.example.com")

  private final case class Env(app: HttpApp[IO], users: UserStore)

  private def env(xa: doobie.Transactor[IO], c: ApiConfig = cfg): Env = {
    import cats.effect.unsafe.implicits.global
    val users = new UserStore(xa)
    val activity = new ActivityStore(xa)
    val sess = new SessionAuth(users, c)
    val svc = new QaService(new QaStore(xa), activity, c)
    val guests = new GuestLimit(c)
    val rest = new UserRoutes(users, activity, sbirds.auth.IdpDirectory.none, sess, svc.canPickPrincipals).routes <+>
      new QaRoutes(svc, users, sess, c, guests).routes <+> SheetRoutes(svc, sess, guests).unsafeRunSync().routes
    Env((rest <+> new McpRoutes(rest, sess, c.publicUrl).routes).orNotFound, users)
  }

  /** データベースの作成・設定の変更・削除に使うキー（admin スコープ付き）. */
  private val AdminScopes = List("read", "write", "admin")

  private def key(e: Env, u: User, scopes: List[String] = List("read", "write")): IO[String] = {
    val (k, prefix) = ApiKeys.generate()
    e.users.createKey(u.id, "test", prefix, Crypto.sha256(k), scopes, None).as(k)
  }

  private def admin(e: Env, name: String): IO[User] =
    newUser(e.users, name).flatTap(u => e.users.update(u.id, Some(true), None))

  private def send(e: Env, r: Request[IO], key: Option[String]): IO[(Status, Json)] =
    e.app.run(key.fold(r)(k => r.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k))))).flatMap(res =>
      res.bodyText.compile.string.map(s => res.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
    )

  /** 画面のセッション（Cookie）で呼ぶ. */
  private def web(e: Env, u: User, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] =
    new SessionAuth(e.users, cfg).issue(u).flatMap { ck =>
      val r = Request[IO](method, Uri.unsafeFromString(path)).addCookie(cfg.cookieName, ck.content)
        .putHeaders("Origin" -> cfg.publicUrl)
      e.app.run(body.fold(r)(r.withEntity(_))).flatMap(x =>
        x.bodyText.compile.string.map(s => x.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
      )
    }

  private def call(e: Env, method: Method, path: String, key: Option[String], body: Option[Json] = None)
    : IO[(Status, Json)] = {
    val r = Request[IO](method, Uri.unsafeFromString(path))
    send(e, body.fold(r)(r.withEntity(_)), key)
  }

  /** ファイルを送る要求（本文は JSON にしない）. */
  private def upload(path: String, text: String): Request[IO] =
    Request[IO](Method.POST, Uri.unsafeFromString(path)).withBodyStream(fs2.Stream.emits(text.getBytes("UTF-8")))

  private def slug() = s"t-${UUID.randomUUID().toString.take(8)}"

  withDb("公開範囲: 公開はゲストも、社内はログインした人、限定は許した人だけ。見られないものは見つからない扱い") { xa =>
    val e = env(xa)
    val (pub, inner, lim) = (slug(), slug(), slug())
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes)
      v <- newUser(e.users, "見る人"); kv <- key(e, v)
      o <- newUser(e.users, "ほかの人"); ko <- key(e, o)
      _ <- List(pub -> "public", inner -> "login", lim -> "restricted").traverse_((s, vis) =>
        call(
          e,
          Method.POST,
          "/api/databases",
          Some(ka),
          Some(Json.obj("name" -> s.asJson, "slug" -> s.asJson, "visibility" -> vis.asJson))
        )
          .map(r => assertEquals(r._1, Status.Created))
      )
      // 管理者でない人は作れない
      _ <-
        call(e, Method.POST, "/api/databases", Some(kv), Some(Json.obj("name" -> "x".asJson, "slug" -> slug().asJson)))
          .map(r => assertEquals(r._1, Status.Forbidden))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$lim/settings",
        Some(ka),
        Some(Json.obj("access" ->
          Json.arr(Json.obj("kind" -> "user".asJson, "principal" -> v.id.toString.asJson, "role" -> "viewer".asJson))))
      ).map(r => assertEquals(r._1, Status.Ok, r._2.noSpaces))
      guest <- call(
        e,
        Method.GET,
        "/api/databases",
        None
      ).map(_._2.asArray.get.map(_.hcursor.get[String]("slug").toOption.get))
      _ = assert(guest.contains(pub) && !guest.contains(inner) && !guest.contains(lim), guest)
      seen <- call(
        e,
        Method.GET,
        "/api/databases",
        Some(kv)
      ).map(_._2.asArray.get.map(_.hcursor.get[String]("slug").toOption.get))
      _ = assert(seen.contains(pub) && seen.contains(inner) && seen.contains(lim))
      _ <- call(e, Method.GET, s"/api/databases/$lim/search", Some(ko)).map(r => assertEquals(r._1, Status.NotFound))
      _ <- call(e, Method.GET, s"/api/databases/$inner/search", None).map(r => assertEquals(r._1, Status.NotFound))
      // 見る人は QA を書けない・設定を読めない
      _ <- call(
        e,
        Method.POST,
        s"/api/databases/$lim/entries",
        Some(kv),
        Some(Json.obj("questions" -> List("q").asJson, "answer" -> "a".asJson))
      )
        .map(r => assertEquals(r._1, Status.Forbidden))
      _ <- call(e, Method.GET, s"/api/databases/$lim/settings", Some(kv)).map(r => assertEquals(r._1, Status.Forbidden))
      _ <- List(pub, inner, lim).traverse_(s => call(e, Method.DELETE, s"/api/databases/$s", Some(ka)))
    } yield ()
  }

  withDb("QA: 編集者が作る → ゲストが探す（下書きとメモは見えない）→ 変更の履歴 → 書き出し・取り込み") { xa =>
    val e = env(xa)
    val s = slug()
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes)
      ed <- newUser(e.users, "編集者"); ke <- key(e, ed)
      _ <- call(
        e,
        Method.POST,
        "/api/databases",
        Some(ka),
        Some(Json.obj("name" -> "FAQ".asJson, "slug" -> s.asJson, "visibility" -> "public".asJson))
      )
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$s/settings",
        Some(ka),
        Some(Json.obj("access" ->
          Json.arr(Json.obj("kind" -> "user".asJson, "principal" -> ed.id.toString.asJson, "role" -> "editor".asJson))))
      )
      cat <- call(e, Method.POST, s"/api/databases/$s/categories", Some(ke), Some(Json.obj("name" -> "経費".asJson)))
        .map(_._2.hcursor.get[UUID]("id").toOption.get)
      made <- call(
        e,
        Method.POST,
        s"/api/databases/$s/entries",
        Some(ke),
        Some(Json.obj(
          "questions" -> List("交通費の精算方法は？", "  ", "電車代").asJson,
          "answer" -> "月末までに申請してください".asJson,
          "internalNote" -> "経理の担当は田中".asJson,
          "categoryId" -> cat.asJson
        ))
      )
      _ = assertEquals(made._1, Status.Created, made._2.noSpaces)
      id = made._2.hcursor.get[UUID]("id").toOption.get
      _ = assertEquals(made._2.hcursor.get[List[String]]("questions"), Right(List("交通費の精算方法は？", "電車代")))
      _ <- call(
        e,
        Method.POST,
        s"/api/databases/$s/entries",
        Some(ke),
        Some(Json.obj("questions" -> List("下書き").asJson, "answer" -> "x".asJson, "status" -> "draft".asJson))
      )
      // 質問がない・分類がほかのもの
      _ <- call(
        e,
        Method.POST,
        s"/api/databases/$s/entries",
        Some(ke),
        Some(Json.obj("questions" -> List(" ").asJson, "answer" -> "x".asJson))
      )
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2102")))
      _ <- call(
        e,
        Method.POST,
        s"/api/databases/$s/entries",
        Some(ke),
        Some(Json.obj(
          "questions" -> List("q").asJson,
          "answer" -> "x".asJson,
          "categoryId" -> UUID.randomUUID().asJson
        ))
      )
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2106")))
      g <-
        call(e, Method.GET, s"/api/databases/$s/search?q=%E3%82%B3%E3%82%A6%E3%83%84%E3%82%A6%E3%83%92", None) // コウツウヒ
      _ = assertEquals(g._1, Status.Ok)
      gr = g._2.as[SearchResultDto].toOption.get
      _ = assertEquals(gr.total, 0) // 漢字とカタカナはそろえない
      g2 <- call(
        e,
        Method.GET,
        s"/api/databases/$s/search?q=%E7%B2%BE%E7%AE%97%E6%96%B9%E6%B3%95",
        None
      ).map(_._2.as[SearchResultDto].toOption.get) // 精算方法
      _ = assertEquals(g2.exact.map(_.id), List(id))
      _ = assertEquals(g2.exact.head.internalNote, None)
      _ = assertEquals(g2.exact.head.updatedBy, None) // ゲストには、最後に変えた人を出さない
      all <- call(e, Method.GET, s"/api/databases/$s/search", None).map(_._2.as[SearchResultDto].toOption.get)
      _ = assertEquals(all.total, 1) // 下書きはゲストに出さない
      cross <- call(e, Method.GET, "/api/search?q=%E7%B2%BE%E7%AE%97%E6%96%B9%E6%B3%95", None)
        .map(_._2.as[List[DatabaseHitsDto]].toOption.get) // まとめて探す（ゲスト. 見られるデータベースだけ）
      _ = assertEquals(cross.find(_.slug == s).map(_.result.exact.map(_.id)), Some(List(id)))
      byEditor <- call(
        e,
        Method.GET,
        s"/api/databases/$s/search?category=$cat",
        Some(ke)
      ).map(_._2.as[SearchResultDto].toOption.get)
      _ = assertEquals(byEditor.exact.map(x => (x.id, x.internalNote)), List((id, Some("経理の担当は田中"))))
      _ = assertEquals(byEditor.exact.head.updatedBy.map(_.name), Some("編集者"))
      _ <- call(
        e,
        Method.PUT,
        s"/api/databases/$s/entries/$id",
        Some(ke),
        Some(Json.obj("questions" -> List("交通費は？").asJson, "answer" -> "翌月5日まで".asJson))
      )
        .map(r => assertEquals(r._1, Status.Ok))
      revs <- call(
        e,
        Method.GET,
        s"/api/databases/$s/entries/$id/revisions",
        Some(ke)
      ).map(_._2.asArray.get.map(_.hcursor.get[String]("action").toOption.get))
      _ = assertEquals(revs.toList, List("update", "create"))
      // ゲストの書き出しは、公開したものだけでメモの列もない
      csv <- e.app.run(Request[IO](
        Method.GET,
        Uri.unsafeFromString(s"/api/databases/$s/export.csv")
      )).flatMap(_.bodyText.compile.string)
      _ = assert(csv.contains("翌月5日まで") && !csv.contains("下書き") && !csv.contains("メモ"), csv)
      xlsx <- e.app.run(Request[IO](
        Method.GET,
        Uri.unsafeFromString(s"/api/databases/$s/export.xlsx")
      ).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, ke))))
      bytes <- xlsx.body.compile.to(Array)
      _ = assertEquals(Xlsx.read(bytes, 100, 200).toOption.get.head.take(3), List("番号", "分類", "質問1"))
      // 取り込み: まず確かめるだけ、誤りがあれば何も変えない
      file = "番号,質問1,回答,タグ1\r\n1,交通費は？,取り込みで変えた,経費\r\n,新しい質問,新しい回答,\r\n"
      dry <- send(e, upload(s"/api/databases/$s/import?dryRun=true", file), Some(ke))
      _ = assertEquals(dry._2.as[ImportResultDto].map(r => (r.created, r.updated, r.dryRun)), Right((1, 1, true)))
      bad <- send(e, upload(s"/api/databases/$s/import", "質問,回答\r\nq,\r\n"), Some(ke))
      _ = assertEquals(bad._2.as[ImportResultDto].map(r => (r.errors.map(_.row), r.dryRun)), Right((List(2), true)))
      done <- send(e, upload(s"/api/databases/$s/import", file), Some(ke))
      _ = assertEquals(done._2.as[ImportResultDto].map(r => (r.created, r.updated, r.dryRun)), Right((1, 1, false)))
      one <- call(e, Method.GET, s"/api/databases/$s/entries/$id", None).map(_._2.as[EntryDto].toOption.get)
      _ = assertEquals((one.answer, one.tags.map(_.name)), ("取り込みで変えた", List("経費")))
      _ <- call(e, Method.DELETE, s"/api/databases/$s", Some(ka))
    } yield ()
  }

  withDb("ドメイン: Host で結び付いたデータベースを返す。重なるドメインは断る") { xa =>
    val e = env(xa)
    val (s1, s2) = (slug(), slug())
    val host = s"$s1.example.com"
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes)
      _ <- List(s1, s2).traverse_(s =>
        call(
          e,
          Method.POST,
          "/api/databases",
          Some(ka),
          Some(Json.obj("name" -> s"名前$s".asJson, "slug" -> s.asJson, "visibility" -> "public".asJson))
        )
      )
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$s1/settings",
        Some(ka),
        Some(Json.obj("domains" -> List(s"${host.toUpperCase}:443").asJson))
      )
        .map(r => assertEquals(r._2.hcursor.get[List[String]]("domains"), Right(List(host))))
      _ <-
        call(e, Method.PATCH, s"/api/databases/$s2/settings", Some(ka), Some(Json.obj("domains" -> List(host).asJson)))
          .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2008")))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$s2/settings",
        Some(ka),
        Some(Json.obj("domains" -> List("not a host").asJson))
      )
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2007")))
      site <-
        send(e, Request[IO](Method.GET, uri"/api/site").putHeaders(org.http4s.headers.Host(host, Some(443))), None)
      _ = assertEquals(site._2.as[SiteDto], Right(SiteDto(Some(s1), Some(s"名前$s1"))))
      none <-
        send(e, Request[IO](Method.GET, uri"/api/site").putHeaders(org.http4s.headers.Host("other.example.com")), None)
      _ = assertEquals(none._2.as[SiteDto], Right(SiteDto(None, None)))
      _ <- List(s1, s2).traverse_(s => call(e, Method.DELETE, s"/api/databases/$s", Some(ka)))
    } yield ()
  }

  withDb("MCP: データベースの一覧・QA の検索と作成。参照専用のキーでは作れない") { xa =>
    val e = env(xa)
    val s = slug()
    def tool(k: String, name: String, args: Json): IO[(Boolean, String)] =
      call(
        e,
        Method.POST,
        "/mcp",
        Some(k),
        Some(Json.obj(
          "jsonrpc" -> "2.0".asJson,
          "id" -> 1.asJson,
          "method" -> "tools/call".asJson,
          "params" -> Json.obj("name" -> name.asJson, "arguments" -> args)
        ))
      ).map { r =>
        val c = r._2.hcursor.downField("result")
        (
          c.get[Boolean]("isError").getOrElse(true),
          c.downField("content").downArray.get[String]("text").getOrElse(r._2.noSpaces)
        )
      }
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes); kr <- key(e, a, List("read"))
      _ <- call(
        e,
        Method.POST,
        "/api/databases",
        Some(ka),
        Some(Json.obj("name" -> "MCP の FAQ".asJson, "slug" -> s.asJson))
      )
      _ <- call(e, Method.POST, s"/api/databases/$s/tags", Some(ka), Some(Json.obj("name" -> "人事".asJson)))
      l <- tool(ka, "list_databases", Json.obj())
      _ = assert(!l._1 && l._2.contains(s"slug=$s"), l._2)
      c <- tool(
        ka,
        "create_qa",
        Json.obj(
          "database" -> s.asJson,
          "questions" -> List("有給の申請は？").asJson,
          "answer" -> "前日までに".asJson,
          "tags" -> List("人事", "ない").asJson
        )
      )
      _ = assert(!c._1 && c._2.contains("Q: 有給の申請は？") && c._2.contains("タグ: 人事"), c._2)
      f <- tool(kr, "search_qa", Json.obj("database" -> s.asJson, "query" -> "ユウキュウ 申請".asJson))
      _ = assert(!f._1 && f._2.contains("（見つかりませんでした）"), f._2)
      f2 <-
        tool(kr, "search_qa", Json.obj("database" -> s.asJson, "query" -> "有給申請".asJson, "tags" -> List("人事").asJson))
      _ = assert(!f2._1 && f2._2.contains("【近い】") && f2._2.contains("A: 前日までに"), f2._2)
      // database を省くと、見られるデータベースをまとめて探す（公開した QA だけ）
      f3 <- tool(kr, "search_qa", Json.obj("query" -> "有給の申請".asJson))
      _ = assert(!f3._1 && f3._2.contains(s"slug=$s") && f3._2.contains("〔一致〕"), f3._2)
      lc <- tool(kr, "list_categories", Json.obj("database" -> s.asJson))
      _ = assert(!lc._1 && lc._2.contains("タグ: ") && lc._2.contains("人事"), lc._2)
      ro <-
        tool(kr, "create_qa", Json.obj("database" -> s.asJson, "questions" -> List("q").asJson, "answer" -> "a".asJson))
      _ = assert(ro._1, ro._2)
      _ <- call(e, Method.DELETE, s"/api/databases/$s", Some(ka))
    } yield ()
  }

  /** IP を持つ要求（回数の制限で数えるため）. */
  private def fromIp(r: Request[IO], addr: String): Request[IO] = {
    import com.comcast.ip4s.*
    r.withAttribute(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        SocketAddress(ipv4"10.0.0.2", port"8080"),
        SocketAddress(IpAddress.fromString(addr).get, port"50000"),
        false
      )
    )
  }

  withDb("ゲストの回数の制限: でたらめな Cookie・Authorization を付けても、ゲストとして数える") { xa =>
    val e = env(xa, cfg.copy(rateLimitSearch = 2))
    val s = slug()
    def search(r: Request[IO] => Request[IO]) =
      e.app.run(fromIp(r(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/databases/$s/search"))), "203.0.113.20"))
        .map(_.status)
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes); k <- key(e, a)
      _ <- call(
        e,
        Method.POST,
        "/api/databases",
        Some(ka),
        Some(Json.obj("name" -> s.asJson, "slug" -> s.asJson, "visibility" -> "public".asJson))
      )
      rs <- List[Request[IO] => Request[IO]](
        identity,
        _.addCookie(cfg.cookieName, "x"),
        _.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, "skokako_bogus")))
      ).traverse(search)
      _ = assertEquals(rs, List(Status.Ok, Status.Ok, Status.TooManyRequests))
      // 認証できた要求は数えない
      logged <- List.fill(3)(search(_.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k))))).sequence
      _ = assert(logged.forall(_ == Status.Ok), logged)
      _ <- call(e, Method.DELETE, s"/api/databases/$s", Some(ka))
    } yield ()
  }

  withDb("システム管理者にも、許されていないデータベースは見えない。管理画面の API で公開範囲を変えると見える") { xa =>
    val e = env(xa)
    val db = slug()
    def access(us: (User, String)*) = Some(Json.obj(
      "visibility" -> "restricted".asJson,
      "access" -> us.map((u, r) =>
        Json.obj("kind" -> "user".asJson, "principal" -> u.id.toString.asJson, "role" -> r.asJson)
      ).asJson
    ))
    def visible(j: Json) = j.asArray.toList.flatten.map(_.hcursor).find(_.get[String]("slug").contains(db))
      .flatMap(_.get[Boolean]("visible").toOption)
    for {
      a <- admin(e, "作った管理者"); ka <- key(e, a, AdminScopes)
      b <- admin(e, "ほかの管理者"); kb <- key(e, b, AdminScopes); kw <- key(e, b)
      u <- newUser(e.users, "一般の人"); ku <- key(e, u)
      (c, _) <- call(
        e,
        Method.POST,
        "/api/databases",
        Some(ka),
        Some(Json.obj("name" -> "人事".asJson, "slug" -> db.asJson))
      )
      _ = assertEquals(c, Status.Created)
      (_, list) <- call(e, Method.GET, "/api/databases", Some(kb))
      _ = assert(!list.asArray.toList.flatten.exists(_.hcursor.get[String]("slug").contains(db)))
      (s1, _) <- call(e, Method.GET, s"/api/databases/$db", Some(kb))
      (s2, _) <- call(e, Method.GET, s"/api/databases/$db/settings", Some(kb))
      _ = assertEquals((s1, s2), (Status.NotFound, Status.NotFound))
      // 管理画面の一覧は、管理者の画面か admin スコープのキーだけ. 変えるのは画面だけ（キーで自分を加えて中身を読めない）
      path = s"/api/admin/databases/$db/access"
      (n1, _) <- call(e, Method.GET, "/api/admin/databases", Some(ku))
      (n2, _) <- call(e, Method.PUT, path, Some(kw), access(b -> "viewer"))
      _ = assertEquals((n1, n2), (Status.Forbidden, Status.Forbidden))
      (_, all) <- call(e, Method.GET, "/api/admin/databases", Some(kb))
      _ = assertEquals(visible(all), Some(false))
      (g, cur) <- call(e, Method.GET, path, Some(kb))
      _ = assertEquals((g, cur.hcursor.downField("access").values.map(_.size)), (Status.Ok, Some(1)))
      (k1, kj) <- call(e, Method.PUT, path, Some(kb), access(a -> "manager", b -> "viewer"))
      _ = assertEquals((k1, kj.hcursor.get[String]("code")), (Status.Forbidden, Right("SKOKAKO-1017")))
      (n3, _) <- web(e, u, Method.PUT, path, access(u -> "viewer"))
      _ = assertEquals(n3, Status.Forbidden)
      (p1, _) <- web(e, b, Method.PUT, path, access(a -> "manager", b -> "viewer"))
      (s3, _) <- call(e, Method.GET, s"/api/databases/$db", Some(kb))
      // 加えた役割どおり（閲覧では設定を変えられない）
      (s4, _) <- call(e, Method.GET, s"/api/databases/$db/settings", Some(kb))
      _ = assertEquals((p1, s3, s4), (Status.Ok, Status.Ok, Status.Forbidden))
      _ <- web(e, b, Method.PUT, path, access(a -> "manager"))
      (s5, _) <- call(e, Method.GET, s"/api/databases/$db", Some(kb))
      (s6, _) <- call(e, Method.GET, s"/api/databases/$db", Some(ka))
    } yield assertEquals((s5, s6), (Status.NotFound, Status.Ok))
  }

  withDb("管理の操作: write のキーでは、データベースの作成・設定の変更・削除ができない。管理者でも、許されていないデータベースは見えない") { xa =>
    val e = env(xa)
    val (mine, other) = (slug(), slug())
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes); kw <- key(e, a)
      o <- newUser(e.users, "作った人")
      _ <- e.users.update(o.id, Some(true), None)
      ko <- key(e, o, AdminScopes)
      _ <- call(e, Method.POST, "/api/databases", Some(ka), Some(Json.obj("name" -> "x".asJson, "slug" -> mine.asJson)))
        .map(r => assertEquals(r._1, Status.Created))
      _ <-
        call(e, Method.POST, "/api/databases", Some(ko), Some(Json.obj("name" -> "y".asJson, "slug" -> other.asJson)))
      _ <-
        call(e, Method.POST, "/api/databases", Some(kw), Some(Json.obj("name" -> "z".asJson, "slug" -> slug().asJson)))
          .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-1024")))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$mine/settings",
        Some(kw),
        Some(Json.obj("visibility" -> "public".asJson))
      ).map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-1024")))
      _ <- call(e, Method.DELETE, s"/api/databases/$mine", Some(kw))
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-1024")))
      // ほかの人が作った限定のデータベースは、システム管理者のどのキーでも見えない
      _ <- call(e, Method.GET, s"/api/databases/$other", Some(kw)).map(r => assertEquals(r._1, Status.NotFound))
      _ <- call(e, Method.GET, s"/api/databases/$other", Some(ka)).map(r => assertEquals(r._1, Status.NotFound))
      // 公開範囲の相手の候補（ユーザー・グループの一覧）は画面からだけ
      _ <- call(e, Method.GET, "/api/users", Some(ka)).map(r => assertEquals(r._1, Status.Forbidden))
      _ <- call(e, Method.GET, "/api/groups", Some(ka)).map(r => assertEquals(r._1, Status.Forbidden))
      _ <- List(mine -> ka, other -> ko).traverse_((s, k) => call(e, Method.DELETE, s"/api/databases/$s", Some(k)))
    } yield ()
  }

  withDb("取り込み: 編集者でなければ、ファイルを読む前に断る。下書きにだけ使う分類・タグはゲストに見せない") { xa =>
    val e = env(xa)
    val s = slug()
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes)
      v <- newUser(e.users, "見る人"); kv <- key(e, v)
      _ <- call(
        e,
        Method.POST,
        "/api/databases",
        Some(ka),
        Some(Json.obj("name" -> s.asJson, "slug" -> s.asJson, "visibility" -> "public".asJson))
      )
      // 読めないファイルでも、まず権限で断る（400 ではなく 403）
      _ <- send(e, upload(s"/api/databases/$s/import", "PK\u0003\u0004broken"), Some(kv))
        .map(r => assertEquals(r._1, Status.Forbidden))
      _ <- send(e, upload(s"/api/databases/no-such-db/import", "x"), Some(kv)).map(r =>
        assertEquals(r._1, Status.NotFound)
      )
      _ <- send(e, upload(s"/api/databases/$s/import", "PK\u0003\u0004broken"), Some(ka))
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-3001")))
      _ <- send(e, upload(s"/api/databases/$s/import", "質問,回答,状態,分類,タグ\r\n秘密,まだ,下書き,未発表,社外秘\r\n"), Some(ka))
        .map(r => assertEquals(r._1, Status.Ok, r._2.noSpaces))
      cats <- call(e, Method.GET, s"/api/databases/$s/categories", None).map(_._2.asArray.get.size)
      tags <- call(e, Method.GET, s"/api/databases/$s/tags", None).map(_._2.asArray.get.size)
      _ = assertEquals((cats, tags), (0, 0))
      edCats <- call(e, Method.GET, s"/api/databases/$s/categories", Some(ka)).map(_._2.asArray.get.size)
      _ = assertEquals(edCats, 1)
      _ <- call(e, Method.DELETE, s"/api/databases/$s", Some(ka))
    } yield ()
  }

  withDb("ドメイン: 本来のホストは結び付けられない。見られないデータベースは slug も出さない") { xa =>
    val e = env(xa)
    val s = slug()
    val host = s"$s.example.com"
    for {
      a <- admin(e, "管理者"); ka <- key(e, a, AdminScopes)
      _ <- call(e, Method.POST, "/api/databases", Some(ka), Some(Json.obj("name" -> s.asJson, "slug" -> s.asJson)))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$s/settings",
        Some(ka),
        Some(Json.obj("domains" -> List("skokako.example.com").asJson))
      ).map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2007")))
      _ <- call(
        e,
        Method.PATCH,
        s"/api/databases/$s/settings",
        Some(ka),
        Some(Json.obj("domains" -> List("localhost").asJson))
      )
        .map(r => assertEquals(r._2.hcursor.get[String]("code"), Right("SKOKAKO-2007")))
      _ <-
        call(e, Method.PATCH, s"/api/databases/$s/settings", Some(ka), Some(Json.obj("domains" -> List(host).asJson)))
          .map(r => assertEquals(r._1, Status.Ok))
      site <- send(e, Request[IO](Method.GET, uri"/api/site").putHeaders(org.http4s.headers.Host(host)), None)
      _ = assertEquals(site._2.as[SiteDto], Right(SiteDto(None, None)))
      // 信じるプロキシから来ていない X-Forwarded-Host は使わない
      fwd <- send(e, Request[IO](Method.GET, uri"/api/site").putHeaders("X-Forwarded-Host" -> host), Some(ka))
      _ = assertEquals(fwd._2.as[SiteDto], Right(SiteDto(None, None)))
      _ <- call(e, Method.DELETE, s"/api/databases/$s", Some(ka))
    } yield ()
  }

  withDb("セッション: 持った項目（前の版の ID トークンも）からアプリの一覧を読み、ログアウトで消す") { xa =>
    val e = env(xa)
    val sess = new SessionAuth(e.users, cfg)
    val b64 = java.util.Base64.getUrlEncoder.withoutPadding()
    val claims = Json.obj(
      "iss" -> "https://idp.test".asJson,
      "aud" -> "skokako".asJson,
      "sub" -> "u-1".asJson,
      "email" -> "a@example.com".asJson,
      "sbirds_apps" -> Json.obj("stui" -> "チャット".asJson)
    )
    val jwt = b64.encodeToString("{}".getBytes) + "." + b64.encodeToString(claims.noSpaces.getBytes("UTF-8")) + ".c2ln"
    def req(token: String) = Request[IO](Method.GET, uri"/api/me").addCookie(cfg.cookieName, token)
    for {
      u <- newUser(e.users, "セッションの人")
      (now, old) = (Crypto.randomToken(), Crypto.randomToken())
      stored = sbirds.auth.LoginResult(sbirds.auth.Identity("u-1", None, "u", Nil), jwt).sessionClaims
      _ <- e.users.createSession(Crypto.sha256(now), u.id, java.time.Instant.now().plusSeconds(60), Some(stored))
      _ <- e.users.createSession(Crypto.sha256(old), u.id, java.time.Instant.now().plusSeconds(60), Some(jwt))
      kept <- e.users.sessionClaims(Crypto.sha256(now))
      n1 <- sess.appNames(req(now))
      n2 <- sess.appNames(req(old))
      _ <- sess.revoke(req(now))
      gone <- e.users.sessionAlive(Crypto.sha256(now), java.time.Instant.now())
    } yield {
      // 要る項目だけ（メールアドレス・署名は持たない）
      assertEquals(
        kept.flatMap(io.circe.parser.parse(_).toOption).flatMap(_.asObject).map(_.keys.toSet),
        Some(Set("iss", "aud", "sub", "sbirds_apps"))
      )
      assertEquals(n1.get("stui"), Some("チャット"))
      assertEquals(n1.get(sbirds.auth.AppNames.SsoSubject), Some("u-1"))
      assertEquals(n2.get("stui"), Some("チャット"))
      assert(!gone)
    }
  }
}
