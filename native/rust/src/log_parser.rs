//! FastLog — parser logcat format `threadtime` + ring buffer.
//!
//! Format target (satu baris):
//! `MM-DD HH:MM:SS.mmm  PID  TID L TAG     : message`
//!
//! - Parsing byte-level manual (tanpa regex) — ini jalur benchmark.
//! - Baris malformed tidak dibuang: disimpan sebagai `raw` dengan level
//!   `Unknown` supaya user tetap melihat konteksnya.
//! - Baris > [MAX_LINE_BYTES] dipotong, ditandai `truncated`, level `Unknown`.
//! - Ring buffer [RING_CAPACITY] baris dengan eviction oldest; ada juga
//!   budget byte total supaya 100k baris raksasa tidak OOM.

use serde::Serialize;
use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::{BufRead, BufReader};
use std::path::Path;
use std::sync::{Mutex, OnceLock};
use std::time::Instant;

/// Kapasitas ring buffer default (baris).
pub const RING_CAPACITY: usize = 100_000;

/// Panjang maksimum satu baris yang disimpan (byte, sebelum newline).
pub const MAX_LINE_BYTES: usize = 64 * 1024;

/// Budget byte total isi ring buffer (≈ 64 MiB). Eviction oldest berlaku
/// bila budget ini atau kapasitas baris terlampaui.
pub const RING_BYTE_BUDGET: usize = 64 * 1024 * 1024;

/// Batas ukuran berkas dump yang boleh diimpor.
pub const MAX_IMPORT_BYTES: u64 = 256 * 1024 * 1024;

// ── Level log ──────────────────────────────────────────────────────────────

/// Level logcat. Urutan bit dipakai untuk `levelsMask` (V=bit0 … A=bit6,
/// Unknown=bit7).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    Verbose,
    Debug,
    Info,
    Warn,
    Error,
    Fatal,
    Assert,
    Unknown,
}

impl Level {
    pub const fn index(self) -> u32 {
        match self {
            Level::Verbose => 0,
            Level::Debug => 1,
            Level::Info => 2,
            Level::Warn => 3,
            Level::Error => 4,
            Level::Fatal => 5,
            Level::Assert => 6,
            Level::Unknown => 7,
        }
    }

    pub const fn bit(self) -> u32 {
        1u32 << self.index()
    }

    pub const fn as_str(self) -> &'static str {
        match self {
            Level::Verbose => "V",
            Level::Debug => "D",
            Level::Info => "I",
            Level::Warn => "W",
            Level::Error => "E",
            Level::Fatal => "F",
            Level::Assert => "A",
            Level::Unknown => "?",
        }
    }

    fn from_byte(b: u8) -> Option<Level> {
        match b {
            b'V' => Some(Level::Verbose),
            b'D' => Some(Level::Debug),
            b'I' => Some(Level::Info),
            b'W' => Some(Level::Warn),
            b'E' => Some(Level::Error),
            b'F' => Some(Level::Fatal),
            b'A' => Some(Level::Assert),
            _ => None,
        }
    }
}

/// Bitmask semua level (V..A + Unknown).
pub const LEVEL_ALL: u32 = 0xFF;

// ── Entry ──────────────────────────────────────────────────────────────────

/// Satu baris log yang sudah diparse (atau raw fallback bila malformed).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LogEntry {
    /// Nomor urut global (mulai 1, naik terus selama buffer hidup).
    pub seq: u64,
    /// `MM-DD HH:MM:SS.mmm` (kosong untuk raw fallback).
    pub timestamp: String,
    pub pid: u32,
    pub tid: u32,
    pub level: Level,
    pub tag: String,
    pub message: String,
    /// Ada untuk baris malformed / terpotong: teks asli (atau potongannya).
    pub raw: Option<String>,
    /// True bila baris asli melebihi [MAX_LINE_BYTES] dan dipotong.
    pub truncated: bool,
}

impl LogEntry {
    fn approx_bytes(&self) -> usize {
        self.timestamp.len()
            + self.tag.len()
            + self.message.len()
            + self.raw.as_ref().map(|r| r.len()).unwrap_or(0)
            + 64
    }

    /// True untuk baris yang tidak bisa diparse sebagai threadtime.
    pub fn is_raw(&self) -> bool {
        self.raw.is_some()
    }
}

// ── Parser byte-level ──────────────────────────────────────────────────────

struct ParsedLine {
    timestamp: String,
    pid: u32,
    tid: u32,
    level: Level,
    tag: String,
    message: String,
}

#[inline]
fn is_blank(b: u8) -> bool {
    b == b' ' || b == b'\t'
}

#[inline]
fn skip_blanks(bytes: &[u8], mut i: usize) -> usize {
    while i < bytes.len() && is_blank(bytes[i]) {
        i += 1;
    }
    i
}

/// Baca angka desimal `[start, end)` ke u32; menolak kosong / non-digit /
/// overflow (checked, tanpa unwrap).
fn parse_u32(bytes: &[u8], start: usize, end: usize) -> Option<u32> {
    if end <= start || end - start > 10 {
        return None;
    }
    let mut value: u32 = 0;
    for &b in bytes.get(start..end)? {
        if !b.is_ascii_digit() {
            return None;
        }
        value = value.checked_mul(10)?.checked_add(u32::from(b - b'0'))?;
    }
    Some(value)
}

/// Validasi timestamp `MM-DD HH:MM:SS.mmm` (18 byte) pada awal baris.
fn valid_timestamp(bytes: &[u8]) -> bool {
    if bytes.len() < 18 {
        return false;
    }
    let seps: [(usize, u8); 5] = [(2, b'-'), (5, b' '), (8, b':'), (11, b':'), (14, b'.')];
    for (pos, ch) in seps {
        if bytes.get(pos) != Some(&ch) {
            return false;
        }
    }
    for i in 0..18 {
        if seps.iter().any(|(p, _)| *p == i) {
            continue;
        }
        match bytes.get(i) {
            Some(b) if b.is_ascii_digit() => {}
            _ => return false,
        }
    }
    true
}

/// Parse satu baris threadtime (tanpa newline). `None` → malformed.
fn parse_threadtime(bytes: &[u8]) -> Option<ParsedLine> {
    if !valid_timestamp(bytes) {
        return None;
    }
    let mut i = skip_blanks(bytes, 18);

    // PID
    let pid_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let pid = parse_u32(bytes, pid_start, i)?;
    if i == pid_start {
        return None;
    }
    i = skip_blanks(bytes, i);

    // TID
    let tid_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let tid = parse_u32(bytes, tid_start, i)?;
    if i == tid_start {
        return None;
    }
    i = skip_blanks(bytes, i);

    // Level: satu huruf
    let level = Level::from_byte(*bytes.get(i)?)?;
    i += 1;
    if i < bytes.len() && !is_blank(bytes[i]) {
        return None;
    }
    i = skip_blanks(bytes, i);

    // Tag sampai ':' pertama.
    let tag_start = i;
    let mut colon = None;
    let mut j = i;
    while j < bytes.len() {
        if bytes[j] == b':' {
            colon = Some(j);
            break;
        }
        j += 1;
    }
    let colon = colon?;
    let mut tag_end = colon;
    while tag_end > tag_start && is_blank(bytes[tag_end - 1]) {
        tag_end -= 1;
    }
    let tag = String::from_utf8_lossy(bytes.get(tag_start..tag_end)?).into_owned();
    if tag.is_empty() {
        return None;
    }

    // Message: lewati satu spasi setelah ':' bila ada.
    let mut msg_start = colon + 1;
    if bytes.get(msg_start) == Some(&b' ') {
        msg_start += 1;
    }
    let message = String::from_utf8_lossy(bytes.get(msg_start..)?).into_owned();

    let timestamp = String::from_utf8_lossy(bytes.get(0..18)?).into_owned();

    Some(ParsedLine {
        timestamp,
        pid,
        tid,
        level,
        tag,
        message,
    })
}

