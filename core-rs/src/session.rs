//! An unlocked vault, from unlock until close.

use crate::attachment::{self, AttachmentRef};
use crate::chaff;
use crate::container::{append_shuffled, chaff_blocks, guard, CoreError, QuickKey, Result, Shared};
use crate::crypto::{self, Key};
use crate::format::*;
use crate::frame::{Assembler, Frame, Kind};
use crate::heap::Heap;
use crate::keys::{locator, BlockCipher, VaultKeys};
use crate::op::{DeleteOp, Op, PutOp, RevokeOp};
use crate::repeat::Repeat;
use crate::state::State;
use crate::tlv::Field;
use std::collections::{BTreeSet, HashMap, HashSet};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::Zeroizing;

/// The three sections of the app. Unknown entry types from newer versions show as notes.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum EntryKind {
    Note,
    Diary,
    Todo,
}

impl EntryKind {
    fn from_type(t: u8) -> EntryKind {
        match t {
            ENTRY_DIARY => EntryKind::Diary,
            ENTRY_TODO => EntryKind::Todo,
            _ => EntryKind::Note,
        }
    }

    fn entry_type(self) -> u8 {
        match self {
            EntryKind::Note => ENTRY_NOTE,
            EntryKind::Diary => ENTRY_DIARY,
            EntryKind::Todo => ENTRY_TODO,
        }
    }
}

/// Shown in lists: only a short preview crosses into the JVM until an entry is opened.
#[derive(uniffi::Record)]
pub struct EntrySummary {
    pub entry_id: String,
    pub kind: EntryKind,
    pub title: String,
    /// Up to 4 non-blank lines of the body, at most 240 characters.
    pub preview: String,
    pub diary_date: Option<i32>,
    pub created_ms: i64,
    /// Time of the latest revision.
    pub updated_ms: i64,
    pub done: bool,
    pub has_conflict: bool,
    pub folder_id: Option<String>,
    /// 0 = none, 1..=8 = palette index.
    pub color: i32,
    pub pinned: bool,
    /// Set while the entry is in the trash.
    pub trashed_ms: Option<i64>,
    pub attachments: Vec<AttachmentInfo>,
    pub tags: Vec<String>,
    /// To-dos: due date, days since 1970-01-01.
    pub due_date: Option<i32>,
    /// To-dos: how it comes back once done.
    pub repeat: Option<Repeat>,
    /// Only in search results: the body around a match the title and preview do not show.
    pub snippet: Option<Snippet>,
    pub read_only: bool,
    /// Deleted for good once this unix time in ms has passed (see [Session::burn_due]).
    pub burn_at_ms: Option<i64>,
    /// Deleted for good when next opened (see [Session::burn]).
    pub burn_on_read: bool,
    /// To-dos: in progress.
    pub doing: bool,
    /// Task boxes (`- [ ]`, `- [x]`) in the body: ticked, and all.
    pub checks_done: u32,
    pub checks_total: u32,
}

/// An earlier version of an entry's text still in the log (spec §8.2: until it is purged).
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct Revision {
    pub revision_id: String,
    /// When it was written.
    pub updated_ms: i64,
    pub title: String,
    pub body: String,
}

/// Ticked and all task boxes of `body`: list lines `- [ ]` / `- [x]` (also `*`, `+`, `1.`),
/// in quotes too, outside code fences.
pub(crate) fn checks(body: &str) -> (u32, u32) {
    let (mut done, mut all) = (0, 0);
    let mut fence = false;
    for line in body.lines() {
        let mut l = line.trim_start();
        if l.starts_with("```") {
            fence = !fence;
            continue;
        }
        if fence {
            continue;
        }
        while let Some(rest) = l.strip_prefix('>') {
            l = rest.trim_start();
        }
        let rest = if let Some(r) = l.strip_prefix(['-', '*', '+']) {
            r
        } else {
            let digits = l.chars().take_while(char::is_ascii_digit).count();
            if digits == 0 || digits > 9 {
                continue;
            }
            match l[digits..].strip_prefix(['.', ')']) {
                Some(r) => r,
                None => continue,
            }
        };
        let Some(rest) = rest.strip_prefix([' ', '\t']) else { continue };
        let rest = rest.trim_start();
        let mark = match rest.as_bytes() {
            [b'[', m, b']', ..] => *m,
            _ => continue,
        };
        if !matches!(rest.as_bytes().get(3), None | Some(b' ') | Some(b'\t')) {
            continue;
        }
        match mark {
            b' ' => all += 1,
            b'x' | b'X' => {
                all += 1;
                done += 1;
            }
            _ => {}
        }
    }
    (done, all)
}

/// A Markdown link `[text](note:<id>)` or `[text](folder:<id>)` from an entry or a folder
/// to another entry or folder.
#[derive(uniffi::Record, Debug, PartialEq, Eq)]
pub struct NoteLink {
    pub from_id: String,
    pub to_id: String,
}

/// Ids of every `](note:<32 hex>)` and `](folder:<32 hex>)` in `text`, in order, without
/// repeats.
pub(crate) fn note_targets(text: &str) -> Vec<Id> {
    let mut found: Vec<(usize, Id)> = Vec::new();
    for scheme in ["](note:", "](folder:"] {
        for (at, _) in text.match_indices(scheme) {
            let start = at + scheme.len();
            let id = text.get(start..start + 32).filter(|_| text.get(start + 32..).is_some_and(|r| r.starts_with(')'))).and_then(parse_id);
            if let Some(id) = id {
                found.push((at, id));
            }
        }
    }
    found.sort_by_key(|(at, _)| *at);
    let mut out = Vec::new();
    for (_, id) in found {
        if !out.contains(&id) {
            out.push(id);
        }
    }
    out
}

/// `[text](url)` becomes `text`: previews show what the reader sees, not link targets.
fn strip_links(line: &str) -> String {
    let mut out = String::with_capacity(line.len());
    let mut rest = line;
    while let Some(open) = rest.find('[') {
        let after = &rest[open + 1..];
        let Some(close) = after.find("](") else { break };
        let Some(end) = after[close + 2..].find(')') else { break };
        if after[..close].contains('\n') || after[close + 2..close + 2 + end].contains(char::is_whitespace) {
            out.push_str(&rest[..open + 1]);
            rest = after;
            continue;
        }
        out.push_str(&rest[..open]);
        out.push_str(&after[..close]);
        rest = &after[close + 2 + end + 1..];
    }
    out.push_str(rest);
    out
}

/// A line of the body for a list preview, or None for lines that show no text (code fences,
/// rules). Follows the renderer in the app's Markdown.kt: quotes and list markers go, task
/// boxes become ☐ / ☑, bullets become •. Headings and inline styles keep their markers: the
/// app draws them as bold and italic, like read mode.
fn preview_line(line: &str) -> Option<String> {
    let t = line.trim();
    if t.starts_with("```") {
        return None;
    }
    // A toggle (`<details>`): its summary as `▸ summary`, the tags themselves go.
    let lower = t.to_ascii_lowercase();
    if let (Some(open), true) = (lower.find("<summary>"), lower.ends_with("</summary>")) {
        let summary = &t[open + "<summary>".len()..t.len() - "</summary>".len()];
        let summary = summary.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
        return Some(format!("▸ {}", strip_links(summary.trim())));
    }
    if lower.starts_with("<details") || lower == "</details>" {
        return None;
    }
    // A table row `| a | b |` becomes `a · b`; the `|---|:-:|` line under the header goes.
    if t.len() >= 2 && t.starts_with('|') && t.ends_with('|') {
        if t.chars().all(|c| matches!(c, '|' | '-' | ':' | ' ' | '\t')) {
            return None;
        }
        let cells: Vec<&str> = t[1..t.len() - 1].split('|').map(str::trim).collect();
        return Some(strip_links(&cells.join(" · ")));
    }
    let mut marks = t.chars().filter(|c| !c.is_whitespace());
    if let Some(m @ ('-' | '*' | '_')) = marks.next() {
        if marks.clone().count() >= 2 && marks.all(|c| c == m) {
            return None;
        }
    }
    fn after_ws(s: &str) -> Option<&str> {
        s.strip_prefix(char::is_whitespace).map(str::trim_start)
    }
    if let Some(rest) = line.strip_prefix('>') {
        let rest = rest.strip_prefix(char::is_whitespace).unwrap_or(rest);
        return Some(strip_links(rest));
    }
    let body = line.trim_start();
    let indent = &line[..line.len() - body.len()];
    let line = match body.strip_prefix(['-', '*', '+']).and_then(after_ws) {
        Some(item) => {
            let task = ["[ ]", "[x]", "[X]"].iter().find_map(|b| {
                item.strip_prefix(b).filter(|r| r.is_empty() || r.starts_with(char::is_whitespace)).map(|r| (*b == "[ ]", r.trim_start()))
            });
            match task {
                Some((open, r)) => format!("{indent}{} {r}", if open { '☐' } else { '☑' }),
                None => format!("{indent}• {item}"),
            }
        }
        None => line.to_string(),
    };
    Some(strip_links(&line))
}

#[derive(uniffi::Record)]
pub struct TagCount {
    pub name: String,
    /// Entries carrying it, not counting the trash.
    pub count: u32,
}

/// One tag as stored: trimmed, without a leading '#', inner spaces as '-', at most 40 chars.
pub(crate) fn normalize_tag(t: &str) -> Option<String> {
    let t: String = t.trim().trim_start_matches('#').split_whitespace().collect::<Vec<_>>().join("-");
    let t: String = t.chars().take(40).collect();
    (!t.is_empty()).then_some(t)
}

/// Normalized, de-duplicated ignoring case, first spelling wins.
pub(crate) fn normalize_tags(tags: &[String]) -> Vec<String> {
    let mut seen = HashSet::new();
    tags.iter().filter_map(|t| normalize_tag(t)).filter(|t| seen.insert(fold(t))).collect()
}

#[derive(uniffi::Record)]
pub struct EntryDetail {
    pub entry_id: String,
    pub kind: EntryKind,
    pub title: String,
    pub body: String,
    pub diary_date: Option<i32>,
    pub created_ms: i64,
    pub updated_ms: i64,
    pub done: bool,
    pub folder_id: Option<String>,
    pub color: i32,
    pub pinned: bool,
    pub trashed_ms: Option<i64>,
    pub attachments: Vec<AttachmentInfo>,
    pub tags: Vec<String>,
    pub due_date: Option<i32>,
    pub repeat: Option<Repeat>,
    /// Body of a concurrent version, offered for merging (spec §7.1).
    pub conflict_body: Option<String>,
    pub read_only: bool,
    pub burn_at_ms: Option<i64>,
    pub burn_on_read: bool,
    pub doing: bool,
}

#[derive(uniffi::Record, Clone, Debug, PartialEq)]
pub struct AttachmentInfo {
    /// Hex seed; pass it to `attachment_data` / `thumbnail_data`.
    pub attachment_id: String,
    pub mime: String,
    pub size: i64,
    pub has_thumbnail: bool,
    /// Audio length; 0 for images.
    pub duration_ms: i64,
    pub width: i32,
    pub height: i32,
    /// The file's name, for attached files; empty for photos and voice notes.
    pub name: String,
}

fn info(r: &AttachmentRef) -> AttachmentInfo {
    AttachmentInfo {
        attachment_id: hex(&r.seed),
        mime: r.mime.clone(),
        size: r.size as i64,
        has_thumbnail: r.thumb.is_some(),
        duration_ms: r.duration_ms as i64,
        width: r.width as i32,
        height: r.height as i32,
        name: r.name.clone(),
    }
}

/// A file name as it may be stored: no path, no control characters, at most 200 characters.
fn clean_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or("");
    base.chars().filter(|c| !c.is_control()).take(200).collect::<String>().trim().to_owned()
}

fn infos(p: &PutOp) -> Vec<AttachmentInfo> {
    attachment::refs(&p.unknown).map(|r| info(&r)).collect()
}

#[derive(uniffi::Record)]
pub struct Folder {
    pub folder_id: String,
    pub name: String,
    /// The folder it is in; None at the top.
    pub parent_id: Option<String>,
    /// How many folders up to the top: 0 at the top.
    pub depth: u32,
    /// Notes right in it (not in its subfolders), not counting the trash.
    pub note_count: u32,
    /// Its links to entries and folders, as Markdown links (a folder has no text of its own).
    pub body: String,
}

fn attr<'a>(p: &'a PutOp, tag: u8) -> Option<&'a [u8]> {
    p.unknown.iter().find(|f| f.tag == tag).map(|f| f.value.as_slice())
}

/// `fields` with `tag` replaced by `value`, or removed if None.
fn with_attr(fields: &[Field], tag: u8, value: Option<Vec<u8>>) -> Vec<Field> {
    let mut out: Vec<Field> = fields.iter().filter(|f| f.tag != tag).cloned().collect();
    if let Some(value) = value {
        out.push(Field { tag, value });
    }
    out
}

fn is_done(p: &PutOp) -> bool {
    attr(p, T_DONE) == Some(&[1])
}

fn folder_of(p: &PutOp) -> Option<Id> {
    attr(p, T_FOLDER).and_then(|b| b.try_into().ok())
}

fn trashed_ms(p: &PutOp) -> Option<u64> {
    attr(p, T_TRASHED).and_then(|b| b.try_into().ok()).map(u64::from_le_bytes)
}

fn due_of(p: &PutOp) -> Option<u32> {
    attr(p, T_DUE).and_then(|b| b.try_into().ok()).map(u32::from_le_bytes)
}

/// The rule only counts with a due date to count from.
fn repeat_of(p: &PutOp) -> Option<Repeat> {
    due_of(p).and(attr(p, T_REPEAT)).and_then(Repeat::decode)
}

fn flag(p: &PutOp, tag: u8) -> bool {
    attr(p, tag) == Some(&[1])
}

