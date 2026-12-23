<script lang="scala">
import skokako.web.*
import skokako.web.parts.*
import skokako.shared.*
import io.circe.syntax.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 管理（システム管理者）: すべてのデータベースの名前と公開範囲. 自分に見えないものも扱える（QA の中身は出さない）.
case class State(dbs: RV[List[AdminDatabaseDto]] = RV(Nil), q: RV[String] = RV(""), hiddenOnly: RV[Boolean] = RV(false),
                 editing: RV[Option[AdminDatabaseDto]] = RV(None), vis: RV[String] = RV(Visibility.Restricted),
                 access: RV[List[AccessDto]] = RV(Nil), save: ActionState = useAction())

def initState() = State()

def load(s: State): Unit = Toasts.report(Api.get[List[AdminDatabaseDto]]("/api/admin/databases"))(s.dbs := _)

def mounted(s: State): Unit = load(s)

def accessUrl(d: AdminDatabaseDto): String = s"/api/admin/databases/${Api.seg(d.slug)}/access"

def open(s: State, d: AdminDatabaseDto): Unit = Toasts.report(Api.get[DatabaseAccessDto](accessUrl(d))) { a =>
  s.vis := a.visibility; s.access := a.access; s.editing := Some(d)
}

def save(s: State, d: AdminDatabaseDto): Unit = {
  val r = DatabaseAccessReq(s.vis.v, s.access.v.map(a => AccessReq(a.kind, a.principal, a.role)))
  Toasts.report(s.save.run(Api.putUnit(accessUrl(d), r.asJson))) { _ => s.editing := None; load(s); Toasts.show("保存しました") }
}

def shown(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  s.dbs.v.filter(d => (!s.hiddenOnly.v || !d.visible) && (q.isEmpty || (d.name + " " + d.slug).toLowerCase.contains(q)))
}

def members(d: AdminDatabaseDto): String =
  List(Option.when(d.people > 0)(s"${d.people}人"), Option.when(d.groups > 0)(s"${d.groups}グループ")).flatten.mkString("・")
</script>

<template>
  <div>
    <p class="muted small">自分に見えないものも含めた、すべてのデータベースです。ここでは名前と公開範囲だけを扱います。
      QA を見る必要があるときは「公開範囲」で自分を加えてください（変更は監査ログに残ります）。</p>
    <div class="row filter">
      <input type="search" v-model="s.q" placeholder="名前で絞り込み" class="grow">
      <label class="small"><input type="checkbox" v-model="s.hiddenOnly"> 自分に見えないものだけ</label>
    </div>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>名前</th><th>だれが見られるか</th><th>許した相手</th><th></th></tr></thead>
        <tbody>
          <tr v-for="d in shown(s)" :key="d.id">
            <td><a v-if="d.visible" :href="Paths.database(d.slug)" @click.prevent="Router.go(Paths.database(d.slug))">{{ d.name }}</a><span v-else>{{ d.name }}</span>
              <span v-if="!d.visible" class="badge">自分には見えない</span><span v-if="!d.hasManager" class="badge">管理する人がいない</span></td>
            <td class="small">{{ Visibility.short(d.visibility) }}</td>
            <td class="small">{{ members(d) }}</td>
            <td class="right"><button class="small" @click="open(s, d)">公開範囲</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <Modal v-for="d in s.editing.mapC(_.toList)" :key="d.id.toString" :onClose="_ => s.editing := None">
      <h2>{{ d.name }} の公開範囲</h2>
      <AccessEditor :vis="s.vis" :access="s.access" :admin="true" />
      <div class="actions"><button type="button" class="ghost" @click="s.editing := None">やめる</button>
        <button class="primary" :disabled="s.save.busy" @click="save(s, d)">保存</button></div>
    </Modal>
  </div>
</template>

<style scoped>
.filter { margin-bottom: .6rem; }
</style>
