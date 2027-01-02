//! Rev G.1 — parser + editor + serializer **binary AndroidManifest.xml (AXML)**.
//!
//! Dipakai `modbridge_injector` untuk menyuntikkan provider, meta-data schema,
//! dan atribut LSPatch (`appComponentFactory`, `debuggable`, `minSdkVersion`)
//! ke APK target tanpa aapt2 / tanpa decompile bytecode.
//!
//! Cakupan (sengaja minimal tapi lengkap untuk manifest):
//! - parse string pool (UTF-8 & UTF-16), resource map, namespace, start/end
//!   element, CDATA → DOM [`Document`];
//! - edit DOM lewat helper (set/tambah atribut, tambah child `<provider>` /
//!   `<meta-data>`, baca `package` / `minSdkVersion` / `appComponentFactory`);
//! - serialize ulang: string pool UTF-8 baru (string ber-resource-id ditaruh
//!   di depan + resource map, seperti aapt2), node ditulis ulang.
//!
//! Semua pembacaan lewat helper checked (`u16_at`/`u32_at`/`slice`) — input
//! rusak → `Err(String)`, tidak pernah panic. Tidak ada dukungan style/`styleCount`
//! > 0 pada output (manifest tidak memakainya; saat parse style diabaikan).

use std::collections::{BTreeMap, HashMap};

pub const NO_INDEX: u32 = 0xFFFF_FFFF;
pub const ANDROID_NS: &str = "http://schemas.android.com/apk/res/android";

const RES_STRING_POOL_TYPE: u16 = 0x0001;
const RES_XML_TYPE: u16 = 0x0003;
const RES_XML_START_NAMESPACE_TYPE: u16 = 0x0100;
const RES_XML_END_NAMESPACE_TYPE: u16 = 0x0101;
const RES_XML_START_ELEMENT_TYPE: u16 = 0x0102;
const RES_XML_END_ELEMENT_TYPE: u16 = 0x0103;
const RES_XML_CDATA_TYPE: u16 = 0x0104;
const RES_XML_RESOURCE_MAP_TYPE: u16 = 0x0180;

const TYPE_NULL: u8 = 0x00;
const TYPE_STRING: u8 = 0x03;
const TYPE_INT_DEC: u8 = 0x10;
const TYPE_INT_HEX: u8 = 0x11;
const TYPE_INT_BOOLEAN: u8 = 0x12;

/// Atribut `android:` yang dipakai injector → resource id (diverifikasi dari
/// `android.R$attr` platform android-35; id publik stabil antar versi).
pub fn android_attr_res_id(name: &str) -> Option<u32> {
    Some(match name {
        "label" => 0x0101_0001,
        "icon" => 0x0101_0002,
        "name" => 0x0101_0003,
        "permission" => 0x0101_0006,
        "enabled" => 0x0101_000e,
        "debuggable" => 0x0101_000f,
        "exported" => 0x0101_0010,
        "process" => 0x0101_0011,
        "multiprocess" => 0x0101_0013,
        "authorities" => 0x0101_0018,
        "initOrder" => 0x0101_001a,
        "grantUriPermissions" => 0x0101_001b,
        "description" => 0x0101_0020,
        "value" => 0x0101_0024,
        "resource" => 0x0101_0025,
        "versionCode" => 0x0101_021b,
        "versionName" => 0x0101_021c,
        "minSdkVersion" => 0x0101_020c,
        "targetSdkVersion" => 0x0101_0270,
        "appComponentFactory" => 0x0101_057a,
        "directBootAware" => 0x0101_0505,
        _ => return None,
    })
}

/// Nilai atribut AXML (subset yang dipahami + raw untuk tipe lain).
#[derive(Debug, Clone, PartialEq)]
pub enum AttrValue {
    Str(String),
    Int(i32),
    Bool(bool),
    /// Tipe lain dipertahankan apa adanya (reference/float/dll) saat roundtrip.
    Raw { data_type: u8, data: u32 },
}

#[derive(Debug, Clone, PartialEq)]
pub struct Attr {
    pub ns: Option<String>,
    pub name: String,
    /// `rawValue` asli (string) bila ada.
    pub raw: Option<String>,
    pub value: AttrValue,
}

impl Attr {
    pub fn is_android(&self) -> bool {
        self.ns.as_deref() == Some(ANDROID_NS)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Node {
    StartNamespace {
        line: u32,
        prefix: String,
        uri: String,
    },
    EndNamespace {
        line: u32,
        prefix: String,
        uri: String,
    },
    StartElement {
        line: u32,
        ns: Option<String>,
        name: String,
        attrs: Vec<Attr>,
    },
    EndElement {
        line: u32,
        ns: Option<String>,
        name: String,
    },
    Cdata {
        line: u32,
        text: String,
        value: AttrValue,
    },
}

/// DOM dokumen AXML + peta string → resource id (dari resource map asli).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Document {
    pub nodes: Vec<Node>,
    pub res_ids: BTreeMap<String, u32>,
}

// ── Checked readers ──────────────────────────────────────────────────────────

fn u16_at(bytes: &[u8], off: usize) -> Result<u16, String> {
    let end = off.checked_add(2).ok_or_else(|| "offset overflow".to_string())?;
    if end > bytes.len() {
        return Err(format!("baca u16 di luar batas (off={off}, len={})", bytes.len()));
    }
    Ok(u16::from_le_bytes([bytes[off], bytes[off + 1]]))
}

fn u32_at(bytes: &[u8], off: usize) -> Result<u32, String> {
    let end = off.checked_add(4).ok_or_else(|| "offset overflow".to_string())?;
    if end > bytes.len() {
        return Err(format!("baca u32 di luar batas (off={off}, len={})", bytes.len()));
    }
    Ok(u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]))
}