/// Text and attachments of a read-only entry are not changed (its other settings may be).
fn writable(p: &PutOp) -> Result<()> {
    if flag(p, T_READ_ONLY) {
        return Err(CoreError::ReadOnly);
    }
    Ok(())
}

fn burn_at(p: &PutOp) -> Option<u64> {
    attr(p, T_BURN_AT).and_then(|b| b.try_into().ok()).map(u64::from_le_bytes)
}

fn color_of(p: &PutOp) -> i32 {
    match attr(p, T_COLOR) {
        Some([c]) if (1..=8).contains(c) => *c as i32,
        _ => 0,
    }
}

/// Case-, accent- and ё/е-insensitive form for search. Marks are stripped only from Latin
/// letters, so Cyrillic й stays distinct from и.
pub(crate) fn fold(s: &str) -> String {
    use unicode_normalization::UnicodeNormalization;
    let mut out = String::with_capacity(s.len());
    for c in s.chars().flat_map(char::to_lowercase) {
        if c == 'ё' {
            out.push('е');
        } else if (c as u32) < 0x0250 && !c.is_ascii() {
            out.extend(c.to_string().nfd().filter(|d| !('\u{0300}'..='\u{036F}').contains(d)));
        } else {
            out.push(c);
        }
    }
    out
}

#[derive(uniffi::Object)]
pub struct Session {
    pub(crate) shared: Arc<Shared>,
    pub(crate) inner: Mutex<Inner>,
    /// A wipe rule (spec §10.1) fired as this session was opened.
    pub(crate) rule_fired: bool,
}

pub(crate) struct Inner {
    /// None once closed.
    keys: Option<VaultKeys>,
    /// The vault key itself, kept to re-read the vault after a merge ([Inner::reload]). None once closed.
    v: Option<Key>,
    pub vault_id: Id,
    /// Heap index of this vault's KEYWRAP block.
    pub keywrap_index: u32,
    /// The id its frame carries, which a REVOKE_KEYWRAP names.
    pub keywrap_id: Id,
    session_id: Id,
    ops: HashMap<Id, Op>,
    op_blocks: HashMap<Id, Vec<u32>>,
    /// Own erased blocks (and PADs from before 0.4.0), which "reclaim space" may remove (spec §8.3).
    pub pad_blocks: BTreeSet<u32>,
    state: State,
    last_hlc: u64,
    /// Ops written in this session: their blocks never existed in any earlier snapshot of
    /// the file, so purging them is invisible even in `manual` mode (spec §8.2).
    /// The value of [Heap::copies] at birth: once a copy left after it, the block may be
    /// elsewhere and erasing it is no longer invisible.
    born: HashMap<Id, u64>,
    /// Own BLOB blocks by nonce. Never decrypted on unlock; read on demand.
    blob_blocks: HashMap<Nonce, u32>,
    /// BLOB blocks written in this session (same reasoning as [Inner::born]).
    born_blocks: HashMap<u32, u64>,
    /// Own PAD blocks by the random part of their nonce. An erased block keeps the old
    /// block's `r` (spec §8.2), so this says which blocks this device erased, without reading
    /// any: attachments referred to again are healed by it, and re-imports avoid those seeds.
    pad_r: HashMap<[u8; R_LEN], u32>,
    /// Blocks of referenced attachments found erased at load and turned into chaff (see
    /// [Inner::heal_erased_attachments]): a merge right after brings the real ones.
    pub healed: u32,
    /// Part nonces per BLOB seed, derived once.
    nonce_cache: HashMap<Id, Vec<Nonce>>,
    /// Heads of entries edited on two devices apart, with the attachments and tags of the
    /// other versions merged in (see [Inner::merge_concurrent]); what [Inner::put_head] shows.
    merged: HashMap<Id, PutOp>,
    /// KEYWRAPs this vault's log revokes (spec §11.4); their REVOKE ops are never purged.
    pub revoked: HashSet<Id>,
}

/// When replaced revisions from earlier sessions are physically erased (spec §8.2).
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum PurgeMode {
    /// Erase on the spot. Someone with two copies of the file and the password of another
    /// vault can see an old unknown block change.
    Immediate,
    /// Erase only revisions born in this session; older ones wait for `purge_now`.
    Manual,
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

/// The random part of a nonce: what a merge knows a block by (spec §7.3).
fn r_of(n: &Nonce) -> [u8; R_LEN] {
    n[..R_LEN].try_into().expect("16 bytes")
}

pub(crate) fn random_id() -> Id {
    crypto::random_bytes(16).try_into().expect("16 bytes")
}

/// First lines of the body for lists: without photos placed in the text (`![center m](att:…)`),
/// the alignment prefixes `:-: ` and `--: `, and the block markers [preview_line] removes.
fn preview(body: &str) -> String {
    let lines: Vec<String> = body
        .lines()
        .map(str::trim_end)
        .filter(|l| !(l.starts_with("![") && l.contains("](att:") && l.ends_with(')')))
        .map(|l| l.strip_prefix(":-: ").or_else(|| l.strip_prefix("--: ")).unwrap_or(l))
        .filter_map(preview_line)
        .filter(|l| !l.trim().is_empty())
        .take(4)
        .collect();
    lines.join("\n").chars().take(240).collect()
}

/// Three-way merge of two lists of items known by `key`: what both have, plus what either
/// added since `base`. Order: `ours`, then what only `theirs` added. Items without a key stay
/// in `ours` as they are.
fn merge3<T: Clone, K: PartialEq>(ours: &[T], theirs: &[T], base: &[T], key: impl Fn(&T) -> Option<K>) -> Vec<T> {
    let has = |list: &[T], k: &K| list.iter().any(|x| key(x).as_ref() == Some(k));
    let mut out: Vec<T> = ours
        .iter()
        .filter(|x| key(x).is_none_or(|k| has(theirs, &k) || !has(base, &k)))
        .cloned()
        .collect();
    for x in theirs {
        if let Some(k) = key(x) {
            if !has(&out, &k) && !has(ours, &k) && !has(base, &k) {
                out.push(x.clone());
            }
        }
    }
    out
}

/// A bit of the body around a search match, for results whose title and preview do not show
/// where the words are.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct Snippet {
    /// One line of the body as the preview would show it, cut around the match, with "…" where cut.
    pub text: String,
    /// The matched words in `text`, as `[start, end)` pairs of UTF-16 offsets (Kotlin string indices).
    pub marks: Vec<u32>,
}

/// Characters of context kept before and after the match.
const SNIPPET_BEFORE: usize = 40;
const SNIPPET_AFTER: usize = 100;

/// [fold] of `s`, with, for each char of `s`, its folded byte range and its own byte range.
fn fold_spans(s: &str) -> (String, Vec<(usize, usize, usize, usize)>) {
    let mut out = String::with_capacity(s.len());
    let mut spans = Vec::with_capacity(s.len());
    let mut buf = [0u8; 4];
    for (at, c) in s.char_indices() {
        let start = out.len();
        out.push_str(&fold(c.encode_utf8(&mut buf)));
        spans.push((start, out.len(), at, at + c.len_utf8()));
    }
    (out, spans)
}

/// Byte ranges of `s` where any of `words` matches (folded), sorted and merged.
fn match_ranges(s: &str, words: &[&str]) -> Vec<(usize, usize)> {
    let (folded, spans) = fold_spans(s);
    let mut hits = Vec::new();
    for w in words.iter().filter(|w| !w.is_empty()) {
        for (a, _) in folded.match_indices(w) {
            let b = a + w.len();
            let first = spans.iter().find(|sp| sp.1 > a);
            let last = spans.iter().rev().find(|sp| sp.0 < b);
            if let (Some(first), Some(last)) = (first, last) {
                hits.push((first.2, last.3));
            }
        }
    }
    hits.sort();
    let mut merged: Vec<(usize, usize)> = Vec::new();
    for h in hits {
        match merged.last_mut() {
            Some(m) if h.0 <= m.1 => m.1 = m.1.max(h.1),
            _ => merged.push(h),
        }
    }
    merged
}

/// `line` cut to a window around the byte range `hit`, the window starting at a word.
fn cut_around(line: &str, hit: (usize, usize), words: &[&str]) -> Snippet {
    let chars: Vec<(usize, char)> = line.char_indices().collect();
    let first = chars.iter().position(|(at, _)| *at >= hit.0).unwrap_or(0);
    let last = chars.iter().position(|(at, _)| *at >= hit.1).unwrap_or(chars.len());
    let mut start = first.saturating_sub(SNIPPET_BEFORE);
    if start > 0 {
        // Begin after a space, so no word is shown cut.
        if let Some(sp) = chars[start..first].iter().position(|(_, c)| c.is_whitespace()) {
            start += sp + 1;
        }
    }
    let mut end = (last + SNIPPET_AFTER).min(chars.len());
    if end < chars.len() {
        if let Some(sp) = chars[last..end].iter().rposition(|(_, c)| c.is_whitespace()) {
            end = last + sp;
        }
    }
    let byte = |i: usize| chars.get(i).map_or(line.len(), |c| c.0);
    let body = line[byte(start)..byte(end)].trim();
    let text = format!("{}{}{}", if start > 0 { "…" } else { "" }, body, if end < chars.len() { "…" } else { "" });
    let utf16 = |b: usize| text[..b].encode_utf16().count() as u32;
    let marks = match_ranges(&text, words).into_iter().flat_map(|(a, b)| [utf16(a), utf16(b)]).collect();
    Snippet { text, marks }
}

/// The first body line holding a search word that the title and preview do not show,
/// cut around it; None when the list card already shows every word.
fn snippet(title: &str, body: &str, words: &[&str]) -> Option<Snippet> {
    let shown = Zeroizing::new(fold(&format!("{title}\n{}", preview(body))));
    let hidden: Vec<&str> = words.iter().copied().filter(|w| !shown.contains(w)).collect();
    if hidden.is_empty() {
        return None;
    }
    for raw in body.lines() {
        let raw = raw.trim();
        if raw.starts_with("![") && raw.contains("](att:") && raw.ends_with(')') {
            continue;
        }
        let aligned = raw.strip_prefix(":-: ").or_else(|| raw.strip_prefix("--: ")).unwrap_or(raw);
        // As the preview shows the line; the line itself when the word is in a link target
        // or a marker the preview drops.
        let shown_line = preview_line(aligned).filter(|l| !l.trim().is_empty());
        for line in shown_line.iter().map(String::as_str).chain([raw]) {
            if let Some(&hit) = match_ranges(line, &hidden).first() {
                return Some(cut_around(line, hit, words));
            }
        }
    }
    None
}

impl Inner {
    pub fn keys(&self) -> Result<&VaultKeys> {
        self.keys.as_ref().ok_or(CoreError::Locked)
    }

    /// For [Session::seal_draft]: its own subkey of the vault key, used for nothing else.
    fn draft_key(&self) -> Result<Key> {
        Ok(crypto::kdf(self.v.as_ref().ok_or(CoreError::Locked)?, 1, b"plmp1-dr"))
    }

    /// The KEYWRAPs the vault of key `v` has revoked, read from its blocks without loading it.
    pub fn revoked_keywraps(heap: &Heap, cipher: &BlockCipher, v: &Key, nonces: &[Nonce]) -> Result<HashSet<Id>> {
        let keys = VaultKeys::derive(v);
        let meta: Vec<u32> = (0..nonces.len() as u32).filter(|&i| locator::matches(&keys.meta_loc, &nonces[i as usize])).collect();
        let mut assembler = Assembler::default();
        heap.read_blocks(&meta, |i, block| {
            if let Some(frame) = cipher.open(&keys.enc, &block).and_then(|pt| Frame::decode(&pt)) {
                if frame.kind == Kind::Op {
                    assembler.add(frame, i);
                }
            }
        })?;
        Ok(assembler.complete().into_iter().filter_map(|obj| RevokeOp::decode(obj.object_id, &obj.data)).map(|r| r.keywrap_id).collect())
    }

    /// `keywrap`: id and heap index of the KEYWRAP that opened the vault.
    pub fn load(heap: &Heap, cipher: &BlockCipher, vault_id: Id, keywrap: (Id, u32), v: Key, nonces: &[Nonce]) -> Result<Inner> {
        let (keywrap_id, keywrap_index) = keywrap;
        let keys = VaultKeys::derive(&v);

        let mut meta = Vec::new();
        let mut pad_blocks = BTreeSet::new();
        let mut pad_r = HashMap::new();
        let mut blob_blocks = HashMap::new();
        for (i, n) in nonces.iter().enumerate() {
            if locator::matches(&keys.meta_loc, n) {
                meta.push(i as u32);
            } else if locator::matches(&keys.pad_loc, n) {
                pad_blocks.insert(i as u32);
                pad_r.insert(r_of(n), i as u32);
            } else if locator::matches(&keys.blob_loc, n) {
                blob_blocks.insert(*n, i as u32);
            }
        }

        let mut assembler = Assembler::default();
        heap.read_blocks(&meta, |i, block| {
            if let Some(frame) = cipher.open(&keys.enc, &block).and_then(|pt| Frame::decode(&pt)) {
                if frame.kind == Kind::Op {
                    assembler.add(frame, i);
                }
            }
        })?;

        let mut ops = HashMap::new();
        let mut op_blocks = HashMap::new();
        let mut revoked = HashSet::new();
        for obj in assembler.complete() {
            if let Some(op) = Op::decode(obj.object_id, &obj.data) {
                op_blocks.insert(op.op_id(), obj.blocks);
                ops.insert(op.op_id(), op);
            } else if let Some(r) = RevokeOp::decode(obj.object_id, &obj.data) {
                revoked.insert(r.keywrap_id);
            }
        }

        let last_hlc = ops.values().map(Op::hlc).max().unwrap_or(0);
        let mut inner = Inner {
            keys: Some(keys),
            v: Some(v),
            vault_id,
            keywrap_index,
            keywrap_id,
            session_id: random_id(),
            ops,
            op_blocks,
            pad_blocks,
            state: State::default(),
            last_hlc,
            born: HashMap::new(),
            blob_blocks,
            born_blocks: HashMap::new(),
            pad_r,
            healed: 0,
            nonce_cache: HashMap::new(),
            merged: HashMap::new(),
            revoked,
        };
        inner.healed = inner.heal_erased_attachments(heap, cipher)?;
        inner.recompute(heap, cipher)?;
        Ok(inner)
    }

