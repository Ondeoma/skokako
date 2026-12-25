<script lang="scala">
import skokako.web.*
import skokako.shared.*
import org.scalajs.dom

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// データベースの QA を探す画面. 語・分類・タグで絞り、一致の強い順に出す（条件は URL のクエリに残し、そのまま共有できる）.
case class Props(slug: String)

case class State(db: RV[Option[DatabaseDto]] = RV(None), cats: RV[List[CategoryDto]] = RV(Nil), tags: RV[List[TagDto]] = RV(Nil),
                 q: RV[String] = RV(""), cat: RV[Option[UUID]] = RV(None), tagSel: RV[List[UUID]] = RV(Nil),
                 status: RV[String] = RV(""), result: RV[Option[SearchResultDto]] = RV(None), open: RV[Set[UUID]] = RV(Set.empty),
                 notFound: RV[Boolean] = RV(false), timer: RV[Option[Int]] = RV(None), limit: RV[Int] = RV(PageSize),
                 sort: RV[String] = RV(EntrySort.Relevance))

def initState() = State()

/** 一度に受け取る件数（続きは「さらに表示」で取る）. ゲストが受け取れるのは GuestMax 件まで（サーバーの上限）. */
val PageSize = 50
val GuestMax = 100

def mounted(s: State, props: Props): Unit = {
  val q = Router.query.v
  s.q := q.getOrElse("q", "")
  s.cat := q.get("category").flatMap(Uuids.parse)
  s.tagSel := q.get("tag").toList.flatMap(_.split(',')).flatMap(Uuids.parse)
  s.status := q.getOrElse("status", "")
  s.sort := q.get("sort").filter(EntrySort.valid).getOrElse(EntrySort.Relevance)
  // 「/」で検索の欄へ（入力中は除く）
  useEventListener[dom.KeyboardEvent](dom.document, "keydown") { e =>
    val tag = Option(dom.document.activeElement).map(_.tagName).getOrElse("")
    if (e.key == "/" && tag != "INPUT" && tag != "TEXTAREA" && tag != "SELECT") {
      e.preventDefault()
      Option(dom.document.getElementById("qa-search")).foreach(_.asInstanceOf[dom.HTMLInputElement].focus())
    }
  }
  Api.database(props.slug).onComplete {
    case scala.util.Success(d) =>
      s.db := Some(d)
      pageTitle(d.name)
      Api.categories(props.slug).foreach(s.cats := _)
      Api.tags(props.slug).foreach(s.tags := _)
      search(s, props)
    case scala.util.Failure(_) =>
      s.notFound := true
  }
}

/** 条件を URL に残して探す（条件が変わったら、最初の PageSize 件から）. */
def search(s: State, props: Props): Unit = {
  s.limit := PageSize
  fetch(s, props, keepOpen = false)
}

/** 続きを取る. */
def more(s: State, props: Props): Unit = {
  s.limit := s.limit.v + PageSize
  fetch(s, props, keepOpen = true)
}

def fetch(s: State, props: Props, keepOpen: Boolean): Unit = {
  Router.setQuery(
    "q" -> Some(s.q.v.trim).filter(_.nonEmpty),
    "category" -> s.cat.v.map(_.toString),
    "tag" -> Option(s.tagSel.v.mkString(",")).filter(_.nonEmpty),
    "status" -> Some(s.status.v).filter(_.nonEmpty),
    "sort" -> Some(s.sort.v).filter(_.nonEmpty)
  )
  val limit = if (Store.loggedIn.v) s.limit.v else math.min(s.limit.v, GuestMax)
  Toasts.report(Api.search(props.slug, s.q.v.trim, s.cat.v.toList, s.tagSel.v, Some(s.status.v).filter(_.nonEmpty), limit, s.sort.v)) { r =>
    s.result := Some(r)
    // 1件だけなら開いておく
    if (!keepOpen) s.open := (if (r.total == 1) (r.exact ++ r.fuzzy ++ r.loose).map(_.id).toSet else Set.empty)
  }
}

