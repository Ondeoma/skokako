package skokako.web

import skokako.shared.*

/** 表示の補助. */
object Fmt {

  // 日時の表示（2026/11/15 09:30・「3分前」）は sbirds-lib
  export sbirds.web.Dates.{ago, at, dateTime}

  /** 2026/11/15（日付だけ）. */
  def date(t: Timestamp): String = dateTime(t).take(10)

  /** アイコン（parts/Avatar）に出す人. */
  def person(u: UserBrief): Person = Person(u.id.toString, u.name, u.avatarUrl)

  /** タグの色（CSS の変数 --tag に渡す）. */
  def tagStyle(t: TagDto): String = s"--tag: ${t.color}"
}
