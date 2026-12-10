package skokako.core

import skokako.shared.{PrincipalKind, Role, Visibility}

/** QA の中身（保存する形にそろえたもの）. */
final case class EntryData(category: Option[java.util.UUID],
                           questions: List[String],
                           answer: String,
                           note: String,
                           internalNote: String,
                           tagIds: List[java.util.UUID],
                           status: String)

/** データベースの見る権利・編集する権利を持つ相手（principal はユーザーの ID の文字列か、グループの名前）. */
final case class AccessRule(kind: String, principal: String, role: String)

/** データベースの公開範囲から、その人の役割を決める（純粋な関数）. */
object Access {

  /**
   * 役割. システム管理者は manager（Cookie のセッションか admin スコープのキーのときだけ. ほかのキーではふつうの利用者と同じ）.
   * 許した相手（本人・所属するグループ）の中でいちばん強い役割.
   * それがなくても、公開（public）ならだれでも、社内（login）ならログインした人は viewer. 見られなければ None.
   */
  def role(visibility: String, rules: List[AccessRule], who: Option[AuthSession]): Option[String] =
    who match {
      case Some(s) if s.canAdmin => Some(Role.Manager)
      case _ =>
        val granted = who.toList.flatMap { s =>
          val groups = s.groups.map(_.name).toSet
          rules.filter(r =>
            (r.kind == PrincipalKind.User && r.principal == s.user.id.toString) ||
              (r.kind == PrincipalKind.Group && groups.contains(r.principal))
          ).map(_.role)
        }.maxByOption(Role.rank)
        val base = visibility match {
          case Visibility.Public => Some(Role.Viewer)
          case Visibility.Login if who.isDefined => Some(Role.Viewer)
          case _ => None
        }
        Role.max(granted, base)
    }
}