fn slice(bytes: &[u8], off: usize, len: usize) -> Result<&[u8], String> {
    let end = off.checked_add(len).ok_or_else(|| "offset overflow".to_string())?;
    if end > bytes.len() {
        return Err(format!("slice di luar batas (off={off}, len={len}, total={})", bytes.len()));
    }
    Ok(&bytes[off..end])
}

// ── String pool ──────────────────────────────────────────────────────────────

fn decode_len8(bytes: &[u8], pos: &mut usize) -> Result<usize, String> {
    let b0 = *slice(bytes, *pos, 1)?.first().unwrap() as usize;
    *pos += 1;
    if b0 & 0x80 != 0 {
        let b1 = *slice(bytes, *pos, 1)?.first().unwrap() as usize;
        *pos += 1;
        Ok(((b0 & 0x7f) << 8) | b1)
    } else {
        Ok(b0)
    }
}

fn decode_len16(bytes: &[u8], pos: &mut usize) -> Result<usize, String> {
    let w0 = u16_at(bytes, *pos)? as usize;
    *pos += 2;
    if w0 & 0x8000 != 0 {
        let w1 = u16_at(bytes, *pos)? as usize;
        *pos += 2;
        Ok(((w0 & 0x7fff) << 16) | w1)
    } else {
        Ok(w0)
    }
}

fn parse_string_pool(chunk: &[u8]) -> Result<Vec<String>, String> {
    if chunk.len() < 28 {
        return Err("string pool terlalu pendek".to_string());
    }
    let header_size = u16_at(chunk, 2)? as usize;
    let size = u32_at(chunk, 4)? as usize;
    if size > chunk.len() || header_size < 28 || header_size > size {
        return Err("header string pool tidak valid".to_string());
    }
    let string_count = u32_at(chunk, 8)? as usize;
    let style_count = u32_at(chunk, 12)? as usize;
    let flags = u32_at(chunk, 16)?;
    let strings_start = u32_at(chunk, 20)? as usize;
    let is_utf8 = flags & 0x100 != 0;
    if string_count > 1_000_000 || style_count > 1_000_000 {
        return Err("jumlah string pool tidak wajar".to_string());
    }
    let offsets_start = header_size;
    let offsets_bytes = string_count
        .checked_mul(4)
        .and_then(|n| n.checked_add(style_count.checked_mul(4)?))
        .ok_or_else(|| "offset string pool overflow".to_string())?;
    if offsets_start + offsets_bytes > size {
        return Err("tabel offset string pool di luar chunk".to_string());
    }
    let data = &chunk[..size];
    let mut out = Vec::with_capacity(string_count);
    for i in 0..string_count {
        let rel = u32_at(data, offsets_start + i * 4)? as usize;
        let start = strings_start
            .checked_add(rel)
            .ok_or_else(|| "offset string overflow".to_string())?;
        if start >= size {
            return Err(format!("string #{i} di luar string pool"));
        }
        let mut pos = start;
        if is_utf8 {
            let _utf16_len = decode_len8(data, &mut pos)?;
            let byte_len = decode_len8(data, &mut pos)?;
            let bytes = slice(data, pos, byte_len)?;
            let s = String::from_utf8_lossy(bytes).into_owned();
            out.push(s);
        } else {
            let unit_len = decode_len16(data, &mut pos)?;
            let byte_len = unit_len.checked_mul(2).ok_or_else(|| "panjang string overflow".to_string())?;
            let bytes = slice(data, pos, byte_len)?;
            let mut units: Vec<u16> = Vec::with_capacity(unit_len);
            let mut i = 0;
            while i + 2 <= bytes.len() {
                units.push(u16::from_le_bytes([bytes[i], bytes[i + 1]]));
                i += 2;
            }
            out.push(String::from_utf16_lossy(&units));
        }
    }
    Ok(out)
}

fn encode_len8(out: &mut Vec<u8>, len: usize) {
    if len > 0x7f {
        out.push(((len >> 8) as u8) | 0x80);
        out.push((len & 0xff) as u8);
    } else {
        out.push(len as u8);
    }
}

fn build_string_pool(strings: &[String]) -> Vec<u8> {
    let mut data: Vec<u8> = Vec::new();
    let mut offsets: Vec<u32> = Vec::with_capacity(strings.len());
    for s in strings {
        offsets.push(data.len() as u32);
        let utf16_len = s.encode_utf16().count();
        let utf8 = s.as_bytes();
        encode_len8(&mut data, utf16_len);
        encode_len8(&mut data, utf8.len());
        data.extend_from_slice(utf8);
        data.push(0);
    }
    while !data.len().is_multiple_of(4) {
        data.push(0);
    }
    let header_size = 28usize;
    let strings_start = header_size + offsets.len() * 4;
    let size = strings_start + data.len();
    let mut out = Vec::with_capacity(size);
    out.extend_from_slice(&RES_STRING_POOL_TYPE.to_le_bytes());
    out.extend_from_slice(&(header_size as u16).to_le_bytes());
    out.extend_from_slice(&(size as u32).to_le_bytes());
    out.extend_from_slice(&(strings.len() as u32).to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes()); // styleCount
    out.extend_from_slice(&0x100u32.to_le_bytes()); // UTF8_FLAG
    out.extend_from_slice(&(strings_start as u32).to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes()); // stylesStart
    for off in &offsets {
        out.extend_from_slice(&off.to_le_bytes());
    }
    out.extend_from_slice(&data);
    out
}

// ── Parser ───────────────────────────────────────────────────────────────────

fn parse_attr_value(data_type: u8, data: u32, raw: Option<&str>, strings: &[String]) -> AttrValue {
    match data_type {
        TYPE_STRING => {
            let s = strings.get(data as usize).cloned().or_else(|| raw.map(|r| r.to_string())).unwrap_or_default();
            AttrValue::Str(s)
        }
        TYPE_INT_DEC | TYPE_INT_HEX => AttrValue::Int(data as i32),
        TYPE_INT_BOOLEAN => AttrValue::Bool(data != 0),
        TYPE_NULL if raw.is_some() => AttrValue::Str(raw.unwrap_or_default().to_string()),
        _ => AttrValue::Raw { data_type, data },
    }
}

