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

use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};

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
}
