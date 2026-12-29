//! A container holds any number of vaults and never knows how many (spec §1).

use crate::chaff;
use crate::crypto::{random_below, random_bytes, Key};
use crate::format::*;
use crate::frame::{Frame, Kind};
use crate::heap::Heap;
use crate::keys::{self, locator, BlockCipher, PasswordKeys, VaultKeys};
use crate::session::{random_id, Inner, Session};
use std::collections::BTreeSet;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::Zeroizing;

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum CoreError {
    #[error("I/O error: {0}")]
    Io(String),
    #[error("vault is locked")]
    Locked,
    #[error("key derivation failed: {0}")]
    Kdf(String),
    #[error("invalid argument: {0}")]
    Invalid(String),
    /// One write would not fit in the format's limit for an operation (spec §5): an entry's
    /// text and settings together past about 1 MiB. Nothing was written.
    #[error("too large: {0} bytes")]
    TooLarge(u64),
    /// The entry is protected from editing (spec §6.3 `read_only`): its text and attachments
    /// stay as they are until the flag is taken off. Nothing was written.
    #[error("entry is read only")]
    ReadOnly,
}

impl From<std::io::Error> for CoreError {
    fn from(e: std::io::Error) -> Self {
        CoreError::Io(e.to_string())
    }
}

impl From<argon2::Error> for CoreError {
    fn from(e: argon2::Error) -> Self {
        CoreError::Kdf(e.to_string())
    }
}

pub type Result<T> = std::result::Result<T, CoreError>;

pub(crate) fn guard<T>(m: &Mutex<T>) -> Result<MutexGuard<'_, T>> {
    m.lock().map_err(|_| CoreError::Invalid("internal lock poisoned".into()))
}

#[derive(uniffi::Enum, Debug, PartialEq, Eq)]
pub enum ChangePasswordResult {
    Changed,
    WrongPassword,
    PasswordTaken,
}

#[derive(uniffi::Enum, Debug, PartialEq, Eq)]
pub enum ArmWipeResult {
    Armed,
    NotFound,
    SameVault,
}

#[derive(uniffi::Enum, Debug, PartialEq, Eq)]
pub enum MergeResult {
    /// `blocks` came in (0: the copy had nothing new).
    Merged { blocks: u32 },
    /// More than the limit would come in; nothing was added.
    TooLarge { blocks: u32 },
}

/// What a copy of this container lacks once it has been merged in here (see
/// [Container::sync_patch]).
#[derive(uniffi::Record, Debug, PartialEq, Eq)]
pub struct SyncPatch {
    /// Blocks of the copy to overwrite in place: erased or shredded here since it was written.
    pub overwrites: u32,
    /// Blocks to add at its end.
    pub appends: u32,
}

/// Blocks read and appended at once by [Container::merge_from]: 1 MiB.
const MERGE_BATCH: usize = 256;

#[derive(uniffi::Enum, Debug, PartialEq, Eq)]
pub enum ImportResult {
    /// No vault in the file opens with that password.
    NotFound,
    /// A new vault was made here, opened by the same password.
    Created { entries: u32 },
    /// The password already opened a vault here; the file's entries were merged into it.
    Merged { entries: u32 },
}

/// Replaces the container file at `path` with the backup at `source` (spec §11.7), but only
/// if `password` opens a vault in the backup: any file of the right shape looks like a
/// container, and replacing cannot be undone. False, and nothing touched, otherwise. No
/// Container for `path` may be in use.
#[uniffi::export]
pub fn restore_container(path: String, source: String, password: String, keyfile: Option<Vec<u8>>) -> Result<bool> {
    if !backup_opens(source.clone(), password, keyfile)? {
        return Ok(false);
    }
    Heap::new(path).replace_with(std::path::Path::new(&source))?;
    Ok(true)
}

