//! Container-level behaviour and the single-snapshot indistinguishability check (spec §12 T4).

use crate::container::{restore_container, ArmWipeResult, ChangePasswordResult, Container, ImportResult, MergeResult};
use crate::crypto::Key;
use crate::format::*;
use crate::heap::Heap;
use crate::keys::{locator, PasswordKeys};
use crate::session::{EntryDetail, EntryKind, NoteLink, Session};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Arc;

struct Fixture {
    _dir: tempfile::TempDir,
    path: PathBuf,
}

impl Fixture {
    fn new() -> Fixture {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("data.bin");
        Fixture { _dir: dir, path }
    }

    /// A fresh Container object over the same file, as after an app restart.
    fn open(&self) -> Arc<Container> {
        Container::open_or_create(self.path.to_string_lossy().into()).unwrap()
    }

    fn len(&self) -> u64 {
        fs::metadata(&self.path).unwrap().len()
    }
}

fn create(c: &Container, pw: &str) -> Arc<Session> {
    c.create_vault(pw.into(), None).unwrap().expect("password free")
}

fn unlock(c: &Container, pw: &str) -> Option<Arc<Session>> {
    c.unlock(pw.into(), None).unwrap()
}

fn titles(s: &Session) -> Vec<String> {
    s.entries().unwrap().into_iter().map(|e| e.title).collect()
}

/// D = decoy, R = real; R has edited entries, so it also owns PAD blocks.
fn two_vaults(c: &Container) {
    let d = create(c, "D");
    d.save(None, EntryKind::Note, None, "groceries".into(), "".into()).unwrap();
    d.lock().unwrap();
    let r = create(c, "R");
    let id = r.save(None, EntryKind::Note, None, "secret".into(), "x".repeat(10_000)).unwrap();
    r.save(Some(id), EntryKind::Note, None, "secret".into(), "edited".into()).unwrap();
    r.lock().unwrap();
}

#[test]
fn new_container_already_has_chaff() {
    let f = Fixture::new();
    assert!(f.open().block_count().unwrap() >= 16);
    assert_eq!(f.len() % BLOCK_SIZE as u64, 0);
}

#[test]
fn wrong_password_opens_nothing_and_password_cannot_be_reused() {
    let f = Fixture::new();
    let c = f.open();
    create(&c, "right").lock().unwrap();
    assert!(unlock(&c, "wrong").is_none());
    assert!(c.create_vault("right".into(), None).unwrap().is_none());
}

#[test]
fn entries_survive_reopen_and_edits_replace() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let id = s.save(None, EntryKind::Note, None, "Day 1".into(), "hello".into()).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "Day 1".into(), "hello, edited\nsecond line".into()).unwrap();
    s.lock().unwrap();
    assert!(s.is_locked());

    let again = unlock(&f.open(), "pw").unwrap();
    let list = again.entries().unwrap();
    assert_eq!(list.len(), 1);
    assert_eq!(list[0].preview, "hello, edited\nsecond line");
    assert_eq!(again.entry(id).unwrap().unwrap().body, "hello, edited\nsecond line");
}

#[test]
fn vaults_do_not_see_each_other() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
    assert_eq!(titles(&unlock(&c, "R").unwrap()), ["secret"]);
}

#[test]
fn delete_entry_and_locked_session_refuses_work() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let id = s.save(None, EntryKind::Note, None, "t".into(), "b".into()).unwrap();
    s.delete(id.clone()).unwrap();
    assert!(s.entry(id).unwrap().is_none());
    s.lock().unwrap();
    assert!(s.save(None, EntryKind::Note, None, "x".into(), "y".into()).is_err());
}

#[test]
fn armed_wipe_fires_once_and_decoy_keeps_working() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let d = unlock(&c, "D").unwrap();
    assert_eq!(c.arm_wipe(d.clone(), "R".into(), None).unwrap(), ArmWipeResult::Armed);
    assert!(d.wipe_armed().unwrap());
    d.lock().unwrap();
    assert_eq!(titles(&unlock(&c, "R").unwrap()), ["secret"]); // opening R does not fire it

    let before = f.len();
    let shown = unlock(&c, "D").unwrap();
    assert!(f.len() >= before); // shredded in place, never truncated
    assert_eq!(titles(&shown), ["groceries"]);
    assert!(!shown.wipe_armed().unwrap());
    shown.lock().unwrap();

    assert!(unlock(&c, "R").is_none());
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn disarm_and_validation() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let d = unlock(&c, "D").unwrap();
    assert_eq!(c.arm_wipe(d.clone(), "nope".into(), None).unwrap(), ArmWipeResult::NotFound);
    assert_eq!(c.arm_wipe(d.clone(), "D".into(), None).unwrap(), ArmWipeResult::SameVault);
    c.arm_wipe(d.clone(), "R".into(), None).unwrap();
    c.disarm_wipe(d.clone()).unwrap();
    d.lock().unwrap();
    unlock(&c, "D").unwrap().lock().unwrap();
    assert_eq!(titles(&unlock(&c, "R").unwrap()), ["secret"]);
}

#[test]
fn delete_vault_shreds_only_itself() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    c.delete_vault(unlock(&c, "R").unwrap()).unwrap();
    assert!(unlock(&c, "R").is_none());
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn change_password_retires_the_old_one() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let s = unlock(&c, "R").unwrap();
    assert_eq!(c.change_password(s.clone(), "D".into(), None, "R2".into(), None).unwrap(), ChangePasswordResult::WrongPassword);
    assert_eq!(c.change_password(s.clone(), "R".into(), None, "D".into(), None).unwrap(), ChangePasswordResult::PasswordTaken);
    assert_eq!(c.change_password(s.clone(), "R".into(), None, "R2".into(), None).unwrap(), ChangePasswordResult::Changed);
    s.save(None, EntryKind::Note, None, "after change".into(), "".into()).unwrap();
    s.lock().unwrap();
    assert!(unlock(&c, "R").is_none());
    let mut t = titles(&unlock(&c, "R2").unwrap());
    t.sort();
    assert_eq!(t, ["after change", "secret"]);
    c.delete_vault(unlock(&c, "R2").unwrap()).unwrap();
    assert!(unlock(&c, "R2").is_none());
}

#[test]
fn reclaim_space_shrinks_file_and_keeps_everything_working() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let r = unlock(&c, "R").unwrap();
    let pads = r.reclaimable_blocks().unwrap();
    assert!(pads >= 3, "the 10 000-byte revision left {pads} PADs");
    let before = f.len();
    assert_eq!(c.reclaim_space(r.clone()).unwrap(), pads);
    assert_eq!(f.len(), before - pads as u64 * BLOCK_SIZE as u64);
    assert_eq!(r.reclaimable_blocks().unwrap(), 0);

    // Indices were remapped: further edits, password change and delete still hit the right blocks.
    let id = r.entries().unwrap()[0].entry_id.clone();
    r.save(Some(id), EntryKind::Note, None, "secret".into(), "after reclaim".into()).unwrap();
    assert_eq!(c.change_password(r.clone(), "R".into(), None, "R3".into(), None).unwrap(), ChangePasswordResult::Changed);
    r.lock().unwrap();
    assert_eq!(unlock(&c, "R3").unwrap().entries().unwrap()[0].preview, "after reclaim");
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn manual_purge_never_rewrites_old_blocks_until_asked() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "t".into(), "v1".into()).unwrap();
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    assert_eq!(s.purge_mode().unwrap(), PurgeMode::Manual);
    let before = fs::read(&f.path).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "v2".into()).unwrap(); // replaces v1 from an earlier session
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "v3".into()).unwrap(); // replaces v2, born now: erased at once
    let after = fs::read(&f.path).unwrap();
    assert_eq!(after[..before.len()], before[..], "an old block changed in manual mode");
    assert_eq!(s.pending_purge_blocks().unwrap(), 1, "only v1 should wait");
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 1, "v1 still waits after reopening");
    assert_eq!(s.entry(id).unwrap().unwrap().body, "v3");
    assert_eq!(s.purge_now().unwrap(), 1);
    assert_eq!(s.pending_purge_blocks().unwrap(), 0);
    assert_ne!(fs::read(&f.path).unwrap()[..before.len()], before[..]);
}

#[test]
fn settings_revisions_are_erased_even_in_manual_mode() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let d = unlock(&c, "D").unwrap();
    d.set_purge_mode(PurgeMode::Manual).unwrap();
    d.lock().unwrap();
    let d = unlock(&c, "D").unwrap();
    c.arm_wipe(d.clone(), "R".into(), None).unwrap();
    d.lock().unwrap();
    // The rule fires; the revision holding R's locators must not linger as a pending block.
    let d = unlock(&c, "D").unwrap();
    assert!(!d.wipe_armed().unwrap());
    assert_eq!(d.pending_purge_blocks().unwrap(), 0);
}

#[test]
fn kinds_dates_and_todo_done_survive_reopen() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let note = s.save(None, EntryKind::Note, None, "note".into(), "a\n\nb\nc\nd\ne".into()).unwrap();
    let diary = s.save(None, EntryKind::Diary, None, "day".into(), "".into()).unwrap();
    let todo = s.save(None, EntryKind::Todo, None, "buy milk".into(), "".into()).unwrap();
    s.set_done(todo.clone(), true).unwrap();
    s.set_done(todo.clone(), true).unwrap(); // no-op
    // Editing keeps the kind and the done flag.
    s.save(Some(todo.clone()), EntryKind::Note, None, "buy oat milk".into(), "".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&f.open(), "pw").unwrap();
    let by_id = |id: &str| s.entries().unwrap().into_iter().find(|e| e.entry_id == id).unwrap();
    let (n, d, t) = (by_id(&note), by_id(&diary), by_id(&todo));
    assert_eq!((n.kind, d.kind, t.kind), (EntryKind::Note, EntryKind::Diary, EntryKind::Todo));
    assert_eq!(n.preview, "a\nb\nc\nd", "four non-blank lines");
    assert!(n.diary_date.is_none() && d.diary_date.is_some());
    assert!(t.done && t.title == "buy oat milk");
    assert!(t.updated_ms >= t.created_ms);
    s.set_done(todo.clone(), false).unwrap();
    assert!(!s.entry(todo).unwrap().unwrap().done);
}

#[test]
fn delete_many_in_one_commit() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let ids: Vec<String> = (0..5).map(|i| s.save(None, EntryKind::Note, None, format!("n{i}"), "x".into()).unwrap()).collect();
    let deleted = s
        .delete_many(vec![ids[0].clone(), ids[2].clone(), ids[2].clone(), "00".repeat(16), ids[4].clone()])
        .unwrap();
    assert_eq!(deleted, 3, "duplicates and unknown ids are skipped");
    s.lock().unwrap();
    let mut left = titles(&unlock(&c, "pw").unwrap());
    left.sort();
    assert_eq!(left, ["n1", "n3"]);
}

#[test]
fn folders_pins_colors_survive_reopen_and_folder_delete_frees_notes() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let work = s.create_folder("Работа".into(), None).unwrap();
    let home = s.create_folder("Дом".into(), None).unwrap();
    let a = s.save(None, EntryKind::Note, Some(work.clone()), "a".into(), "".into()).unwrap();
    let b = s.save(None, EntryKind::Note, None, "b".into(), "".into()).unwrap();
    assert_eq!(s.move_to_folder(vec![b.clone()], Some(home.clone())).unwrap(), 1);
    assert_eq!(s.set_pinned(vec![a.clone(), b.clone()], true).unwrap(), 2);
    assert_eq!(s.set_pinned(vec![a.clone()], true).unwrap(), 0, "unchanged entries are skipped");
    assert_eq!(s.set_color(vec![a.clone()], 3).unwrap(), 1);
    assert!(s.set_color(vec![a.clone()], 9).is_err());
    s.rename_folder(home.clone(), "Дача".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    let folders = s.folders().unwrap();
    assert_eq!(folders.iter().map(|f| (f.name.as_str(), f.note_count)).collect::<Vec<_>>(), [("Дача", 1), ("Работа", 1)]);
    assert!(s.entries().unwrap().iter().all(|e| e.title != "Работа"), "folders are not entries");
    let get = |id: &str| s.entries().unwrap().into_iter().find(|e| e.entry_id == id).unwrap();
    assert_eq!((get(&a).folder_id, get(&a).color, get(&a).pinned), (Some(work.clone()), 3, true));

    s.delete_folder(work.clone()).unwrap();
    assert_eq!(s.folders().unwrap().len(), 1);
    assert_eq!(get(&a).folder_id, None, "notes of a deleted folder stay, without a folder");
}

