package skokako.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import skokako.api.*
import sbirds.auth.{IdpDirectory, OidcClient, OidcConfig}
import skokako.core.ErrorCode
import sbirds.http.{Errors, Health, Spa, UserEventRoutes, UserReconciler}
import skokako.db.*
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Metrics, RumRoutes, Telemetry}

import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           bindHost: com.comcast.ip4s.Host,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           nodeId: String)

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[skokako] database migrated ($n migration(s) applied); node ${cfg.nodeId}")
      _ <- (for {
        _ <- Telemetry.resource("skokako", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        // 外への呼び出しもトレースに出す（traceparent を付けて送る）
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        users = new UserStore(xa)
        qa = new QaStore(xa)
        activity = new ActivityStore(xa)
        lock = new JobLock(xa, cfg.nodeId)
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        // MCP の OAuth（sruru が resource を指定されて出した JWT）. リソースの URL は sruru のアプリの「MCP のリソースの URL」と同じ値
        mcpResource = cfg.api.publicUrl.stripSuffix("/") + "/mcp"
        sess = new SessionAuth(users, cfg.api, oidc.map(new sbirds.auth.McpAccessTokens(_, mcpResource)))
        svc = new QaService(qa, activity, cfg.api)
        guests = new GuestLimit(cfg.api)
        sheets <- Resource.eval(SheetRoutes(svc, sess, guests))
        _ <- Resource.eval(startupNotes(cfg))
        // 掃除（リースを取った1ノードだけ）
        _ <- purgeLoop(users, qa, activity, lock).background
        directory = new IdpDirectory(http, cfg.oidc)
        // IdP（sruru）で使えなくなった人を止める（知らせの受け口と、取りこぼしの保険の 1 日 1 回の照らし合わせ. OIDC のときだけ）
        idpEvents = new IdpUserEvents(users)
        _ <- UserReconciler.optional(oidc, http, lock, idpEvents)(users.oidcSubs).background
        rest =
          // ロードバランサー用のヘルスチェック。DB（プライマリ）に書けない状態なら 503
          // （例外の文〈接続先のホストなど〉は外に出さず、ログにだけ残す）
          Health.routes(
            Database.isPrimary(xa),
            s"ok ${cfg.nodeId}",
            e => sbirds.observe.Log.report(ErrorCode.HealthCheckFailed, e.toString)
          ) <+>
            UserEventRoutes.optional(oidc, idpEvents) <+>
            new AuthRoutes(oidc, cfg.oidc.map(o => (o.issuer, o.clientId)), users, activity, sess, cfg.api).routes <+>
            new UserRoutes(users, activity, directory, sess, svc.canPickPrincipals).routes <+>
            new QaRoutes(svc, users, sess, cfg.api, guests).routes <+>
            sheets.routes <+>
            new OAuthRoutes(
              new sbirds.oauth.OAuthKeyStore(xa, revokeOnReuse = true),
              activity,
              sess,
              cfg.api
            ).routes <+>
            RumRoutes.routes
        mcpOAuth = cfg.oidc.map(o =>
          sbirds.mcp.McpServer.OAuthResource(mcpResource, o.issuer, List("skokako:read", "skokako:write"))
        )
        app = rest <+> new McpRoutes(rest, sess, cfg.api.publicUrl, mcpOAuth).routes
        all <-
          Resource.eval(cfg.staticDir.traverse(spa(_, cfg.oidc.map(_.issuer), sess.appNames))).map(_.fold(app)(app <+>
            _))
        httpApp <- HttpTelemetry(
          // ゲストの検索・書き出しなどは、認証を確かめた後で GuestLimit が数える
          Guards.recovered(Guards(
            sbirds.http.RateLimit.standard(all, cfg.api.rateLimit, ErrorCode.TooManyRequests)(),
            cfg.api
          ).orNotFound),
          List("/api", "/auth", "/mcp", "/oauth"),
          sbirds.http.RateLimit.clientIp(_, cfg.api.rateLimit.trustedProxies)
        )
        _ <- EmberServerBuilder.default[IO]
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          .withHttpApp(httpApp)
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(s"[skokako] listening on :${cfg.port} (${cfg.api.publicUrl})"))
      } yield ()).useForever
    } yield ()

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）。 */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge("skokako.users.total", "有効なユーザーの数")(q(sql"select count(*) from app_user where not disabled")),
      Metrics.gauge(
        "skokako.users.active_24h",
        "24時間以内にログインしたユーザーの数"
      )(q(sql"select count(*) from app_user where last_login_at > now() - interval '24 hours'")),
      Metrics.gauge(
        "skokako.sessions.active",
        "有効なセッションの数"
      )(q(sql"select count(*) from session where expires_at > now()")),
      Metrics.gauge("skokako.databases.total", "QA データベースの数")(q(sql"select count(*) from qa_database")),
      Metrics.gauge("skokako.entries.total", "QA の数")(q(sql"select count(*) from qa_entry")),
      Metrics.gauge(
        "skokako.entries.updated_24h",
        "24時間以内に変えた QA の数"
      )(q(sql"select count(*) from qa_entry where updated_at > now() - interval '24 hours'"))
    ).sequence_
  }

  private def startupNotes(cfg: AppConfig): IO[Unit] =
    IO.whenA(
      cfg.oidc.isEmpty
    )(sbirds.observe.Log.println("[skokako] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください"))

  /** 期限切れのセッション・古い監査ログ・古い QA の変更の履歴（QA ごとに新しい 100 件を残す）を消す（1ノードだけ）。 */
  private def purgeLoop(users: UserStore, qa: QaStore, activity: ActivityStore, lock: JobLock): IO[Unit] =
    Periodic.run(10.minutes, 1.hour, ErrorCode.PurgeFailed)(lock.exclusive("purge", 50.minutes)(
      IO.realTimeInstant.flatMap(users.purgeExpired) *> activity.purgeAudit(730).void *> qa.purgeRevisions(100).void
    ))

  /** ビルド済みの画面の配信。存在しないパスは index.html（SPA）。CSP は index.html の中身（インラインのスクリプトのハッシュ）から起動時に作る。 */
  private def spa(dir: String, idp: Option[String], names: Request[IO] => IO[Map[String, String]]): IO[HttpRoutes[IO]] =
    Spa.indexHtml(dir).map { html =>
      val csp = Guards.pageCsp(html, embed = false, RumRoutes.origin, idp)
      val embed = Guards.pageCsp(html, embed = true, RumRoutes.origin, idp)
      Spa.routes(
        dir,
        Spa.startsWith("api", "auth", "mcp", "oauth"),
        notFound = Errors.respond(ErrorCode.PageNotFound),
        finish = (req, r) => r.putHeaders("Content-Security-Policy" -> (if Guards.embeddable(req) then embed else csp)),
        appNames = names
      )
    }
}
