-- 外部キーの索引を足す（分類の件数・分類を消したときの付け替え、データベースを消したときの履歴の連鎖、ユーザーを無効にしたときのセッションの削除）
create index qa_entry_category_idx on qa_entry (category_id);
create index qa_revision_db_idx on qa_revision (database_id);
create index session_user_idx on session (user_id);
