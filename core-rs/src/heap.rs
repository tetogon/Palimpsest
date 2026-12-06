//! On-device container: salt block followed by blocks (spec §4.3).
//! Block index i lives at offset (i + 1) · BLOCK_SIZE.
//!
//! `<name>.nonces` caches every block's nonce (24 bytes each), so unlock reads 24·N bytes
//! instead of the whole heap. It is derivable from the heap, reveals nothing new and is
//! rebuilt whenever its length disagrees or its first or last entries differ from the heap's.
//! The heap is always written first: a crash in between leaves the cache short or with a
//! zeroed tail (both rebuilt), or stale for an overwritten block, which only costs one failed
//! AEAD attempt.

use crate::format::*;
use std::collections::BTreeSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

/// How many of the last blocks [Heap::read_nonces] checks against the cache on unlock: more
/// than one commit writes, at a cost of one small read each.
const TAIL_CHECK: u32 = 64;

pub struct Heap {
    path: PathBuf,
    cache: PathBuf,
    /// How many copies of the file have left through [Heap::copy_to]: a block written before
    /// the latest copy may exist elsewhere (spec §8.2).
    copies: AtomicU64,
}

fn sibling(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.file_name().unwrap_or_default().to_os_string();
    name.push(suffix);
    path.with_file_name(name)
}

impl Heap {
    pub fn new(path: impl Into<PathBuf>) -> Heap {
        let path = path.into();
        Heap { cache: sibling(&path, ".nonces"), path, copies: AtomicU64::new(0) }
    }

    pub fn exists(&self) -> bool {
        fs::metadata(&self.path).map(|m| m.len() >= BLOCK_SIZE as u64).unwrap_or(false)
    }

    pub fn create(&self, salt_block: &[u8]) -> io::Result<()> {
        assert_eq!(salt_block.len(), BLOCK_SIZE);
        let _ = fs::remove_file(&self.cache);
        let tmp = sibling(&self.path, ".tmp");
        let mut f = File::create(&tmp)?;
        f.write_all(salt_block)?;
        f.sync_all()?;
        drop(f);
        fs::rename(&tmp, &self.path)
    }

    /// Drops a torn trailing block left by an interrupted append.
    pub fn repair_tail(&self) -> io::Result<()> {
        let len = fs::metadata(&self.path)?.len();
        let whole = len - len % BLOCK_SIZE as u64;
        if whole != len {
            OpenOptions::new().write(true).open(&self.path)?.set_len(whole)?;
            let _ = fs::remove_file(&self.cache);
        }
        Ok(())
    }

    pub fn block_count(&self) -> io::Result<u32> {
        Ok((fs::metadata(&self.path)?.len() / BLOCK_SIZE as u64).saturating_sub(1) as u32)
    }

    pub fn read_salt(&self) -> io::Result<[u8; SALT_LEN]> {
        let mut salt = [0u8; SALT_LEN];
        File::open(&self.path)?.read_exact(&mut salt)?;
        Ok(salt)
    }

    pub fn read_nonces(&self) -> io::Result<Vec<Nonce>> {
        let n = self.block_count()?;
        if self.cache_valid(n) {
            let bytes = fs::read(&self.cache)?;
            if bytes.len() == n as usize * NONCE_LEN && self.tail_matches(&bytes, n)? {
                return Ok(bytes.chunks_exact(NONCE_LEN).map(|c| c.try_into().unwrap()).collect());
            }
        }
        self.rebuild_cache(n)?;
        let bytes = fs::read(&self.cache)?;
        Ok(bytes.chunks_exact(NONCE_LEN).map(|c| c.try_into().unwrap()).collect())
    }

    /// The cache's first entry and its last [TAIL_CHECK] entries equal the heap's. The cache
    /// is appended without an fsync of its own: after a power cut it can have the right
    /// length and a tail of zeros, and blocks it misnames are never decrypted. A heap
    /// swapped under a cache of the same length is caught here too, mostly.
    fn tail_matches(&self, cache: &[u8], n: u32) -> io::Result<bool> {
        let mut f = File::open(&self.path)?;
        let mut nonce = [0u8; NONCE_LEN];
        let from = n.saturating_sub(TAIL_CHECK);
        for i in (0..n.min(1)).chain(from.max(1)..n) {
            f.seek(SeekFrom::Start(Self::offset(i)))?;
            f.read_exact(&mut nonce)?;
            let at = i as usize * NONCE_LEN;
            if cache[at..at + NONCE_LEN] != nonce {
                return Ok(false);
            }
        }
        Ok(true)
    }

    pub fn read_block(&self, i: u32) -> io::Result<Vec<u8>> {
        let mut f = File::open(&self.path)?;
        Self::read_at(&mut f, i)
    }

    pub fn read_blocks(&self, indices: &[u32], mut consumer: impl FnMut(u32, Vec<u8>)) -> io::Result<()> {
        let mut sorted = indices.to_vec();
        sorted.sort_unstable();
        let mut f = File::open(&self.path)?;
        for i in sorted {
            consumer(i, Self::read_at(&mut f, i)?);
        }
        Ok(())
    }