/// Whether `password` opens a vault in the container file `source`, for checking a backup
/// before anything is locked or replaced. Errors with Invalid if the file cannot be a container.
#[uniffi::export]
pub fn backup_opens(source: String, password: String, keyfile: Option<Vec<u8>>) -> Result<bool> {
    let password = Zeroizing::new(password);
    let keyfile = keyfile_arg(keyfile)?;
    let len = std::fs::metadata(&source)?.len();
    if len < 2 * BLOCK_SIZE as u64 || len % BLOCK_SIZE as u64 != 0 {
        return Err(CoreError::Invalid("not a container".into()));
    }
    let src = Heap::new(&source);
    let salt = src.read_salt()?;
    let pk = PasswordKeys::derive(&password, keyfile.as_deref(), &salt)?;
    let cipher = BlockCipher::new(&salt);
    let nonces = src.read_nonces()?;
    // As at unlock: only a KEYWRAP its own vault has not revoked opens it (spec §11.3), so a
    // backup is not taken for one the password no longer opens. Read only, nothing written.
    for k in find_keywraps(&src, &cipher, &pk, &nonces, false)? {
        if !Inner::revoked_keywraps(&src, &cipher, &k.v, &nonces)?.contains(&k.keywrap_id) {
            return Ok(true);
        }
    }
    Ok(false)
}

/// The digest to pass as `keyfile` wherever a password is asked for: BLAKE2b-256 of the
/// file's first MiB (spec §3.1). The app reads at most that much. Errors on an empty file.
#[uniffi::export]
pub fn keyfile_digest(file_head: Vec<u8>) -> Result<Vec<u8>> {
    let head = Zeroizing::new(file_head);
    if head.is_empty() {
        return Err(CoreError::Invalid("empty key file".into()));
    }
    Ok(keys::keyfile_digest(&head).to_vec())
}

fn keyfile_arg(keyfile: Option<Vec<u8>>) -> Result<Option<Zeroizing<[u8; 32]>>> {
    keyfile
        .map(|d| {
            let d = Zeroizing::new(d);
            <[u8; 32]>::try_from(d.as_slice()).map(Zeroizing::new).map_err(|_| CoreError::Invalid("key file digest must be 32 bytes".into()))
        })
        .transpose()
}

/// Immutable per-container data plus the file, behind one lock so a session and the
/// background chaff job never interleave writes. Lock order: heap, then session.
pub(crate) struct Shared {
    pub heap: Mutex<Heap>,
    pub cipher: BlockCipher,
    pub salt: [u8; SALT_LEN],
}

#[derive(uniffi::Object)]
pub struct Container {
    shared: Arc<Shared>,
}

struct Keywrap {
    block_index: u32,
    /// The frame's object_id, which REVOKE_KEYWRAP names (spec §6.1).
    keywrap_id: Id,
    vault_id: Id,
    v: Key,
}

/// What opens a vault without its password (spec §10.2): V, the vault's id, and the KEYWRAP
/// it stands in for, by its nonce (the block is still in the file, not shredded) and its id
/// (the vault's log has not revoked it).
pub(crate) struct QuickKey {
    pub v: Key,
    pub vault_id: Id,
    pub keywrap_id: Id,
    pub nonce: Nonce,
}

impl QuickKey {
    const LEN: usize = KEY_LEN + 16 + 16 + NONCE_LEN;

    pub fn encode(&self) -> Vec<u8> {
        // Sized at once: growing would leave copies of V behind.
        let mut out = Vec::with_capacity(Self::LEN);
        out.extend_from_slice(self.v.bytes());
        out.extend_from_slice(&self.vault_id);
        out.extend_from_slice(&self.keywrap_id);
        out.extend_from_slice(&self.nonce);
        out
    }

    fn decode(b: &[u8]) -> Option<QuickKey> {
        if b.len() != Self::LEN {
            return None;
        }
        let ids = &b[KEY_LEN..];
        Some(QuickKey {
            v: Key::from_bytes(&b[..KEY_LEN]),
            vault_id: ids[..16].try_into().ok()?,
            keywrap_id: ids[16..32].try_into().ok()?,
            nonce: ids[32..].try_into().ok()?,
        })
    }
}

