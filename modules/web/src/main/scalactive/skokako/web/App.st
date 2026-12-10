<script lang="scala">
import io.github.ondeoma.scalactive.components.routes.RouterComponent
import org.scalajs.dom
import skokako.web.parts.*
import skokako.web.views.*
import skokako.shared.*

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// 画面全体の枠: 上のヘッダー（データベースの一覧・メニュー）と、ルートごとの画面.
// 一覧と QA の画面は、ログインしていない人（ゲスト）にも開く（見られるのは公開したデータベースだけ）.
case class State(ready: RV[Boolean] = RV(false), menu: RV[Boolean] = RV(false))

def initState() = State()


val routes: PathPatternRoutes = List(
  ("/", _ => HomeView()),
  ("/login", _ => LoginView()),
  ("/d/:slug", r => DatabaseView(slug = r.pathname.groups("slug"))),
  ("/d/:slug/new", r => EntryView(slug = r.pathname.groups("slug"), entryId = None)),
  ("/d/:slug/qa/:id", r => EntryView(slug = r.pathname.groups("slug"), entryId = Some(UUID.fromString(r.pathname.groups("id"))))),
  ("/d/:slug/settings", r => DatabaseSettingsView(slug = r.pathname.groups("slug"))),
  ("/settings", _ => MySettingsView()),
  ("/admin", _ => AdminView()),
)

/** ログインしないと開けない画面. */
def needsLogin: Boolean = {
  val p = dom.window.location.pathname
  p == "/settings" || p == "/admin" || p.endsWith("/settings") || p.endsWith("/new")
}

def mounted(s: State): Unit = {
  Fallback.install(routes)
  val config = Api.clientConfig()
  config.foreach(c => Store.config := Some(c))
  if (dom.window.location.pathname.startsWith("/login")) s.ready := true
  else {
    // 独自のドメインで開いたときは、そのデータベースを最初の画面にする
    val site = Api.site().map { st =>
      Store.site := st
      if (dom.window.location.pathname == "/" && st.database.isDefined) Router.replace(Paths.database(st.database.get))
    }.recover(_ => ())
    Api.me().onComplete {
      case Success(me) =>
        Store.me := Some(me)
        AppNames.set(me.appNames)
        Observe.setUser(me.id.toString)
        site.foreach(_ => s.ready := true)
      case Failure(_) =>
        if (needsLogin) Store.login()
        else {
          site.foreach(_ => s.ready := true)
          config.foreach(signInIfSso)
        }
    }
  }
}

/**
 * ゲストとして開いたとき: sruru でこのサービスを使えるアカウントを使用中なら、そのまま入る（sruru のポータルから開いたときなど）.
 * 埋め込み（iframe）と独自のドメインでは行わない（sruru の Cookie・ログインの戻り先が合わないため）.
 */
def signInIfSso(c: ClientConfigDto): Unit =
  c.sso.filter(_ => !embedded && c.publicUrl.stripSuffix("/") == dom.window.location.origin)
    .foreach((iss, aud) => sbirds.web.Sso.signInIfActive(iss, aud))

def logout(): Unit = Api.logout().onComplete(r => dom.window.location.href = r.getOrElse("/"))

def userName = Store.me.mapC(_.map(_.name).getOrElse(""))
def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
/** iframe で埋め込んだ QA の画面（?embed=1）では、ヘッダーを出さない. */
def embedded: Boolean = Router.query.v.get("embed").contains("1")
def showHeader = Router.query.mapC(q => !q.get("embed").contains("1"))
/** ヘッダーの名前（独自のドメインで開いたときは、そのデータベースの名前）. */
def brand = computed(Store.site.v.name.getOrElse(AppNames.self.v))
</script>

<template>
  <div class="shell">
    <header v-if="showHeader" class="top">
      <RouterLink to="/" class="brand"><img :src='AppNames.logo("/logo.svg").v' alt="" height="28" class="brand-logo"><span>{{ brand }}</span></RouterLink>
      <RouterLink to="/" class="nav hide-sp">データベース</RouterLink>
      <span class="grow"></span>
      <div v-if="Store.loggedIn" class="me">
        <button class="ghost me-btn" @click="s.menu := !s.menu.v"><Avatar :user="meBrief.v" :size="26" /><span class="hide-sp">{{ userName }}</span> ▾</button>
        <div v-if="s.menu" class="menu-bg" @click="s.menu := false"></div>
        <div v-if="s.menu" class="menu" @click="s.menu := false">
          <RouterLink to="/settings">個人設定・APIキー</RouterLink>
          <RouterLink v-if="Store.isAdmin" to="/admin">管理</RouterLink>
          <AccountSwitcher />
          <a href="#" @click.prevent="logout()">ログアウト</a>
        </div>
      </div>
      <button v-else class="primary small" @click="Store.login()">ログイン</button>
    </header>
    <main class="content">
      <RouterComponent v-if="s.ready" :routes="routes" :reloadOnQueryChange="false" />
    </main>
  </div>
  <DialogHost />
  <ToastHost />
</template>

<style scoped>
.shell { min-height: 100vh; min-height: 100dvh; display: flex; flex-direction: column; }
.content { flex: 1; min-width: 0; }
.top { height: var(--header); flex: none; display: flex; align-items: center; gap: .8rem; padding: 0 1rem; background: var(--bg);
  border-bottom: 1px solid var(--line); position: sticky; top: 0; z-index: 100; }
.me { position: relative; }
.menu { position: absolute; right: 0; top: 2.4rem; background: var(--bg); border: 1px solid var(--line); border-radius: 9px; box-shadow: var(--shadow);
  min-width: 230px; padding: .3rem; display: flex; flex-direction: column; z-index: 200; }
.menu-bg { position: fixed; inset: 0; z-index: 199; }
@media (max-width: 720px) { .top { padding: 0 .6rem; gap: .4rem; } }
</style>
