//! Key hierarchy (spec §3.1–3.4): password keys, vault subkeys, locators, block sealing.

use crate::crypto::{self, Key};
use crate::format::*;
use unicode_normalization::UnicodeNormalization;
use zeroize::{Zeroize, Zeroizing};

pub struct PasswordKeys {
    pub loc: Key,
    pub wrap: Key,
}

impl PasswordKeys {
    /// `keyfile` is the key file's digest ([keyfile_digest]): with one, P becomes
    /// BLAKE2b(key = P, CTX_KF ‖ digest) before the subkeys are taken (spec §3.1). Still one
    /// Argon2id run, and nothing in the file says whether a vault needs a key file.
    pub fn derive(password: &str, keyfile: Option<&[u8; 32]>, salt: &[u8]) -> Result<PasswordKeys, argon2::Error> {
        let mut pw: String = password.nfc().collect();
        let p = crypto::argon2id(pw.as_bytes(), salt);
        pw.zeroize();
        let p = p?;
        let p = match keyfile {
            Some(d) => crypto::keyed_hash32_of(&p, &[CTX_KF, d]),
            None => p,
        };
        Ok(PasswordKeys { loc: crypto::kdf(&p, 1, CTX_PW), wrap: crypto::kdf(&p, 2, CTX_PW) })
    }
}

/// The digest of a key file: BLAKE2b-256 of its first [KEYFILE_HEAD] bytes (spec §3.1).
pub fn keyfile_digest(file_head: &[u8]) -> [u8; 32] {
    crypto::hash32(&file_head[..file_head.len().min(KEYFILE_HEAD)])
}

impl PasswordKeys {
    /// For tests and tools that need no key file.
    pub fn of(password: &str, salt: &[u8]) -> Result<PasswordKeys, argon2::Error> {
        PasswordKeys::derive(password, None, salt)
    }
}

pub struct VaultKeys {
    pub enc: Key,
    pub meta_loc: Key,
    pub blob_loc: Key,
    pub pad_loc: Key,
    pub blob_nonce: Key,
}

impl VaultKeys {
    pub fn derive(v: &Key) -> VaultKeys {
        VaultKeys {
            enc: crypto::kdf(v, 1, CTX_VK),
            meta_loc: crypto::kdf(v, 2, CTX_VK),
            blob_loc: crypto::kdf(v, 3, CTX_VK),
            pad_loc: crypto::kdf(v, 4, CTX_VK),
            blob_nonce: crypto::kdf(v, 5, CTX_VK),
        }
    }

    pub fn own_locators(&self) -> [&Key; 3] {
        [&self.meta_loc, &self.blob_loc, &self.pad_loc]
    }
}

/// nonce = r ‖ BLAKE2b(key, r)[0..8] (spec §3.3).
pub mod locator {
    use super::*;

    pub fn of(key: &Key, r: &[u8]) -> [u8; LOC_LEN] {
        let h = crypto::keyed_hash16(key, r);
        let mut out = [0u8; LOC_LEN];
        out.copy_from_slice(&h[..LOC_LEN]);
        out
    }

    pub fn nonce(key: &Key) -> Nonce {
        let mut n = [0u8; NONCE_LEN];
        n[..R_LEN].copy_from_slice(&crypto::random_bytes(R_LEN));
        let loc = of(key, &n[..R_LEN]);
        n[R_LEN..].copy_from_slice(&loc);
        n
    }

    pub fn matches(key: &Key, nonce: &[u8]) -> bool {
        let expected = of(key, &nonce[..R_LEN]);
        expected.iter().zip(&nonce[R_LEN..NONCE_LEN]).fold(0u8, |d, (a, b)| d | (a ^ b)) == 0
    }
}

/// Block-level sealing with the container salt in AAD (spec §3.4).
pub struct BlockCipher {
    ad: Vec<u8>,
}

impl BlockCipher {
    pub fn new(salt: &[u8]) -> BlockCipher {
        BlockCipher { ad: [AAD_PREFIX, salt].concat() }
    }

    /// `plaintext` is zeroed by the caller's Zeroizing wrapper; frames can carry key bytes.
    pub fn seal(&self, key: &Key, nonce: &Nonce, plaintext: &[u8]) -> Vec<u8> {
        assert_eq!(plaintext.len(), PT_LEN);
        let ct = crypto::seal(key, nonce, plaintext, &self.ad);
        let mut block = Vec::with_capacity(BLOCK_SIZE);
        block.extend_from_slice(nonce);
        block.extend_from_slice(&ct);
        block
    }

    pub fn open(&self, key: &Key, block: &[u8]) -> Option<Zeroizing<Vec<u8>>> {
        let nonce: &Nonce = block[..NONCE_LEN].try_into().ok()?;
        crypto::open(key, nonce, &block[NONCE_LEN..], &self.ad).filter(|pt| pt.len() == PT_LEN)
    }

    pub fn chaff(&self) -> Vec<u8> {
        crypto::random_bytes(BLOCK_SIZE)
    }

    /// What purge leaves of an own block (spec §8.2): a PAD (§6.5) that keeps the random part
    /// of the old nonce. A merge counts it as the old block, already here, and never brings
    /// that back; the vault finds its erased blocks by locator, without reading them; and to
    /// anyone without the key it looks like [BlockCipher::shredded]: the same 16 bytes, the
    /// rest new. Not an AEAD seal under the old nonce: a second plaintext under one nonce and
    /// key would give the first away.
    pub fn erased(&self, pad_loc: &Key, nonce: &Nonce) -> Vec<u8> {
        let r = &nonce[..R_LEN];
        let mut b = Vec::with_capacity(BLOCK_SIZE);
        b.extend_from_slice(r);
        b.extend_from_slice(&locator::of(pad_loc, r));
        b.extend_from_slice(&crypto::random_bytes(BLOCK_SIZE - NONCE_LEN));
        b
    }
    /// What shredding another vault leaves (spec §8.2, §10.1): the random part of the nonce
    /// stays, so a merge counts the block as already here, while the locator and the body are
    /// new random bytes, so the destroyed vault's keys find nothing.
    pub fn shredded(&self, nonce: &Nonce) -> Vec<u8> {
        let mut b = nonce[..R_LEN].to_vec();
        b.extend_from_slice(&crypto::random_bytes(BLOCK_SIZE - R_LEN));
        b
    }

    /// Own placeholder left behind by purge before 0.4.0 (spec §6.5).
    pub fn pad(&self, pad_loc: &Key) -> Vec<u8> {
        let mut b = locator::nonce(pad_loc).to_vec();
        b.extend_from_slice(&crypto::random_bytes(BLOCK_SIZE - NONCE_LEN));
        b
    }
}