    fn next_hlc(&mut self) -> u64 {
        self.last_hlc = (self.last_hlc + 1).max(now_ms() << 16);
        self.last_hlc
    }

    fn put_head(&self, entry_id: &Id) -> Option<&PutOp> {
        if let Some(p) = self.merged.get(entry_id) {
            return Some(p);
        }
        let head = self.state.entries.get(entry_id)?.head;
        match self.ops.get(&head)? {
            Op::Put(p) => Some(p),
            Op::Delete(_) => None,
        }
    }

    /// Entries with concurrent versions (edited on two devices apart, then merged) whose
    /// attachments or tags differ: the shown head with those of the other versions merged in,
    /// so the next revision, which replaces every version, loses none of them (spec §7.1).
    /// Three-way against the latest common ancestor still in the log: something one side
    /// removed since then stays removed. With the ancestor purged, the union: a removed photo
    /// may come back, an added one is never lost.
    fn merge_concurrent(&self) -> HashMap<Id, PutOp> {
        let mut out = HashMap::new();
        for (id, heads) in &self.state.entries {
            if heads.others.is_empty() {
                continue;
            }
            let Some(Op::Put(head)) = self.ops.get(&heads.head) else { continue };
            if head.entry_type == ENTRY_SETTINGS {
                continue;
            }
            let mut atts: Vec<Field> = head.unknown.iter().filter(|f| f.tag == T_ATTACHMENT).cloned().collect();
            let mut tags = head.tags.clone();
            for o in &heads.others {
                let Some(Op::Put(other)) = self.ops.get(o) else { continue };
                let base = head
                    .supersedes
                    .intersection(&other.supersedes)
                    .filter_map(|b| match self.ops.get(b) {
                        Some(Op::Put(p)) => Some(p),
                        _ => None,
                    })
                    .max_by_key(|p| (p.hlc, p.session_id));
                let seed = |f: &Field| AttachmentRef::decode(&f.value).map(|r| r.seed);
                let fields = |p: &PutOp| p.unknown.iter().filter(|f| f.tag == T_ATTACHMENT).cloned().collect::<Vec<_>>();
                atts = merge3(&atts, &fields(other), &base.map(fields).unwrap_or_default(), seed);
                tags = merge3(&tags, &other.tags, &base.map(|b| b.tags.clone()).unwrap_or_default(), |t: &String| Some(fold(t)));
            }
            let same_atts = head.unknown.iter().filter(|f| f.tag == T_ATTACHMENT).map(|f| &f.value).eq(atts.iter().map(|f| &f.value));
            if same_atts && tags == head.tags {
                continue;
            }
            let mut p = head.clone();
            p.unknown = head.unknown.iter().filter(|f| f.tag != T_ATTACHMENT).cloned().chain(atts).collect();
            p.tags = tags;
            out.insert(*id, p);
        }
        out
    }

    fn commit(&mut self, heap: &Heap, cipher: &BlockCipher, op: Op) -> Result<()> {
        self.commit_batch(heap, cipher, vec![op])
    }

    /// Several operations in one append, shuffled together with one portion of chaff.
    fn commit_batch(&mut self, heap: &Heap, cipher: &BlockCipher, ops: Vec<Op>) -> Result<()> {
        self.commit_with_blobs(heap, cipher, ops, Vec::new())
    }

    /// Like [Inner::commit_batch], plus ready-sealed BLOB blocks in the same append.
    fn commit_with_blobs(&mut self, heap: &Heap, cipher: &BlockCipher, ops: Vec<Op>, blobs: Vec<(Nonce, Vec<u8>)>) -> Result<()> {
        let keys = self.keys()?;
        // A field past the TLV limit cannot even be encoded (spec §6.3).
        for op in &ops {
            let Op::Put(p) = op else { continue };
            let fields = [p.title.len(), p.body.len(), p.supersedes.len() * 16]
                .into_iter()
                .chain(p.tags.iter().map(|t| t.len()))
                .chain(p.unknown.iter().map(|f| f.value.len()));
            if let Some(n) = fields.filter(|&n| n > crate::tlv::MAX_LEN).max() {
                return Err(CoreError::TooLarge(n as u64));
            }
        }
        let encoded: Vec<Zeroizing<Vec<u8>>> = ops.iter().map(|op| Zeroizing::new(op.encode())).collect();
        // Checked before anything is sealed: past the limit is an error, not a panic that
        // would poison the session's lock.
        if let Some(big) = encoded.iter().find(|e| Frame::part_count(e.len()) > MAX_OP_PARTS) {
            return Err(CoreError::TooLarge(big.len() as u64));
        }
        let mut data = Vec::new();
        let mut spans = Vec::with_capacity(ops.len());
        for (op, encoded) in ops.iter().zip(&encoded) {
            let start = data.len();
            for f in Frame::split(Kind::Op, op.op_id(), &encoded) {
                data.push(cipher.seal(&keys.enc, &locator::nonce(&keys.meta_loc), &f.encode()));
            }
            spans.push(start..data.len());
        }
        let blob_start = data.len();
        let blob_nonces: Vec<Nonce> = blobs.iter().map(|(n, _)| *n).collect();
        data.extend(blobs.into_iter().map(|(_, b)| b));
        let written = data.len();
        let mut batch = data;
        batch.extend(chaff_blocks(cipher, chaff::on_commit(written)));
        let positions = append_shuffled(heap, batch)?;
        for (op, span) in ops.into_iter().zip(spans) {
            self.op_blocks.insert(op.op_id(), positions[span].to_vec());
            self.born.insert(op.op_id(), heap.copies());
            self.ops.insert(op.op_id(), op);
        }
        for (k, nonce) in blob_nonces.into_iter().enumerate() {
            let at = positions[blob_start + k];
            self.blob_blocks.insert(nonce, at);
            self.born_blocks.insert(at, heap.copies());
        }
        self.recompute(heap, cipher)
    }

    /// Appends `extra` (ready-sealed blocks, the new KEYWRAP) in one batch with a
    /// REVOKE_KEYWRAP of `keywrap_id` and a portion of chaff (spec §11.4). Returns where
    /// `extra` landed.
    pub fn append_with_revoke(&mut self, heap: &Heap, cipher: &BlockCipher, keywrap_id: Id, extra: Vec<Vec<u8>>) -> Result<Vec<u32>> {
        let op = RevokeOp { op_id: random_id(), hlc: self.next_hlc(), session_id: self.session_id, keywrap_id };
        let keys = self.keys()?;
        let n = extra.len();
        let mut batch = extra;
        for f in Frame::split(Kind::Op, op.op_id, &op.encode()) {
            batch.push(cipher.seal(&keys.enc, &locator::nonce(&keys.meta_loc), &f.encode()));
        }
        let written = batch.len();
        batch.extend(chaff_blocks(cipher, chaff::on_commit(written)));
        let positions = append_shuffled(heap, batch)?;
        self.revoked.insert(keywrap_id);
        Ok(positions[..n].to_vec())
    }

    fn part_nonces(&mut self, seed: &Id, parts: u32) -> Result<Vec<Nonce>> {
        if let Some(n) = self.nonce_cache.get(seed).filter(|n| n.len() == parts as usize) {
            return Ok(n.clone());
        }
        let keys = self.keys()?;
        let nonces: Vec<Nonce> = (0..parts).map(|i| attachment::part_nonce(&keys.blob_nonce, &keys.blob_loc, seed, i)).collect();
        self.nonce_cache.insert(*seed, nonces.clone());
        Ok(nonces)
    }

    /// Nonces of every BLOB part any op still in memory refers to: live heads, and in
    /// manual mode the replaced revisions that wait for purging.
    fn referenced_blob_nonces(&mut self) -> Result<HashSet<Nonce>> {
        self.blob_nonces_of(false)
    }

    /// With `live_only`, ignore replaced revisions: what stays after `purge_now`.
    fn blob_nonces_of(&mut self, live_only: bool) -> Result<HashSet<Nonce>> {
        let dead = &self.state.dead;
        let blobs: Vec<(Id, u32)> = self
            .ops
            .values()
            .filter(|o| !live_only || !dead.contains(&o.op_id()))
            .filter_map(|o| match o {
                Op::Put(p) => Some(attachment::refs(&p.unknown).flat_map(|r| r.blobs().collect::<Vec<_>>()).collect::<Vec<_>>()),
                Op::Delete(_) => None,
            })
            .flatten()
            .collect();
        let mut out = HashSet::new();
        for (seed, parts) in blobs {
            out.extend(self.part_nonces(&seed, parts)?);
        }
        Ok(out)
    }

    /// Seals `data` as the BLOB `seed` (spec §6.4), ready for [Inner::commit_with_blobs].
    fn seal_blob(&mut self, cipher: &BlockCipher, seed: Id, data: &[u8]) -> Result<Vec<(Nonce, Vec<u8>)>> {
        if Frame::part_count(data.len()) > MAX_BLOB_PARTS {
            return Err(CoreError::TooLarge(data.len() as u64));
        }
        let frames = Frame::split(Kind::Blob, seed, data);
        let nonces = self.part_nonces(&seed, frames.len() as u32)?;
        let keys = self.keys()?;
        Ok(frames.iter().zip(nonces).map(|(f, n)| (n, cipher.seal(&keys.enc, &n, &f.encode()))).collect())
    }

    /// Adds a file (and optional thumbnail) to an existing entry, in one commit with the
    /// entry's new revision.
    #[allow(clippy::too_many_arguments)]
    pub fn add_attachment(
        &mut self,
        heap: &Heap,
        cipher: &BlockCipher,
        entry_id: Id,
        data: &[u8],
        mime: &str,
        thumbnail: Option<&[u8]>,
        duration_ms: u64,
        width: u32,
        height: u32,
        name: &str,
    ) -> Result<AttachmentInfo> {
        self.keys()?;
        if data.is_empty() || data.len() > MAX_ATTACHMENT_BYTES || thumbnail.is_some_and(|t| t.len() > MAX_ATTACHMENT_BYTES) {
            return Err(CoreError::Invalid("attachment is empty or too large".into()));
        }
        let prev = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        writable(&prev)?;
        let seed = random_id();
        let mut blobs = self.seal_blob(cipher, seed, data)?;
        let thumb = match thumbnail {
            Some(t) => {
                let tseed = random_id();
                blobs.extend(self.seal_blob(cipher, tseed, t)?);
                Some((tseed, attachment::parts_for(t.len())))
            }
            None => None,
        };
        let r = AttachmentRef {
            seed,
            parts: attachment::parts_for(data.len()),
            size: data.len() as u64,
            mime: mime.to_owned(),
            thumb,
            duration_ms,
            width,
            height,
            name: clean_name(name),
        };
        let mut unknown = prev.unknown.clone();
        unknown.push(r.field());
        let op = self.revision(entry_id, Some(&prev), prev.entry_type, prev.title.clone(), prev.body.clone(), unknown);
        self.commit_with_blobs(heap, cipher, vec![op], blobs)?;
        Ok(info(&r))
    }

    /// Puts the entry's attachments in the order of `seeds`; unlisted ones keep their place
    /// after the listed ones. Other fields are untouched.
    pub fn reorder_attachments(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, seeds: &[Id]) -> Result<()> {
        self.keys()?;
        let prev = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        writable(&prev)?;
        let (mut atts, others): (Vec<Field>, Vec<Field>) = prev.unknown.iter().cloned().partition(|f| f.tag == T_ATTACHMENT);
        let rank = |f: &Field| {
            AttachmentRef::decode(&f.value).and_then(|r| seeds.iter().position(|s| *s == r.seed)).unwrap_or(usize::MAX)
        };
        let before: Vec<Vec<u8>> = atts.iter().map(|f| f.value.clone()).collect();
        atts.sort_by_key(rank); // stable: unlisted keep their relative order
        if atts.iter().map(|f| &f.value).eq(before.iter()) {
            return Ok(());
        }
        let unknown: Vec<Field> = others.into_iter().chain(atts).collect();
        let op = self.revision(entry_id, Some(&prev), prev.entry_type, prev.title.clone(), prev.body.clone(), unknown);
        self.commit(heap, cipher, op)
    }

    pub fn remove_attachment(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, seed: Id) -> Result<()> {
        self.keys()?;
        let prev = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        writable(&prev)?;
        let unknown: Vec<Field> = prev
            .unknown
            .iter()
            .filter(|f| f.tag != T_ATTACHMENT || AttachmentRef::decode(&f.value).map(|r| r.seed) != Some(seed))
            .cloned()
            .collect();
        if unknown.len() == prev.unknown.len() {
            return Ok(());
        }
        let op = self.revision(entry_id, Some(&prev), prev.entry_type, prev.title.clone(), prev.body.clone(), unknown);
        self.commit(heap, cipher, op)
    }

    /// Decrypts the BLOB `seed` (a file or a thumbnail) of any entry of this vault.
    pub fn read_blob(&mut self, heap: &Heap, cipher: &BlockCipher, seed: &Id) -> Result<Zeroizing<Vec<u8>>> {
        let parts = self
            .ops
            .values()
            .filter_map(|o| match o {
                Op::Put(p) => Some(attachment::refs(&p.unknown).collect::<Vec<_>>()),
                Op::Delete(_) => None,
            })
            .flatten()
            .flat_map(|r| r.blobs().collect::<Vec<_>>())
            .find(|(s, _)| s == seed)
            .map(|(_, p)| p)
            .ok_or_else(|| CoreError::Invalid("no such attachment".into()))?;
        let nonces = self.part_nonces(seed, parts)?;
        let keys = self.keys()?;
        let mut out = Zeroizing::new(Vec::new());
        for (i, n) in nonces.iter().enumerate() {
            let at = *self.blob_blocks.get(n).ok_or_else(|| CoreError::Io("attachment part missing".into()))?;
            let block = heap.read_block(at)?;
            let frame = cipher
                .open(&keys.enc, &block)
                .and_then(|pt| Frame::decode(&pt))
                .filter(|f| f.kind == Kind::Blob && f.object_id == *seed && f.part_index == i as u32 && f.part_count == parts)
                .ok_or_else(|| CoreError::Io("attachment part corrupt".into()))?;
            out.extend_from_slice(&frame.data);
        }
        Ok(out)
    }

