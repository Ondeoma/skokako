<script lang="scala">
import skokako.web.*
import skokako.web.parts.*
import skokako.shared.*
import org.scalajs.dom

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// データベースの設定（データベースの管理者）: 名前・公開範囲（だれが見られ、だれが書けるか）・独自のドメイン・分類・タグ・取り込み.
// 公開範囲の相手は、ユーザー（IdP の利用者から探す）か IdP のグループ（ログインした人の所属から候補を出す. 名前を直接入れてもよい）.
case class Props(slug: String)

case class State(cfg: RV[Option[DatabaseSettingsDto]] = RV(None), name: RV[String] = RV(""), slug: RV[String] = RV(""),
                 desc: RV[String] = RV(""), vis: RV[String] = RV(Visibility.Restricted), access: RV[List[AccessDto]] = RV(Nil),
                 domains: RV[String] = RV(""), saved: RV[String] = RV(""), save: ActionState = useAction(),
                 userOpts: RV[List[Opt]] = RV(Nil), groupOpts: RV[List[Opt]] = RV(Nil), groupName: RV[String] = RV(""),
                 role: RV[String] = RV(Role.Viewer),
                 cats: RV[List[CategoryDto]] = RV(Nil), tags: RV[List[TagDto]] = RV(Nil),
                 file: RV[Option[dom.File]] = RV(None), check: RV[Option[ImportResultDto]] = RV(None), importing: ActionState = useAction()) {
  // Combo に渡す候補. 描画のたびに作ると、候補が届くたびに Combo が作り直されて入力した文字が消えるので、ここで1回だけ作る
  val userLive: CRV[List[Opt]] = userOpts.mapC(identity)
  val groupLive: CRV[List[Opt]] = groupOpts.mapC(identity)
}

def initState() = State()

def show(s: State, c: DatabaseSettingsDto): Unit = {
  s.cfg := Some(c)
  s.name := c.database.name; s.slug := c.database.slug; s.desc := c.database.description; s.vis := c.database.visibility
  s.access := c.access; s.domains := c.domains.mkString("\n")
  s.saved := snapshot(s)
  pageTitle(c.database.name + " の設定")
}

def request(s: State): UpdateDatabaseReq = UpdateDatabaseReq(
  Some(s.name.v), Some(s.slug.v.trim.toLowerCase), Some(s.desc.v), Some(s.vis.v),
  Some(s.access.v.map(a => AccessReq(a.kind, a.principal, a.role))),
  Some(s.domains.v.split("[\\s,]+").toList.map(_.trim).filter(_.nonEmpty))
)
def snapshot(s: State): String = request(s).toString
def dirty(s: State): Boolean = s.cfg.v.isDefined && snapshot(s) != s.saved.v

def mounted(s: State, props: Props): Unit = {
  Toasts.report(Api.settings(props.slug))(show(s, _))
  loadLists(s, props)
  LeaveGuard.install(() => dirty(s))
}

def loadLists(s: State, props: Props): Unit = {
  Api.categories(props.slug).foreach(s.cats := _)
  Api.tags(props.slug).foreach(s.tags := _)
}

def save(s: State, props: Props): Unit =
  Toasts.report(s.save.run(Api.updateSettings(props.slug, request(s)))) { c =>
    show(s, c); Toasts.show("保存しました")
    if (c.database.slug != props.slug) Router.replace(Paths.settings(c.database.slug))
  }

// ---------------------------------------------------------------- 公開範囲の相手

def findUsers(s: State, q: String): Unit =
  Api.users(q).foreach(us => s.userOpts := Opt.people(us.map(Fmt.person)))

def findGroups(s: State, q: String): Unit = {
  s.groupName := q
  Api.groups(q).foreach(gs => s.groupOpts := Opt.names(gs))
}

def addAccess(s: State, kind: String, principal: String, label: String, avatar: Option[String] = None): Unit =
  if (principal.trim.nonEmpty && !s.access.v.exists(a => a.kind == kind && a.principal == principal))
    s.access := s.access.v :+ AccessDto(kind, principal.trim, label.trim, s.role.v, avatar)

def addUser(s: State, id: String): Unit =
  s.userOpts.v.find(_.value == id).foreach(o => addAccess(s, PrincipalKind.User, id, o.label, o.user.flatMap(_.avatarUrl)))

