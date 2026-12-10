package skokako.web

import org.scalajs.dom
import io.github.ondeoma.scalactive.components.ComponentManager.*
import skokako.shared.*

import java.util.UUID

/** 画面全体で共有する状態（ログインしている人・画面の初期設定・開いているドメイン）. */
object Store {

  val me: RV[Option[MeDto]] = RV(None)
  val config: RV[Option[ClientConfigDto]] = RV(None)

  /** 開いているドメインに結び付いたデータベース（独自のドメインで開いたとき）. */
  val site: RV[SiteDto] = RV(SiteDto(None, None))

  def myId: Option[UUID] = me.v.map(_.id)

  /** システム管理者か. */
  def isAdmin = me.mapC(_.exists(_.isAdmin))

  def loggedIn = me.mapC(_.isDefined)

  /** iframe で埋め込んだ QA の画面（?embed=1）か. 埋め込みでは、ヘッダー・書き出し・編集や設定のボタンを出さない. */
  def embedded: Boolean = Router.query.v.get("embed").contains("1")

  /** 開いている画面のオリジン（埋め込みのコード・MCP のエンドポイントの表示に使う）. */
  def origin: String = dom.window.location.origin

  /**
   * ログインの画面へ（戻る先は今の画面）. 独自のドメインで開いているときも、ログインは本来の URL（publicUrl）で行い、
   * 終わったら本来の URL の同じ画面に戻る（Cookie は本来の URL のもの）.
   */
  def login(): Unit = {
    val back = dom.window.location.pathname + dom.window.location.search
    val base =
      config.v.map(_.publicUrl.stripSuffix("/")).filter(u => !u.startsWith(dom.window.location.origin)).getOrElse("")
    dom.window.location.href = base + "/auth/login?returnTo=" + Api.enc(back)
  }
}

/** この端末だけの表示の設定（localStorage. 使えないときは既定値）. */
object Prefs extends sbirds.web.LocalPrefs("skokako")

/** 画面の色（自動 = OS の設定、ライト、ダーク）. この端末に記憶する. */
object Theme extends sbirds.web.ThemeSwitch(Prefs)
