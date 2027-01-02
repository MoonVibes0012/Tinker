//! Rev G.2 — **Mode C "Dex Patch"** (Android 8–8.1, API 26–27).
//!
//! Patch bytecode `method_return` langsung di `classes*.dex` target supaya
//! membaca nilai toggle dari provider Modbridge (`SharedPreferences`
//! `tinker_hook_config`, sama dengan `InjectedModbridgeProvider`) secara
//! real-time — tanpa LSPatch, tanpa ART hook native.
//!
//! Cara kerja singkat:
//! 1. Parse DEX (header, id tables, map_list, class_data, code_item).
//! 2. Cari class + method (nama + tipe return) yang cocok dengan rule.
//! 3. Ganti isi `code_item` method yang dipatch dengan urutan instruksi:
//!    `const-string v0, "<ruleId>"` → muat default → `invoke-static
//!    {v0, vDefault}, TinkerHookRuntime.get<Type>` → `move-result` →
//!    `return`. Method abstract/native (`no_code`), punya try-catch
//!    (`has_try`), atau return type tak didukung (`unsupported_return_type`)
//!    dilewati dengan warning.
//! 4. Helper `com.tinker.modbridge.inject.TinkerHookRuntime` disediakan dex
//!    provider (bukan dex target) — dex target hanya menambah referensi
//!    `method_id` eksternal.
//! 5. Karena id table DEX wajib terurut (string_ids, type_ids, proto_ids,
//!    field_ids, method_ids), entri baru **disisipkan di posisi terurut** dan
//!    seluruh indeks lama di-remap (termasuk operand instruksi Dalvik,
//!    debug_info, annotation, encoded_array). Data section di-layout ulang
//!    (semua offset absolut diperbarui) supaya tetap lolos verifier ART.
//! 6. Recompute SHA-1 signature (bytes 12..32) + Adler32 checksum (8..12).
//!
//! Yang TIDAK didukung (dokumentasi jujur): `field_set` (skip + warning),
//! method dengan try-catch, return type selain boolean/int/long/float/String,
//! `double`, dan indeks > 65535 (dijamin tidak terjadi di APK Tinker).

use serde_json::Value;
use std::collections::HashMap;
use std::fmt;

pub const MODE_DEX_PATCH: &str = "dex_patch";

/// Nama class helper runtime (ada di dex provider `modbridge_provider.dex`).
pub const HELPER_CLASS_NAME: &str = "com.tinker.modbridge.inject.TinkerHookRuntime";
pub const HELPER_CLASS_DESC: &str = "Lcom/tinker/modbridge/inject/TinkerHookRuntime;";

pub const SKIP_NO_CODE: &str = "no_code";
pub const SKIP_HAS_TRY: &str = "has_try";
pub const SKIP_UNSUPPORTED_RETURN_TYPE: &str = "unsupported_return_type";
pub const SKIP_FIELD_SET: &str = "field_set_unsupported";
pub const SKIP_CLASS_NOT_FOUND: &str = "class_not_found";
pub const SKIP_METHOD_NOT_FOUND: &str = "method_not_found";

const ACC_NATIVE: u32 = 0x0100;
const ACC_ABSTRACT: u32 = 0x0400;
const NO_INDEX: u32 = 0xFFFF_FFFF;

// Kunci offset sintetis untuk item baru (tidak bentrok dengan offset asli).
const SYNTH_STRING_BASE: u32 = 0x8000_0000;
const SYNTH_TYPELIST_BASE: u32 = 0x9000_0000;

// Tipe map_list DEX.
const T_HEADER: u16 = 0x0000;
const T_STRING_ID: u16 = 0x0001;
const T_TYPE_ID: u16 = 0x0002;
const T_PROTO_ID: u16 = 0x0003;
const T_FIELD_ID: u16 = 0x0004;
const T_METHOD_ID: u16 = 0x0005;
const T_CLASS_DEF: u16 = 0x0006;
const T_CALL_SITE_ID: u16 = 0x0007;
const T_METHOD_HANDLE: u16 = 0x0008;
const T_MAP_LIST: u16 = 0x1000;
const T_TYPE_LIST: u16 = 0x1001;
const T_ANNOTATION_SET_REF_LIST: u16 = 0x1002;
const T_ANNOTATION_SET: u16 = 0x1003;
const T_CLASS_DATA: u16 = 0x2000;
const T_CODE_ITEM: u16 = 0x2001;
const T_STRING_DATA: u16 = 0x2002;
const T_DEBUG_INFO: u16 = 0x2003;
const T_ANNOTATION: u16 = 0x2004;
const T_ENCODED_ARRAY: u16 = 0x2005;
const T_ANNOTATIONS_DIRECTORY: u16 = 0x2006;
const T_HIDDENAPI: u16 = 0xF000;

// ── Error ────────────────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DexPatchError {
    /// Byte bukan DEX valid / rusak.
    Malformed(String),
    /// Fitur DEX belum didukung (mis. item data tak dikenal).
    Unsupported(String),
    /// Indeks baru melebihi batas operand 16-bit.
    IndexOverflow(String),
}

impl fmt::Display for DexPatchError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DexPatchError::Malformed(m) => write!(f, "DEX rusak: {m}"),
            DexPatchError::Unsupported(m) => write!(f, "DEX tidak didukung: {m}"),
            DexPatchError::IndexOverflow(m) => write!(f, "Indeks DEX overflow: {m}"),
        }
    }
}

impl std::error::Error for DexPatchError {}

fn malformed(msg: impl Into<String>) -> DexPatchError {
    DexPatchError::Malformed(msg.into())
}

fn unsupported(msg: impl Into<String>) -> DexPatchError {
    DexPatchError::Unsupported(msg.into())
}

// ── Rule & report ────────────────────────────────────────────────────────────

/// Rule yang akan dipatch (subset dari `rules.json`).
#[derive(Debug, Clone, PartialEq)]
pub struct PatchRule {
    pub id: String,
    /// `method_return` | `field_set` (field_set → skip + warning).
    pub kind: String,
    /// Nama class format titik (`com.foo.Bar`).
    pub class_name: String,
    pub member: String,
    /// `bool` | `int` | `long` | `float` | `string`.
    pub value_type: String,
    /// Nilai default (dipakai saat prefs belum berisi).
    pub value: Value,
}

/// Hasil satu rule di satu dex.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RuleOutcome {
    pub rule_id: String,
    pub patched: bool,
    pub reason: Option<String>,
    pub methods: usize,
}

/// Ringkasan patch lintas dex.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PatchReport {
    pub rules_total: usize,
    pub rules_patched: usize,
    pub rules_skipped: usize,
    pub skipped_reasons: Vec<String>,
    pub warnings: Vec<String>,
    pub patched_methods: usize,
    pub dex_patched: Vec<String>,
    /// Outcome per rule (urutan sama dengan `rules`).
    pub outcomes: Vec<RuleOutcome>,
}

/// Hasil patch satu berkas dex.
#[derive(Debug, Clone)]
pub struct DexPatchOutput {
    pub bytes: Vec<u8>,
    pub changed: bool,
    pub outcomes: Vec<RuleOutcome>,
}

fn expected_return_desc(value_type: &str) -> Option<&'static str> {
    match value_type {
        "bool" => Some("Z"),
        "int" => Some("I"),
        "long" => Some("J"),
        "float" => Some("F"),
        "string" => Some("Ljava/lang/String;"),
        _ => None,
    }
}

fn class_descriptor(name: &str) -> String {
    format!("L{};", name.replace('.', "/"))
}

// ── Helper bytes / LEB128 ────────────────────────────────────────────────────

fn u16_at(data: &[u8], off: usize) -> Result<u16, DexPatchError> {
    data.get(off..off + 2)
        .map(|b| u16::from_le_bytes([b[0], b[1]]))
        .ok_or_else(|| malformed(format!("baca u16 di luar batas (offset {off})")))
}

fn u32_at(data: &[u8], off: usize) -> Result<u32, DexPatchError> {
    data.get(off..off + 4)
        .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
        .ok_or_else(|| malformed(format!("baca u32 di luar batas (offset {off})")))
}

fn put_u16(out: &mut Vec<u8>, v: u16) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn read_uleb(data: &[u8], pos: &mut usize) -> Result<u32, DexPatchError> {
    let mut result: u32 = 0;
    let mut shift = 0u32;
    for _ in 0..5 {
        let b = *data.get(*pos).ok_or_else(|| malformed("uleb128 terpotong"))?;
        *pos += 1;
        result |= ((b & 0x7F) as u32) << shift;
        if b & 0x80 == 0 {
            return Ok(result);
        }
        shift += 7;
    }
    Err(malformed("uleb128 lebih dari 5 byte"))
}

fn skip_uleb(data: &[u8], pos: &mut usize) -> Result<(), DexPatchError> {
    read_uleb(data, pos).map(|_| ())
}

fn read_sleb(data: &[u8], pos: &mut usize) -> Result<i32, DexPatchError> {
    let mut result: i32 = 0;
    let mut shift = 0u32;
    let mut b;
    loop {
        b = *data.get(*pos).ok_or_else(|| malformed("sleb128 terpotong"))?;
        *pos += 1;
        result |= ((b & 0x7F) as i32) << shift.min(24);
        shift += 7;
        if b & 0x80 == 0 || shift >= 35 {
            break;
        }
    }
    if shift < 32 && (b & 0x40) != 0 {
        result |= !0i32 << shift;
    }
    Ok(result)
}

fn write_uleb(out: &mut Vec<u8>, mut v: u32) {
    loop {
        let mut b = (v & 0x7F) as u8;
        v >>= 7;
        if v != 0 {
            b |= 0x80;
        }
        out.push(b);
        if v == 0 {
            break;
        }
    }
}

fn align_up(v: usize, a: usize) -> usize {
    if a <= 1 {
        v
    } else {
        (v + a - 1) & !(a - 1)
    }
}

// ── MUTF-8 ───────────────────────────────────────────────────────────────────

/// Decode MUTF-8 (tanpa uleb panjang) menjadi unit UTF-16.
fn decode_mutf8(bytes: &[u8]) -> Result<Vec<u16>, DexPatchError> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    while i < bytes.len() {
        let b = bytes[i];
        if b == 0 {
            return Err(malformed("NUL di tengah string MUTF-8"));
        } else if b < 0x80 {
            out.push(b as u16);
            i += 1;
        } else if b & 0xE0 == 0xC0 {
            let b2 = *bytes.get(i + 1).ok_or_else(|| malformed("MUTF-8 2-byte terpotong"))?;
            if b2 & 0xC0 != 0x80 {
                return Err(malformed("MUTF-8 2-byte tidak valid"));
            }
            out.push((((b & 0x1F) as u16) << 6) | ((b2 & 0x3F) as u16));
            i += 2;
        } else if b & 0xF0 == 0xE0 {
            let b2 = *bytes.get(i + 1).ok_or_else(|| malformed("MUTF-8 3-byte terpotong"))?;
            let b3 = *bytes.get(i + 2).ok_or_else(|| malformed("MUTF-8 3-byte terpotong"))?;
            if b2 & 0xC0 != 0x80 || b3 & 0xC0 != 0x80 {
                return Err(malformed("MUTF-8 3-byte tidak valid"));
            }
            out.push((((b & 0x0F) as u16) << 12) | (((b2 & 0x3F) as u16) << 6) | ((b3 & 0x3F) as u16));
            i += 3;
        } else {
            return Err(malformed("byte MUTF-8 tidak dikenal"));
        }
    }
    Ok(out)
}

fn encode_mutf8(units: &[u16]) -> Vec<u8> {
    let mut out = Vec::with_capacity(units.len());
    for &u in units {
        if u == 0 {
            out.push(0xC0);
            out.push(0x80);
        } else if u < 0x80 {
            out.push(u as u8);
        } else if u < 0x800 {
            out.push((0xC0 | (u >> 6)) as u8);
            out.push((0x80 | (u & 0x3F)) as u8);
        } else {
            out.push((0xE0 | (u >> 12)) as u8);
            out.push((0x80 | ((u >> 6) & 0x3F)) as u8);
            out.push((0x80 | (u & 0x3F)) as u8);
        }
    }
    out
}

fn string_data_item(units: &[u16]) -> Vec<u8> {
    let mut out = Vec::new();
    write_uleb(&mut out, units.len() as u32);
    out.extend_from_slice(&encode_mutf8(units));
    out.push(0);
    out
}

