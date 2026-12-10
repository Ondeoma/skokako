package skokako.api

import cats.data.Kleisli
import cats.effect.*
import org.http4s.*
import sbirds.http.{BodyLimit, Csrf, Errors, SecurityHeaders, Spa}
import sbirds.shared.AppError
import skokako.core.ErrorCode

/**
 * すべての要求に共通の守り:
 *  - 本文の大きさの上限（2MB. 取り込みのファイルは 20MB）。大きすぎる本文でメモリを使い切らせない。
 *  - セキュリティのヘッダー（iframe の禁止（QA の画面の埋め込みは除く）・nosniff・Referrer・https なら HSTS）。
 *  - Cookie のセッションで状態を変える要求は、別のサイト（Origin が違う）からなら断る（同じ登録ドメインの別のサービスからの CSRF も防ぐ）。
 */
object Guards {

  private val JsonLimit: Long = 2L * 1024 * 1024

  /** 取り込むファイル（Excel・CSV）の上限. */
  val ImportLimit: Long = 20L * 1024 * 1024

  private def isImport(req: Request[IO]): Boolean = req.method == Method.POST &&
    req.pathInfo.segments.lastOption.exists(_.decoded() == "import")

  /** 状態を変えない要求のメソッド（CSRF の確認・参照専用のキーの確認で使う）。 */
  val SafeMethods: Set[Method] = Set(Method.GET, Method.HEAD, Method.OPTIONS)

  /**
   * QA を探す画面（/d/{slug}?embed=1）だけは、ほかのサイト（社内のポータルなど）に iframe で埋め込めるようにする。
   * 設定・QA の編集などの画面（/d/{slug}/…）は埋め込ませない（同じ登録ドメインのページからのクリックジャッキングを防ぐ）。
   */
  def embeddable(req: Request[IO]): Boolean =
    SafeMethods.contains(req.method) && req.params.get("embed").contains("1") &&
      (req.pathInfo.segments.map(_.decoded()).toList match {
        case "d" :: _ :: Nil => true
        case _ => false
      })

  def apply(app: HttpRoutes[IO], cfg: ApiConfig): HttpRoutes[IO] = {
    val https = cfg.publicUrl.startsWith("https://")
    // Origin（なければ Referer）と Sec-Fetch-Site を確かめる. "null"（サンドボックスの iframe など）も別のサイトとして扱う
    val csrf = Csrf.Policy(cfg.publicUrl, devLocalhost = cfg.devLogin).copy(safeMethods = Csrf.SafeWithOptions)
    /*
     * すべての応答に付けるセキュリティのヘッダー（応答が自分で付けたものは残す）。iframe に入れさせない（クリックジャッキング）。
     * ただし QA を探す画面の埋め込み（embed）は、どのサイトにも埋め込めるようにする（Cookie は SameSite=Lax なので、別のサイトの iframe の中ではログインしていない扱いになる。
     * 同じサイトの iframe ではログインしたままになるので、埋め込みの画面では編集・設定のボタンを出さない）。
     */
    val policy = SecurityHeaders.Policy(
      hsts = SecurityHeaders.hsts(https),
      referrer = Some("same-origin"),
      csp = Some(SecurityHeaders.FrameCsp),
      keepExisting = true
    )
    val embedPolicy =
      policy.copy(frameOptions = None, csp = Some("frame-ancestors *; base-uri 'self'; object-src 'none'"))
    val limited = BodyLimit(
      req => Some(if isImport(req) then ImportLimit else JsonLimit),
      (req, _) => AppError(if isImport(req) then ErrorCode.ImportTooLarge else ErrorCode.BodyTooLarge, None)
    )(app)
    SecurityHeaders.routesWith(req => if embeddable(req) then embedPolicy else policy)(
      Csrf.routes(csrf, Csrf.cookieAuth(cfg.cookieName), ErrorCode.CrossSiteRequest)(limited)
    )
  }

  /**
   * 処理の中で起きた例外の応答。本文が読めない・形が違う（MessageFailure）は 400（パーサーの文は返さない）、
   * それ以外は Errors.handle で 500（例外の文は返さず、コード付きでログにだけ残す）。HttpApp の一番外側に付ける。
   */
  def recovered(app: HttpApp[IO]): HttpApp[IO] = Errors.handle(
    Kleisli(req =>
      app.run(req).handleErrorWith {
        case e: MessageFailure => Errors.respond(AppError(ErrorCode.RequestBodyInvalid, None, Some(e)))
        case e => IO.raiseError(e)
      }
    ),
    ErrorCode.Unexpected
  )

  /**
   * 画面（index.html）の CSP。スクリプトは自分のサイトのものと、index.html に直接書いたもの（テーマの読み込み。ハッシュで許す）だけ。
   * skorimako のブラウザの観測（RUM）が設定されていれば、その rum.js の読み込みと送信も許す（rum はそのオリジン）。
   * スタイルは画面の部品の scoped な style のため 'unsafe-inline'。画像はアイコン（IdP の画像は外部の https）のため広めにする。
   * ヘッダーのロゴは IdP（sruru）の別のオリジンから来るので、http の開発環境でも出るよう IdP のオリジン（idp）も足す。
   * embed（QA の画面の埋め込み）は、どのサイトの iframe にも入れられる。
   */
  def pageCsp(indexHtml: String, embed: Boolean, rum: Option[String], idp: Option[String] = None): String = {
    val idpOrigin = idp.flatMap(u => scala.util.Try(java.net.URI.create(u)).toOption)
      .filter(u => u.getScheme != null && u.getAuthority != null).map(u => s"${u.getScheme}://${u.getAuthority}")
    val inline = Spa.inlineScriptHashes(indexHtml)
    List(
      "default-src 'self'",
      ("script-src 'self'" :: inline ++ rum.toList).mkString(" "),
      "style-src 'self' 'unsafe-inline'",
      ("img-src 'self' data: blob: https:" :: idpOrigin.toList).mkString(" "),
      ("connect-src 'self'" :: rum.toList ++ sbirds.http.SecurityHeaders.ssoOrigin.toList).mkString(" "),
      "object-src 'none'",
      "base-uri 'self'",
      "form-action 'self'",
      if embed then "frame-ancestors *" else "frame-ancestors 'none'"
    ).mkString("; ")
  }
}