/// (name, parent name, depth, notes) in the order the tree is shown.
fn tree(s: &Session) -> Vec<(String, Option<String>, u32, u32)> {
    let folders = s.folders().unwrap();
    let name = |id: &str| folders.iter().find(|f| f.folder_id == id).unwrap().name.clone();
    folders.iter().map(|f| (f.name.clone(), f.parent_id.as_deref().map(name), f.depth, f.note_count)).collect()
}

fn row(name: &str, parent: Option<&str>, depth: u32, notes: u32) -> (String, Option<String>, u32, u32) {
    (name.into(), parent.map(Into::into), depth, notes)
}

#[test]
fn folders_nest_to_any_depth_and_move_up_when_deleted() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let work = s.create_folder("Work".into(), None).unwrap();
    let home = s.create_folder("Home".into(), None).unwrap();
    let proj = s.create_folder("Projects".into(), Some(work.clone())).unwrap();
    let x = s.create_folder("X".into(), Some(proj.clone())).unwrap();
    let deep = (0..20).fold(x.clone(), |p, i| s.create_folder(format!("d{i}"), Some(p)).unwrap());
    s.save(None, EntryKind::Note, Some(x.clone()), "in x".into(), "".into()).unwrap();
    s.save(None, EntryKind::Note, Some(work.clone()), "in work".into(), "".into()).unwrap();
    s.save(None, EntryKind::Note, Some(deep.clone()), "deep".into(), "".into()).unwrap();
    assert!(s.create_folder("bad".into(), Some("00".repeat(16))).is_err());
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    let t = tree(&s);
    assert_eq!(t.len(), 24);
    assert_eq!(t[..4], [row("Home", None, 0, 0), row("Work", None, 0, 1), row("Projects", Some("Work"), 1, 0), row("X", Some("Projects"), 2, 1)]);
    assert_eq!(t[23], row("d19", Some("d18"), 22, 1));

    // Not into itself or below itself; to the top and back is fine.
    assert!(s.move_folder(work.clone(), Some(work.clone())).is_err());
    assert!(s.move_folder(work.clone(), Some(deep.clone())).is_err());
    s.move_folder(proj.clone(), Some(home.clone())).unwrap();
    assert_eq!(tree(&s)[..3], [row("Home", None, 0, 0), row("Projects", Some("Home"), 1, 0), row("X", Some("Projects"), 2, 1)]);
    assert_eq!(tree(&s).last().unwrap(), &row("Work", None, 0, 1));
    s.move_folder(proj.clone(), Some(work.clone())).unwrap();

    // Deleting Projects lifts X and its notes into Work; deleting Work lifts them to the top.
    s.delete_folder(proj.clone()).unwrap();
    assert_eq!(tree(&s)[..3], [row("Home", None, 0, 0), row("Work", None, 0, 1), row("X", Some("Work"), 1, 1)]);
    s.delete_folder(work.clone()).unwrap();
    assert_eq!(tree(&s)[..2], [row("Home", None, 0, 0), row("X", None, 0, 1)]);
    let in_work = s.entries().unwrap().into_iter().find(|e| e.title == "in work").unwrap();
    assert_eq!(in_work.folder_id, None);
}

#[test]
fn folders_link_and_are_linked_and_keep_their_links_through_a_rename() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.create_folder("A".into(), None).unwrap();
    let b = s.create_folder("B".into(), None).unwrap();
    let n = s.save(None, EntryKind::Note, None, "n".into(), format!("see [A](folder:{a}) and [x](note:{})", "00".repeat(16))).unwrap();
    s.set_folder_body(a.clone(), format!("[n](note:{n})\n[B](folder:{b})")).unwrap();
    s.rename_folder(a.clone(), "A2".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    let mut links: Vec<(String, String)> = s.note_links().unwrap().into_iter().map(|l| (l.from_id, l.to_id)).collect();
    links.sort();
    let mut want = vec![(n.clone(), a.clone()), (a.clone(), n.clone()), (a.clone(), b.clone())];
    want.sort();
    assert_eq!(links, want, "a link to a missing entry is left out");
    let folder = s.folders().unwrap().into_iter().find(|f| f.folder_id == a).unwrap();
    assert_eq!(folder.name, "A2");
    assert!(folder.body.contains(&n), "a rename keeps the folder's links");
    assert!(s.set_folder_body(n.clone(), String::new()).is_err(), "only folders");
}

#[test]
fn folders_moved_into_each_other_on_two_phones_make_no_loop() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.create_folder("A".into(), None).unwrap();
    let b = s.create_folder("B".into(), None).unwrap();
    s.save(None, EntryKind::Note, Some(a.clone()), "n".into(), "".into()).unwrap();
    s.lock().unwrap();
    drop(c);

    let (pa, one) = device(&f, "one.bin");
    let (pb, two) = device(&f, "two.bin");
    let s1 = unlock(&one, "pw").unwrap();
    s1.move_folder(a.clone(), Some(b.clone())).unwrap();
    s1.lock().unwrap();
    let s2 = unlock(&two, "pw").unwrap();
    s2.move_folder(b.clone(), Some(a.clone())).unwrap();
    s2.lock().unwrap();
    let (a0, b0) = (path_of(&f, "one0.bin"), path_of(&f, "two0.bin"));
    fs::copy(&pa, &a0).unwrap();
    fs::copy(&pb, &b0).unwrap();
    one.merge_from(b0, u32::MAX).unwrap().blocks();
    two.merge_from(a0, u32::MAX).unwrap().blocks();

    let (s1, s2) = (unlock(&one, "pw").unwrap(), unlock(&two, "pw").unwrap());
    let t = tree(&s1);
    assert_eq!(t, tree(&s2), "both phones show the same tree");
    assert_eq!(t.len(), 2);
    assert_eq!(t[0].2, 0, "the loop is cut: one of them is at the top");
    let notes = |name: &str| if name == "A" { 1 } else { 0 };
    assert_eq!((t[1].2, t[0].3, t[1].3), (1, notes(&t[0].0), notes(&t[1].0)), "notes count where they are");
    // Moving either one is allowed again.
    let top = if t[0].0 == "A" { &a } else { &b };
    s1.move_folder(top.clone(), None).unwrap();
}

#[test]
fn trash_restore_empty_and_expiry() {
    use crate::format::{T_TRASHED, TRASH_RETENTION_MS};
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let ids: Vec<String> = (0..4).map(|i| s.save(None, EntryKind::Note, None, format!("n{i}"), "".into()).unwrap()).collect();
    assert_eq!(s.trash(ids[..3].to_vec()).unwrap(), 3);
    assert_eq!(s.restore(vec![ids[0].clone()]).unwrap(), 1);
    let trashed = |s: &Session| s.entries().unwrap().into_iter().filter(|e| e.trashed_ms.is_some()).count();
    assert_eq!(trashed(&s), 2);
    // Backdate one trashed entry past the retention period.
    {
        let heap = s.shared.heap.lock().unwrap();
        let old = (1_000u64).to_le_bytes().to_vec();
        let id = crate::format::parse_id(&ids[1]).unwrap();
        s.inner.lock().unwrap().set_attr_many(&heap, &s.shared.cipher, &[id], T_TRASHED, Some(old)).unwrap();
    }
    assert!(TRASH_RETENTION_MS > 0);
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    assert_eq!(s.entries().unwrap().len(), 3, "the expired one is gone after unlock");
    assert_eq!(trashed(&s), 1);
    assert_eq!(s.empty_trash().unwrap(), 1);
    let mut left = titles(&s);
    left.sort();
    assert_eq!(left, ["n0", "n3"]);
}

#[test]
fn attachments_round_trip_and_survive_reopen() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "photo".into(), "".into()).unwrap();
    let data: Vec<u8> = (0..10_000u32).map(|i| (i * 7 % 251) as u8).collect(); // 3 parts
    let a = s.add_attachment(id.clone(), data.clone(), "image/jpeg".into(), Some(vec![1, 2, 3]), 0, 640, 480, String::new()).unwrap();
    let voice = s.add_attachment(id.clone(), vec![9; 100], "audio/aac".into(), None, 4_200, 0, 0, String::new()).unwrap();
    assert!(s.add_attachment(id.clone(), vec![], "x".into(), None, 0, 0, 0, String::new()).is_err());
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert_eq!(e.attachments, vec![a.clone(), voice.clone()]);
    assert_eq!(e.title, "photo", "adding attachments keeps the text");
    assert_eq!(s.attachment_data(a.attachment_id.clone()).unwrap(), data);
    assert_eq!(s.thumbnail_data(a.attachment_id.clone()).unwrap(), Some(vec![1, 2, 3]));
    assert_eq!(s.thumbnail_data(voice.attachment_id.clone()).unwrap(), None);
    assert_eq!(s.entries().unwrap()[0].attachments.len(), 2);
}

#[test]
fn attachments_reorder() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "".into()).unwrap();
    let ids: Vec<String> = (0..3)
        .map(|i| s.add_attachment(id.clone(), vec![i; 10], "audio/aac".into(), None, 1, 0, 0, String::new()).unwrap().attachment_id)
        .collect();
    s.reorder_attachments(id.clone(), vec![ids[2].clone(), ids[0].clone()]).unwrap();
    let order: Vec<String> = s.entry(id).unwrap().unwrap().attachments.into_iter().map(|a| a.attachment_id).collect();
    assert_eq!(order, [ids[2].clone(), ids[0].clone(), ids[1].clone()]);
}

#[test]
fn removed_or_deleted_attachments_are_erased() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "".into()).unwrap();
    let a = s.add_attachment(id.clone(), vec![5; 9_000], "image/jpeg".into(), Some(vec![6; 50]), 0, 1, 1, String::new()).unwrap();
    s.lock().unwrap();

    // Manual mode: removing an attachment from an earlier session waits for "erase now".
    let s = unlock(&c, "pw").unwrap();
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    s.remove_attachment(id.clone(), a.attachment_id.clone()).unwrap();
    assert!(s.entry(id.clone()).unwrap().unwrap().attachments.is_empty());
    assert_eq!(s.pending_purge_blocks().unwrap(), 1 + 3 + 1, "old revision + 3 file parts + thumbnail");
    s.purge_now().unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 0);
    assert!(s.attachment_data(a.attachment_id.clone()).is_err());

    // Immediate mode: deleting the entry erases its attachment at once.
    s.set_purge_mode(PurgeMode::Immediate).unwrap();
    let b = s.add_attachment(id.clone(), vec![7; 100], "audio/aac".into(), None, 1_000, 0, 0, String::new()).unwrap();
    s.delete_many(vec![id.clone()]).unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 0);
    s.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    assert!(s.attachment_data(b.attachment_id).is_err());
    assert_eq!(s.reclaimable_blocks().unwrap() > 0, true);
}

#[test]
fn tags_normalize_count_and_search() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.save(None, EntryKind::Note, None, "a".into(), "milk".into()).unwrap();
    let b = s.save(None, EntryKind::Diary, None, "b".into(), "milk".into()).unwrap();
    s.set_tags(a.clone(), vec!["#Работа".into(), " работа ".into(), "big idea".into(), "".into()]).unwrap();
    assert_eq!(s.entry(a.clone()).unwrap().unwrap().tags, ["Работа", "big-idea"]);
    assert_eq!(s.add_tag(vec![a.clone(), b.clone()], "работа".into()).unwrap(), 1, "a already has it");
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    let tags: Vec<(String, u32)> = s.tags().unwrap().into_iter().map(|t| (t.name, t.count)).collect();
    assert_eq!(tags, [("Работа".to_string(), 2), ("big-idea".to_string(), 1)]);
    let found = |q: &str| s.search(q.into()).unwrap().len();
    assert_eq!(found("#работа"), 2);
    assert_eq!(found("#big-idea milk"), 1);
    assert_eq!(found("#nope"), 0);
    assert_eq!(found("#"), 0, "a bare # is an ordinary word");
}

#[test]
fn search_folds_case_accents_and_yo() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    s.save(None, EntryKind::Note, None, "Ёлка".into(), "Café в Москве".into()).unwrap();
    s.save(None, EntryKind::Note, None, "Мой день".into(), "ничего".into()).unwrap();
    let titles = |q: &str| {
        let mut t: Vec<String> = s.search(q.into()).unwrap().into_iter().map(|e| e.title).collect();
        t.sort();
        t
    };
    assert_eq!(titles("елка cafe"), ["Ёлка"]);
    assert_eq!(titles("МОСКВЕ"), ["Ёлка"]);
    assert_eq!(titles("мои"), Vec::<String>::new(), "й is not и");
    assert_eq!(titles("  "), ["Ёлка", "Мой день"]);
    assert!(titles("ёлка ничего").is_empty(), "every word must match");
}