/// Appends in random order so position never separates chaff from data. Returns each input's index.
pub(crate) fn append_shuffled(heap: &Heap, blocks: Vec<Vec<u8>>) -> Result<Vec<u32>> {
    let mut order: Vec<usize> = (0..blocks.len()).collect();
    for i in (1..order.len()).rev() {
        let j = random_below(i as u32 + 1) as usize;
        order.swap(i, j);
    }
    let shuffled: Vec<Vec<u8>> = order.iter().map(|&k| blocks[k].clone()).collect();
    let base = heap.append(&shuffled)?;
    let mut positions = vec![0u32; blocks.len()];
    for (slot, &source) in order.iter().enumerate() {
        positions[source] = base + slot as u32;
    }
    Ok(positions)
}

pub(crate) fn chaff_blocks(cipher: &BlockCipher, n: usize) -> Vec<Vec<u8>> {
    (0..n).map(|_| cipher.chaff()).collect()
}

fn now_hlc() -> u64 {
    let ms = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0);
    ms << 16
}

fn keywrap_block(cipher: &BlockCipher, pk: &PasswordKeys, keywrap_id: Id, vault_id: &Id, v: &Key) -> Vec<u8> {
    let mut data = Zeroizing::new(Vec::with_capacity(16 + KEY_LEN + 8));
    data.extend_from_slice(vault_id);
    data.extend_from_slice(v.bytes());
    data.extend_from_slice(&now_hlc().to_le_bytes());
    let frame = Frame { kind: Kind::Keywrap, object_id: keywrap_id, part_index: 0, part_count: 1, data };
    cipher.seal(&pk.wrap, &locator::nonce(&pk.loc), &frame.encode())
}

fn find_keywrap(heap: &Heap, cipher: &BlockCipher, pk: &PasswordKeys, nonces: &[Nonce]) -> Result<Option<Keywrap>> {
    Ok(find_keywraps(heap, cipher, pk, nonces, true)?.into_iter().next())
}

/// Every KEYWRAP the password opens; with `first`, stop at the first one. Normally there is
/// one, but a merge or a restored block can bring back one that a password change revoked.
fn find_keywraps(heap: &Heap, cipher: &BlockCipher, pk: &PasswordKeys, nonces: &[Nonce], first: bool) -> Result<Vec<Keywrap>> {
    let mut out = Vec::new();
    for (i, n) in nonces.iter().enumerate() {
        if !locator::matches(&pk.loc, n) {
            continue;
        }
        let Some(pt) = cipher.open(&pk.wrap, &heap.read_block(i as u32)?) else { continue };
        let Some(frame) = Frame::decode(&pt) else { continue };
        if frame.kind != Kind::Keywrap || frame.data.len() != 16 + KEY_LEN + 8 {
            continue;
        }
        out.push(Keywrap {
            block_index: i as u32,
            keywrap_id: frame.object_id,
            vault_id: frame.data[..16].try_into().expect("16 bytes"),
            v: Key::from_bytes(&frame.data[16..16 + KEY_LEN]),
        });
        if first {
            break;
        }
    }
    Ok(out)
}

/// Overwrites in place every block matching any of `locators`, plus `extra`, with what
/// [BlockCipher::shredded] leaves: indistinguishable from chaff, no longer matching any of the
/// vault's locators, yet counted by a merge as already here, so a sync cannot bring the vault
/// back on this device (spec §8.2, §10.1). File size does not change.
fn shred(heap: &Heap, cipher: &BlockCipher, locators: &[&Key], extra: &[u32]) -> Result<()> {
    let nonces = heap.read_nonces()?;
    let mut targets: BTreeSet<u32> = (0..nonces.len() as u32)
        .filter(|&i| locators.iter().any(|k| locator::matches(k, &nonces[i as usize])))
        .collect();
    targets.extend(extra);
    let writes: Vec<(u32, Vec<u8>)> = targets.into_iter().map(|i| (i, cipher.shredded(&nonces[i as usize]))).collect();
    heap.overwrite(&writes)?;
    Ok(())
}

/// Writes a KEYWRAP for a new vault key and loads the new, empty vault.
fn new_vault(heap: &Heap, cipher: &BlockCipher, pk: &PasswordKeys) -> Result<Inner> {
    let v = Key::random();
    let mut batch = vec![keywrap_block(cipher, pk, random_id(), &random_id(), &v)];
    batch.extend(chaff_blocks(cipher, chaff::on_commit(1)));
    append_shuffled(heap, batch)?;
    drop(v);
    let nonces = heap.read_nonces()?;
    let kw = find_keywrap(heap, cipher, pk, &nonces)?.ok_or_else(|| CoreError::Io("new vault not found".into()))?;
    Inner::load(heap, cipher, kw.vault_id, (kw.keywrap_id, kw.block_index), kw.v, &nonces)
}

