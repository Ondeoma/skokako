package skokako.core

import java.text.Normalizer

/** 検索の一致の強さ. */
enum MatchLevel {
  case Exact, Fuzzy, Loose
}

/**
 * QA の検索（一致の強さは 3 段階）. 比べる前に、全角・半角（NFKC）、カタカナ・ひらがな、英字の大小、空白・改行をそろえる.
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