    fn recompute(&mut self, heap: &Heap, cipher: &BlockCipher) -> Result<()> {
        self.state = State::compute(&self.ops);
        self.merged = self.merge_concurrent();
        self.purge_dead(heap, cipher, false, &HashSet::new()).map(|_| ())
    }

    pub fn purge_mode(&self) -> PurgeMode {
        match self.setting(T_PURGE_MODE).map(|v| v.as_slice()) {
            Some([1]) => PurgeMode::Manual,
            _ => PurgeMode::Immediate,
        }
    }

    /// Dead revisions whose purge must wait in `manual` mode. Settings revisions are never
    /// deferred: a fired wipe rule must not survive in an old one.
    fn deferred(&self, id: &Id, copies: u64) -> bool {
        self.purge_mode() == PurgeMode::Manual
            && self.born.get(id) != Some(&copies)
            && self.ops.get(id).map(|o| o.entry_id() != SETTINGS_ID).unwrap_or(false)
    }

    /// An attachment this device erased when nothing referred to it, referred to again by a
    /// revision from another device (one phone removed the photo while another edited the
    /// text). Its erased parts are own PADs keeping the parts' `r`, so merging would never
    /// bring the real ones: they become plain chaff with fresh nonces instead, and the next
    /// merge takes the real blocks. Every part is checked, by nonce alone: no block is read.
    fn heal_erased_attachments(&mut self, heap: &Heap, cipher: &BlockCipher) -> Result<u32> {
        let seeds: HashSet<(Id, u32)> = self
            .ops
            .values()
            .filter_map(|o| match o {
                Op::Put(p) => Some(attachment::refs(&p.unknown).flat_map(|r| r.blobs().collect::<Vec<_>>()).collect::<Vec<_>>()),
                Op::Delete(_) => None,
            })
            .flatten()
            .collect();
        let mut writes = Vec::new();
        for (seed, parts) in seeds {
            for n in self.part_nonces(&seed, parts)? {
                if self.blob_blocks.contains_key(&n) {
                    continue;
                }
                if let Some(at) = self.pad_r.remove(&r_of(&n)) {
                    self.pad_blocks.remove(&at);
                    writes.push((at, cipher.chaff()));
                }
            }
        }
        heap.overwrite(&writes)?;
        Ok(writes.len() as u32)
    }
    /// Erases blocks of replaced revisions in place, keeping their nonces (spec §8.2): a merge
    /// with a copy that still has them then finds them here already and does not bring them
    /// back. Blocks born after the latest copy left the device are erased at once even in
    /// manual mode: no copy anywhere has them. Returns blocks erased.
    /// The revisions and attachments of the entries in `burn` go whatever the mode.
    fn purge_dead(&mut self, heap: &Heap, cipher: &BlockCipher, everything: bool, burn: &HashSet<Id>) -> Result<u32> {
        let copies = heap.copies();
        let burnt = |o: Option<&Op>| o.is_some_and(|o| burn.contains(&o.entry_id()));
        let mut burn_blobs = HashSet::new();
        for o in self.ops.values().filter(|o| burn.contains(&o.entry_id())).cloned().collect::<Vec<_>>() {
            if let Op::Put(p) = o {
                for r in attachment::refs(&p.unknown) {
                    for (seed, parts) in r.blobs() {
                        burn_blobs.extend(self.part_nonces(&seed, parts)?);
                    }
                }
            }
        }
        let dead: Vec<Id> = self
            .state
            .dead
            .iter()
            .filter(|id| everything || burnt(self.ops.get(*id)) || !self.deferred(id, copies))
            .copied()
            .collect();
        let mut targets: Vec<u32> = Vec::new();
        for id in &dead {
            if let Some(blocks) = self.op_blocks.remove(id) {
                targets.extend(blocks);
            }
            self.ops.remove(id);
        }
        let pad_loc = &self.keys.as_ref().ok_or(CoreError::Locked)?.pad_loc;
        let mut writes = Vec::new();
        if !targets.is_empty() {
            let nonces = heap.read_nonces()?;
            for b in targets {
                let n = &nonces[b as usize];
                self.pad_blocks.insert(b);
                self.pad_r.insert(r_of(n), b);
                writes.push((b, cipher.erased(pad_loc, n)));
            }
        }
        // BLOBs nobody refers to any more: removed attachments, deleted or replaced entries.
        let manual = self.purge_mode() == PurgeMode::Manual;
        let referenced = self.referenced_blob_nonces()?;
        let orphans: Vec<(Nonce, u32)> = self
            .blob_blocks
            .iter()
            .filter(|(n, at)| {
                !referenced.contains(*n) && (everything || !manual || burn_blobs.contains(*n) || self.born_blocks.get(*at) == Some(&copies))
            })
            .map(|(n, at)| (*n, *at))
            .collect();
        let pad_loc = &self.keys.as_ref().ok_or(CoreError::Locked)?.pad_loc;
        for (n, at) in orphans {
            self.blob_blocks.remove(&n);
            self.pad_blocks.insert(at);
            self.pad_r.insert(r_of(&n), at);
            writes.push((at, cipher.erased(pad_loc, &n)));
        }
        heap.overwrite(&writes)?;
        Ok(writes.len() as u32)
    }

    pub fn pending_purge_blocks(&mut self) -> u32 {
        let ops: u32 = self.state.dead.iter().filter_map(|id| self.op_blocks.get(id)).map(|b| b.len() as u32).sum();
        let referenced = self.blob_nonces_of(true).unwrap_or_default();
        let blobs = self.blob_blocks.keys().filter(|n| !referenced.contains(*n)).count() as u32;
        ops + blobs
    }

    pub fn purge_now(&mut self, heap: &Heap, cipher: &BlockCipher) -> Result<u32> {
        self.keys()?;
        self.purge_dead(heap, cipher, true, &HashSet::new())
    }

    pub fn set_purge_mode(&mut self, heap: &Heap, cipher: &BlockCipher, mode: PurgeMode) -> Result<()> {
        let value = match mode {
            PurgeMode::Immediate => None,
            PurgeMode::Manual => Some(vec![1]),
        };
        self.set_setting(heap, cipher, T_PURGE_MODE, value)
    }

    /// New revision of an entry. `kind` only applies to a new entry; an existing one keeps its own.
    /// New revision of an entry. `kind` only applies to a new entry; an existing one keeps its own.
    /// A new note can go straight into `folder`.
    #[allow(clippy::too_many_arguments)]
    pub fn save(
        &mut self,
        heap: &Heap,
        cipher: &BlockCipher,
        entry_id: Option<Id>,
        kind: EntryKind,
        folder: Option<Id>,
        title: &str,
        body: &str,
    ) -> Result<Id> {
        self.keys()?;
        let id = entry_id.unwrap_or_else(random_id);
        let prev = self.put_head(&id).cloned();
        if let Some(p) = prev.as_ref().filter(|p| p.title != title || p.body != body) {
            writable(p)?;
        }
        let unknown = match &prev {
            Some(p) => p.unknown.clone(),
            None => with_attr(&[], T_FOLDER, folder.map(|f| f.to_vec())),
        };
        let op = self.revision(id, prev.as_ref(), kind.entry_type(), title.to_owned(), body.to_owned(), unknown);
        self.commit(heap, cipher, op)?;
        Ok(id)
    }

    /// Moves a diary entry to another day (days since 1970-01-01). Other kinds are left alone.
    pub fn set_diary_date(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, day: u32) -> Result<()> {
        self.keys()?;
        let prev = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        if prev.entry_type != ENTRY_DIARY || prev.diary_date == Some(day) {
            return Ok(());
        }
        let mut op = self.revision(entry_id, Some(&prev), prev.entry_type, prev.title.clone(), prev.body.clone(), prev.unknown.clone());
        if let Op::Put(q) = &mut op {
            q.diary_date = Some(day);
        }
        self.commit(heap, cipher, op)
    }

    /// Ticking off also takes the to-do out of progress.
    pub fn set_done(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, done: bool) -> Result<()> {
        let mut changes = vec![(T_DONE, done.then(|| vec![1]))];
        if done {
            changes.push((T_DOING, None));
        }
        self.set_attrs_many(heap, cipher, &[entry_id], &changes).map(|_| ())
    }

