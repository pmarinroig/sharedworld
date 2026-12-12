//! Data migrations: rows written before a migration come out right after it.

use sw_db::{migrate, Db};

fn command_flag(db: &Db, player_uuid: &'static str) -> i64 {
    db.raw_blocking(move |conn| {
        Ok(conn.query_row(
            "SELECT can_use_commands FROM world_memberships WHERE player_uuid = ?",
            [player_uuid],
            |r| r.get::<_, i64>(0),
        )?)
    })
    .expect("read flag")
}

#[test]
fn existing_owners_keep_their_commands_once_the_owner_flag_becomes_real() {
    let db = Db::open_memory().expect("db");
    migrate::migrate(&db).expect("migrate");
    // Rows as every client before 0.5.6 left them: the owner was implicitly
    // allowed and stored the column default 0, like a member without commands.
    db.raw_blocking(|conn| {
        // Only the membership rows matter here, not their world.
        conn.execute_batch(
            "PRAGMA foreign_keys = OFF;
             INSERT INTO world_memberships (world_id, player_uuid, player_name, role, joined_at)
                 VALUES ('w1', 'owner-1', 'Owner', 'owner', '2026-01-01T00:00:00.000Z'),
                        ('w1', 'member-1', 'Member', 'member', '2026-01-01T00:00:00.000Z');
             DELETE FROM sw_migrations WHERE name = '0036_owner_command_permission.sql';
             PRAGMA foreign_keys = ON;",
        )?;
        Ok(())
    })
    .expect("seed old rows");

    let applied = migrate::migrate(&db).expect("re-run 0036");

    assert_eq!(applied, vec!["0036_owner_command_permission.sql".to_string()]);
    assert_eq!(command_flag(&db, "owner-1"), 1);
    assert_eq!(command_flag(&db, "member-1"), 0);
}