/** 入力が止まってから探す. */
def typed(s: State, props: Props): Unit = {
  s.timer.v.foreach(dom.window.clearTimeout)
  s.timer := Some(dom.window.setTimeout(() => search(s, props), 300))
}

def pickCat(s: State, props: Props, id: Option[UUID]): Unit = { s.cat := id; search(s, props) }

def toggleTag(s: State, props: Props, id: UUID): Unit = {
  s.tagSel := (if (s.tagSel.v.contains(id)) s.tagSel.v.filterNot(_ == id) else s.tagSel.v :+ id)
  search(s, props)
}

def toggle(s: State, id: UUID): Unit = s.open := (if (s.open.v.contains(id)) s.open.v - id else s.open.v + id)

def clear(s: State, props: Props): Unit = { s.q := ""; s.cat := None; s.tagSel := Nil; s.status := ""; s.sort := EntrySort.Relevance; search(s, props) }

def copyLink(props: Props, e: EntryDto): Unit =
  Dom.copy(dom.window.location.origin + Paths.entry(props.slug, e.id), "リンクをコピーしました")

// 埋め込み（iframe）の中では、ログインしていても編集・設定のボタンを出さない（ほかのページの枠の中で操作させない）
def canEdit(s: State) = s.db.mapC(_.exists(d => !Store.embedded && Role.atLeast(d.role, Role.Editor)))
def canManage(s: State) = s.db.mapC(_.exists(d => !Store.embedded && Role.atLeast(d.role, Role.Manager)))
def shown(s: State) = s.result.mapC(_.map(r => r.exact.size + r.fuzzy.size + r.loose.size).getOrElse(0))
def hasMore(s: State) = computed(shown(s).v < total(s).v && (Store.loggedIn.v || s.limit.v < GuestMax))
def capped(s: State) = computed(shown(s).v < total(s).v && !Store.loggedIn.v && s.limit.v >= GuestMax)
def groups(s: State) = s.result.mapC(_.toList.flatMap(r =>
  List(("", r.exact), ("近いもの（文字の並びが合うもの）", r.fuzzy), ("似ているもの", r.loose)).filter(_._2.nonEmpty)))
def total(s: State) = s.result.mapC(_.map(_.total).getOrElse(0))
def nothing(s: State) = s.result.mapC(_.exists(_.total == 0))
def filtered(s: State) = computed(s.q.v.trim.nonEmpty || s.cat.v.isDefined || s.tagSel.v.nonEmpty || s.status.v.nonEmpty || s.sort.v.nonEmpty)
/** 並べ方の選択肢（語が無いときの標準は「更新が新しい順」と同じなので、名前を変える）. */
def sorts(s: State) = s.q.mapC(q => EntrySort.all.map((v, l) => (v, if (v == EntrySort.Relevance && q.trim.isEmpty) "標準（更新が新しい順）" else l)))
/** 一覧に出す日付（作成で並べているときは作成日、ほかは最終更新日）. */
def dateOf(s: State, e: EntryDto): String =
  if (EntrySort.byCreated(s.sort.v)) e.createdAt.fold("")(t => Fmt.date(t) + " 作成") else Fmt.date(e.updatedAt) + " 更新"
def stamps(e: EntryDto): String =
  e.createdAt.fold("")(t => "作成 " + Fmt.dateTime(t) + "\n") + "最終更新 " + Fmt.dateTime(e.updatedAt) + e.updatedBy.fold("")(u => "（" + u.name + "）")
def catClass(s: State, id: Option[UUID]) = s.cat.mapC(c => if (c == id) "chip active" else "chip")
def tagClass(s: State, id: UUID) = s.tagSel.mapC(l => if (l.contains(id)) "chip active" else "chip")
def isOpen(s: State, id: UUID) = s.open.mapC(_.contains(id))
def dbs(s: State) = s.db.mapC(_.toList)
</script>