    /// Appends and fsyncs; returns the index of the first appended block.
    pub fn append(&self, blocks: &[Vec<u8>]) -> io::Result<u32> {
        let base = self.block_count()?;
        let cache_was_valid = self.cache_valid(base);
        let mut f = OpenOptions::new().append(true).open(&self.path)?;
        for b in blocks {
            assert_eq!(b.len(), BLOCK_SIZE);
            f.write_all(b)?;
        }
        f.sync_all()?;
        if cache_was_valid {
            let mut c = OpenOptions::new().append(true).open(&self.cache)?;
            for b in blocks {
                c.write_all(&b[..NONCE_LEN])?;
            }
        }
        Ok(base)
    }

    /// In-place overwrite, used only for purge and shredding (spec §8.2, §10).
    pub fn overwrite(&self, writes: &[(u32, Vec<u8>)]) -> io::Result<()> {
        if writes.is_empty() {
            return Ok(());
        }
        let n = self.block_count()?;
        // A cache that kept an overwritten block's old nonce would show, from one copy of the
        // two files, that a block was rewritten in place. So the cache goes before the heap is
        // touched and comes back whole, synced, after: a crash in between leaves no cache
        // (rebuilt from the heap), never a stale one.
        let mut cache = if self.cache_valid(n) { Some(fs::read(&self.cache)?) } else { None };
        if fs::remove_file(&self.cache).is_ok() {
            self.sync_dir()?;
        }
        let mut f = OpenOptions::new().write(true).open(&self.path)?;
        for (i, b) in writes {
            assert!(b.len() == BLOCK_SIZE && *i < n);
            f.seek(SeekFrom::Start(Self::offset(*i)))?;
            f.write_all(b)?;
        }
        f.sync_all()?;
        if let Some(c) = cache.as_mut() {
            for (i, b) in writes {
                let at = *i as usize * NONCE_LEN;
                c[at..at + NONCE_LEN].copy_from_slice(&b[..NONCE_LEN]);
            }
            self.write_cache(c)?;
        }
        Ok(())
    }

    /// Rewrites the heap without the blocks in [remove] (spec §8.3). Returns, for every old
    /// index, its new index or None if it was removed.
    pub fn compact(&self, remove: &BTreeSet<u32>) -> io::Result<Vec<Option<u32>>> {
        let n = self.block_count()?;
        let tmp = sibling(&self.path, ".tmp");
        let mut mapping = Vec::with_capacity(n as usize);
        let mut nonces = Vec::with_capacity(n as usize * NONCE_LEN);
        {
            let mut src = BufReader::with_capacity(1 << 16, File::open(&self.path)?);
            let mut dst = BufWriter::with_capacity(1 << 16, File::create(&tmp)?);
            let mut block = vec![0u8; BLOCK_SIZE];
            src.read_exact(&mut block)?;
            dst.write_all(&block)?;
            let mut next = 0u32;
            for i in 0..n {
                src.read_exact(&mut block)?;
                if remove.contains(&i) {
                    mapping.push(None);
                } else {
                    dst.write_all(&block)?;
                    nonces.extend_from_slice(&block[..NONCE_LEN]);
                    mapping.push(Some(next));
                    next += 1;
                }
            }
            dst.into_inner().map_err(|e| e.into_error())?.sync_all()?;
        }
        let _ = fs::remove_file(&self.cache);
        fs::rename(&tmp, &self.path)?;
        self.write_cache(&nonces)?;
        Ok(mapping)
    }

    /// A consistent copy of the heap (the caller holds the container lock).
    pub fn copy_to(&self, dest: &Path) -> io::Result<()> {
        self.copies.fetch_add(1, Ordering::SeqCst);
        fs::copy(&self.path, dest)?;
        OpenOptions::new().write(true).open(dest)?.sync_all()
    }

    /// Atomically replaces the heap with the file at `source`; the nonce cache is dropped.
    pub fn replace_with(&self, source: &Path) -> io::Result<()> {
        let tmp = sibling(&self.path, ".tmp");
        fs::copy(source, &tmp)?;
        OpenOptions::new().write(true).open(&tmp)?.sync_all()?;
        let _ = fs::remove_file(&self.cache);
        fs::rename(&tmp, &self.path)
    }

    pub fn copies(&self) -> u64 {
        self.copies.load(Ordering::SeqCst)
    }

    fn cache_valid(&self, n: u32) -> bool {
        fs::metadata(&self.cache).map(|m| m.len() == n as u64 * NONCE_LEN as u64).unwrap_or(false)
    }

    fn rebuild_cache(&self, n: u32) -> io::Result<()> {
        let mut src = BufReader::with_capacity(1 << 16, File::open(&self.path)?);
        let mut out = Vec::with_capacity(n as usize * NONCE_LEN);
        let mut block = vec![0u8; BLOCK_SIZE];
        src.read_exact(&mut block)?;
        for _ in 0..n {
            src.read_exact(&mut block)?;
            out.extend_from_slice(&block[..NONCE_LEN]);
        }
        self.write_cache(&out)
    }