def addGroup(s: State, name: String): Unit = addAccess(s, PrincipalKind.Group, name, name)

def setRole(s: State, a: AccessDto, role: String): Unit =
  s.access := s.access.v.map(x => if (x.kind == a.kind && x.principal == a.principal) x.copy(role = role) else x)

def removeAccess(s: State, a: AccessDto): Unit =
  s.access := s.access.v.filterNot(x => x.kind == a.kind && x.principal == a.principal)

// ---------------------------------------------------------------- 分類・タグ

def addCategory(s: State, props: Props): Unit = Dialog.prompt("新しい分類の名前（対象の製品・サービス・部署など）", "", "作る") { n =>
  Toasts.report(Api.createCategory(props.slug, CategoryReq(n, Some(s.cats.v.size))))(_ => loadLists(s, props))
}

def renameCategory(s: State, props: Props, c: CategoryDto): Unit = Dialog.prompt("分類の名前", c.name, "変える") { n =>
  Toasts.report(Api.updateCategory(props.slug, c.id, CategoryReq(n, None)))(_ => loadLists(s, props))
}

def moveCategory(s: State, props: Props, c: CategoryDto, d: Int): Unit = {
  val l = s.cats.v
  val i = l.indexWhere(_.id == c.id)
  val j = i + d
  if (i >= 0 && j >= 0 && j < l.size) {
    val moved = l.updated(i, l(j)).updated(j, l(i))
    s.cats := moved
    moved.zipWithIndex.foreach((x, k) => if (x.sort != k) Api.updateCategory(props.slug, x.id, CategoryReq(x.name, Some(k))))
  }
}

def removeCategory(s: State, props: Props, c: CategoryDto): Unit =
  Dialog.confirm(s"分類「${c.name}」を削除しますか？（${c.count} 件の QA は分類なしになります）", "削除する") {
    Toasts.report(Api.deleteCategory(props.slug, c.id))(_ => loadLists(s, props))
  }

def addTag(s: State, props: Props): Unit = Dialog.prompt("新しいタグの名前", "", "作る") { n =>
  Toasts.report(Api.createTag(props.slug, TagReq(n, Some(Colors.palette(s.tags.v.size % Colors.palette.size)))))(_ => loadLists(s, props))
}

def renameTag(s: State, props: Props, t: TagDto): Unit = Dialog.prompt("タグの名前", t.name, "変える") { n =>
  Toasts.report(Api.updateTag(props.slug, t.id, TagReq(n, None)))(_ => loadLists(s, props))
}

def colorTag(s: State, props: Props, t: TagDto, c: String): Unit =
  Toasts.report(Api.updateTag(props.slug, t.id, TagReq(t.name, Some(c))))(_ => loadLists(s, props))

def removeTag(s: State, props: Props, t: TagDto): Unit =
  Dialog.confirm(s"タグ「${t.name}」を削除しますか？（QA からも外れます）", "削除する") {
    Toasts.report(Api.deleteTag(props.slug, t.id))(_ => loadLists(s, props))
  }

// ---------------------------------------------------------------- 取り込み

def pick(s: State, props: Props, e: dom.Event): Unit = {
  val f = Option(e.target.asInstanceOf[dom.HTMLInputElement].files).flatMap(fs => Option(fs(0)))
  s.file := f; s.check := None
  f.foreach(file => Toasts.report(s.importing.run(Api.importFile(props.slug, file, dryRun = true)))(r => s.check := Some(r)))
}

def runImport(s: State, props: Props): Unit = s.file.v.foreach { f =>
  Toasts.report(s.importing.run(Api.importFile(props.slug, f, dryRun = false))) { r =>
    s.check := None; s.file := None
    Toasts.show(s"取り込みました（新しく ${r.created} 件・書き換え ${r.updated} 件）")
    loadLists(s, props)
  }
}

def removeDb(s: State, props: Props): Unit =
  Dialog.prompt(s"データベースを QA ごと削除します。元に戻せません。確かめのため、URL の名前（${props.slug}）を入力してください。", "", "削除する", danger = true) { v =>
    if (v.trim == props.slug)
      Toasts.report(Api.deleteDatabase(props.slug)) { _ => s.saved := snapshot(s); Router.go("/") }
    else Toasts.show("URL の名前が違います", error = true)
  }

