package skokako.shared

import io.circe.*

import java.util.UUID

// バックエンド(JVM)と画面(Scala.js)の両方で使う API の型。
// 日時は Timestamp（JVM では Instant）、日付は "yyyy-MM-dd" の文字列（Scala.js で java.time を使わないため）。

object ApiScope {
  val Read = "read"
  val Write = "write"
  val Admin = "admin"
  val all: List[String] = List(Read, Write, Admin)
}

// ------------------------------------------------------------------ ユーザー

final case class UserBrief(id: UUID, name: String, avatarUrl: Option[String], bot: Boolean = false)
  derives Encoder.AsObject, Decoder

final case class UserDto(id: UUID,
                         name: String,
                         email: Option[String],
                         avatarUrl: Option[String],
                         isAdmin: Boolean,
                         disabled: Boolean,
                         lastLoginAt: Option[Timestamp],
                         groups: List[String],
                         idpRevoked: Boolean = false) derives Encoder.AsObject, Decoder

final case class MeDto(id: UUID,
                       name: String,
                       email: Option[String],
                       avatarUrl: Option[String],
                       isAdmin: Boolean,
                       timezone: String,
                       via: String,
                       scopes: List[String],
                       appNames: Map[String, String] = Map.empty) derives Encoder.AsObject, Decoder

final case class UpdateUserReq(isAdmin: Option[Boolean], disabled: Option[Boolean]) derives Encoder.AsObject, Decoder

final case class ApiKeyDto(id: UUID,
                           name: String,
                           prefix: String,
                           scopes: List[String],
                           createdAt: Timestamp,
                           expiresAt: Option[Timestamp],
                           lastUsedAt: Option[Timestamp],
                           client: Option[String]) derives Encoder.AsObject, Decoder

final case class CreateApiKeyReq(name: String, scopes: List[String], expiresInDays: Option[Int])
  derives Encoder.AsObject, Decoder

final case class CreatedApiKeyDto(key: String, info: ApiKeyDto) derives Encoder.AsObject, Decoder

final case class AuditDto(id: Long,
                          at: Timestamp,
                          actor: Option[UserBrief],
                          via: String,
                          action: String,
                          target: Option[String],
                          detail: Json) derives Encoder.AsObject, Decoder

/**
 * 画面の初期設定. publicUrl は本来の URL（独自のドメインで開いたときに、ログインはこちらで行う）.
 * sso は IdP（sruru）の issuer と、このサービスの client_id（ゲストのときに sruru のアカウントを確かめる）.
 */
final case class ClientConfigDto(devLogin: Boolean,
                                 version: String,
                                 publicUrl: String,
                                 sso: Option[(String, String)] = None)
  derives Encoder.AsObject, Decoder

/** 開いているドメイン（Host）に結び付いた QA データベース（独自のドメインで運用するとき. なければ None）. */
final case class SiteDto(database: Option[String], name: Option[String]) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ QA データベース

/** だれが見られるか. public（ゲスト〈ログインしていない人〉も）・login（ログインした人全員）・restricted（許した人・グループだけ）. */
object Visibility {
  val Public = "public"
  val Login = "login"
  val Restricted = "restricted"
  val all: List[String] = List(Public, Login, Restricted)
  def label(s: String): String = s match {
    case Public => "公開（ゲストも見られる）"
    case Login => "ログインした人全員"
    case Restricted => "許した人・グループだけ"
    case _ => s
  }
  def short(s: String): String = s match {
    case Public => "公開"
    case Login => "社内"
    case Restricted => "限定"
    case _ => s
  }
}

/** データベースでの役割. viewer（見る）・editor（QA を書く）・manager（設定・公開範囲も変える）. 強い順に manager > editor > viewer. */
object Role {
  val Viewer = "viewer"
  val Editor = "editor"
  val Manager = "manager"
  val all: List[String] = List(Viewer, Editor, Manager)
  def rank(r: String): Int = r match {
    case Manager => 3
    case Editor => 2
    case Viewer => 1
    case _ => 0
  }
  def atLeast(r: Option[String], min: String): Boolean = r.exists(rank(_) >= rank(min))
  def max(a: Option[String], b: Option[String]): Option[String] = (a.toList ++ b.toList).maxByOption(rank)
  def label(r: String): String = r match {
    case Viewer => "閲覧"
    case Editor => "編集"
    case Manager => "管理"
    case _ => r
  }
}

