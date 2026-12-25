package skokako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import sbirds.auth.IdpProfile
import skokako.core.*
import skokako.shared.*

import java.time.Instant
import java.util.UUID

/** ユーザー・グループ・セッション・ログイン途中の状態・APIキー。 */
final class UserStore(xa: Transactor[IO]) extends SessionTxStore(xa)
  with sbirds.db.ApiKeys
  with sbirds.db.UserAdmin
  with sbirds.db.UserGroups {

  private val userCols = fr"u.id, u.sub, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.timezone"

  // ---------------------------------------------------------------- ユーザー

  /**
   * ログイン時に作成・更新する。アイコン（avatar）は IdP（sruru）で登録したもの（picture）をそのまま写す。IdP で外されていたら（None）こちらも外す。
   * timezone は新しく作るときだけ使う。
   * ログインできた（IdP が使ってよいと判断した）ので、IdP で止めた印は外す（管理者が付けた disabled は変えない）。
   */
  def upsert(sub: String,
             name: String,
             email: Option[String],
             avatar: Option[String],
             timezone: String = "Asia/Tokyo"): IO[User] = tx(
    sql"""insert into app_user (id, sub, name, email, avatar_url, timezone, last_login_at)
          values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, $timezone, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email, avatar_url = excluded.avatar_url,
            last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          returning id, sub, name, email, avatar_url, is_admin, disabled, timezone""".query[User].unique
  )

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  def findC(id: UUID): ConnectionIO[Option[User]] =
    (fr"select" ++ userCols ++ fr"from app_user u where u.id = $id").query[User].option

  /** ログインした人の所属から知っている IdP のグループの名前（公開範囲の候補. q で絞る）. */
  def groupNames(q: Option[String], limit: Int = 50): IO[List[String]] = tx(
    (fr"select name from user_group where true" ++
      q.map(_.trim).filter(_.nonEmpty).fold(Fragment.empty)(s => fr"and name ilike ${Sql.containing(s)}") ++
      fr"order by name limit $limit").query[String].to[List]
  )

  /** 一覧（管理画面・編集できる人の候補）。q で名前・メールアドレスを絞る。 */
  def list(q: Option[String], includeDisabled: Boolean, limit: Int = 500): IO[List[UserDto]] = tx {
    val where = List(
      q.map(_.trim).filter(_.nonEmpty).map(s =>
        fr"(u.name ilike ${Sql.containing(s)} or u.email ilike ${Sql.containing(s)})"
      ),
      Option.when(!includeDisabled)(fr"not u.disabled and u.idp_revoked_at is null")
    ).flatten
    (fr"""select u.id, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.last_login_at, u.idp_revoked_at is not null,
                 coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')
          from app_user u""" ++ Sql.whereAnd(where) ++ fr"order by u.name limit $limit")
      .query[(UUID, String, Option[String], Option[String], Boolean, Boolean, Option[Instant], Boolean, List[String])]
      .map((id, n, e, a, ad, d, l, r, g) => UserDto(id, n, e, a, ad, d, l, g, r)).to[List]
  }

  // ---------------------------------------------------------------- IdP で使えなくなった人（IdpUserEvents）

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql()

  /** IdP で止める. 印を付け（最初の時刻を残す）、画面のセッションを消す. その人がいなければ何もしない. */
  def idpRevoke(sub: String, reason: String): IO[Unit] = tx(idp.revoke(sub, reason)).void

  /** IdP で戻す. IdP で止めた印だけを外す（管理者が付けた disabled は変えない）. */
  def idpRestore(sub: String): IO[Unit] = tx(idp.restore(sub)).void

  /** IdP で値が変わった: 名前・メールアドレス・アイコンの URL を合わせる（無い値は今のまま. 知らない sub は何もしない）. */
  def updateFromIdp(sub: String, p: IdpProfile): IO[Unit] = tx(idp.update(sub, p)).void

  /** IdP との照らし合わせの対象（利用者の sub. 止めた人も含む. 開発用のログインの人は除く）. */
  def oidcSubs: IO[List[String]] = tx(idp.subs())

  // ---------------------------------------------------------------- セッション

  def createSession(hash: Array[Byte], userId: UUID, expires: Instant, claims: Option[String] = None): IO[Unit] = tx(
    sessions.create(hash, userId, expires, claims)
  )

  /** ユーザーと所属するグループを1回で読む列（u は app_user。グループは名前の順）。 */
  private val userWithGroups = userCols ++
    fr""",
    coalesce((select array_agg(g.id order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
    coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')"""

  private def withGroups(u: User, ids: List[UUID], names: List[String]): (User, List[Group]) =
    (u, ids.zip(names).map(Group(_, _)))

  def findSession(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group])]] = tx(
    sessions.owner[(User, List[UUID], List[String])](
      hash,
      now,
      userWithGroups,
      Some(fr"not u.disabled and u.idp_revoked_at is null")
    ).map(_.map(withGroups))
  )

  /** IdP の sub の、使える利用者と所属（無効・IdP で止めた人は除く）。MCP の OAuth のトークンの持ち主を引く。 */
  def usableBySub(sub: String): IO[Option[(User, List[Group])]] = tx(
    (fr"select" ++ userWithGroups ++
      fr"from app_user u where u.sub = $sub and not u.disabled and u.idp_revoked_at is null")
      .query[(User, List[UUID], List[String])].option.map(_.map(withGroups))
  )

  /** セッションがまだ有効か（ユーザーが無効にされて〈IdP で止められて〉いないか）だけを確かめる（開いたままの SSE の確認用。グループは読まない）。 */
  def sessionAlive(hash: Array[Byte], now: Instant): IO[Boolean] = tx(
    sql"""select exists(select 1 from session s join app_user u on u.id = s.user_id
          where s.token_hash = $hash and s.expires_at > $now and not u.disabled and u.idp_revoked_at is null)""".query[
      Boolean
    ].unique
  )

  def purgeExpired(now: Instant): IO[Unit] = tx(sessions.purge(now).void)

  // ---------------------------------------------------------------- APIキー

  def createKey(userId: UUID,
                name: String,
                prefix: String,
                hash: Array[Byte],
                scopes: List[String],
                expires: Option[Instant]): IO[ApiKeyDto] = tx(
    sql"""insert into api_key (id, user_id, name, prefix, key_hash, scopes, expires_at)
          values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, ${scopes.toArray}, $expires)
          returning id, name, prefix, scopes, created_at, expires_at, last_used_at, oauth_client""".query[ApiKeyDto].unique
  )

  def keys(userId: UUID): IO[List[ApiKeyDto]] = tx(
    sql"""select id, name, prefix, scopes, created_at, expires_at, last_used_at, oauth_client from api_key
          where user_id = $userId and revoked_at is null order by created_at desc""".query[ApiKeyDto].to[List]
  )

  /** 有効なキー（ユーザー・グループ・キーの ID・スコープ・クライアント）。最終使用日時は1分単位で記録する。 */
  def findKey(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group], UUID, List[String], Option[String])]] =
    tx(
      (fr"select k.id, k.scopes, k.oauth_client," ++ userWithGroups ++
        fr"""from api_key k join app_user u on u.id = k.user_id
      where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and not u.disabled
      and u.idp_revoked_at is null""")
        .query[(UUID, List[String], Option[String], User, List[UUID], List[String])].option.flatMap {
          case None => none.pure[ConnectionIO]
          case Some((kid, scopes, client, u, gids, gnames)) =>
            val (user, gs) = withGroups(u, gids, gnames)
            touchKey(kid, now).as(Some((user, gs, kid, scopes, client)))
        }
    )

  /** キーがまだ有効か（失効・期限切れ・ユーザーの無効化・IdP での停止）だけを確かめる（開いたままの SSE の確認用）。 */
  def keyAlive(hash: Array[Byte], now: Instant): IO[Boolean] = tx(
    sql"""select exists(select 1 from api_key k join app_user u on u.id = k.user_id
          where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and not u.disabled
      and u.idp_revoked_at is null)"""
      .query[Boolean].unique
  )
}