impl Container {
    fn derive(&self, password: &str, keyfile: Option<Vec<u8>>) -> Result<PasswordKeys> {
        let keyfile = keyfile_arg(keyfile)?;
        Ok(PasswordKeys::derive(password, keyfile.as_deref(), &self.shared.salt)?)
    }

    fn session(&self, inner: Inner) -> Arc<Session> {
        Arc::new(Session { shared: self.shared.clone(), inner: Mutex::new(inner), rule_fired: false })
    }

    /// The last steps of every unlock, whatever opened the vault: an armed wipe rule (spec
    /// §10.1) fires and removes itself, old trash is emptied.
    fn opened(&self, heap: &Heap, mut inner: Inner) -> Result<Arc<Session>> {
        let cipher = &self.shared.cipher;
        let target = inner.wipe_target();
        if let Some(target) = &target {
            shred(heap, cipher, &target.iter().collect::<Vec<_>>(), &[])?;
            inner.set_wipe_target(heap, cipher, None)?;
        }
        inner.purge_expired_trash(heap, cipher, now_hlc() >> 16)?;
        Ok(Arc::new(Session { shared: self.shared.clone(), inner: Mutex::new(inner), rule_fired: target.is_some() }))
    }
}

#[uniffi::export]
impl Container {
    #[uniffi::constructor]
    pub fn open_or_create(path: String) -> Result<Arc<Container>> {
        let heap = Heap::new(path);
        let created = !heap.exists();
        if created {
            heap.create(&random_bytes(BLOCK_SIZE))?;
        } else {
            heap.repair_tail()?;
        }
        let salt = heap.read_salt()?;
        let cipher = BlockCipher::new(&salt);
        if created {
            append_shuffled(&heap, chaff_blocks(&cipher, chaff::on_create()))?;
        }
        Ok(Arc::new(Container { shared: Arc::new(Shared { heap: Mutex::new(heap), cipher, salt }) }))
    }

    /// The session, or None if no vault opens with this password. An armed wipe rule
    /// (spec §10.1) shreds its target and removes itself before the session is returned.
    pub fn unlock(&self, password: String, keyfile: Option<Vec<u8>>) -> Result<Option<Arc<Session>>> {
        let password = Zeroizing::new(password);
        let pk = self.derive(&password, keyfile)?;
        let heap = guard(&self.shared.heap)?;
        let cipher = &self.shared.cipher;
        let nonces = heap.read_nonces()?;
        let mut found = find_keywraps(&heap, cipher, &pk, &nonces, false)?;
        // Normally one vault. Two copies that each made a vault with this password and were
        // then merged give two: the one with the smaller vault_id stays, on every device alike,
        // and the others are poured into it below.
        found.sort_by_key(|k| (k.vault_id, k.block_index));
        let mut vaults: Vec<Vec<Keywrap>> = Vec::new();
        for k in found {
            match vaults.last_mut() {
                Some(group) if group[0].vault_id == k.vault_id => group.push(k),
                _ => vaults.push(vec![k]),
            }
        }
        let mut erase = Vec::new();
        let mut inner: Option<Inner> = None;
        for group in vaults {
            let mut loaded = Inner::load(&heap, cipher, group[0].vault_id, (group[0].keywrap_id, group[0].block_index), group[0].v.duplicate(), &nonces)?;
            // A revoked KEYWRAP brought back by a merge or an old block (spec §11.3 step 7) is
            // erased; the password opens a vault only through one that is not revoked.
            let (revoked, live): (Vec<&Keywrap>, Vec<&Keywrap>) = group.iter().partition(|k| loaded.revoked.contains(&k.keywrap_id));
            erase.extend(revoked.iter().map(|k| k.block_index));
            let Some(kw) = live.first() else { continue };
            match inner.as_mut() {
                None => {
                    loaded.keywrap_index = kw.block_index;
                    loaded.keywrap_id = kw.keywrap_id;
                    inner = Some(loaded);
                }
                Some(main) => {
                    // Entries newer than here come over (the import of spec §11.7), then this
                    // password stops opening the other vault. Its other blocks stay as they are:
                    // unknown blocks, like any other vault's.
                    main.import_from(&heap, cipher, &mut loaded, &heap, cipher)?;
                    erase.extend(live.iter().map(|k| k.block_index));
                }
            }
        }
        if !erase.is_empty() {
            heap.overwrite(&erase.iter().map(|&i| (i, cipher.shredded(&nonces[i as usize]))).collect::<Vec<_>>())?;
        }
        inner.map(|inner| self.opened(&heap, inner)).transpose()
    }