/// Parse dokumen AXML penuh. `Err` untuk input rusak (tanpa panic).
pub fn parse(bytes: &[u8]) -> Result<Document, String> {
    if bytes.len() < 8 {
        return Err("AXML terlalu pendek".to_string());
    }
    let top_type = u16_at(bytes, 0)?;
    if top_type != RES_XML_TYPE {
        return Err(format!("bukan AXML (tipe chunk 0x{top_type:04x}, harus 0x0003)"));
    }
    let top_header = u16_at(bytes, 2)? as usize;
    let top_size = u32_at(bytes, 4)? as usize;
    if top_header < 8 || top_size < top_header || top_size > bytes.len() {
        return Err("header AXML tidak valid".to_string());
    }

    let mut strings: Vec<String> = Vec::new();
    let mut res_ids: BTreeMap<String, u32> = BTreeMap::new();
    let mut nodes: Vec<Node> = Vec::new();

    let mut off = top_header;
    while off + 8 <= top_size {
        let ctype = u16_at(bytes, off)?;
        let header_size = u16_at(bytes, off + 2)? as usize;
        let size = u32_at(bytes, off + 4)? as usize;
        if header_size < 8 || size < header_size || off.checked_add(size).map(|e| e > top_size).unwrap_or(true) {
            return Err(format!("chunk 0x{ctype:04x} di offset {off} tidak valid"));
        }
        let chunk = &bytes[off..off + size];
        match ctype {
            RES_STRING_POOL_TYPE => {
                strings = parse_string_pool(chunk)?;
            }
            RES_XML_RESOURCE_MAP_TYPE => {
                let count = (size - header_size) / 4;
                for i in 0..count {
                    let id = u32_at(chunk, header_size + i * 4)?;
                    if let Some(s) = strings.get(i) {
                        if id != 0 {
                            res_ids.insert(s.clone(), id);
                        }
                    }
                }
            }
            RES_XML_START_NAMESPACE_TYPE | RES_XML_END_NAMESPACE_TYPE => {
                if size < 24 {
                    return Err("chunk namespace terlalu pendek".to_string());
                }
                let line = u32_at(chunk, 8)?;
                let prefix = string_at(&strings, u32_at(chunk, 16)?)?;
                let uri = string_at(&strings, u32_at(chunk, 20)?)?;
                if ctype == RES_XML_START_NAMESPACE_TYPE {
                    nodes.push(Node::StartNamespace { line, prefix, uri });
                } else {
                    nodes.push(Node::EndNamespace { line, prefix, uri });
                }
            }
            RES_XML_START_ELEMENT_TYPE => {
                if size < 36 {
                    return Err("chunk start element terlalu pendek".to_string());
                }
                let line = u32_at(chunk, 8)?;
                let ns = opt_string_at(&strings, u32_at(chunk, 16)?)?;
                let name = string_at(&strings, u32_at(chunk, 20)?)?;
                let attr_start = u16_at(chunk, 24)? as usize;
                let attr_size = u16_at(chunk, 26)? as usize;
                let attr_count = u16_at(chunk, 28)? as usize;
                if attr_size < 20 {
                    return Err("ukuran atribut AXML tidak valid".to_string());
                }
                let base = 16 + attr_start; // relatif ke awal chunk (header node = 16 byte)
                let mut attrs = Vec::with_capacity(attr_count);
                for i in 0..attr_count {
                    let a = base + i * attr_size;
                    if a + 20 > size {
                        return Err("atribut AXML di luar chunk".to_string());
                    }
                    let ans = opt_string_at(&strings, u32_at(chunk, a)?)?;
                    let aname = string_at(&strings, u32_at(chunk, a + 4)?)?;
                    let raw_idx = u32_at(chunk, a + 8)?;
                    let raw = opt_string_at(&strings, raw_idx)?;
                    let data_type = *slice(chunk, a + 15, 1)?.first().unwrap();
                    let data = u32_at(chunk, a + 16)?;
                    let value = parse_attr_value(data_type, data, raw.as_deref(), &strings);
                    attrs.push(Attr { ns: ans, name: aname, raw, value });
                }
                nodes.push(Node::StartElement { line, ns, name, attrs });
            }
            RES_XML_END_ELEMENT_TYPE => {
                if size < 24 {
                    return Err("chunk end element terlalu pendek".to_string());
                }
                let line = u32_at(chunk, 8)?;
                let ns = opt_string_at(&strings, u32_at(chunk, 16)?)?;
                let name = string_at(&strings, u32_at(chunk, 20)?)?;
                nodes.push(Node::EndElement { line, ns, name });
            }
            RES_XML_CDATA_TYPE => {
                if size < 28 {
                    return Err("chunk CDATA terlalu pendek".to_string());
                }
                let line = u32_at(chunk, 8)?;
                let text = string_at(&strings, u32_at(chunk, 16)?)?;
                let data_type = *slice(chunk, 23, 1)?.first().unwrap();
                let data = u32_at(chunk, 24)?;
                let value = parse_attr_value(data_type, data, Some(&text), &strings);
                nodes.push(Node::Cdata { line, text, value });
            }
            _ => {
                // chunk tak dikenal → lewati (aman: ukuran sudah divalidasi)
            }
        }
        off += size;
    }

    if nodes.is_empty() {
        return Err("AXML tidak punya node elemen".to_string());
    }
    Ok(Document { nodes, res_ids })
}

