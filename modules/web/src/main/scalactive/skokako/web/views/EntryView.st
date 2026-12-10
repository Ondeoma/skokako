<script lang="scala">
import skokako.web.*
import skokako.web.parts.*
import skokako.shared.*
import org.scalajs.dom

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// QA を書く・直す（編集者）. 見る人がこの URL を開いたときは、読むだけの形で出す.
// 質問は、同じ答えになる言い回しを並べる（探す人の聞き方の違いを吸収する）.
case class Props(slug: String, entryId: Option[UUID])

case class QLine(key: Int, text: RV[String])

case class State(db: RV[Option[DatabaseDto]] = RV(None), entry: RV[Option[EntryDto]] = RV(None),
                 cats: RV[List[CategoryDto]] = RV(Nil), tags: RV[List[TagDto]] = RV(Nil),
                 qs: RV[List[QLine]] = RV(Nil), answer: RV[String] = RV(""), note: RV[String] = RV(""), memo: RV[String] = RV(""),
                 cat: RV[String] = RV(""), tagSel: RV[List[UUID]] = RV(Nil), status: RV[String] = RV(EntryStatus.Published),
                 revs: RV[List[RevisionDto]] = RV(Nil), save: ActionState = useAction(), saved: RV[String] = RV(""),
                 seq: RV[Int] = RV(0))

def initState() = State()

def line(s: State, t: String): QLine = { s.seq := s.seq.v + 1; QLine(s.seq.v, RV(t)) }

def show(s: State, e: Option[EntryDto]): Unit = {
  s.entry := e
  s.qs := (e.map(_.questions).getOrElse(Nil) :+ "").map(line(s, _))
  s.answer := e.map(_.answer).getOrElse("")
  s.note := e.map(_.note).getOrElse("")
  s.memo := e.flatMap(_.internalNote).getOrElse("")
  s.cat := e.flatMap(_.category).map(_.id.toString).getOrElse("")
  s.tagSel := e.map(_.tags.map(_.id)).getOrElse(Nil)
  s.status := e.map(_.status).getOrElse(EntryStatus.Published)
  s.saved := snapshot(s)
}

def request(s: State): SaveEntryReq = SaveEntryReq(
  scala.util.Try(UUID.fromString(s.cat.v)).toOption,
  s.qs.v.map(_.text.v.trim).filter(_.nonEmpty),
  s.answer.v,
  Some(s.note.v),
  Some(s.memo.v),
  Some(s.tagSel.v),
  Some(s.status.v)
)
def snapshot(s: State): String = request(s).toString
def dirty(s: State): Boolean = canEditNow(s) && snapshot(s) != s.saved.v
def canEditNow(s: State): Boolean = s.db.v.exists(d => Role.atLeast(d.role, Role.Editor))

def mounted(s: State, props: Props): Unit = {
  Toasts.report(Api.database(props.slug)) { d =>
    s.db := Some(d)
    if (canEditNow(s)) {
      Api.categories(props.slug).foreach(s.cats := _)
      Api.tags(props.slug).foreach(s.tags := _)
    }
    props.entryId match {
      case Some(id) => Toasts.report(Api.entry(props.slug, id)) { e =>
          show(s, Some(e)); pageTitle(e.questions.headOption.getOrElse("QA"))
          if (canEditNow(s)) Api.revisions(props.slug, id).foreach(s.revs := _)
        }
      case None => show(s, None); pageTitle("QA を書く")
    }
  }
  LeaveGuard.install(() => dirty(s))
  // Ctrl（⌘）+ Enter で保存
  useEventListener[dom.KeyboardEvent](dom.document, "keydown") { e =>
    if (e.key == "Enter" && (e.ctrlKey || e.metaKey) && canEditNow(s) && !s.save.busy.v) { e.preventDefault(); save(s, props, again = false) }
  }
}

/** 最後の質問の欄に書いたら、次の空の欄を足す. */
def typedQ(s: State, q: QLine): Unit =
  if (s.qs.v.lastOption.exists(_.key == q.key) && q.text.v.trim.nonEmpty) s.qs := s.qs.v :+ line(s, "")

