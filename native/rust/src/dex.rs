//! Parser header DEX — Rustify T1.
//!
//! T1 hanya membaca **header** dan ukuran tiap id-table dari berkas `.dex`.
//! Tidak ada pembacaan bytecode/instruction (code item) — batasan ini
//! didokumentasikan di `README.md` bagian Rustify T1.
//!
//! Layout header (little-endian, lihat format DEX 035/037/038/039):
//!
//! | Offset | Field |
//! |---|---|
//! | `0x00` | magic `dex\n` + versi 3 digit + NUL |
//! | `0x08` | checksum (u32) + `0x0c` signature (20 byte) |
//! | `0x20` | `file_size` |
//! | `0x24` | `header_size` |
//! | `0x28` | `endian_tag` (harus `0x12345678`) |
//! | `0x34` | `map_off` |
//! | `0x38` | `string_ids_size` / `0x3c` `string_ids_off` |
//! | `0x40` | `type_ids_size` / `0x44` `type_ids_off` |
//! | `0x48` | `proto_ids_size` / `0x4c` `proto_ids_off` |
//! | `0x50` | `field_ids_size` / `0x54` `field_ids_off` |
//! | `0x58` | `method_ids_size` / `0x5c` `method_ids_off` |
//! | `0x60` | `class_defs_size` / `0x64` `class_defs_off` |
//! | `0x68` | `data_size` / `0x6c` `data_off` |

/// Panjang minimum header DEX standar (`0x70`).
pub const DEX_HEADER_BYTES: usize = 0x70;

/// Header DEX yang terbaca di T1 (ukuran tabel + offset tabel; isi tabel
/// di-paring ringan di `apk_analyzer.rs`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DexHeader {
    pub version: String,
    pub file_size: u32,
    pub header_size: u32,
    pub string_ids_size: u32,
    pub string_ids_off: u32,
    pub type_ids_size: u32,
    pub type_ids_off: u32,
    pub proto_ids_size: u32,
    pub proto_ids_off: u32,
    pub field_ids_size: u32,
    pub field_ids_off: u32,
    pub method_ids_size: u32,
    pub method_ids_off: u32,
    pub class_defs_size: u32,
    pub class_defs_off: u32,
}

/// Gagal memvalidasi header DEX.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DexHeaderError {
    /// Berkas lebih pendek dari `0x70` byte.
    TooShort,
    /// Empat byte awal bukan `dex\n`.
    BadMagic,
    /// Digit versi tidak dikenal (bukan 035–039).
    BadVersion,
    /// `endian_tag` bukan little-endian standar `0x12345678`.
    BadEndian,
}

impl std::fmt::Display for DexHeaderError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let msg = match self {
            DexHeaderError::TooShort => "header DEX terlalu pendek (< 0x70 byte)",
            DexHeaderError::BadMagic => "magic bukan `dex\\n`",
            DexHeaderError::BadVersion => "versi DEX tidak dikenal (harus 035–039)",
            DexHeaderError::BadEndian => "endian_tag bukan little-endian 0x12345678",
        };
        write!(f, "{msg}")
    }
}

impl std::error::Error for DexHeaderError {}

