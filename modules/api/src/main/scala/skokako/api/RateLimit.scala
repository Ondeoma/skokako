package skokako.api

import cats.effect.*
import org.http4s.*
import sbirds.http.{Errors, RateLimit}
import sbirds.shared.AppError
import skokako.core.ErrorCode

import scala.concurrent.duration.FiniteDuration

/**
 * ゲスト（認証できなかった要求）の、IP ごとの回数の制限. 公開した QA の吸い出しと、重い検索・書き出しの撃ち込みを抑える.
 * 認証を確かめた後（QaRoutes・SheetRoutes の viewer の None の枝）で数えるので、でたらめな Cookie・Authorization を付けても外れない.
 * 共通の数え方（/auth/…・/oauth/… など）は sbirds-lib の RateLimit.standard（Main で掛ける）.
 *  - heavy（検索・まとめて探す・書き出し）: RATE_LIMIT_SEARCH（既定 60）.
 *  - それ以外（一覧・QA・分類・タグ・ドメイン）: RATE_LIMIT_PUBLIC（既定 120）.
 */
final class GuestLimit(cfg: ApiConfig, clock: IO[FiniteDuration] = IO.realTime) {

  private val heavy = RateLimit.counter(cfg.rateLimit.perNode(cfg.rateLimitSearch), clock)
  private val light = RateLimit.counter(cfg.rateLimit.perNode(cfg.rateLimit.publicPerMinute), clock)

  def apply(req: Request[IO], isHeavy: Boolean)(f: => IO[Response[IO]]): IO[Response[IO]] =
    (if isHeavy then heavy else light).zip(RateLimit.clientKey(req, cfg.rateLimit.trustedProxies)) match {
      case None => f
      case Some((counter, key)) => counter.hit(key).flatMap {
          case None => f
          case Some(wait) =>
            Errors.respond(AppError(ErrorCode.TooManyRequests, None)).map(_.putHeaders("Retry-After" -> wait.toString))
        }
    }
}