    /// Makes a removal or rename in the heap's folder durable before what follows.
    fn sync_dir(&self) -> io::Result<()> {
        #[cfg(unix)]
        if let Some(dir) = self.path.parent().filter(|d| !d.as_os_str().is_empty()) {
            File::open(dir)?.sync_all()?;
        }
        Ok(())
    }

    /// Replaces the cache atomically, its bytes on disk before the rename.
    fn write_cache(&self, bytes: &[u8]) -> io::Result<()> {
        let tmp = sibling(&self.cache, ".tmp");
        let mut f = File::create(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        drop(f);
        fs::rename(&tmp, &self.cache)
    }

    fn read_at(f: &mut File, i: u32) -> io::Result<Vec<u8>> {
        f.seek(SeekFrom::Start(Self::offset(i)))?;
        let mut b = vec![0u8; BLOCK_SIZE];
        f.read_exact(&mut b)?;
        Ok(b)
    }

    fn offset(i: u32) -> u64 {
        (i as u64 + 1) * BLOCK_SIZE as u64
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::random_bytes;

    fn blocks(n: usize) -> Vec<Vec<u8>> {
        (0..n).map(|_| random_bytes(BLOCK_SIZE)).collect()
    }

    fn scanned(h: &Heap) -> Vec<Nonce> {
        (0..h.block_count().unwrap()).map(|i| h.read_block(i).unwrap()[..NONCE_LEN].try_into().unwrap()).collect()
    }

    #[test]
    fn cache_follows_writes_and_is_rebuilt() {
        let dir = tempfile::tempdir().unwrap();
        let h = Heap::new(dir.path().join("data.bin"));
        h.create(&random_bytes(BLOCK_SIZE)).unwrap();
        h.append(&blocks(5)).unwrap();
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
        h.append(&blocks(3)).unwrap();
        h.overwrite(&[(1, random_bytes(BLOCK_SIZE)), (6, random_bytes(BLOCK_SIZE))]).unwrap();
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));

        fs::remove_file(dir.path().join("data.bin.nonces")).unwrap();
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
    }

    #[test]
    fn overwrite_never_leaves_a_stale_cache() {
        let dir = tempfile::tempdir().unwrap();
        let h = Heap::new(dir.path().join("data.bin"));
        h.create(&random_bytes(BLOCK_SIZE)).unwrap();
        h.append(&blocks(4)).unwrap();
        h.read_nonces().unwrap();
        h.overwrite(&[(2, random_bytes(BLOCK_SIZE))]).unwrap();
        // The cache on disk, read without going through read_nonces, matches the heap.
        let raw = fs::read(dir.path().join("data.bin.nonces")).unwrap();
        let cached: Vec<Nonce> = raw.chunks_exact(NONCE_LEN).map(|c| c.try_into().unwrap()).collect();
        assert_eq!(cached, scanned(&h));
        assert!(!dir.path().join("data.bin.nonces.tmp").exists());
    }

    #[test]
    fn a_cache_with_a_zeroed_or_foreign_tail_is_rebuilt() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("data.bin");
        let cache = dir.path().join("data.bin.nonces");
        let h = Heap::new(&path);
        h.create(&random_bytes(BLOCK_SIZE)).unwrap();
        h.append(&blocks(200)).unwrap();
        h.read_nonces().unwrap();
        // A power cut after the append: the right length, the last entries zeros.
        let mut raw = fs::read(&cache).unwrap();
        let len = raw.len();
        raw[len - 3 * NONCE_LEN..].fill(0);
        fs::write(&cache, &raw).unwrap();
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
        // The first entry wrong (a heap swapped under the cache).
        let mut raw = fs::read(&cache).unwrap();
        raw[0] ^= 1;
        fs::write(&cache, &raw).unwrap();
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
        assert_eq!(fs::read(&cache).unwrap()[0], scanned(&h)[0][0], "rebuilt on disk too");
    }

    #[test]
    fn compact_removes_and_maps() {
        let dir = tempfile::tempdir().unwrap();
        let h = Heap::new(dir.path().join("data.bin"));
        h.create(&random_bytes(BLOCK_SIZE)).unwrap();
        let b = blocks(5);
        h.append(&b).unwrap();
        let map = h.compact(&[1, 3].into()).unwrap();
        assert_eq!(map, vec![Some(0), None, Some(1), None, Some(2)]);
        assert_eq!(h.block_count().unwrap(), 3);
        assert_eq!(h.read_block(2).unwrap(), b[4]);
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
    }

    #[test]
    fn torn_tail_is_repaired() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("data.bin");
        let h = Heap::new(&path);
        h.create(&random_bytes(BLOCK_SIZE)).unwrap();
        h.append(&blocks(2)).unwrap();
        OpenOptions::new().append(true).open(&path).unwrap().write_all(&[0; 10]).unwrap();
        h.repair_tail().unwrap();
        assert_eq!(fs::metadata(&path).unwrap().len() % BLOCK_SIZE as u64, 0);
        assert_eq!(h.read_nonces().unwrap(), scanned(&h));
    }
}
