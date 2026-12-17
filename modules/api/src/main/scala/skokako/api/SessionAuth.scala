package skokako.api

import cats.effect.*
import org.http4s.*
import sbirds.auth.{Crypto, McpAccessTokens, McpGrant}
import sbirds.http.{SessionAuthBase, SessionCookie}
import skokako.auth.ApiKeys
import skokako.core.*
import skokako.db.*

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * 認証: Cookie のセッション、`Authorization: Bearer <APIキー>`、または sruru が MCP 用に出したアクセストークン（JWT）。
 * mcpTokens を渡すと、Claude Code などが OAuth で受け取ったトークンで MCP（とツールが呼ぶ REST）を使える。
 */
final class SessionAuth(users: UserStore, cfg: ApiConfig, mcp: Option[McpAccessTokens] = None)
  extends SessionAuthBase[AuthSession](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike
  ) {

  private def isAdmin(u: User, gs: List[Group]) = u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name))

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[AuthSession]] =
    users.findKey(hash, now).map(_.map { (u, gs, kid, scopes, x) =>
      val mcp = SessionAuthBase.mcp(req, "X-Skokako-Mcp")
      AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet, x, mcp))
    })

  override protected def mcpTokens: Option[McpAccessTokens] = mcp

  /**
   * MCP のアクセストークンの持ち主: sub の利用者（一度 skokako にログインした人. 無効・IdP で止めた人は除く）。
   * APIキーと同じ扱い（MCP 経由・スコープは read〈:write があれば write も〉. admin は付けない）。
   * キーの ID はクライアントごとに決まった値（クライアントの ID から作る）。
   */
  override protected def findOAuth(g: McpGrant, req: Request[IO]): IO[Option[AuthSession]] =
    users.usableBySub(g.sub).map(_.map { (u, gs) =>
      val scopes = Set(Scope.Read) ++ Option.when(g.canWrite)(Scope.Write)
      val kid = UUID.nameUUIDFromBytes(("oauth:" + g.clientId).getBytes(StandardCharsets.UTF_8))
      AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes, mcp = true))
    })

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] =
    users.findSession(hash, now).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** 認証がまだ有効か（ログアウト・ユーザーの無効化・キーの失効の後は false）。開いたままの SSE の確認用で、ユーザー・グループは読まない。 */
  def alive(req: Request[IO]): IO[Boolean] =
    bearer(req) match {
      case Some(token) => users.keyAlive(Crypto.sha256(token), Instant.now())
      case None =>
        cookie.hash(req).fold(IO.pure(false))(hash => users.sessionAlive(hash, Instant.now()))
    }

  /** セッションを発行する. claims は OIDC でログインしたときの LoginResult.sessionClaims（アプリの一覧・アカウントの確かめに要る項目だけ）. */
  def issue(user: User, claims: Option[String] = None): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, expires, claims))
}