    /// Opens the vault a [Session::quick_key] was taken from, without its password (spec
    /// §10.2). The key stands in for the KEYWRAP it was made with and is worth no more than
    /// it: None once that one is gone or revoked (the password was changed, the vault deleted
    /// or destroyed, another container restored). Everything else is as in [Container::unlock].
    pub fn unlock_with(&self, quick_key: Vec<u8>) -> Result<Option<Arc<Session>>> {
        let quick_key = Zeroizing::new(quick_key);
        let Some(q) = QuickKey::decode(&quick_key) else {
            return Err(CoreError::Invalid("bad quick key".into()));
        };
        let heap = guard(&self.shared.heap)?;
        let nonces = heap.read_nonces()?;
        let Some(index) = nonces.iter().position(|n| *n == q.nonce) else { return Ok(None) };
        let inner = Inner::load(&heap, &self.shared.cipher, q.vault_id, (q.keywrap_id, index as u32), q.v, &nonces)?;
        if inner.revoked.contains(&q.keywrap_id) {
            return Ok(None);
        }
        Ok(Some(self.opened(&heap, inner)?))
    }

    /// None if the password already opens a vault (spec §11.2).
    pub fn create_vault(&self, password: String, keyfile: Option<Vec<u8>>) -> Result<Option<Arc<Session>>> {
        let password = Zeroizing::new(password);
        let pk = self.derive(&password, keyfile)?;
        let heap = guard(&self.shared.heap)?;
        let cipher = &self.shared.cipher;
        if find_keywrap(&heap, cipher, &pk, &heap.read_nonces()?)?.is_some() {
            return Ok(None);
        }
        Ok(Some(self.session(new_vault(&heap, cipher, &pk)?)))
    }