fn string_at(strings: &[String], idx: u32) -> Result<String, String> {
    if idx == NO_INDEX {
        return Ok(String::new());
    }
    strings
        .get(idx as usize)
        .cloned()
        .ok_or_else(|| format!("indeks string {idx} di luar string pool ({})", strings.len()))
}

fn opt_string_at(strings: &[String], idx: u32) -> Result<Option<String>, String> {
    if idx == NO_INDEX {
        return Ok(None);
    }
    strings.get(idx as usize).cloned().map(Some).ok_or_else(|| {
        format!("indeks string {idx} di luar string pool ({})", strings.len())
    })
}

// ── Serializer ───────────────────────────────────────────────────────────────

fn collect_node_strings(node: &Node, out: &mut Vec<String>) {
    let mut push = |s: &str| {
        if !s.is_empty() {
            out.push(s.to_string());
        }
    };
    match node {
        Node::StartNamespace { prefix, uri, .. } | Node::EndNamespace { prefix, uri, .. } => {
            push(prefix);
            push(uri);
        }
        Node::StartElement { ns, name, attrs, .. } => {
            if let Some(n) = ns {
                push(n);
            }
            push(name);
            for a in attrs {
                if let Some(n) = &a.ns {
                    push(n);
                }
                push(&a.name);
                if let Some(r) = &a.raw {
                    push(r);
                }
                if let AttrValue::Str(v) = &a.value {
                    push(v);
                }
            }
        }
        Node::EndElement { ns, name, .. } => {
            if let Some(n) = ns {
                push(n);
            }
            push(name);
        }
        Node::Cdata { text, .. } => push(text),
    }
}

/// Serialize DOM → AXML biner (string pool UTF-8 baru + resource map).
pub fn serialize(doc: &Document) -> Vec<u8> {
    // 1. Kumpulkan semua string yang dipakai (urutan kemunculan).
    let mut used: Vec<String> = Vec::new();
    for node in &doc.nodes {
        collect_node_strings(node, &mut used);
    }
    // 2. String ber-resource-id di depan (resource map = prefix string pool).
    let mut mapped: Vec<(String, u32)> = Vec::new();
    let mut seen: HashMap<String, u32> = HashMap::new();
    let mut candidates: BTreeMap<String, u32> = doc.res_ids.clone();
    for s in &used {
        if let Some(id) = android_attr_res_id(s) {
            candidates.entry(s.clone()).or_insert(id);
        }
    }
    for (s, id) in &candidates {
        if used.iter().any(|u| u == s) {
            mapped.push((s.clone(), *id));
        }
    }
    mapped.sort_by_key(|(_, id)| *id);
    let mut strings: Vec<String> = Vec::new();
    for (s, _) in &mapped {
        if !strings.contains(s) {
            seen.insert(s.clone(), strings.len() as u32);
            strings.push(s.clone());
        }
    }
    let mut res_map: Vec<u32> = Vec::new();
    for s in &strings {
        res_map.push(doc.res_ids.get(s).copied().or_else(|| android_attr_res_id(s)).unwrap_or(0));
    }
    for s in &used {
        if !seen.contains_key(s) {
            seen.insert(s.clone(), strings.len() as u32);
            strings.push(s.clone());
        }
    }

    let idx = |s: &str| -> u32 { seen.get(s).copied().unwrap_or(NO_INDEX) };
    let opt_idx = |s: &Option<String>| -> u32 { s.as_deref().map(idx).unwrap_or(NO_INDEX) };

    // 3. Body: string pool + resource map + nodes.
    let mut body: Vec<u8> = Vec::new();
    body.extend_from_slice(&build_string_pool(&strings));
    if !res_map.is_empty() {
        let size = 8 + res_map.len() * 4;
        body.extend_from_slice(&RES_XML_RESOURCE_MAP_TYPE.to_le_bytes());
        body.extend_from_slice(&8u16.to_le_bytes());
        body.extend_from_slice(&(size as u32).to_le_bytes());
        for id in &res_map {
            body.extend_from_slice(&id.to_le_bytes());
        }
    }

    for node in &doc.nodes {
        match node {
            Node::StartNamespace { line, prefix, uri } | Node::EndNamespace { line, prefix, uri } => {
                let is_start = matches!(node, Node::StartNamespace { .. });
                let ctype = if is_start { RES_XML_START_NAMESPACE_TYPE } else { RES_XML_END_NAMESPACE_TYPE };
                body.extend_from_slice(&ctype.to_le_bytes());
                body.extend_from_slice(&16u16.to_le_bytes());
                body.extend_from_slice(&24u32.to_le_bytes());
                body.extend_from_slice(&line.to_le_bytes());
                body.extend_from_slice(&NO_INDEX.to_le_bytes());
                body.extend_from_slice(&idx(prefix).to_le_bytes());
                body.extend_from_slice(&idx(uri).to_le_bytes());
            }
            Node::StartElement { line, ns, name, attrs } => {
                let size = 16 + 20 + 20 * attrs.len();
                body.extend_from_slice(&RES_XML_START_ELEMENT_TYPE.to_le_bytes());
                body.extend_from_slice(&16u16.to_le_bytes());
                body.extend_from_slice(&(size as u32).to_le_bytes());
                body.extend_from_slice(&line.to_le_bytes());
                body.extend_from_slice(&NO_INDEX.to_le_bytes());
                body.extend_from_slice(&opt_idx(ns).to_le_bytes());
                body.extend_from_slice(&idx(name).to_le_bytes());
                body.extend_from_slice(&20u16.to_le_bytes()); // attributeStart
                body.extend_from_slice(&20u16.to_le_bytes()); // attributeSize
                body.extend_from_slice(&(attrs.len() as u16).to_le_bytes());
                body.extend_from_slice(&0u16.to_le_bytes()); // idIndex
                body.extend_from_slice(&0u16.to_le_bytes()); // classIndex
                body.extend_from_slice(&0u16.to_le_bytes()); // styleIndex
                for a in attrs {
                    body.extend_from_slice(&opt_idx(&a.ns).to_le_bytes());
                    body.extend_from_slice(&idx(&a.name).to_le_bytes());
                    match &a.value {
                        AttrValue::Str(v) => {
                            let raw_idx = a.raw.as_deref().map(idx).unwrap_or_else(|| idx(v));
                            body.extend_from_slice(&raw_idx.to_le_bytes());
                            body.extend_from_slice(&8u16.to_le_bytes());
                            body.push(0);
                            body.push(TYPE_STRING);
                            body.extend_from_slice(&idx(v).to_le_bytes());
                        }
                        AttrValue::Int(n) => {
                            body.extend_from_slice(&NO_INDEX.to_le_bytes());
                            body.extend_from_slice(&8u16.to_le_bytes());
                            body.push(0);
                            body.push(TYPE_INT_DEC);
                            body.extend_from_slice(&(*n as u32).to_le_bytes());
                        }
                        AttrValue::Bool(b) => {
                            body.extend_from_slice(&NO_INDEX.to_le_bytes());
                            body.extend_from_slice(&8u16.to_le_bytes());
                            body.push(0);
                            body.push(TYPE_INT_BOOLEAN);
                            body.extend_from_slice(&(if *b { 0xFFFF_FFFFu32 } else { 0u32 }).to_le_bytes());
                        }
                        AttrValue::Raw { data_type, data } => {
                            let raw_idx = a.raw.as_deref().map(idx).unwrap_or(NO_INDEX);
                            body.extend_from_slice(&raw_idx.to_le_bytes());
                            body.extend_from_slice(&8u16.to_le_bytes());
                            body.push(0);
                            body.push(*data_type);
                            body.extend_from_slice(&data.to_le_bytes());
                        }
                    }
                }
            }
            Node::EndElement { line, ns, name } => {
                body.extend_from_slice(&RES_XML_END_ELEMENT_TYPE.to_le_bytes());
                body.extend_from_slice(&16u16.to_le_bytes());
                body.extend_from_slice(&24u32.to_le_bytes());
                body.extend_from_slice(&line.to_le_bytes());
                body.extend_from_slice(&NO_INDEX.to_le_bytes());
                body.extend_from_slice(&opt_idx(ns).to_le_bytes());
                body.extend_from_slice(&idx(name).to_le_bytes());
            }
            Node::Cdata { line, text, value } => {
                body.extend_from_slice(&RES_XML_CDATA_TYPE.to_le_bytes());
                body.extend_from_slice(&16u16.to_le_bytes());
                body.extend_from_slice(&28u32.to_le_bytes());
                body.extend_from_slice(&line.to_le_bytes());
                body.extend_from_slice(&NO_INDEX.to_le_bytes());
                body.extend_from_slice(&idx(text).to_le_bytes());
                body.extend_from_slice(&8u16.to_le_bytes());
                body.push(0);
                match value {
                    AttrValue::Str(s) => {
                        body.push(TYPE_STRING);
                        body.extend_from_slice(&idx(s).to_le_bytes());
                    }
                    AttrValue::Int(n) => {
                        body.push(TYPE_INT_DEC);
                        body.extend_from_slice(&(*n as u32).to_le_bytes());
                    }
                    AttrValue::Bool(b) => {
                        body.push(TYPE_INT_BOOLEAN);
                        body.extend_from_slice(&(if *b { 0xFFFF_FFFFu32 } else { 0u32 }).to_le_bytes());
                    }
                    AttrValue::Raw { data_type, data } => {
                        body.push(*data_type);
                        body.extend_from_slice(&data.to_le_bytes());
                    }
                }
            }
        }
    }

    let total = 8 + body.len();
    let mut out = Vec::with_capacity(total);
    out.extend_from_slice(&RES_XML_TYPE.to_le_bytes());
    out.extend_from_slice(&8u16.to_le_bytes());
    out.extend_from_slice(&(total as u32).to_le_bytes());
    out.extend_from_slice(&body);
    out
}

