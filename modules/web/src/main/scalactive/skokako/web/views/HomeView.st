<script lang="scala">
import skokako.web.*
import skokako.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 見られる QA データベースの一覧. 管理者はここから新しいデータベースを作る.
case class State(dbs: AsyncState[List[DatabaseDto]], creating: RV[Boolean] = RV(false), name: RV[String] = RV(""),
                 slug: RV[String] = RV(""), vis: RV[String] = RV(Visibility.Restricted), create: ActionState = useAction())

def initState() = State(useAsync(Api.databases(), immediate = false))

def mounted(s: State): Unit = {
  pageTitle("QA データベース")
  s.dbs.reload().failed.foreach(Toasts.error)
}

def create(s: State): Unit =
  Toasts.report(s.create.run(Api.createDatabase(CreateDatabaseReq(s.name.v, s.slug.v, None, Some(s.vis.v))))) { d =>
    Router.go(Paths.settings(d.slug))
  }

def list(s: State) = s.dbs.data.mapC(_.getOrElse(Nil))
def empty(s: State) = s.dbs.data.mapC(_.exists(_.isEmpty))
def visOpts: List[(String, String)] = Visibility.all.map(v => v -> Visibility.label(v))
</script>

<template>
  <div class="page">
    <div class="row head">
      <h1 class="grow">QA データベース</h1>
      <button v-if="Store.isAdmin" class="primary" @click="s.creating := !s.creating.v">＋ 新しいデータベース</button>
    </div>
    <form v-if="s.creating" class="panel new" @submit.prevent="create(s)">
      <label class="field"><span>名前</span><input type="text" v-model="s.name" maxlength="100" placeholder="例: 社内ヘルプデスク FAQ" required></label>
      <label class="field"><span>URL の名前（英小文字・数字・ハイフン。/d/〇〇 になります）</span><input type="text" v-model="s.slug" maxlength="40" placeholder="helpdesk" pattern="[a-z0-9][a-z0-9-]*[a-z0-9]" required></label>
      <label class="field"><span>だれが見られるか（後から設定で変えられます）</span>
        <select v-model="s.vis"><option v-for="v in visOpts" :value="v._1">{{ v._2 }}</option></select></label>
      <div class="row"><span class="grow"></span><button type="button" class="ghost" @click="s.creating := false">やめる</button>
        <button type="submit" class="primary" :disabled="s.create.busy">作る</button></div>
    </form>
    <div v-if="empty(s)" class="empty card">
      <img :src='AppNames.logo("/logo.svg").v' alt="" height="96" class="brand-logo">
      <p v-if="Store.isAdmin">データベースはまだありません。「新しいデータベース」から作り、QA を書くか、Excel・CSV（qa-manager の書き出しも可）を取り込んでください。</p>
      <p v-else-if="Store.loggedIn">見られるデータベースはまだありません。管理者に、見る権利をもらってください。</p>
      <p v-else>公開しているデータベースはありません。社内の QA は、ログインすると見られます。</p>
      <button v-if="!Store.loggedIn.v" class="primary" @click="Store.login()">ログイン</button>
    </div>
    <div class="cards">
      <a v-for="d in list(s)" :key="d.id" class="card db" :href="Paths.database(d.slug)" @click.prevent="Router.go(Paths.database(d.slug))">
        <div class="row">
          <b class="grow name">{{ d.name }}</b>
          <span :class='"badge vis-" + d.visibility'>{{ Visibility.short(d.visibility) }}</span>
        </div>
        <p v-if="d.description.nonEmpty" class="muted small desc">{{ d.description }}</p>
        <div class="count"><span class="num">{{ d.entryCount }}</span> 件の QA</div>
        <div class="row muted small foot">
          <span class="grow">{{ d.role.map(Role.label).getOrElse("") }}</span>
          <span>{{ Fmt.ago(d.updatedAt) }}に更新</span>
        </div>
      </a>
    </div>
  </div>
</template>

<style scoped>
.head { margin-bottom: .8rem; }
.new { margin-bottom: 1rem; }
.cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(270px, 1fr)); gap: .9rem; }
.db { display: flex; flex-direction: column; gap: .35rem; color: var(--fg); border-top: 4px solid var(--accent); transition: box-shadow .15s, transform .15s; }
.db:hover { text-decoration: none; box-shadow: var(--shadow); transform: translateY(-1px); }
.name { overflow-wrap: anywhere; font-size: 1.02rem; }
.desc { margin: 0; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.num { font-size: 1.6rem; font-weight: 700; color: var(--accent); }
.foot { margin-top: .3rem; }
</style>
