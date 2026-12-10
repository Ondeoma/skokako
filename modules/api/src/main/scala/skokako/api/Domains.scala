package skokako.api

/** 独自のドメインの名前. */
object Domains {
  private val Re = "^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$".r

  /** 小文字にし、ポートを外す（Host ヘッダー・入力の両方）. */
  def normalize(h: String): String = h.trim.toLowerCase.replaceAll(":\\d+$", "").stripSuffix(".")

  /** ホスト名の形か（localhost は開発用. 使えるかどうかは QaService が設定と合わせて決める）. */
  def valid(h: String): Boolean = Re.matches(h) || h == "localhost"
}
