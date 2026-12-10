package skokako.core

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

  private def formulaLike(v: String): Boolean =
    v.nonEmpty && ("=+@\t\r".contains(v.head) || v.head == '-' && v.length > 1 && !v(1).isWhitespace)

  private def quote(v: String): String = {
    // 数式として読まれないよう、= + @ タブ CR で始まる値と、- のあとに空白が続かない値は ' を前に付ける（CSV インジェクション.
    // 「- 」で始まる箇条書きは式にならないので、そのまま）
    val safe = if (formulaLike(v)) "'" + v else v
    if (safe.exists(c => c == ',' || c == '"' || c == '\n' || c == '\r')) "\"" + safe.replace("\"", "\"\"") + "\""
    else safe
  }
}