def removeQ(s: State, q: QLine): Unit = {
  val rest = s.qs.v.filterNot(_.key == q.key)
  s.qs := (if (rest.isEmpty) List(line(s, "")) else rest)
}

def toggleTag(s: State, id: UUID): Unit =
  s.tagSel := (if (s.tagSel.v.contains(id)) s.tagSel.v.filterNot(_ == id) else s.tagSel.v :+ id)

def newTag(s: State, props: Props): Unit = Dialog.prompt("新しいタグの名前", "", "作る") { n =>
  val color = Colors.palette(s.tags.v.size % Colors.palette.size)
  Toasts.report(Api.createTag(props.slug, TagReq(n, Some(color)))) { t => s.tags := s.tags.v :+ t; s.tagSel := s.tagSel.v :+ t.id }
}

def save(s: State, props: Props, again: Boolean): Unit = {
  val r = request(s)
  val f = props.entryId.fold(Api.createEntry(props.slug, r))(id => Api.updateEntry(props.slug, id, r))
  Toasts.report(s.save.run(f)) { e =>
    Toasts.show("保存しました")
    if (again) { show(s, None); s.saved := snapshot(s) }
    else { s.saved := snapshot(s); Router.go(Paths.database(props.slug) + "?q=" + Api.enc(e.questions.headOption.getOrElse(""))) }
  }
}

def remove(s: State, props: Props): Unit = props.entryId.foreach { id =>
  Dialog.confirm("この QA を削除しますか？（変更の履歴は残ります）", "削除する") {
    Toasts.report(Api.deleteEntry(props.slug, id)) { _ => s.saved := snapshot(s); Router.go(Paths.database(props.slug)) }
  }
}

def restore(s: State, r: RevisionDto): Unit = r.snapshot.foreach { e =>
  val keep = s.entry.v
  show(s, Some(e)); s.entry := keep; s.saved := ""
  Toasts.show("この版の内容を入れました。保存すると戻ります")
}

def actionLabel(a: String): String = a match {
  case "create" => "作成"
  case "update" => "変更"
  case "delete" => "削除"
  case "import" => "取り込み"
  case x => x
}

def editable(s: State) = s.db.mapC(_.exists(d => Role.atLeast(d.role, Role.Editor)))
def readonly(s: State) = computed(s.db.v.isDefined && !s.db.v.exists(d => Role.atLeast(d.role, Role.Editor)))
def entries(s: State) = s.entry.mapC(_.toList)
def catOpts(s: State) = s.cats.mapC(cs => Opt("", "（分類なし）") :: cs.map(c => Opt(c.id.toString, c.name)))
def tagClass(s: State, id: UUID) = s.tagSel.mapC(l => if (l.contains(id)) "chip active" else "chip")
def isNew(props: Props): Boolean = props.entryId.isEmpty
def dbName(s: State) = s.db.mapC(_.map(_.name).getOrElse(""))
</script>

