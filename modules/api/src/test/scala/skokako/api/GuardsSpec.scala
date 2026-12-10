package skokako.api

import sbirds.http.{RateLimit, RateLimitConfig}
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/** 共通の守り（セキュリティのヘッダー・CSRF）と、IP ごとの回数の制限。DB は使わない。 */
class GuardsSpec extends CatsEffectSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = true, "https://skokako.example.com")
  private val ok = HttpRoutes.of[IO] { case _ => Ok("ok") }

  private def header(r: Response[IO], k: String): Option[String] = r.headers.get(CIString(k)).map(_.head.value)

  test("ヘッダー: ふつうの画面は iframe を禁じ、QA の画面の埋め込み（/d/…?embed=1）だけ許す") {
    val app = Guards(ok, cfg).orNotFound
    for {
      top <- app.run(Request[IO](Method.GET, uri"/d/faq"))
      fill <- app.run(Request[IO](Method.GET, uri"/d/faq?embed=1"))
      api <- app.run(Request[IO](Method.GET, uri"/api/databases/faq/search?embed=1"))
      settings <- app.run(Request[IO](Method.GET, uri"/d/faq/settings?embed=1"))
    } yield {
      assertEquals(header(settings, "X-Frame-Options"), Some("DENY"))
      assertEquals(header(top, "X-Frame-Options"), Some("DENY"))
      assert(header(top, "Content-Security-Policy").exists(_.contains("frame-ancestors 'none'")))
      assertEquals(header(fill, "X-Frame-Options"), None)
      assert(header(fill, "Content-Security-Policy").exists(_.contains("frame-ancestors *")))
      assertEquals(header(api, "X-Frame-Options"), Some("DENY"))
      assertEquals(header(top, "Strict-Transport-Security"), Some("max-age=31536000"))
    }
  }

  test("CSRF: Cookie のセッションで、別のサイトからの更新の要求は断る") {
    val app = Guards(ok, cfg).orNotFound
    def post(origin: String) =
      Request[IO](Method.POST, uri"/api/databases").addCookie(cfg.cookieName, "x").putHeaders("Origin" -> origin)
    for {
      evil <- app.run(post("https://evil.example"))
      same <- app.run(post("https://skokako.example.com"))
      nul <- app.run(post("null"))
    } yield {
      assertEquals(evil.status, Status.Forbidden)
      assertEquals(same.status, Status.Ok)
      assertEquals(nul.status, Status.Forbidden)
    }
  }

  private def from(ip: String, method: Method, path: Uri, xff: Option[String] = None): Request[IO] = {
    val r = Request[IO](method, path).withAttribute(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        SocketAddress(ipv4"10.0.0.2", port"8080"),
        SocketAddress(IpAddress.fromString(ip).get, port"50000"),
        false
      )
    )
    xff.fold(r)(v => r.putHeaders("X-Forwarded-For" -> v))
  }

  test("回数の制限: ゲストの検索・書き出しは、IP ごとに1分あたりの上限まで。ほかのゲストの入口は public の枠") {
    val clock = IO.pure(10.minutes)
    val limit =
      new GuestLimit(cfg.copy(rateLimit = RateLimitConfig(publicPerMinute = 4), rateLimitSearch = 3), clock)
    def run(ip: String, heavy: Boolean) = limit(from(ip, Method.GET, uri"/api/databases/faq/search"), heavy)(Ok("ok"))
    for {
      rs <- List.fill(4)(run("203.0.113.5", heavy = true)).sequence
      other <- run("203.0.113.6", heavy = true)
      light <- List.fill(5)(run("203.0.113.5", heavy = false)).sequence
    } yield {
      assertEquals(rs.map(_.status), List(Status.Ok, Status.Ok, Status.Ok, Status.TooManyRequests))
      assert(header(rs.last, "Retry-After").isDefined)
      assertEquals(other.status, Status.Ok) // 別の IP は別に数える
      assertEquals(light.map(_.status).count(_ == Status.TooManyRequests), 1) // 軽い入口は別の枠
    }
  }

  test("回数の制限: 共通の枠（ログイン）") {
    val clock = IO.pure(10.minutes)
    val app =
      RateLimit.standard(ok, RateLimitConfig(authPerMinute = 2), skokako.core.ErrorCode.TooManyRequests, clock)()
        .orNotFound
    List.fill(3)(app.run(from("203.0.113.7", Method.GET, uri"/auth/login"))).sequence.map(login =>
      assertEquals(login.map(_.status), List(Status.Ok, Status.Ok, Status.TooManyRequests))
    )
  }

  test("本文の上限: 取り込みのファイルだけ 20MB まで、ほかは 2MB まで") {
    val app = Guards(ok, cfg.copy(publicUrl = "http://skokako.example.com")).orNotFound
    val big = Array.fill[Byte](3 * 1024 * 1024)(1)
    def post(u: Uri) = Request[IO](Method.POST, u).withEntity(big)
    for {
      imp <- app.run(post(uri"/api/databases/faq/import"))
      other <- app.run(post(uri"/api/databases/faq/entries"))
    } yield {
      assertEquals(imp.status, Status.Ok)
      assertEquals(other.status, Status.PayloadTooLarge)
    }
  }

  test("回数の制限: X-Forwarded-For は、信じるプロキシから来たときだけ使う") {
    val proxy = RateLimit.proxy("10.0.0.0/8").toList
    val req = (ip: String, xff: String) => from(ip, Method.GET, uri"/auth/login", Some(xff))
    // プロキシ経由なら、その左の IP（本当の相手）で数える
    assertEquals(RateLimit.clientKey(req("10.1.1.1", "198.51.100.9, 10.2.2.2"), proxy), Some("198.51.100.9"))
    // 直接つないできた相手が勝手に書いた X-Forwarded-For は使わない
    assertEquals(RateLimit.clientKey(req("203.0.113.5", "198.51.100.9"), proxy), Some("203.0.113.5"))
  }

  test("画面の CSP: index.html のインラインのスクリプトはハッシュで許し、RUM のオリジンを足す。QA の画面だけ埋め込める") {
    val html =
      "<html><head><script>var t = 1</script><script type=\"module\" src=\"/assets/a.js\"></script></head></html>"
    val hash = java.util.Base64.getEncoder.encodeToString(
      java.security.MessageDigest.getInstance("SHA-256").digest("var t = 1".getBytes("UTF-8"))
    )
    val page = Guards.pageCsp(html, embed = false, Some("https://rum.example.com"))
    val embed = Guards.pageCsp(html, embed = true, None)
    assert(page.contains(s"script-src 'self' 'sha256-$hash' https://rum.example.com;"), page)
    assert(page.contains("connect-src 'self' https://rum.example.com;"), page)
    assert(page.contains("frame-ancestors 'none'") && !page.contains("unsafe-eval"), page)
    assert(embed.contains("frame-ancestors *") && embed.contains(s"script-src 'self' 'sha256-$hash';"), embed)
    // ヘッダーのロゴは IdP のオリジンから（http の開発環境でも出す）
    val dev = Guards.pageCsp(html, embed = false, None, Some("http://localhost:8080/realms/x"))
    assert(dev.contains("img-src 'self' data: blob: https: http://localhost:8080;"), dev)
    assert(Guards.embeddable(Request[IO](Method.GET, uri"/d/faq?embed=1")) &&
      !Guards.embeddable(Request[IO](Method.GET, uri"/d/faq")) &&
      !Guards.embeddable(Request[IO](Method.GET, uri"/d/faq/settings?embed=1")) &&
      !Guards.embeddable(Request[IO](Method.GET, uri"/d/faq/qa/x?embed=1")) &&
      !Guards.embeddable(Request[IO](Method.GET, uri"/settings?embed=1")))
  }

  test("開発用のオリジン（localhost の開発サーバー）は DEV_LOGIN のときだけ自分のサイトとして扱う") {
    assert(cfg.copy(devLogin = true).devOrigin("http://localhost:5211/settings"))
    assert(!cfg.devOrigin("http://localhost:5211/settings"))
    assert(!cfg.copy(devLogin = true).devOrigin("http://localhost.evil.example/"))
  }
}