#[test]
fn search_shows_the_text_around_a_match_the_card_does_not_show() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let filler = "строка\n".repeat(6);
    let long = "слово ".repeat(20);
    let body = format!("{filler}- [ ] купить {long}Кафе на [углу](https://x.example/угол) и ещё {long}\nконец");
    s.save(None, EntryKind::Note, None, "Список".into(), body).unwrap();
    s.save(None, EntryKind::Note, None, "Кафе".into(), "".into()).unwrap();
    let hit = |q: &str| s.search(q.into()).unwrap().into_iter().find(|e| e.title == "Список").and_then(|e| e.snippet);
    let snip = hit("кафе").expect("the word is past the preview");
    assert!(snip.text.starts_with('…') && snip.text.ends_with('…'), "{}", snip.text);
    assert!(snip.text.contains("Кафе на углу и"), "shown as the preview shows text: {}", snip.text);
    assert!(!snip.text.contains("купить"), "cut to the window: {}", snip.text);
    let marked: Vec<String> = snip.marks.chunks(2).map(|m| String::from_utf16(&snip.text.encode_utf16().collect::<Vec<_>>()[m[0] as usize..m[1] as usize]).unwrap()).collect();
    assert_eq!(marked, ["Кафе"]);
    // A word that is only in a link target: the line as written.
    assert!(hit("угол").unwrap().text.contains("](https://x.example/угол)"));
    // Shown by the title or the preview already: no snippet; a tag-only search neither.
    assert!(hit("список").is_none());
    assert!(hit("строка").is_none());
    assert!(hit("").is_none());
    // A match on the first line of a short body is in the preview.
    let other = s.search("кафе".into()).unwrap().into_iter().find(|e| e.title == "Кафе").unwrap();
    assert!(other.snippet.is_none());
}

#[test]
fn torn_tail_is_repaired() {
    let f = Fixture::new();
    create(&f.open(), "pw").lock().unwrap();
    let mut bytes = fs::read(&f.path).unwrap();
    bytes.extend_from_slice(&[0; 100]);
    fs::write(&f.path, bytes).unwrap();
    assert!(unlock(&f.open(), "pw").is_some());
    assert_eq!(f.len() % BLOCK_SIZE as u64, 0);
}

#[test]
fn diary_date_moves_and_survives_reopen() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let day = s.save(None, EntryKind::Diary, None, "day".into(), "".into()).unwrap();
    let note = s.save(None, EntryKind::Note, None, "note".into(), "".into()).unwrap();
    s.set_diary_date(day.clone(), 19_000).unwrap();
    s.set_diary_date(note.clone(), 19_000).unwrap();
    assert!(s.set_diary_date(day.clone(), -1).is_err());
    s.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    assert_eq!(s.entry(day).unwrap().unwrap().diary_date, Some(19_000));
    assert_eq!(s.entry(note).unwrap().unwrap().diary_date, None, "only diary entries have a date");
}

#[test]
fn previews_drop_block_markers_and_keep_inline_styles() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let preview = |body: &str| {
        let id = s.save(None, EntryKind::Note, None, "".into(), body.into()).unwrap();
        s.entries().unwrap().into_iter().find(|e| e.entry_id == id).unwrap().preview
    };
    // Headings and inline styles stay for the app to draw.
    assert_eq!(preview("# Liste\n**Brot** und *Käse*"), "# Liste\n**Brot** und *Käse*");
    assert_eq!(preview("> quote\n---\n```\ncode\n***"), "quote\ncode");
    assert_eq!(preview("- one\n  * two\n- [ ] open\n- [x] done"), "• one\n  • two\n☐ open\n☑ done");
    assert_eq!(preview("1. first\n*italic* line\n2 * 3 * 4"), "1. first\n*italic* line\n2 * 3 * 4");
    assert_eq!(preview("| a | **b** |\n|---|:-:|\n| 1 |  |\nx | y"), "a · **b**\n1 · \nx | y");
    // A toggle shows its summary; the HTML around it goes.
    assert_eq!(preview("<details>\n<summary>Spoiler &amp; more</summary>\n\ninside\n</details>"), "▸ Spoiler & more\ninside");
    assert_eq!(preview("<details open><summary>One line</summary>\n</details>"), "▸ One line");
}

#[test]
fn note_links_point_at_live_entries_and_previews_show_link_text() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.save(None, EntryKind::Note, None, "A".into(), "".into()).unwrap();
    let b = s.save(None, EntryKind::Note, None, "B".into(), "".into()).unwrap();
    let gone = "0".repeat(32);
    let body = format!("see [B](note:{b}) and [B again](note:{b}), [self](note:{a}), [x](note:{gone}), [web](https://x.y)");
    s.save(Some(a.clone()), EntryKind::Note, None, "A".into(), body).unwrap();
    assert_eq!(s.note_links().unwrap(), vec![NoteLink { from_id: a.clone(), to_id: b.clone() }]);
    let preview = s.entries().unwrap().into_iter().find(|e| e.entry_id == a).unwrap().preview;
    assert_eq!(preview, "see B and B again, self, x, web");
    s.trash(vec![b]).unwrap();
    assert!(s.note_links().unwrap().is_empty(), "no links into the trash");
}

#[test]
fn tags_rename_merge_delete_and_folders_keep_their_order() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.save(None, EntryKind::Note, None, "a".into(), "".into()).unwrap();
    let b = s.save(None, EntryKind::Note, None, "b".into(), "".into()).unwrap();
    s.set_tags(a.clone(), vec!["work".into(), "home".into()]).unwrap();
    s.set_tags(b.clone(), vec!["Home".into()]).unwrap();
    let names = |s: &Session| s.tags().unwrap().into_iter().map(|t| (t.name, t.count)).collect::<Vec<_>>();
    assert_eq!(names(&s), [("home".to_string(), 2), ("work".to_string(), 1)]);
    s.rename_tag("home".into(), "Home".into()).unwrap(); // only the spelling changes
    assert_eq!(names(&s), [("Home".to_string(), 2), ("work".to_string(), 1)]);
    s.rename_tag("work".into(), "home".into()).unwrap(); // onto an existing tag: merged
    assert_eq!(names(&s), [("Home".to_string(), 2)]);
    assert_eq!(s.entry(a.clone()).unwrap().unwrap().tags, vec!["Home".to_string()]);
    s.delete_tag("HOME".into()).unwrap();
    assert!(s.tags().unwrap().is_empty());
    assert!(s.rename_tag("x".into(), "  ".into()).is_err());

    let x = s.create_folder("x".into(), None).unwrap();
    let y = s.create_folder("y".into(), None).unwrap();
    let z = s.create_folder("z".into(), None).unwrap();
    let order = |s: &Session| s.folders().unwrap().into_iter().map(|f| f.name).collect::<Vec<_>>();
    assert_eq!(order(&s), ["x", "y", "z"]);
    s.reorder_folders(vec![z, x, y]).unwrap();
    s.lock().unwrap();
    assert_eq!(order(&unlock(&c, "pw").unwrap()), ["z", "x", "y"]);
}

// ---- Export, import, backup (spec §11.7) -----------------------------------------------

fn path_of(f: &Fixture, name: &str) -> String {
    f.path.with_file_name(name).to_string_lossy().into()
}

#[test]
fn exported_vault_opens_alone_with_fresh_keys_and_imports_elsewhere() {
    let f = Fixture::new();
    let c = f.open();
    create(&c, "other").lock().unwrap();
    let s = create(&c, "pw");
    let folder = s.create_folder("Work".into(), None).unwrap();
    let note = s.save(None, EntryKind::Note, Some(folder.clone()), "plan".into(), "".into()).unwrap();
    let photo: Vec<u8> = (0..9_000u32).map(|i| (i % 253) as u8).collect();
    let a = s.add_attachment(note.clone(), photo.clone(), "image/jpeg".into(), Some(vec![7; 50]), 0, 4, 3, String::new()).unwrap();
    let body = format!("intro\n![left s](att:{})\nmore", a.attachment_id);
    s.save(Some(note.clone()), EntryKind::Note, None, "plan".into(), body).unwrap();
    s.set_tags(note.clone(), vec!["Ideas".into()]).unwrap();
    s.set_pinned(vec![note.clone()], true).unwrap();
    let todo = s.save(None, EntryKind::Todo, None, "call".into(), "".into()).unwrap();
    s.set_done(todo.clone(), true).unwrap();
    s.save(None, EntryKind::Diary, None, "day".into(), "dear diary".into()).unwrap();

    let exported = path_of(&f, "export.bin");
    assert_eq!(c.export_vault(s.clone(), exported.clone(), "exp".into()).unwrap(), 4); // folder + 3 entries
    assert!(c.export_vault(s.clone(), exported.clone(), "exp".into()).is_err(), "never overwrites");
    let original = locators_of(&c, &f.path, "pw");
    s.lock().unwrap();

    let x = Container::open_or_create(exported.clone()).unwrap();
    assert!(unlock(&x, "pw").is_none() && unlock(&x, "other").is_none(), "only the export password");
    assert!(blocks_of(Path::new(&exported)).iter().all(|b| !owned(b, &original)), "fresh vault key");
    let check = |s: &Session| {
        let e = s.entry(note.clone()).unwrap().unwrap();
        assert_eq!((e.title.as_str(), e.pinned, e.folder_id.as_deref()), ("plan", true, Some(folder.as_str())));
        assert_eq!(e.tags, vec!["Ideas".to_string()]);
        assert_eq!(e.attachments.len(), 1);
        let id = &e.attachments[0].attachment_id;
        assert_ne!(id, &a.attachment_id, "attachment re-keyed");
        assert_eq!(e.body, format!("intro\n![left s](att:{id})\nmore"), "embed follows the new id");
        assert_eq!(s.attachment_data(id.clone()).unwrap(), photo);
        assert_eq!(s.thumbnail_data(id.clone()).unwrap(), Some(vec![7; 50]));
        assert!(s.entry(todo.clone()).unwrap().unwrap().done);
        assert_eq!(s.folders().unwrap().len(), 1);
        assert_eq!(s.entries().unwrap().len(), 3);
    };
    let xs = unlock(&x, "exp").unwrap();
    check(&xs);
    xs.lock().unwrap();
    drop(x);

    let g = Fixture::new();
    let other = g.open();
    let copy = path_of(&g, "incoming.bin");
    fs::copy(&exported, &copy).unwrap();
    assert_eq!(other.import_vault(copy.clone(), "nope".into(), None, None).unwrap(), ImportResult::NotFound);
    assert_eq!(other.import_vault(copy.clone(), "exp".into(), None, None).unwrap(), ImportResult::Created { entries: 4 });
    let s = unlock(&other, "exp").unwrap();
    check(&s);
    assert_eq!(other.import_vault(copy, "exp".into(), None, Some(s.clone())).unwrap(), ImportResult::Merged { entries: 0 });
    check(&s);
}

#[test]
fn import_merges_newer_entries_into_the_open_vault() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let one = s.save(None, EntryKind::Note, None, "one".into(), "".into()).unwrap();
    let two = s.save(None, EntryKind::Note, None, "two".into(), "".into()).unwrap();
    let gone = s.save(None, EntryKind::Note, None, "gone".into(), "".into()).unwrap();
    let exported = path_of(&f, "export.bin");
    c.export_vault(s.clone(), exported.clone(), "pw".into()).unwrap();

    // Both sides change after the export.
    s.save(Some(one.clone()), EntryKind::Note, None, "one, edited here".into(), "".into()).unwrap();
    s.delete(gone.clone()).unwrap();
    let x = Container::open_or_create(exported.clone()).unwrap();
    let xs = unlock(&x, "pw").unwrap();
    xs.save(Some(two.clone()), EntryKind::Note, None, "two, edited there".into(), "".into()).unwrap();
    xs.save(None, EntryKind::Note, None, "three".into(), "".into()).unwrap();
    xs.lock().unwrap();
    drop(x);

    let before = c.block_count().unwrap();
    assert_eq!(c.import_vault(exported.clone(), "pw".into(), None, Some(s.clone())).unwrap(), ImportResult::Merged { entries: 2 });
    let mut t = titles(&s);
    t.sort();
    assert_eq!(t, ["one, edited here", "three", "two, edited there"], "newer wins, later delete holds");
    assert!(c.block_count().unwrap() > before);
    assert_eq!(c.import_vault(exported, "pw".into(), None, Some(s.clone())).unwrap(), ImportResult::Merged { entries: 0 });
    s.lock().unwrap();
    let mut t = titles(&unlock(&c, "pw").unwrap());
    t.sort();
    assert_eq!(t, ["one, edited here", "three", "two, edited there"]);
}