/// Batasi teks ke [MAX_LINE_BYTES] (lossy untuk UTF-8 tidak valid).
/// Mengembalikan (teks, terpotong).
fn bounded_text(bytes: &[u8], had_truncated_input: bool) -> (String, bool) {
    if bytes.len() > MAX_LINE_BYTES {
        let cut = bytes.get(..MAX_LINE_BYTES).unwrap_or(bytes);
        return (String::from_utf8_lossy(cut).into_owned(), true);
    }
    let text = String::from_utf8_lossy(bytes).into_owned();
    (text, had_truncated_input)
}

/// Bangun [LogEntry] dari byte satu baris (tanpa `\n`). `input_truncated`
/// menandai baris yang sudah dipotong lebih dulu oleh pembaca streaming.
fn build_entry(seq: u64, bytes: &[u8], input_truncated: bool) -> LogEntry {
    let line = trim_line(bytes);

    if !input_truncated && line.len() <= MAX_LINE_BYTES {
        if let Some(p) = parse_threadtime(line) {
            return LogEntry {
                seq,
                timestamp: p.timestamp,
                pid: p.pid,
                tid: p.tid,
                level: p.level,
                tag: p.tag,
                message: p.message,
                raw: None,
                truncated: false,
            };
        }
    }

    let (text, truncated) = bounded_text(line, input_truncated);
    LogEntry {
        seq,
        timestamp: String::new(),
        pid: 0,
        tid: 0,
        level: Level::Unknown,
        tag: String::new(),
        message: String::new(),
        raw: Some(text),
        truncated,
    }
}

// ── Ring buffer ────────────────────────────────────────────────────────────

/// Ring buffer (dibungkus Mutex oleh pemilik global).
#[derive(Debug)]
pub struct LogRing {
    capacity: usize,
    byte_budget: usize,
    entries: VecDeque<LogEntry>,
    bytes_used: usize,
    total_seen: u64,
    dropped_evicted: u64,
    last_seq: u64,
    malformed_lines: u64,
    truncated_lines: u64,
}

impl LogRing {
    pub fn new(capacity: usize) -> Self {
        Self::with_budget(capacity, RING_BYTE_BUDGET)
    }

    pub fn with_budget(capacity: usize, byte_budget: usize) -> Self {
        Self {
            capacity: capacity.max(1),
            byte_budget: byte_budget.max(1),
            entries: VecDeque::new(),
            bytes_used: 0,
            total_seen: 0,
            dropped_evicted: 0,
            last_seq: 0,
            malformed_lines: 0,
            truncated_lines: 0,
        }
    }

    /// Tambah satu baris (tanpa `\n`). Baris kosong dilewati (tidak dihitung).
    pub fn push_line(&mut self, bytes: &[u8], input_truncated: bool) {
        let trimmed = trim_line(bytes);
        if trimmed.is_empty() && !input_truncated {
            return;
        }
        let seq = self.last_seq.saturating_add(1);
        let entry = build_entry(seq, trimmed, input_truncated);
        self.last_seq = seq;
        self.total_seen = self.total_seen.saturating_add(1);
        if entry.is_raw() {
            self.malformed_lines = self.malformed_lines.saturating_add(1);
        }
        if entry.truncated {
            self.truncated_lines = self.truncated_lines.saturating_add(1);
        }
        self.bytes_used = self.bytes_used.saturating_add(entry.approx_bytes());
        self.entries.push_back(entry);
        self.evict_over_limit();
    }

    fn evict_over_limit(&mut self) {
        while self.entries.len() > self.capacity
            || (self.bytes_used > self.byte_budget && self.entries.len() > 1)
        {
            match self.entries.pop_front() {
                Some(old) => {
                    self.bytes_used = self.bytes_used.saturating_sub(old.approx_bytes());
                    self.dropped_evicted = self.dropped_evicted.saturating_add(1);
                }
                None => break,
            }
        }
    }

    /// Kosongkan isi + reset statistik (sequence mulai dari 1 lagi).
    pub fn clear(&mut self) {
        self.entries.clear();
        self.bytes_used = 0;
        self.total_seen = 0;
        self.dropped_evicted = 0;
        self.last_seq = 0;
        self.malformed_lines = 0;
        self.truncated_lines = 0;
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    pub fn capacity(&self) -> usize {
        self.capacity
    }

    pub fn total_seen(&self) -> u64 {
        self.total_seen
    }

    pub fn dropped_evicted(&self) -> u64 {
        self.dropped_evicted
    }

    pub fn last_seq(&self) -> u64 {
        self.last_seq
    }

    pub fn malformed_lines(&self) -> u64 {
        self.malformed_lines
    }

    pub fn truncated_lines(&self) -> u64 {
        self.truncated_lines
    }

    pub fn entries(&self) -> &VecDeque<LogEntry> {
        &self.entries
    }

    /// Ganti seluruh isi dengan hasil parse impor (dipakai `logImport`).
    pub fn replace_with(
        &mut self,
        entries: VecDeque<LogEntry>,
        total_seen: u64,
        last_seq: u64,
        malformed_lines: u64,
        truncated_lines: u64,
    ) {
        self.bytes_used = entries.iter().map(LogEntry::approx_bytes).sum();
        self.dropped_evicted = total_seen.saturating_sub(entries.len() as u64);
        self.entries = entries;
        self.total_seen = total_seen;
        self.last_seq = last_seq;
        self.malformed_lines = malformed_lines;
        self.truncated_lines = truncated_lines;
    }
}

fn trim_line(bytes: &[u8]) -> &[u8] {
    let mut end = bytes.len();
    while end > 0 && (bytes[end - 1] == b'\r' || bytes[end - 1] == b'\n') {
        end -= 1;
    }
    bytes.get(..end).unwrap_or(&[])
}

// ── Global state ───────────────────────────────────────────────────────────

static GLOBAL: OnceLock<Mutex<LogRing>> = OnceLock::new();

pub fn global_ring() -> &'static Mutex<LogRing> {
    GLOBAL.get_or_init(|| Mutex::new(LogRing::new(RING_CAPACITY)))
}

// ── Filter ─────────────────────────────────────────────────────────────────

/// Filter aktif: bitmask level, pid opsional, query substring case-insensitive
/// (ASCII) pada tag + message + raw.
#[derive(Clone, Debug)]
pub struct Filter {
    levels_mask: u32,
    pid: Option<u32>,
    query: String,
    query_lower: Vec<u8>,
}