// ── DOM helpers ──────────────────────────────────────────────────────────────

impl Document {
    /// Indeks `StartElement` pertama dengan nama tertentu.
    pub fn find_start(&self, name: &str) -> Option<usize> {
        self.nodes.iter().position(|n| matches!(n, Node::StartElement { name: n2, .. } if n2 == name))
    }

    /// Indeks `EndElement` pasangan dari `StartElement` di indeks `start`.
    pub fn matching_end(&self, start: usize) -> Option<usize> {
        if !matches!(self.nodes.get(start), Some(Node::StartElement { .. })) {
            return None;
        }
        let mut depth = 0usize;
        for (i, node) in self.nodes.iter().enumerate().skip(start) {
            match node {
                Node::StartElement { .. } => depth += 1,
                Node::EndElement { .. } => {
                    depth = depth.saturating_sub(1);
                    if depth == 0 {
                        return Some(i);
                    }
                }
                _ => {}
            }
        }
        None
    }

    /// Anak langsung sebuah elemen: `(start_idx, end_idx, nama)`.
    pub fn children_of(&self, start: usize) -> Vec<(usize, usize, String)> {
        let mut out = Vec::new();
        let Some(end) = self.matching_end(start) else { return out };
        let mut i = start + 1;
        while i < end {
            if let Some(Node::StartElement { name, .. }) = self.nodes.get(i) {
                let Some(close) = self.matching_end(i) else { break };
                out.push((i, close, name.clone()));
                i = close + 1;
            } else {
                i += 1;
            }
        }
        out
    }