#[test]
fn backup_restores_every_vault_and_rejects_other_files() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let backup = path_of(&f, "backup.bin");
    c.backup_to(backup.clone()).unwrap();
    assert_eq!(fs::read(&backup).unwrap(), fs::read(&f.path).unwrap());
    let s = unlock(&c, "R").unwrap();
    s.save(None, EntryKind::Note, None, "after backup".into(), "".into()).unwrap();
    s.lock().unwrap();
    drop(c);

    let here: String = f.path.to_string_lossy().into();
    let junk = path_of(&f, "junk.bin");
    fs::write(&junk, [0u8; 100]).unwrap();
    assert!(restore_container(here.clone(), junk, "R".into(), None).is_err());
    // The right shape is not enough: random bytes, or a password that opens nothing, change nothing.
    let noise = path_of(&f, "noise.bin");
    fs::write(&noise, crate::crypto::random_bytes(8 * BLOCK_SIZE)).unwrap();
    let before = fs::read(&f.path).unwrap();
    assert!(!restore_container(here.clone(), noise, "R".into(), None).unwrap());
    assert!(!restore_container(here.clone(), backup.clone(), "nope".into(), None).unwrap());
    assert_eq!(fs::read(&f.path).unwrap(), before);
    // Any vault's password will do.
    assert!(restore_container(here, backup, "D".into(), None).unwrap());
    let c = f.open();
    assert_eq!(titles(&unlock(&c, "R").unwrap()), ["secret"]);
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn revoked_password_stays_revoked_when_its_block_comes_back() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    // The old KEYWRAP's bytes, as an old copy of the file or a merge would bring them back.
    let old: Vec<Vec<u8>> = {
        let salt = Heap::new(&f.path).read_salt().unwrap();
        let pk = PasswordKeys::of("R", &salt).unwrap();
        blocks_of(&f.path).into_iter().filter(|b| locator::matches(&pk.loc, &b[..NONCE_LEN])).collect()
    };
    assert_eq!(old.len(), 1);
    let s = unlock(&c, "R").unwrap();
    assert_eq!(c.change_password(s.clone(), "R".into(), None, "R2".into(), None).unwrap(), ChangePasswordResult::Changed);
    s.lock().unwrap();
    drop(c);

    Heap::new(&f.path).append(&old).unwrap();
    let c = f.open();
    let resurrected = c.block_count().unwrap() - 1;
    assert!(unlock(&c, "R").is_none(), "a revoked KEYWRAP must not open the vault");
    // ...and it was erased on the way.
    assert_ne!(Heap::new(&f.path).read_block(resurrected).unwrap(), old[0]);
    assert_eq!(titles(&unlock(&c, "R2").unwrap()), ["secret"]);
    // Changing back to the old password works: the new KEYWRAP is not the revoked one.
    let s = unlock(&c, "R2").unwrap();
    assert_eq!(c.change_password(s.clone(), "R2".into(), None, "R".into(), None).unwrap(), ChangePasswordResult::Changed);
    s.lock().unwrap();
    assert_eq!(titles(&unlock(&c, "R").unwrap()), ["secret"]);
}

#[test]
fn a_backup_with_a_revoked_keywrap_does_not_pass_for_that_password() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let old: Vec<Vec<u8>> = {
        let salt = Heap::new(&f.path).read_salt().unwrap();
        let pk = PasswordKeys::of("R", &salt).unwrap();
        blocks_of(&f.path).into_iter().filter(|b| locator::matches(&pk.loc, &b[..NONCE_LEN])).collect()
    };
    let s = unlock(&c, "R").unwrap();
    assert_eq!(c.change_password(s.clone(), "R".into(), None, "R2".into(), None).unwrap(), ChangePasswordResult::Changed);
    s.lock().unwrap();
    drop(c);
    // A copy of the file with the old KEYWRAP back in it, never unlocked since.
    Heap::new(&f.path).append(&old).unwrap();
    let backup = f.path.with_extension("bak");
    fs::copy(&f.path, &backup).unwrap();
    let backup = backup.to_string_lossy().into_owned();
    assert!(!crate::container::backup_opens(backup.clone(), "R".into(), None).unwrap());
    assert!(crate::container::backup_opens(backup.clone(), "R2".into(), None).unwrap());
    assert!(crate::container::backup_opens(backup, "D".into(), None).unwrap());
}

#[test]
fn a_write_past_the_limit_is_an_error_and_the_session_goes_on() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let huge = "x".repeat(2 * 1024 * 1024);
    match s.save(None, EntryKind::Note, None, "big".into(), huge) {
        Err(crate::container::CoreError::TooLarge(n)) => assert!(n >= 1024 * 1024, "{n}"),
        other => panic!("{other:?}"),
    }
    // Under the field limit, over the operation's 256 frames.
    let over = "y".repeat(256 * FRAME_CAP);
    assert!(over.len() <= crate::tlv::MAX_LEN);
    assert!(matches!(s.save(None, EntryKind::Note, None, "big".into(), over), Err(crate::container::CoreError::TooLarge(_))));
    let id = s.save(None, EntryKind::Note, None, "small".into(), "fine".into()).unwrap();
    assert_eq!(s.entry(id).unwrap().unwrap().title, "small");
}

#[test]
fn a_sealed_draft_opens_only_in_its_own_vault() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let r = unlock(&c, "R").unwrap();
    let sealed = r.seal_draft(b"unsaved words".to_vec()).unwrap();
    r.lock().unwrap();
    let d = unlock(&c, "D").unwrap();
    assert_eq!(d.open_draft(sealed.clone()).unwrap(), None);
    d.lock().unwrap();
    let r = unlock(&c, "R").unwrap();
    assert_eq!(r.open_draft(sealed).unwrap().as_deref(), Some(&b"unsaved words"[..]));
}

#[test]
fn imported_attachments_get_seeds_from_their_content() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let a = s.save(None, EntryKind::Note, None, "a".into(), "".into()).unwrap();
    s.add_attachment(a.clone(), vec![1; 5000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    let b = s.save(None, EntryKind::Note, None, "b".into(), "".into()).unwrap();
    s.add_attachment(b.clone(), vec![2; 9000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    // The same content twice is stored once.
    let d = s.save(None, EntryKind::Note, None, "d".into(), "".into()).unwrap();
    s.add_attachment(d.clone(), vec![1; 5000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    let exported = path_of(&f, "export.bin");
    c.export_vault(s.clone(), exported.clone(), "x".into()).unwrap();
    s.lock().unwrap();

    let x = Container::open_or_create(exported).unwrap();
    let xs = unlock(&x, "x").unwrap();
    let att = |id: &str| xs.entry(id.into()).unwrap().unwrap().attachments.remove(0);
    let (ia, ib, id) = (att(&a), att(&b), att(&d));
    assert_ne!(ia.attachment_id, ib.attachment_id, "two contents, two seeds");
    assert_eq!(ia.attachment_id, id.attachment_id, "one content, one seed");
    assert_eq!(xs.attachment_data(ia.attachment_id).unwrap(), vec![1; 5000]);
    assert_eq!(xs.attachment_data(ib.attachment_id).unwrap(), vec![2; 9000]);
}

// ---- Convergence (spec §12 T7) -----------------------------------------------------------

impl MergeResult {
    fn blocks(&self) -> u32 {
        match self {
            MergeResult::Merged { blocks } => *blocks,
            MergeResult::TooLarge { .. } => panic!("over the limit"),
        }
    }
}

#[test]
fn a_merge_over_the_limit_adds_nothing() {
    let f = Fixture::new();
    let c = f.open();
    create(&c, "pw").lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.save(None, EntryKind::Note, None, "big".into(), "x".repeat(40_000)).unwrap();
    sb.lock().unwrap();
    let before = c.block_count().unwrap();
    let MergeResult::TooLarge { blocks } = c.merge_from(pb.clone(), 3).unwrap() else { panic!("expected TooLarge") };
    assert!(blocks > 3);
    assert_eq!(c.block_count().unwrap(), before);
    assert_eq!(c.merge_from(pb, blocks).unwrap(), MergeResult::Merged { blocks });
}

/// Everything a vault shows, by entry id: title, body, a concurrent version if any.
fn snapshot(c: &Container, pw: &str) -> Vec<(String, String, String, Option<String>)> {
    let s = unlock(c, pw).expect("vault opens");
    let mut out: Vec<_> = s
        .entries()
        .unwrap()
        .into_iter()
        .map(|e| {
            let d = s.entry(e.entry_id.clone()).unwrap().unwrap();
            (e.entry_id, d.title, d.body, d.conflict_body)
        })
        .collect();
    s.lock().unwrap();
    out.sort();
    out
}

/// A device: its own copy of the file.
fn device(f: &Fixture, name: &str) -> (String, Arc<Container>) {
    let p = path_of(f, name);
    fs::copy(&f.path, &p).unwrap();
    let c = Container::open_or_create(p.clone()).unwrap();
    (p, c)
}

#[test]
fn merges_in_any_order_give_the_same_state() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let shared = s.save(None, EntryKind::Note, None, "shared".into(), "v0".into()).unwrap();
    let doomed = s.save(None, EntryKind::Note, None, "doomed".into(), "".into()).unwrap();
    s.lock().unwrap();
    drop(c);

    // Three devices edit their copies apart: the same entry concurrently, a delete, new ones.
    let (pa, a) = device(&f, "a.bin");
    let (pb, b) = device(&f, "b.bin");
    let (pc, cc) = device(&f, "c.bin");
    let sa = unlock(&a, "pw").unwrap();
    sa.save(Some(shared.clone()), EntryKind::Note, None, "shared".into(), "from a".into()).unwrap();
    sa.save(None, EntryKind::Note, None, "only a".into(), "".into()).unwrap();
    sa.lock().unwrap();
    let sb = unlock(&b, "pw").unwrap();
    sb.save(Some(shared.clone()), EntryKind::Note, None, "shared".into(), "from b".into()).unwrap();
    sb.delete(doomed.clone()).unwrap();
    sb.lock().unwrap();
    let sc = unlock(&cc, "pw").unwrap();
    sc.save(None, EntryKind::Diary, None, "only c".into(), "".into()).unwrap();
    sc.lock().unwrap();

    // Every device takes what the other two had, each in its own order.
    let (a0, b0, c0) = (path_of(&f, "a0.bin"), path_of(&f, "b0.bin"), path_of(&f, "c0.bin"));
    for (from, to) in [(&pa, &a0), (&pb, &b0), (&pc, &c0)] {
        fs::copy(from, to).unwrap();
    }
    for (dev, first, second) in [(&a, &b0, &c0), (&b, &c0, &a0), (&cc, &a0, &b0)] {
        dev.merge_from(first.clone(), u32::MAX).unwrap().blocks();
        dev.merge_from(second.clone(), u32::MAX).unwrap().blocks();
    }
    let state = snapshot(&a, "pw");
    assert_eq!(snapshot(&b, "pw"), state);
    assert_eq!(snapshot(&cc, "pw"), state);

    let titles: Vec<&str> = state.iter().map(|e| e.1.as_str()).collect();
    assert!(!titles.contains(&"doomed"), "the delete holds");
    for t in ["only a", "only c", "shared"] {
        assert!(titles.contains(&t), "{t} is there");
    }
    // Two concurrent edits: one is shown, the other offered as a conflict.
    let s = state.iter().find(|e| e.0 == shared).unwrap();
    let mut both = [s.2.clone(), s.3.clone().expect("a conflict")];
    both.sort();
    assert_eq!(both, ["from a".to_string(), "from b".to_string()]);

    // The same copy again adds nothing; B's file as it is now (with chaff and PADs from the
    // sessions above) adds blocks but changes nothing visible.
    assert_eq!(a.merge_from(b0, u32::MAX).unwrap().blocks(), 0);
    a.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    assert_eq!(snapshot(&a, "pw"), state);
}

#[test]
fn a_purged_revision_brought_back_by_a_merge_stays_dead() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "note".into(), "old text".into()).unwrap();
    s.lock().unwrap();
    let old_copy = path_of(&f, "old.bin");
    c.backup_to(old_copy.clone()).unwrap();
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "note".into(), "new text".into()).unwrap(); // purges "old text"
    s.lock().unwrap();

    // Erasing kept the nonce, so the old copy has nothing this file lacks: the old revision
    // does not come back at all.
    assert_eq!(c.merge_from(old_copy.clone(), u32::MAX).unwrap().blocks(), 0);
    let state = snapshot(&c, "pw");
    assert_eq!(state.len(), 1);
    assert_eq!((state[0].2.as_str(), state[0].3.as_deref()), ("new text", None));
    let s = unlock(&c, "pw").unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 0);
    s.lock().unwrap();
}