    /// Copies the whole container file to `dest`: every vault, and the chaff (spec §11.7).
    pub fn backup_to(&self, dest: String) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        Ok(heap.copy_to(std::path::Path::new(&dest))?)
    }

    /// Writes a new container file at `dest` holding a copy of `session`'s vault under a
    /// fresh vault key, opened by `password` (spec §11.7). Returns the entries copied.
    pub fn export_vault(&self, session: Arc<Session>, dest: String, password: String) -> Result<u32> {
        let password = Zeroizing::new(password);
        if Heap::new(&dest).exists() {
            return Err(CoreError::Invalid("destination exists".into()));
        }
        let target = Container::open_or_create(dest)?;
        let heap = guard(&self.shared.heap)?;
        let mut src = guard(&session.inner)?;
        src.keys()?;
        let theap = guard(&target.shared.heap)?;
        let tcipher = &target.shared.cipher;
        let mut copy = new_vault(&theap, tcipher, &target.derive(&password, None)?)?;
        let n = copy.import_from(&theap, tcipher, &mut src, &heap, &self.shared.cipher)?;
        copy.close(&theap, tcipher)?;
        Ok(n)
    }

    /// Copies the vault that `password` opens in the container file `source` into this
    /// container: into the vault the same password opens here, or else into a new one
    /// (spec §11.7). `current` is the app's open session; if it is that vault, it is used so
    /// it sees the new entries. Wipe rules do not fire. `source` gets written to (purge,
    /// chaff): pass a copy.
    pub fn import_vault(
        &self,
        source: String,
        password: String,
        keyfile: Option<Vec<u8>>,
        current: Option<Arc<Session>>,
    ) -> Result<ImportResult> {
        let password = Zeroizing::new(password);
        let kf = keyfile_arg(keyfile.clone())?;
        let src_heap = Heap::new(&source);
        if !src_heap.exists() {
            return Ok(ImportResult::NotFound);
        }
        src_heap.repair_tail()?;
        let src_salt = src_heap.read_salt()?;
        let src_cipher = BlockCipher::new(&src_salt);
        let src_nonces = src_heap.read_nonces()?;
        let Some(kw) = find_keywrap(&src_heap, &src_cipher, &PasswordKeys::derive(&password, kf.as_deref(), &src_salt)?, &src_nonces)? else {
            return Ok(ImportResult::NotFound);
        };
        let mut src = Inner::load(&src_heap, &src_cipher, kw.vault_id, (kw.keywrap_id, kw.block_index), kw.v, &src_nonces)?;

        let pk = self.derive(&password, keyfile)?;
        let heap = guard(&self.shared.heap)?;
        let cipher = &self.shared.cipher;
        let nonces = heap.read_nonces()?;
        let result = match find_keywrap(&heap, cipher, &pk, &nonces)? {
            Some(local) => {
                let open = current.filter(|s| guard(&s.inner).map(|i| i.vault_id == local.vault_id && i.keys().is_ok()).unwrap_or(false));
                let entries = match open {
                    Some(s) => guard(&s.inner)?.import_from(&heap, cipher, &mut src, &src_heap, &src_cipher)?,
                    None => {
                        let mut dst = Inner::load(&heap, cipher, local.vault_id, (local.keywrap_id, local.block_index), local.v, &nonces)?;
                        let n = dst.import_from(&heap, cipher, &mut src, &src_heap, &src_cipher)?;
                        dst.close(&heap, cipher)?;
                        n
                    }
                };
                ImportResult::Merged { entries }
            }
            None => {
                let mut dst = new_vault(&heap, cipher, &pk)?;
                let entries = dst.import_from(&heap, cipher, &mut src, &src_heap, &src_cipher)?;
                dst.close(&heap, cipher)?;
                ImportResult::Created { entries }
            }
        };
        src.close(&src_heap, &src_cipher)?;
        Ok(result)
    }

    /// New KEYWRAP with the same V and a REVOKE_KEYWRAP of the old one in the vault's log; the old
    /// block is overwritten with chaff (spec §11.4).
    /// A key file is added, changed or removed the same way: `old_keyfile` is what opens the
    /// vault now, `new_keyfile` what will.
    pub fn change_password(
        &self,
        session: Arc<Session>,
        old: String,
        old_keyfile: Option<Vec<u8>>,
        new: String,
        new_keyfile: Option<Vec<u8>>,
    ) -> Result<ChangePasswordResult> {
        let (old, new) = (Zeroizing::new(old), Zeroizing::new(new));
        let old_pk = self.derive(&old, old_keyfile)?;
        let new_pk = self.derive(&new, new_keyfile)?;
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&session.inner)?;
        inner.keys()?;
        let cipher = &self.shared.cipher;
        let nonces = heap.read_nonces()?;
        let kw = match find_keywrap(&heap, cipher, &old_pk, &nonces)? {
            Some(kw) if kw.vault_id == inner.vault_id => kw,
            _ => return Ok(ChangePasswordResult::WrongPassword),
        };
        if find_keywrap(&heap, cipher, &new_pk, &nonces)?.is_some() {
            return Ok(ChangePasswordResult::PasswordTaken);
        }
        let keywrap_id = random_id();
        let block = keywrap_block(cipher, &new_pk, keywrap_id, &inner.vault_id, &kw.v);
        let positions = inner.append_with_revoke(&heap, cipher, kw.keywrap_id, vec![block])?;
        heap.overwrite(&[(kw.block_index, cipher.shredded(&nonces[kw.block_index as usize]))])?;
        inner.keywrap_index = positions[0];
        inner.keywrap_id = keywrap_id;
        Ok(ChangePasswordResult::Changed)
    }

    /// Arms a one-shot rule in `session`'s vault: on its next unlock the vault opened by
    /// `target_password` is shredded. Only the target's locators are stored, never its keys.
    pub fn arm_wipe(&self, session: Arc<Session>, target_password: String, target_keyfile: Option<Vec<u8>>) -> Result<ArmWipeResult> {
        let target_password = Zeroizing::new(target_password);
        let pk = self.derive(&target_password, target_keyfile)?;
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&session.inner)?;
        inner.keys()?;
        let cipher = &self.shared.cipher;
        let Some(kw) = find_keywrap(&heap, cipher, &pk, &heap.read_nonces()?)? else {
            return Ok(ArmWipeResult::NotFound);
        };
        if kw.vault_id == inner.vault_id {
            return Ok(ArmWipeResult::SameVault);
        }
        let vk = VaultKeys::derive(&kw.v);
        inner.set_wipe_target(&heap, cipher, Some([&pk.loc, &vk.meta_loc, &vk.blob_loc, &vk.pad_loc]))?;
        Ok(ArmWipeResult::Armed)
    }

    pub fn disarm_wipe(&self, session: Arc<Session>) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        guard(&session.inner)?.set_wipe_target(&heap, &self.shared.cipher, None)
    }

    /// Shreds every block of the session's vault, then closes the session.
    pub fn delete_vault(&self, session: Arc<Session>) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&session.inner)?;
        let cipher = &self.shared.cipher;
        {
            let keys = inner.keys()?;
            shred(&heap, cipher, &keys.own_locators(), &[inner.keywrap_index])?;
        }
        inner.close(&heap, cipher)
    }

    /// Removes the session's own PAD blocks and compacts the file (spec §8.3). The file
    /// shrinks, which someone comparing two copies can see. Returns the blocks freed.
    pub fn reclaim_space(&self, session: Arc<Session>) -> Result<u32> {
        let heap = guard(&self.shared.heap)?;
        let mut inner = guard(&session.inner)?;
        inner.keys()?;
        if inner.pad_blocks.is_empty() {
            return Ok(0);
        }
        let remove = inner.pad_blocks.clone();
        let mapping = heap.compact(&remove)?;
        inner.remap(&mapping);
        Ok(remove.len() as u32)
    }

    /// Merges the container file `other` (a copy of this one from another device or another
    /// moment) into this one: every block of it that is not here is appended, shuffled
    /// (spec §7.3). Needs no password and does not know how many vaults either holds. Open
    /// sessions see the new blocks at their next unlock, where blocks a vault had already
    /// erased are recognised as dead and erased again (§8.2) and revoked KEYWRAPs stay revoked
    /// (§11.3). Returns how many blocks were added.
    ///
    /// Nothing is added when more than `max_blocks` would come in: a copy can carry any amount
    /// of blocks nobody can check without a password, and what is added stays for good. The
    /// caller asks the user and calls again with a higher limit.
    pub fn merge_from(&self, other: String, max_blocks: u32) -> Result<MergeResult> {
        let src = Heap::new(&other);
        if !src.exists() {
            return Err(CoreError::Invalid("not a container".into()));
        }
        src.repair_tail()?;
        if src.read_salt()? != self.shared.salt {
            return Err(CoreError::Invalid("not a copy of this container".into()));
        }
        let heap = guard(&self.shared.heap)?;
        // A block is known by the random part of its nonce: erasing and shredding keep it.
        let r = |n: &Nonce| -> [u8; R_LEN] { n[..R_LEN].try_into().expect("16 bytes") };
        let here: std::collections::HashSet<[u8; R_LEN]> = heap.read_nonces()?.iter().map(r).collect();
        let theirs = src.read_nonces()?;
        let mut seen = std::collections::HashSet::new();
        let missing: Vec<u32> = (0..theirs.len() as u32)
            .filter(|&i| !here.contains(&r(&theirs[i as usize])) && seen.insert(r(&theirs[i as usize])))
            .collect();
        let n = missing.len() as u32;
        if n > max_blocks {
            return Ok(MergeResult::TooLarge { blocks: n });
        }
        // A batch at a time: a copy with hundreds of megabytes of attachments must not sit in memory.
        for chunk in missing.chunks(MERGE_BATCH) {
            let mut blocks = Vec::with_capacity(chunk.len());
            src.read_blocks(chunk, |_, b| blocks.push(b))?;
            append_shuffled(&heap, blocks)?;
        }
        Ok(MergeResult::Merged { blocks: n })
    }

    /// What turns `remote`, a copy of this container already merged in here
    /// ([Container::merge_from]), into a copy with the same blocks as this one, so that a sync
    /// writes a few blocks instead of the whole container (spec §7.3). Written to the file
    /// `patch` as records of a u64 little-endian byte offset into `remote` and the 4096-byte
    /// block to write there: overwrites first, then the appends, in order, from its end.
    ///
    /// A block is known by the random part of its nonce; one that changed here (erased,
    /// shredded) keeps that part but never its whole nonce, so the nonces alone say what
    /// differs. None when `remote` is no whole copy (a torn tail), holds blocks that are not
    /// here (merge it first), or would have most of its blocks overwritten: then write the
    /// whole container.
    pub fn sync_patch(&self, remote: String, patch: String) -> Result<Option<SyncPatch>> {
        let src = Heap::new(&remote);
        if !src.exists() || std::fs::metadata(&remote)?.len() % BLOCK_SIZE as u64 != 0 {
            return Ok(None);
        }
        if src.read_salt()? != self.shared.salt {
            return Err(CoreError::Invalid("not a copy of this container".into()));
        }
        let heap = guard(&self.shared.heap)?;
        let r = |n: &Nonce| -> [u8; R_LEN] { n[..R_LEN].try_into().expect("16 bytes") };
        let ours = heap.read_nonces()?;
        let theirs = src.read_nonces()?;
        let mut here: std::collections::HashMap<[u8; R_LEN], u32> = std::collections::HashMap::new();
        for (i, n) in ours.iter().enumerate() {
            here.entry(r(n)).or_insert(i as u32);
        }
        let mut overwrites: Vec<(u32, u32)> = Vec::new();
        for (j, n) in theirs.iter().enumerate() {
            let Some(&i) = here.get(&r(n)) else { return Ok(None) };
            if ours[i as usize] != *n {
                overwrites.push((j as u32, i));
            }
        }
        if overwrites.len() * 2 > theirs.len() {
            return Ok(None);
        }
        let there: std::collections::HashSet<[u8; R_LEN]> = theirs.iter().map(r).collect();
        let mut added = std::collections::HashSet::new();
        let appends: Vec<u32> = (0..ours.len() as u32)
            .filter(|&i| !there.contains(&r(&ours[i as usize])) && added.insert(r(&ours[i as usize])))
            .collect();
        let offset = |j: u64| (j + 1) * BLOCK_SIZE as u64;
        let mut out = std::io::BufWriter::with_capacity(1 << 16, std::fs::File::create(&patch)?);
        let mut write = |at: u64, block: &[u8]| -> std::io::Result<()> {
            use std::io::Write;
            out.write_all(&at.to_le_bytes())?;
            out.write_all(block)
        };
        for &(j, i) in &overwrites {
            write(offset(j as u64), &heap.read_block(i)?)?;
        }
        // `appends` is sorted, and read_blocks hands blocks over in index order.
        for (c, chunk) in appends.chunks(MERGE_BATCH).enumerate() {
            let mut blocks = Vec::with_capacity(chunk.len());
            heap.read_blocks(chunk, |_, b| blocks.push(b))?;
            for (k, b) in blocks.iter().enumerate() {
                write(offset((theirs.len() + c * MERGE_BATCH + k) as u64), b)?;
            }
        }
        drop(write);
        out.into_inner().map_err(|e| e.into_error())?.sync_all()?;
        Ok(Some(SyncPatch { overwrites: overwrites.len() as u32, appends: appends.len() as u32 }))
    }

    pub fn add_background_chaff(&self) -> Result<()> {
        let heap = guard(&self.shared.heap)?;
        let n = chaff::background();
        if n > 0 {
            append_shuffled(&heap, chaff_blocks(&self.shared.cipher, n))?;
        }
        Ok(())
    }

    pub fn block_count(&self) -> Result<u32> {
        Ok(guard(&self.shared.heap)?.block_count()?)
    }
}
