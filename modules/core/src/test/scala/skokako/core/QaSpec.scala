package skokako.core

import munit.FunSuite
import skokako.shared.*

import java.util.UUID

/** 検索・公開範囲・表の変換（純粋な関数）. */
class QaSpec extends FunSuite {

  private def session(admin: Boolean = false, groups: List[String] = Nil): AuthSession = {
    val u = User(UUID.randomUUID(), "sub", "人", None, None, admin, false, "Asia/Tokyo")
    AuthSession(u, groups.map(g => Group(UUID.randomUUID(), g)), admin)
  }

  test("そろえる: 全角・半角、カタカナ・ひらがな、英字の大小、空白・改行") {
    assertEquals(Search.normalize("ＰＡＳＳ　ワード\n変更  ｶﾞｲﾄﾞ"), "pass わーど変更 がいど")
    assertEquals(Search.terms("  パスワード　変更 "), List("ぱすわーど", "変更"))
  }

  test("検索: そのまま含む > 文字が順に出てくる > 2文字ずつのどれかが出てくる") {
    val texts = List("パスワードの変更方法を教えてください").map(Search.normalize)
    assertEquals(Search.level(Search.terms("パスワード"), texts), Some(MatchLevel.Exact))
    assertEquals(Search.level(Search.terms("パスワード変更"), texts), Some(MatchLevel.Fuzzy))
    assertEquals(Search.level(Search.terms("暗証変更"), texts), Some(MatchLevel.Loose))
    assertEquals(Search.level(Search.terms("経費"), texts), None)
    // 語はすべて一致したものだけ（どれか 1 つの本文に一致すればよい）
    assertEquals(Search.level(Search.terms("ぱすわーど 方法"), texts), Some(MatchLevel.Exact))
    assertEquals(Search.level(Search.terms("パスワード 経費"), texts), None)
    assertEquals(Search.level(Nil, texts), Some(MatchLevel.Exact))
  }

  test("公開範囲: 公開はゲストも、社内はログインした人、限定は許した人・グループと管理者") {
    val me = session(groups = List("sales"))
    val rules = List(AccessRule(PrincipalKind.Group, "sales", Role.Editor))
    assertEquals(Access.role(Visibility.Public, Nil, None), Some(Role.Viewer))
    assertEquals(Access.role(Visibility.Login, Nil, None), None)
    assertEquals(Access.role(Visibility.Login, Nil, Some(session())), Some(Role.Viewer))
    assertEquals(Access.role(Visibility.Restricted, Nil, Some(session())), None)
    assertEquals(Access.role(Visibility.Restricted, rules, Some(me)), Some(Role.Editor))
    assertEquals(Access.role(Visibility.Restricted, Nil, Some(session(admin = true))), Some(Role.Manager))
    // 本人とグループの両方にあれば、強いほう
    val both = rules :+ AccessRule(PrincipalKind.User, me.user.id.toString, Role.Manager)
    assertEquals(Access.role(Visibility.Restricted, both, Some(me)), Some(Role.Manager))
    // 公開でも、許した役割があればそれを使う
    assertEquals(Access.role(Visibility.Public, rules, Some(me)), Some(Role.Editor))
  }

  test("表: qa-manager の書き出しの見出しで読める。空の行は飛ばし、誤りは行番号つき") {
    val rows = List(
      List("内部ID", "システム", "質問1", "質問2", "回答", "備考", "タグ1", "タグ2"),
      List("12", "経費", "交通費は？", "", "月末に申請", "補足", "よくある", "よくある"),
      List("", "", "", "", "", "", "", ""),
      List("", "", "回答のない質問", "", "", "", "", ""),
      List("abc", "", "質問", "", "回答", "", "", "")
    )
    val parsed = Sheet.parse(rows).toOption.get
    assertEquals(parsed.map(_._1), List(2, 4, 5))
    val first = parsed.head._2.toOption.get
    assertEquals(
      (first.no, first.category, first.data.questions, first.data.answer, first.data.note, first.tags),
      (Some(12), Some("経費"), List("交通費は？"), "月末に申請", "補足", List("よくある"))
    )
    assertEquals(parsed(1)._2, Left("回答がありません"))
    assert(parsed(2)._2.isLeft)
    assert(Sheet.parse(List(List("番号", "回答"))).isLeft)
  }

  test("表: 書き出したものを読み直すと同じ中身になる（見る人にはメモを出さない）") {
    val e = EntryDto(
      UUID.randomUUID(),
      3,
      Some(NamedRef(UUID.randomUUID(), "勤怠")),
      List("有給は？", "休みの申請"),
      "前日までに",
      "補足",
      Some("内部のメモ"),
      List(TagDto(UUID.randomUUID(), "人事", "#2E6FBF")),
      EntryStatus.Draft,
      java.time.Instant.now(),
      None
    )
    val editor = Sheet.render(List(e), internal = true)
    assert(editor.head.contains("メモ"))
    val back = Sheet.parse(Csv.parse(Csv.render(editor))).toOption.get.head._2.toOption.get
    assertEquals(
      (back.no, back.category, back.data.questions, back.data.internalNote, back.tags, back.data.status),
      (Some(3), Some("勤怠"), e.questions, "内部のメモ", List("人事"), EntryStatus.Draft)
    )
    assert(!Sheet.render(List(e), internal = false).flatten.contains("内部のメモ"))
  }

  test("CSV: 引用符・カンマ・改行・BOM、数式になる値の先頭") {
    val rows = List(List("a,b", "c\"d", "改\n行"), List("=1+1", "x", ""))
    val text = Csv.render(rows)
    assert(text.startsWith("﻿"))
    assertEquals(Csv.parse(text), List(List("a,b", "c\"d", "改\n行"), List("'=1+1", "x", "")))
  }
}