#[test]
fn erase_now_holds_against_sync() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    let id = s.save(None, EntryKind::Note, None, "n".into(), "secret v1".into()).unwrap();
    s.lock().unwrap();
    let cloud = path_of(&f, "cloud.bin");
    c.backup_to(cloud.clone()).unwrap();
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id), EntryKind::Note, None, "n".into(), "v2".into()).unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 1, "v1 waits in manual mode");
    s.purge_now().unwrap();
    // Each round: the cloud document comes in, the container goes back out.
    for _ in 0..3 {
        assert_eq!(c.merge_from(cloud.clone(), u32::MAX).unwrap().blocks(), 0);
        s.reload().unwrap();
        assert_eq!(s.pending_purge_blocks().unwrap(), 0, "erase now stays done");
        c.backup_to(cloud.clone()).unwrap();
    }
    s.lock().unwrap();
}

#[test]
fn a_closed_vault_does_not_make_the_file_grow_round_after_round() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    drop(c);
    let (pa, a) = device(&f, "a.bin");
    let (pb, b) = device(&f, "b.bin");
    let cloud = path_of(&f, "cloud.bin");
    fs::copy(&pa, &cloud).unwrap();
    // On A, R edits an entry (its old revision is erased at once); B never opens R.
    let r = unlock(&a, "R").unwrap();
    let id = r.entries().unwrap()[0].entry_id.clone();
    r.save(Some(id), EntryKind::Note, None, "secret".into(), "edited again".into()).unwrap();
    r.lock().unwrap();
    let mut sizes = Vec::new();
    for _ in 0..6 {
        for (dev, path) in [(&a, &pa), (&b, &pb)] {
            dev.merge_from(cloud.clone(), u32::MAX).unwrap().blocks();
            dev.backup_to(cloud.clone()).unwrap();
            let _ = path;
        }
        sizes.push(fs::metadata(&cloud).unwrap().len());
    }
    assert!(sizes.windows(2).skip(1).all(|w| w[0] == w[1]), "the file settles: {sizes:?}");
    assert_eq!(titles(&unlock(&b, "R").unwrap()), ["secret"]);
    assert_eq!(unlock(&b, "R").unwrap().entries().unwrap()[0].preview, "edited again");
}

#[test]
fn a_block_that_left_in_a_copy_waits_in_manual_mode() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    let id = s.save(None, EntryKind::Note, None, "n".into(), "draft one".into()).unwrap();
    // Born in this session, but a backup (or a sync) takes it away: no longer invisible.
    c.backup_to(path_of(&f, "copy.bin")).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "draft two".into()).unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 1, "the copied draft waits for erase now");
    // A draft born after the copy is still erased at once.
    s.save(Some(id), EntryKind::Note, None, "n".into(), "draft three".into()).unwrap();
    assert_eq!(s.pending_purge_blocks().unwrap(), 1);
}

#[test]
fn an_attachment_imported_again_after_its_erasure_is_stored_anew() {
    let f = Fixture::new();
    let c = f.open();
    let src = create(&c, "pw");
    let one = src.save(None, EntryKind::Note, None, "one".into(), "".into()).unwrap();
    src.add_attachment(one, vec![3; 7000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    let g = Fixture::new();
    let other = g.open();
    let export_and_import = |name: &str| {
        let p = path_of(&f, name);
        c.export_vault(src.clone(), p.clone(), "x".into()).unwrap();
        let q = path_of(&g, name);
        fs::copy(&p, &q).unwrap();
        other.import_vault(q, "x".into(), None, None).unwrap();
    };
    export_and_import("first.bin");
    let s = unlock(&other, "x").unwrap();
    let e = s.entries().unwrap()[0].entry_id.clone();
    let first = s.entry(e.clone()).unwrap().unwrap().attachments[0].attachment_id.clone();
    s.delete(e).unwrap(); // the attachment is erased, its nonces stay in the file
    s.lock().unwrap();

    // The same picture arrives again, in another entry.
    let two = src.save(None, EntryKind::Note, None, "two".into(), "".into()).unwrap();
    src.add_attachment(two, vec![3; 7000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    export_and_import("second.bin");
    let s = unlock(&other, "x").unwrap();
    let list = s.entries().unwrap();
    assert_eq!(list.iter().map(|e| e.title.as_str()).collect::<Vec<_>>(), ["two"]);
    let again = s.entry(list[0].entry_id.clone()).unwrap().unwrap().attachments[0].attachment_id.clone();
    assert_ne!(again, first, "a fresh seed, not the erased one");
    assert_eq!(s.attachment_data(again).unwrap(), vec![3; 7000]);
}

/// Writes the records of a sync patch into `target`, as the app does into the sync document.
fn apply_patch(patch: &str, target: &str) {
    use std::io::{Seek, SeekFrom, Write};
    let bytes = fs::read(patch).unwrap();
    let mut f = fs::OpenOptions::new().write(true).open(target).unwrap();
    for rec in bytes.chunks(8 + BLOCK_SIZE) {
        assert_eq!(rec.len(), 8 + BLOCK_SIZE);
        f.seek(SeekFrom::Start(u64::from_le_bytes(rec[..8].try_into().unwrap()))).unwrap();
        f.write_all(&rec[8..]).unwrap();
    }
}

#[test]
fn a_sync_writes_only_what_the_copy_lacks() {
    use crate::container::SyncPatch;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "v1".into()).unwrap();
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.save(None, EntryKind::Note, None, "from b".into(), "".into()).unwrap();
    sb.lock().unwrap();
    drop(b);
    // Here the note is edited: its old revision is erased in place, the copy still has it.
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id), EntryKind::Note, None, "n".into(), "v2".into()).unwrap();
    s.lock().unwrap();
    let patch = path_of(&f, "patch.bin");

    assert_eq!(c.sync_patch(pb.clone(), patch.clone()).unwrap(), None, "the copy has blocks that are not here");
    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    let before = fs::metadata(&pb).unwrap().len();
    let p = c.sync_patch(pb.clone(), patch.clone()).unwrap().expect("a patch");
    assert!(p.overwrites > 0 && p.appends > 0, "{p:?}");
    assert!(((p.overwrites + p.appends) as u64) < c.block_count().unwrap() as u64);
    apply_patch(&patch, &pb);
    assert_eq!(fs::metadata(&pb).unwrap().len(), before + p.appends as u64 * BLOCK_SIZE as u64);

    // The copy now has the same blocks: nothing to merge either way, the same notes.
    assert_eq!(c.sync_patch(pb.clone(), patch.clone()).unwrap(), Some(SyncPatch { overwrites: 0, appends: 0 }));
    assert_eq!(c.merge_from(pb.clone(), u32::MAX).unwrap().blocks(), 0);
    let b = Container::open_or_create(pb.clone()).unwrap();
    assert_eq!(snapshot(&b, "pw"), snapshot(&c, "pw"));
    assert!(snapshot(&b, "pw").iter().any(|e| e.2 == "v2"));

    // A torn copy is written whole.
    fs::OpenOptions::new().write(true).open(&pb).unwrap().set_len(before + 100).unwrap();
    assert_eq!(c.sync_patch(pb, patch).unwrap(), None);
}

#[test]
fn an_edit_resolves_a_conflict_for_good() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "base".into()).unwrap();
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "there".into()).unwrap();
    sb.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "here".into()).unwrap();
    s.lock().unwrap();

    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    assert!(snapshot(&c, "pw")[0].3.is_some(), "a conflict after the merge");
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "here and there".into()).unwrap();
    s.lock().unwrap();
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    let state = snapshot(&c, "pw");
    assert_eq!((state[0].2.as_str(), state[0].3.as_deref()), ("here and there", None));
}

/// Two phones edit one note apart; after the merge, `write` is the next write here.
fn conflict_then(write: impl Fn(&Session, &str)) -> EntryDetail {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "base".into()).unwrap();
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "from b".into()).unwrap();
    sb.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "from here".into()).unwrap();
    s.lock().unwrap();
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    let s = unlock(&c, "pw").unwrap();
    write(&s, &id);
    let e = s.entry(id).unwrap().unwrap();
    assert_eq!(e.conflict_body, None, "the write settles the conflict");
    e
}

#[test]
fn a_pin_keeps_the_text_of_both_versions() {
    let e = conflict_then(|s, id| {
        s.set_pinned(vec![id.to_string()], true).unwrap();
    });
    assert!(e.body.contains("from here") && e.body.contains("from b"), "{}", e.body);
}

#[test]
fn an_edit_that_ignores_the_other_version_keeps_it_below() {
    let e = conflict_then(|s, id| {
        s.save(Some(id.to_string()), EntryKind::Note, None, "n".into(), "from here, more".into()).unwrap();
    });
    assert_eq!(e.body, "from here, more\n\n———\n\nfrom b");
}

#[test]
fn an_edit_that_took_the_other_version_in_adds_nothing() {
    let e = conflict_then(|s, id| {
        s.save(Some(id.to_string()), EntryKind::Note, None, "n".into(), "from here\n\n———\n\nfrom b".into()).unwrap();
    });
    assert_eq!(e.body, "from here\n\n———\n\nfrom b");
}