    pub fn attr<'a>(&'a self, start: usize, ns: Option<&str>, name: &str) -> Option<&'a Attr> {
        match self.nodes.get(start) {
            Some(Node::StartElement { attrs, .. }) => attrs
                .iter()
                .find(|a| a.name == name && a.ns.as_deref() == ns),
            _ => None,
        }
    }

    pub fn attr_str(&self, start: usize, ns: Option<&str>, name: &str) -> Option<String> {
        match self.attr(start, ns, name).map(|a| &a.value) {
            Some(AttrValue::Str(s)) => Some(s.clone()),
            _ => None,
        }
    }

    /// Set atribut (ganti bila sudah ada dengan ns+name sama, tambah bila belum).
    pub fn set_attr(&mut self, start: usize, ns: Option<&str>, name: &str, value: AttrValue) -> bool {
        let Some(Node::StartElement { attrs, .. }) = self.nodes.get_mut(start) else {
            return false;
        };
        let raw = match &value {
            AttrValue::Str(s) => Some(s.clone()),
            _ => None,
        };
        if let Some(a) = attrs.iter_mut().find(|a| a.name == name && a.ns.as_deref() == ns) {
            a.value = value;
            a.raw = raw;
            return true;
        }
        attrs.push(Attr { ns: ns.map(|s| s.to_string()), name: name.to_string(), raw, value });
        true
    }

    /// Hapus atribut (ns+name) dari elemen; `true` bila ada yang dihapus.
    /// Dipakai Mode B saat mengganti provider target terintegrasi.
    pub fn remove_attr(&mut self, start: usize, ns: Option<&str>, name: &str) -> bool {
        let Some(Node::StartElement { attrs, .. }) = self.nodes.get_mut(start) else {
            return false;
        };
        let before = attrs.len();
        attrs.retain(|a| !(a.name == name && a.ns.as_deref() == ns));
        attrs.len() != before
    }

    /// Sisipkan elemen kosong (`<name .../>`) sebagai anak terakhir `parent`.
    pub fn add_child(&mut self, parent: usize, name: &str, attrs: Vec<Attr>, line: u32) -> Option<usize> {
        let end = self.matching_end(parent)?;
        let start_idx = end;
        self.nodes.insert(start_idx, Node::StartElement { line, ns: None, name: name.to_string(), attrs });
        self.nodes.insert(start_idx + 1, Node::EndElement { line, ns: None, name: name.to_string() });
        Some(start_idx)
    }
}

/// Atribut `android:` ringkas.
pub fn android_attr(name: &str, value: AttrValue) -> Attr {
    let raw = match &value {
        AttrValue::Str(s) => Some(s.clone()),
        _ => None,
    };
    Attr {
        ns: Some(ANDROID_NS.to_string()),
        name: name.to_string(),
        raw,
        value,
    }
}

/// Atribut tanpa namespace (mis. `package`).
pub fn plain_attr(name: &str, value: AttrValue) -> Attr {
    let raw = match &value {
        AttrValue::Str(s) => Some(s.clone()),
        _ => None,
    };
    Attr { ns: None, name: name.to_string(), raw, value }
}

/// Ringkasan manifest yang dibutuhkan injector.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct ManifestInfo {
    pub package: String,
    pub min_sdk: Option<i32>,
    pub app_component_factory: Option<String>,
    pub application_name: Option<String>,
    /// true bila `<application>` punya meta-data `android:name="lspatch"`.
    pub has_lspatch_meta: bool,
    /// Daftar authority provider yang sudah ada di manifest.
    pub provider_authorities: Vec<String>,
    /// Daftar nama meta-data di `<application>`.
    pub meta_data_names: Vec<String>,
}

/// Baca ringkasan manifest (error bila bukan manifest Android yang wajar).
pub fn inspect(doc: &Document) -> Result<ManifestInfo, String> {
    let manifest_idx = doc.find_start("manifest").ok_or_else(|| "elemen <manifest> tidak ada".to_string())?;
    let package = doc
        .attr_str(manifest_idx, None, "package")
        .filter(|p| !p.is_empty())
        .ok_or_else(|| "atribut package di <manifest> tidak ada".to_string())?;
    let app_idx = doc.find_start("application").ok_or_else(|| "elemen <application> tidak ada".to_string())?;

    let mut info = ManifestInfo {
        package,
        min_sdk: None,
        app_component_factory: doc.attr_str(app_idx, Some(ANDROID_NS), "appComponentFactory"),
        application_name: doc.attr_str(app_idx, Some(ANDROID_NS), "name"),
        has_lspatch_meta: false,
        provider_authorities: Vec::new(),
        meta_data_names: Vec::new(),
    };
    if let Some(uses_sdk) = doc.find_start("uses-sdk") {
        info.min_sdk = match doc.attr(uses_sdk, Some(ANDROID_NS), "minSdkVersion").map(|a| &a.value) {
            Some(AttrValue::Int(n)) => Some(*n),
            _ => None,
        };
    }
    for (start, _end, name) in doc.children_of(app_idx) {
        match name.as_str() {
            "meta-data" => {
                if let Some(n) = doc.attr_str(start, Some(ANDROID_NS), "name") {
                    if n == "lspatch" {
                        info.has_lspatch_meta = true;
                    }
                    info.meta_data_names.push(n);
                }
            }
            "provider" => {
                if let Some(a) = doc.attr_str(start, Some(ANDROID_NS), "authorities") {
                    for part in a.split(';') {
                        let part = part.trim();
                        if !part.is_empty() {
                            info.provider_authorities.push(part.to_string());
                        }
                    }
                }
            }
            _ => {}
        }
    }
    Ok(info)
}

