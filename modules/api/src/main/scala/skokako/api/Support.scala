package skokako.api

import cats.effect.*
import sbirds.http.RateLimitConfig
import sbirds.shared.AppError

import scala.concurrent.duration.*

final case class ApiConfig(adminGroups: Set[String],
                           cookieSecure: Boolean,
                           publicUrl: String,
                           sessionTtl: FiniteDuration = 14.days,
                           cookieName: String = "skokako_session",
                           devLogin: Boolean = false,
                           timezone: String = "Asia/Tokyo",
                           version: String = "0.1.0",
                           oauthClients: List[OAuthClient] = Nil,
                           rateLimit: RateLimitConfig = RateLimitConfig(),
                           /** ゲスト（認証できなかった要求）の検索・書き出しの、IP ごとの1分あたりの回数（0 なら制限しない）。 */
                           rateLimitSearch: Int = 60) {

  /** 本来の URL（PUBLIC_URL）のホスト（小文字）. */
  def publicHost: Option[String] =
    scala.util.Try(java.net.URI.create(publicUrl).getHost).toOption.flatMap(Option(_)).map(_.toLowerCase)

  /** 開発中（DEV_LOGIN）だけ、画面の開発サーバー（http://localhost:…・http://127.0.0.1:…）も自分のサイトとして扱う。 */
  def devOrigin(url: String): Boolean = devLogin &&
    (url.startsWith("http://localhost:") || url.startsWith("http://127.0.0.1:"))
}

/** 認可を求める外部のサービス（OAUTH_CLIENTS で登録する。skiwi など）。redirectUri は完全一致で照合する。scopes は許すスコープ（read・write）。 */
type OAuthClient = sbirds.oauth.OAuthClient
val OAuthClient = sbirds.oauth.OAuthClient

type Res[A] = IO[Either[AppError, A]]