/// Base: photo P, tag "a". Phone b adds photo Q and tag "b" and drops "a"; this phone removes
/// P, adds "c" and edits the text. After merging, then an edit here, both sides' changes stay.
fn concurrent_attachments_and_tags(mode: crate::session::PurgeMode) -> (Vec<Vec<u8>>, Vec<String>) {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    s.set_purge_mode(mode).unwrap();
    let id = s.save(None, EntryKind::Note, None, "n".into(), "base".into()).unwrap();
    let p = s.add_attachment(id.clone(), vec![1; 5000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    s.set_tags(id.clone(), vec!["a".into()]).unwrap();
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.add_attachment(id.clone(), vec![2; 5000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap();
    sb.set_tags(id.clone(), vec!["b".into()]).unwrap();
    sb.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    s.remove_attachment(id.clone(), p.attachment_id).unwrap();
    s.set_tags(id.clone(), vec!["a".into(), "c".into()]).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "here".into()).unwrap();
    s.lock().unwrap();

    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    let s = unlock(&c, "pw").unwrap();
    let shown = s.entry(id.clone()).unwrap().unwrap();
    // Shown merged right away, before any edit.
    assert!(shown.tags.contains(&"b".to_string()) && shown.tags.contains(&"c".to_string()), "{:?}", shown.tags);
    // The edit that settles the text conflict keeps the merged attachments and tags.
    s.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "here and there".into()).unwrap();
    s.lock().unwrap();
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    let s = unlock(&c, "pw").unwrap();
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert_eq!(e.conflict_body, None);
    let data = e.attachments.iter().map(|a| s.attachment_data(a.attachment_id.clone()).unwrap()).collect();
    let mut tags = e.tags;
    tags.sort();
    (data, tags)
}

#[test]
fn attachments_and_tags_from_both_phones_survive_a_merge() {
    // The common ancestor is still in the log: what each side removed stays removed.
    let (data, tags) = concurrent_attachments_and_tags(crate::session::PurgeMode::Manual);
    assert_eq!(data, [vec![2; 5000]]);
    assert_eq!(tags, ["b", "c"]);
    // Erased on the spot: the union, nothing added on either phone is lost.
    let (mut data, tags) = concurrent_attachments_and_tags(crate::session::PurgeMode::Immediate);
    data.sort();
    assert!(data.contains(&vec![2; 5000]), "the photo added on the other phone");
    assert_eq!(tags, ["a", "b", "c"]);
}

#[test]
fn a_merge_does_not_give_an_old_password_back() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let old_copy = path_of(&f, "old.bin");
    c.backup_to(old_copy.clone()).unwrap();
    let s = unlock(&c, "R").unwrap();
    c.change_password(s.clone(), "R".into(), None, "R2".into(), None).unwrap();
    s.lock().unwrap();
    // The old KEYWRAP was shredded keeping its nonce's random part: the old copy adds nothing.
    assert_eq!(c.merge_from(old_copy, u32::MAX).unwrap().blocks(), 0);
    assert!(unlock(&c, "R").is_none());
    assert_eq!(titles(&unlock(&c, "R2").unwrap()), ["secret"]);
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn two_vaults_under_one_password_after_a_merge_become_one() {
    let f = Fixture::new();
    f.open();
    // Two devices start from one container and each makes a vault with the same password.
    let (pa, a) = device(&f, "a.bin");
    let (pb, b) = device(&f, "b.bin");
    let sa = create(&a, "same");
    sa.save(None, EntryKind::Note, None, "written on a".into(), "".into()).unwrap();
    sa.lock().unwrap();
    let sb = create(&b, "same");
    sb.save(None, EntryKind::Note, None, "written on b".into(), "".into()).unwrap();
    sb.lock().unwrap();
    let (a0, b0) = (path_of(&f, "a0.bin"), path_of(&f, "b0.bin"));
    fs::copy(&pa, &a0).unwrap();
    fs::copy(&pb, &b0).unwrap();
    a.merge_from(b0.clone(), u32::MAX).unwrap().blocks();
    b.merge_from(a0, u32::MAX).unwrap().blocks();

    let both = ["written on a", "written on b"];
    let sorted = |c: &Container| {
        let mut t = titles(&unlock(c, "same").unwrap());
        t.sort();
        t
    };
    assert_eq!(sorted(&a), both);
    assert_eq!(sorted(&b), both, "both devices keep the same vault");
    // Done once: the password now opens a single vault, and nothing is copied twice.
    let salt = Heap::new(&pa).read_salt().unwrap();
    let pk = PasswordKeys::of("same", &salt).unwrap();
    assert_eq!(blocks_of(Path::new(&pa)).iter().filter(|b| locator::matches(&pk.loc, &b[..NONCE_LEN])).count(), 1);
    a.merge_from(b0, u32::MAX).unwrap().blocks(); // the other KEYWRAP comes back once more
    assert_eq!(sorted(&a), both);
    assert_eq!(snapshot(&a, "same").iter().map(|e| &e.0).collect::<Vec<_>>(), snapshot(&b, "same").iter().map(|e| &e.0).collect::<Vec<_>>());
}

#[test]
fn an_open_session_sees_merged_entries_after_reload() {
    let f = Fixture::new();
    let c = f.open();
    create(&c, "pw").lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let sb = unlock(&b, "pw").unwrap();
    sb.save(None, EntryKind::Note, None, "from b".into(), "".into()).unwrap();
    sb.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    s.save(None, EntryKind::Note, None, "here".into(), "".into()).unwrap();
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    assert_eq!(titles(&s), ["here"], "not before the reload");
    s.reload().unwrap();
    let mut t = titles(&s);
    t.sort();
    assert_eq!(t, ["from b", "here"]);
    // The session goes on: it can still write, and everything survives a reopen.
    s.save(None, EntryKind::Note, None, "after".into(), "".into()).unwrap();
    s.lock().unwrap();
    assert!(s.reload().is_err(), "a locked session cannot reload");
    let mut t = titles(&unlock(&c, "pw").unwrap());
    t.sort();
    assert_eq!(t, ["after", "from b", "here"]);
}

#[test]
fn a_photo_removed_here_and_kept_by_an_edit_elsewhere_comes_back() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "text".into()).unwrap();
    let photo = s.add_attachment(id.clone(), vec![9; 9000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap().attachment_id;
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    // Here the photo goes (its blocks are erased at once); there the text is edited later.
    let s = unlock(&c, "pw").unwrap();
    s.remove_attachment(id.clone(), photo.clone()).unwrap();
    let sb = unlock(&b, "pw").unwrap();
    std::thread::sleep(std::time::Duration::from_millis(5));
    sb.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "text, edited there".into()).unwrap();
    sb.lock().unwrap();

    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    // The later edit refers to the photo, whose blocks here are erased: reloading turns them
    // into chaff, and merging the same copy again brings the real ones.
    assert!(s.reload().unwrap() > 0, "the erased parts were found");
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    assert_eq!(s.reload().unwrap(), 0);
    let e = s.entry(id).unwrap().unwrap();
    assert_eq!(e.body, "text, edited there");
    assert_eq!(s.attachment_data(photo).unwrap(), vec![9; 9000]);
}

#[test]
fn an_entry_deleted_here_and_edited_elsewhere_keeps_its_photo() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "text".into()).unwrap();
    let photo = s.add_attachment(id.clone(), vec![4; 6000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap().attachment_id;
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let s = unlock(&c, "pw").unwrap();
    s.delete(id.clone()).unwrap();
    let sb = unlock(&b, "pw").unwrap();
    sb.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "still needed".into()).unwrap();
    sb.lock().unwrap();

    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    if s.reload().unwrap() > 0 {
        c.merge_from(pb, u32::MAX).unwrap().blocks();
        s.reload().unwrap();
    }
    // The delete and the edit are concurrent: the edit is a live head, so the entry stays.
    let e = s.entry(id).unwrap().expect("the edited entry is there");
    assert_eq!(e.body, "still needed");
    assert_eq!(s.attachment_data(photo).unwrap(), vec![4; 6000]);
}
#[test]
fn a_half_erased_photo_is_healed_part_by_part() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "n".into(), "text".into()).unwrap();
    let data: Vec<u8> = (0..12_000u32).map(|i| (i % 251) as u8).collect();
    let photo = s.add_attachment(id.clone(), data.clone(), "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap().attachment_id;
    s.lock().unwrap();
    let (pb, b) = device(&f, "b.bin");
    let blob_loc = locators_of(&c, &f.path, "pw").swap_remove(2);
    let before = blocks_of(&f.path);
    let s = unlock(&c, "pw").unwrap();
    s.remove_attachment(id.clone(), photo.clone()).unwrap();
    s.lock().unwrap();
    // As if the erasing stopped halfway: one of the photo's erased parts gets its old bytes back.
    let after = blocks_of(&f.path);
    let parts: Vec<usize> =
        (0..before.len()).filter(|&i| before[i] != after[i] && locator::matches(&blob_loc, &before[i][..NONCE_LEN])).collect();
    assert_eq!(parts.len(), 3, "12 000 bytes are three parts, all erased");
    Heap::new(&f.path).overwrite(&[(parts[1] as u32, before[parts[1]].clone())]).unwrap();

    let sb = unlock(&b, "pw").unwrap();
    sb.save(Some(id.clone()), EntryKind::Note, None, "n".into(), "edited there".into()).unwrap();
    sb.lock().unwrap();
    c.merge_from(pb.clone(), u32::MAX).unwrap().blocks();
    let s = unlock(&c, "pw").unwrap();
    c.merge_from(pb, u32::MAX).unwrap().blocks();
    s.reload().unwrap();
    assert_eq!(s.attachment_data(photo).unwrap(), data);
}

#[test]
fn erasing_and_shredding_look_the_same_without_a_key() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let before = blocks_of(&f.path);
    // One vault erases an old revision, the other is destroyed.
    let d = unlock(&c, "D").unwrap();
    let id = d.entries().unwrap()[0].entry_id.clone();
    d.save(Some(id), EntryKind::Note, None, "groceries".into(), "milk".into()).unwrap();
    d.lock().unwrap();
    c.delete_vault(unlock(&c, "R").unwrap()).unwrap();
    let after = blocks_of(&f.path);
    let changed: Vec<usize> = (0..before.len()).filter(|&i| before[i] != after[i]).collect();
    assert!(changed.len() >= 4);
    // Every changed block keeps the first 16 bytes and nothing else: no way to tell which is which.
    for i in changed {
        assert_eq!(before[i][..R_LEN], after[i][..R_LEN]);
        assert_ne!(before[i][R_LEN..NONCE_LEN], after[i][R_LEN..NONCE_LEN]);
    }
}
#[test]
fn a_wipe_rule_holds_against_the_sync_file_on_this_device() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let d = unlock(&c, "D").unwrap();
    c.arm_wipe(d.clone(), "R".into(), None).unwrap();
    d.lock().unwrap();
    let cloud = path_of(&f, "cloud.bin");
    c.backup_to(cloud.clone()).unwrap(); // the sync file still holds R

    unlock(&c, "D").unwrap().lock().unwrap(); // the rule fires
    assert_eq!(c.merge_from(cloud, u32::MAX).unwrap().blocks(), 0, "the sync file brings nothing back");
    assert!(unlock(&c, "R").is_none());
    // Nothing of R is left for whoever later gets its password: no block matches its locator.
    let salt = Heap::new(&f.path).read_salt().unwrap();
    let pk = PasswordKeys::of("R", &salt).unwrap();
    assert!(blocks_of(&f.path).iter().all(|b| !locator::matches(&pk.loc, &b[..NONCE_LEN])));
    assert_eq!(titles(&unlock(&c, "D").unwrap()), ["groceries"]);
}

#[test]
fn a_deleted_vault_stays_deleted_after_a_merge() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let old = path_of(&f, "old.bin");
    c.backup_to(old.clone()).unwrap();
    c.delete_vault(unlock(&c, "R").unwrap()).unwrap();
    assert_eq!(c.merge_from(old, u32::MAX).unwrap().blocks(), 0);
    assert!(unlock(&c, "R").is_none());
}
#[test]
fn merge_refuses_another_container() {
    let f = Fixture::new();
    let c = f.open();
    let g = Fixture::new();
    g.open();
    assert!(c.merge_from(g.path.to_string_lossy().into(), u32::MAX).is_err());
}

// ---- Indistinguishability (single snapshot) --------------------------------------------

/// Every locator a vault owns: its keywrap's password locator, meta, blob and PAD.
fn locators_of(c: &Container, path: &Path, pw: &str) -> Vec<Key> {
    let salt = Heap::new(path).read_salt().unwrap();
    let pk = PasswordKeys::of(pw, &salt).unwrap();
    let s = unlock(c, pw).unwrap();
    let mut out = vec![pk.loc.duplicate()];
    {
        let inner = s.inner.lock().unwrap();
        let keys = inner.keys().unwrap();
        out.extend(keys.own_locators().iter().map(|k| k.duplicate()));
    }
    s.lock().unwrap();
    out
}

fn blocks_of(path: &Path) -> Vec<Vec<u8>> {
    let h = Heap::new(path);
    (0..h.block_count().unwrap()).map(|i| h.read_block(i).unwrap()).collect()
}

fn owned(block: &[u8], locs: &[Key]) -> bool {
    locs.iter().any(|k| locator::matches(k, &block[..NONCE_LEN]))
}

/// Short entries maximise zero padding; edits leave PADs; deletes leave tombstones.
fn fill(c: &Container, pw: &str, entries: usize) {
    let s = create(c, pw);
    for i in 0..entries {
        let id = s.save(None, EntryKind::Note, None, format!("entry {i}"), format!("short text {i}")).unwrap();
        if i % 3 == 0 {
            s.save(Some(id.clone()), EntryKind::Note, None, format!("entry {i}"), format!("edited {i}")).unwrap();
        }
        if i % 10 == 0 {
            s.delete(id).unwrap();
        }
    }
    s.lock().unwrap();
}

fn concat(set: &[Vec<u8>], range: std::ops::Range<usize>) -> Vec<u8> {
    set.iter().flat_map(|b| b[range.clone()].iter().copied()).collect()
}

fn histogram(bytes: &[u8]) -> [f64; 256] {
    let mut h = [0f64; 256];
    for &b in bytes {
        h[b as usize] += 1.0;
    }
    h
}

/// Normal approximation (Wilson–Hilferty) of a χ²(255) statistic.
fn z_of(chi2: f64) -> f64 {
    let k = 255.0;
    let v = 2.0 / (9.0 * k);
    ((chi2 / k).powf(1.0 / 3.0) - (1.0 - v)) / v.sqrt()
}

fn uniform_z(bytes: &[u8]) -> f64 {
    let h = histogram(bytes);
    let e = bytes.len() as f64 / 256.0;
    z_of(h.iter().map(|o| (o - e).powi(2) / e).sum())
}

/// χ² homogeneity on a 2×256 table.
fn same_z(a: &[u8], b: &[u8]) -> f64 {
    let (ha, hb) = (histogram(a), histogram(b));
    let (na, nb) = (a.len() as f64, b.len() as f64);
    let mut chi2 = 0.0;
    for i in 0..256 {
        let col = ha[i] + hb[i];
        if col == 0.0 {
            continue;
        }
        let (ea, eb) = (col * na / (na + nb), col * nb / (na + nb));
        chi2 += (ha[i] - ea).powi(2) / ea + (hb[i] - eb).powi(2) / eb;
    }
    z_of(chi2)
}

fn compress_ratio(data: &[u8]) -> f64 {
    use std::io::Write;
    let mut e = flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::best());
    e.write_all(data).unwrap();
    e.finish().unwrap().len() as f64 / data.len() as f64
}