/** 公開範囲の相手の種類. user（ユーザー. principal はユーザーの ID）・group（IdP のグループ. principal はグループの名前）. */
object PrincipalKind {
  val User = "user"
  val Group = "group"
}

/** QA の状態. published（公開. 見られる人全員に出る）・draft（下書き. 編集できる人だけ）. */
object EntryStatus {
  val Published = "published"
  val Draft = "draft"
  val all: List[String] = List(Published, Draft)
  def label(s: String): String = s match {
    case Published => "公開"
    case Draft => "下書き"
    case _ => s
  }
}

/** 見る権利・編集する権利を持つ相手. label はユーザーの名前・グループの名前（画面に出す）. */
final case class AccessDto(kind: String,
                           principal: String,
                           label: String,
                           role: String,
                           avatarUrl: Option[String] = None)
  derives Encoder.AsObject, Decoder

final case class AccessReq(kind: String, principal: String, role: String) derives Encoder.AsObject, Decoder

/** データベースの一覧・概要. role は自分の役割（ゲストや、公開範囲だけで見ているときは viewer）. */
final case class DatabaseDto(id: UUID,
                             slug: String,
                             name: String,
                             description: String,
                             visibility: String,
                             role: Option[String],
                             entryCount: Int,
                             updatedAt: Timestamp) derives Encoder.AsObject, Decoder

/** データベースの設定（manager だけ）. */
final case class DatabaseSettingsDto(database: DatabaseDto, access: List[AccessDto], domains: List[String])
  derives Encoder.AsObject, Decoder

/** 管理画面のデータベース（自分に見えないものも. people・groups は許した相手の数. visible: 自分も通常の画面で見えるか）. */
final case class AdminDatabaseDto(id: UUID,
                                  slug: String,
                                  name: String,
                                  visibility: String,
                                  people: Int,
                                  groups: Int,
                                  hasManager: Boolean,
                                  visible: Boolean) derives Encoder.AsObject, Decoder

/** 公開範囲と、許した相手（管理画面）. */
final case class DatabaseAccessDto(visibility: String, access: List[AccessDto]) derives Encoder.AsObject, Decoder
final case class DatabaseAccessReq(visibility: String, access: List[AccessReq]) derives Encoder.AsObject, Decoder

final case class CreateDatabaseReq(name: String,
                                   slug: String,
                                   description: Option[String] = None,
                                   visibility: Option[String] = None)
  derives Encoder.AsObject, Decoder

final case class UpdateDatabaseReq(name: Option[String] = None,
                                   slug: Option[String] = None,
                                   description: Option[String] = None,
                                   visibility: Option[String] = None,
                                   access: Option[List[AccessReq]] = None,
                                   domains: Option[List[String]] = None) derives Encoder.AsObject, Decoder

/** 分類（対象の製品・サービスなど）. count は見られる QA の数. */
final case class CategoryDto(id: UUID, name: String, sort: Int, count: Int = 0) derives Encoder.AsObject, Decoder

final case class CategoryReq(name: String, sort: Option[Int] = None) derives Encoder.AsObject, Decoder

final case class TagDto(id: UUID, name: String, color: String, count: Int = 0) derives Encoder.AsObject, Decoder

final case class TagReq(name: String, color: Option[String] = None) derives Encoder.AsObject, Decoder

final case class NamedRef(id: UUID, name: String) derives Encoder.AsObject, Decoder

/**
 * 1 件の QA（1 つの回答と、その答えになる質問の言い回し）. note は見る人にも出す補足、internalNote は編集できる人だけのメモ
 * （見る人には None で返す）. no はデータベースの中の通し番号（画面・取り込みで指す）.
 */
final case class EntryDto(id: UUID,
                          no: Int,
                          category: Option[NamedRef],
                          questions: List[String],
                          answer: String,
                          note: String,
                          internalNote: Option[String],
                          tags: List[TagDto],
                          status: String,
                          updatedAt: Timestamp,
                          updatedBy: Option[UserBrief],
                          // 前の版の変更の履歴（snapshot）には無いので Option
                          createdAt: Option[Timestamp] = None) derives Encoder.AsObject, Decoder