// ── Tests ────────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_manifest() -> Document {
        let mut doc = Document::default();
        doc.nodes.push(Node::StartNamespace {
            line: 1,
            prefix: "android".into(),
            uri: ANDROID_NS.into(),
        });
        doc.nodes.push(Node::StartElement {
            line: 2,
            ns: None,
            name: "manifest".into(),
            attrs: vec![
                plain_attr("package", AttrValue::Str("com.example.demo".into())),
                android_attr("versionCode", AttrValue::Int(7)),
                android_attr("versionName", AttrValue::Str("1.0".into())),
            ],
        });
        doc.nodes.push(Node::StartElement {
            line: 3,
            ns: None,
            name: "uses-sdk".into(),
            attrs: vec![
                android_attr("minSdkVersion", AttrValue::Int(26)),
                android_attr("targetSdkVersion", AttrValue::Int(35)),
            ],
        });
        doc.nodes.push(Node::EndElement { line: 3, ns: None, name: "uses-sdk".into() });
        doc.nodes.push(Node::StartElement {
            line: 4,
            ns: None,
            name: "application".into(),
            attrs: vec![
                android_attr("name", AttrValue::Str("com.example.demo.DemoApp".into())),
                android_attr("label", AttrValue::Str("Demo".into())),
                android_attr("debuggable", AttrValue::Bool(true)),
            ],
        });
        doc.nodes.push(Node::StartElement {
            line: 5,
            ns: None,
            name: "activity".into(),
            attrs: vec![
                android_attr("name", AttrValue::Str(".MainActivity".into())),
                android_attr("exported", AttrValue::Bool(true)),
            ],
        });
        doc.nodes.push(Node::EndElement { line: 5, ns: None, name: "activity".into() });
        doc.nodes.push(Node::EndElement { line: 6, ns: None, name: "application".into() });
        doc.nodes.push(Node::EndElement { line: 7, ns: None, name: "manifest".into() });
        doc.nodes.push(Node::EndNamespace { line: 8, prefix: "android".into(), uri: ANDROID_NS.into() });
        doc
    }

    #[test]
    fn roundtrip_preserves_dom_and_fields() {
        let doc = sample_manifest();
        let bytes = serialize(&doc);
        assert_eq!(&bytes[0..2], &[0x03, 0x00]);
        let parsed = parse(&bytes).expect("hasil serialize harus bisa di-parse ulang");
        assert_eq!(parsed.nodes, doc.nodes);
        let info = inspect(&parsed).expect("manifest valid");
        assert_eq!(info.package, "com.example.demo");
        assert_eq!(info.min_sdk, Some(26));
        assert_eq!(info.application_name.as_deref(), Some("com.example.demo.DemoApp"));
        assert_eq!(info.app_component_factory, None);
    }

    #[test]
    fn resource_map_puts_android_attrs_first_with_correct_ids() {
        let doc = sample_manifest();
        let bytes = serialize(&doc);
        // Chunk setelah string pool harus resource map 0x0180.
        let pool_size = u32_at(&bytes, 8 + 4).unwrap() as usize;
        let map_off = 8 + pool_size;
        assert_eq!(u16_at(&bytes, map_off).unwrap(), RES_XML_RESOURCE_MAP_TYPE);
        let map_size = u32_at(&bytes, map_off + 4).unwrap() as usize;
        let count = (map_size - 8) / 4;
        let mut ids = Vec::new();
        for i in 0..count {
            ids.push(u32_at(&bytes, map_off + 8 + i * 4).unwrap());
        }
        // name, label, debuggable, versionCode, versionName, minSdkVersion, targetSdkVersion, exported
        for expected in [0x0101_0003u32, 0x0101_0001, 0x0101_000f, 0x0101_021b, 0x0101_021c, 0x0101_020c, 0x0101_0270, 0x0101_0010] {
            assert!(ids.contains(&expected), "res id 0x{expected:08x} hilang dari {ids:08x?}");
        }
        // ID wajib terurut naik (aapt2 juga begitu).
        assert!(ids.windows(2).all(|w| w[0] < w[1]), "res ids harus unik & urut: {ids:08x?}");
        // Semua atribut android yang dipakai ada di peta resource; string yang
        // tidak dipakai ("value") tidak ikut dipetakan.
        for id in android_attr_res_id("name").into_iter().chain(android_attr_res_id("exported")) {
            assert!(ids.contains(&id));
        }
        assert!(!ids.contains(&android_attr_res_id("value").unwrap()));
    }

    #[test]
    fn edit_manifest_adds_provider_metadata_and_lspatch_attrs() {
        let mut doc = sample_manifest();
        let app = doc.find_start("application").unwrap();
        doc.set_attr(app, Some(ANDROID_NS), "appComponentFactory", AttrValue::Str("org.lsposed.lspatch.metaloader.LSPAppComponentFactoryStub".into()));
        doc.set_attr(app, Some(ANDROID_NS), "debuggable", AttrValue::Bool(false));
        let provider = doc
            .add_child(
                app,
                "provider",
                vec![
                    android_attr("name", AttrValue::Str("com.tinker.modbridge.inject.InjectedModbridgeProvider".into())),
                    android_attr("authorities", AttrValue::Str("com.example.demo.tinker.modbridge".into())),
                    android_attr("exported", AttrValue::Bool(true)),
                ],
                4,
            )
            .unwrap();
        assert!(provider > app);
        doc.add_child(
            app,
            "meta-data",
            vec![
                android_attr("name", AttrValue::Str("com.tinker.modbridge.schema".into())),
                android_attr("value", AttrValue::Str("{\"v\":1}".into())),
            ],
            4,
        );
        let uses_sdk = doc.find_start("uses-sdk").unwrap();
        doc.set_attr(uses_sdk, Some(ANDROID_NS), "minSdkVersion", AttrValue::Int(28));

        let bytes = serialize(&doc);
        let parsed = parse(&bytes).expect("manifest hasil edit harus valid");
        let info = inspect(&parsed).unwrap();
        assert_eq!(info.min_sdk, Some(28));
        assert_eq!(info.app_component_factory.as_deref(), Some("org.lsposed.lspatch.metaloader.LSPAppComponentFactoryStub"));
        assert_eq!(info.provider_authorities, vec!["com.example.demo.tinker.modbridge".to_string()]);
        assert!(info.meta_data_names.contains(&"com.tinker.modbridge.schema".to_string()));
        // Atribut asli lain tetap utuh.
        let app2 = parsed.find_start("application").unwrap();
        assert_eq!(parsed.attr_str(app2, Some(ANDROID_NS), "name").as_deref(), Some("com.example.demo.DemoApp"));
        assert_eq!(parsed.attr(app2, Some(ANDROID_NS), "debuggable").map(|a| &a.value), Some(&AttrValue::Bool(false)));
        // Anak activity masih ada & provider berada di dalam application.
        let children: Vec<String> = parsed.children_of(app2).into_iter().map(|(_, _, n)| n).collect();
        assert_eq!(children, vec!["activity", "provider", "meta-data"]);
    }

    #[test]
    fn remove_attr_and_set_attr_replace_existing_value() {
        let mut doc = sample_manifest();
        let app = doc.find_start("application").unwrap();
        assert!(doc.remove_attr(app, Some(ANDROID_NS), "debuggable"));
        assert!(!doc.remove_attr(app, Some(ANDROID_NS), "debuggable"), "hapus kedua kali = false");
        assert!(doc.attr(app, Some(ANDROID_NS), "debuggable").is_none());
        // Atribut lain tidak ikut hilang.
        assert_eq!(doc.attr_str(app, Some(ANDROID_NS), "name").as_deref(), Some("com.example.demo.DemoApp"));
        assert!(doc.set_attr(app, Some(ANDROID_NS), "name", AttrValue::Str("com.tinker.modbridge.inject.InjectedModbridgeProvider".into())));
        let bytes = serialize(&doc);
        let parsed = parse(&bytes).expect("hasil edit harus tetap valid");
        let app2 = parsed.find_start("application").unwrap();
        assert!(parsed.attr(app2, Some(ANDROID_NS), "debuggable").is_none());
        assert_eq!(
            parsed.attr_str(app2, Some(ANDROID_NS), "name").as_deref(),
            Some("com.tinker.modbridge.inject.InjectedModbridgeProvider")
        );
        assert!(!doc.remove_attr(9999, Some(ANDROID_NS), "name"), "indeks bukan StartElement = false");
    }

    #[test]
    fn utf16_string_pool_is_parsed() {
        // Pool UTF-16 manual: "hi" (2 unit) + "é" (1 unit).
        let strings = ["hi", "é"];
        let mut data: Vec<u8> = Vec::new();
        let mut offs = Vec::new();
        for s in strings {
            offs.push(data.len() as u32);
            let units: Vec<u16> = s.encode_utf16().collect();
            data.extend_from_slice(&(units.len() as u16).to_le_bytes());
            for u in units {
                data.extend_from_slice(&u.to_le_bytes());
            }
            data.extend_from_slice(&0u16.to_le_bytes());
        }
        let header = 28usize;
        let strings_start = header + offs.len() * 4;
        let size = strings_start + data.len();
        let mut chunk = Vec::new();
        chunk.extend_from_slice(&RES_STRING_POOL_TYPE.to_le_bytes());
        chunk.extend_from_slice(&(header as u16).to_le_bytes());
        chunk.extend_from_slice(&(size as u32).to_le_bytes());
        chunk.extend_from_slice(&(strings.len() as u32).to_le_bytes());
        chunk.extend_from_slice(&0u32.to_le_bytes());
        chunk.extend_from_slice(&0u32.to_le_bytes()); // flags: UTF-16
        chunk.extend_from_slice(&(strings_start as u32).to_le_bytes());
        chunk.extend_from_slice(&0u32.to_le_bytes());
        for o in &offs {
            chunk.extend_from_slice(&o.to_le_bytes());
        }
        chunk.extend_from_slice(&data);
        let parsed = parse_string_pool(&chunk).unwrap();
        assert_eq!(parsed, vec!["hi".to_string(), "é".to_string()]);
    }

    #[test]
    fn rejects_garbage_without_panic() {
        for bad in [&b""[..], &b"PK\x03\x04"[..], &[0x03, 0x00, 0x08, 0x00, 0xFF, 0xFF, 0x00, 0x00][..]] {
            assert!(parse(bad).is_err());
        }
        let mut bytes = serialize(&sample_manifest());
        // Rusak: ukuran chunk string pool → besar sekali.
        let pool_size_off = 8 + 4;
        bytes[pool_size_off..pool_size_off + 4].copy_from_slice(&0x7FFF_FFFFu32.to_le_bytes());
        assert!(parse(&bytes).is_err());
        // Potong di tengah.
        let bytes = serialize(&sample_manifest());
        assert!(parse(&bytes[..bytes.len() / 2]).is_err());
    }

    #[test]
    fn inspect_rejects_manifest_without_package_or_application() {
        let mut doc = Document::default();
        doc.nodes.push(Node::StartElement { line: 1, ns: None, name: "manifest".into(), attrs: vec![] });
        doc.nodes.push(Node::EndElement { line: 1, ns: None, name: "manifest".into() });
        assert!(inspect(&doc).is_err());
        let parsed = parse(&serialize(&doc)).unwrap();
        assert!(inspect(&parsed).is_err());
    }

    #[test]
    fn unknown_typed_attrs_survive_roundtrip() {
        let mut doc = sample_manifest();
        let manifest = doc.find_start("manifest").unwrap();
        doc.set_attr(manifest, None, "platformBuildVersionCode", AttrValue::Raw { data_type: 0x04, data: 0x3F80_0000 });
        let parsed = parse(&serialize(&doc)).unwrap();
        assert_eq!(
            parsed.attr(parsed.find_start("manifest").unwrap(), None, "platformBuildVersionCode").map(|a| &a.value),
            Some(&AttrValue::Raw { data_type: 0x04, data: 0x3F80_0000 })
        );
    }
}