fn u32_le(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

/// Parse header DEX dari byte entry `classes*.dex`.
///
/// Mengembalikan error (bukan panic) kalau byte rusak/pendek — pemanggil
/// (JNI `catch_unwind`) tetap menampilkan JSON error terstruktur.
pub fn parse_dex_header(bytes: &[u8]) -> Result<DexHeader, DexHeaderError> {
    if bytes.len() < DEX_HEADER_BYTES {
        return Err(DexHeaderError::TooShort);
    }
    if &bytes[0..4] != b"dex\n" {
        return Err(DexHeaderError::BadMagic);
    }
    let version = match &bytes[4..8] {
        [b'0', b'3', b'5', 0] | [b'0', b'3', b'6', 0] | [b'0', b'3', b'7', 0]
        | [b'0', b'3', b'8', 0] | [b'0', b'3', b'9', 0] => {
            String::from_utf8_lossy(&bytes[4..7]).into_owned()
        }
        _ => return Err(DexHeaderError::BadVersion),
    };

    if u32_le(bytes, 0x28) != 0x1234_5678 {
        return Err(DexHeaderError::BadEndian);
    }

    Ok(DexHeader {
        version,
        file_size: u32_le(bytes, 0x20),
        header_size: u32_le(bytes, 0x24),
        string_ids_size: u32_le(bytes, 0x38),
        string_ids_off: u32_le(bytes, 0x3c),
        type_ids_size: u32_le(bytes, 0x40),
        type_ids_off: u32_le(bytes, 0x44),
        proto_ids_size: u32_le(bytes, 0x48),
        proto_ids_off: u32_le(bytes, 0x4c),
        field_ids_size: u32_le(bytes, 0x50),
        field_ids_off: u32_le(bytes, 0x54),
        method_ids_size: u32_le(bytes, 0x58),
        method_ids_off: u32_le(bytes, 0x5c),
        class_defs_size: u32_le(bytes, 0x60),
        class_defs_off: u32_le(bytes, 0x64),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put32(buf: &mut [u8], offset: usize, value: u32) {
        buf[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
    }

    /// Header DEX dengan layout offset **sesuai format resmi** (bukan sekadar
    /// cocok dengan parser): file_size 0x20, header_size 0x24, endian_tag 0x28.
    fn valid_header_bytes(class_defs: u32, method_ids: u32) -> Vec<u8> {
        let mut buf = vec![0u8; DEX_HEADER_BYTES];
        buf[0..4].copy_from_slice(b"dex\n");
        buf[4..7].copy_from_slice(b"035");
        buf[7] = 0;
        put32(&mut buf, 0x20, DEX_HEADER_BYTES as u32);
        put32(&mut buf, 0x24, DEX_HEADER_BYTES as u32);
        put32(&mut buf, 0x28, 0x1234_5678);
        put32(&mut buf, 0x58, method_ids);
        put32(&mut buf, 0x60, class_defs);
        buf
    }

    #[test]
    fn parses_known_header_fields() {
        let bytes = valid_header_bytes(7, 120);
        let header = parse_dex_header(&bytes).expect("header valid harus terbaca");
        assert_eq!(header.version, "035");
        assert_eq!(header.header_size, DEX_HEADER_BYTES as u32);
        assert_eq!(header.class_defs_size, 7);
        assert_eq!(header.method_ids_size, 120);
    }

    #[test]
    fn rejects_truncated_buffer() {
        let bytes = valid_header_bytes(1, 1);
        let err = parse_dex_header(&bytes[..0x30]).expect_err("potong < 0x70 harus error");
        assert_eq!(err, DexHeaderError::TooShort);
    }

    #[test]
    fn rejects_bad_magic() {
        let mut bytes = valid_header_bytes(1, 1);
        bytes[0..4].copy_from_slice(b"PK\x03\x04");
        let err = parse_dex_header(&bytes).expect_err("magic rusak harus error");
        assert_eq!(err, DexHeaderError::BadMagic);
    }

    #[test]
    fn rejects_bad_endian_tag() {
        let mut bytes = valid_header_bytes(1, 1);
        put32(&mut bytes, 0x28, 0x7856_3412);
        let err = parse_dex_header(&bytes).expect_err("endian salah harus error");
        assert_eq!(err, DexHeaderError::BadEndian);
    }

    #[test]
    fn rejects_unknown_version() {
        let mut bytes = valid_header_bytes(1, 1);
        bytes[4..8].copy_from_slice(b"999\0");
        let err = parse_dex_header(&bytes).expect_err("versi tak dikenal harus error");
        assert_eq!(err, DexHeaderError::BadVersion);
    }
}