impl Default for Filter {
    fn default() -> Self {
        Self::new()
    }
}

impl Filter {
    pub fn new() -> Self {
        Self {
            levels_mask: LEVEL_ALL,
            pid: None,
            query: String::new(),
            query_lower: Vec::new(),
        }
    }

    pub fn levels_mask(&self) -> u32 {
        self.levels_mask
    }

    pub fn pid(&self) -> Option<u32> {
        self.pid
    }

    pub fn query(&self) -> &str {
        &self.query
    }

    /// Set filter. `levels_mask == 0` berarti semua level (tanpa filter).
    pub fn set(&mut self, levels_mask: u32, pid: Option<u32>, query: &str) {
        self.levels_mask = if levels_mask & LEVEL_ALL == 0 {
            LEVEL_ALL
        } else {
            levels_mask & LEVEL_ALL
        };
        self.pid = pid;
        self.query = query.to_string();
        self.query_lower = query.bytes().map(|b| b.to_ascii_lowercase()).collect();
    }

    pub fn matches(&self, entry: &LogEntry) -> bool {
        if self.levels_mask & entry.level.bit() == 0 {
            return false;
        }
        if let Some(pid) = self.pid {
            if entry.pid != pid {
                return false;
            }
        }
        self.query_lower.is_empty()
            || contains_ascii_ci(entry.tag.as_bytes(), &self.query_lower)
            || contains_ascii_ci(entry.message.as_bytes(), &self.query_lower)
            || entry
                .raw
                .as_deref()
                .is_some_and(|r| contains_ascii_ci(r.as_bytes(), &self.query_lower))
    }
}

/// Cari `needle_lower` (sudah lowercase ASCII) di `haystack` tanpa
/// membedakan huruf besar/kecil ASCII. Manual, tanpa alokasi.
fn contains_ascii_ci(haystack: &[u8], needle_lower: &[u8]) -> bool {
    let n = needle_lower.len();
    if n == 0 {
        return true;
    }
    if haystack.len() < n {
        return false;
    }
    let first = needle_lower[0];
    let last_start = haystack.len() - n;
    let mut i = 0;
    while i <= last_start {
        if haystack[i].to_ascii_lowercase() == first {
            let mut j = 1;
            while j < n && haystack[i + j].to_ascii_lowercase() == needle_lower[j] {
                j += 1;
            }
            if j == n {
                return true;
            }
        }
        i += 1;
    }
    false
}

// ── Poll ───────────────────────────────────────────────────────────────────

/// Hasil satu panggilan `poll`: entry yang cocok (urut seq naik), next_seq,
/// dan apakah masih ada entry cocok setelah batas `max_lines`.
pub struct PollResult {
    pub entries: Vec<LogEntry>,
    pub next_seq: u64,
    pub has_more: bool,
}

impl LogRing {
    /// Ambil entry dengan `seq > since_seq` yang cocok filter, maksimal
    /// `max_lines`. Iterasi via `partition_point` (O(log n) untuk lompat).
    pub fn poll(&self, filter: &Filter, since_seq: u64, max_lines: usize) -> PollResult {
        let start = self.entries.partition_point(|e| e.seq <= since_seq);
        let mut out = Vec::new();
        let mut idx = start;
        while idx < self.entries.len() && out.len() < max_lines {
            if let Some(entry) = self.entries.get(idx) {
                if filter.matches(entry) {
                    out.push(entry.clone());
                }
            }
            idx += 1;
        }
        let has_more = self.entries.range(idx..).any(|e| filter.matches(e));
        let next_seq = out.last().map(|e| e.seq).unwrap_or(since_seq);
        PollResult {
            entries: out,
            next_seq,
            has_more,
        }
    }
}

// ── Import dump ────────────────────────────────────────────────────────────

/// Error terstruktur FastLog (kode machine-readable + pesan user).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LogError {
    EmptyPath,
    EmptyFile,
    FileTooLarge { size: u64 },
    NotText,
    Unreadable(String),
    InvalidPid(i64),
}

impl LogError {
    pub fn code(&self) -> &'static str {
        match self {
            LogError::EmptyPath => "empty_path",
            LogError::EmptyFile => "empty_file",
            LogError::FileTooLarge { .. } => "file_too_large",
            LogError::NotText => "not_text",
            LogError::Unreadable(_) => "unreadable",
            LogError::InvalidPid(_) => "invalid_pid",
        }
    }

    pub fn message(&self) -> String {
        match self {
            LogError::EmptyPath => "Path berkas kosong.".to_string(),
            LogError::EmptyFile => "Berkas kosong (0 byte) — tidak ada baris untuk diimpor.".to_string(),
            LogError::FileTooLarge { size } => format!(
                "Berkas terlalu besar ({} byte) — batas {} MiB.",
                size,
                MAX_IMPORT_BYTES / (1024 * 1024)
            ),
            LogError::NotText => "Berkas bukan teks (mengandung byte NUL) — dump logcat harus .txt.".to_string(),
            LogError::Unreadable(_) => "Tidak bisa membaca berkas dump.".to_string(),
            LogError::InvalidPid(_) => "PID harus bilangan bulat > 0.".to_string(),
        }
    }

    pub fn detail(&self) -> Option<String> {
        match self {
            LogError::Unreadable(d) => Some(d.clone()),
            LogError::InvalidPid(p) => Some(format!("pid={p}")),
            LogError::FileTooLarge { size } => Some(format!("size={size}")),
            _ => None,
        }
    }
}

#[derive(Serialize)]
struct ErrorPayload {
    code: String,
    message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    detail: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    location: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    context: Option<String>,
}

#[derive(Serialize)]
struct ErrorEnvelope {
    ok: bool,
    error: ErrorPayload,
}