<template>
  <div class="page narrow">
    <div class="crumbs small">
      <a :href="Paths.database(props.slug)" @click.prevent="Router.go(Paths.database(props.slug))">← {{ dbName(s) }}</a>
    </div>
    <div v-if="readonly(s)">
      <article v-for="e in entries(s)" class="panel">
        <h1 class="pre">{{ e.questions.headOption.getOrElse("") }}</h1>
        <p v-if="e.questions.size > 1" class="muted small">{{ e.questions.tail.mkString(" ／ ") }}</p>
        <div class="pre answer">{{ e.answer }}</div>
        <p v-if="e.note.nonEmpty" class="note pre">{{ e.note }}</p>
        <div class="row small">
          <span v-if="e.category.isDefined" class="badge">{{ e.category.map(_.name).getOrElse("") }}</span>
          <span v-for="t in e.tags" class="tag" :style="Fmt.tagStyle(t)">{{ t.name }}</span>
          <span class="grow"></span><span class="muted">{{ Fmt.ago(e.updatedAt) }}に更新</span>
        </div>
      </article>
    </div>
    <div v-if="editable(s)">
      <h1>{{ if (isNew(props)) "QA を書く" else "QA を直す" }}</h1>
      <section class="panel">
        <div class="field"><span>質問（同じ答えになる聞き方を、1つの欄に1つずつ）</span>
          <div v-for="q in s.qs" :key="q.key" class="row qline">
            <span class="mark">Q</span>
            <input type="text" v-model="q.text" @input="typedQ(s, q)" maxlength="1000" class="grow" placeholder="例: パスワードを忘れたときは？">
            <button class="ghost small" title="この欄を消す" @click="removeQ(s, q)">×</button>
          </div>
        </div>
        <label class="field"><span>回答</span><textarea v-model="s.answer" rows="8" maxlength="20000" placeholder="回答（改行はそのまま出ます）"></textarea></label>
        <label class="field"><span>補足（見る人にも出ます。関連する手順・リンクなど）</span><textarea v-model="s.note" rows="3" maxlength="20000"></textarea></label>
        <label class="field"><span>🔒 メモ（編集者だけが見られます。根拠・担当・更新の予定など）</span><textarea v-model="s.memo" rows="3" maxlength="20000"></textarea></label>
      </section>
      <section class="panel">
        <div class="field"><span>分類</span><Combo :bind="Some(s.cat)" :live="Some(catOpts(s))" placeholder="分類" /></div>
        <div class="field"><span>タグ</span>
          <div class="chips">
            <button v-for="t in s.tags" :key="t.id" :class="tagClass(s, t.id)" :style="Fmt.tagStyle(t)" @click="toggleTag(s, t.id)"><span class="tag-dot"></span>{{ t.name }}</button>
            <button class="chip" @click="newTag(s, props)">＋ タグ</button>
          </div>
        </div>
        <div class="field"><span>状態</span>
          <div class="chips">
            <button :class='s.status.mapC(v => if (v == EntryStatus.Published) "chip active" else "chip")' @click="s.status := EntryStatus.Published">公開（見る人全員に出す）</button>
            <button :class='s.status.mapC(v => if (v == EntryStatus.Draft) "chip active" else "chip")' @click="s.status := EntryStatus.Draft">下書き（編集者だけ）</button>
          </div>
        </div>
      </section>
      <div class="row bar">
        <button v-if="!isNew(props)" class="ghost danger" @click="remove(s, props)">削除</button>
        <span class="grow"></span>
        <button v-if="isNew(props)" :disabled="s.save.busy" @click="save(s, props, true)">保存して続けて書く</button>
        <button class="primary" :disabled="s.save.busy" @click="save(s, props, false)" title="Ctrl（⌘）+ Enter">保存</button>
      </div>
      <section v-if="s.revs.mapC(_.nonEmpty)" class="panel revs">
        <h2>変更の履歴</h2>
        <div v-for="r in s.revs" :key="r.id" class="row small rev">
          <Avatar :user="r.actor.map(Fmt.person)" :size="20" />
          <span>{{ r.actor.map(_.name).getOrElse("（不明）") }}</span>
          <span class="badge">{{ actionLabel(r.action) }}</span>
          <span class="muted grow">{{ Fmt.dateTime(r.at) }}</span>
          <button v-if="r.snapshot.isDefined" class="ghost small" @click="restore(s, r)">この版を入れる</button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.crumbs { margin-bottom: .6rem; }
.qline { margin-bottom: .35rem; }
.mark { flex: none; width: 1.5rem; height: 1.5rem; border-radius: 50%; display: inline-flex; align-items: center; justify-content: center;
  font-weight: 800; font-size: .8rem; border: 2px solid var(--accent); color: var(--accent); }
.tag-dot { display: inline-block; width: .55rem; height: .55rem; border-radius: 50%; background: var(--tag); margin-right: .3rem; }
.answer { margin: 1rem 0; line-height: 1.8; }
.note { padding: .5rem .7rem; background: var(--side); border-radius: 7px; font-size: .9rem; }
.bar { position: sticky; bottom: 0; background: var(--bg); padding: .7rem 0; border-top: 1px solid var(--line); margin-bottom: 1rem; }
.rev { padding: .3rem 0; border-top: 1px solid var(--line); }
</style>
