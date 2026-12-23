<script lang="scala">
import skokako.web.*
import skokako.web.parts.*
import skokako.shared.*

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 公開範囲（だれが見られ、だれが書けるか）の欄. データベースの設定と、管理画面で使う. 値は渡された RV を直接変える（保存は呼ぶ側）.
// 相手は、ユーザー（IdP の利用者から探す）か IdP のグループ（ログインした人の所属から候補を出す. 名前を直接入れてもよい）.
case class Props(vis: RV[String], access: RV[List[AccessDto]], admin: Boolean = false)

case class State(userOpts: RV[List[Opt]] = RV(Nil), groupOpts: RV[List[Opt]] = RV(Nil), groupName: RV[String] = RV(""),
                 role: RV[String] = RV(Role.Viewer)) {
  // Combo に渡す候補. 描画のたびに作ると、候補が届くたびに Combo が作り直されて入力した文字が消えるので、ここで1回だけ作る
  val userLive: CRV[List[Opt]] = userOpts.mapC(identity)
  val groupLive: CRV[List[Opt]] = groupOpts.mapC(identity)
}

def initState(p: Props) = State()

def findUsers(s: State, q: String): Unit =
  Api.users(q).foreach(us => s.userOpts := Opt.people(us.map(Fmt.person)))

def findGroups(s: State, q: String): Unit = {
  s.groupName := q
  Api.groups(q).foreach(gs => s.groupOpts := Opt.names(gs))
}

def addAccess(s: State, p: Props, kind: String, principal: String, label: String, avatar: Option[String] = None): Unit =
  if (principal.trim.nonEmpty && !p.access.v.exists(a => a.kind == kind && a.principal == principal))
    p.access := p.access.v :+ AccessDto(kind, principal.trim, label.trim, s.role.v, avatar)

def addUser(s: State, p: Props, id: String): Unit =
  s.userOpts.v.find(_.value == id).foreach(o => addAccess(s, p, PrincipalKind.User, id, o.label, o.user.flatMap(_.avatarUrl)))

def addGroup(s: State, p: Props, name: String): Unit = addAccess(s, p, PrincipalKind.Group, name, name)

def setRole(p: Props, a: AccessDto, role: String): Unit =
  p.access := p.access.v.map(x => if (x.kind == a.kind && x.principal == a.principal) x.copy(role = role) else x)

def removeAccess(p: Props, a: AccessDto): Unit =
  p.access := p.access.v.filterNot(x => x.kind == a.kind && x.principal == a.principal)

/** 管理画面から: 自分を加える（保存すると、通常の画面でも見えるようになる）. */
def meMissing(p: Props) =
  computed(p.admin && !p.access.v.exists(a => a.kind == PrincipalKind.User && Store.myId.exists(_.toString == a.principal)))

def addMe(s: State, p: Props): Unit =
  Store.me.v.foreach(m => addAccess(s, p, PrincipalKind.User, m.id.toString, m.name, m.avatarUrl))

def visOpts: List[(String, String)] = Visibility.all.map(v => v -> Visibility.label(v))
def roleOpts: List[(String, String)] = Role.all.map(r => r -> Role.label(r))
</script>

<template>
  <div>
    <div class="field"><span>だれが見られるか</span>
      <div class="chips">
        <button v-for="v in visOpts" :class='props.vis.mapC(x => if (x == v._1) "chip active" else "chip")' @click="props.vis := v._1">{{ v._2 }}</button>
      </div>
    </div>
    <p class="muted small">下の相手には、公開範囲にかかわらず役割の権利があります（閲覧: 見る、編集: QA を書く、管理: この設定も変える）。限定のデータベースは、ここにない人にはシステムの管理者にも見えません。</p>
    <table class="list">
      <tbody>
        <tr v-for="a in props.access" :key="a.kind + a.principal">
          <td class="who">
            <Avatar v-if="a.kind == PrincipalKind.User" :user="Some(Person(a.principal, a.label, a.avatarUrl))" :size="22" />
            <span v-else class="grp">👥</span>
            <span>{{ a.label }}</span>
          </td>
          <td><select :value="a.role" @change="setRole(props, a, Dom.value(event))"><option v-for="r in roleOpts" :value="r._1" :selected="r._1 == a.role">{{ r._2 }}</option></select></td>
          <td class="right"><button class="ghost small danger" @click="removeAccess(props, a)">外す</button></td>
        </tr>
      </tbody>
    </table>
    <div class="row add">
      <select v-model="s.role"><option v-for="r in roleOpts" :value="r._1">{{ r._2 }}</option></select>
      <div class="grow"><Combo :live="Some(s.userLive)" :keep="false" :filter="false" :onQuery="q => findUsers(s, q)" :onChange="v => addUser(s, props, v)" placeholder="ユーザーを加える…" /></div>
      <div class="grow"><Combo :live="Some(s.groupLive)" :keep="false" :filter="false" :onQuery="q => findGroups(s, q)" :onChange="v => addGroup(s, props, v)" placeholder="グループを加える…" /></div>
      <button class="small" title="入力したグループの名前をそのまま加える" @click="addGroup(s, props, s.groupName.v)">名前で加える</button>
    </div>
    <button v-if="meMissing(props)" class="small me" @click="addMe(s, props)">＋ 自分を加える</button>
  </div>
</template>

<style scoped>
.who { display: flex; align-items: center; gap: .4rem; }
.grp { width: 22px; text-align: center; }
.add { margin-top: .6rem; flex-wrap: wrap; }
.add .grow { min-width: 200px; }
.me { margin-top: .6rem; }
</style>
