package skokako.api

import cats.effect.*
import org.http4s.*
import sbirds.http.RateLimit.Path
import sbirds.http.RateLimitConfig
import skokako.core.ErrorCode

import scala.concurrent.duration.FiniteDuration

/**
 * skokako の回数の制限（どの要求をどのカウンタで数えるか）.
 * 共通の数え方（/auth/…・/oauth/authorize は auth、/oauth/token・/oauth/revoke・/api/public/… は public の枠）は
 * sbirds-lib の RateLimit.standard. ここでは、skokako だけの違いを決める.
 * ログインしていない人（Cookie も API キーもない）の検索は、search（RATE_LIMIT_SEARCH）で数える（公開した QA の吸い出しを抑える）.
 */
object RateLimits {

  private def anonymous(req: Request[IO], cookieName: String): Boolean =
    req.headers.get[org.http4s.headers.Authorization].isEmpty && !req.cookies.exists(_.name == cookieName)

  def apply(routes: HttpRoutes[IO],
            cfg: RateLimitConfig,
            searchPerMinute: Int,
            cookieName: String,
            clock: IO[FiniteDuration] = IO.realTime): HttpRoutes[IO] =
    sbirds.http.RateLimit.standard(routes, cfg, ErrorCode.TooManyRequests, clock) { b =>
      val search = b.counter(searchPerMinute)
      {
        case req @ Path("api" :: "databases" :: _ :: ("search" | "export.csv" | "export.xlsx") :: Nil)
            if anonymous(req, cookieName) => search
        case req @ Path("api" :: "search" :: Nil) if anonymous(req, cookieName) => search
      }
    }
}