<template>
  <div class="page">
    <div v-if="s.notFound" class="empty card">
      <p>データベースが見つかりません。見る権利がないか、URL が違います。</p>
      <button v-if="!Store.loggedIn.v" class="primary" @click="Store.login()">ログインして開く</button>
    </div>
    <div v-for="d in dbs(s)" class="head">
      <div class="row title">
        <h1 class="grow">{{ d.name }}</h1>
        <span :class='"badge vis-" + d.visibility'>{{ Visibility.short(d.visibility) }}</span>
        <a v-if="canManage(s)" class="btn small" :href="Paths.settings(props.slug)" @click.prevent="Router.go(Paths.settings(props.slug))">設定</a>
        <a v-if="canEdit(s)" class="btn small primary" :href="Paths.newEntry(props.slug)" @click.prevent="Router.go(Paths.newEntry(props.slug))">＋ QA を書く</a>
      </div>
      <p v-if="d.description.nonEmpty" class="muted pre desc">{{ d.description }}</p>
    </div>
    <div v-if="s.db.mapC(_.isDefined)">
      <form class="search" @submit.prevent="search(s, props)">
        <input type="search" v-model="s.q" @input="typed(s, props)" placeholder="知りたいことを入力（例: パスワード 変更）" class="grow" autofocus id="qa-search" enterkeyhint="search">
        <button type="submit" class="primary">探す</button>
      </form>
      <div v-if="s.cats.mapC(_.nonEmpty)" class="chips filters">
        <button :class="catClass(s, None)" @click="pickCat(s, props, None)">すべての分類</button>
        <button v-for="c in s.cats" :key="c.id" :class="catClass(s, Some(c.id))" @click="pickCat(s, props, Some(c.id))">{{ c.name }} <span class="muted">{{ c.count }}</span></button>
      </div>
      <div v-if="s.tags.mapC(_.nonEmpty)" class="chips filters">
        <button v-for="t in s.tags" :key="t.id" :class="tagClass(s, t.id)" :style="Fmt.tagStyle(t)" @click="toggleTag(s, props, t.id)"><span class="tag-dot"></span>{{ t.name }}</button>
      </div>
      <div class="row muted small summary">
        <span class="grow">{{ total(s) }} 件</span>
        <select v-model="s.sort" @change="search(s, props)" class="small" aria-label="並べ方">
          <option v-for="o in sorts(s)" :key="o._1" :value="o._1">{{ o._2 }}</option>
        </select>
        <select v-if="canEdit(s)" v-model="s.status" @change="search(s, props)" class="small">
          <option value="">公開と下書き</option><option value="published">公開だけ</option><option value="draft">下書きだけ</option>
        </select>
        <a v-if="filtered(s)" href="#" @click.prevent="clear(s, props)">条件を消す</a>
        <a v-if="!Store.embedded" :href="Api.exportUrl(props.slug, false)" download>Excel</a>
        <a v-if="!Store.embedded" :href="Api.exportUrl(props.slug, true)" download>CSV</a>
      </div>
      <div v-if="nothing(s)" class="empty card">
        <p>見つかりませんでした。言い回しを変えるか、語を減らしてみてください。</p>
      </div>
      <section v-for="g in groups(s)" class="group">
        <h3 v-if="g._1.nonEmpty" class="muted small">{{ g._1 }}</h3>
        <article v-for="e in g._2" :key="e.id" class="card qa">
          <div class="row q" @click="toggle(s, e.id)">
            <span class="mark">Q</span>
            <div class="grow">
              <b class="pre">{{ e.questions.headOption.getOrElse("") }}</b>
              <div v-if="e.questions.size > 1" class="muted small alt">{{ e.questions.tail.mkString(" ／ ") }}</div>
              <div v-if="!isOpen(s, e.id).v" class="muted small preview">{{ e.answer }}</div>
            </div>
            <span v-if="e.status == EntryStatus.Draft" class="badge st-draft">下書き</span>
            <span class="muted small stamp" :title="stamps(e)">{{ dateOf(s, e) }}</span>
            <button class="ghost small copy" @click.stop="Dom.copy(e.answer, &quot;回答をコピーしました&quot;)">回答をコピー</button>
            <span class="muted small">{{ if (isOpen(s, e.id).v) "▴" else "▾" }}</span>
          </div>
          <div v-if="isOpen(s, e.id)" class="a">
            <div class="row top"><span class="mark ans">A</span><div class="grow pre">{{ e.answer }}</div></div>
            <p v-if="e.note.nonEmpty" class="note pre">{{ e.note }}</p>
            <p v-if="e.internalNote.exists(_.nonEmpty)" class="memo pre">🔒 {{ e.internalNote.getOrElse("") }}</p>
            <div class="row small foot">
              <span v-if="e.category.isDefined" class="badge">{{ e.category.map(_.name).getOrElse("") }}</span>
              <span v-for="t in e.tags" class="tag" :style="Fmt.tagStyle(t)">{{ t.name }}</span>
              <span class="grow"></span>
              <span class="muted" :title="stamps(e)">No.{{ e.no }}・最終更新 {{ Fmt.dateTime(e.updatedAt) }}</span>
              <button class="ghost small" @click="copyLink(props, e)">リンク</button>
              <a v-if="canEdit(s)" class="btn small" :href="Paths.entry(props.slug, e.id)" @click.prevent="Router.go(Paths.entry(props.slug, e.id))">編集</a>
            </div>
          </div>
        </article>
      </section>
      <div v-if="hasMore(s)" class="more"><button @click="more(s, props)">さらに表示（{{ shown(s) }} / {{ total(s) }} 件）</button></div>
      <p v-if="capped(s)" class="muted small more">{{ shown(s) }} / {{ total(s) }} 件を表示しています。語・分類・タグで絞り込んでください。</p>
    </div>
  </div>
