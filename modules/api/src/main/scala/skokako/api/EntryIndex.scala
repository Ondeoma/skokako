package skokako.api

import cats.effect.*
import skokako.core.Search
import skokako.db.QaStore
import skokako.shared.EntryDto

import java.time.Instant
import java.util.UUID

/** 検索に使う QA と、比べるためにそろえた本文. */
final case class Indexed(entry: EntryDto, texts: List[String])

/**
 * データベースごとの QA を、そろえた本文付きでメモリに覚える（検索のたびに全 QA を DB から読み、そろえ直さない）.
 * 鍵はデータベースと「下書きも入れるか」. qa_database.updated_at（QA・分類・タグを変えるたびに進める）が覚えたときと違えば読み直す.
 * 各ノードで別々に覚えるが、updated_at を毎回 DB から読んで比べるので、ほかのノードの変更もすぐに効く.
 * 覚えるのは maxDatabases 個まで（超えたら、いちばん前に使ったものから捨てる）.
 */
final class EntryIndex(store: QaStore, maxDatabases: Int = 100) {

  private final case class Slot(updatedAt: Instant, items: Vector[Indexed], used: Long)

  private val slots = Ref.unsafe[IO, (Long, Map[(UUID, Boolean), Slot])]((0L, Map.empty))

  def items(dbId: UUID, updatedAt: Instant, drafts: Boolean): IO[Vector[Indexed]] = {
    val key = (dbId, drafts)
    slots.modify { case (tick, m) =>
      m.get(key).filter(_.updatedAt == updatedAt) match {
        case Some(s) => ((tick + 1, m.updated(key, s.copy(used = tick))), Some(s.items))
        case None => ((tick, m), None)
      }
    }.flatMap {
      case Some(items) => IO.pure(items)
      case None => store.entries(dbId, drafts).map(_.map(index).toVector).flatTap(items =>
          slots.update { case (tick, m) =>
            val added = m.updated(key, Slot(updatedAt, items, tick))
            val kept = if added.size <= maxDatabases then added else added - added.minBy(_._2.used)._1
            (tick + 1, kept)
          }
        )
    }
  }

  private def index(e: EntryDto): Indexed =
    Indexed(
      e,
      (e.questions ++ List(e.answer, e.note) ++ e.tags.map(_.name) ++ e.category.map(_.name)).map(Search.normalize)
    )
}