/// From the decoy holder's point of view, a hidden vault's blocks must look like chaff, and a
/// two-vault container's unknown blocks like a one-vault one's. Real cipher output is uniform
/// by construction, so this guards the implementation (headers, padding, locators, PADs).
/// Thresholds |z| < 5: about 6·10⁻⁷ false alarms per check.
#[test]
fn hidden_vault_is_indistinguishable_from_chaff() {
    let one = Fixture::new();
    let c1 = one.open();
    fill(&c1, "decoy", 120);
    let decoy1 = locators_of(&c1, &one.path, "decoy");
    let unknown_one: Vec<Vec<u8>> = blocks_of(&one.path).into_iter().filter(|b| !owned(b, &decoy1)).collect();

    let two = Fixture::new();
    let c2 = two.open();
    fill(&c2, "decoy", 120);
    fill(&c2, "hidden", 120);
    let decoy2 = locators_of(&c2, &two.path, "decoy");
    let hidden_locs = locators_of(&c2, &two.path, "hidden");
    let all = blocks_of(&two.path);
    let hidden: Vec<Vec<u8>> = all.iter().filter(|b| owned(b, &hidden_locs)).cloned().collect();
    let unknown_two: Vec<Vec<u8>> = all.iter().filter(|b| !owned(b, &decoy2)).cloned().collect();
    let chaff: Vec<Vec<u8>> = unknown_two.iter().filter(|b| !owned(b, &hidden_locs)).cloned().collect();
    assert!(hidden.len() >= 150 && chaff.len() >= 100, "hidden {} chaff {}", hidden.len(), chaff.len());

    let regions = [
        ("whole block", 0..BLOCK_SIZE),
        ("nonce random part", 0..R_LEN),
        ("locator", R_LEN..NONCE_LEN),
        ("ciphertext head", NONCE_LEN..NONCE_LEN + 64),
        ("ciphertext tail", BLOCK_SIZE - 1024..BLOCK_SIZE),
    ];
    for (name, r) in regions {
        for (set_name, set) in [("hidden", &hidden), ("chaff", &chaff), ("unknown 1", &unknown_one), ("unknown 2", &unknown_two)] {
            let z = uniform_z(&concat(set, r.clone()));
            assert!(z.abs() < 5.0, "{set_name}, {name}: z = {z:.2}");
        }
        let z = same_z(&concat(&hidden, r.clone()), &concat(&chaff, r.clone()));
        assert!(z.abs() < 5.0, "hidden vs chaff, {name}: z = {z:.2}");
        let z = same_z(&concat(&unknown_one, r.clone()), &concat(&unknown_two, r.clone()));
        assert!(z.abs() < 5.0, "unknown 1 vs 2, {name}: z = {z:.2}");
    }
    for (set_name, set) in [("hidden", &hidden), ("chaff", &chaff)] {
        let bytes = concat(set, 0..BLOCK_SIZE);
        let ratio = compress_ratio(&bytes);
        assert!(ratio > 0.99, "{set_name} compresses to {ratio}");
        let ones: u64 = bytes.iter().map(|b| b.count_ones() as u64).sum();
        let n = bytes.len() as f64 * 8.0;
        let z = (ones as f64 - n / 2.0) / (n / 4.0).sqrt();
        assert!(z.abs() < 5.0, "{set_name} monobit z = {z:.2}");
    }
}

#[test]
fn a_key_file_is_needed_alongside_the_password_and_can_be_added_and_removed() {
    use crate::container::{backup_opens, keyfile_digest};
    let f = Fixture::new();
    let c = f.open();
    let key = keyfile_digest(vec![7; 3000]).unwrap();
    let other = keyfile_digest(vec![8; 3000]).unwrap();
    let s = c.create_vault("pw".into(), Some(key.clone())).unwrap().expect("free");
    s.save(None, EntryKind::Note, None, "with key".into(), "".into()).unwrap();
    s.lock().unwrap();
    assert!(unlock(&c, "pw").is_none());
    assert!(c.unlock("pw".into(), Some(other.clone())).unwrap().is_none());
    assert!(c.unlock("nope".into(), Some(key.clone())).unwrap().is_none());
    assert_eq!(titles(&c.unlock("pw".into(), Some(key.clone())).unwrap().unwrap()), ["with key"]);
    assert!(c.unlock("pw".into(), Some(vec![1; 31])).is_err());

    // The same password without the file is another vault.
    create(&c, "pw").lock().unwrap();
    assert!(titles(&unlock(&c, "pw").unwrap()).is_empty());

    // Remove the key file: the password alone is taken now, so pick another one.
    let s = c.unlock("pw".into(), Some(key.clone())).unwrap().unwrap();
    assert_eq!(c.change_password(s.clone(), "pw".into(), None, "pw2".into(), None).unwrap(), ChangePasswordResult::WrongPassword);
    assert_eq!(c.change_password(s.clone(), "pw".into(), Some(key.clone()), "pw".into(), None).unwrap(), ChangePasswordResult::PasswordTaken);
    assert_eq!(c.change_password(s.clone(), "pw".into(), Some(key.clone()), "pw2".into(), None).unwrap(), ChangePasswordResult::Changed);
    s.lock().unwrap();
    assert!(c.unlock("pw".into(), Some(key.clone())).unwrap().is_none());
    assert_eq!(titles(&unlock(&c, "pw2").unwrap()), ["with key"]);

    // And add another one back.
    let s = unlock(&c, "pw2").unwrap();
    assert_eq!(c.change_password(s.clone(), "pw2".into(), None, "pw2".into(), Some(other.clone())).unwrap(), ChangePasswordResult::Changed);
    s.lock().unwrap();
    assert!(unlock(&c, "pw2").is_none());
    assert_eq!(titles(&c.unlock("pw2".into(), Some(other.clone())).unwrap().unwrap()), ["with key"]);

    // A backup is checked with the key file too.
    let backup = f.path.with_extension("bak");
    c.backup_to(backup.to_string_lossy().into()).unwrap();
    let b: String = backup.to_string_lossy().into();
    assert!(!backup_opens(b.clone(), "pw2".into(), None).unwrap());
    assert!(backup_opens(b, "pw2".into(), Some(other)).unwrap());
}

#[test]
fn a_key_file_counts_by_its_first_mib_and_cannot_be_empty() {
    use crate::container::keyfile_digest;
    let mut big = vec![3u8; KEYFILE_HEAD];
    let head = keyfile_digest(big.clone()).unwrap();
    big.extend_from_slice(&[9; 100]);
    assert_eq!(keyfile_digest(big).unwrap(), head);
    assert_ne!(keyfile_digest(vec![3u8; KEYFILE_HEAD - 1]).unwrap(), head);
    assert!(keyfile_digest(vec![]).is_err());
}

#[test]
fn an_attached_file_keeps_its_name_without_a_path() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "docs".into(), "".into()).unwrap();
    let a = s.add_attachment(id.clone(), vec![1; 5000], "application/pdf".into(), None, 0, 0, 0, "../x/\u{7}report.pdf".into()).unwrap();
    assert_eq!(a.name, "report.pdf");
    s.lock().unwrap();
    let s = unlock(&c, "pw").unwrap();
    let e = s.entry(id).unwrap().unwrap();
    assert_eq!(e.attachments[0].name, "report.pdf");
    assert_eq!(e.attachments[0].mime, "application/pdf");
}

#[test]
fn a_repeating_to_do_moves_to_its_next_date_when_ticked() {
    use crate::repeat::{days, Repeat, RepeatUnit};
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let id = s.save(None, EntryKind::Todo, None, "water the plants".into(), "".into()).unwrap();
    let mon = days(2026, 12, 7) as i32;
    // Without a rule, ticking just ticks.
    let once = s.save(None, EntryKind::Todo, None, "once".into(), "".into()).unwrap();
    assert_eq!(s.complete(once.clone(), mon).unwrap(), None);
    assert!(s.entry(once).unwrap().unwrap().done);
    // A rule with no due date starts on its first day; Monday and Thursday.
    let rule = Repeat { unit: RepeatUnit::Week, every: 1, weekdays: 0b1001, day: 0 };
    s.set_repeat(id.clone(), Some(rule.clone()), mon + 1).unwrap();
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert_eq!((e.due_date, e.repeat), (Some(mon + 3), Some(rule)));
    assert_eq!(s.complete(id.clone(), mon + 3).unwrap(), Some(mon + 7));
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert!(!e.done, "it stays open");
    assert_eq!(e.due_date, Some(mon + 7));
    // Clearing the due date stops it repeating.
    s.set_due(vec![id.clone()], None).unwrap();
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert_eq!((e.due_date, e.repeat), (None, None));
    assert_eq!(s.complete(id.clone(), mon).unwrap(), None);
    assert!(s.set_due(vec![id.clone()], Some(-1)).is_err());
    assert!(s.set_repeat(id, Some(Repeat { unit: RepeatUnit::Day, every: 0, weekdays: 0, day: 0 }), mon).is_err());
}

#[test]
fn a_torn_block_from_a_failed_write_does_not_take_later_saves_with_it() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "old".into(), "first".into()).unwrap();
    // An append that died halfway in this session: no reopen, so no repair at open.
    let mut bytes = fs::read(&f.path).unwrap();
    bytes.extend_from_slice(&[0; 1500]);
    fs::write(&f.path, bytes).unwrap();
    let new = s.save(None, EntryKind::Note, None, "new".into(), "made after".into()).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "old".into(), "edited after".into()).unwrap();
    s.lock().unwrap();
    assert_eq!(f.len() % BLOCK_SIZE as u64, 0);

    let s = unlock(&f.open(), "pw").unwrap();
    assert_eq!(s.entry(id).unwrap().unwrap().body, "edited after");
    assert_eq!(s.entry(new).unwrap().unwrap().body, "made after");
}

#[test]
fn a_nonce_cache_that_cannot_be_written_fails_no_save() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    crate::heap::fail_cache_writes(true);
    let saved = s.save(None, EntryKind::Note, None, "retry".into(), "".into());
    crate::heap::fail_cache_writes(false);
    assert!(saved.is_ok(), "the note is on disk: {saved:?}");
    s.lock().unwrap();
    assert_eq!(titles(&unlock(&f.open(), "pw").unwrap()), ["retry"]);
}

#[test]
fn a_nonce_cache_that_cannot_be_written_still_remaps_after_reclaim() {
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "photo".into(), "x".repeat(10_000)).unwrap();
    let photo: Vec<u8> = (0..9_000u32).map(|i| (i % 251) as u8).collect();
    let a = s.add_attachment(id.clone(), photo.clone(), "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap().attachment_id;
    s.save(Some(id.clone()), EntryKind::Note, None, "photo".into(), "short".into()).unwrap();
    let pads = s.reclaimable_blocks().unwrap();
    assert!(pads > 0);
    let before = f.len();
    crate::heap::fail_cache_writes(true);
    let freed = c.reclaim_space(s.clone());
    crate::heap::fail_cache_writes(false);
    assert_eq!(freed.unwrap(), pads);
    assert!(f.len() < before);
    assert_eq!(s.attachment_data(a.clone()).unwrap(), photo, "indices moved with the blocks");
    s.save(Some(id.clone()), EntryKind::Note, None, "photo".into(), "after reclaim".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&f.open(), "pw").unwrap();
    assert_eq!(s.entry(id).unwrap().unwrap().body, "after reclaim");
    assert_eq!(s.attachment_data(a).unwrap(), photo);
}

#[test]
fn task_boxes_are_counted_outside_code() {
    let body = "- [ ] a\n- [x] b\n  * [X] c\n```\n- [ ] not in code\n```\n> - [ ] quoted\n1. [ ] numbered\n- [] no\n-[ ] no\n- [ ]tight";
    assert_eq!(crate::session::checks(body), (2, 5));
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    s.save(None, EntryKind::Todo, None, "trip".into(), "- [x] tickets\n- [ ] bag\n- [ ] keys".into()).unwrap();
    let e = &s.entries().unwrap()[0];
    assert_eq!((e.checks_done, e.checks_total), (1, 3));
}

#[test]
fn history_shows_older_texts_until_purged_and_restores_them() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    let id = s.save(None, EntryKind::Note, None, "t".into(), "first".into()).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "second".into()).unwrap();
    assert!(s.history(id.clone()).unwrap().is_empty(), "immediate mode keeps nothing");
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "third".into()).unwrap();
    s.set_pinned(vec![id.clone()], true).unwrap();
    let h = s.history(id.clone()).unwrap();
    assert_eq!(h.iter().map(|r| r.body.as_str()).collect::<Vec<_>>(), ["second"], "one per text, the current one left out");
    s.restore_revision(id.clone(), h[0].revision_id.clone()).unwrap();
    let e = s.entry(id.clone()).unwrap().unwrap();
    assert_eq!(e.body, "second");
    assert!(e.pinned, "only the text comes back");
    s.purge_now().unwrap();
    assert!(s.history(id.clone()).unwrap().is_empty());
    assert!(s.restore_revision(id, h[0].revision_id.clone()).is_err());
}