</template>

<style scoped>
.head { margin-bottom: .6rem; }
.head h1 { margin: 0; }
.title { flex-wrap: wrap; }
@media (max-width: 720px) { .title h1 { flex-basis: 100%; font-size: 1.3rem; } }
.preview { margin-top: .25rem; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; white-space: pre-line; }
.desc { margin: .3rem 0 0; }
.stamp { flex: none; white-space: nowrap; font-variant-numeric: tabular-nums; }
/* スマホでは質問を全幅にし、下書きの印・日付・コピーは次の行に右へ寄せる */
@media (max-width: 720px) {
  .q { flex-wrap: wrap; row-gap: .3rem; }
  .q > .grow { flex: 1 1 calc(100% - 2.5rem); min-width: 0; }
  .q > .grow + * { margin-left: auto; }
}
.search { display: flex; gap: .5rem; margin: .6rem 0; }
.search input { font-size: 1.05rem; padding: .6rem .8rem; }
.filters { margin: .3rem 0; flex-wrap: wrap; }
.tag-dot { display: inline-block; width: .55rem; height: .55rem; border-radius: 50%; background: var(--tag); margin-right: .3rem; }
.summary { margin: .6rem 0; gap: .8rem; }
.group h3 { margin: 1rem 0 .4rem; }
.qa { margin-bottom: .6rem; padding: .7rem .9rem; }
.q { cursor: pointer; align-items: flex-start; }
.q .copy { flex-shrink: 0; }
.mark { flex: none; width: 1.6rem; height: 1.6rem; border-radius: 50%; display: inline-flex; align-items: center; justify-content: center;
  font-weight: 800; font-size: .85rem; background: var(--surface); border: 2px solid var(--accent); color: var(--accent); }
.mark.ans { background: var(--accent); color: var(--on-accent); }
.alt { margin-top: .15rem; }
.a { margin-top: .6rem; padding-top: .6rem; border-top: 1px solid var(--line); }
.top { align-items: flex-start; }
.note { margin: .6rem 0 0 2.2rem; padding: .5rem .7rem; background: var(--side); border-radius: 7px; font-size: .9rem; }
.memo { margin: .5rem 0 0 2.2rem; padding: .5rem .7rem; border: 1px dashed var(--warn); border-radius: 7px; font-size: .88rem; }
.foot { margin-top: .6rem; flex-wrap: wrap; gap: .4rem; }
.more { text-align: center; margin: .8rem 0; }
</style>