/** QA の一覧の並べ方（検索の sort）. 空（Relevance）は一致の強い順で、語が無ければ更新の新しい順. */
object EntrySort {
  val Relevance = ""
  val UpdatedDesc = "updated_desc"
  val UpdatedAsc = "updated_asc"
  val CreatedDesc = "created_desc"
  val CreatedAsc = "created_asc"
  val NoAsc = "no_asc"
  val NoDesc = "no_desc"

  /** 値と画面に出す名前（並べる順）. */
  val all: List[(String, String)] = List(
    Relevance -> "一致の強い順",
    UpdatedDesc -> "更新が新しい順",
    UpdatedAsc -> "更新が古い順",
    CreatedDesc -> "作成が新しい順",
    CreatedAsc -> "作成が古い順",
    NoAsc -> "番号の小さい順",
    NoDesc -> "番号の大きい順"
  )

  def valid(s: String): Boolean = all.exists(_._1 == s)

  /** 作成日時で並べるか（一覧に作成日を出すため）. */
  def byCreated(s: String): Boolean = s == CreatedDesc || s == CreatedAsc
}

final case class SaveEntryReq(categoryId: Option[UUID],
                              questions: List[String],
                              answer: String,
                              note: Option[String] = None,
                              internalNote: Option[String] = None,
                              tagIds: Option[List[UUID]] = None,
                              status: Option[String] = None) derives Encoder.AsObject, Decoder

/** 検索の結果. 一致の強い順に exact（そのまま含む）・fuzzy（文字が順に出てくる）・loose（2文字ずつのどれかが順に出てくる）. */
final case class SearchResultDto(exact: List[EntryDto], fuzzy: List[EntryDto], loose: List[EntryDto], total: Int)
  derives Encoder.AsObject, Decoder

/** 見られるデータベースをまとめて探した結果（データベースごと. 見つかったものだけ、一致の強いものが多い順）. */
final case class DatabaseHitsDto(slug: String, name: String, result: SearchResultDto) derives Encoder.AsObject, Decoder

/** QA の変更の履歴. snapshot は変更した後の中身（削除は None）. */
final case class RevisionDto(id: Long,
                             at: Timestamp,
                             actor: Option[UserBrief],
                             action: String,
                             snapshot: Option[EntryDto])
  derives Encoder.AsObject, Decoder

final case class ImportErrorDto(row: Int, message: String) derives Encoder.AsObject, Decoder

/** 取り込みの結果. skipped は今と同じ中身で書き換えなかった行. dryRun なら確かめただけで、何も変えていない. */
final case class ImportResultDto(created: Int,
                                 updated: Int,
                                 skipped: Int,
                                 errors: List[ImportErrorDto],
                                 dryRun: Boolean)
  derives Encoder.AsObject, Decoder

/** 画面の URL（サーバーと画面で同じ形を使う）. */
object Paths {
  def database(slug: String): String = s"/d/$slug"
  def entry(slug: String, id: UUID): String = s"/d/$slug/qa/$id"
  def newEntry(slug: String): String = s"/d/$slug/new"
  def settings(slug: String): String = s"/d/$slug/settings"
}

/** データベースの URL の名前（英小文字・数字・ハイフン. 2〜40文字. 先頭と末尾は英数字）. */
object Slug {
  private val Re = "^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$".r
  val Reserved: Set[String] = Set("new", "api", "admin", "settings", "login")
  def valid(s: String): Boolean = s.length >= 2 && Re.matches(s) && !Reserved.contains(s)
}

/** UUID の読み取り（サーバーと画面で同じもの. 読めなければ None）. */
object Uuids {
  def parse(s: String): Option[UUID] = scala.util.Try(UUID.fromString(s.trim)).toOption
}

/** 色（#rrggbb）. */
object Colors {
  private val Re = "^#[0-9a-fA-F]{6}$".r
  val palette: List[String] =
    List("#2E6FBF", "#1F8A84", "#33B679", "#E3A23A", "#E58A4E", "#D9534F", "#8E6CC8", "#6B7F93")
  def valid(s: String): Boolean = Re.matches(s)
}