    /// Into or out of progress; into progress also unticks it.
    pub fn set_doing(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id], doing: bool) -> Result<u32> {
        let mut changes = vec![(T_DOING, doing.then(|| vec![1]))];
        if doing {
            changes.push((T_DONE, None));
        }
        self.set_attrs_many(heap, cipher, ids, &changes)
    }

    /// Ticks a to-do off. One that repeats stays open and moves to its next date instead,
    /// which is returned.
    pub fn complete(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, today: u32) -> Result<Option<u32>> {
        let p = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        let (Some(due), Some(rule)) = (due_of(&p), repeat_of(&p)) else {
            self.set_done(heap, cipher, entry_id, true)?;
            return Ok(None);
        };
        let next = rule.next(due, today);
        let unknown = with_attr(&with_attr(&with_attr(&p.unknown, T_DONE, None), T_DOING, None), T_DUE, Some(next.to_le_bytes().to_vec()));
        let op = self.revision(entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), unknown);
        self.commit(heap, cipher, op)?;
        Ok(Some(next))
    }

    /// Sets or clears how a to-do repeats. A rule without a due date starts on its first day
    /// from `today`; the rule keeps the due date's weekday or day of the month when it names none.
    pub fn set_repeat(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id, rule: Option<Repeat>, today: u32) -> Result<()> {
        let p = self.put_head(&entry_id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        let mut unknown = p.unknown.clone();
        match rule {
            None => unknown = with_attr(&unknown, T_REPEAT, None),
            Some(rule) => {
                if !(1..=crate::repeat::MAX_EVERY).contains(&rule.every) {
                    return Err(CoreError::Invalid(format!("every {}", rule.every)));
                }
                let due = due_of(&p).unwrap_or_else(|| rule.first(today));
                unknown = with_attr(&unknown, T_DUE, Some(due.to_le_bytes().to_vec()));
                unknown = with_attr(&unknown, T_REPEAT, Some(rule.anchored(due).encode()));
            }
        }
        if unknown.iter().map(|f| (f.tag, &f.value)).eq(p.unknown.iter().map(|f| (f.tag, &f.value))) {
            return Ok(());
        }
        let op = self.revision(entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), unknown);
        self.commit(heap, cipher, op)
    }

    /// The next revision of `id`, not yet committed. Batch callers collect several.
    /// It replaces every version of the entry, so the text of concurrent ones comes along
    /// (see [Inner::carry_concurrent]).
    fn revision(&mut self, id: Id, prev: Option<&PutOp>, entry_type: u8, title: String, body: String, unknown: Vec<Field>) -> Op {
        let entry_type = prev.map(|p| p.entry_type).unwrap_or(entry_type);
        let body = if entry_type == ENTRY_SETTINGS { body } else { self.carry_concurrent(&id, body) };
        let diary_date = match prev {
            Some(p) => p.diary_date,
            None if entry_type == ENTRY_DIARY => Some((now_ms() / 86_400_000) as u32),
            None => None,
        };
        Op::Put(PutOp {
            op_id: random_id(),
            hlc: self.next_hlc(),
            session_id: self.session_id,
            entry_id: id,
            supersedes: self.state.supersedes_for(&id, &self.ops),
            entry_type,
            created_ms: prev.map(|p| p.created_ms).unwrap_or_else(now_ms),
            diary_date,
            title,
            body,
            tags: prev.map(|p| p.tags.clone()).unwrap_or_default(),
            unknown,
        })
    }

    /// `body` for a revision that replaces concurrent versions (spec §7.1), with the text of
    /// each other version that changed since the latest common ancestor still in the log and
    /// is not in `body` already added at its end, after a separator line: an edit made apart
    /// on another phone is never dropped unseen, whatever writes next (an edit, a pin, a move).
    /// When only the other side changed the text and `body` is still the shown one, the
    /// other's text simply replaces it.
    fn carry_concurrent(&self, id: &Id, body: String) -> String {
        let Some(heads) = self.state.entries.get(id) else { return body };
        let Some(Op::Put(head)) = self.ops.get(&heads.head) else { return body };
        let mut out = body;
        for o in &heads.others {
            let Some(Op::Put(other)) = self.ops.get(o) else { continue };
            let base = head
                .supersedes
                .intersection(&other.supersedes)
                .filter_map(|b| match self.ops.get(b) {
                    Some(Op::Put(p)) => Some(p),
                    _ => None,
                })
                .max_by_key(|p| (p.hlc, p.session_id));
            let changed_title = other.title != head.title && !other.title.trim().is_empty() && base.map_or(true, |b| b.title != other.title);
            let changed_body = other.body != head.body && base.map_or(true, |b| b.body != other.body);
            if !changed_title && !changed_body {
                continue;
            }
            if changed_body && !changed_title && out == head.body && base.is_some_and(|b| b.body == head.body) {
                out = other.body.clone();
                continue;
            }
            let text = if changed_title { format!("{}\n\n{}", other.title, other.body) } else { other.body.clone() };
            if text.trim().is_empty() || out.contains(text.as_str()) || (!changed_title && out.contains(other.body.as_str())) {
                continue;
            }
            out = if out.trim().is_empty() { text } else { format!("{}\n\n———\n\n{}", out.trim_end(), text) };
        }
        out
    }

    fn delete_op(&mut self, id: Id) -> Op {
        Op::Delete(DeleteOp {
            op_id: random_id(),
            hlc: self.next_hlc(),
            session_id: self.session_id,
            entry_id: id,
            supersedes: self.state.supersedes_for(&id, &self.ops),
        })
    }

    /// Distinct, existing, user-visible entries among `ids`.
    fn targets(&self, ids: &[Id]) -> Vec<PutOp> {
        let mut seen = HashSet::new();
        ids.iter()
            .filter(|id| **id != SETTINGS_ID && seen.insert(**id))
            .filter_map(|id| self.put_head(id).cloned())
            .collect()
    }

    /// Sets (or removes, with None) one attribute on many entries in one commit.
    /// Entries that already have that value are left alone. Returns how many changed.
    pub fn set_attr_many(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id], tag: u8, value: Option<Vec<u8>>) -> Result<u32> {
        self.set_attrs_many(heap, cipher, ids, &[(tag, value)])
    }

    /// Several attributes at once, one revision per entry that changes.
    pub fn set_attrs_many(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id], changes: &[(u8, Option<Vec<u8>>)]) -> Result<u32> {
        self.keys()?;
        let mut ops = Vec::new();
        for p in self.targets(ids) {
            if changes.iter().all(|(tag, value)| attr(&p, *tag) == value.as_deref()) {
                continue;
            }
            let unknown = changes.iter().fold(p.unknown.clone(), |u, (tag, value)| with_attr(&u, *tag, value.clone()));
            ops.push(self.revision(p.entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), unknown));
        }
        let n = ops.len() as u32;
        if n > 0 {
            self.commit_batch(heap, cipher, ops)?;
        }
        Ok(n)
    }

    /// Deletes every listed entry in one commit. Unknown ids and duplicates are skipped.
    pub fn delete_many(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id]) -> Result<u32> {
        self.keys()?;
        let ops: Vec<Op> = self.targets(ids).iter().map(|p| p.entry_id).collect::<Vec<_>>().into_iter().map(|id| self.delete_op(id)).collect();
        let n = ops.len() as u32;
        if n > 0 {
            self.commit_batch(heap, cipher, ops)?;
        }
        Ok(n)
    }

    /// A new folder at the top, or inside `parent`.
    pub fn create_folder(&mut self, heap: &Heap, cipher: &BlockCipher, name: &str, parent: Option<Id>) -> Result<Id> {
        self.keys()?;
        if let Some(parent) = parent {
            self.folder_head(&parent)?;
        }
        let id = random_id();
        let unknown = with_attr(&[], T_FOLDER, parent.map(|p| p.to_vec()));
        let op = self.revision(id, None, ENTRY_FOLDER, name.to_owned(), String::new(), unknown);
        self.commit(heap, cipher, op)?;
        Ok(id)
    }

    fn folder_head(&self, id: &Id) -> Result<PutOp> {
        let p = self.put_head(id).filter(|p| p.entry_type == ENTRY_FOLDER).cloned();
        p.ok_or_else(|| CoreError::Invalid("no such folder".into()))
    }

    /// Moves folder `id` into `parent` (None: to the top), after the folders placed there.
    /// A folder cannot go into itself or into one of its own subfolders.
    pub fn move_folder(&mut self, heap: &Heap, cipher: &BlockCipher, id: Id, parent: Option<Id>) -> Result<()> {
        self.keys()?;
        let p = self.folder_head(&id)?;
        if let Some(parent) = parent {
            self.folder_head(&parent)?;
            let parents = self.folder_parents();
            if self.ancestors(&parents, parent).any(|a| a == id) {
                return Err(CoreError::Invalid("a folder cannot go into itself".into()));
            }
        }
        if folder_of(&p) == parent {
            return Ok(());
        }
        let unknown = with_attr(&with_attr(&p.unknown, T_FOLDER, parent.map(|x| x.to_vec())), T_ORDER, None);
        let op = self.revision(id, Some(&p), ENTRY_FOLDER, p.title.clone(), p.body.clone(), unknown);
        self.commit(heap, cipher, op)
    }

    /// Every folder's parent as shown. The `folder` attribute of a folder names its parent;
    /// a parent that is gone puts the folder at the top, and a loop (two phones moving two
    /// folders into each other before they sync) is cut at its smallest id, so every phone
    /// shows the same tree.
    fn folder_parents(&self) -> HashMap<Id, Option<Id>> {
        let folders: Vec<&PutOp> = self
            .state
            .entries
            .keys()
            .filter_map(|id| self.put_head(id))
            .filter(|p| p.entry_type == ENTRY_FOLDER)
            .collect();
        let ids: HashSet<Id> = folders.iter().map(|p| p.entry_id).collect();
        let mut parents: HashMap<Id, Option<Id>> =
            folders.iter().map(|p| (p.entry_id, folder_of(p).filter(|f| ids.contains(f) && *f != p.entry_id))).collect();
        // Walk up from each folder; a walk that comes back onto itself has found a loop.
        let mut done: HashSet<Id> = HashSet::new();
        let mut starts: Vec<Id> = ids.iter().copied().collect();
        starts.sort();
        for start in starts {
            let mut path: Vec<Id> = Vec::new();
            let mut on_path: HashSet<Id> = HashSet::new();
            let mut cur = Some(start);
            while let Some(c) = cur {
                if done.contains(&c) {
                    break;
                }
                if !on_path.insert(c) {
                    let from = path.iter().position(|x| *x == c).unwrap_or(0);
                    let cut = path[from..].iter().min().copied().unwrap_or(c);
                    parents.insert(cut, None);
                    break;
                }
                path.push(c);
                cur = parents.get(&c).copied().flatten();
            }
            done.extend(path);
        }
        parents
    }

    /// `id`, its parent, that one's parent, and so on up to the top.
    fn ancestors<'a>(&self, parents: &'a HashMap<Id, Option<Id>>, id: Id) -> impl Iterator<Item = Id> + 'a {
        std::iter::successors(Some(id), move |c| parents.get(c).copied().flatten()).take(parents.len() + 1)
    }

    pub fn rename_folder(&mut self, heap: &Heap, cipher: &BlockCipher, id: Id, name: &str) -> Result<()> {
        self.keys()?;
        let p = self.put_head(&id).filter(|p| p.entry_type == ENTRY_FOLDER).cloned();
        let p = p.ok_or_else(|| CoreError::Invalid("no such folder".into()))?;
        let op = self.revision(id, Some(&p), ENTRY_FOLDER, name.to_owned(), p.body.clone(), p.unknown.clone());
        self.commit(heap, cipher, op)
    }

    /// The links a folder holds: its body, Markdown links only.
    pub fn set_folder_body(&mut self, heap: &Heap, cipher: &BlockCipher, id: Id, body: &str) -> Result<()> {
        self.keys()?;
        let p = self.folder_head(&id)?;
        if p.body == body {
            return Ok(());
        }
        let op = self.revision(id, Some(&p), ENTRY_FOLDER, p.title.clone(), body.to_owned(), p.unknown.clone());
        self.commit(heap, cipher, op)
    }

    /// Deletes the folder; its notes and subfolders move one level up (to the top for a
    /// top-level folder) in the same commit.
    pub fn delete_folder(&mut self, heap: &Heap, cipher: &BlockCipher, id: Id) -> Result<()> {
        self.keys()?;
        if self.put_head(&id).map(|p| p.entry_type) != Some(ENTRY_FOLDER) {
            return Ok(());
        }
        let up = self.folder_parents().get(&id).copied().flatten();
        let mut members: Vec<PutOp> = self.heads().into_iter().filter(|p| folder_of(p) == Some(id)).cloned().collect();
        members.extend(self.folder_children(id));
        let mut ops: Vec<Op> = Vec::new();
        for p in members {
            let unknown = with_attr(&p.unknown, T_FOLDER, up.map(|u| u.to_vec()));
            ops.push(self.revision(p.entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), unknown));
        }
        ops.push(self.delete_op(id));
        self.commit_batch(heap, cipher, ops)
    }

    /// Deletes for good everything trashed more than [TRASH_RETENTION_MS] before `now`.
    pub fn purge_expired_trash(&mut self, heap: &Heap, cipher: &BlockCipher, now: u64) -> Result<u32> {
        let expired: Vec<Id> = self
            .heads()
            .into_iter()
            .filter(|p| trashed_ms(p).is_some_and(|t| now.saturating_sub(t) > TRASH_RETENTION_MS))
            .map(|p| p.entry_id)
            .collect();
        self.delete_many(heap, cipher, &expired)
    }

    pub fn trashed_ids(&self) -> Vec<Id> {
        self.heads().into_iter().filter(|p| trashed_ms(p).is_some()).map(|p| p.entry_id).collect()
    }

    pub fn delete(&mut self, heap: &Heap, cipher: &BlockCipher, entry_id: Id) -> Result<()> {
        self.keys()?;
        if !self.state.entries.contains_key(&entry_id) {
            return Ok(());
        }
        let op = DeleteOp {
            op_id: random_id(),
            hlc: self.next_hlc(),
            session_id: self.session_id,
            entry_id,
            supersedes: self.state.supersedes_for(&entry_id, &self.ops),
        };
        self.commit(heap, cipher, Op::Delete(op))
    }

    /// Deletes the entries and erases at once every revision and attachment of them, whatever
    /// the purge mode (spec §6.3 `burn_at`, `burn_on_read`). Returns how many went.
    pub fn burn(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id]) -> Result<u32> {
        self.keys()?;
        let ids: Vec<Id> = self.targets(ids).iter().map(|p| p.entry_id).collect();
        if ids.is_empty() {
            return Ok(0);
        }
        let ops: Vec<Op> = ids.iter().map(|id| self.delete_op(*id)).collect();
        let n = ops.len() as u32;
        self.commit_batch(heap, cipher, ops)?;
        self.purge_dead(heap, cipher, false, &ids.into_iter().collect())?;
        Ok(n)
    }

    /// Burns every entry whose `burn_at` is not after `now`.
    pub fn burn_due(&mut self, heap: &Heap, cipher: &BlockCipher, now: u64) -> Result<u32> {
        let due: Vec<Id> = self.heads().into_iter().filter(|p| burn_at(p).is_some_and(|t| t <= now)).map(|p| p.entry_id).collect();
        self.burn(heap, cipher, &due)
    }

    /// Earlier versions of the entry's text still in the log, newest first; one per text.
    pub fn history(&self, id: &Id) -> Vec<Revision> {
        let Some(head) = self.put_head(id) else { return Vec::new() };
        let mut list: Vec<&PutOp> = self
            .ops
            .values()
            .filter_map(|o| match o {
                Op::Put(p) if p.entry_id == *id && p.op_id != head.op_id => Some(p),
                _ => None,
            })
            .collect();
        list.sort_by(|a, b| (b.hlc, b.session_id).cmp(&(a.hlc, a.session_id)));
        let mut seen: Vec<(&str, &str)> = vec![(head.title.as_str(), head.body.as_str())];
        let mut out = Vec::new();
        for p in list {
            if seen.contains(&(p.title.as_str(), p.body.as_str())) {
                continue;
            }
            seen.push((p.title.as_str(), p.body.as_str()));
            out.push(Revision { revision_id: hex(&p.op_id), updated_ms: (p.hlc >> 16) as i64, title: p.title.clone(), body: p.body.clone() });
        }
        out
    }

    /// A new revision with the text of the earlier one `rev`; everything else stays as it is.
    pub fn restore_revision(&mut self, heap: &Heap, cipher: &BlockCipher, id: Id, rev: Id) -> Result<()> {
        let Some(Op::Put(old)) = self.ops.get(&rev).filter(|o| o.entry_id() == id) else {
            return Err(CoreError::Invalid("no such version".into()));
        };
        let (title, body) = (Zeroizing::new(old.title.clone()), Zeroizing::new(old.body.clone()));
        let head = self.put_head(&id).cloned().ok_or_else(|| CoreError::Invalid("no such entry".into()))?;
        writable(&head)?;
        // The text it replaces goes into the history, as the app says, even if it was written
        // in this session (those are otherwise erased at once): in manual mode it waits for a
        // purge like any older version.
        if let Some(h) = self.state.entries.get(&id) {
            for v in std::iter::once(h.head).chain(h.others.iter().copied()) {
                self.born.remove(&v);
            }
        }
        let op = self.revision(id, Some(&head), head.entry_type, title.to_string(), body.to_string(), head.unknown.clone());
        self.commit(heap, cipher, op)
    }

    /// Reads the vault again from the file, after a merge or a sync brought in blocks from
    /// another copy (spec §7.3). The session goes on as the same session. Returns
    /// [Inner::healed]: when it is not 0, merge the same copy again.
    pub fn reload(&mut self, heap: &Heap, cipher: &BlockCipher) -> Result<u32> {
        let v = self.v.as_ref().ok_or(CoreError::Locked)?.duplicate();
        let nonces = heap.read_nonces()?;
        let mut fresh = Inner::load(heap, cipher, self.vault_id, (self.keywrap_id, self.keywrap_index), v, &nonces)?;
        fresh.session_id = self.session_id;
        fresh.last_hlc = fresh.last_hlc.max(self.last_hlc);
        fresh.born = std::mem::take(&mut self.born);
        fresh.born_blocks = std::mem::take(&mut self.born_blocks);

        let healed = fresh.healed;
        *self = fresh;
        Ok(healed)
    }

    /// See [Session::quick_key].
    pub fn quick_key(&self, heap: &Heap) -> Result<Vec<u8>> {
        let v = self.v.as_ref().ok_or(CoreError::Locked)?.duplicate();
        // The password was changed on another device meanwhile: what this would give opens nothing.
        if self.revoked.contains(&self.keywrap_id) {
            return Err(CoreError::Invalid("the password was changed elsewhere".into()));
        }
        let nonce: Nonce = heap.read_block(self.keywrap_index)?[..NONCE_LEN].try_into().expect("nonce length");
        Ok(QuickKey { v, vault_id: self.vault_id, keywrap_id: self.keywrap_id, nonce }.encode())
    }

    fn setting(&self, tag: u8) -> Option<&Vec<u8>> {
        self.put_head(&SETTINGS_ID)?.unknown.iter().find(|f| f.tag == tag).map(|f| &f.value)
    }

    pub fn wipe_target(&self) -> Option<Vec<Key>> {
        let raw = self.setting(T_WIPE_TARGET)?;
        if raw.len() != 4 * KEY_LEN {
            return None;
        }
        Some(raw.chunks(KEY_LEN).map(Key::from_bytes).collect())
    }

    pub fn set_wipe_target(&mut self, heap: &Heap, cipher: &BlockCipher, target: Option<[&Key; 4]>) -> Result<()> {
        let value = target.map(|keys| keys.iter().flat_map(|k| k.bytes().iter().copied()).collect());
        self.set_setting(heap, cipher, T_WIPE_TARGET, value)
    }

    /// New settings revision with `tag` set or removed; the old revision is always purged.
    fn set_setting(&mut self, heap: &Heap, cipher: &BlockCipher, tag: u8, value: Option<Vec<u8>>) -> Result<()> {
        self.keys()?;
        let prev = self.put_head(&SETTINGS_ID).cloned();
        if prev.as_ref().and_then(|p| p.unknown.iter().find(|f| f.tag == tag)).is_none() && value.is_none() {
            return Ok(());
        }
        let mut unknown: Vec<Field> = prev
            .as_ref()
            .map(|p| p.unknown.iter().filter(|f| f.tag != tag).cloned().collect())
            .unwrap_or_default();
        if let Some(value) = value {
            unknown.push(Field { tag, value });
        }
        let op = self.settings_op(unknown);
        self.commit(heap, cipher, op)
    }

    /// The next revision of the settings entry, with these fields.
    fn settings_op(&mut self, unknown: Vec<Field>) -> Op {
        let created_ms = self.put_head(&SETTINGS_ID).map(|p| p.created_ms).unwrap_or_else(now_ms);
        Op::Put(PutOp {
            op_id: random_id(),
            hlc: self.next_hlc(),
            session_id: self.session_id,
            entry_id: SETTINGS_ID,
            supersedes: self.state.supersedes_for(&SETTINGS_ID, &self.ops),
            entry_type: ENTRY_SETTINGS,
            created_ms,
            diary_date: None,
            title: String::new(),
            body: String::new(),
            tags: Vec::new(),
            unknown,
        })
    }

    pub fn theme(&self) -> Option<String> {
        String::from_utf8(self.setting(T_THEME)?.clone()).ok()
    }

    pub fn set_theme(&mut self, heap: &Heap, cipher: &BlockCipher, css: Option<&str>) -> Result<()> {
        self.keys()?;
        if css.is_some_and(|c| c.len() > MAX_THEME_BYTES) {
            return Err(CoreError::Invalid("theme is too large".into()));
        }
        if self.theme().as_deref() == css {
            return Ok(());
        }
        self.set_setting(heap, cipher, T_THEME, css.map(|c| c.as_bytes().to_vec()))
    }

    pub fn fonts(&self) -> Vec<AttachmentInfo> {
        self.put_head(&SETTINGS_ID).map(infos).unwrap_or_default()
    }

    /// Keeps a font file in the vault, as an attachment of the settings entry (spec §10).
    pub fn add_font(&mut self, heap: &Heap, cipher: &BlockCipher, name: &str, data: &[u8]) -> Result<AttachmentInfo> {
        self.keys()?;
        if data.is_empty() || data.len() > MAX_FONT_BYTES {
            return Err(CoreError::Invalid("font is empty or too large".into()));
        }
        let mut unknown = self.put_head(&SETTINGS_ID).map(|p| p.unknown.clone()).unwrap_or_default();
        if attachment::refs(&unknown).count() >= MAX_FONTS {
            return Err(CoreError::Invalid("too many fonts".into()));
        }
        let seed = random_id();
        let blobs = self.seal_blob(cipher, seed, data)?;
        let r = AttachmentRef {
            seed,
            parts: attachment::parts_for(data.len()),
            size: data.len() as u64,
            mime: "font/sfnt".to_owned(),
            thumb: None,
            duration_ms: 0,
            width: 0,
            height: 0,
            name: clean_name(name),
        };
        unknown.push(r.field());
        let op = self.settings_op(unknown);
        self.commit_with_blobs(heap, cipher, vec![op], blobs)?;
        Ok(info(&r))
    }

    pub fn remove_font(&mut self, heap: &Heap, cipher: &BlockCipher, seed: Id) -> Result<()> {
        self.keys()?;
        let Some(prev) = self.put_head(&SETTINGS_ID) else { return Ok(()) };
        let unknown: Vec<Field> = prev
            .unknown
            .iter()
            .filter(|f| f.tag != T_ATTACHMENT || AttachmentRef::decode(&f.value).map(|r| r.seed) != Some(seed))
            .cloned()
            .collect();
        if unknown.len() == prev.unknown.len() {
            return Ok(());
        }
        let op = self.settings_op(unknown);
        self.commit(heap, cipher, op)
    }

    /// Session-end chaff, then key wipe. Idempotent.
    pub fn close(&mut self, heap: &Heap, cipher: &BlockCipher) -> Result<()> {
        if self.keys.is_none() {
            return Ok(());
        }
        let n = chaff::on_session_end();
        let result = if n > 0 { append_shuffled(heap, chaff_blocks(cipher, n)).map(|_| ()) } else { Ok(()) };
        self.wipe();
        result
    }

    /// Keys and decrypted state forgotten, nothing written.
    pub fn wipe(&mut self) {
        self.keys = None; // VaultKeys zeroize on drop
        self.v = None;
        self.ops.clear();
        self.op_blocks.clear();
        self.state = State::default();
        self.merged.clear();
    }

    /// After heap compaction: move every remembered block index to its new place.
    pub fn remap(&mut self, mapping: &[Option<u32>]) {
        for blocks in self.op_blocks.values_mut() {
            *blocks = blocks.iter().filter_map(|&b| mapping[b as usize]).collect();
        }
        if let Some(Some(k)) = mapping.get(self.keywrap_index as usize) {
            self.keywrap_index = *k;
        }
        self.pad_blocks = self.pad_blocks.iter().filter_map(|&b| mapping[b as usize]).collect();
        self.pad_r = self.pad_r.iter().filter_map(|(r, &b)| mapping[b as usize].map(|m| (*r, m))).collect();
        self.blob_blocks = self.blob_blocks.iter().filter_map(|(n, &b)| mapping[b as usize].map(|m| (*n, m))).collect();
        self.born_blocks = self.born_blocks.iter().filter_map(|(&b, &e)| mapping[b as usize].map(|m| (m, e))).collect();
    }

    /// Copies every entry and folder of `src` into this vault (spec §11.7). An entry is taken
    /// when it is new here or its latest revision in `src` is newer; it then replaces the
    /// local one whole. Only latest revisions travel: no history, no deletions. Attachments are
    /// re-encrypted under this vault's keys. Settings (purge mode, wipe rule, theme) stay behind.
    /// Returns how many entries were taken.
    pub fn import_from(&mut self, heap: &Heap, cipher: &BlockCipher, src: &mut Inner, src_heap: &Heap, src_cipher: &BlockCipher) -> Result<u32> {
        self.keys()?;
        src.keys()?;
        let mut heads: Vec<PutOp> = src
            .state
            .entries
            .keys()
            .filter_map(|id| src.put_head(id).cloned())
            .filter(|p| p.entry_type != ENTRY_SETTINGS)
            .collect();
        // Folders first: an interrupted import never leaves notes in folders that are missing.
        heads.sort_by_key(|p| (p.entry_type != ENTRY_FOLDER, p.hlc));
        // Newest local operation per entry, deletions included: a later local delete holds.
        let mut local: HashMap<Id, u64> = HashMap::new();
        for o in self.ops.values() {
            let h = local.entry(o.entry_id()).or_default();
            *h = (*h).max(o.hlc());
        }
        let mut taken = 0;
        for p in heads {
            if local.get(&p.entry_id).is_some_and(|&h| h >= p.hlc) {
                continue;
            }
            let mut blobs = Vec::new();
            let mut body = p.body.clone();
            let mut unknown = Vec::with_capacity(p.unknown.len());
            for f in &p.unknown {
                if f.tag != T_ATTACHMENT {
                    unknown.push(f.clone());
                    continue;
                }
                let Some(mut r) = AttachmentRef::decode(&f.value) else { continue };
                let old = r.seed;
                (r.seed, r.parts) = self.copy_blob(cipher, src, src_heap, src_cipher, &old, &mut blobs)?;
                if let Some((tseed, _)) = r.thumb {
                    r.thumb = Some(self.copy_blob(cipher, src, src_heap, src_cipher, &tseed, &mut blobs)?);
                }
                // Photos placed in the text refer to the attachment by id.
                body = body.replace(&format!("att:{}", hex(&old)), &format!("att:{}", hex(&r.seed)));
                unknown.push(r.field());
            }
            let prev = self.put_head(&p.entry_id).cloned();
            let mut op = self.revision(p.entry_id, prev.as_ref(), p.entry_type, p.title.clone(), body, unknown);
            if let Op::Put(q) = &mut op {
                // It supersedes every local revision, so it wins whatever its clock; keeping the
                // source's clock keeps the "edited" time.
                q.hlc = p.hlc;
                q.entry_type = p.entry_type;
                q.created_ms = p.created_ms;
                q.diary_date = p.diary_date;
                q.tags = p.tags.clone();
            }
            self.commit_with_blobs(heap, cipher, vec![op], blobs)?;
            taken += 1;
        }
        Ok(taken)
    }

    /// Re-encrypts the BLOB `seed` of `src` for this vault and returns its seed here. The new
    /// seed is a hash of the content keyed by this vault (spec §11.7): the same attachment
    /// copied again is not stored twice, two vaults never share seeds (or locators), and two
    /// different contents never get one seed, whatever a crafted source file claims (§6.4).
    fn copy_blob(
        &mut self,
        cipher: &BlockCipher,
        src: &mut Inner,
        src_heap: &Heap,
        src_cipher: &BlockCipher,
        seed: &Id,
        out: &mut Vec<(Nonce, Vec<u8>)>,
    ) -> Result<(Id, u32)> {
        let data = src.read_blob(src_heap, src_cipher, seed)?;
        let parts = Frame::part_count(data.len());
        // The same content imported, deleted and imported again: its first seed's blocks are
        // erased but keep their nonces in the file, so the next seed in line is taken.
        let mut round = 0u32;
        let (new_seed, nonces) = loop {
            let mut parts_of: Vec<&[u8]> = vec![b"plmp1-import-content", data.as_slice()];
            let suffix = round.to_le_bytes();
            if round > 0 {
                parts_of.push(&suffix);
            }
            let s = crypto::keyed_hash16_of(&self.keys()?.blob_nonce, &parts_of);
            let n = self.part_nonces(&s, parts)?;
            if !n.iter().any(|x| self.pad_r.contains_key(&r_of(x))) {
                break (s, n);
            }
            round += 1;
        };
        let present = nonces.iter().all(|n| self.blob_blocks.contains_key(n) || out.iter().any(|(o, _)| o == n));
        if !present {
            out.extend(self.seal_blob(cipher, new_seed, &data)?);
        }
        Ok((new_seed, parts))
    }
    fn heads(&self) -> Vec<&PutOp> {
        let mut list: Vec<&PutOp> = self
            .state
            .entries
            .keys()
            .filter_map(|id| self.put_head(id))
            .filter(|p| p.entry_type != ENTRY_SETTINGS && p.entry_type != ENTRY_FOLDER)
            .collect();
        list.sort_by(|a, b| (b.diary_date.unwrap_or(0), b.created_ms).cmp(&(a.diary_date.unwrap_or(0), a.created_ms)));
        list
    }

    fn summary(&self, p: &PutOp) -> EntrySummary {
        EntrySummary {
            entry_id: hex(&p.entry_id),
            kind: EntryKind::from_type(p.entry_type),
            title: p.title.clone(),
            preview: preview(&p.body),
            diary_date: p.diary_date.map(|d| d as i32),
            created_ms: p.created_ms as i64,
            updated_ms: (p.hlc >> 16) as i64,
            done: is_done(p),
            has_conflict: self.conflict(p).is_some(),
            folder_id: folder_of(p).map(|f| hex(&f)),
            color: color_of(p),
            pinned: attr(p, T_PINNED) == Some(&[1]),
            trashed_ms: trashed_ms(p).map(|t| t as i64),
            attachments: infos(p),
            tags: p.tags.clone(),
            due_date: due_of(p).map(|d| d as i32),
            repeat: repeat_of(p),
            snippet: None,
            read_only: flag(p, T_READ_ONLY),
            burn_at_ms: burn_at(p).map(|t| t as i64),
            burn_on_read: flag(p, T_BURN_ON_READ),
            doing: flag(p, T_DOING),
            checks_done: checks(&p.body).0,
            checks_total: checks(&p.body).1,
        }
    }

    /// Links between live entries (not in the trash) and folders, target existing, for
    /// backlinks and the graph. A folder's links are in its body.
    fn note_links(&self) -> Vec<NoteLink> {
        let mut live: Vec<&PutOp> = self.heads().into_iter().filter(|p| trashed_ms(p).is_none()).collect();
        live.extend(self.state.entries.keys().filter_map(|id| self.put_head(id)).filter(|p| p.entry_type == ENTRY_FOLDER));
        let ids: HashSet<Id> = live.iter().map(|p| p.entry_id).collect();
        let mut out = Vec::new();
        for p in &live {
            for to in note_targets(&p.body) {
                if to != p.entry_id && ids.contains(&to) {
                    out.push(NoteLink { from_id: hex(&p.entry_id), to_id: hex(&to) });
                }
            }
        }
        out
    }

    fn all_tags(&self) -> Vec<TagCount> {
        let mut counts: HashMap<String, (String, u32)> = HashMap::new();
        for p in self.heads().into_iter().filter(|p| trashed_ms(p).is_none()) {
            for t in &p.tags {
                counts.entry(fold(t)).or_insert_with(|| (t.clone(), 0)).1 += 1;
            }
        }
        let mut out: Vec<TagCount> = counts.into_values().map(|(name, count)| TagCount { name, count }).collect();
        out.sort_by(|a, b| b.count.cmp(&a.count).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
        out
    }

    /// New revisions with `change` applied to each entry's tags; one commit.
    fn retag(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id], change: impl Fn(&[String]) -> Vec<String>) -> Result<u32> {
        self.retag_with(heap, cipher, ids, true, change)
    }

    /// With `respell`, a tag that already exists in the vault keeps its existing spelling;
    /// without, the spelling given wins (renaming "work" to "Work").
    fn retag_with(
        &mut self,
        heap: &Heap,
        cipher: &BlockCipher,
        ids: &[Id],
        respell: bool,
        change: impl Fn(&[String]) -> Vec<String>,
    ) -> Result<u32> {
        self.keys()?;
        let mut spelling: HashMap<String, String> = HashMap::new();
        if respell {
            for p in self.heads() {
                for t in &p.tags {
                    spelling.entry(fold(t)).or_insert_with(|| t.clone());
                }
            }
        }
        let mut ops = Vec::new();
        for p in self.targets(ids) {
            let changed = change(&p.tags);
            let changed: Vec<String> = changed
                .iter()
                .map(|t| normalize_tag(t).map(|n| spelling.get(&fold(&n)).cloned().unwrap_or(n)).unwrap_or_default())
                .collect();
            let tags = normalize_tags(&changed);
            if tags == p.tags {
                continue;
            }
            let mut op = self.revision(p.entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), p.unknown.clone());
            if let Op::Put(put) = &mut op {
                put.tags = tags;
            }
            ops.push(op);
        }
        let n = ops.len() as u32;
        if n > 0 {
            self.commit_batch(heap, cipher, ops)?;
        }
        Ok(n)
    }

    /// Every entry (trash included) carrying a tag that folds to `tag`.
    fn tagged(&self, tag: &str) -> Vec<Id> {
        let f = fold(tag);
        self.heads().iter().filter(|p| p.tags.iter().any(|t| fold(t) == f)).map(|p| p.entry_id).collect()
    }

    /// Renames a tag in every entry; renaming onto an existing tag merges the two.
    pub fn rename_tag(&mut self, heap: &Heap, cipher: &BlockCipher, old: &str, new: &str) -> Result<u32> {
        let new = normalize_tag(new).ok_or_else(|| CoreError::Invalid("empty tag".into()))?;
        let old_f = fold(old);
        let ids = self.tagged(old);
        let respell = fold(&new) != old_f;
        self.retag_with(heap, cipher, &ids, respell, |tags| {
            tags.iter().map(|t| if fold(t) == old_f { new.clone() } else { t.clone() }).collect()
        })
    }

    pub fn delete_tag(&mut self, heap: &Heap, cipher: &BlockCipher, tag: &str) -> Result<u32> {
        let f = fold(tag);
        let ids = self.tagged(tag);
        self.retag(heap, cipher, &ids, |tags| tags.iter().filter(|t| fold(t) != f).cloned().collect())
    }

    /// Puts the folders in the order of `ids` (one commit; unchanged ones are left alone).
    pub fn reorder_folders(&mut self, heap: &Heap, cipher: &BlockCipher, ids: &[Id]) -> Result<()> {
        self.keys()?;
        let mut ops = Vec::new();
        for (i, id) in ids.iter().enumerate() {
            let Some(p) = self.put_head(id).cloned().filter(|p| p.entry_type == ENTRY_FOLDER) else { continue };
            let value = (i as u32).to_le_bytes().to_vec();
            if attr(&p, T_ORDER) == Some(value.as_slice()) {
                continue;
            }
            let unknown = with_attr(&p.unknown, T_ORDER, Some(value));
            ops.push(self.revision(p.entry_id, Some(&p), p.entry_type, p.title.clone(), p.body.clone(), unknown));
        }
        if !ops.is_empty() {
            self.commit_batch(heap, cipher, ops)?;
        }
        Ok(())
    }

    /// Folders whose stored parent is `id` (whatever the tree shows).
    fn folder_children(&self, id: Id) -> Vec<PutOp> {
        self.state
            .entries
            .keys()
            .filter_map(|e| self.put_head(e))
            .filter(|p| p.entry_type == ENTRY_FOLDER && folder_of(p) == Some(id))
            .cloned()
            .collect()
    }

    /// The folder tree, depth first: each folder followed by its subfolders, siblings in
    /// their saved order, then by name.
    fn folders(&self) -> Vec<Folder> {
        let parents = self.folder_parents();
        let mut notes: HashMap<Id, u32> = HashMap::new();
        for p in self.heads() {
            let Some(f) = folder_of(p).filter(|f| parents.contains_key(f)) else { continue };
            if trashed_ms(p).is_none() {
                *notes.entry(f).or_default() += 1;
            }
        }
        let mut children: HashMap<Option<Id>, Vec<(u32, String, Id)>> = HashMap::new();
        for (id, parent) in &parents {
            let Some(f) = self.put_head(id) else { continue };
            let order = attr(f, T_ORDER).and_then(|b| b.try_into().ok()).map(u32::from_le_bytes).unwrap_or(u32::MAX);
            children.entry(*parent).or_default().push((order, f.title.clone(), *id));
        }
        for list in children.values_mut() {
            list.sort_by(|(a, x, i), (b, y, j)| a.cmp(b).then_with(|| x.to_lowercase().cmp(&y.to_lowercase())).then_with(|| i.cmp(j)));
        }
        let mut out = Vec::with_capacity(parents.len());
        let mut stack: Vec<(Id, u32)> = children.get(&None).map(|l| l.iter().rev().map(|c| (c.2, 0)).collect()).unwrap_or_default();
        while let Some((id, depth)) = stack.pop() {
            let parent = parents.get(&id).copied().flatten();
            out.push(Folder {
                folder_id: hex(&id),
                name: self.put_head(&id).map(|p| p.title.clone()).unwrap_or_default(),
                parent_id: parent.map(|p| hex(&p)),
                depth,
                note_count: notes.get(&id).copied().unwrap_or(0),
                body: self.put_head(&id).map(|p| p.body.clone()).unwrap_or_default(),
            });
            if let Some(list) = children.get(&Some(id)) {
                stack.extend(list.iter().rev().map(|c| (c.2, depth + 1)));
            }
        }
        out
    }

    fn summaries(&self) -> Vec<EntrySummary> {
        self.heads().into_iter().map(|p| self.summary(p)).collect()
    }

    /// Entries whose title or body contains every word of `query` (see [fold]); a word
    /// starting with '#' must be a tag of the entry instead.
    fn search(&self, query: &str) -> Vec<EntrySummary> {
        let words: Vec<String> = fold(query).split_whitespace().map(str::to_owned).collect();
        if words.is_empty() {
            return self.summaries();
        }
        let (tag_words, text_words): (Vec<&String>, Vec<&String>) = words.iter().partition(|w| w.starts_with('#') && w.len() > 1);
        self.heads()
            .into_iter()
            .filter(|p| {
                let tags: Vec<String> = p.tags.iter().map(|t| fold(t)).collect();
                if !tag_words.iter().all(|w| tags.iter().any(|t| *t == w[1..])) {
                    return false;
                }
                let text = Zeroizing::new(fold(&format!("{}\n{}", p.title, p.body)));
                text_words.iter().all(|w| text.contains(w.as_str()))
            })
            .map(|p| {
                let words: Vec<&str> = text_words.iter().map(|w| w.as_str()).collect();
                EntrySummary { snippet: snippet(&p.title, &p.body, &words), ..self.summary(p) }
            })
            .collect()
    }

    /// A concurrent version of the head that differs from it. Two devices that pour the same
    /// vault into the same one (spec §11.3 step 8) write equal revisions apart: no conflict.
    fn conflict(&self, head: &PutOp) -> Option<&PutOp> {
        self.state.entries.get(&head.entry_id)?.others.iter().find_map(|o| match self.ops.get(o) {
            Some(Op::Put(other)) if other.title != head.title || other.body != head.body => Some(other),
            _ => None,
        })
    }

    fn detail(&self, id: &Id) -> Option<EntryDetail> {
        let p = self.put_head(id)?;
        if p.entry_type == ENTRY_SETTINGS || p.entry_type == ENTRY_FOLDER {
            return None;
        }
        let conflict_body = self.conflict(p).map(|o| o.body.clone());

        Some(EntryDetail {
            entry_id: hex(id),
            kind: EntryKind::from_type(p.entry_type),
            title: p.title.clone(),
            body: p.body.clone(),
            diary_date: p.diary_date.map(|d| d as i32),
            created_ms: p.created_ms as i64,
            updated_ms: (p.hlc >> 16) as i64,
            done: is_done(p),
            folder_id: folder_of(p).map(|f| hex(&f)),
            color: color_of(p),
            pinned: attr(p, T_PINNED) == Some(&[1]),
            trashed_ms: trashed_ms(p).map(|t| t as i64),
            attachments: infos(p),
            tags: p.tags.clone(),
            due_date: due_of(p).map(|d| d as i32),
            repeat: repeat_of(p),
            conflict_body,
            read_only: flag(p, T_READ_ONLY),
            burn_at_ms: burn_at(p).map(|t| t as i64),
            burn_on_read: flag(p, T_BURN_ON_READ),
            doing: flag(p, T_DOING),
        })
    }
}