def visOpts: List[(String, String)] = Visibility.all.map(v => v -> Visibility.label(v))
def roleOpts: List[(String, String)] = Role.all.map(r => r -> Role.label(r))
def loaded(s: State) = s.cfg.mapC(_.isDefined)
def canImport(s: State) = s.check.mapC(_.exists(r => r.errors.isEmpty && (r.created + r.updated) > 0))
def checks(s: State) = s.check.mapC(_.toList)
def embedCode(props: Props): String =
  s"""<iframe src="${Store.origin}${Paths.database(props.slug)}?embed=1" style="width:100%;height:640px;border:0"></iframe>"""
</script>

<template>
  <div class="page narrow">
    <div class="crumbs small">
      <a :href="Paths.database(props.slug)" @click.prevent="Router.go(Paths.database(props.slug))">← {{ s.name }}</a>
    </div>
    <h1>設定</h1>
    <div v-if="loaded(s)">
      <section class="panel">
        <h2>基本</h2>
        <label class="field"><span>名前</span><input type="text" v-model="s.name" maxlength="100"></label>
        <label class="field"><span>URL の名前（/d/〇〇。変えると前の URL は開けなくなります）</span><input type="text" v-model="s.slug" maxlength="40"></label>
        <label class="field"><span>説明（一覧と検索の画面に出ます）</span><textarea v-model="s.desc" rows="3" maxlength="2000"></textarea></label>
      </section>

      <section class="panel">
        <h2>公開範囲</h2>
        <div class="field"><span>だれが見られるか</span>
          <div class="chips">
            <button v-for="v in visOpts" :class='s.vis.mapC(x => if (x == v._1) "chip active" else "chip")' @click="s.vis := v._1">{{ v._2 }}</button>
          </div>
        </div>
        <p class="muted small">下の相手には、公開範囲にかかわらず役割の権利があります（閲覧: 見る、編集: QA を書く、管理: この設定も変える）。システムの管理者は、すべてのデータベースの管理者です。</p>
        <table class="list">
          <tbody>
            <tr v-for="a in s.access" :key="a.kind + a.principal">
              <td class="who">
                <Avatar v-if="a.kind == PrincipalKind.User" :user="Some(Person(a.principal, a.label, a.avatarUrl))" :size="22" />
                <span v-else class="grp">👥</span>
                <span>{{ a.label }}</span>
              </td>
              <td><select :value="a.role" @change="setRole(s, a, Dom.value(event))"><option v-for="r in roleOpts" :value="r._1" :selected="r._1 == a.role">{{ r._2 }}</option></select></td>
              <td class="right"><button class="ghost small danger" @click="removeAccess(s, a)">外す</button></td>
            </tr>
          </tbody>
        </table>
        <div class="row add">
          <select v-model="s.role"><option v-for="r in roleOpts" :value="r._1">{{ r._2 }}</option></select>
          <div class="grow"><Combo :live="Some(s.userLive)" :keep="false" :filter="false" :onQuery="q => findUsers(s, q)" :onChange="v => addUser(s, v)" placeholder="ユーザーを加える…" /></div>
          <div class="grow"><Combo :live="Some(s.groupLive)" :keep="false" :filter="false" :onQuery="q => findGroups(s, q)" :onChange="v => addGroup(s, v)" placeholder="グループを加える…" /></div>
          <button class="small" title="入力したグループの名前をそのまま加える" @click="addGroup(s, s.groupName.v)">名前で加える</button>
        </div>
      </section>

      <section class="panel">
        <h2>独自のドメイン</h2>
        <p class="muted small">このドメインで開くと、このデータベースを最初に出します（1行に1つ。例: faq.example.com）。DNS とリバースプロキシで、このサーバーに向けてください。ログインは本来の URL で行います。</p>
        <textarea v-model="s.domains" rows="2" placeholder="faq.example.com"></textarea>
      </section>

      <div class="row bar">
        <span class="grow"></span>
        <button class="primary" :disabled="s.save.busy" @click="save(s, props)">保存</button>
      </div>

      <section class="panel">
        <div class="row"><h2 class="grow">分類</h2><button class="small" @click="addCategory(s, props)">＋ 分類</button></div>
        <p v-if="s.cats.mapC(_.isEmpty)" class="muted small">分類はまだありません。対象の製品・サービス・部署などで分けると、探す人が絞り込めます。</p>
        <div v-for="c in s.cats" :key="c.id" class="row item">
          <span class="grow">{{ c.name }} <span class="muted small">{{ c.count }} 件</span></span>
          <button class="ghost small" @click="moveCategory(s, props, c, -1)">↑</button>
          <button class="ghost small" @click="moveCategory(s, props, c, 1)">↓</button>
          <button class="ghost small" @click="renameCategory(s, props, c)">名前</button>
          <button class="ghost small danger" @click="removeCategory(s, props, c)">削除</button>
        </div>
      </section>

      <section class="panel">
        <div class="row"><h2 class="grow">タグ</h2><button class="small" @click="addTag(s, props)">＋ タグ</button></div>
        <div v-for="t in s.tags" :key="t.id" class="row item">
          <span class="tag" :style="Fmt.tagStyle(t)">{{ t.name }}</span>
          <span class="muted small grow">{{ t.count }} 件</span>
          <button v-for="c in Colors.palette" class="swatch" :style='"background:" + c' :title="c" @click="colorTag(s, props, t, c)"></button>
          <button class="ghost small" @click="renameTag(s, props, t)">名前</button>
          <button class="ghost small danger" @click="removeTag(s, props, t)">削除</button>
        </div>
      </section>

      <section class="panel">
        <h2>取り込み・書き出し</h2>
        <p class="muted small">Excel（.xlsx）か CSV。1行目に見出し（番号・分類・質問1〜・回答・補足・メモ・タグ1〜・状態）を置きます。番号が同じ QA は書き換え、番号のない行は新しく作ります。
          表に無い列（メモ・状態など）は、今の値を残します。見出しは別名（内部ID → 番号、システム → 分類、備考 → 補足）でも読めます。</p>
        <div class="row">
          <input type="file" accept=".xlsx,.csv,text/csv" @change="pick(s, props, event)">
          <span class="grow"></span>
          <a class="btn small" :href="Api.exportUrl(props.slug, false)" download>Excel で書き出す</a>
          <a class="btn small" :href="Api.exportUrl(props.slug, true)" download>CSV で書き出す</a>
        </div>
        <div v-for="r in checks(s)" class="check-result">
          <p>新しく {{ r.created }} 件・書き換え {{ r.updated }} 件・変わらない {{ r.skipped }} 件</p>
          <ul v-if="r.errors.nonEmpty" class="error small">
            <li v-for="e in r.errors.take(50)">{{ e.row }} 行目: {{ e.message }}</li>
          </ul>
          <button class="primary" :disabled="!canImport(s).v || s.importing.busy.v" @click="runImport(s, props)">取り込む</button>
        </div>
      </section>

      <section class="panel">
        <h2>埋め込み</h2>
        <p class="muted small">次のコードを、社内のポータルなどの HTML に貼ると、このデータベースの検索の画面が出ます。</p>
        <div class="row"><code class="grow keytext">{{ embedCode(props) }}</code><button class="small" @click="Dom.copy(embedCode(props))">コピー</button></div>
        <p class="muted small">同じドメインのページでは、skokako にログイン済みの人にはその人が見られる QA が出ます。別のドメインのページや未ログインの人には、ゲストに公開した QA だけが出ます（埋め込んだ画面の中ではログインできません）。</p>
      </section>

      <section class="panel danger-zone">
        <h2>データベースの削除</h2>
        <button class="danger" @click="removeDb(s, props)">QA ごと削除する</button>
      </section>
    </div>
  </div>
</template>

<style scoped>
.crumbs { margin-bottom: .6rem; }
.who { display: flex; align-items: center; gap: .4rem; }
.grp { width: 22px; text-align: center; }
.add { margin-top: .6rem; flex-wrap: wrap; }
.add .grow { min-width: 200px; }
.item { padding: .3rem 0; border-top: 1px solid var(--line); }
.swatch { width: 1.1rem; height: 1.1rem; padding: 0; border-radius: 50%; border: 1px solid var(--line); }
.bar { position: sticky; bottom: 0; background: var(--bg); padding: .7rem 0; border-top: 1px solid var(--line); margin-bottom: 1rem; z-index: 5; }
.check-result { margin-top: .6rem; }
.danger-zone { border-color: var(--danger); }
</style>
