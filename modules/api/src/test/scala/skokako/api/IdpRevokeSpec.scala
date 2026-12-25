package skokako.api

import cats.effect.*
import cats.syntax.all.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import sbirds.devidp.FakeIdp
import sbirds.http.UserEventRoutes
import skokako.auth.ApiKeys
import skokako.core.User
import skokako.db.*

import java.time.Instant
import java.util.UUID

/** IdP（sruru）で使えなくなった人を止める（IdpUserEvents・/auth/user-events）. DB が要る. */
class IdpRevokeSpec extends DbSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "https://skokako.example.com")

  private final case class Env(app: HttpApp[IO], users: UserStore, sess: SessionAuth)

  private def env(xa: doobie.Transactor[IO]): Env = {
    val users = new UserStore(xa)
    val activity = new ActivityStore(xa)
    val sess = new SessionAuth(users, cfg)
    val svc = new QaService(new QaStore(xa), activity, cfg)
    val rest = new UserRoutes(users, activity, sbirds.auth.IdpDirectory.none, sess, svc.canPickPrincipals).routes
    Env((rest <+> new McpRoutes(rest, sess, cfg.publicUrl).routes).orNotFound, users, sess)
  }

  /** 利用者と、その人の画面のセッション（Cookie の値）・APIキー・兄弟のサービスに出した連携のトークン. */
  private def person(e: Env, xa: doobie.Transactor[IO]): IO[(User, String, String, String)] =
    for {
      u <- newUser(e.users, "外す人")
      c <- e.sess.issue(u)
      (key, prefix) = ApiKeys.generate()
      _ <- e.users.createKey(u.id, "鍵", prefix, Crypto.sha256(key), List("read", "write"), None)
      (oauth, oprefix) = ApiKeys.generate()
      _ <- new sbirds.oauth.OAuthKeyStore(xa)
        .replaceKey(u.id, "stui", "stui 連携", oprefix, Crypto.sha256(oauth), List("read", "write"))
    } yield (u, c.content, key, oauth)

  private def me(e: Env, cookie: Option[String] = None, key: Option[String] = None): IO[Status] = {
    val r0 = Request[IO](Method.GET, Uri.unsafeFromString("/api/me"))
    val r1 = cookie.fold(r0)(c => r0.addCookie(cfg.cookieName, c))
    e.app.run(key.fold(r1)(k => r1.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k))))).map(_.status)
  }

  private def mcp(e: Env, key: String): IO[Status] =
    e.app.run(Request[IO](Method.POST, Uri.unsafeFromString("/mcp"))
      .withEntity(Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 1.asJson, "method" -> "tools/list".asJson))
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, key)))).map(_.status)

  withDb("revoked でセッションが消え、APIキー・連携のトークン・MCP・開いたままの SSE も断る. restored で戻り、ログインでも戻る") { xa =>
    val e = env(xa)
    val h = new IdpUserEvents(e.users)
    for {
      p <- person(e, xa)
      (u, cookie, key, oauth) = p
      s0 <- me(e, cookie = Some(cookie))
      _ = assertEquals(s0, Status.Ok)
      _ <- h.revoked(u.sub, "access_removed")
      _ <- h.revoked(u.sub, "disabled") // 何度呼ばれても同じ（最初の時刻を残し、理由は新しいもの）
      row <- sql"select idp_revoked_at is not null, idp_revoked_reason from app_user where id = ${u.id}"
        .query[(Boolean, Option[String])].unique.transact(xa)
      _ = assertEquals(row, (true, Some("disabled")))
      n <- sql"select count(*) from session where user_id = ${u.id}".query[Long].unique.transact(xa)
      _ = assertEquals(n, 0L)
      s1 <- me(e, cookie = Some(cookie))
      s2 <- me(e, key = Some(key))
      s3 <- me(e, key = Some(oauth))
      s4 <- mcp(e, key)
      _ = assertEquals(List(s1, s2, s3, s4), List.fill(4)(Status.Unauthorized))
      alive <- e.users.keyAlive(Crypto.sha256(oauth), Instant.now())
      _ = assert(!alive)
      // 管理画面の一覧で分かり、編集できる人の候補には出ない
      all <- e.users.list(u.email, includeDisabled = true)
      _ = assertEquals(all.find(_.id == u.id).map(x => (x.disabled, x.idpRevoked)), Some((false, true)))
      cands <- e.users.list(u.email, includeDisabled = false)
      _ = assert(!cands.exists(_.id == u.id))
      // 戻す: トークンは消していないので、そのまま使える
      _ <- h.restored(u.sub)
      _ <- h.restored(u.sub)
      r1 <- me(e, key = Some(key))
      r2 <- me(e, key = Some(oauth))
      _ = assertEquals(List(r1, r2), List(Status.Ok, Status.Ok))
      // ログインできたら戻る
      _ <- h.revoked(u.sub, "consent_revoked")
      _ <- e.users.upsert(u.sub, u.name, u.email, None)
      r3 <- me(e, key = Some(key))
      _ = assertEquals(r3, Status.Ok)
      // 知らない sub は何もしない
      _ <- h.revoked(s"nobody-${UUID.randomUUID()}", "deleted")
      _ <- h.restored(s"nobody-${UUID.randomUUID()}")
    } yield ()
  }

  withDb("restored は管理者が付けた disabled を外さない") { xa =>
    val e = env(xa)
    val h = new IdpUserEvents(e.users)
    for {
      p <- person(e, xa)
      (u, _, key, _) = p
      _ <- e.users.update(u.id, None, Some(true))
      _ <- h.revoked(u.sub, "disabled")
      _ <- h.restored(u.sub)
      x <- e.users.find(u.id)
      _ = assertEquals(x.map(_.disabled), Some(true))
      s <- me(e, key = Some(key))
      _ = assertEquals(s, Status.Unauthorized)
      subs <- e.users.oidcSubs
      _ = assert(subs.contains(u.sub))
    } yield ()
  }

  withDb("/auth/user-events: 署名の合う知らせで止め・戻す. 偽の JWT は 401") { xa =>
    val e = env(xa)
    val h = new IdpUserEvents(e.users)
    for {
      oidc <- FakeIdp.oidc
      app = UserEventRoutes(oidc, h).orNotFound
      p <- person(e, xa)
      (u, _, key, _) = p
      fake <- app.run(FakeIdp.post(FakeIdp.revoked(u.sub, forged = true)))
      _ = assertEquals(fake.status, Status.Unauthorized)
      s0 <- me(e, key = Some(key))
      _ = assertEquals(s0, Status.Ok)
      ok <- app.run(FakeIdp.post(FakeIdp.revoked(u.sub, "deleted")))
      _ = assertEquals(ok.status, Status.NoContent)
      s1 <- me(e, key = Some(key))
      _ = assertEquals(s1, Status.Unauthorized)
      back <- app.run(FakeIdp.post(FakeIdp.updated(u.sub)))
      _ = assertEquals(back.status, Status.NoContent)
      s2 <- me(e, key = Some(key))
      _ = assertEquals(s2, Status.Ok)
    } yield ()
  }

  withDb("値の変更の知らせで、名前・メールアドレス・画像をログインを待たずに合わせる") { xa =>
    val users = new UserStore(xa)
    newUser(users, "名前を変える人").flatMap(u => sbirds.testkit.IdpUpdatedCheck(xa, new IdpUserEvents(users), u.sub))
  }
}