#[test]
fn a_burnt_entry_is_erased_at_once_even_in_manual_mode() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    let id = s.save(None, EntryKind::Note, None, "secret".into(), "v1".into()).unwrap();
    let a = s.add_attachment(id.clone(), vec![7; 9000], "image/jpeg".into(), None, 0, 1, 1, String::new()).unwrap().attachment_id;
    let keep = s.save(None, EntryKind::Note, None, "keep".into(), "x".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "secret".into(), "v2".into()).unwrap();
    assert!(s.pending_purge_blocks().unwrap() > 0, "manual mode keeps v1 for now");
    let pads = s.reclaimable_blocks().unwrap();
    assert_eq!(s.burn(vec![id.clone()]).unwrap(), 1);
    assert!(s.entry(id.clone()).unwrap().is_none());
    assert_eq!(s.pending_purge_blocks().unwrap(), 0, "nothing of it waits");
    assert!(s.reclaimable_blocks().unwrap() > pads + 2, "revisions and the photo erased");
    assert!(s.attachment_data(a.clone()).is_err());
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    assert_eq!(titles(&s), ["keep"]);
    assert!(s.entry(keep).unwrap().is_some());
    assert!(s.attachment_data(a).is_err());
}

#[test]
fn entries_burn_when_their_time_comes() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let soon = s.save(None, EntryKind::Note, None, "soon".into(), "".into()).unwrap();
    let later = s.save(None, EntryKind::Note, None, "later".into(), "".into()).unwrap();
    let read = s.save(None, EntryKind::Note, None, "read".into(), "".into()).unwrap();
    s.set_burn(soon.clone(), Some(1_000), false).unwrap();
    s.set_burn(later.clone(), Some(5_000), false).unwrap();
    s.set_burn(read.clone(), None, true).unwrap();
    let e = s.entry(read.clone()).unwrap().unwrap();
    assert!(e.burn_on_read && e.burn_at_ms.is_none());
    assert_eq!(s.entry(later.clone()).unwrap().unwrap().burn_at_ms, Some(5_000));
    assert_eq!(s.burn_due(2_000).unwrap(), 1);
    let mut t = titles(&s);
    t.sort();
    assert_eq!(t, ["later", "read"]);
    s.set_burn(later.clone(), None, false).unwrap();
    assert_eq!(s.burn_due(9_000).unwrap(), 0);
    assert!(s.set_burn(later, Some(-1), false).is_err());
}

#[test]
fn read_only_and_doing_are_flags_and_ticking_off_ends_doing() {
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let n = s.save(None, EntryKind::Note, None, "n".into(), "".into()).unwrap();
    s.set_read_only(vec![n.clone()], true).unwrap();
    assert!(s.entry(n.clone()).unwrap().unwrap().read_only);
    s.set_read_only(vec![n.clone()], false).unwrap();
    assert!(!s.entries().unwrap()[0].read_only);

    let t = s.save(None, EntryKind::Todo, None, "task".into(), "".into()).unwrap();
    s.set_done(t.clone(), true).unwrap();
    s.set_doing(vec![t.clone()], true).unwrap();
    let e = s.entry(t.clone()).unwrap().unwrap();
    assert!(e.doing && !e.done, "into progress unticks");
    s.set_done(t.clone(), true).unwrap();
    let e = s.entry(t.clone()).unwrap().unwrap();
    assert!(e.done && !e.doing);
    s.set_doing(vec![t.clone()], true).unwrap();
    assert!(s.complete(t.clone(), 20_000).unwrap().is_none());
    assert!(!s.entry(t).unwrap().unwrap().doing);
}

#[test]
fn a_restored_version_keeps_the_replaced_text_in_the_history() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    let s = create(&c, "pw");
    s.set_purge_mode(PurgeMode::Manual).unwrap();
    let id = s.save(None, EntryKind::Note, None, "t".into(), "old".into()).unwrap();
    s.lock().unwrap();

    let s = unlock(&c, "pw").unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "new".into()).unwrap();
    let old = s.history(id.clone()).unwrap();
    assert_eq!(old.iter().map(|r| r.body.as_str()).collect::<Vec<_>>(), ["old"]);
    s.restore_revision(id.clone(), old[0].revision_id.clone()).unwrap();
    assert_eq!(s.history(id.clone()).unwrap().iter().map(|r| r.body.as_str()).collect::<Vec<_>>(), ["new"], "the current text is not repeated");
    s.lock().unwrap();

    let s = unlock(&f.open(), "pw").unwrap();
    assert_eq!(s.entry(id.clone()).unwrap().unwrap().body, "old");
    let h = s.history(id).unwrap();
    assert!(h.iter().any(|r| r.body == "new"), "the replaced edit survived the reopen");
}

#[test]
fn a_read_only_entry_keeps_its_text_and_attachments() {
    use crate::container::CoreError;
    let f = Fixture::new();
    let s = create(&f.open(), "pw");
    let id = s.save(None, EntryKind::Note, None, "t".into(), "text".into()).unwrap();
    let a = s.add_attachment(id.clone(), vec![1; 100], "audio/aac".into(), None, 10, 0, 0, String::new()).unwrap().attachment_id;
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "text 2".into()).unwrap();
    s.set_read_only(vec![id.clone()], true).unwrap();
    assert!(matches!(s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "changed".into()), Err(CoreError::ReadOnly)));
    assert!(matches!(s.add_attachment(id.clone(), vec![2; 10], "audio/aac".into(), None, 1, 0, 0, String::new()), Err(CoreError::ReadOnly)));
    assert!(matches!(s.remove_attachment(id.clone(), a.clone()), Err(CoreError::ReadOnly)));
    assert!(matches!(s.reorder_attachments(id.clone(), vec![a.clone()]), Err(CoreError::ReadOnly)));
    // The same text again and the other settings still go through.
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "text 2".into()).unwrap();
    s.set_pinned(vec![id.clone()], true).unwrap();
    s.set_read_only(vec![id.clone()], false).unwrap();
    s.save(Some(id.clone()), EntryKind::Note, None, "t".into(), "changed".into()).unwrap();
    let e = s.entry(id).unwrap().unwrap();
    assert_eq!((e.body.as_str(), e.pinned, e.attachments.len()), ("changed", true, 1));
}

#[test]
fn a_quick_key_opens_its_vault_until_the_password_changes() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let old_wrap: Vec<Vec<u8>> = {
        let pk = PasswordKeys::of("R", &Heap::new(&f.path).read_salt().unwrap()).unwrap();
        blocks_of(&f.path).into_iter().filter(|b| locator::matches(&pk.loc, &b[..NONCE_LEN])).collect()
    };
    let r = unlock(&c, "R").unwrap();
    let before = blocks_of(&f.path);
    let key = r.quick_key().unwrap();
    assert_eq!(blocks_of(&f.path), before, "making a quick key leaves no trace in the container");
    r.lock().unwrap();
    assert!(r.quick_key().is_err());

    // After a restart, and on after the vault was written to and its space reclaimed.
    let c = f.open();
    let r = c.unlock_with(key.clone()).unwrap().unwrap();
    assert_eq!(titles(&r), ["secret"]);
    r.save(None, EntryKind::Note, None, "more".into(), "".into()).unwrap();
    c.reclaim_space(r.clone()).unwrap();
    assert_eq!(r.quick_key().unwrap(), key);
    r.lock().unwrap();
    assert_eq!(titles(&c.unlock_with(key.clone()).unwrap().unwrap()).len(), 2);

    // It goes with the password it was made under, even if the old KEYWRAP comes back.
    let r = unlock(&c, "R").unwrap();
    assert_eq!(c.change_password(r.clone(), "R".into(), None, "R2".into(), None).unwrap(), ChangePasswordResult::Changed);
    let new_key = r.quick_key().unwrap();
    r.lock().unwrap();
    assert!(c.unlock_with(key.clone()).unwrap().is_none());
    Heap::new(&f.path).append(&old_wrap).unwrap();
    let c = f.open();
    assert!(c.unlock_with(key.clone()).unwrap().is_none(), "revoked");
    assert_eq!(titles(&c.unlock_with(new_key).unwrap().unwrap()).len(), 2);
    assert!(c.unlock_with(key[1..].to_vec()).is_err());

    // Another container.
    let g = Fixture::new();
    assert!(g.open().unlock_with(key).unwrap().is_none());
}

#[test]
fn a_quick_key_dies_with_its_vault_and_fires_the_wipe_rule() {
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let r = unlock(&c, "R").unwrap();
    let real = r.quick_key().unwrap();
    r.lock().unwrap();
    let d = unlock(&c, "D").unwrap();
    let decoy = d.quick_key().unwrap();
    assert!(!d.rule_fired());
    c.arm_wipe(d.clone(), "R".into(), None).unwrap();
    d.lock().unwrap();

    let d = c.unlock_with(decoy.clone()).unwrap().unwrap();
    assert!(d.rule_fired() && !d.wipe_armed().unwrap());
    assert_eq!(titles(&d), ["groceries"]);
    assert!(c.unlock_with(real).unwrap().is_none());
    assert!(unlock(&c, "R").is_none());
    d.lock().unwrap();
    let d = c.unlock_with(decoy.clone()).unwrap().unwrap();
    assert!(!d.rule_fired());
    c.delete_vault(d).unwrap();
    assert!(c.unlock_with(decoy).unwrap().is_none());

    // A vault nothing was ever written to opens too.
    let e = create(&c, "E");
    let empty = e.quick_key().unwrap();
    e.lock().unwrap();
    assert!(titles(&c.unlock_with(empty).unwrap().unwrap()).is_empty());
}

#[test]
fn a_theme_and_its_fonts_belong_to_one_vault() {
    use crate::session::PurgeMode;
    let f = Fixture::new();
    let c = f.open();
    two_vaults(&c);
    let font: Vec<u8> = (0..20_000u32).map(|i| (i % 251) as u8).collect();
    let r = unlock(&c, "R").unwrap();
    assert_eq!(r.theme().unwrap(), None);
    r.set_theme(Some(":root { --font: \"Lora\" }".into())).unwrap();
    let id = r.add_font("Lora".into(), font.clone()).unwrap().attachment_id;
    // The other settings and the theme leave each other alone.
    r.set_purge_mode(PurgeMode::Manual).unwrap();
    assert!(r.add_font("empty".into(), vec![]).is_err());
    assert!(r.set_theme(Some("x".repeat(MAX_THEME_BYTES + 1))).is_err());
    assert_eq!(titles(&r), ["secret"], "not an entry");
    r.lock().unwrap();

    let c = f.open();
    let d = unlock(&c, "D").unwrap();
    assert_eq!((d.theme().unwrap(), d.fonts().unwrap().len()), (None, 0));
    assert!(d.attachment_data(id.clone()).is_err());
    d.lock().unwrap();
    let r = unlock(&c, "R").unwrap();
    assert_eq!(r.theme().unwrap().unwrap(), ":root { --font: \"Lora\" }");
    assert_eq!(r.purge_mode().unwrap(), PurgeMode::Manual);
    let fonts = r.fonts().unwrap();
    assert_eq!((fonts.len(), fonts[0].name.as_str(), fonts[0].attachment_id.as_str()), (1, "Lora", id.as_str()));
    assert_eq!(r.attachment_data(id.clone()).unwrap(), font);
    c.reclaim_space(r.clone()).unwrap();
    assert_eq!(r.attachment_data(id.clone()).unwrap(), font);

    // The usual look is a choice of its own; no theme at all is another.
    r.set_theme(Some(String::new())).unwrap();
    assert_eq!(r.theme().unwrap().as_deref(), Some(""));
    r.set_theme(None).unwrap();
    assert_eq!(r.theme().unwrap(), None);
    r.set_purge_mode(PurgeMode::Immediate).unwrap();
    r.remove_font(id.clone()).unwrap();
    assert!(r.fonts().unwrap().is_empty());
    assert!(r.attachment_data(id).is_err());
}

#[test]
fn fonts_are_limited_and_reach_another_device() {
    let f = Fixture::new();
    f.open();
    let (pa, a) = device(&f, "a.bin");
    let s = create(&a, "p");
    for i in 0..MAX_FONTS {
        s.add_font(format!("F{i}"), vec![i as u8 + 1; 5_000]).unwrap();
    }
    assert!(s.add_font("one more".into(), vec![1; 10]).is_err());
    s.set_theme(Some("h1 { color: red }".into())).unwrap();
    s.lock().unwrap();
    let (_, b) = device(&f, "b.bin");
    b.merge_from(pa, u32::MAX).unwrap();
    let s = unlock(&b, "p").unwrap();
    assert_eq!(s.theme().unwrap().as_deref(), Some("h1 { color: red }"));
    for (i, x) in s.fonts().unwrap().into_iter().enumerate() {
        assert_eq!(s.attachment_data(x.attachment_id).unwrap(), vec![i as u8 + 1; 5_000]);
    }
}
