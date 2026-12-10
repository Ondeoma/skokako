-- skokako のスキーマ
-- 適用済みのマイグレーションは書き換えないこと。変更は新しい番号の V<n>__*.sql を追加する。

-- ------------------------------------------------------------------ ユーザー・認証

create table app_user (
  id            uuid primary key,
  sub           text not null unique,            -- OIDC の sub
  name          text not null,
  email         text,
  avatar_url    text,                            -- IdP（sruru）で登録したアイコン。ログインのたびに写す（外されたら外す）
  is_admin      boolean not null default false,  -- 画面で付けた管理者権限（ADMIN_GROUPS の所属者は別途管理者）
  disabled      boolean not null default false,
  timezone      text not null default 'Asia/Tokyo',
  created_at    timestamptz not null default now(),
  last_login_at timestamptz
);

create table user_group (
  id   uuid primary key,
  name text not null unique
);

create table group_member (
  group_id uuid not null references user_group(id) on delete cascade,
  user_id  uuid not null references app_user(id) on delete cascade,
  primary key (group_id, user_id)
);

-- セッションは DB に置く（複数ノードのどこに来てもよい）
create table session (
  token_hash bytea primary key,
  user_id    uuid not null references app_user(id) on delete cascade,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  id_token   text                                -- IdP からもログアウトするときに渡す id_token_hint（OIDC でログインしたセッションだけ）
);
create index session_expires_idx on session (expires_at);

-- OIDC のログイン途中の状態（複数ノードのどこに戻ってきてもよいよう DB に置く）
create table login_state (
  state      text primary key,
  verifier   text not null,
  nonce      text not null,
  return_to  text not null default '/',
  created_at timestamptz not null default now()
);

create table api_key (
  id           uuid primary key,
  user_id      uuid not null references app_user(id) on delete cascade,
  name         text not null,
  prefix       text not null,                    -- 画面に出す先頭部分（skokako_xxxx）
  key_hash     bytea not null unique,
  scopes       text[] not null,                  -- read / write / admin
  created_at   timestamptz not null default now(),
  expires_at   timestamptz,
  last_used_at timestamptz,
  revoked_at   timestamptz,
  oauth_client text                              -- 外部サービスへの認可で発行したキーのクライアント（許可し直したら前のキーを失効させる）
);
create index api_key_user_idx on api_key (user_id);
create index api_key_oauth_idx on api_key (user_id, oauth_client) where oauth_client is not null;

-- ------------------------------------------------------------------ QA データベース

-- QA データベース（質問と回答集のまとまり）. visibility: public（ゲストも見られる）・login（ログインした人全員）・restricted（許した相手だけ）
create table qa_database (
  id          uuid primary key,
  slug        text not null unique,              -- URL の名前（/d/<slug>）
  name        text not null,
  description text not null default '',
  visibility  text not null default 'restricted' check (visibility in ('public', 'login', 'restricted')),
  next_no     int not null default 1,            -- QA の通し番号の次の値
  created_by  uuid references app_user(id) on delete set null,
  created_at  timestamptz not null default now(),
  updated_at  timestamptz not null default now()
);

-- 見る・編集する権利（ユーザー〈principal はユーザーの ID〉か IdP のグループ〈principal はグループの名前〉）
create table qa_access (
  database_id uuid not null references qa_database(id) on delete cascade,
  kind        text not null check (kind in ('user', 'group')),
  principal   text not null,
  role        text not null check (role in ('viewer', 'editor', 'manager')),
  primary key (database_id, kind, principal)
);
create index qa_access_principal_idx on qa_access (kind, principal);

-- 独自のドメイン（そのドメインで開くと、このデータベースを最初に出す）
create table qa_domain (
  host        text primary key,                  -- 小文字. ポートは含めない
  database_id uuid not null references qa_database(id) on delete cascade
);
create index qa_domain_db_idx on qa_domain (database_id);

-- 分類（qa-manager の「システム」. 対象の製品・サービスなど）
create table qa_category (
  id          uuid primary key,
  database_id uuid not null references qa_database(id) on delete cascade,
  name        text not null,
  sort        int not null default 0,
  unique (database_id, name)
);

create table qa_tag (
  id          uuid primary key,
  database_id uuid not null references qa_database(id) on delete cascade,
  name        text not null,
  color       text not null default '#6B7F93',
  unique (database_id, name)
);

-- QA（1 つの回答と、その答えになる質問の言い回し）. note は見る人にも出す補足、internal_note は編集できる人だけのメモ
create table qa_entry (
  id            uuid primary key,
  database_id   uuid not null references qa_database(id) on delete cascade,
  no            int not null,                    -- データベースの中の通し番号
  category_id   uuid references qa_category(id) on delete set null,
  questions     text[] not null,
  answer        text not null,
  note          text not null default '',
  internal_note text not null default '',
  status        text not null default 'published' check (status in ('published', 'draft')),
  created_by    uuid references app_user(id) on delete set null,
  created_at    timestamptz not null default now(),
  updated_by    uuid references app_user(id) on delete set null,
  updated_at    timestamptz not null default now(),
  unique (database_id, no)
);
create index qa_entry_db_idx on qa_entry (database_id, updated_at desc);

create table qa_entry_tag (
  entry_id uuid not null references qa_entry(id) on delete cascade,
  tag_id   uuid not null references qa_tag(id) on delete cascade,
  primary key (entry_id, tag_id)
);
create index qa_entry_tag_tag_idx on qa_entry_tag (tag_id);

-- QA の変更の履歴（だれがいつ、どう変えたか. snapshot は変えた後の中身. 削除は null）. QA を消しても残す
create table qa_revision (
  id          bigserial primary key,
  database_id uuid not null references qa_database(id) on delete cascade,
  entry_id    uuid not null,
  actor_id    uuid references app_user(id) on delete set null,
  action      text not null,                     -- create / update / delete / import
  snapshot    jsonb,
  at          timestamptz not null default now()
);
create index qa_revision_entry_idx on qa_revision (entry_id, id desc);

-- ------------------------------------------------------------------ 外部サービスとの連携（OAuth）

-- skokako が認可を出す側（skiwi などが skokako の QA を読む）。認可コード: 60秒で失効、一度だけ使える
create table oauth_code (
  code_hash      bytea primary key,
  client_id      text not null,
  redirect_uri   text not null,
  user_id        uuid not null references app_user(id) on delete cascade,
  code_challenge text not null,
  scope          text not null,
  expires_at     timestamptz not null,
  used_at        timestamptz
);
create index oauth_code_expires_idx on oauth_code (expires_at);

-- ------------------------------------------------------------------ 運用

-- 複数ノードで1つだけ動かす定期処理のリース
create table job_lock (
  name       text primary key,
  holder     text not null,
  expires_at timestamptz not null
);

create table audit_log (
  id       bigserial primary key,
  at       timestamptz not null default now(),
  actor_id uuid,
  via      text not null,
  action   text not null,
  target   text,
  detail   jsonb not null default '{}'
);
create index audit_log_at_idx on audit_log (at desc);