pub fn error_json(err: &LogError) -> String {
    let envelope = ErrorEnvelope {
        ok: false,
        error: ErrorPayload {
            code: err.code().to_string(),
            message: err.message(),
            detail: err.detail(),
            location: None,
            context: None,
        },
    };
    serde_json::to_string(&envelope)
        .unwrap_or_else(|_| r#"{"ok":false,"error":{"code":"panic","message":"serializer JSON gagal"}}"#.to_string())
}

/// JSON error untuk panic: `code=panic` + payload + lokasi + konteks.
pub fn panic_error_json_with(context: &str) -> String {
    let record = crate::take_last_panic();
    let envelope = ErrorEnvelope {
        ok: false,
        error: ErrorPayload {
            code: "panic".to_string(),
            message: "FastLog gagal di native (panic).".to_string(),
            detail: Some(
                record
                    .as_ref()
                    .map(|r| r.payload.clone())
                    .unwrap_or_else(|| "payload panic tidak tertangkap hook".to_string()),
            ),
            location: Some(
                record
                    .as_ref()
                    .map(|r| r.location.clone())
                    .unwrap_or_else(|| "unknown".to_string()),
            ),
            context: Some(context.to_string()),
        },
    };
    serde_json::to_string(&envelope)
        .unwrap_or_else(|_| r#"{"ok":false,"error":{"code":"panic","message":"serializer JSON gagal"}}"#.to_string())
}

/// Baca satu baris dengan batas `max` byte; sisa baris di-drain tanpa
/// dialokasikan. `Ok(None)` = EOF. `Ok(Some(truncated))` = satu baris siap.
fn read_next_line<R: BufRead>(
    reader: &mut R,
    buf: &mut Vec<u8>,
    max: usize,
) -> std::io::Result<Option<bool>> {
    buf.clear();
    let mut read_any = false;
    let mut truncated = false;
    loop {
        let available = match reader.fill_buf() {
            Ok(a) => a,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        if available.is_empty() {
            return Ok(if read_any { Some(truncated) } else { None });
        }
        read_any = true;
        match available.iter().position(|&b| b == b'\n') {
            Some(pos) => {
                append_capped(buf, &available[..pos], max, &mut truncated);
                reader.consume(pos + 1);
                return Ok(Some(truncated));
            }
            None => {
                let len = available.len();
                append_capped(buf, available, max, &mut truncated);
                reader.consume(len);
            }
        }
    }
}

fn append_capped(buf: &mut Vec<u8>, chunk: &[u8], max: usize, truncated: &mut bool) {
    let room = max.saturating_sub(buf.len());
    if chunk.len() > room {
        *truncated = true;
        if room > 0 {
            buf.extend_from_slice(&chunk[..room]);
        }
    } else {
        buf.extend_from_slice(chunk);
    }
}

/// Hasil parse satu berkas dump (belum menyentuh state global).
#[derive(Debug)]
pub struct ParsedDump {
    pub entries: VecDeque<LogEntry>,
    pub total_seen: u64,
    pub last_seq: u64,
    pub malformed: u64,
    pub truncated: u64,
    pub parse_ms: f64,
    pub file_bytes: u64,
    pub file_name: String,
}

/// Parse seluruh berkas dump ke ring lokal. Mengembalikan error rapi untuk
/// path kosong / hilang / kosong / terlalu besar / bukan teks.
pub fn parse_dump_file(path: &str, max_bytes: u64) -> Result<ParsedDump, LogError> {
    if path.trim().is_empty() {
        return Err(LogError::EmptyPath);
    }
    let meta = fs::metadata(path).map_err(|e| LogError::Unreadable(format!("metadata {path}: {e}")))?;
    if !meta.is_file() {
        return Err(LogError::Unreadable(format!("bukan berkas biasa: {path}")));
    }
    let file_bytes = meta.len();
    if file_bytes == 0 {
        return Err(LogError::EmptyFile);
    }
    if file_bytes > max_bytes {
        return Err(LogError::FileTooLarge { size: file_bytes });
    }

    let start = Instant::now();
    let file = File::open(path).map_err(|e| LogError::Unreadable(format!("open {path}: {e}")))?;
    let mut reader = BufReader::with_capacity(64 * 1024, file);

    // Deteksi "bukan teks": byte NUL pada 8 KiB pertama.
    {
        let peek = reader
            .fill_buf()
            .map_err(|e| LogError::Unreadable(format!("baca {path}: {e}")))?;
        if peek.iter().take(8192).any(|&b| b == 0) {
            return Err(LogError::NotText);
        }
    }

    let mut ring = LogRing::new(RING_CAPACITY);
    let mut buf: Vec<u8> = Vec::new();
    loop {
        match read_next_line(&mut reader, &mut buf, MAX_LINE_BYTES) {
            Ok(None) => break,
            Ok(Some(truncated)) => ring.push_line(&buf, truncated),
            Err(e) => return Err(LogError::Unreadable(format!("baca {path}: {e}"))),
        }
    }
    let parse_ms = start.elapsed().as_secs_f64() * 1000.0;

    let file_name = Path::new(path)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("dump.txt")
        .to_string();

    let total_seen = ring.total_seen();
    let last_seq = ring.last_seq();
    let malformed = ring.malformed_lines();
    let truncated = ring.truncated_lines();
    let mut entries = ring.entries().clone();
    // `entries` sudah tervalidasi kapasitas & budget oleh LogRing.
    entries.shrink_to_fit();

    Ok(ParsedDump {
        entries,
        total_seen,
        last_seq,
        malformed,
        truncated,
        parse_ms,
        file_bytes,
        file_name,
    })
}

// ── State global (source + filter + ring) ──────────────────────────────────

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SourceKind {
    Idle,
    Own,
    External,
    Import,
}

impl SourceKind {
    pub fn as_str(self) -> &'static str {
        match self {
            SourceKind::Idle => "idle",
            SourceKind::Own => "own",
            SourceKind::External => "external",
            SourceKind::Import => "import",
        }
    }
}

pub struct LogState {
    pub ring: LogRing,
    pub filter: Filter,
    pub source: SourceKind,
    pub source_pid: Option<u32>,
    pub source_name: Option<String>,
    pub streaming: bool,
}

impl LogState {
    fn new() -> Self {
        Self {
            ring: LogRing::new(RING_CAPACITY),
            filter: Filter::new(),
            source: SourceKind::Idle,
            source_pid: None,
            source_name: None,
            streaming: false,
        }
    }
}

static STATE: OnceLock<Mutex<LogState>> = OnceLock::new();

pub fn global_state() -> &'static Mutex<LogState> {
    STATE.get_or_init(|| Mutex::new(LogState::new()))
}

// ── JSON shapes ────────────────────────────────────────────────────────────

#[derive(Serialize, Clone)]
pub struct StatsJson {
    pub total_seen: u64,
    pub dropped_evicted: u64,
    pub buffer_len: usize,
    pub capacity: usize,
    pub last_seq: u64,
    pub malformed: u64,
    pub truncated: u64,
    pub source: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_pid: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_name: Option<String>,
    pub streaming: bool,
}

fn stats_of(state: &LogState) -> StatsJson {
    StatsJson {
        total_seen: state.ring.total_seen(),
        dropped_evicted: state.ring.dropped_evicted(),
        buffer_len: state.ring.len(),
        capacity: state.ring.capacity(),
        last_seq: state.ring.last_seq(),
        malformed: state.ring.malformed_lines(),
        truncated: state.ring.truncated_lines(),
        source: state.source.as_str(),
        source_pid: state.source_pid,
        source_name: state.source_name.clone(),
        streaming: state.streaming,
    }
}

#[derive(Serialize)]
struct EntryJson {
    seq: u64,
    timestamp: String,
    pid: u32,
    tid: u32,
    level: &'static str,
    tag: String,
    message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    raw: Option<String>,
    truncated: bool,
}

impl From<&LogEntry> for EntryJson {
    fn from(e: &LogEntry) -> Self {
        EntryJson {
            seq: e.seq,
            timestamp: e.timestamp.clone(),
            pid: e.pid,
            tid: e.tid,
            level: e.level.as_str(),
            tag: e.tag.clone(),
            message: e.message.clone(),
            raw: e.raw.clone(),
            truncated: e.truncated,
        }
    }
}

#[derive(Serialize)]
struct StatsEnvelope {
    ok: bool,
    stats: StatsJson,
}

#[derive(Serialize)]
struct PollEnvelope {
    ok: bool,
    entries: Vec<EntryJson>,
    next_seq: u64,
    has_more: bool,
    stats: StatsJson,
}

#[derive(Serialize)]
struct FilterEnvelope {
    ok: bool,
    levels_mask: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    pid: Option<u32>,
    query: String,
    stats: StatsJson,
}

#[derive(Serialize)]
struct IngestEnvelope {
    ok: bool,
    ingested: usize,
    stats: StatsJson,
}

#[derive(Serialize)]
struct ImportEnvelope {
    ok: bool,
    lines: u64,
    lines_in_buffer: usize,
    dropped_evicted: u64,
    malformed: u64,
    truncated: u64,
    parse_ms: f64,
    file_bytes: u64,
    file_name: String,
    stats: StatsJson,
}

fn to_json<T: Serialize>(value: &T, fallback_err: &str) -> String {
    serde_json::to_string(value).unwrap_or_else(|_| {
        error_json(&LogError::Unreadable(format!(
            "serializer JSON gagal: {fallback_err}"
        )))
    })
}

// ── API publik (dipanggil JNI; semuanya return String JSON) ────────────────

fn lock_state() -> std::sync::MutexGuard<'static, LogState> {
    // Poison (panic saat lock dipegang) → ambil isi tetap; hook global sudah
    // mencatat payload-nya. Tidak pernah unwrap.
    match global_state().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

/// Mulai sesi live untuk proses sendiri: reset buffer, source=`own`,
/// pid = `std::process::id()`.
pub fn log_start_own() -> String {
    let mut state = lock_state();
    state.ring.clear();
    state.source = SourceKind::Own;
    state.source_pid = Some(std::process::id());
    state.source_name = None;
    state.streaming = true;
    to_json(
        &StatsEnvelope {
            ok: true,
            stats: stats_of(&state),
        },
        "logStartOwn",
    )
}

/// Mulai sesi live untuk PID app lain (butuh READ_LOGS yang sudah di-grant;
/// pengecekan izin ada di sisi Kotlin).
pub fn log_start_external(pid: i64) -> String {
    if pid <= 0 || pid > i64::from(u32::MAX) {
        return error_json(&LogError::InvalidPid(pid));
    }
    let mut state = lock_state();
    state.ring.clear();
    state.source = SourceKind::External;
    state.source_pid = Some(pid as u32);
    state.source_name = None;
    state.streaming = true;
    to_json(
        &StatsEnvelope {
            ok: true,
            stats: stats_of(&state),
        },
        "logStartExternal",
    )
}

/// Hentikan sesi live (isi buffer + filter tetap).
pub fn log_stop() -> String {
    let mut state = lock_state();
    state.streaming = false;
    to_json(
        &StatsEnvelope {
            ok: true,
            stats: stats_of(&state),
        },
        "logStop",
    )
}

/// Ingestion chunk stdout logcat (satu chunk boleh berisi banyak baris).
pub fn log_ingest(chunk: &str) -> String {
    let mut state = lock_state();
    let mut ingested = 0usize;
    for raw_line in chunk.split('\n') {
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        if line.is_empty() {
            continue;
        }
        state.ring.push_line(line.as_bytes(), false);
        ingested += 1;
    }
    to_json(
        &IngestEnvelope {
            ok: true,
            ingested,
            stats: stats_of(&state),
        },
        "logIngest",
    )
}

/// Impor berkas dump `.txt` (sudah disalin Kotlin ke cache internal).
pub fn log_import(path: &str) -> String {
    let parsed = match parse_dump_file(path, MAX_IMPORT_BYTES) {
        Ok(p) => p,
        Err(err) => return error_json(&err),
    };
    let mut state = lock_state();
    state.ring.replace_with(
        parsed.entries,
        parsed.total_seen,
        parsed.last_seq,
        parsed.malformed,
        parsed.truncated,
    );
    state.source = SourceKind::Import;
    state.source_pid = None;
    state.source_name = Some(parsed.file_name.clone());
    state.streaming = false;
    let stats = stats_of(&state);
    to_json(
        &ImportEnvelope {
            ok: true,
            lines: stats.total_seen,
            lines_in_buffer: stats.buffer_len,
            dropped_evicted: stats.dropped_evicted,
            malformed: stats.malformed,
            truncated: stats.truncated,
            parse_ms: parsed.parse_ms,
            file_bytes: parsed.file_bytes,
            file_name: parsed.file_name,
            stats,
        },
        "logImport",
    )
}

/// Ambil batch entry yang cocok filter dengan `seq > since_seq`.
/// `max_lines` di-clamp 1..=[MAX_POLL_LINES] supaya satu panggilan JNI tidak
/// mengirim puluhan ribu baris sekaligus.
pub const MAX_POLL_LINES: usize = 5_000;

pub fn log_poll_batch(since_seq: i64, max_lines: i64) -> String {
    let since = if since_seq < 0 { 0 } else { since_seq as u64 };
    let max = if max_lines <= 0 {
        1usize
    } else {
        (max_lines as usize).min(MAX_POLL_LINES)
    };
    let state = lock_state();
    let result = state.ring.poll(&state.filter, since, max);
    let entries: Vec<EntryJson> = result.entries.iter().map(EntryJson::from).collect();
    to_json(
        &PollEnvelope {
            ok: true,
            entries,
            next_seq: result.next_seq,
            has_more: result.has_more,
            stats: stats_of(&state),
        },
        "logPollBatch",
    )
}

/// Set filter: bitmask level (0 = semua), pid (<=0 = semua), query teks.
pub fn log_set_filter(levels_mask: i64, pid: i64, query: &str) -> String {
    let mut state = lock_state();
    let mask = if levels_mask <= 0 {
        0
    } else {
        (levels_mask as u64 & u64::from(LEVEL_ALL)) as u32
    };
    let pid_opt = if pid <= 0 {
        None
    } else if pid <= i64::from(u32::MAX) {
        Some(pid as u32)
    } else {
        None
    };
    state.filter.set(mask, pid_opt, query);
    to_json(
        &FilterEnvelope {
            ok: true,
            levels_mask: state.filter.levels_mask(),
            pid: state.filter.pid(),
            query: state.filter.query().to_string(),
            stats: stats_of(&state),
        },
        "logSetFilter",
    )
}

/// Kosongkan buffer + statistik (filter dipertahankan).
pub fn log_clear() -> String {
    let mut state = lock_state();
    state.ring.clear();
    state.source = SourceKind::Idle;
    state.source_pid = None;
    state.source_name = None;
    state.streaming = false;
    to_json(
        &StatsEnvelope {
            ok: true,
            stats: stats_of(&state),
        },
        "logClear",
    )
}

pub fn log_stats() -> String {
    let state = lock_state();
    to_json(
        &StatsEnvelope {
            ok: true,
            stats: stats_of(&state),
        },
        "logStats",
    )
}

// ── Benchmark impor: Rust vs parser naive Kotlin ───────────────────────────

#[derive(Serialize)]
struct BenchmarkEnvelope {
    ok: bool,
    /// Waktu Rust: buka + baca berkas + parse threadtime byte-level + isi ring.
    rust_ms: f64,
    /// Waktu parser naive Kotlin di sisi JVM (diukur Kotlin dengan System.nanoTime).
    kotlin_ms: f64,
    lines: u64,
    file_bytes: u64,
    file_name: String,
    malformed: u64,
    /// "rust" | "kotlin" | "tie" — apa adanya, tanpa pembulatan hadiah.
    winner: &'static str,
    note: &'static str,
}

/// Benchmark berkas dump yang sama: Rust parse (`parse_ms`) vs baseline
/// Kotlin naive yang diukur pemanggil (`kotlin_ms`). Tidak menyentuh buffer
/// utama. Jujur: untuk berkas sangat kecil, overhead JNI bisa membuat Kotlin
/// tampak lebih cepat — angka dilaporkan sebagaimana adanya.
pub fn log_benchmark_import(path: &str, kotlin_ms: f64) -> String {
    let parsed = match parse_dump_file(path, MAX_IMPORT_BYTES) {
        Ok(p) => p,
        Err(err) => return error_json(&err),
    };
    let kotlin = if kotlin_ms.is_finite() && kotlin_ms > 0.0 {
        kotlin_ms
    } else {
        0.0
    };
    let winner = if parsed.parse_ms < kotlin {
        "rust"
    } else if kotlin < parsed.parse_ms {
        "kotlin"
    } else {
        "tie"
    };
    let envelope = BenchmarkEnvelope {
        ok: true,
        rust_ms: parsed.parse_ms,
        kotlin_ms: kotlin,
        lines: parsed.total_seen,
        file_bytes: parsed.file_bytes,
        file_name: parsed.file_name,
        malformed: parsed.malformed,
        winner,
        note: "rust_ms = buka+baca+parse byte-level+isi ring (Instant); kotlin_ms = baseline naive Kotlin (nanoTime, readText+split). Satu run, tanpa pemanasan.",
    };
    to_json(&envelope, "logBenchmarkImport")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse_line(line: &str) -> LogEntry {
        build_entry(1, line.as_bytes(), false)
    }

    #[test]
    fn parses_valid_line_for_every_level() {
        let cases = [
            ('V', Level::Verbose),
            ('D', Level::Debug),
            ('I', Level::Info),
            ('W', Level::Warn),
            ('E', Level::Error),
            ('F', Level::Fatal),
            ('A', Level::Assert),
        ];
        for (ch, expected) in cases {
            let line = format!("12-30 09:15:42.123  1234  5678 {ch} MyTag     : hello world");
            let entry = parse_line(&line);
            assert!(entry.raw.is_none(), "level {ch} harus terparse: {line}");
            assert_eq!(entry.level, expected);
            assert_eq!(entry.timestamp, "12-30 09:15:42.123");
            assert_eq!(entry.pid, 1234);
            assert_eq!(entry.tid, 5678);
            assert_eq!(entry.tag, "MyTag");
            assert_eq!(entry.message, "hello world");
            assert!(!entry.truncated);
        }
    }

    #[test]
    fn parses_message_with_colons_and_spaces() {
        let entry = parse_line("01-02 03:04:05.006 42 43 I Tag: a: b : c  ");
        assert_eq!(entry.tag, "Tag");
        assert_eq!(entry.message, "a: b : c  ");
    }

    #[test]
    fn malformed_lines_fall_back_to_raw_unknown() {
        let lines = [
            "bukan baris logcat sama sekali",
            "--------- beginning of main",
            "12-30 09:15:42.123  1234  5678 X BadLevel : nope",
            "12-30 09:15:42.123  1234  5678 I NoColonHere",
            "12-30 09:15:42.123  abc  5678 I Tag : non-digit pid",
            "12-30 09:15:42.123  1234  5678",
        ];
        for line in lines {
            let entry = parse_line(line);
            assert_eq!(entry.level, Level::Unknown, "harus raw: {line}");
            assert_eq!(entry.raw.as_deref(), Some(line));
            assert!(entry.is_raw());
            assert_eq!(entry.pid, 0);
        }
    }

    #[test]
    fn malformed_line_is_kept_in_ring_not_dropped() {
        let mut ring = LogRing::new(10);
        ring.push_line(b"12-30 09:15:42.123  1  2 I Ok : fine", false);
        ring.push_line(b"garbage line", false);
        assert_eq!(ring.len(), 2);
        assert_eq!(ring.malformed_lines(), 1);
        assert_eq!(ring.total_seen(), 2);
        assert_eq!(ring.entries()[1].raw.as_deref(), Some("garbage line"));
    }

    #[test]
    fn ring_evicts_oldest_when_capacity_exceeded() {
        let mut ring = LogRing::with_budget(3, usize::MAX);
        for i in 0..5u32 {
            ring.push_line(format!("12-30 09:15:42.123  1  2 I Tag : msg-{i}").as_bytes(), false);
        }
        assert_eq!(ring.len(), 3);
        assert_eq!(ring.total_seen(), 5);
        assert_eq!(ring.dropped_evicted(), 2);
        assert_eq!(ring.last_seq(), 5);
        let msgs: Vec<&str> = ring.entries().iter().map(|e| e.message.as_str()).collect();
        assert_eq!(msgs, vec!["msg-2", "msg-3", "msg-4"]);
        assert_eq!(ring.entries()[0].seq, 3);
    }

    #[test]
    fn ring_respects_byte_budget() {
        // Budget kecil: tiap entry ≈ 64 + panjang teks; paksa evict.
        let mut ring = LogRing::with_budget(1000, 400);
        for i in 0..10u32 {
            ring.push_line(format!("12-30 09:15:42.123  1  2 I Tag : msg-{i}").as_bytes(), false);
        }
        assert!(ring.len() < 10, "budget byte harus memicu eviction");
        assert!(ring.dropped_evicted() > 0);
        assert_eq!(ring.entries().back().unwrap().message, "msg-9");
    }

    #[test]
    fn clear_resets_entries_and_stats() {
        let mut ring = LogRing::new(5);
        ring.push_line(b"12-30 09:15:42.123  1  2 I Tag : a", false);
        ring.clear();
        assert!(ring.is_empty());
        assert_eq!(ring.total_seen(), 0);
        assert_eq!(ring.last_seq(), 0);
        assert_eq!(ring.dropped_evicted(), 0);
    }

    #[test]
    fn overlong_line_is_truncated_and_flagged() {
        let mut ring = LogRing::new(5);
        let big = "x".repeat(MAX_LINE_BYTES + 1000);
        ring.push_line(big.as_bytes(), false);
        assert_eq!(ring.len(), 1);
        let entry = &ring.entries()[0];
        assert!(entry.truncated);
        assert_eq!(entry.level, Level::Unknown);
        assert_eq!(entry.raw.as_ref().map(|r| r.len()), Some(MAX_LINE_BYTES));
        assert_eq!(ring.truncated_lines(), 1);
    }

    #[test]
    fn empty_lines_are_skipped() {
        let mut ring = LogRing::new(5);
        ring.push_line(b"", false);
        ring.push_line(b"\r", false);
        assert!(ring.is_empty());
        assert_eq!(ring.total_seen(), 0);
    }

    // ── Filter + poll ────────────────────────────────────────────────────

    fn ring_with_samples() -> LogRing {
        let mut ring = LogRing::with_budget(100, usize::MAX);
        ring.push_line(b"12-30 10:00:00.001 100 1 D Net : connecting to example.com", false);
        ring.push_line(b"12-30 10:00:00.002 100 2 I Net : Connected OK", false);
        ring.push_line(b"12-30 10:00:00.003 200 1 W UI  : slow frame 42ms", false);
        ring.push_line(b"12-30 10:00:00.004 200 1 E UI  : crash in Draw", false);
        ring.push_line(b"12-30 10:00:00.005 300 1 I Net : noise line", false);
        ring.push_line(b"garbage raw line", false);
        ring
    }

    #[test]
    fn filter_by_level_mask() {
        let ring = ring_with_samples();
        let mut f = Filter::new();
        f.set(Level::Error.bit() | Level::Warn.bit(), None, "");
        let out = ring.poll(&f, 0, 100);
        let levels: Vec<&str> = out.entries.iter().map(|e| e.level.as_str()).collect();
        assert_eq!(levels, vec!["W", "E"]);
        assert_eq!(out.entries.len(), 2);
    }

    #[test]
    fn filter_mask_zero_means_all_levels() {
        let ring = ring_with_samples();
        let mut f = Filter::new();
        f.set(0, None, "");
        assert_eq!(f.levels_mask(), LEVEL_ALL);
        assert_eq!(ring.poll(&f, 0, 100).entries.len(), 6);
    }

    #[test]
    fn filter_by_pid() {
        let ring = ring_with_samples();
        let mut f = Filter::new();
        f.set(0, Some(200), "");
        let out = ring.poll(&f, 0, 100);
        assert_eq!(out.entries.len(), 2);
        assert!(out.entries.iter().all(|e| e.pid == 200));
    }

    #[test]
    fn filter_query_is_case_insensitive_over_tag_message_raw() {
        let ring = ring_with_samples();
        let mut f = Filter::new();

        f.set(0, None, "NET"); // tag
        assert_eq!(ring.poll(&f, 0, 100).entries.len(), 3);

        f.set(0, None, "connected"); // message (huruf kecil vs "Connected")
        let out = ring.poll(&f, 0, 100);
        assert_eq!(out.entries.len(), 1);
        assert_eq!(out.entries[0].seq, 2);

        f.set(0, None, "GARBAGE"); // raw line
        let out = ring.poll(&f, 0, 100);
        assert_eq!(out.entries.len(), 1);
        assert!(out.entries[0].is_raw());
    }

    #[test]
    fn filter_combines_level_pid_and_query() {
        let ring = ring_with_samples();
        let mut f = Filter::new();
        f.set(Level::Info.bit(), Some(100), "conn");
        let out = ring.poll(&f, 0, 100);
        assert_eq!(out.entries.len(), 1);
        assert_eq!(out.entries[0].seq, 2);
    }

    #[test]
    fn poll_pages_with_since_seq_and_has_more() {
        let ring = ring_with_samples();
        let f = Filter::new();
        let page1 = ring.poll(&f, 0, 4);
        assert_eq!(page1.entries.len(), 4);
        assert_eq!(page1.next_seq, 4);
        assert!(page1.has_more);

        let page2 = ring.poll(&f, page1.next_seq, 4);
        assert_eq!(page2.entries.len(), 2);
        assert_eq!(page2.next_seq, 6);
        assert!(!page2.has_more);

        let page3 = ring.poll(&f, page2.next_seq, 4);
        assert!(page3.entries.is_empty());
        assert_eq!(page3.next_seq, page2.next_seq);
    }

    // ── Import / error paths ─────────────────────────────────────────────

    static TEST_GUARD: Mutex<()> = Mutex::new(());
    static TEMP_COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

    fn write_temp(tag: &str, bytes: &[u8]) -> std::path::PathBuf {
        let n = TEMP_COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "tinker_fastlog_{}_{}_{}.txt",
            std::process::id(),
            tag,
            n
        ));
        fs::write(&path, bytes).expect("tulis temp");
        path
    }

    #[test]
    fn import_parses_dump_and_reports_stats() {
        let path = write_temp(
            "ok",
            b"12-30 10:00:00.001 100 1 I Tag : satu\n12-30 10:00:00.002 100 1 E Tag : dua\nnot a log line\n",
        );
        let parsed = parse_dump_file(path.to_str().unwrap(), MAX_IMPORT_BYTES).expect("harus sukses");
        assert_eq!(parsed.total_seen, 3);
        assert_eq!(parsed.last_seq, 3);
        assert_eq!(parsed.malformed, 1);
        assert_eq!(parsed.entries.len(), 3);
        assert_eq!(parsed.entries[0].message, "satu");
        assert_eq!(parsed.entries[2].raw.as_deref(), Some("not a log line"));
        let _ = fs::remove_file(path);
    }

    #[test]
    fn import_empty_path_is_error() {
        assert_eq!(parse_dump_file("  ", MAX_IMPORT_BYTES).unwrap_err(), LogError::EmptyPath);
    }

    #[test]
    fn import_missing_file_is_unreadable_error() {
        let err = parse_dump_file("/tidak/ada/berkas.txt", MAX_IMPORT_BYTES).unwrap_err();
        assert_eq!(err.code(), "unreadable");
        let json = error_json(&err);
        assert!(json.contains("\"ok\":false"));
        assert!(json.contains("unreadable"));
    }

    #[test]
    fn import_empty_file_is_error() {
        let path = write_temp("empty", b"");
        let err = parse_dump_file(path.to_str().unwrap(), MAX_IMPORT_BYTES).unwrap_err();
        assert_eq!(err, LogError::EmptyFile);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn import_binary_file_is_not_text_error() {
        let path = write_temp("bin", &[0x7f, b'E', b'L', b'F', 0, 1, 2, 3, 0, 9]);
        let err = parse_dump_file(path.to_str().unwrap(), MAX_IMPORT_BYTES).unwrap_err();
        assert_eq!(err, LogError::NotText);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn import_file_over_limit_is_error() {
        let path = write_temp("big", b"12-30 10:00:00.001 1 1 I T : x\n");
        let err = parse_dump_file(path.to_str().unwrap(), 4).unwrap_err();
        assert!(matches!(err, LogError::FileTooLarge { .. }));
        let _ = fs::remove_file(path);
    }

    #[test]
    fn import_overlong_line_is_capped_without_oom() {
        let mut bytes = b"12-30 10:00:00.001 1 1 I Tag : ".to_vec();
        bytes.extend(std::iter::repeat_n(b'z', MAX_LINE_BYTES * 2));
        bytes.push(b'\n');
        bytes.extend_from_slice(b"12-30 10:00:00.002 1 1 I Tag : after\n");
        let path = write_temp("long", &bytes);
        let parsed = parse_dump_file(path.to_str().unwrap(), MAX_IMPORT_BYTES).expect("harus sukses");
        assert_eq!(parsed.total_seen, 2);
        assert_eq!(parsed.truncated, 1);
        assert!(parsed.entries[0].truncated);
        assert!(parsed.entries[0].raw.as_ref().unwrap().len() <= MAX_LINE_BYTES);
        assert_eq!(parsed.entries[1].message, "after");
        let _ = fs::remove_file(path);
    }

    #[test]
    fn global_api_own_ingest_poll_filter_clear() {
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        let started = log_start_own();
        assert!(started.contains("\"ok\":true"));
        assert!(started.contains("\"source\":\"own\""));

        let ingested = log_ingest(
            "12-30 10:00:00.001 100 1 I T : halo\n12-30 10:00:00.002 100 1 E T : boom\n",
        );
        assert!(ingested.contains("\"ingested\":2"));

        let polled = log_poll_batch(0, 10);
        assert!(polled.contains("\"ok\":true"));
        assert!(polled.contains("halo"));
        assert!(polled.contains("boom"));

        let filtered = log_set_filter((1 << 4) as i64, -1, "");
        assert!(filtered.contains("\"levels_mask\":16"));
        let polled = log_poll_batch(0, 10);
        assert!(polled.contains("boom"));
        assert!(!polled.contains("halo"));

        let cleared = log_clear();
        assert!(cleared.contains("\"total_seen\":0"));
        assert!(cleared.contains("\"buffer_len\":0"));
        log_set_filter(0, -1, "");
    }

    #[test]
    fn global_start_external_rejects_invalid_pid() {
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        let out = log_start_external(0);
        assert!(out.contains("invalid_pid"));
        let out = log_start_external(-5);
        assert!(out.contains("invalid_pid"));
    }
    #[test]
    fn tinker_log_formatted_lines_roundtrip_ingest_to_poll() {
        // Format persis keluaran `TinkerLog.format` (Kotlin, rev D):
        // `MM-DD HH:MM:SS.mmm  PID  TID L TAG: message`
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        log_start_own();
        let ingested = log_ingest(
            "12-30 10:22:37.450 11860 11860 I Tinker: TinkerApp onCreate\n\
             12-30 10:22:37.451 11860 11860 W FastLog: External: READ_LOGS belum di-grant",
        );
        assert!(ingested.contains("\"ingested\":2"), "ingest: {ingested}");
        assert!(ingested.contains("\"source\":\"own\""));

        let polled = log_poll_batch(0, 10);
        assert!(polled.contains("\"tag\":\"Tinker\""), "poll: {polled}");
        assert!(polled.contains("\"level\":\"I\""));
        assert!(polled.contains("\"message\":\"TinkerApp onCreate\""));
        assert!(polled.contains("\"tag\":\"FastLog\""));
        assert!(polled.contains("\"level\":\"W\""));
        // Tidak ada baris yang jatuh ke raw fallback.
        assert!(!polled.contains("\"raw\""), "tidak boleh ada raw: {polled}");
        assert!(polled.contains("\"malformed\":0"));

        log_clear();
        log_set_filter(0, -1, "");
    }

    #[test]
    fn import_over_5000_lines_pages_latest_then_older() {
        // File 6000 baris: window terbaru 5000, lalu "Muat lebih lama" 1000.
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        let mut bytes = String::new();
        for i in 1..=6000u32 {
            bytes.push_str(&format!("12-30 10:00:00.001 100 1 I Tag : baris-{i}\n"));
        }
        let path = write_temp("paging", bytes.as_bytes());
        let imported = log_import(path.to_str().unwrap());
        assert!(imported.contains("\"ok\":true"), "import: {imported}");
        assert!(imported.contains("\"lines\":6000"));
        assert!(imported.contains("\"source\":\"import\""));
        assert!(imported.contains("\"malformed\":0"));

        let last_seq = 6000u64;
        let from_latest = last_seq.saturating_sub(5000);
        let window = log_poll_batch(from_latest as i64, 5000);
        let value: serde_json::Value = serde_json::from_str(&window).expect("JSON valid");
        let entries = value["entries"].as_array().expect("entries");
        assert_eq!(entries.len(), 5000);
        assert_eq!(entries[0]["seq"], 1001);
        assert_eq!(entries[0]["message"], "baris-1001");
        assert_eq!(entries[4999]["message"], "baris-6000");
        assert_eq!(value["has_more"], false);

        // "Muat lebih lama": persis seperti `loadOlder` Kotlin —
        // from = max(0, firstSeq-1-5000) = 0, limit 5000 → seq 1..5000,
        // lalu `FastLogWindow.prependOlder` menyaring seq < firstSeq (1001)
        // sehingga tersisa 1000 baris lama (1..1000).
        let older_from = 1001u64.saturating_sub(1).saturating_sub(5000);
        assert_eq!(older_from, 0);
        let older = log_poll_batch(older_from as i64, 5000);
        let older_value: serde_json::Value = serde_json::from_str(&older).expect("JSON valid");
        let older_entries = older_value["entries"].as_array().expect("entries");
        assert_eq!(older_entries.len(), 5000);
        assert_eq!(older_entries[0]["seq"], 1);
        let before: Vec<&serde_json::Value> = older_entries
            .iter()
            .filter(|e| e["seq"].as_u64().unwrap_or(0) < 1001)
            .collect();
        assert_eq!(before.len(), 1000);
        assert_eq!(before[0]["message"], "baris-1");
        assert_eq!(before[999]["message"], "baris-1000");

        let _ = fs::remove_file(path);
        log_clear();
        log_set_filter(0, -1, "");
    }

    #[test]
    fn failed_import_keeps_previous_buffer_untouched() {
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        log_start_own();
        log_ingest("12-30 10:00:00.001 100 1 I T : tetap-ada\n");
        let before = log_stats();

        let path = write_temp("binimport", &[0x7f, b'E', b'L', b'F', 0, 1, 2, 3]);
        let failed = log_import(path.to_str().unwrap());
        assert!(failed.contains("\"ok\":false"), "harus gagal: {failed}");
        assert!(failed.contains("not_text"));
        assert_eq!(log_stats(), before, "import gagal tidak boleh mengubah buffer");

        let _ = fs::remove_file(path);
        log_clear();
        log_set_filter(0, -1, "");
    }

    #[test]
    fn benchmark_smoke_with_fixture() {
        let fixture = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/sample_logcat.txt");
        let out = log_benchmark_import(fixture, 5.0);
        assert!(out.contains("\"ok\":true"), "benchmark gagal: {out}");
        assert!(out.contains("\"rust_ms\":"));
        assert!(out.contains("\"kotlin_ms\":5.0"));
        assert!(out.contains("\"winner\":"));
        // fixture 409 baris (9 di antaranya raw: 5 "beginning of main" + 4 garbage)
        assert!(out.contains("\"lines\":409"), "lines: {out}");
        assert!(out.contains("\"malformed\":9"), "malformed: {out}");
    }

    #[test]
    fn benchmark_missing_file_is_clean_error() {
        let out = log_benchmark_import("/tidak/ada/dump.txt", 1.0);
        assert!(out.contains("\"ok\":false"));
        assert!(out.contains("unreadable"));
    }

    #[test]
    fn benchmark_does_not_touch_global_buffer() {
        let _guard = TEST_GUARD.lock().unwrap_or_else(|p| p.into_inner());
        log_clear();
        log_ingest("12-30 10:00:00.001 100 1 I T : halo\n");
        let before = log_stats();
        let fixture = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/sample_logcat.txt");
        let bench = log_benchmark_import(fixture, 3.0);
        assert!(bench.contains("\"ok\":true"));
        let after = log_stats();
        assert_eq!(before, after);
        log_clear();
        log_set_filter(0, -1, "");
    }

}
