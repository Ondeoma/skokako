-- 照合の前に流す（Flyway の callback）. 適用済みの V1__schema.sql のコメントから前の製品の名前を消したので、
-- 前の版で記録した照合の値（-847149638）を、今の V1 の値（220741733）に書き換える. ほかの値なら何もしない（V1 の中身が違う DB は照合で止める）.
-- 履歴の表がまだ無い（新しい DB）なら何もしない
do $$
begin
  if to_regclass('flyway_schema_history') is not null then
    update flyway_schema_history set checksum = 220741733 where version = '1' and checksum = -847149638;
  end if;
end $$;
