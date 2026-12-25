<script lang="scala">
import skokako.web.*
import skokako.web.parts.*
import io.circe.syntax.*
import skokako.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 個人設定: 画面の色・APIキー（MCP）
case class State(keys: RV[List[ApiKeyDto]] = RV(Nil),
                 keyName: RV[String] = RV(""),
                 scopes: RV[List[String]] = RV(List("read", "write")),
                 days: RV[String] = RV("90"),
                 created: RV[Option[String]] = RV(None),
                 create: ActionState = useAction())

def initState() = State()

def mounted(s: State): Unit = {
  pageTitle("個人設定")
  loadKeys(s)
}

def meBrief = Store.me.mapC(_.map(m => Person(m.id.toString, m.name, m.avatarUrl)))
def myName = Store.me.mapC(_.map(_.name).getOrElse(""))
def myEmail = Store.me.mapC(_.flatMap(_.email).getOrElse(""))

def loadKeys(s: State): Unit = Api.get[List[ApiKeyDto]]("/api/me/api-keys").foreach(s.keys := _)

def createKey(s: State): Unit =
  s.create.run(Api.post[CreatedApiKeyDto]("/api/me/api-keys", CreateApiKeyReq(s.keyName.v, s.scopes.v, s.days.v.toIntOption).asJson)).foreach { r =>
    s.created := Some(r.key); s.keyName := ""; loadKeys(s)
  }

def revoke(s: State, k: ApiKeyDto): Unit =
  Dialog.confirm(s"APIキー「${k.name}」を失効させますか？使っているプログラム・AI は使えなくなります。") {
    Toasts.report(Api.delete(s"/api/me/api-keys/${k.id}"))(_ => loadKeys(s))
  }


def mcpCommand(s: State) = s.created.mapC(k => s"claude mcp add --transport http skokako ${Store.origin}/mcp --header \"Authorization: Bearer ${k.getOrElse("<APIキー>")}\"")
def via(k: ApiKeyDto): String = k.client.fold("")(c => s"（$c 連携）")
</script>

<template>
  <div class="page narrow">
    <h1>個人設定</h1>
    <section class="panel">
      <h2>プロフィール</h2>
      <div class="row avatar-row">
        <Avatar :user="meBrief.v" :size="64" />
        <div>
          <div><b>{{ myName }}</b></div>
          <div class="muted small">{{ myEmail }}</div>
        </div>
      </div>
      <p class="muted small">名前とアイコンは、ログインに使うサービス（{{ AppNames.of("sruru") }}）で登録したものです。{{ AppNames.of("sruru") }} で変えると、次にログインしたときに反映されます（アイコンを外したときも同じです）。</p>
    </section>

    <section class="panel">
      <h2>画面の表示</h2>
      <div class="field"><span>画面の色（この端末に記憶します）</span>
        <div class="chips">
          <button v-for="o in Theme.options" :class='Theme.current.mapC(c => if (c == o._1) "chip active" else "chip")' @click="Theme.set(o._1)">{{ o._2 }}</button>
        </div>
      </div>
      <TimeSettings />
    </section>

    <section class="panel">
      <h2>APIキー（REST API・MCP）</h2>
      <p class="muted small">プログラムや AI（MCP）から {{ AppNames.self }} を使うためのキーです。<code>Authorization: Bearer &lt;キー&gt;</code> で送ります。
        権限は「あなたの権限」と「キーのスコープ」の両方を満たす範囲です。</p>
      <form @submit.prevent="createKey(s)">
        <div class="row">
          <input type="text" v-model="s.keyName" placeholder="用途（例: Claude Code）" maxlength="100" class="grow">
          <select v-model="s.days"><option value="30">30日</option><option value="90">90日</option><option value="365">1年</option><option value="">無期限</option></select>
        </div>
        <div class="row scopes">
          <span class="small muted">スコープ:</span>
          <label class="small"><input type="checkbox" value="read" v-model="s.scopes"> 参照（read）</label>
          <label class="small"><input type="checkbox" value="write" v-model="s.scopes"> 作成・更新・削除（write）</label>
          <label v-if="Store.isAdmin" class="small"><input type="checkbox" value="admin" v-model="s.scopes"> 管理（admin）</label>
        </div>
        <p v-if="s.create.failed" class="error">{{ s.create.errorMessage }}</p>
        <button type="submit" class="primary">発行</button>
      </form>
      <div v-if="s.created.mapC(_.isDefined)" class="created">
        <p><b>APIキーを発行しました。</b>この画面を離れると二度と表示できません。安全な場所に保存してください。</p>
        <div class="row"><code class="grow keytext">{{ s.created.mapC(_.getOrElse("")) }}</code><button class="small" @click="Dom.copy(s.created.v.getOrElse(&quot;&quot;))">コピー</button></div>
        <p class="small">Claude Code から使う（MCP）:</p>
        <div class="row"><code class="grow keytext">{{ mcpCommand(s) }}</code><button class="small" @click="Dom.copy(mcpCommand(s).v)">コピー</button></div>
        <button class="small" @click="s.created := None">閉じる</button>
      </div>
      <div class="table-wrap keys">
        <table class="list">
          <thead><tr><th>用途</th><th>キー</th><th>スコープ</th><th>有効期限</th><th>最終使用</th><th></th></tr></thead>
          <tbody>
            <tr v-for="k in s.keys" :key="k.id">
              <td>{{ k.name }} <span class="muted small">{{ via(k) }}</span></td><td><code>{{ k.prefix }}…</code></td><td>{{ k.scopes.mkString(", ") }}</td>
              <td class="small">{{ k.expiresAt.map(Fmt.dateTime).getOrElse("無期限") }}</td>
              <td class="small" :title='k.lastUsedAt.map(Fmt.dateTime).getOrElse("")'>{{ k.lastUsedAt.map(Fmt.ago).getOrElse("未使用") }}</td>
              <td><button class="danger small" @click="revoke(s, k)">失効</button></td>
            </tr>
            <tr v-if="s.keys.mapC(_.isEmpty)"><td colspan="6" class="muted">発行済みの APIキーはありません</td></tr>
          </tbody>
        </table>
      </div>
      <p class="small muted">MCP のエンドポイント: <code>{{ Store.origin }}/mcp</code>（Streamable HTTP）。REST API の一覧は <a href="/api/endpoints" target="_blank">/api/endpoints</a>。</p>
    </section>
  </div>
</template>

<style scoped>
.avatar-row { margin-bottom: .8rem; gap: 1rem; }
.scopes { margin: .5rem 0; }
.created { border: 1px solid var(--ok); border-radius: 8px; padding: .8rem 1rem; margin: 1rem 0; background: color-mix(in srgb, var(--ok) 8%, transparent); }
.keytext { background: var(--side); padding: .3rem .5rem; border-radius: 5px; word-break: break-all; font-size: .8rem; }
.keys { margin-top: 1rem; }
</style>
