package skokako.api

import cats.effect.*
import org.http4s.*
import skokako.core.*
import sbirds.http.RouteHelpers

/**
 * *Routes に共通の補助（エラー応答・認証）。本文・クエリ・パスの UUID・302 は sbirds.http.RouteHelpers。
 */
trait RouteSupport extends RouteHelpers {
  protected def sessions: SessionAuth

  protected def bodyInvalid: sbirds.shared.ErrorCode = ErrorCode.RequestBodyInvalid

  /** ログインしていなければ 401。更新系の要求を read スコープのキーで送ったら 403。 */
  protected def authed(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessions.fromRequest(req).flatMap {
      case None => err(ErrorCode.NotLoggedIn)
      case Some(s) =>
        // 操作したユーザーを、トレース（スパンの属性）とこの中のログに載せる
        withUser(s.user.id, s.user.name) {
          if !s.canWrite && !Guards.SafeMethods.contains(req.method) then
            err(ErrorCode.ApiKeyNeedsWrite)
          else f(s)
        }
    }

  /** システム管理者のみ（APIキーは admin スコープが必要）。 */
  protected def admin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  /** データベースの管理の操作（作成・削除・設定の変更）. Cookie のセッションか admin スコープのキーだけ（AuthSession.canManageDatabases）。 */
  protected def manage(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.canManageDatabases then f(s) else err(ErrorCode.ManageNeedsSession))

  /** Cookie のセッションのみ（APIキーの発行など）。 */
  protected def sessionOnly(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.isSession then f(s) else err(ErrorCode.SessionOnly))

  /** 画面のセッションのシステム管理者だけ（見えないものの公開範囲を変える. キーが漏れても、自分を加えて中身を読めないようにする）. */
  protected def sessionAdmin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessionOnly(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  protected def urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

  /** 同じサイトの中のパスか（ログイン・連携の後に戻る先）。 */
  protected def localPath(p: String): Boolean = sbirds.shared.SafePath.isLocal(p)
}

/** ゲストにも開く経路を持つ Routes（認証できなかった要求は、ゲストとして IP ごとに数える）. */
trait GuestRoutes extends RouteSupport {
  protected def guests: GuestLimit

  /** ログインしていてもいなくてもよい経路. heavy は重い経路（検索・書き出し）. */
  protected def viewer(req: Request[IO], heavy: Boolean = false)(f: Option[AuthSession] => IO[Response[IO]])
    : IO[Response[IO]] =
    sessions.fromRequest(req).flatMap {
      case None => guests(req, heavy)(f(None))
      case who => f(who)
    }
}
