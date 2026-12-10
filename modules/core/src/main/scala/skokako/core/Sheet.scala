package skokako.core

import skokako.shared.{EntryDto, EntryStatus}

/**
 * QA の表（取り込み・書き出し. Excel と CSV で同じ形）. 1 行目は見出し.
 * 列: 番号・分類・質問1..n・回答・補足・メモ・タグ1..n・状態.
 * qa-manager の書き出し（内部ID・システム・質問1..5・回答・備考・タグ1..5）もそのまま読める.
 */
object Sheet {

  val MaxRows = 5000

  private enum Col {
    case No, Category, Question, Answer, Note, Internal, Tag, Status, Ignore
  }

  private def colOf(header: String): Col = {
    val h = header.trim.replaceAll("[\\s　]+", "").replaceAll("[0-9０-９]+$", "").toLowerCase
    h match {
      case "番号" | "no" | "内部id" | "id" => Col.No
      case "分類" | "システム" | "カテゴリ" | "カテゴリー" | "category" => Col.Category
      case "質問" | "question" => Col.Question
      case "回答" | "answer" => Col.Answer
      case "補足" | "備考" | "note" => Col.Note
      case "メモ" | "内部メモ" | "internalnote" => Col.Internal
      case "タグ" | "tag" => Col.Tag
      case "状態" | "status" => Col.Status
      case _ => Col.Ignore
    }
  }

  /** 行を QA にする. 見出しに質問・回答の列がなければ Left. 各行は（行番号〈1 始まり. 見出しが 1〉, 結果）. */
  def parse(rows: List[List[String]]): Either[String, List[(Int, Either[String, ImportRow])]] =
    rows match {
      case Nil => Left("header")
      case header :: body =>
        val cols = header.map(colOf).zipWithIndex
        if (!cols.exists(_._1 == Col.Question) || !cols.exists(_._1 == Col.Answer)) Left("header")
        else
          Right(
            body.zipWithIndex.map { case (r, i) => (i + 2, r) }
              .filter(_._2.exists(_.trim.nonEmpty))
              .map { case (n, r) => n -> row(cols, r) }
          )
    }

  private def row(cols: List[(Col, Int)], r: List[String]): Either[String, ImportRow] = {
    def all(c: Col): List[String] = cols.filter(_._1 == c).map(x => r.lift(x._2).getOrElse("").trim).filter(_.nonEmpty)
    def one(c: Col): Option[String] = all(c).headOption
    val noText = one(Col.No)
    val no = noText.flatMap(t => t.stripSuffix(".0").toIntOption)
    val status = one(Col.Status).map {
      case "下書き" | EntryStatus.Draft => EntryStatus.Draft
      case _ => EntryStatus.Published
    }.getOrElse(EntryStatus.Published)
    val qs = all(Col.Question)
    val answer = one(Col.Answer).getOrElse("")
    if (noText.isDefined && !no.exists(_ > 0)) Left("番号は 1 以上の整数にしてください")
    else if (qs.isEmpty) Left("質問がありません")
    else if (answer.isEmpty) Left("回答がありません")
    else
      Entries.validate(qs, answer, one(Col.Note).getOrElse(""), one(Col.Internal).getOrElse(""))
        .map(_ =>
          ImportRow(
            no,
            one(Col.Category).map(_.take(100)),
            EntryData(None, qs, answer, one(Col.Note).getOrElse(""), one(Col.Internal).getOrElse(""), Nil, status),
            all(Col.Tag).map(_.take(50)).distinct
          )
        )
  }

  /** 書き出す表（見出しと行）. 質問・タグの列の数は、いちばん多い QA に合わせる（qa-manager に合わせて 5 列は出す）. */
  def render(entries: List[EntryDto], internal: Boolean): List[List[String]] = {
    val nq = (5 :: entries.map(_.questions.size)).max
    val nt = (5 :: entries.map(_.tags.size)).max
    val header = List("番号", "分類") ++ (1 to nq).map(i => s"質問$i") ++ List("回答", "補足") ++
      (if internal then List("メモ") else Nil) ++ (1 to nt).map(i => s"タグ$i") ++ List("状態")
    header :: entries.sortBy(_.no).map(e =>
      List(e.no.toString, e.category.fold("")(_.name)) ++ e.questions.padTo(nq, "") ++ List(e.answer, e.note) ++
        (if internal then List(e.internalNote.getOrElse("")) else Nil) ++ e.tags.map(_.name).padTo(nt, "") ++
        List(EntryStatus.label(e.status))
    )
  }
}

/** QA の中身の確かめ（画面からの保存と取り込みで同じ決まり）. */
object Entries {
  val MaxQuestions = 50
  val MaxQuestionLength = 1000
  val MaxText = 20000

  def validate(questions: List[String], answer: String, note: String, internal: String): Either[String, Unit] =
    if (questions.isEmpty || questions.size > MaxQuestions || questions.exists(_.length > MaxQuestionLength))
      Left("question")
    else if (answer.trim.isEmpty || answer.length > MaxText) Left("answer")
    else if (note.length > MaxText || internal.length > MaxText) Left("long")
    else Right(())
}

/** CSV（RFC 4180. 読むときは先頭の BOM を外す. 書くときは Excel で開けるよう BOM と CRLF を付ける）. */
object Csv {

  def parse(text: String): List[List[String]] = {
    val s = text.stripPrefix("﻿")
    val rows = List.newBuilder[List[String]]
    var row = List.newBuilder[String]
    val cell = new StringBuilder
    var quoted = false
    var i = 0
    def endCell(): Unit = { row += cell.toString; cell.clear() }
    def endRow(): Unit = { endCell(); rows += row.result(); row = List.newBuilder[String] }
    while (i < s.length) {
      val c = s.charAt(i)
      if (quoted) {
        if (c == '"') {
          if (i + 1 < s.length && s.charAt(i + 1) == '"') { cell.append('"'); i += 1 }
          else quoted = false
        } else cell.append(c)
      } else
        c match {
          case '"' => quoted = true
          case ',' => endCell()
          case '\r' => ()
          case '\n' => endRow()
          case _ => cell.append(c)
        }
      i += 1
    }
    if (cell.nonEmpty || s.nonEmpty && !s.endsWith("\n")) endRow()
    rows.result()
  }

  def render(rows: List[List[String]]): String =
    "﻿" + rows.map(_.map(quote).mkString(",")).mkString("", "\r\n", "\r\n")

  private def quote(v: String): String = {
    // 数式として読まれないよう、= + @ で始まる値は ' を前に付ける（CSV インジェクション）
    val safe = if (v.nonEmpty && "=+@".contains(v.head)) "'" + v else v
    if (safe.exists(c => c == ',' || c == '"' || c == '\n' || c == '\r')) "\"" + safe.replace("\"", "\"\"") + "\""
    else safe
  }
}