fn utf16_units(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn units_eq_ascii(units: &[u16], s: &str) -> bool {
    units.len() == s.len() && units.iter().zip(s.bytes()).all(|(&u, b)| u == b as u16)
}

// ── Parse DEX mentah ─────────────────────────────────────────────────────────

#[derive(Debug, Clone)]
struct StrItem {
    units: Vec<u16>,
    /// `string_data_item` lengkap (uleb + MUTF-8 + NUL).
    raw: Vec<u8>,
    /// Offset lama di berkas (0 untuk string baru).
    off: u32,
}

#[derive(Debug, Clone, Copy)]
struct ProtoRaw {
    shorty: u32,
    ret: u32,
    params_off: u32,
}

#[derive(Debug, Clone, Copy)]
struct FieldRaw {
    class: u16,
    ty: u16,
    name: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct MethodRaw {
    class: u16,
    proto: u16,
    name: u32,
}

#[derive(Debug, Clone, Copy)]
struct ClassDefRaw {
    class_idx: u32,
    access: u32,
    superclass: u32,
    interfaces_off: u32,
    source_file: u32,
    annotations_off: u32,
    class_data_off: u32,
    static_values_off: u32,
}

#[derive(Debug, Clone, Copy)]
struct MapItemRaw {
    ty: u16,
    size: u32,
    off: u32,
}

#[derive(Debug, Clone, Default)]
struct ClassData {
    static_fields: Vec<(u32, u32)>,
    instance_fields: Vec<(u32, u32)>,
    direct_methods: Vec<EncMethod>,
    virtual_methods: Vec<EncMethod>,
}

#[derive(Debug, Clone, Copy)]
struct EncMethod {
    method_idx: u32,
    access: u32,
    code_off: u32,
}

struct DexRaw<'a> {
    data: &'a [u8],
    magic: [u8; 8],
    strings: Vec<StrItem>,
    types: Vec<u32>,
    protos: Vec<ProtoRaw>,
    fields: Vec<FieldRaw>,
    methods: Vec<MethodRaw>,
    class_defs: Vec<ClassDefRaw>,
    map: Vec<MapItemRaw>,
}

impl<'a> DexRaw<'a> {
    fn parse(data: &'a [u8]) -> Result<DexRaw<'a>, DexPatchError> {
        if data.len() < 0x70 {
            return Err(malformed("berkas lebih pendek dari header DEX (0x70)"));
        }
        if &data[0..4] != b"dex\n" || data[7] != 0 {
            return Err(malformed("magic bukan dex\\nNNN\\0"));
        }
        let ver = &data[4..7];
        if !(ver[0] == b'0' && ver[1] == b'3' && (b'5'..=b'9').contains(&ver[2])) {
            return Err(malformed(format!("versi DEX tidak dikenal: {:?}", String::from_utf8_lossy(ver))));
        }
        if u32_at(data, 0x28)? != 0x1234_5678 {
            return Err(malformed("endian_tag bukan 0x12345678"));
        }
        let file_size = u32_at(data, 0x20)? as usize;
        if file_size != data.len() {
            return Err(malformed(format!("file_size header {file_size} != ukuran berkas {}", data.len())));
        }
        if u32_at(data, 0x24)? != 0x70 {
            return Err(malformed("header_size bukan 0x70"));
        }
        let mut magic = [0u8; 8];
        magic.copy_from_slice(&data[0..8]);

        let s_n = u32_at(data, 0x38)? as usize;
        let s_off = u32_at(data, 0x3C)? as usize;
        let t_n = u32_at(data, 0x40)? as usize;
        let t_off = u32_at(data, 0x44)? as usize;
        let p_n = u32_at(data, 0x48)? as usize;
        let p_off = u32_at(data, 0x4C)? as usize;
        let f_n = u32_at(data, 0x50)? as usize;
        let f_off = u32_at(data, 0x54)? as usize;
        let m_n = u32_at(data, 0x58)? as usize;
        let m_off = u32_at(data, 0x5C)? as usize;
        let c_n = u32_at(data, 0x60)? as usize;
        let c_off = u32_at(data, 0x64)? as usize;

        let mut strings = Vec::with_capacity(s_n);
        for i in 0..s_n {
            let off = u32_at(data, s_off + i * 4)? as usize;
            let mut pos = off;
            let utf16_len = read_uleb(data, &mut pos)? as usize;
            let start = pos;
            while *data.get(pos).ok_or_else(|| malformed("string_data tanpa NUL"))? != 0 {
                pos += 1;
            }
            let units = decode_mutf8(&data[start..pos])?;
            if units.len() != utf16_len {
                return Err(malformed(format!("utf16_size string #{i} tidak cocok")));
            }
            strings.push(StrItem { units, raw: data[off..=pos].to_vec(), off: off as u32 });
        }

        let mut types = Vec::with_capacity(t_n);
        for i in 0..t_n {
            types.push(u32_at(data, t_off + i * 4)?);
        }
        let mut protos = Vec::with_capacity(p_n);
        for i in 0..p_n {
            let o = p_off + i * 12;
            protos.push(ProtoRaw {
                shorty: u32_at(data, o)?,
                ret: u32_at(data, o + 4)?,
                params_off: u32_at(data, o + 8)?,
            });
        }
        let mut fields = Vec::with_capacity(f_n);
        for i in 0..f_n {
            let o = f_off + i * 8;
            fields.push(FieldRaw { class: u16_at(data, o)?, ty: u16_at(data, o + 2)?, name: u32_at(data, o + 4)? });
        }
        let mut methods = Vec::with_capacity(m_n);
        for i in 0..m_n {
            let o = m_off + i * 8;
            methods.push(MethodRaw { class: u16_at(data, o)?, proto: u16_at(data, o + 2)?, name: u32_at(data, o + 4)? });
        }
        let mut class_defs = Vec::with_capacity(c_n);
        for i in 0..c_n {
            let o = c_off + i * 32;
            class_defs.push(ClassDefRaw {
                class_idx: u32_at(data, o)?,
                access: u32_at(data, o + 4)?,
                superclass: u32_at(data, o + 8)?,
                interfaces_off: u32_at(data, o + 12)?,
                source_file: u32_at(data, o + 16)?,
                annotations_off: u32_at(data, o + 20)?,
                class_data_off: u32_at(data, o + 24)?,
                static_values_off: u32_at(data, o + 28)?,
            });
        }

        let map_off = u32_at(data, 0x34)? as usize;
        let map_n = u32_at(data, map_off)? as usize;
        let mut map = Vec::with_capacity(map_n);
        for i in 0..map_n {
            let o = map_off + 4 + i * 12;
            map.push(MapItemRaw { ty: u16_at(data, o)?, size: u32_at(data, o + 4)?, off: u32_at(data, o + 8)? });
        }
        Ok(DexRaw { data, magic, strings, types, protos, fields, methods, class_defs, map })
    }

    fn type_desc(&self, type_idx: u32) -> Option<&[u16]> {
        let str_idx = *self.types.get(type_idx as usize)?;
        self.strings.get(str_idx as usize).map(|s| s.units.as_slice())
    }

    fn type_desc_is(&self, type_idx: u32, desc: &str) -> bool {
        self.type_desc(type_idx).map(|u| units_eq_ascii(u, desc)).unwrap_or(false)
    }

    fn method_name_is(&self, method_idx: u32, name: &str) -> bool {
        self.methods
            .get(method_idx as usize)
            .and_then(|m| self.strings.get(m.name as usize))
            .map(|s| units_eq_ascii(&s.units, name))
            .unwrap_or(false)
    }

    fn read_type_list(&self, off: u32) -> Result<Vec<u32>, DexPatchError> {
        if off == 0 {
            return Ok(Vec::new());
        }
        let o = off as usize;
        let n = u32_at(self.data, o)? as usize;
        let mut out = Vec::with_capacity(n);
        for i in 0..n {
            out.push(u16_at(self.data, o + 4 + i * 2)? as u32);
        }
        Ok(out)
    }

    fn parse_class_data_at(&self, off: u32) -> Result<ClassData, DexPatchError> {
        let data = self.data;
        let mut pos = off as usize;
        let sf = read_uleb(data, &mut pos)? as usize;
        let inf = read_uleb(data, &mut pos)? as usize;
        let dm = read_uleb(data, &mut pos)? as usize;
        let vm = read_uleb(data, &mut pos)? as usize;
        let mut cd = ClassData::default();
        // encoded_field: diff diakumulasi terpisah untuk static_fields lalu
        // instance_fields (masing-masing mulai dari 0). Rev G.2.1 fix:
        // sebelumnya static+instance digabung dalam satu akumulator → index
        // field instance bergeser melewati ukuran field_ids (field index ... di luar tabel).
        let mut all_fields: Vec<(u32, u32)> = Vec::with_capacity(sf + inf);
        for _ in 0..(sf + inf) {
            let diff = read_uleb(data, &mut pos)?;
            let access = read_uleb(data, &mut pos)?;
            all_fields.push((diff, access));
        }
        for _ in 0..dm {
            let diff = read_uleb(data, &mut pos)?;
            let access = read_uleb(data, &mut pos)?;
            let code_off = read_uleb(data, &mut pos)?;
            cd.direct_methods.push(EncMethod { method_idx: diff, access, code_off });
        }
        for _ in 0..vm {
            let diff = read_uleb(data, &mut pos)?;
            let access = read_uleb(data, &mut pos)?;
            let code_off = read_uleb(data, &mut pos)?;
            cd.virtual_methods.push(EncMethod { method_idx: diff, access, code_off });
        }
        // `diff` → index absolut (akumulator reset di batas static/instance).
        let mut acc = 0u32;
        for (d, a) in all_fields.iter().take(sf) {
            acc = acc.wrapping_add(*d);
            cd.static_fields.push((acc, *a));
        }
        acc = 0;
        for (d, a) in all_fields.iter().skip(sf) {
            acc = acc.wrapping_add(*d);
            cd.instance_fields.push((acc, *a));
        }
        acc = 0;
        for m in cd.direct_methods.iter_mut() {
            acc = acc.wrapping_add(m.method_idx);
            m.method_idx = acc;
        }
        acc = 0;
        for m in cd.virtual_methods.iter_mut() {
            acc = acc.wrapping_add(m.method_idx);
            m.method_idx = acc;
        }
        Ok(cd)
    }

    fn code_tries(&self, code_off: u32) -> Result<u16, DexPatchError> {
        u16_at(self.data, code_off as usize + 6)
    }
}

/// Panjang `code_item` lengkap (dengan padding + try/catch handler).
fn code_item_length(data: &[u8], off: usize) -> Result<usize, DexPatchError> {
    let tries = u16_at(data, off + 6)? as usize;
    let insns_size = u32_at(data, off + 12)? as usize;
    let mut len = 16 + insns_size * 2;
    if tries == 0 {
        return Ok(len);
    }
    if insns_size % 2 == 1 {
        len += 2;
    }
    len += tries * 8;
    let mut pos = off + len;
    let handlers = read_uleb(data, &mut pos)? as usize;
    for _ in 0..handlers {
        let size = read_sleb(data, &mut pos)?;
        for _ in 0..size.unsigned_abs() {
            skip_uleb(data, &mut pos)?;
            skip_uleb(data, &mut pos)?;
        }
        if size <= 0 {
            skip_uleb(data, &mut pos)?;
        }
    }
    Ok(pos - off)
}

fn string_data_len(data: &[u8], off: usize) -> Result<usize, DexPatchError> {
    let mut pos = off;
    skip_uleb(data, &mut pos)?;
    while *data.get(pos).ok_or_else(|| malformed("string_data tanpa NUL"))? != 0 {
        pos += 1;
    }
    Ok(pos + 1 - off)
}






// ── Remap encoded values / debug info ────────────────────────────────────────

struct Remaps {
    str_map: Vec<u32>,
    type_map: Vec<u32>,
    proto_map: Vec<u32>,
    field_map: Vec<u32>,
    method_map: Vec<u32>,
}

fn remap_idx(map: &[u32], old: u32, what: &str) -> Result<u32, DexPatchError> {
    map.get(old as usize)
        .copied()
        .ok_or_else(|| malformed(format!("{what} index {old} di luar tabel")))
}

fn read_le_n(data: &[u8], pos: usize, n: usize) -> Result<u32, DexPatchError> {
    if n == 0 || n > 4 || pos + n > data.len() {
        return Err(malformed("encoded_value indeks terpotong"));
    }
    let mut v = 0u32;
    for i in 0..n {
        v |= (data[pos + i] as u32) << (8 * i);
    }
    Ok(v)
}

fn write_min_le(out: &mut Vec<u8>, value_type: u8, v: u32) {
    let n = if v <= 0xFF {
        1
    } else if v <= 0xFFFF {
        2
    } else if v <= 0xFF_FFFF {
        3
    } else {
        4
    };
    out.push(value_type | (((n - 1) as u8) << 5));
    for i in 0..n {
        out.push(((v >> (8 * i)) & 0xFF) as u8);
    }
}

fn remap_encoded_value(data: &[u8], pos: &mut usize, out: &mut Vec<u8>, r: &Remaps) -> Result<(), DexPatchError> {
    let header = *data.get(*pos).ok_or_else(|| malformed("encoded_value terpotong"))?;
    *pos += 1;
    let value_type = header & 0x1F;
    let value_arg = (header >> 5) as usize;
    match value_type {
        // Angka polos: salin apa adanya.
        0x00 | 0x02 | 0x03 | 0x04 | 0x06 | 0x10 | 0x11 => {
            let size = value_arg + 1;
            let end = *pos + size;
            if end > data.len() {
                return Err(malformed("encoded_value angka terpotong"));
            }
            out.push(header);
            out.extend_from_slice(&data[*pos..end]);
            *pos = end;
        }
        // Indeks (method_type, method_handle, string, type, field, method, enum):
        // disimpan minimal (value_arg+1 byte) dan nilainya berubah setelah remap.
        0x15..=0x1B => {
            let size = value_arg + 1;
            let v = read_le_n(data, *pos, size)?;
            *pos += size;
            let new_v = match value_type {
                0x15 => remap_idx(&r.proto_map, v, "proto")?,
                0x16 => v, // method_handle: urutan tidak berubah
                0x17 => remap_idx(&r.str_map, v, "string")?,
                0x18 => remap_idx(&r.type_map, v, "type")?,
                0x19 | 0x1B => remap_idx(&r.field_map, v, "field")?,
                _ => remap_idx(&r.method_map, v, "method")?,
            };
            write_min_le(out, value_type, new_v);
        }
        0x1C => {
            out.push(header);
            let n = read_uleb(data, pos)? as usize;
            write_uleb(out, n as u32);
            for _ in 0..n {
                remap_encoded_value(data, pos, out, r)?;
            }
        }
        0x1D => {
            out.push(header);
            remap_encoded_annotation(data, pos, out, r)?;
        }
        0x1E | 0x1F => out.push(header),
        other => return Err(malformed(format!("encoded_value type 0x{other:02x} tidak dikenal"))),
    }
    Ok(())
}

fn remap_encoded_annotation(data: &[u8], pos: &mut usize, out: &mut Vec<u8>, r: &Remaps) -> Result<(), DexPatchError> {
    let type_idx = read_uleb(data, pos)?;
    write_uleb(out, remap_idx(&r.type_map, type_idx, "type")?);
    let n = read_uleb(data, pos)? as usize;
    write_uleb(out, n as u32);
    for _ in 0..n {
        let name = read_uleb(data, pos)?;
        write_uleb(out, remap_idx(&r.str_map, name, "string")?);
        remap_encoded_value(data, pos, out, r)?;
    }
    Ok(())
}

fn remap_annotation_item(data: &[u8], off: usize, r: &Remaps) -> Result<(Vec<u8>, usize), DexPatchError> {
    let mut pos = off;
    let vis = *data.get(pos).ok_or_else(|| malformed("annotation_item kosong"))?;
    if vis > 2 {
        return Err(malformed("visibility annotation bukan 0..2"));
    }
    pos += 1;
    let mut out = vec![vis];
    remap_encoded_annotation(data, &mut pos, &mut out, r)?;
    Ok((out, pos - off))
}

fn remap_encoded_array(data: &[u8], off: usize, r: &Remaps) -> Result<(Vec<u8>, usize), DexPatchError> {
    let mut pos = off;
    let n = read_uleb(data, &mut pos)? as usize;
    let mut out = Vec::new();
    write_uleb(&mut out, n as u32);
    for _ in 0..n {
        remap_encoded_value(data, &mut pos, &mut out, r)?;
    }
    Ok((out, pos - off))
}

fn remap_ulebp(data: &[u8], pos: &mut usize, out: &mut Vec<u8>, map: &[u32], what: &str) -> Result<(), DexPatchError> {
    let v = read_uleb(data, pos)?;
    if v == 0 {
        write_uleb(out, 0);
    } else {
        write_uleb(out, remap_idx(map, v - 1, what)? + 1);
    }
    Ok(())
}

fn remap_debug_info(data: &[u8], off: usize, r: &Remaps) -> Result<(Vec<u8>, usize), DexPatchError> {
    let mut pos = off;
    let mut out = Vec::new();
    let line_start = read_uleb(data, &mut pos)?;
    write_uleb(&mut out, line_start);
    let params = read_uleb(data, &mut pos)? as usize;
    write_uleb(&mut out, params as u32);
    for _ in 0..params {
        remap_ulebp(data, &mut pos, &mut out, &r.str_map, "string")?;
    }
    loop {
        let op = *data.get(pos).ok_or_else(|| malformed("debug_info tanpa END_SEQUENCE"))?;
        pos += 1;
        out.push(op);
        match op {
            0x00 => break,
            0x01 => {
                let v = read_uleb(data, &mut pos)?;
                write_uleb(&mut out, v);
            }
            0x02 => {
                let start = pos;
                read_sleb(data, &mut pos)?;
                out.extend_from_slice(&data[start..pos]);
            }
            0x03 => {
                let reg = read_uleb(data, &mut pos)?;
                write_uleb(&mut out, reg);
                remap_ulebp(data, &mut pos, &mut out, &r.str_map, "string")?;
                remap_ulebp(data, &mut pos, &mut out, &r.type_map, "type")?;
            }
            0x04 => {
                let reg = read_uleb(data, &mut pos)?;
                write_uleb(&mut out, reg);
                remap_ulebp(data, &mut pos, &mut out, &r.str_map, "string")?;
                remap_ulebp(data, &mut pos, &mut out, &r.type_map, "type")?;
                remap_ulebp(data, &mut pos, &mut out, &r.str_map, "string")?;
            }
            0x05 | 0x06 => {
                let reg = read_uleb(data, &mut pos)?;
                write_uleb(&mut out, reg);
            }
            0x07 | 0x08 => {}
            0x09 => remap_ulebp(data, &mut pos, &mut out, &r.str_map, "string")?,
            _ => {}
        }
    }
    Ok((out, pos - off))
}

// ── Opcode table (Dalvik) ────────────────────────────────────────────────────

#[allow(dead_code)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Fmt {
    F10x,
    F12x,
    F11n,
    F11x,
    F10t,
    F20t,
    F22x,
    F21t,
    F21s,
    F21h,
    F21c,
    F23x,
    F22b,
    F22t,
    F22s,
    F22c,
    F30t,
    F32x,
    F31i,
    F31t,
    F31c,
    F35c,
    F3rc,
    F45cc,
    F4rcc,
    F51l,
}

fn opcode_format(op: u8) -> Fmt {
    use Fmt::*;
    match op {
        0x00 => F10x,
        // 0x01 move (12x) · 0x02 move/from16 (22x) · 0x03 move/16 (32x) —
        // pola sama untuk move-wide (0x04–0x06) dan move-object (0x07–0x09).
        // Rev G.2.1 fix: sebelumnya 0x01..=0x09 disamakan 12x (1 unit) →
        // walker desync di method nyata yang memakai move/from16.
        0x01 | 0x04 | 0x07 => F12x,
        0x02 | 0x05 | 0x08 => F22x,
        0x03 | 0x06 | 0x09 => F32x,
        0x0A..=0x0D => F11x,
        0x0E => F10x,
        0x0F..=0x11 => F11x,
        0x12 => F11n,
        0x13 => F21s,
        0x14 => F31i,
        0x15 => F21h,
        0x16 => F21s,
        0x17 => F31i,
        0x18 => F51l,
        0x19 => F21h,
        0x1A => F21c,
        0x1B => F31c,
        0x1C => F21c,
        0x1D | 0x1E => F11x,
        0x1F => F21c,
        0x20 => F22c,
        0x21 => F12x,
        0x22 => F21c,
        0x23 => F22c,
        0x24 => F35c,
        0x25 => F3rc,
        0x26 => F31t,
        0x27 => F11x,
        0x28 => F10t,
        0x29 => F20t,
        0x2A => F30t,
        0x2B | 0x2C => F31t,
        0x2D..=0x31 => F23x,
        0x32..=0x37 => F22t,
        0x38..=0x3D => F21t,
        0x44..=0x51 => F23x,
        0x52..=0x5F => F22c,
        0x60..=0x6D => F21c,
        0x6E..=0x72 => F35c,
        0x74..=0x78 => F3rc,
        0x7B..=0x8F => F12x,
        0x90..=0xAF => F23x,
        0xB0..=0xCF => F12x,
        0xD0..=0xD7 => F22s,
        0xD8..=0xE2 => F22b,
        0xFA => F45cc,
        0xFB => F4rcc,
        0xFC => F35c,
        0xFD => F3rc,
        0xFE | 0xFF => F21c,
        _ => F10x,
    }
}

fn fmt_units(f: Fmt) -> usize {
    use Fmt::*;
    match f {
        F10x | F12x | F11n | F11x | F10t => 1,
        F20t | F22x | F21t | F21s | F21h | F21c | F23x | F22b | F22t | F22s | F22c => 2,
        F30t | F32x | F31i | F31t | F31c | F35c | F3rc => 3,
        F45cc | F4rcc => 4,
        F51l => 5,
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum IdKind {
    None,
    Str,
    Type,
    Field,
    Method,
    Proto,
}

fn opcode_index_kind(op: u8) -> IdKind {
    match op {
        0x1A | 0x1B => IdKind::Str,
        0x1C | 0x1F | 0x22 | 0x20 | 0x23 | 0x24 | 0x25 => IdKind::Type,
        0x52..=0x6D => IdKind::Field,
        0x6E..=0x72 | 0x74..=0x78 => IdKind::Method,
        0xFA | 0xFB => IdKind::Method, // + proto di unit terpisah
        0xFF => IdKind::Proto,
        _ => IdKind::None,
    }
}

fn check_u16(v: u32, what: &str) -> Result<u16, DexPatchError> {
    if v > 0xFFFF {
        return Err(DexPatchError::IndexOverflow(format!("{what} index baru {v} > 65535 (tidak muat operand 16-bit)")));
    }
    Ok(v as u16)
}

fn remap_insn_unit(insns: &mut [u16], idx_unit: usize, map: &[u32], what: &str) -> Result<(), DexPatchError> {
    let old = insns[idx_unit] as u32;
    let new = remap_idx(map, old, what)?;
    insns[idx_unit] = check_u16(new, what)?;
    Ok(())
}

/// Remap operand indeks pada seluruh instruksi (payload switch/array dilewati).
fn remap_insns(insns: &mut [u16], r: &Remaps) -> Result<(), DexPatchError> {
    let mut pc = 0usize;
    while pc < insns.len() {
        let unit = insns[pc];
        // Payload pseudo-instruction (nop dengan AA=1/2/3).
        if unit == 0x0100 || unit == 0x0200 || unit == 0x0300 {
            let size = if unit == 0x0100 {
                let size = *insns.get(pc + 1).ok_or_else(|| malformed("packed-switch payload terpotong"))? as usize;
                4 + 2 * size
            } else if unit == 0x0200 {
                let size = *insns.get(pc + 1).ok_or_else(|| malformed("sparse-switch payload terpotong"))? as usize;
                2 + 4 * size
            } else {
                let width = *insns.get(pc + 1).ok_or_else(|| malformed("array-data payload terpotong"))? as usize;
                let count = (*insns.get(pc + 2).ok_or_else(|| malformed("array-data payload terpotong"))? as usize)
                    | ((*insns.get(pc + 3).ok_or_else(|| malformed("array-data payload terpotong"))? as usize) << 16);
                let bytes = width.saturating_mul(count);
                4 + bytes.div_ceil(2)
            };
            pc += size;
            continue;
        }
        let op = (unit & 0xFF) as u8;
        let f = opcode_format(op);
        let n = fmt_units(f);
        if pc + n > insns.len() {
            return Err(malformed(format!("instruksi 0x{op:02x} di pc {pc} terpotong")));
        }
        let kind = opcode_index_kind(op);
        match (f, kind) {
            (Fmt::F21c, IdKind::Str) => remap_insn_unit(insns, pc + 1, &r.str_map, "string")?,
            (Fmt::F21c, IdKind::Type) => remap_insn_unit(insns, pc + 1, &r.type_map, "type")?,
            (Fmt::F21c, IdKind::Field) => remap_insn_unit(insns, pc + 1, &r.field_map, "field")?,
            (Fmt::F21c, IdKind::Proto) => remap_insn_unit(insns, pc + 1, &r.proto_map, "proto")?,
            (Fmt::F22c, IdKind::Type) => remap_insn_unit(insns, pc + 1, &r.type_map, "type")?,
            (Fmt::F22c, IdKind::Field) => remap_insn_unit(insns, pc + 1, &r.field_map, "field")?,
            (Fmt::F31c, IdKind::Str) => {
                let old = insns[pc + 1] as u32 | ((insns[pc + 2] as u32) << 16);
                let new = remap_idx(&r.str_map, old, "string")?;
                insns[pc + 1] = (new & 0xFFFF) as u16;
                insns[pc + 2] = (new >> 16) as u16;
            }
            (Fmt::F35c, IdKind::Method) | (Fmt::F3rc, IdKind::Method) => {
                remap_insn_unit(insns, pc + 1, &r.method_map, "method")?
            }
            (Fmt::F35c, IdKind::Type) | (Fmt::F3rc, IdKind::Type) => {
                remap_insn_unit(insns, pc + 1, &r.type_map, "type")?
            }
            (Fmt::F45cc, IdKind::Method) | (Fmt::F4rcc, IdKind::Method) => {
                remap_insn_unit(insns, pc + 1, &r.method_map, "method")?;
                remap_insn_unit(insns, pc + 3, &r.proto_map, "proto")?;
            }
            _ => {}
        }
        pc += n;
    }
    Ok(())
}

// ── Patch code item ──────────────────────────────────────────────────────────

/// Nilai default yang sudah siap dimuat ke register.
#[derive(Debug, Clone)]
enum DefaultVal {
    Bool(bool),
    Int(i32),
    Long(i64),
    Float(f32),
    Str(u32), // index string di tabel final
}

#[derive(Debug, Clone)]
struct PatchedCode {
    registers_size: u16,
    ins_size: u16,
    outs_size: u16,
    insns: Vec<u16>,
}

fn helper_sig(value_type: &str) -> Option<(&'static str, &'static str)> {
    // (nama method, shorty) — return/param descriptor diturunkan dari tipe.
    match value_type {
        "bool" => Some(("getBoolean", "ZLZ")),
        "int" => Some(("getInt", "ILI")),
        "long" => Some(("getLong", "JLJ")),
        "float" => Some(("getFloat", "FLF")),
        "string" => Some(("getString", "LLL")),
        _ => None,
    }
}

fn emit_35c(out: &mut Vec<u16>, op: u16, count: u16, method_idx: u16, regs: &[u16]) {
    let mut g = 0u16;
    let mut c = 0u16;
    let mut d = 0u16;
    let mut e = 0u16;
    let mut f = 0u16;
    for (i, &reg) in regs.iter().enumerate() {
        match i {
            0 => c = reg,
            1 => d = reg,
            2 => e = reg,
            3 => f = reg,
            4 => g = reg,
            _ => {}
        }
    }
    out.push(op | (count << 12) | (g << 8));
    out.push(method_idx);
    out.push(c | (d << 4) | (e << 8) | (f << 12));
}

fn emit_const_int(out: &mut Vec<u16>, reg: u16, value: i32) {
    if (-8..=7).contains(&value) {
        out.push(0x0012 | (reg << 8) | (((value as u16) & 0xF) << 12));
    } else if (-32768..=32767).contains(&value) {
        out.push(0x0013 | (reg << 8));
        out.push(value as u16);
    } else {
        out.push(0x0014 | (reg << 8));
        out.push((value & 0xFFFF) as u16);
        out.push(((value >> 16) & 0xFFFF) as u16);
    }
}

fn emit_const_long(out: &mut Vec<u16>, reg: u16, value: i64) {
    if (-32768..=32767).contains(&value) {
        out.push(0x0016 | (reg << 8));
        out.push((value as i16) as u16);
    } else if (-2147483648..=2147483647).contains(&value) {
        out.push(0x0017 | (reg << 8));
        let v = value as i32;
        out.push((v & 0xFFFF) as u16);
        out.push(((v >> 16) & 0xFFFF) as u16);
    } else {
        out.push(0x0018 | (reg << 8));
        let u = value as u64;
        for i in 0..4 {
            out.push(((u >> (16 * i)) & 0xFFFF) as u16);
        }
    }
}

/// Bangun code_item baru: `get<Type>("<ruleId>", default)` → return.
fn build_patched_code(
    old_registers: u16,
    ins_size: u16,
    old_outs: u16,
    key_str_idx: u32,
    helper_method_idx: u32,
    default: &DefaultVal,
) -> Result<PatchedCode, DexPatchError> {
    let key_idx = check_u16(key_str_idx, "string rule id")?;
    let helper = check_u16(helper_method_idx, "method helper")?;
    let mut insns: Vec<u16> = Vec::new();
    insns.push(0x001A); // const-string v0, key
    insns.push(key_idx);
    match default {
        DefaultVal::Bool(b) => {
            insns.push(0x0012 | (1u16 << 8) | (if *b { 1u16 << 12 } else { 0 })); // const/4 v1, 0/1
            emit_35c(&mut insns, 0x0071, 2, helper, &[0, 1]);
            insns.push(0x000A); // move-result v0
            insns.push(0x000F); // return v0
            Ok(PatchedCode {
                registers_size: old_registers.max(2).max(ins_size),
                ins_size,
                outs_size: old_outs.max(2),
                insns,
            })
        }
        DefaultVal::Int(v) => {
            emit_const_int(&mut insns, 1, *v);
            emit_35c(&mut insns, 0x0071, 2, helper, &[0, 1]);
            insns.push(0x000A);
            insns.push(0x000F);
            Ok(PatchedCode {
                registers_size: old_registers.max(2).max(ins_size),
                ins_size,
                outs_size: old_outs.max(2),
                insns,
            })
        }
        DefaultVal::Float(v) => {
            emit_const_int(&mut insns, 1, v.to_bits() as i32);
            emit_35c(&mut insns, 0x0071, 2, helper, &[0, 1]);
            insns.push(0x000A);
            insns.push(0x000F);
            Ok(PatchedCode {
                registers_size: old_registers.max(2).max(ins_size),
                ins_size,
                outs_size: old_outs.max(2),
                insns,
            })
        }
        DefaultVal::Long(v) => {
            emit_const_long(&mut insns, 1, *v);
            emit_35c(&mut insns, 0x0071, 3, helper, &[0, 1, 2]);
            insns.push(0x000B); // move-result-wide v0
            insns.push(0x0010); // return-wide v0
            Ok(PatchedCode {
                registers_size: old_registers.max(3).max(ins_size),
                ins_size,
                outs_size: old_outs.max(3),
                insns,
            })
        }
        DefaultVal::Str(def_idx) => {
            let def = check_u16(*def_idx, "string default")?;
            insns.push(0x001A | (1u16 << 8)); // const-string v1, default
            insns.push(def);
            emit_35c(&mut insns, 0x0071, 2, helper, &[0, 1]);
            insns.push(0x000C); // move-result-object v0
            insns.push(0x0011); // return-object v0
            Ok(PatchedCode {
                registers_size: old_registers.max(2).max(ins_size),
                ins_size,
                outs_size: old_outs.max(2),
                insns,
            })
        }
    }
}

// ── Data item model ──────────────────────────────────────────────────────────

#[derive(Debug, Clone)]
struct CodeItemBuild {
    registers_size: u16,
    ins_size: u16,
    outs_size: u16,
    tries_size: u16,
    /// Offset debug_info LAMA (0 = tidak ada).
    debug_off_old: u32,
    insns: Vec<u16>,
    /// Bytes padding + tries + handlers apa adanya (kosong bila tries_size == 0).
    tail: Vec<u8>,
}

#[derive(Debug, Clone)]
struct AnnotationsDirectory {
    class_annotations_off: u32,
    fields: Vec<(u32, u32)>,
    methods: Vec<(u32, u32)>,
    params: Vec<(u32, u32)>,
}

#[derive(Debug, Clone)]
enum ItemKind {
    TypeList(Vec<u32>),
    AnnotationSetRefList(Vec<u32>),
    AnnotationSet(Vec<u32>),
    ClassData(ClassData),
    Code(CodeItemBuild),
    StringData(Vec<u8>),
    DebugInfo(Vec<u8>),
    Annotation(Vec<u8>),
    EncodedArray(Vec<u8>),
    AnnotationsDirectory(AnnotationsDirectory),
    CallSiteId(u32),
    MethodHandle([u8; 8]),
    Hiddenapi(Vec<u8>),
}

#[derive(Debug, Clone)]
struct Item {
    /// Offset lama, atau kunci sintetis (`SYNTH_*`) untuk item baru.
    old_off: u32,
    kind: ItemKind,
}

#[derive(Debug, Clone)]
struct Section {
    ty: u16,
    items: Vec<Item>,
}

fn item_align(ty: u16) -> usize {
    match ty {
        T_CLASS_DATA | T_STRING_DATA | T_DEBUG_INFO | T_ANNOTATION | T_ENCODED_ARRAY => 1,
        _ => 4,
    }
}

// ── Main patch ───────────────────────────────────────────────────────────────

enum RulePlan {
    Patched { code_offs: Vec<u32> },
    Skipped { reason: &'static str },
}

/// Patch satu dex dengan sekumpulan rule (semua rule dicoba; rule yang
/// class-nya tidak ada di dex ini → `class_not_found`).
pub fn patch_dex(dex: &[u8], rules: &[PatchRule]) -> Result<DexPatchOutput, DexPatchError> {
    let raw = DexRaw::parse(dex)?;

    // 1. Analisa rule terhadap tabel lama.
    let mut class_data: Vec<Option<ClassData>> = Vec::with_capacity(raw.class_defs.len());
    for cd in &raw.class_defs {
        if cd.class_data_off == 0 {
            class_data.push(None);
        } else {
            class_data.push(Some(raw.parse_class_data_at(cd.class_data_off)?));
        }
    }

    let mut outcomes: Vec<RuleOutcome> = Vec::with_capacity(rules.len());
    let mut patch_plan: Vec<(usize, Vec<u32>)> = Vec::new(); // (rule idx, old code offsets)
    for (ri, rule) in rules.iter().enumerate() {
        match analyze_rule(&raw, &class_data, rule) {
            RulePlan::Patched { code_offs } => {
                outcomes.push(RuleOutcome {
                    rule_id: rule.id.clone(),
                    patched: true,
                    reason: None,
                    methods: code_offs.len(),
                });
                patch_plan.push((ri, code_offs));
            }
            RulePlan::Skipped { reason } => outcomes.push(RuleOutcome {
                rule_id: rule.id.clone(),
                patched: false,
                reason: Some(reason.to_string()),
                methods: 0,
            }),
        }
    }
    if patch_plan.is_empty() {
        return Ok(DexPatchOutput { bytes: dex.to_vec(), changed: false, outcomes });
    }

    // 2. Tabel baru (string/type/proto/field/method) + remap.
    let tables = build_tables(&raw, rules, &patch_plan)?;
    let remaps = &tables.remaps;

    // 3. Siapkan kode baru untuk tiap code_off yang dipatch.
    let mut patched_codes: HashMap<u32, PatchedCode> = HashMap::new();
    for (ri, code_offs) in &patch_plan {
        let rule = &rules[*ri];
        let (mname, _shorty) = helper_sig(&rule.value_type).ok_or_else(|| unsupported(format!("value_type {}", rule.value_type)))?;
        let key_idx = tables.lookup_string(&utf16_units(&rule.id))?;
        let helper_idx = tables.lookup_helper(mname, &rule.value_type)?;
        let default = default_value(&rule.value_type, &rule.value, &tables)?;
        for code_off in code_offs {
            let o = *code_off as usize;
            let old_regs = u16_at(dex, o)?;
            let ins_size = u16_at(dex, o + 2)?;
            let old_outs = u16_at(dex, o + 4)?;
            let pc = build_patched_code(old_regs, ins_size, old_outs, key_idx, helper_idx, &default)?;
            patched_codes.insert(*code_off, pc);
        }
    }

    // 4. Parse item data section lama → item model baru (indeks sudah di-remap).
    let mut sections: Vec<Section> = Vec::new();
    for m in &raw.map {
        if !is_data_section(m.ty) || m.size == 0 {
            continue;
        }
        let items = parse_section_items(&raw, m, remaps, &patched_codes).map_err(|e| malformed(format!("section 0x{:04x} @0x{:x}: {e}", m.ty, m.off)))?;
        sections.push(Section { ty: m.ty, items });
    }

    // 5. Tambah string baru ke section STRING_DATA (atau buat section baru).
    let new_strings: Vec<Item> = tables
        .new_strings
        .iter()
        .filter(|s| s.is_new)
        .map(|s| Item { old_off: s.key, kind: ItemKind::StringData(s.raw.clone()) })
        .collect();
    if !new_strings.is_empty() {
        match sections.iter_mut().find(|s| s.ty == T_STRING_DATA) {
            Some(sec) => sec.items.extend(new_strings),
            None => sections.push(Section { ty: T_STRING_DATA, items: new_strings }),
        }
    }
    // 6. Tambah type_list baru untuk proto baru.
    if !tables.new_type_lists.is_empty() {
        let new_items: Vec<Item> = tables
            .new_type_lists
            .iter()
            .enumerate()
            .map(|(slot, tl)| Item {
                old_off: SYNTH_TYPELIST_BASE + slot as u32,
                kind: ItemKind::TypeList(tl.clone()),
            })
            .collect();
        match sections.iter_mut().find(|s| s.ty == T_TYPE_LIST) {
            Some(sec) => sec.items.extend(new_items),
            None => sections.push(Section { ty: T_TYPE_LIST, items: new_items }),
        }
    }

    // 7. Layout data section (iterasi sampai panjang class_data stabil).
    let string_ids_off = 0x70usize;
    let type_ids_off = string_ids_off + tables.new_strings.len() * 4;
    let proto_ids_off = type_ids_off + tables.new_types.len() * 4;
    let field_ids_off = proto_ids_off + tables.new_protos.len() * 12;
    let method_ids_off = field_ids_off + tables.new_fields.len() * 8;
    let class_defs_off = method_ids_off + tables.new_methods.len() * 8;
    let data_off = align_up(class_defs_off + raw.class_defs.len() * 32, 4);

    let map_entry_count = 6 /*header + 5 id tables wajib*/ + usize::from(!tables.new_fields.is_empty()) + sections.len() + 1 /*map*/;
    let map_list_len = 4 + 12 * map_entry_count;

    let mut code_new: HashMap<u32, u32> = HashMap::new();
    for sec in &sections {
        if sec.ty == T_CODE_ITEM {
            for it in &sec.items {
                code_new.insert(it.old_off, it.old_off);
            }
        }
    }
    let mut final_layout: Option<(Layout, HashMap<u32, u32>)> = None;
    for _ in 0..24 {
        let mut off = data_off;
        let mut item_offsets: Vec<Vec<u32>> = Vec::with_capacity(sections.len());
        let mut old_to_new: HashMap<u32, u32> = HashMap::new();
        let mut section_offs: Vec<u32> = Vec::with_capacity(sections.len());
        for sec in &sections {
            section_offs.push(off as u32);
            let mut offs = Vec::with_capacity(sec.items.len());
            for it in &sec.items {
                off = align_up(off, item_align(sec.ty));
                offs.push(off as u32);
                old_to_new.insert(it.old_off, off as u32);
                let len = item_len_exact(&it.kind, remaps, &code_new)?;
                off += len;
            }
            item_offsets.push(offs);
        }
        off = align_up(off, 4);
        let map_off = off;
        off += map_list_len;
        let new_code: HashMap<u32, u32> = code_new
            .keys()
            .filter_map(|old| old_to_new.get(old).map(|n| (*old, *n)))
            .collect();
        let stable = new_code == code_new;
        final_layout = Some((Layout { item_offsets, old_to_new, section_offs, map_off, total_len: off }, new_code.clone()));
        if stable {
            break;
        }
        code_new = new_code;
    }
    let (layout, code_map) = final_layout.ok_or_else(|| malformed("layout data tidak konvergen"))?;
    if layout.total_len > u32::MAX as usize {
        return Err(unsupported("DEX hasil patch melebihi 4 GiB"));
    }

    // 8. Bangun isi data section.
    let mut data: Vec<u8> = Vec::with_capacity(layout.total_len - data_off);
    let mut cursor = data_off;
    for (si, sec) in sections.iter().enumerate() {
        for (ii, it) in sec.items.iter().enumerate() {
            let target = layout.item_offsets[si][ii] as usize;
            while cursor < target {
                data.push(0);
                cursor += 1;
            }
            let bytes = build_item(&it.kind, &layout.old_to_new, &code_map, remaps)?;
            data.extend_from_slice(&bytes);
            cursor += bytes.len();
        }
    }
    while cursor < layout.map_off {
        data.push(0);
        cursor += 1;
    }
    // map_list
    let mut map_entries: Vec<(u16, u32, u32)> = vec![
        (T_HEADER, 1, 0),
        (T_STRING_ID, tables.new_strings.len() as u32, string_ids_off as u32),
        (T_TYPE_ID, tables.new_types.len() as u32, type_ids_off as u32),
        (T_PROTO_ID, tables.new_protos.len() as u32, proto_ids_off as u32),
    ];
    if !tables.new_fields.is_empty() {
        map_entries.push((T_FIELD_ID, tables.new_fields.len() as u32, field_ids_off as u32));
    }
    map_entries.push((T_METHOD_ID, tables.new_methods.len() as u32, method_ids_off as u32));
    map_entries.push((T_CLASS_DEF, raw.class_defs.len() as u32, class_defs_off as u32));
    for (si, sec) in sections.iter().enumerate() {
        map_entries.push((sec.ty, sec.items.len() as u32, layout.section_offs[si]));
    }
    map_entries.push((T_MAP_LIST, 1, layout.map_off as u32));
    map_entries.sort_by_key(|e| e.2);
    let mut map_bytes: Vec<u8> = Vec::with_capacity(map_list_len);
    put_u32(&mut map_bytes, map_entries.len() as u32);
    for (ty, size, off) in &map_entries {
        put_u16(&mut map_bytes, *ty);
        put_u16(&mut map_bytes, 0);
        put_u32(&mut map_bytes, *size);
        put_u32(&mut map_bytes, *off);
    }
    data.extend_from_slice(&map_bytes);
    cursor += map_bytes.len();
    if cursor != layout.total_len {
        let mut dbg = String::new();
        for (si, sec) in sections.iter().enumerate() {
            let mut sum = 0usize;
            for it in &sec.items {
                sum += build_item(&it.kind, &layout.old_to_new, &code_map, remaps)?.len();
            }
            let span = if si + 1 < sections.len() { layout.section_offs[si + 1] as usize - layout.section_offs[si] as usize } else { layout.map_off - layout.section_offs[si] as usize };
            dbg.push_str(&format!(" sec 0x{:04x}: n={} built={} span={};", sec.ty, sec.items.len(), sum, span));
        }
        return Err(malformed(format!("panjang data tidak cocok: {cursor} != {} ({dbg})", layout.total_len)));
    }

    // 9. Rakit berkas akhir.
    let file_size = layout.total_len;
    let mut out: Vec<u8> = Vec::with_capacity(file_size);
    out.extend_from_slice(&raw.magic);
    put_u32(&mut out, 0); // checksum placeholder
    out.extend_from_slice(&[0u8; 20]); // signature placeholder
    put_u32(&mut out, file_size as u32);
    put_u32(&mut out, 0x70);
    put_u32(&mut out, 0x1234_5678);
    put_u32(&mut out, 0); // link_size
    put_u32(&mut out, 0); // link_off
    put_u32(&mut out, layout.map_off as u32);
    put_u32(&mut out, tables.new_strings.len() as u32);
    put_u32(&mut out, string_ids_off as u32);
    put_u32(&mut out, tables.new_types.len() as u32);
    put_u32(&mut out, type_ids_off as u32);
    put_u32(&mut out, tables.new_protos.len() as u32);
    put_u32(&mut out, proto_ids_off as u32);
    put_u32(&mut out, tables.new_fields.len() as u32);
    put_u32(&mut out, if tables.new_fields.is_empty() { 0 } else { field_ids_off as u32 });
    put_u32(&mut out, tables.new_methods.len() as u32);
    put_u32(&mut out, method_ids_off as u32);
    put_u32(&mut out, raw.class_defs.len() as u32);
    put_u32(&mut out, class_defs_off as u32);
    put_u32(&mut out, (file_size - data_off) as u32);
    put_u32(&mut out, data_off as u32);

    // string_ids
    for s in &tables.new_strings {
        let off = *layout
            .old_to_new
            .get(&s.key)
            .ok_or_else(|| malformed("offset string_data tidak ditemukan di layout"))?;
        put_u32(&mut out, off);
    }
    // type_ids
    for t in &tables.new_types {
        put_u32(&mut out, *t);
    }
    // proto_ids
    for p in &tables.new_protos {
        put_u32(&mut out, p.shorty);
        put_u32(&mut out, p.ret);
        let params_off = if p.params.is_empty() {
            0
        } else if let Some(slot) = p.new_tl_slot {
            *layout
                .old_to_new
                .get(&(SYNTH_TYPELIST_BASE + slot as u32))
                .ok_or_else(|| malformed("offset type_list baru tidak ditemukan"))?
        } else {
            *layout
                .old_to_new
                .get(&p.params_off_old)
                .ok_or_else(|| malformed("offset type_list lama tidak ditemukan"))?
        };
        put_u32(&mut out, params_off);
    }
    // field_ids
    for f in &tables.new_fields {
        put_u16(&mut out, f.class);
        put_u16(&mut out, f.ty);
        put_u32(&mut out, f.name);
    }
    // method_ids
    for m in &tables.new_methods {
        put_u16(&mut out, m.class);
        put_u16(&mut out, m.proto);
        put_u32(&mut out, m.name);
    }
    // class_defs
    for cd in &raw.class_defs {
        put_u32(&mut out, remap_idx(&remaps.type_map, cd.class_idx, "type")?);
        put_u32(&mut out, cd.access);
        let superclass = if cd.superclass == NO_INDEX {
            NO_INDEX
        } else {
            remap_idx(&remaps.type_map, cd.superclass, "type")?
        };
        put_u32(&mut out, superclass);
        put_u32(&mut out, map_off_or_zero(&layout.old_to_new, cd.interfaces_off)?);
        let source = if cd.source_file == NO_INDEX {
            NO_INDEX
        } else {
            remap_idx(&remaps.str_map, cd.source_file, "string")?
        };
        put_u32(&mut out, source);
        put_u32(&mut out, map_off_or_zero(&layout.old_to_new, cd.annotations_off)?);
        put_u32(&mut out, map_off_or_zero(&layout.old_to_new, cd.class_data_off)?);
        put_u32(&mut out, map_off_or_zero(&layout.old_to_new, cd.static_values_off)?);
    }
    debug_assert_eq!(out.len(), data_off);
    out.extend_from_slice(&data);
    debug_assert_eq!(out.len(), file_size);

    // checksum + signature
    let digest = sha1(&out[32..]);
    out[12..32].copy_from_slice(&digest);
    let adler = adler32(&out[12..]);
    out[8..12].copy_from_slice(&adler.to_le_bytes());
    Ok(DexPatchOutput { bytes: out, changed: true, outcomes })
}

fn map_off_or_zero(map: &HashMap<u32, u32>, old: u32) -> Result<u32, DexPatchError> {
    if old == 0 {
        Ok(0)
    } else {
        map.get(&old)
            .copied()
            .ok_or_else(|| malformed(format!("offset data lama 0x{old:x} tidak punya item baru")))
    }
}

struct Layout {
    item_offsets: Vec<Vec<u32>>,
    old_to_new: HashMap<u32, u32>,
    section_offs: Vec<u32>,
    map_off: usize,
    total_len: usize,
}

fn is_data_section(ty: u16) -> bool {
    matches!(
        ty,
        T_TYPE_LIST
            | T_ANNOTATION_SET_REF_LIST
            | T_ANNOTATION_SET
            | T_CLASS_DATA
            | T_CODE_ITEM
            | T_STRING_DATA
            | T_DEBUG_INFO
            | T_ANNOTATION
            | T_ENCODED_ARRAY
            | T_ANNOTATIONS_DIRECTORY
            | T_CALL_SITE_ID
            | T_METHOD_HANDLE
            | T_HIDDENAPI
    )
}

fn analyze_rule(raw: &DexRaw, class_data: &[Option<ClassData>], rule: &PatchRule) -> RulePlan {
    if rule.kind != "method_return" {
        return RulePlan::Skipped { reason: SKIP_FIELD_SET };
    }
    let Some(ret_desc) = expected_return_desc(&rule.value_type) else {
        return RulePlan::Skipped { reason: SKIP_UNSUPPORTED_RETURN_TYPE };
    };
    let desc = class_descriptor(&rule.class_name);
    let mut found_class = false;
    let mut found_method = false;
    let mut targets: Vec<u32> = Vec::new();
    let mut skip_reason: Option<&'static str> = None;
    for (ci, cd) in raw.class_defs.iter().enumerate() {
        if !raw.type_desc_is(cd.class_idx, &desc) {
            continue;
        }
        found_class = true;
        let Some(data) = &class_data[ci] else { continue };
        for m in data.direct_methods.iter().chain(data.virtual_methods.iter()) {
            let Some(mid) = raw.methods.get(m.method_idx as usize) else { continue };
            if !raw.method_name_is(m.method_idx, &rule.member) {
                continue;
            }
            let Some(proto) = raw.protos.get(mid.proto as usize) else { continue };
            if !raw.type_desc_is(proto.ret, ret_desc) {
                continue;
            }
            found_method = true;
            if m.access & (ACC_NATIVE | ACC_ABSTRACT) != 0 || m.code_off == 0 {
                skip_reason.get_or_insert(SKIP_NO_CODE);
                continue;
            }
            match raw.code_tries(m.code_off) {
                Err(_) => {
                    skip_reason.get_or_insert(SKIP_NO_CODE);
                }
                Ok(t) if t > 0 => {
                    skip_reason.get_or_insert(SKIP_HAS_TRY);
                }
                Ok(_) => targets.push(m.code_off),
            }
        }
    }
    if !targets.is_empty() {
        RulePlan::Patched { code_offs: targets }
    } else if !found_class {
        RulePlan::Skipped { reason: SKIP_CLASS_NOT_FOUND }
    } else if !found_method {
        RulePlan::Skipped { reason: SKIP_METHOD_NOT_FOUND }
    } else {
        RulePlan::Skipped { reason: skip_reason.unwrap_or(SKIP_NO_CODE) }
    }
}

// ── Tabel baru + remap ───────────────────────────────────────────────────────

#[derive(Debug, Clone)]
struct StrFinal {
    raw: Vec<u8>,
    /// Offset lama (data) atau kunci sintetis untuk string baru.
    key: u32,
    is_new: bool,
}

#[derive(Debug, Clone)]
struct ProtoFinal {
    shorty: u32,
    ret: u32,
    params: Vec<u32>,
    params_off_old: u32,
    /// Slot type_list baru (proto baru dengan parameter).
    new_tl_slot: Option<usize>,
}

struct Tables {
    new_strings: Vec<StrFinal>,
    new_types: Vec<u32>,
    new_protos: Vec<ProtoFinal>,
    new_fields: Vec<FieldRaw>,
    new_methods: Vec<MethodRaw>,
    new_type_lists: Vec<Vec<u32>>,
    remaps: Remaps,
    string_lookup: HashMap<Vec<u16>, u32>,
    helper_lookup: HashMap<(String, String), u32>,
}

impl Tables {
    fn lookup_string(&self, units: &[u16]) -> Result<u32, DexPatchError> {
        self.string_lookup
            .get(units)
            .copied()
            .ok_or_else(|| malformed("string tidak ditemukan di tabel final"))
    }

    fn lookup_helper(&self, name: &str, value_type: &str) -> Result<u32, DexPatchError> {
        self.helper_lookup
            .get(&(name.to_string(), value_type.to_string()))
            .copied()
            .ok_or_else(|| malformed("method helper tidak ditemukan di tabel final"))
    }
}

fn default_value(value_type: &str, value: &Value, tables: &Tables) -> Result<DefaultVal, DexPatchError> {
    let bad = || unsupported(format!("nilai default {value_type} tidak valid: {value}"));
    Ok(match value_type {
        "bool" => DefaultVal::Bool(value.as_bool().ok_or_else(bad)?),
        "int" => {
            let n = value.as_i64().or_else(|| value.as_f64().map(|f| f as i64)).ok_or_else(bad)?;
            if !(i32::MIN as i64..=i32::MAX as i64).contains(&n) {
                return Err(bad());
            }
            DefaultVal::Int(n as i32)
        }
        "long" => DefaultVal::Long(value.as_i64().ok_or_else(bad)?),
        "float" => DefaultVal::Float(value.as_f64().ok_or_else(bad)? as f32),
        "string" => {
            let s = value.as_str().ok_or_else(bad)?;
            DefaultVal::Str(tables.lookup_string(&utf16_units(s))?)
        }
        other => return Err(unsupported(format!("value_type {other}"))),
    })
}

fn ensure_string(items: &mut Vec<StrItem>, units: Vec<u16>) -> usize {
    if let Some(pos) = items.iter().position(|s| s.units == units) {
        return pos;
    }
    let raw = string_data_item(&units);
    items.push(StrItem { units, raw, off: 0 });
    items.len() - 1
}

fn build_tables(raw: &DexRaw, rules: &[PatchRule], patch_plan: &[(usize, Vec<u32>)]) -> Result<Tables, DexPatchError> {
    // ── Strings ──
    let old_string_count = raw.strings.len();
    let mut items: Vec<StrItem> = raw.strings.clone();
    let mut helper_sigs_used: Vec<(String, String)> = Vec::new(); // (nama method, value_type)
    for (ri, _) in patch_plan {
        let rule = &rules[*ri];
        let (mname, shorty) = helper_sig(&rule.value_type).ok_or_else(|| unsupported(format!("value_type {}", rule.value_type)))?;
        let ret_desc = expected_return_desc(&rule.value_type).ok_or_else(|| unsupported(format!("value_type {}", rule.value_type)))?;
        ensure_string(&mut items, utf16_units(&rule.id));
        ensure_string(&mut items, utf16_units(HELPER_CLASS_DESC));
        ensure_string(&mut items, utf16_units(mname));
        ensure_string(&mut items, utf16_units(shorty));
        ensure_string(&mut items, utf16_units(ret_desc));
        ensure_string(&mut items, utf16_units("Ljava/lang/String;"));
        match rule.value_type.as_str() {
            "bool" => {
                ensure_string(&mut items, utf16_units("Z"));
            }
            "int" => {
                ensure_string(&mut items, utf16_units("I"));
            }
            "long" => {
                ensure_string(&mut items, utf16_units("J"));
            }
            "float" => {
                ensure_string(&mut items, utf16_units("F"));
            }
            "string" => {
                let s = rule.value.as_str().unwrap_or("");
                ensure_string(&mut items, utf16_units(s));
            }
            _ => {}
        }
        if !helper_sigs_used.iter().any(|(m, t)| m == mname && t == &rule.value_type) {
            helper_sigs_used.push((mname.to_string(), rule.value_type.clone()));
        }
    }

    // Sort semua string (lama + baru) menurut unit UTF-16.
    let mut order: Vec<usize> = (0..items.len()).collect();
    order.sort_by(|&a, &b| items[a].units.cmp(&items[b].units));
    let mut old_to_new_str = vec![0u32; old_string_count];
    let mut new_strings: Vec<StrFinal> = Vec::with_capacity(order.len());
    let mut string_lookup: HashMap<Vec<u16>, u32> = HashMap::new();
    for (final_idx, &item_idx) in order.iter().enumerate() {
        let it = &items[item_idx];
        let is_new = item_idx >= old_string_count;
        let key = if is_new { SYNTH_STRING_BASE + final_idx as u32 } else { it.off };
        if !is_new {
            old_to_new_str[item_idx] = final_idx as u32;
        }
        new_strings.push(StrFinal { raw: it.raw.clone(), key, is_new });
        string_lookup.insert(it.units.clone(), final_idx as u32);
    }

    // ── Types ──
    let mut type_entries: Vec<(u32, Option<usize>)> = raw
        .types
        .iter()
        .enumerate()
        .map(|(i, &s)| (old_to_new_str[s as usize], Some(i)))
        .collect();
    // Kumpulkan deskriptor tipe yang dibutuhkan helper.
    let mut helper_type_descs: Vec<&'static str> = vec![HELPER_CLASS_DESC, "Ljava/lang/String;"];
    for (_, vtype) in &helper_sigs_used {
        match vtype.as_str() {
            "bool" => helper_type_descs.push("Z"),
            "int" => helper_type_descs.push("I"),
            "long" => helper_type_descs.push("J"),
            "float" => helper_type_descs.push("F"),
            "string" => {}
            other => return Err(unsupported(format!("value_type {other}"))),
        }
    }
    for desc in helper_type_descs {
        let s_idx = *string_lookup
            .get(&utf16_units(desc))
            .ok_or_else(|| malformed(format!("descriptor {desc} belum ada di tabel string")))?;
        if !type_entries.iter().any(|(s, _)| *s == s_idx) {
            type_entries.push((s_idx, None));
        }
    }
    type_entries.sort_by_key(|(s, _)| *s);
    let mut old_to_new_type = vec![0u32; raw.types.len()];
    let mut new_types: Vec<u32> = Vec::with_capacity(type_entries.len());
    for (final_idx, (s, old)) in type_entries.iter().enumerate() {
        if let Some(o) = old {
            old_to_new_type[*o] = final_idx as u32;
        }
        new_types.push(*s);
    }
    let find_type = |s_idx: u32| -> Result<u32, DexPatchError> {
        type_entries
            .iter()
            .position(|(s, _)| *s == s_idx)
            .map(|p| p as u32)
            .ok_or_else(|| malformed("type baru hilang setelah sort"))
    };

    // ── Protos ──
    #[derive(Clone)]
    struct ProtoTmp {
        shorty: u32,
        ret: u32,
        params: Vec<u32>,
        old: Option<usize>,
        tl_slot: Option<usize>,
    }
    let mut proto_tmp: Vec<ProtoTmp> = Vec::new();
    for (i, p) in raw.protos.iter().enumerate() {
        let params_old = raw.read_type_list(p.params_off)?;
        let params: Vec<u32> = params_old
            .iter()
            .map(|t| remap_idx(&old_to_new_type, *t, "type"))
            .collect::<Result<_, _>>()?;
        proto_tmp.push(ProtoTmp {
            shorty: remap_idx(&old_to_new_str, p.shorty, "string")?,
            ret: remap_idx(&old_to_new_type, p.ret, "type")?,
            params,
            old: Some(i),
            tl_slot: None,
        });
    }
    let str_type_s = *string_lookup
        .get(&utf16_units("Ljava/lang/String;"))
        .ok_or_else(|| malformed("descriptor String hilang"))?;
    let str_type = find_type(str_type_s)?;
    let mut new_type_lists: Vec<Vec<u32>> = Vec::new();
    let mut helper_proto_params: Vec<(String, String, u32, Vec<u32>)> = Vec::new(); // (name, vtype, ret, params)
    for (mname, vtype) in &helper_sigs_used {
        let (_, shorty_str) = helper_sig(vtype).ok_or_else(|| unsupported(format!("value_type {vtype}")))?;
        let shorty = *string_lookup
            .get(&utf16_units(shorty_str))
            .ok_or_else(|| malformed("shorty hilang"))?;
        let (ret_s, p2_s): (u32, u32) = match vtype.as_str() {
            "bool" => (
                *string_lookup.get(&utf16_units("Z")).unwrap(),
                *string_lookup.get(&utf16_units("Z")).unwrap(),
            ),
            "int" => (
                *string_lookup.get(&utf16_units("I")).unwrap(),
                *string_lookup.get(&utf16_units("I")).unwrap(),
            ),
            "long" => (
                *string_lookup.get(&utf16_units("J")).unwrap(),
                *string_lookup.get(&utf16_units("J")).unwrap(),
            ),
            "float" => (
                *string_lookup.get(&utf16_units("F")).unwrap(),
                *string_lookup.get(&utf16_units("F")).unwrap(),
            ),
            "string" => (str_type_s, str_type_s),
            other => return Err(unsupported(format!("value_type {other}"))),
        };
        let ret = find_type(ret_s)?;
        let p2 = find_type(p2_s)?;
        let params = vec![str_type, p2];
        if !proto_tmp.iter().any(|p| p.ret == ret && p.params == params && p.shorty == shorty) {
            new_type_lists.push(params.clone());
            let slot = new_type_lists.len() - 1;
            proto_tmp.push(ProtoTmp { shorty, ret, params: params.clone(), old: None, tl_slot: Some(slot) });
        }
        helper_proto_params.push((mname.clone(), vtype.clone(), ret, params));
    }
    proto_tmp.sort_by(|a, b| a.ret.cmp(&b.ret).then_with(|| a.params.cmp(&b.params)));
    let mut old_to_new_proto = vec![0u32; raw.protos.len()];
    let mut new_protos: Vec<ProtoFinal> = Vec::with_capacity(proto_tmp.len());
    let mut proto_lookup: HashMap<(u32, Vec<u32>), u32> = HashMap::new();
    for (final_idx, p) in proto_tmp.iter().enumerate() {
        if let Some(o) = p.old {
            old_to_new_proto[o] = final_idx as u32;
        }
        proto_lookup.insert((p.ret, p.params.clone()), final_idx as u32);
        let params_off_old = p.old.map(|o| raw.protos[o].params_off).unwrap_or(0);
        new_protos.push(ProtoFinal {
            shorty: p.shorty,
            ret: p.ret,
            params: p.params.clone(),
            params_off_old,
            new_tl_slot: p.tl_slot,
        });
    }

    // ── Fields ──
    let mut field_tmp: Vec<(FieldRaw, Option<usize>)> = raw
        .fields
        .iter()
        .enumerate()
        .map(|(i, f)| {
            Ok((
                FieldRaw {
                    class: check_u16(remap_idx(&old_to_new_type, f.class as u32, "type")?, "field class")?,
                    ty: check_u16(remap_idx(&old_to_new_type, f.ty as u32, "type")?, "field type")?,
                    name: remap_idx(&old_to_new_str, f.name, "string")?,
                },
                Some(i),
            ))
        })
        .collect::<Result<_, DexPatchError>>()?;
    field_tmp.sort_by(|a, b| {
        a.0.class
            .cmp(&b.0.class)
            .then_with(|| a.0.name.cmp(&b.0.name))
            .then_with(|| a.0.ty.cmp(&b.0.ty))
    });
    let mut old_to_new_field = vec![0u32; raw.fields.len()];
    let mut new_fields: Vec<FieldRaw> = Vec::with_capacity(field_tmp.len());
    for (final_idx, (f, old)) in field_tmp.iter().enumerate() {
        if let Some(o) = old {
            old_to_new_field[*o] = final_idx as u32;
        }
        new_fields.push(*f);
    }

    // ── Methods ──
    let mut method_tmp: Vec<(MethodRaw, Option<usize>)> = raw
        .methods
        .iter()
        .enumerate()
        .map(|(i, m)| {
            Ok((
                MethodRaw {
                    class: check_u16(remap_idx(&old_to_new_type, m.class as u32, "type")?, "method class")?,
                    proto: check_u16(remap_idx(&old_to_new_proto, m.proto as u32, "proto")?, "method proto")?,
                    name: remap_idx(&old_to_new_str, m.name, "string")?,
                },
                Some(i),
            ))
        })
        .collect::<Result<_, DexPatchError>>()?;
    let helper_class_s = *string_lookup
        .get(&utf16_units(HELPER_CLASS_DESC))
        .ok_or_else(|| malformed("descriptor helper hilang"))?;
    let helper_class_idx = check_u16(find_type(helper_class_s)?, "helper class")?;
    let mut helper_added: Vec<(String, String, u16, u32)> = Vec::new();
    for (mname, vtype, ret, params) in &helper_proto_params {
        let proto_idx = *proto_lookup
            .get(&(*ret, params.clone()))
            .ok_or_else(|| malformed("proto helper hilang"))?;
        let name_idx = *string_lookup
            .get(&utf16_units(mname))
            .ok_or_else(|| malformed("nama helper hilang"))?;
        let m = MethodRaw { class: helper_class_idx, proto: check_u16(proto_idx, "proto")?, name: name_idx };
        if !method_tmp.iter().any(|(x, _)| x.class == m.class && x.name == m.name && x.proto == m.proto) {
            method_tmp.push((m, None));
        }
        helper_added.push((mname.clone(), vtype.clone(), m.proto, m.name));
    }
    method_tmp.sort_by(|a, b| {
        a.0.class
            .cmp(&b.0.class)
            .then_with(|| a.0.name.cmp(&b.0.name))
            .then_with(|| a.0.proto.cmp(&b.0.proto))
    });
    let mut old_to_new_method = vec![0u32; raw.methods.len()];
    let mut new_methods: Vec<MethodRaw> = Vec::with_capacity(method_tmp.len());
    for (final_idx, (m, old)) in method_tmp.iter().enumerate() {
        if let Some(o) = old {
            old_to_new_method[*o] = final_idx as u32;
        }
        new_methods.push(*m);
    }
    let mut helper_lookup: HashMap<(String, String), u32> = HashMap::new();
    for (mname, vtype, proto, name_idx) in &helper_added {
        let pos = new_methods
            .iter()
            .position(|m| m.class == helper_class_idx && m.proto == *proto && m.name == *name_idx)
            .ok_or_else(|| malformed("method helper hilang setelah sort"))?;
        helper_lookup.insert((mname.clone(), vtype.clone()), pos as u32);
    }

    Ok(Tables {
        new_strings,
        new_types,
        new_protos,
        new_fields,
        new_methods,
        new_type_lists,
        remaps: Remaps {
            str_map: old_to_new_str,
            type_map: old_to_new_type,
            proto_map: old_to_new_proto,
            field_map: old_to_new_field,
            method_map: old_to_new_method,
        },
        string_lookup,
        helper_lookup,
    })
}

// ── Parse item section lama → item model baru ────────────────────────────────

fn parse_section_items(
    raw: &DexRaw,
    m: &MapItemRaw,
    r: &Remaps,
    patched_codes: &HashMap<u32, PatchedCode>,
) -> Result<Vec<Item>, DexPatchError> {
    let data = raw.data;
    let mut items = Vec::with_capacity(m.size as usize);
    let mut pos = m.off as usize;
    let align = item_align(m.ty);
    for _ in 0..m.size {
        pos = align_up(pos, align);
        let off = pos;
        let (kind, len): (ItemKind, usize) = match m.ty {
            T_TYPE_LIST => {
                let n = u32_at(data, off)? as usize;
                let mut v = Vec::with_capacity(n);
                for i in 0..n {
                    let t = u16_at(data, off + 4 + i * 2)? as u32;
                    v.push(remap_idx(&r.type_map, t, "type")?);
                }
                (ItemKind::TypeList(v), 4 + 2 * n)
            }
            T_ANNOTATION_SET_REF_LIST | T_ANNOTATION_SET => {
                let n = u32_at(data, off)? as usize;
                let mut v = Vec::with_capacity(n);
                for i in 0..n {
                    v.push(u32_at(data, off + 4 + i * 4)?);
                }
                let kind = if m.ty == T_ANNOTATION_SET {
                    ItemKind::AnnotationSet(v)
                } else {
                    ItemKind::AnnotationSetRefList(v)
                };
                (kind, 4 + 4 * n)
            }
            T_CLASS_DATA => {
                let parsed = raw.parse_class_data_at(off as u32)?;
                let len = class_data_len(data, off)?;
                (ItemKind::ClassData(parsed), len)
            }
            T_CODE_ITEM => {
                let registers_size = u16_at(data, off)?;
                let ins_size = u16_at(data, off + 2)?;
                let outs_size = u16_at(data, off + 4)?;
                let tries_size = u16_at(data, off + 6)?;
                let debug_off_old = u32_at(data, off + 8)?;
                let insns_size = u32_at(data, off + 12)? as usize;
                let len = code_item_length(data, off)?;
                if let Some(pc) = patched_codes.get(&(off as u32)) {
                    (
                        ItemKind::Code(CodeItemBuild {
                            registers_size: pc.registers_size,
                            ins_size: pc.ins_size,
                            outs_size: pc.outs_size,
                            tries_size: 0,
                            debug_off_old: 0,
                            insns: pc.insns.clone(),
                            tail: Vec::new(),
                        }),
                        len,
                    )
                } else {
                    let mut ins = Vec::with_capacity(insns_size);
                    for i in 0..insns_size {
                        ins.push(u16_at(data, off + 16 + i * 2)?);
                    }
                    remap_insns(&mut ins, r).map_err(|e| malformed(format!("code_item @0x{off:x}: {e}")))?;
                    let tail = data[off + 16 + insns_size * 2..off + len].to_vec();
                    (
                        ItemKind::Code(CodeItemBuild {
                            registers_size,
                            ins_size,
                            outs_size,
                            tries_size,
                            debug_off_old,
                            insns: ins,
                            tail,
                        }),
                        len,
                    )
                }
            }
            T_STRING_DATA => {
                let len = string_data_len(data, off)?;
                (ItemKind::StringData(data[off..off + len].to_vec()), len)
            }
            T_DEBUG_INFO => {
                let (bytes, len) = remap_debug_info(data, off, r)?;
                (ItemKind::DebugInfo(bytes), len)
            }
            T_ANNOTATION => {
                let (bytes, len) = remap_annotation_item(data, off, r)?;
                (ItemKind::Annotation(bytes), len)
            }
            T_ENCODED_ARRAY => {
                let (bytes, len) = remap_encoded_array(data, off, r)?;
                (ItemKind::EncodedArray(bytes), len)
            }
            T_ANNOTATIONS_DIRECTORY => {
                let class_annotations_off = u32_at(data, off)?;
                let fields_n = u32_at(data, off + 4)? as usize;
                let methods_n = u32_at(data, off + 8)? as usize;
                let params_n = u32_at(data, off + 12)? as usize;
                let mut p = off + 16;
                let mut fields = Vec::with_capacity(fields_n);
                for _ in 0..fields_n {
                    let idx = u32_at(data, p)?;
                    let aoff = u32_at(data, p + 4)?;
                    fields.push((remap_idx(&r.field_map, idx, "field")?, aoff));
                    p += 8;
                }
                let mut methods = Vec::with_capacity(methods_n);
                for _ in 0..methods_n {
                    let idx = u32_at(data, p)?;
                    let aoff = u32_at(data, p + 4)?;
                    methods.push((remap_idx(&r.method_map, idx, "method")?, aoff));
                    p += 8;
                }
                let mut params = Vec::with_capacity(params_n);
                for _ in 0..params_n {
                    let idx = u32_at(data, p)?;
                    let aoff = u32_at(data, p + 4)?;
                    params.push((remap_idx(&r.method_map, idx, "method")?, aoff));
                    p += 8;
                }
                let len = p - off;
                (
                    ItemKind::AnnotationsDirectory(AnnotationsDirectory {
                        class_annotations_off,
                        fields,
                        methods,
                        params,
                    }),
                    len,
                )
            }
            T_CALL_SITE_ID => (ItemKind::CallSiteId(u32_at(data, off)?), 4),
            T_METHOD_HANDLE => {
                let mut b = [0u8; 8];
                b.copy_from_slice(data.get(off..off + 8).ok_or_else(|| malformed("method_handle terpotong"))?);
                let handle_type = u16::from_le_bytes([b[0], b[1]]);
                let field_idx = u16::from_le_bytes([b[4], b[5]]);
                let method_idx = u16::from_le_bytes([b[6], b[7]]);
                if handle_type <= 0x03 {
                    let nf = check_u16(remap_idx(&r.field_map, field_idx as u32, "field")?, "field handle")?;
                    b[4..6].copy_from_slice(&nf.to_le_bytes());
                } else if handle_type <= 0x08 {
                    let nm = check_u16(remap_idx(&r.method_map, method_idx as u32, "method")?, "method handle")?;
                    b[6..8].copy_from_slice(&nm.to_le_bytes());
                }
                (ItemKind::MethodHandle(b), 8)
            }
            T_HIDDENAPI => {
                let mut end = data.len();
                for other in &raw.map {
                    let o = other.off as usize;
                    if o > off && o < end {
                        end = o;
                    }
                }
                while end > off && data[end - 1] == 0 {
                    end -= 1;
                }
                (ItemKind::Hiddenapi(data[off..end].to_vec()), end - off)
            }
            other => return Err(unsupported(format!("map section type 0x{other:04x}"))),
        };
        items.push(Item { old_off: off as u32, kind });
        pos = off + len;
    }
    Ok(items)
}

fn class_data_len(data: &[u8], off: usize) -> Result<usize, DexPatchError> {
    let mut pos = off;
    let sf = read_uleb(data, &mut pos)? as usize;
    let inf = read_uleb(data, &mut pos)? as usize;
    let dm = read_uleb(data, &mut pos)? as usize;
    let vm = read_uleb(data, &mut pos)? as usize;
    for _ in 0..(sf + inf) {
        skip_uleb(data, &mut pos)?;
        skip_uleb(data, &mut pos)?;
    }
    for _ in 0..(dm + vm) {
        skip_uleb(data, &mut pos)?;
        skip_uleb(data, &mut pos)?;
        skip_uleb(data, &mut pos)?;
    }
    Ok(pos - off)
}

fn encode_class_data(cd: &ClassData, r: &Remaps, code_map: &HashMap<u32, u32>) -> Result<Vec<u8>, DexPatchError> {
    let mut out = Vec::new();
    write_uleb(&mut out, cd.static_fields.len() as u32);
    write_uleb(&mut out, cd.instance_fields.len() as u32);
    write_uleb(&mut out, cd.direct_methods.len() as u32);
    write_uleb(&mut out, cd.virtual_methods.len() as u32);
    for fields in [&cd.static_fields, &cd.instance_fields] {
        let mut prev = 0u32;
        for (idx, access) in fields {
            let new_idx = remap_idx(&r.field_map, *idx, "field")?;
            if new_idx < prev {
                return Err(malformed("urutan field class_data tidak monoton setelah remap"));
            }
            write_uleb(&mut out, new_idx - prev);
            write_uleb(&mut out, *access);
            prev = new_idx;
        }
    }
    for methods in [&cd.direct_methods, &cd.virtual_methods] {
        let mut prev = 0u32;
        for m in methods {
            let new_idx = remap_idx(&r.method_map, m.method_idx, "method")?;
            if new_idx < prev {
                return Err(malformed("urutan method class_data tidak monoton setelah remap"));
            }
            write_uleb(&mut out, new_idx - prev);
            write_uleb(&mut out, m.access);
            let code = if m.code_off == 0 {
                0
            } else {
                *code_map
                    .get(&m.code_off)
                    .ok_or_else(|| malformed(format!("code_off 0x{:x} tidak punya item baru", m.code_off)))?
            };
            write_uleb(&mut out, code);
            prev = new_idx;
        }
    }
    Ok(out)
}

fn item_len(kind: &ItemKind) -> usize {
    match kind {
        ItemKind::TypeList(v) => 4 + 2 * v.len(),
        ItemKind::AnnotationSetRefList(v) | ItemKind::AnnotationSet(v) => 4 + 4 * v.len(),
        ItemKind::ClassData(_) => 0, // pakai item_len_exact
        ItemKind::Code(c) => 16 + c.insns.len() * 2 + c.tail.len(),
        ItemKind::StringData(b) | ItemKind::DebugInfo(b) | ItemKind::Annotation(b) | ItemKind::EncodedArray(b) => b.len(),
        ItemKind::AnnotationsDirectory(d) => 16 + 8 * (d.fields.len() + d.methods.len() + d.params.len()),
        ItemKind::CallSiteId(_) => 4,
        ItemKind::MethodHandle(_) => 8,
        ItemKind::Hiddenapi(b) => b.len(),
    }
}

fn item_len_exact(kind: &ItemKind, r: &Remaps, code_map: &HashMap<u32, u32>) -> Result<usize, DexPatchError> {
    match kind {
        ItemKind::ClassData(cd) => Ok(encode_class_data(cd, r, code_map)?.len()),
        other => Ok(item_len(other)),
    }
}

fn build_item(
    kind: &ItemKind,
    old_to_new: &HashMap<u32, u32>,
    code_map: &HashMap<u32, u32>,
    r: &Remaps,
) -> Result<Vec<u8>, DexPatchError> {
    let m = |off: u32| -> Result<u32, DexPatchError> { map_off_or_zero(old_to_new, off) };
    let mut out = Vec::new();
    match kind {
        ItemKind::TypeList(v) => {
            put_u32(&mut out, v.len() as u32);
            for t in v {
                put_u16(&mut out, check_u16(*t, "type")?);
            }
        }
        ItemKind::AnnotationSetRefList(v) | ItemKind::AnnotationSet(v) => {
            put_u32(&mut out, v.len() as u32);
            for off in v {
                put_u32(&mut out, m(*off)?);
            }
        }
        ItemKind::ClassData(cd) => {
            out = encode_class_data(cd, r, code_map)?;
        }
        ItemKind::Code(c) => {
            put_u16(&mut out, c.registers_size);
            put_u16(&mut out, c.ins_size);
            put_u16(&mut out, c.outs_size);
            put_u16(&mut out, c.tries_size);
            put_u32(&mut out, m(c.debug_off_old)?);
            put_u32(&mut out, c.insns.len() as u32);
            for u in &c.insns {
                put_u16(&mut out, *u);
            }
            out.extend_from_slice(&c.tail);
        }
        ItemKind::StringData(b)
        | ItemKind::DebugInfo(b)
        | ItemKind::Annotation(b)
        | ItemKind::EncodedArray(b)
        | ItemKind::Hiddenapi(b) => out.extend_from_slice(b),
        ItemKind::AnnotationsDirectory(d) => {
            put_u32(&mut out, m(d.class_annotations_off)?);
            put_u32(&mut out, d.fields.len() as u32);
            put_u32(&mut out, d.methods.len() as u32);
            put_u32(&mut out, d.params.len() as u32);
            for (idx, off) in &d.fields {
                put_u32(&mut out, *idx);
                put_u32(&mut out, m(*off)?);
            }
            for (idx, off) in &d.methods {
                put_u32(&mut out, *idx);
                put_u32(&mut out, m(*off)?);
            }
            for (idx, off) in &d.params {
                put_u32(&mut out, *idx);
                put_u32(&mut out, m(*off)?);
            }
        }
        ItemKind::CallSiteId(off) => put_u32(&mut out, m(*off)?),
        ItemKind::MethodHandle(b) => out.extend_from_slice(b),
    }
    Ok(out)
}

// ── Multi-dex orchestrator ───────────────────────────────────────────────────

/// Satu entry ZIP: (nama entry, bytes).
pub type DexEntry = (String, Vec<u8>);

/// Patch semua entry `classes*.dex` (multi-dex) dengan daftar rule.
///
/// `entries` = daftar (nama entry, bytes) apa adanya dari ZIP. Entry non-dex
/// dikembalikan tanpa perubahan; dex yang dipatch diganti bytes-nya.
pub fn patch_dex_entries(
    entries: &[DexEntry],
    rules: &[PatchRule],
) -> Result<(Vec<DexEntry>, PatchReport), DexPatchError> {
    let mut out: Vec<(String, Vec<u8>)> = entries.to_vec();
    let mut report = PatchReport { rules_total: rules.len(), ..Default::default() };

    let mut dex_slots: Vec<(u32, usize)> = Vec::new();
    for (i, (name, _)) in entries.iter().enumerate() {
        if let Some(idx) = dex_entry_index(name) {
            dex_slots.push((idx, i));
        }
    }
    dex_slots.sort_by_key(|(i, _)| *i);

    let mut pending: Vec<usize> = Vec::new();
    let mut final_outcomes: Vec<Option<RuleOutcome>> = vec![None; rules.len()];
    for (ri, rule) in rules.iter().enumerate() {
        if rule.kind != "method_return" {
            final_outcomes[ri] = Some(RuleOutcome {
                rule_id: rule.id.clone(),
                patched: false,
                reason: Some(SKIP_FIELD_SET.to_string()),
                methods: 0,
            });
        } else if expected_return_desc(&rule.value_type).is_none() {
            final_outcomes[ri] = Some(RuleOutcome {
                rule_id: rule.id.clone(),
                patched: false,
                reason: Some(SKIP_UNSUPPORTED_RETURN_TYPE.to_string()),
                methods: 0,
            });
        } else {
            pending.push(ri);
        }
    }

    for (_dex_idx, slot) in &dex_slots {
        if pending.is_empty() {
            break;
        }
        let name = entries[*slot].0.clone();
        let bytes = &entries[*slot].1;
        if DexRaw::parse(bytes).is_err() {
            report.warnings.push(format!("{name}: bukan DEX valid — dilewati."));
            continue;
        }
        let sub_rules: Vec<PatchRule> = pending.iter().map(|&ri| rules[ri].clone()).collect();
        let res = patch_dex(bytes, &sub_rules)?;
        let mut still_pending = Vec::new();
        for (k, &ri) in pending.iter().enumerate() {
            let oc = &res.outcomes[k];
            if oc.patched {
                report.rules_patched += 1;
                report.patched_methods += oc.methods;
                if !report.dex_patched.contains(&name) {
                    report.dex_patched.push(name.clone());
                }
                final_outcomes[ri] = Some(oc.clone());
            } else if oc.reason.as_deref() == Some(SKIP_CLASS_NOT_FOUND) {
                still_pending.push(ri);
            } else {
                final_outcomes[ri] = Some(oc.clone());
            }
        }
        if res.changed {
            out[*slot].1 = res.bytes;
        }
        pending = still_pending;
    }
    for ri in pending {
        final_outcomes[ri] = Some(RuleOutcome {
            rule_id: rules[ri].id.clone(),
            patched: false,
            reason: Some(SKIP_CLASS_NOT_FOUND.to_string()),
            methods: 0,
        });
    }

    let mut field_set_count = 0usize;
    for (ri, rule) in rules.iter().enumerate() {
        let oc = final_outcomes[ri].as_ref().expect("semua rule punya outcome");
        if oc.patched {
            continue;
        }
        report.rules_skipped += 1;
        let reason = oc.reason.clone().unwrap_or_else(|| "unknown".to_string());
        report.skipped_reasons.push(format!("{}: {}", oc.rule_id, reason));
        match reason.as_str() {
            SKIP_FIELD_SET => {
                field_set_count += 1;
                report.warnings.push(format!(
                    "{}: field_set {}.{} tidak didukung Mode C (API 26–27) — dilewati; pakai LSPatch (API 28+) atau SDK manual.",
                    oc.rule_id, rule.class_name, rule.member
                ));
            }
            SKIP_NO_CODE => report
                .warnings
                .push(format!("{}: method abstract/native (tanpa code) — dilewati.", oc.rule_id)),
            SKIP_HAS_TRY => report
                .warnings
                .push(format!("{}: method punya try-catch — tidak didukung Mode C, dilewati.", oc.rule_id)),
            SKIP_UNSUPPORTED_RETURN_TYPE => report.warnings.push(format!(
                "{}: tipe return '{}' tidak didukung Mode C (hanya bool/int/long/float/String) — dilewati.",
                oc.rule_id, rule.value_type
            )),
            SKIP_CLASS_NOT_FOUND => report
                .warnings
                .push(format!("{}: class {} tidak ditemukan di classes*.dex — dilewati.", oc.rule_id, rule.class_name)),
            SKIP_METHOD_NOT_FOUND => report.warnings.push(format!(
                "{}: method {}.{} dengan tipe return '{}' tidak ditemukan — dilewati.",
                oc.rule_id, rule.class_name, rule.member, rule.value_type
            )),
            _ => {}
        }
    }
    if field_set_count > 0 {
        report.warnings.insert(
            0,
            format!(
                "{field_set_count} field_set rule tidak didukung di Mode C (API 26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set"
            ),
        );
    }
    report.outcomes = final_outcomes.into_iter().map(|o| o.expect("outcome terisi")).collect();
    Ok((out, report))
}

fn dex_entry_index(name: &str) -> Option<u32> {
    let rest = name.strip_prefix("classes")?.strip_suffix(".dex")?;
    if rest.is_empty() {
        return Some(1);
    }
    if !rest.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let n: u32 = rest.parse().ok()?;
    if n >= 2 {
        Some(n)
    } else {
        None
    }
}

// ── SHA-1 & Adler32 ──────────────────────────────────────────────────────────

fn sha1(data: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = Vec::with_capacity(data.len() + 72);
    msg.extend_from_slice(data);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in msg.as_chunks::<64>().0 {
        let mut w = [0u32; 80];
        for (i, word) in w.iter_mut().take(16).enumerate() {
            *word = u32::from_be_bytes([chunk[i * 4], chunk[i * 4 + 1], chunk[i * 4 + 2], chunk[i * 4 + 3]]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                _ => (b ^ c ^ d, 0xCA62C1D6),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
    }
    let mut out = [0u8; 20];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

fn adler32(data: &[u8]) -> u32 {
    const MOD: u32 = 65521;
    let mut a: u32 = 1;
    let mut b: u32 = 0;
    for &byte in data {
        a = (a + byte as u32) % MOD;
        b = (b + a) % MOD;
    }
    (b << 16) | a
}

/// Verifikasi checksum DEX: Adler32 (bytes 8..12 atas bytes[12..]) dan
/// SHA-1 signature (bytes 12..32 atas bytes[32..]) — dipakai injector untuk
/// memastikan hasil patch konsisten sebelum ditulis ke APK.
pub fn verify_dex_checksum(dex: &[u8]) -> bool {
    if dex.len() < 0x70 || &dex[0..4] != b"dex\n" {
        return false;
    }
    let stored_sum = u32::from_le_bytes([dex[8], dex[9], dex[10], dex[11]]);
    let stored_sig = &dex[12..32];
    adler32(&dex[12..]) == stored_sum && sha1(&dex[32..]).as_slice() == stored_sig
}

/// Apakah dex mendefinisikan class helper `TinkerHookRuntime`?
pub fn has_helper_class(dex: &[u8]) -> bool {
    match DexRaw::parse(dex) {
        Ok(raw) => raw
            .class_defs
            .iter()
            .any(|cd| raw.type_desc_is(cd.class_idx, HELPER_CLASS_DESC)),
        Err(_) => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const TARGET_DEX: &[u8] = include_bytes!("../tests/fixtures/dex_patch_target.dex");
    const OTHER_DEX: &[u8] = include_bytes!("../tests/fixtures/dex_patch_other.dex");

    fn rule(id: &str, class: &str, member: &str, vt: &str, value: Value) -> PatchRule {
        PatchRule {
            id: id.to_string(),
            kind: "method_return".to_string(),
            class_name: class.to_string(),
            member: member.to_string(),
            value_type: vt.to_string(),
            value,
        }
    }

    fn verify_checksums(dex: &[u8]) {
        assert_eq!(u32_at(dex, 0x20).unwrap() as usize, dex.len(), "file_size");
        let expect_sig = sha1(&dex[32..]);
        assert_eq!(&dex[12..32], &expect_sig, "SHA-1 signature harus cocok");
        let expect_sum = adler32(&dex[12..]);
        assert_eq!(u32_at(dex, 8).unwrap(), expect_sum, "Adler32 checksum harus cocok");
    }

    fn find_method_insns(dex: &[u8], class_desc: &str, name: &str) -> (Vec<u16>, u16, u16) {
        let raw = DexRaw::parse(dex).expect("dex hasil harus valid");
        for cd in &raw.class_defs {
            if !raw.type_desc_is(cd.class_idx, class_desc) {
                continue;
            }
            let cdata = raw.parse_class_data_at(cd.class_data_off).unwrap();
            for m in cdata.direct_methods.iter().chain(cdata.virtual_methods.iter()) {
                if raw.method_name_is(m.method_idx, name) {
                    let o = m.code_off as usize;
                    let n = u32_at(dex, o + 12).unwrap() as usize;
                    let insns = (0..n).map(|i| u16_at(dex, o + 16 + i * 2).unwrap()).collect();
                    return (insns, u16_at(dex, o).unwrap(), u16_at(dex, o + 2).unwrap());
                }
            }
        }
        panic!("method {class_desc}.{name} tidak ditemukan");
    }

    #[test]
    fn verify_checksum_detects_tampering_and_helper_class_lookup() {
        assert!(verify_dex_checksum(TARGET_DEX));
        let mut bad = TARGET_DEX.to_vec();
        bad[100] ^= 0xFF;
        assert!(!verify_dex_checksum(&bad), "byte diubah → checksum harus gagal");
        assert!(!verify_dex_checksum(b"bukan dex"));
        assert!(!has_helper_class(TARGET_DEX));
        // Patch menambah referensi method helper, bukan definisi class → tetap false.
        let out = patch_dex(TARGET_DEX, &[rule("rule_1", "com.example.target.Target", "answer", "int", json!(1))]).unwrap();
        assert!(verify_dex_checksum(&out.bytes));
        assert!(!has_helper_class(&out.bytes));
    }

    #[test]
    fn sha1_and_adler32_match_known_vectors() {
        assert_eq!(
            sha1(b"abc"),
            [0xa9, 0x99, 0x3e, 0x36, 0x47, 0x06, 0x81, 0x6a, 0xba, 0x3e, 0x25, 0x71, 0x78, 0x50, 0xc2, 0x6c, 0x9c, 0xd0, 0xd8, 0x9d]
        );
        assert_eq!(sha1(b""), [0xda, 0x39, 0xa3, 0xee, 0x5e, 0x6b, 0x4b, 0x0d, 0x32, 0x55, 0xbf, 0xef, 0x95, 0x60, 0x18, 0x90, 0xaf, 0xd8, 0x07, 0x09]);
        assert_eq!(adler32(b"Wikipedia"), 0x11E6_0398);
        assert_eq!(adler32(b""), 1);
    }

    #[test]
    fn mutf8_roundtrip_ascii_and_non_ascii() {
        for s in ["rule_1", "héllo", "日本語", "emoji 😀", "a\0b"] {
            let units = utf16_units(s);
            let raw = string_data_item(&units);
            let mut pos = 0;
            let n = read_uleb(&raw, &mut pos).unwrap() as usize;
            assert_eq!(n, units.len());
            let end = raw.len() - 1;
            assert_eq!(decode_mutf8(&raw[pos..end]).unwrap(), units);
        }
    }

    #[test]
    fn patches_int_method_with_helper_call_and_valid_checksums() {
        let r = rule("rule_1", "com.example.target.Target", "answer", "int", json!(16));
        let out = patch_dex(TARGET_DEX, &[r]).unwrap();
        assert!(out.changed);
        assert!(out.outcomes[0].patched);
        assert_eq!(out.outcomes[0].methods, 1);
        verify_checksums(&out.bytes);

        let raw = DexRaw::parse(&out.bytes).unwrap();
        // Helper class + method ada di tabel referensi.
        let helper_t = raw.types.iter().position(|&s| units_eq_ascii(&raw.strings[s as usize].units, HELPER_CLASS_DESC)).expect("helper type");
        let get_int_name = raw.strings.iter().position(|s| units_eq_ascii(&s.units, "getInt")).unwrap() as u32;
        let helper_method = raw
            .methods
            .iter()
            .find(|m| m.class == helper_t as u16 && m.name == get_int_name)
            .expect("method_id getInt");
        let helper_proto = &raw.protos[helper_method.proto as usize];
        assert!(raw.type_desc_is(helper_proto.ret, "I"));
        let params = raw.read_type_list(helper_proto.params_off).unwrap();
        assert_eq!(params.len(), 2);
        assert!(raw.type_desc_is(params[0], "Ljava/lang/String;"));
        assert!(raw.type_desc_is(params[1], "I"));
        // String rule_1 ada.
        let rule_str = raw.strings.iter().position(|s| units_eq_ascii(&s.units, "rule_1")).expect("string rule_1") as u32;

        // Method answer() sekarang: const-string v0, rule_1; const/16 v1, 16; invoke-static {v0,v1}, getInt; move-result v0; return v0
        let (insns, regs, ins) = find_method_insns(&out.bytes, "Lcom/example/target/Target;", "answer");
        assert!(regs >= 2 && ins == 0);
        assert_eq!(insns[0], 0x001A, "const-string v0");
        assert_eq!(insns[1] as u32, rule_str);
        assert_eq!(insns[2] & 0xFF, 0x13, "const/16 v1");
        assert_eq!(insns[2] >> 8, 1);
        assert_eq!(insns[3] as i16, 16);
        assert_eq!(insns[4] & 0xFF, 0x71, "invoke-static");
        assert_eq!((insns[4] >> 12) & 0xF, 2, "2 arg words");
        let midx = raw
            .methods
            .iter()
            .position(|m| m == helper_method)
            .unwrap();
        assert_eq!(insns[5] as usize, midx);
        assert_eq!(insns[6], 0x0010, "register pair v0, v1");
        assert_eq!(insns[7], 0x000A, "move-result v0");
        assert_eq!(insns[8], 0x000F, "return v0");
    }

    #[test]
    fn patches_bool_long_float_and_string_returns() {
        let rules = vec![
            rule("rule_1", "com.example.target.Target", "flag", "bool", json!(true)),
            rule("rule_2", "com.example.target.Target", "big", "long", json!(1234567890123i64)),
            rule("rule_3", "com.example.target.Target", "ratio", "float", json!(2.5)),
            rule("rule_4", "com.example.target.Target", "name", "string", json!("halo")),
        ];
        let out = patch_dex(TARGET_DEX, &rules).unwrap();
        assert!(out.changed);
        for (i, oc) in out.outcomes.iter().enumerate() {
            assert!(oc.patched, "rule {} harus patched: {:?}", i + 1, oc);
        }
        verify_checksums(&out.bytes);

        // bool: const-string v0; const/4 v1, 1; invoke-static {v0,v1}; move-result; return
        let (ins, regs, _) = find_method_insns(&out.bytes, "Lcom/example/target/Target;", "flag");
        assert!(regs >= 2);
        assert_eq!(ins[0], 0x001A);
        assert_eq!(ins[2], 0x1112, "const/4 v1, 1");
        assert_eq!(ins[3] & 0xFF, 0x71);
        assert_eq!((ins[3] >> 12) & 0xF, 2);
        assert_eq!(ins[5], 0x0010);
        assert_eq!(ins[6], 0x000A);
        assert_eq!(ins[7], 0x000F);

        // long: invoke 3 arg words, move-result-wide, return-wide
        let (ins, regs, _) = find_method_insns(&out.bytes, "Lcom/example/target/Target;", "big");
        assert!(regs >= 3);
        let inv = ins.iter().position(|&u| u & 0xFF == 0x71).expect("invoke-static");
        assert_eq!((ins[inv] >> 12) & 0xF, 3, "long butuh 3 word arg");
        assert!(ins.windows(2).any(|w| w == [0x000B, 0x0010]), "move-result-wide + return-wide");

        // string: dua const-string (key + default) lalu invoke, move-result-object, return-object
        let (ins, _, _) = find_method_insns(&out.bytes, "Lcom/example/target/Target;", "name");
        assert_eq!(ins[0], 0x001A);
        assert_eq!(ins[2], 0x011A, "const-string v1, default");
        assert_eq!(ins[4] & 0xFF, 0x71);
        assert_eq!(ins[6], 0x0010);
        assert_eq!(ins[7], 0x000C);
        assert_eq!(ins[8], 0x0011);
    }

    #[test]
    fn skips_abstract_native_trycatch_unsupported_and_missing_with_reasons() {
        let rules = vec![
            rule("rule_1", "com.example.target.Target$Abs", "x", "int", json!(1)),
            rule("rule_2", "com.example.target.Target", "nat", "int", json!(1)),
            rule("rule_3", "com.example.target.Target", "withTry", "int", json!(1)),
            rule("rule_4", "com.example.target.Target", "dbl", "double", json!(1.0)),
            rule("rule_5", "com.example.target.Target", "tidakAda", "int", json!(1)),
            rule("rule_6", "com.example.missing.Kelas", "x", "int", json!(1)),
            rule("rule_7", "com.example.target.Target", "answer", "string", json!("x")),
        ];
        let out = patch_dex(TARGET_DEX, &rules).unwrap();
        assert!(!out.changed, "tidak ada yang bisa dipatch");
        let reasons: Vec<_> = out.outcomes.iter().map(|o| o.reason.clone().unwrap()).collect();
        assert_eq!(reasons[0], SKIP_NO_CODE);
        assert_eq!(reasons[1], SKIP_NO_CODE);
        assert_eq!(reasons[2], SKIP_HAS_TRY);
        assert_eq!(reasons[3], SKIP_UNSUPPORTED_RETURN_TYPE);
        assert_eq!(reasons[4], SKIP_METHOD_NOT_FOUND);
        assert_eq!(reasons[5], SKIP_CLASS_NOT_FOUND);
        assert_eq!(reasons[6], SKIP_METHOD_NOT_FOUND);
        assert!(out.outcomes.iter().all(|o| !o.patched));
    }

    #[test]
    fn patches_all_overloads_with_matching_return_type_only() {
        let r = rule("rule_1", "com.example.target.Target", "overloaded", "int", json!(9));
        let out = patch_dex(TARGET_DEX, &[r]).unwrap();
        assert!(out.outcomes[0].patched);
        assert_eq!(out.outcomes[0].methods, 2, "dua overload int sama-sama dipatch");
        verify_checksums(&out.bytes);
    }

    #[test]
    fn patches_method_with_parameters_and_wide_parameter() {
        let rules = vec![
            rule("rule_1", "com.example.target.Target", "withParam", "int", json!(3)),
            rule("rule_2", "com.example.target.Target", "withWideParam", "int", json!(4)),
        ];
        let out = patch_dex(TARGET_DEX, &rules).unwrap();
        assert!(out.outcomes.iter().all(|o| o.patched));
        verify_checksums(&out.bytes);
        let (_, regs, ins) = find_method_insns(&out.bytes, "Lcom/example/target/Target;", "withParam");
        assert!(regs >= ins && regs >= 2);
    }

    #[test]
    fn multi_dex_patches_class_in_second_dex_and_reports() {
        let entries = vec![
            ("classes.dex".to_string(), TARGET_DEX.to_vec()),
            ("classes2.dex".to_string(), OTHER_DEX.to_vec()),
            ("resources.arsc".to_string(), b"ARSC".to_vec()),
        ];
        let rules = vec![
            rule("rule_1", "com.example.other.Other", "value", "int", json!(77)),
            rule("rule_2", "com.example.target.Target", "answer", "int", json!(16)),
            rule("rule_3", "com.example.target.Target", "flag", "bool", json!(true)),
        ];
        let (out, report) = patch_dex_entries(&entries, &rules).unwrap();
        assert_eq!(report.rules_total, 3);
        assert_eq!(report.rules_patched, 3);
        assert_eq!(report.rules_skipped, 0);
        assert_eq!(report.patched_methods, 3);
        assert_eq!(report.dex_patched, vec!["classes.dex".to_string(), "classes2.dex".to_string()]);
        assert_ne!(out[0].1, entries[0].1, "classes.dex berubah (rule_2/rule_3)");
        assert_ne!(out[1].1, entries[1].1, "classes2.dex berubah (rule_1)");
        assert_eq!(out[2].1, entries[2].1, "entry non-dex tidak berubah");
    }

    #[test]
    fn multi_dex_field_set_is_skipped_with_warning_and_method_return_continues() {
        let entries = vec![
            ("classes.dex".to_string(), TARGET_DEX.to_vec()),
            ("classes2.dex".to_string(), OTHER_DEX.to_vec()),
        ];
        let mut field_rule = rule("rule_2", "com.example.target.Target", "flag", "bool", json!(true));
        field_rule.kind = "field_set".to_string();
        let rules = vec![rule("rule_1", "com.example.other.Other", "value", "int", json!(77)), field_rule];
        let (out, report) = patch_dex_entries(&entries, &rules).unwrap();
        assert_eq!(report.rules_patched, 1);
        assert_eq!(report.rules_skipped, 1);
        assert_eq!(report.skipped_reasons, vec!["rule_2: field_set_unsupported".to_string()]);
        assert!(report.warnings[0].contains("1 field_set rule tidak didukung di Mode C"));
        assert_eq!(out[0].1, entries[0].1, "classes.dex tidak berubah (hanya field_set di sini)");
        assert_ne!(out[1].1, entries[1].1, "classes2.dex berubah (method_return)");
    }

    #[test]
    fn patched_dex_remaps_existing_indices_consistently() {
        // Patch satu rule yang menyisipkan string/type/proto/method di tengah
        // tabel; seluruh referensi lama harus tetap menunjuk ke nama yang sama.
        let before = DexRaw::parse(TARGET_DEX).unwrap();
        let r = rule("rule_1", "com.example.target.Target", "answer", "int", json!(16));
        let out = patch_dex(TARGET_DEX, &[r]).unwrap();
        let after = DexRaw::parse(&out.bytes).unwrap();
        assert!(after.strings.len() > before.strings.len());
        assert!(after.methods.len() > before.methods.len());
        // Setiap method lama harus masih ada dengan (class descriptor, nama, proto) sama.
        for (i, m) in before.methods.iter().enumerate() {
            let new_i = after
                .methods
                .iter()
                .position(|x| {
                    after.type_desc(x.class as u32) == before.type_desc(m.class as u32)
                        && units_eq_ascii(&after.strings[x.name as usize].units, &String::from_utf16_lossy(&before.strings[m.name as usize].units))
                        && after.type_desc(after.protos[x.proto as usize].ret) == before.type_desc(before.protos[m.proto as usize].ret)
                })
                .unwrap_or_else(|| panic!("method lama #{i} hilang setelah remap"));
            let _ = new_i;
        }
        // Class_def Target masih menunjuk class_data yang sama isinya (jumlah method).
        let find_target = |raw: &DexRaw| {
            raw.class_defs
                .iter()
                .find(|cd| raw.type_desc_is(cd.class_idx, "Lcom/example/target/Target;"))
                .map(|cd| raw.parse_class_data_at(cd.class_data_off).unwrap())
                .unwrap()
        };
        let cb = find_target(&before);
        let ca = find_target(&after);
        assert_eq!(cb.direct_methods.len(), ca.direct_methods.len());
        assert_eq!(cb.virtual_methods.len(), ca.virtual_methods.len());
        // Nama method di class_data tetap sama setelah remap.
        for (mb, ma) in cb.direct_methods.iter().zip(ca.direct_methods.iter()) {
            let nb = &before.strings[before.methods[mb.method_idx as usize].name as usize].units;
            let na = &after.strings[after.methods[ma.method_idx as usize].name as usize].units;
            assert_eq!(nb, na);
        }
    }
    #[test]
    fn class_data_field_diffs_reset_between_static_and_instance_fields() {
        // class_data: 1 static field (diff 3 → idx 3), 2 instance field
        // (diff 0 → idx 0, diff 1 → idx 1). Akumulator diff instance HARUS
        // mulai dari 0, bukan lanjut dari static (regresi Rev G.2.1:
        // field index instance bergeser melewati field_ids_size).
        let bytes = [1u8, 2, 0, 0, 3, 0x08, 0, 0, 1, 0];
        let raw = DexRaw {
            data: &bytes,
            magic: *b"dex\n035\0",
            strings: vec![],
            types: vec![],
            protos: vec![],
            fields: vec![],
            methods: vec![],
            class_defs: vec![],
            map: vec![],
        };
        let cd = raw.parse_class_data_at(0).unwrap();
        assert_eq!(cd.static_fields, vec![(3, 0x08)]);
        assert_eq!(cd.instance_fields, vec![(0, 0), (1, 0)]);
    }

    #[test]
    fn opcode_format_table_matches_dalvik_widths_for_move_family_and_key_ops() {
        use super::{fmt_units, opcode_format};
        // move family: 12x = 1 unit, 22x = 2 unit, 32x = 3 unit.
        for (op, units) in [
            (0x01u8, 1usize), (0x02, 2), (0x03, 3),
            (0x04, 1), (0x05, 2), (0x06, 3),
            (0x07, 1), (0x08, 2), (0x09, 3),
        ] {
            assert_eq!(fmt_units(opcode_format(op)), units, "opcode 0x{op:02x}");
        }
        // Opcode lain yang mudah salah lebar.
        for (op, units) in [
            (0x0eu8, 1usize), (0x12, 1), (0x13, 2), (0x14, 3), (0x15, 2), (0x16, 2), (0x17, 3), (0x18, 5), (0x19, 2),
            (0x1a, 2), (0x1b, 3), (0x1c, 2), (0x1f, 2), (0x20, 2), (0x22, 2), (0x23, 2), (0x24, 3), (0x25, 3), (0x26, 3),
            (0x28, 1), (0x29, 2), (0x2a, 3), (0x2b, 3), (0x2c, 3), (0x2d, 2), (0x32, 2), (0x38, 2),
            (0x44, 2), (0x52, 2), (0x60, 2), (0x6e, 3), (0x74, 3), (0x7b, 1), (0x90, 2), (0xb0, 1), (0xd0, 2), (0xd8, 2),
            (0xfa, 4), (0xfb, 4), (0xfc, 3), (0xfd, 3), (0xfe, 2), (0xff, 2),
        ] {
            assert_eq!(fmt_units(opcode_format(op)), units, "opcode 0x{op:02x}");
        }
    }
}
