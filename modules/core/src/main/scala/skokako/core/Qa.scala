package skokako.core

import skokako.shared.{PrincipalKind, Role, Visibility}

import java.text.Normalizer

/** QA の中身（保存する形にそろえたもの）. */
final case class EntryData(category: Option[java.util.UUID],
                           questions: List[String],
                           answer: String,
                           note: String,
                           internalNote: String,
                           tagIds: List[java.util.UUID],
                           status: String)

/** 取り込みの 1 行. no があれば、その番号の QA を書き換える（なければその番号で新しく作る）. 分類・タグは名前. */
final case class ImportRow(no: Option[Int], category: Option[String], data: EntryData, tags: List[String])

/** データベースの見る権利・編集する権利を持つ相手（principal はユーザーの ID の文字列か、グループの名前）. */
final case class AccessRule(kind: String, principal: String, role: String)

/** データベースの公開範囲から、その人の役割を決める（純粋な関数）. */
object Access {

  /**
   * 役割. システム管理者は manager. 許した相手（本人・所属するグループ）の中でいちばん強い役割.
   * それがなくても、公開（public）ならだれでも、社内（login）ならログインした人は viewer. 見られなければ None.
   */
  def role(visibility: String, rules: List[AccessRule], who: Option[AuthSession]): Option[String] =
    who match {
      case Some(s) if s.isAdmin => Some(Role.Manager)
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

/** 検索の一致の強さ. */
enum MatchLevel {
  case Exact, Fuzzy, Loose
}

/**
 * QA の検索（qa-manager と同じ 3 段階）. 比べる前に、全角・半角（NFKC）、カタカナ・ひらがな、英字の大小、空白・改行をそろえる.
 * 空白で区切った語は、すべて一致したものだけを返す.
 *  - Exact: 語をそのまま含む
 *  - Fuzzy: 語の文字が、間に別の文字をはさんでも順に出てくる（「パスワード変更」で「パスワードの変更」も見つかる）
 *  - Loose: 語の 2 文字ずつのどれかが順に出てくる（言い回しが少し違うもの）
 */
object Search {

  /** 比べるためにそろえた文字列. */
  def normalize(s: String): String = {
    val n = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase
    val b = new StringBuilder(n.length)
    n.foreach { c =>
      // カタカナ（ァ〜ヶ）をひらがなに
      if (c >= 'ァ' && c <= 'ヶ') b.append((c - 0x60).toChar)
      else if (c == '\r' || c == '\n') ()
      else b.append(c)
    }
    b.toString.replaceAll("\\s+", " ").trim
  }

  /** 探す語（そろえた後、空白で区切る. 重いので20語まで）. */
  def terms(q: String): List[String] = normalize(q).split(' ').toList.filter(_.nonEmpty).distinct.take(20)

  private def subsequence(term: String, text: String): Boolean = {
    var i = 0
    var j = 0
    while (i < term.length && j < text.length) {
      if (term.charAt(i) == text.charAt(j)) i += 1
      j += 1
    }
    i == term.length
  }

  private def matches(level: MatchLevel, term: String, text: String): Boolean = level match {
    case MatchLevel.Exact => text.contains(term)
    case MatchLevel.Fuzzy => subsequence(term, text)
    case MatchLevel.Loose =>
      if (term.length <= 2) subsequence(term, text) else term.sliding(2).exists(subsequence(_, text))
  }

  /** そろえた本文（texts）のどれかに、すべての語が level で一致するか. */
  def matchAll(level: MatchLevel, ts: List[String], texts: List[String]): Boolean =
    ts.forall(t => texts.exists(matches(level, t, _)))

  /** いちばん強い一致の段階（どれにも一致しなければ None. 語がなければ Exact）. */
  def level(ts: List[String], texts: List[String]): Option[MatchLevel] =
    if (ts.isEmpty) Some(MatchLevel.Exact)
    else MatchLevel.values.find(l => matchAll(l, ts, texts))
}