fn day_arg(d: i32) -> Result<u32> {
    u32::try_from(d).map_err(|_| CoreError::Invalid(format!("day {d}")))
}

fn id_arg(s: &str) -> Result<Id> {
    parse_id(s).ok_or_else(|| CoreError::Invalid(format!("bad entry id {s:?}")))
}

impl Session {
    fn set_attr(&self, entry_ids: Vec<String>, tag: u8, value: Option<Vec<u8>>) -> Result<u32> {
        let ids = entry_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_attr_many(&heap, &self.shared.cipher, &ids, tag, value)
    }
}

#[uniffi::export]
impl Session {
    pub fn entries(&self) -> Result<Vec<EntrySummary>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.summaries())
    }

    pub fn entry(&self, entry_id: String) -> Result<Option<EntryDetail>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.detail(&id_arg(&entry_id)?))
    }

    /// Search over titles and bodies inside the core: case-, accent- and ё/е-insensitive,
    /// every word must match. An empty query returns everything.
    pub fn search(&self, query: String) -> Result<Vec<EntrySummary>> {
        let query = Zeroizing::new(query);
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.search(&query))
    }

    /// Writes a new revision; `entry_id` None creates an entry of `kind`, in `folder_id` if
    /// given. Returns the entry id.
    pub fn save(&self, entry_id: Option<String>, kind: EntryKind, folder_id: Option<String>, title: String, body: String) -> Result<String> {
        let id = entry_id.as_deref().map(id_arg).transpose()?;
        let folder = folder_id.as_deref().map(id_arg).transpose()?;
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&self.inner)?;
        let title = Zeroizing::new(title);
        let body = Zeroizing::new(body);
        let saved = inner.save(&heap, &self.shared.cipher, id, kind, folder, &title, &body)?;
        Ok(hex(&saved))
    }

    /// Replaces the entry's tags (normalized: no '#', spaces as '-', duplicates dropped).
    pub fn set_tags(&self, entry_id: String, tags: Vec<String>) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.retag(&heap, &self.shared.cipher, &[id], |_| tags.clone()).map(|_| ())
    }

    /// Adds one tag to many entries in one commit. Returns how many changed.
    pub fn add_tag(&self, entry_ids: Vec<String>, tag: String) -> Result<u32> {
        let ids = entry_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.retag(&heap, &self.shared.cipher, &ids, |old| {
            let mut t = old.to_vec();
            t.push(tag.clone());
            t
        })
    }

    /// Every tag in use, most used first.
    pub fn note_links(&self) -> Result<Vec<NoteLink>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.note_links())
    }

    pub fn tags(&self) -> Result<Vec<TagCount>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.all_tags())
    }

    pub fn rename_tag(&self, old: String, new: String) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.rename_tag(&heap, &self.shared.cipher, &old, &new)
    }

    pub fn delete_tag(&self, tag: String) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.delete_tag(&heap, &self.shared.cipher, &tag)
    }

    pub fn reorder_folders(&self, folder_ids: Vec<String>) -> Result<()> {
        let ids = folder_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.reorder_folders(&heap, &self.shared.cipher, &ids)
    }

    pub fn folders(&self) -> Result<Vec<Folder>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.folders())
    }

    /// A new folder at the top, or inside `parent_id`.
    pub fn create_folder(&self, name: String, parent_id: Option<String>) -> Result<String> {
        let parent = parent_id.as_deref().map(id_arg).transpose()?;
        let heap = guard(&self.shared.heap)?;
        Ok(hex(&guard(&self.inner)?.create_folder(&heap, &self.shared.cipher, &name, parent)?))
    }

    /// Replaces the links a folder holds (Markdown links, see [NoteLink]).
    pub fn set_folder_body(&self, folder_id: String, body: String) -> Result<()> {
        let id = id_arg(&folder_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_folder_body(&heap, &self.shared.cipher, id, &body)
    }

    /// Moves a folder, with everything in it, into `parent_id` (None: to the top). Fails if
    /// `parent_id` is the folder itself or one of its subfolders.
    pub fn move_folder(&self, folder_id: String, parent_id: Option<String>) -> Result<()> {
        let id = id_arg(&folder_id)?;
        let parent = parent_id.as_deref().map(id_arg).transpose()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.move_folder(&heap, &self.shared.cipher, id, parent)
    }

    pub fn rename_folder(&self, folder_id: String, name: String) -> Result<()> {
        let id = id_arg(&folder_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.rename_folder(&heap, &self.shared.cipher, id, &name)
    }

    /// Deletes the folder; its notes and subfolders move one level up.
    pub fn delete_folder(&self, folder_id: String) -> Result<()> {
        let id = id_arg(&folder_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.delete_folder(&heap, &self.shared.cipher, id)
    }

    /// Moves entries into `folder_id`, or out of any folder with None.
    pub fn move_to_folder(&self, entry_ids: Vec<String>, folder_id: Option<String>) -> Result<u32> {
        let folder = folder_id.as_deref().map(id_arg).transpose()?;
        self.set_attr(entry_ids, T_FOLDER, folder.map(|f| f.to_vec()))
    }

    pub fn set_pinned(&self, entry_ids: Vec<String>, pinned: bool) -> Result<u32> {
        self.set_attr(entry_ids, T_PINNED, pinned.then(|| vec![1]))
    }

    /// `color` 0 removes the colour, 1..=8 picks from the palette.
    pub fn set_color(&self, entry_ids: Vec<String>, color: i32) -> Result<u32> {
        let value = match color {
            0 => None,
            1..=8 => Some(vec![color as u8]),
            _ => return Err(CoreError::Invalid(format!("colour {color}"))),
        };
        self.set_attr(entry_ids, T_COLOR, value)
    }

    /// Moves entries to the trash; they are deleted for good after 30 days.
    pub fn trash(&self, entry_ids: Vec<String>) -> Result<u32> {
        let now = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0);
        self.set_attr(entry_ids, T_TRASHED, Some(now.to_le_bytes().to_vec()))
    }

    pub fn restore(&self, entry_ids: Vec<String>) -> Result<u32> {
        self.set_attr(entry_ids, T_TRASHED, None)
    }

    /// Deletes everything in the trash for good. Returns how many.
    pub fn empty_trash(&self) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&self.inner)?;
        let ids = inner.trashed_ids();
        inner.delete_many(&heap, &self.shared.cipher, &ids)
    }

    /// Attaches a file to an existing entry. `thumbnail` is a small preview for images and
    /// videos; `name` is the file's name for attached files, empty otherwise.
    #[allow(clippy::too_many_arguments)]
    pub fn add_attachment(
        &self,
        entry_id: String,
        data: Vec<u8>,
        mime: String,
        thumbnail: Option<Vec<u8>>,
        duration_ms: i64,
        width: i32,
        height: i32,
        name: String,
    ) -> Result<AttachmentInfo> {
        let id = id_arg(&entry_id)?;
        let data = Zeroizing::new(data);
        let thumbnail = thumbnail.map(Zeroizing::new);
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.add_attachment(
            &heap,
            &self.shared.cipher,
            id,
            &data,
            &mime,
            thumbnail.as_deref().map(|t| t.as_slice()),
            duration_ms.max(0) as u64,
            width.max(0) as u32,
            height.max(0) as u32,
            &name,
        )
    }

    /// New order of the entry's attachments, by attachment id.
    pub fn reorder_attachments(&self, entry_id: String, attachment_ids: Vec<String>) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let seeds = attachment_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.reorder_attachments(&heap, &self.shared.cipher, id, &seeds)
    }

    pub fn remove_attachment(&self, entry_id: String, attachment_id: String) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let seed = id_arg(&attachment_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.remove_attachment(&heap, &self.shared.cipher, id, seed)
    }

    pub fn attachment_data(&self, attachment_id: String) -> Result<Vec<u8>> {
        let seed = id_arg(&attachment_id)?;
        let heap = guard(&self.shared.heap)?;
        let data = guard(&self.inner)?.read_blob(&heap, &self.shared.cipher, &seed)?;
        Ok(data.to_vec())
    }

    /// The preview image of an attachment, if it has one.
    pub fn thumbnail_data(&self, attachment_id: String) -> Result<Option<Vec<u8>>> {
        let seed = id_arg(&attachment_id)?;
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&self.inner)?;
        let thumb = inner
            .ops
            .values()
            .filter_map(|o| match o {
                Op::Put(p) => Some(attachment::refs(&p.unknown).collect::<Vec<_>>()),
                Op::Delete(_) => None,
            })
            .flatten()
            .find(|r| r.seed == seed)
            .and_then(|r| r.thumb);
        match thumb {
            Some((tseed, _)) => Ok(Some(inner.read_blob(&heap, &self.shared.cipher, &tseed)?.to_vec())),
            None => Ok(None),
        }
    }

    /// Deletes several entries at once. Returns how many were deleted.
    pub fn delete_many(&self, entry_ids: Vec<String>) -> Result<u32> {
        let ids = entry_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.delete_many(&heap, &self.shared.cipher, &ids)
    }

    /// Ticks or unticks a to-do item.
    pub fn set_diary_date(&self, entry_id: String, day: i32) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let day = u32::try_from(day).map_err(|_| CoreError::Invalid("day before 1970".into()))?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_diary_date(&heap, &self.shared.cipher, id, day)
    }

    pub fn set_done(&self, entry_id: String, done: bool) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_done(&heap, &self.shared.cipher, id, done)
    }

    /// Ticks a to-do off (`today`: days since 1970-01-01 on the phone). A repeating one stays
    /// open with its next due date, which is returned.
    pub fn complete(&self, entry_id: String, today: i32) -> Result<Option<i32>> {
        let id = id_arg(&entry_id)?;
        let today = day_arg(today)?;
        let heap = guard(&self.shared.heap)?;
        Ok(guard(&self.inner)?.complete(&heap, &self.shared.cipher, id, today)?.map(|d| d as i32))
    }

    /// Due dates, or none; clearing one also stops the to-do repeating.
    pub fn set_due(&self, entry_ids: Vec<String>, day: Option<i32>) -> Result<u32> {
        let value = day.map(day_arg).transpose()?.map(|d| d.to_le_bytes().to_vec());
        let cleared = value.is_none();
        let n = self.set_attr(entry_ids.clone(), T_DUE, value)?;
        if cleared {
            self.set_attr(entry_ids, T_REPEAT, None)?;
        }
        Ok(n)
    }

    pub fn set_repeat(&self, entry_id: String, repeat: Option<Repeat>, today: i32) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let today = day_arg(today)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_repeat(&heap, &self.shared.cipher, id, repeat, today)
    }

    /// Opens for reading only, or for editing again.
    pub fn set_read_only(&self, entry_ids: Vec<String>, read_only: bool) -> Result<u32> {
        self.set_attr(entry_ids, T_READ_ONLY, read_only.then(|| vec![1]))
    }

    /// When the entry burns: at `at_ms` (unix ms), when next opened, both, or never.
    pub fn set_burn(&self, entry_id: String, at_ms: Option<i64>, on_read: bool) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let at = at_ms.map(|t| u64::try_from(t).map_err(|_| CoreError::Invalid(format!("time {t}")))).transpose()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?
            .set_attrs_many(
                &heap,
                &self.shared.cipher,
                &[id],
                &[(T_BURN_AT, at.map(|t| t.to_le_bytes().to_vec())), (T_BURN_ON_READ, on_read.then(|| vec![1]))],
            )
            .map(|_| ())
    }

    /// Deletes the entries for good and erases their blocks now, in any purge mode.
    pub fn burn(&self, entry_ids: Vec<String>) -> Result<u32> {
        let ids = entry_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.burn(&heap, &self.shared.cipher, &ids)
    }

    /// Burns what is due by `now_ms` (unix ms). Returns how many entries went.
    pub fn burn_due(&self, now_ms: i64) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.burn_due(&heap, &self.shared.cipher, now_ms.max(0) as u64)
    }

    /// To-dos into or out of progress.
    pub fn set_doing(&self, entry_ids: Vec<String>, doing: bool) -> Result<u32> {
        let ids = entry_ids.iter().map(|s| id_arg(s)).collect::<Result<Vec<_>>>()?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_doing(&heap, &self.shared.cipher, &ids, doing)
    }

    /// Earlier versions of the entry's text, newest first: those not yet purged (spec §8.2).
    pub fn history(&self, entry_id: String) -> Result<Vec<Revision>> {
        let inner = guard(&self.inner)?;
        inner.keys()?;
        Ok(inner.history(&id_arg(&entry_id)?))
    }

    /// Brings back the text of an earlier version as a new revision.
    pub fn restore_revision(&self, entry_id: String, revision_id: String) -> Result<()> {
        let (id, rev) = (id_arg(&entry_id)?, id_arg(&revision_id)?);
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.restore_revision(&heap, &self.shared.cipher, id, rev)
    }

    pub fn delete(&self, entry_id: String) -> Result<()> {
        let id = id_arg(&entry_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.delete(&heap, &self.shared.cipher, id)
    }

    /// Opens this vault without its password and key file ([crate::Container::unlock_with]),
    /// for as long as the password stays the same (spec §10.2). It holds the vault key: the
    /// app keeps it only sealed under a key the phone gives out for a fingerprint or a face.
    pub fn quick_key(&self) -> Result<Vec<u8>> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.quick_key(&heap)
    }

    /// True if opening this session destroyed another vault. The app then forgets the sealed
    /// quick key, which may be that vault's; it is not for showing.
    pub fn rule_fired(&self) -> bool {
        self.rule_fired
    }

    /// True if the next unlock of this vault will shred another one.
    pub fn wipe_armed(&self) -> Result<bool> {
        Ok(guard(&self.inner)?.wipe_target().is_some())
    }

    pub fn purge_mode(&self) -> Result<PurgeMode> {
        Ok(guard(&self.inner)?.purge_mode())
    }

    /// The vault's own theme (CSS); None when it goes with the whole app's.
    pub fn theme(&self) -> Result<Option<String>> {
        Ok(guard(&self.inner)?.theme())
    }

    pub fn set_theme(&self, css: Option<String>) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_theme(&heap, &self.shared.cipher, css.as_deref())
    }

    /// Font files kept in the vault for its theme; [Session::attachment_data] reads one.
    pub fn fonts(&self) -> Result<Vec<AttachmentInfo>> {
        Ok(guard(&self.inner)?.fonts())
    }

    pub fn add_font(&self, name: String, data: Vec<u8>) -> Result<AttachmentInfo> {
        let data = Zeroizing::new(data);
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.add_font(&heap, &self.shared.cipher, &name, &data)
    }

    pub fn remove_font(&self, font_id: String) -> Result<()> {
        let seed = id_arg(&font_id)?;
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.remove_font(&heap, &self.shared.cipher, seed)
    }

    /// Re-reads the vault after [crate::Container::merge_from] added blocks to the file.
    /// Not 0: attachments erased here are referred to again; merge the same copy once more to
    /// get their blocks.
    pub fn reload(&self) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.reload(&heap, &self.shared.cipher)
    }

    pub fn set_purge_mode(&self, mode: PurgeMode) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.set_purge_mode(&heap, &self.shared.cipher, mode)
    }

    /// Blocks of replaced revisions still waiting to be erased (manual mode).
    pub fn pending_purge_blocks(&self) -> Result<u32> {
        Ok(guard(&self.inner)?.pending_purge_blocks())
    }

    /// Erases every replaced revision now. Returns the blocks erased.
    pub fn purge_now(&self) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        guard(&self.inner)?.purge_now(&heap, &self.shared.cipher)
    }

    /// Own PAD blocks that "reclaim space" would remove.
    pub fn reclaimable_blocks(&self) -> Result<u32> {
        Ok(guard(&self.inner)?.pad_blocks.len() as u32)
    }

    /// Session-end chaff, then key wipe. Named lock, not close: Kotlin's AutoCloseable.close
    /// already means "free the native object".
    pub fn lock(&self) -> Result<()> {
        // Heap, then inner: the order every other call takes them in. Keys go even if a lock
        // was poisoned (a poisoned heap is not written to) or the end chaff cannot be written.
        let heap = self.shared.heap.lock();
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        match heap {
            Ok(heap) => inner.close(&heap, &self.shared.cipher),
            Err(_) => {
                inner.wipe();
                Err(CoreError::Invalid("internal lock poisoned".into()))
            }
        }
    }

    pub fn is_locked(&self) -> bool {
        guard(&self.inner).map(|i| i.keys.is_none()).unwrap_or(true)
    }

    /// An unsaved draft sealed under this vault's key, to wait in memory across a lock that
    /// came while it could not be saved; [Session::open_draft] of the same vault reads it back.
    /// Nothing goes to disk. Random nonce first, then the ciphertext.
    pub fn seal_draft(&self, data: Vec<u8>) -> Result<Vec<u8>> {
        let data = Zeroizing::new(data);
        let key = guard(&self.inner)?.draft_key()?;
        let nonce: [u8; NONCE_LEN] = crypto::random_bytes(NONCE_LEN).try_into().expect("nonce length");
        let mut out = nonce.to_vec();
        out.extend(crypto::seal(&key, &nonce, &data, DRAFT_AD));
        Ok(out)
    }

    /// What [Session::seal_draft] sealed, if this vault sealed it; None otherwise.
    pub fn open_draft(&self, sealed: Vec<u8>) -> Result<Option<Vec<u8>>> {
        let key = guard(&self.inner)?.draft_key()?;
        if sealed.len() < NONCE_LEN {
            return Ok(None);
        }
        let nonce: [u8; NONCE_LEN] = sealed[..NONCE_LEN].try_into().expect("nonce length");
        Ok(crypto::open(&key, &nonce, &sealed[NONCE_LEN..], DRAFT_AD).map(|z| z.to_vec()))
    }
}

/// Associated data of a sealed draft: never valid as a block or anything else.
const DRAFT_AD: &[u8] = b"plmp1-draft-in-memory";
