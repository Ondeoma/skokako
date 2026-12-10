package skokako.core

import skokako.shared.{EntryDto, EntryStatus}

/**
 * 取り込みの 1 行. no があれば、その番号の QA を書き換える（なければその番号で新しく作る）. 分類・タグは名前.
 * Option の項目は、表にその列が無ければ None. 書き換えるときは今の値を残し、作るときは空（状態は公開）にする
 * （見る人として書き出した表〈メモの列なし〉を取り込み直しても、メモが消えたり下書きが公開になったりしない）.
 * 列があって中身が空なら、空にする（分類は Some(None)）.
 */
final case class ImportRow(no: Option[Int],
                           questions: List[String],
                           answer: String,
                           category: Option[Option[String]] = None,
                           note: Option[String] = None,
                           internalNote: Option[String] = None,
                           tags: Option[List[String]] = None,
                           status: Option[String] = None)

/** 取り込む中身（今の QA と合わせた後. 分類・タグは名前）. */
final case class ImportEntry(category: Option[String],
                             questions: List[String],
                             answer: String,
                             note: String,
                             internalNote: String,
                             tags: List[String],
                             status: String) {
  def data: EntryData = EntryData(None, questions, answer, note, internalNote, Nil, status)
}

/** 取り込みの組み立て（純粋な関数）. */
object Imports {

  /** 行と今の QA（同じ番号のもの）から、取り込む中身を決める. */
  def resolve(r: ImportRow, cur: Option[EntryDto]): ImportEntry =
    ImportEntry(
      r.category.getOrElse(cur.flatMap(_.category.map(_.name))),
      r.questions,
      r.answer,
      r.note.getOrElse(cur.fold("")(_.note)),
      r.internalNote.getOrElse(cur.flatMap(_.internalNote).getOrElse("")),
      r.tags.getOrElse(cur.fold(Nil)(_.tags.map(_.name))),
      r.status.getOrElse(cur.fold(EntryStatus.Published)(_.status))
    )

  /** 今の QA と同じ中身か（同じなら書き換えず、履歴も足さない）. */
  def same(e: ImportEntry, cur: EntryDto): Boolean =
    e.category == cur.category.map(_.name) && e.questions == cur.questions && e.answer == cur.answer &&
      e.note == cur.note && cur.internalNote.contains(e.internalNote) && e.tags.toSet == cur.tags.map(_.name).toSet &&
      e.status == cur.status

  /** 1 行をどうするか. */
  enum Step {
    case Create(no: Option[Int], entry: ImportEntry)
    case Update(id: java.util.UUID, entry: ImportEntry)
    case Skip
  }

  /** 行ごとの手順（existing は番号ごとの今の QA）. */
  def plan(rows: List[ImportRow], existing: Map[Int, EntryDto]): List[Step] =
    rows.map { r =>
      val cur = r.no.flatMap(existing.get)
      val e = resolve(r, cur)
      cur match {
        case Some(c) if same(e, c) => Step.Skip
        case Some(c) => Step.Update(c.id, e)
        case None => Step.Create(r.no, e)
      }
    }

  /** （作る数, 書き換える数, 変わらない数）. */
  def counts(steps: List[Step]): (Int, Int, Int) =
    (
      steps.count(_.isInstanceOf[Step.Create]),
      steps.count(_.isInstanceOf[Step.Update]),
      steps.count(_ == Step.Skip)
    )
}
