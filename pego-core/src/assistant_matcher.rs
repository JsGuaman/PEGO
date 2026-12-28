use crate::title_cleaner;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalPlaylistInput {
    pub id: i64,
    pub name: String,
    #[serde(default)]
    pub track_count: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalTrackInput {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub clean_title: String,
    pub artist: String,
    #[serde(default)]
    pub album: String,
    #[serde(default)]
    pub downloaded: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MatchedPlaylist {
    pub id: i64,
    pub name: String,
    pub track_count: usize,
    pub score: f64,
    pub exact: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MatchedTrack {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub downloaded: bool,
    pub score: f64,
    pub exact: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct MatchedArtist {
    pub name: String,
    pub track_count: usize,
    pub score: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct LibraryMatchReport {
    pub normalized_query: String,
    pub phonetic_query: String,
    pub top_playlists: Vec<MatchedPlaylist>,
    pub top_tracks: Vec<MatchedTrack>,
    pub top_artists: Vec<MatchedArtist>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SongComparisonItem {
    pub query: String,
    pub found_locally: bool,
    pub downloaded: bool,
    pub matched_track_id: Option<String>,
    pub matched_title: Option<String>,
    pub matched_artist: Option<String>,
    pub score: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SongComparisonReport {
    pub total_requested: usize,
    pub found_downloaded_count: usize,
    pub missing_count: usize,
    pub items: Vec<SongComparisonItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct WakeWordDetection {
    pub triggered: bool,
    pub score: f64,
    pub matched_phrase: Option<String>,
    pub command_after_wake: String,
}

/// Spanish + Spanglish phonetic normalization tolerant to Android SpeechRecognizer errors
/// (e.g., "jim" <-> "gym", "fey" <-> "feid", "peggo" <-> "pego", "b/v", "c/s/z", "ll/y", silent "h").
pub fn phonetic_es(input: &str) -> String {
    let norm = title_cleaner::normalize_for_matching(input);
    if norm.is_empty() {
        return String::new();
    }

    let mut out = String::with_capacity(norm.len());
    let chars: Vec<char> = norm.chars().collect();
    let len = chars.len();
    let mut i = 0;

    while i < len {
        let c = chars[i];
        let next = if i + 1 < len { Some(chars[i + 1]) } else { None };
        let next2 = if i + 2 < len { Some(chars[i + 2]) } else { None };

        if c.is_whitespace() {
            if !out.ends_with(' ') && !out.is_empty() {
                out.push(' ');
            }
            i += 1;
            continue;
        }

        // Handle digraphs & Spanish/English sound equivalents
        let mapped: Option<char> = match (c, next) {
            // ch stays distinct from c/h
            ('c', Some('h')) => {
                out.push('x');
                i += 2;
                continue;
            }
            // sh / sch -> x
            ('s', Some('h')) => {
                out.push('x');
                i += 2;
                continue;
            }
            // ll -> y
            ('l', Some('l')) => {
                i += 2;
                Some('y')
            }
            // qu + e/i -> k
            ('q', Some('u')) if matches!(next2, Some('e') | Some('i')) => {
                i += 2;
                Some('k')
            }
            // gu + e/i -> g
            ('g', Some('u')) if matches!(next2, Some('e') | Some('i')) => {
                i += 2;
                Some('g')
            }
            // ph -> f
            ('p', Some('h')) => {
                i += 2;
                Some('f')
            }
            // th -> t
            ('t', Some('h')) => {
                i += 2;
                Some('t')
            }
            // c + e/i -> s, otherwise k
            ('c', Some('e')) | ('c', Some('i')) => {
                i += 1;
                Some('s')
            }
            ('c', _) => {
                i += 1;
                Some('k')
            }
            // g + e/i/y -> j (e.g. "gym" -> "jim")
            ('g', Some('e')) | ('g', Some('i')) | ('g', Some('y')) => {
                i += 1;
                Some('j')
            }
            // silent h
            ('h', _) => {
                i += 1;
                None
            }
            // v -> b
            ('v', _) => {
                i += 1;
                Some('b')
            }
            // z -> s
            ('z', _) => {
                i += 1;
                Some('s')
            }
            // q -> k
            ('q', _) => {
                i += 1;
                Some('k')
            }
            // w -> u
            ('w', _) => {
                i += 1;
                Some('u')
            }
            // y between consonants or end of word often sounds like i (e.g. "gym" -> "jim")
            ('y', _) => {
                i += 1;
                Some('i')
            }
            _ => {
                i += 1;
                Some(c)
            }
        };

        if let Some(ch) = mapped {
            // Collapse consecutive duplicate characters ("peggo" -> "pego", "tt" -> "t")
            if out.chars().last() != Some(ch) {
                out.push(ch);
            }
        }
    }

    out.trim().to_string()
}

/// Damerau-Levenshtein edit distance (supports adjacent transpositions).
pub fn damerau_levenshtein(a: &str, b: &str) -> usize {
    let a_chars: Vec<char> = a.chars().collect();
    let b_chars: Vec<char> = b.chars().collect();
    let m = a_chars.len();
    let n = b_chars.len();
    if m == 0 {
        return n;
    }
    if n == 0 {
        return m;
    }

    let mut d = vec![vec![0usize; n + 1]; m + 1];
    for i in 0..=m {
        d[i][0] = i;
    }
    for j in 0..=n {
        d[0][j] = j;
    }

    for i in 1..=m {
        for j in 1..=n {
            let cost = if a_chars[i - 1] == b_chars[j - 1] { 0 } else { 1 };
            let mut best = (d[i - 1][j] + 1)
                .min(d[i][j - 1] + 1)
                .min(d[i - 1][j - 1] + cost);
            if i > 1
                && j > 1
                && a_chars[i - 1] == b_chars[j - 2]
                && a_chars[i - 2] == b_chars[j - 1]
            {
                best = best.min(d[i - 2][j - 2] + 1);
            }
            d[i][j] = best;
        }
    }
    d[m][n]
}

pub fn normalized_edit_similarity(a: &str, b: &str) -> f64 {
    if a.is_empty() && b.is_empty() {
        return 1.0;
    }
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    let max_len = a.chars().count().max(b.chars().count());
    if max_len == 0 {
        return 1.0;
    }
    let dist = damerau_levenshtein(a, b);
    (1.0 - (dist as f64 / max_len as f64)).clamp(0.0, 1.0)
}

/// Jaro-Winkler similarity in [0.0, 1.0], rewarding common prefixes and small typos.
pub fn jaro_winkler(a: &str, b: &str) -> f64 {
    let a_chars: Vec<char> = a.chars().collect();
    let b_chars: Vec<char> = b.chars().collect();
    let len_a = a_chars.len();
    let len_b = b_chars.len();
    if len_a == 0 && len_b == 0 {
        return 1.0;
    }
    if len_a == 0 || len_b == 0 {
        return 0.0;
    }

    let match_dist = (len_a.max(len_b) / 2).saturating_sub(1);
    let mut a_matched = vec![false; len_a];
    let mut b_matched = vec![false; len_b];

    let mut matches = 0usize;
    for i in 0..len_a {
        let start = i.saturating_sub(match_dist);
        let end = (i + match_dist + 1).min(len_b);
        for j in start..end {
            if b_matched[j] || a_chars[i] != b_chars[j] {
                continue;
            }
            a_matched[i] = true;
            b_matched[j] = true;
            matches += 1;
            break;
        }
    }

    if matches == 0 {
        return 0.0;
    }

    let mut transpositions = 0usize;
    let mut k = 0usize;
    for i in 0..len_a {
        if !a_matched[i] {
            continue;
        }
        while !b_matched[k] {
            k += 1;
        }
        if a_chars[i] != b_chars[k] {
            transpositions += 1;
        }
        k += 1;
    }

    let m = matches as f64;
    let jaro = (m / len_a as f64 + m / len_b as f64 + (m - (transpositions as f64 / 2.0)) / m) / 3.0;

    let prefix_len = a_chars
        .iter()
        .zip(b_chars.iter())
        .take(4)
        .take_while(|(ca, cb)| ca == cb)
        .count();

    (jaro + (prefix_len as f64 * 0.1 * (1.0 - jaro))).clamp(0.0, 1.0)
}

fn fuzzy_token_match_score(query_tokens: &[&str], candidate_tokens: &[&str]) -> f64 {
    if query_tokens.is_empty() || candidate_tokens.is_empty() {
        return 0.0;
    }
    let mut sum = 0.0;
    for qt in query_tokens {
        let mut best = 0.0_f64;
        for ct in candidate_tokens {
            if qt == ct {
                best = 1.0;
                break;
            }
            if ct.starts_with(qt) || qt.starts_with(ct) {
                let ratio = (qt.len().min(ct.len()) as f64 / qt.len().max(ct.len()) as f64).max(0.78);
                best = best.max(ratio);
            }
            let edit = normalized_edit_similarity(qt, ct);
            let jw = jaro_winkler(qt, ct);
            best = best.max((edit * 0.55 + jw * 0.45).min(0.95));
        }
        sum += best;
    }
    (sum / query_tokens.len() as f64).clamp(0.0, 1.0)
}

/// Combined exact + substring + phonetic + fuzzy similarity in [0.0, 1.0].
pub fn fuzzy_similarity(query: &str, candidate: &str) -> f64 {
    let q_norm = title_cleaner::normalize_for_matching(query);
    let c_norm = title_cleaner::normalize_for_matching(candidate);
    if q_norm.is_empty() || c_norm.is_empty() {
        return 0.0;
    }
    if q_norm == c_norm {
        return 1.0;
    }

    let q_phon = phonetic_es(&q_norm);
    let c_phon = phonetic_es(&c_norm);
    if !q_phon.is_empty() && q_phon == c_phon {
        return 0.96;
    }

    let mut score = 0.0_f64;

    if c_norm.contains(&q_norm) || q_norm.contains(&c_norm) {
        let len_ratio = q_norm.len().min(c_norm.len()) as f64 / q_norm.len().max(c_norm.len()) as f64;
        score = score.max(0.76 + 0.20 * len_ratio);
    }
    if !q_phon.is_empty() && !c_phon.is_empty() && (c_phon.contains(&q_phon) || q_phon.contains(&c_phon)) {
        let len_ratio = q_phon.len().min(c_phon.len()) as f64 / q_phon.len().max(c_phon.len()) as f64;
        score = score.max(0.74 + 0.20 * len_ratio);
    }

    let q_tokens: Vec<&str> = q_norm.split_whitespace().collect();
    let c_tokens: Vec<&str> = c_norm.split_whitespace().collect();
    let q_phon_tokens: Vec<&str> = q_phon.split_whitespace().collect();
    let c_phon_tokens: Vec<&str> = c_phon.split_whitespace().collect();

    let token_raw = fuzzy_token_match_score(&q_tokens, &c_tokens);
    let token_phon = fuzzy_token_match_score(&q_phon_tokens, &c_phon_tokens);
    let full_edit = normalized_edit_similarity(&q_norm, &c_norm);
    let phon_edit = normalized_edit_similarity(&q_phon, &c_phon);
    let jw_raw = jaro_winkler(&q_norm, &c_norm);
    let jw_phon = jaro_winkler(&q_phon, &c_phon);

    let blended = (token_raw * 0.42 + token_phon * 0.38 + jw_phon.max(jw_raw) * 0.20)
        .max(phon_edit * 0.92)
        .max(full_edit * 0.92);

    score.max(blended).clamp(0.0, 1.0)
}

/// Ranks local playlists, tracks, and artists against a spoken query in < 5ms.
/// Used both for instant Rust voice execution AND compact RAG candidate injection for LLMs.
pub fn match_local_library(
    query: &str,
    playlists: &[LocalPlaylistInput],
    tracks: &[LocalTrackInput],
    top_k: usize,
) -> LibraryMatchReport {
    let k = top_k.clamp(1, 25);
    let norm_query = title_cleaner::normalize_for_matching(query);
    let phon_query = phonetic_es(&norm_query);

    // 1. Playlists
    let mut matched_playlists: Vec<MatchedPlaylist> = playlists
        .iter()
        .filter_map(|pl| {
            let s = fuzzy_similarity(&norm_query, &pl.name);
            let norm_name = title_cleaner::normalize_for_matching(&pl.name);
            let exact = !norm_query.is_empty() && (norm_name == norm_query || phonetic_es(&norm_name) == phon_query);
            if s >= 0.35 || exact {
                Some(MatchedPlaylist {
                    id: pl.id,
                    name: pl.name.clone(),
                    track_count: pl.track_count,
                    score: round3(s),
                    exact,
                })
            } else {
                None
            }
        })
        .collect();
    matched_playlists.sort_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| b.track_count.cmp(&a.track_count))
    });
    matched_playlists.truncate(k);

    // 2. Tracks
    let mut matched_tracks: Vec<MatchedTrack> = tracks
        .iter()
        .filter_map(|tr| {
            let title_display = if tr.clean_title.trim().is_empty() {
                tr.title.as_str()
            } else {
                tr.clean_title.as_str()
            };
            let title_score = fuzzy_similarity(&norm_query, title_display);
            let artist_score = fuzzy_similarity(&norm_query, &tr.artist);
            let combined_str = format!("{} {}", tr.artist, title_display);
            let combined_score = fuzzy_similarity(&norm_query, &combined_str);

            // Slight bonus for already-downloaded local songs when scores are tied
            let best_base = title_score.max(combined_score).max(artist_score * 0.88);
            let final_score = if tr.downloaded {
                (best_base + 0.02).min(1.0)
            } else {
                best_base
            };

            let norm_t = title_cleaner::normalize_for_matching(title_display);
            let exact = !norm_query.is_empty()
                && (norm_t == norm_query
                    || phonetic_es(&norm_t) == phon_query
                    || title_cleaner::normalize_for_matching(&combined_str) == norm_query);

            if best_base >= 0.36 || exact {
                Some(MatchedTrack {
                    id: tr.id.clone(),
                    title: title_display.to_string(),
                    artist: tr.artist.clone(),
                    downloaded: tr.downloaded,
                    score: round3(final_score),
                    exact,
                })
            } else {
                None
            }
        })
        .collect();
    matched_tracks.sort_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| b.downloaded.cmp(&a.downloaded))
    });
    matched_tracks.truncate(k.max(8));

    // 3. Unique Artists
    let mut artist_counts: std::collections::HashMap<String, (String, usize)> =
        std::collections::HashMap::new();
    for tr in tracks {
        let primary = title_cleaner::extract_primary_artist(&tr.artist);
        let key = title_cleaner::normalize_for_matching(&primary);
        if key.is_empty() {
            continue;
        }
        artist_counts
            .entry(key)
            .and_modify(|e| e.1 += 1)
            .or_insert((primary, 1));
    }

    let mut matched_artists: Vec<MatchedArtist> = artist_counts
        .into_values()
        .filter_map(|(name, count)| {
            let s = fuzzy_similarity(&norm_query, &name);
            if s >= 0.40 {
                Some(MatchedArtist {
                    name,
                    track_count: count,
                    score: round3(s),
                })
            } else {
                None
            }
        })
        .collect();
    matched_artists.sort_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| b.track_count.cmp(&a.track_count))
    });
    matched_artists.truncate(k.min(6));

    LibraryMatchReport {
        normalized_query: norm_query,
        phonetic_query: phon_query,
        top_playlists: matched_playlists,
        top_tracks: matched_tracks,
        top_artists: matched_artists,
    }
}

/// Compares a list of requested song/artist queries against the user's local library,
/// identifying which songs are already downloaded locally vs missing.
pub fn compare_requested_songs(
    requested_queries: &[String],
    tracks: &[LocalTrackInput],
) -> SongComparisonReport {
    let mut items = Vec::with_capacity(requested_queries.len());
    let mut seen_queries: HashSet<String> = HashSet::new();
    let mut found_downloaded = 0usize;

    for raw_q in requested_queries {
        let q = raw_q.trim();
        if q.is_empty() {
            continue;
        }
        let dedup_key = title_cleaner::normalize_for_matching(q);
        if !seen_queries.insert(dedup_key.clone()) {
            continue;
        }

        let best = tracks
            .iter()
            .map(|tr| {
                let title_display = if tr.clean_title.trim().is_empty() {
                    tr.title.as_str()
                } else {
                    tr.clean_title.as_str()
                };
                let title_sim = fuzzy_similarity(q, title_display);
                let combined_sim = fuzzy_similarity(q, &format!("{} {}", tr.artist, title_display));
                let score = title_sim.max(combined_sim);
                (tr, title_display, score)
            })
            .max_by(|a, b| {
                a.2.partial_cmp(&b.2)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| a.0.downloaded.cmp(&b.0.downloaded))
            });

        if let Some((tr, title_display, score)) = best {
            if score >= 0.68 {
                if tr.downloaded {
                    found_downloaded += 1;
                }
                items.push(SongComparisonItem {
                    query: q.to_string(),
                    found_locally: true,
                    downloaded: tr.downloaded,
                    matched_track_id: Some(tr.id.clone()),
                    matched_title: Some(title_display.to_string()),
                    matched_artist: Some(tr.artist.clone()),
                    score: round3(score),
                });
                continue;
            }
        }

        items.push(SongComparisonItem {
            query: q.to_string(),
            found_locally: false,
            downloaded: false,
            matched_track_id: None,
            matched_title: None,
            matched_artist: None,
            score: 0.0,
        });
    }

    let total = items.len();
    let missing = total.saturating_sub(found_downloaded);

    SongComparisonReport {
        total_requested: total,
        found_downloaded_count: found_downloaded,
        missing_count: missing,
        items,
    }
}

/// Detects the custom wake word ("Oye PEGO" / "Hey PEGO" / "Ok PEGO") using Spanish phonetic
/// fuzzy matching tolerant to Android STT errors ("oye peggo", "oye pegó", "oie pego", "ey pego").
/// Also extracts any immediate command spoken in the same breath after the wake word.
pub fn detect_wake_word(transcript: &str, custom_wake_word: &str) -> WakeWordDetection {
    let norm = title_cleaner::normalize_for_matching(transcript);
    if norm.is_empty() {
        return WakeWordDetection {
            triggered: false,
            score: 0.0,
            matched_phrase: None,
            command_after_wake: String::new(),
        };
    }

    let mut target_phrases = vec![
        "oye pego".to_string(),
        "hey pego".to_string(),
        "ok pego".to_string(),
        "oie pego".to_string(),
    ];
    let custom_norm = title_cleaner::normalize_for_matching(custom_wake_word);
    if !custom_norm.is_empty() && !target_phrases.contains(&custom_norm) {
        target_phrases.insert(0, custom_norm);
    }

    let words: Vec<&str> = norm.split_whitespace().collect();
    let mut best_score = 0.0_f64;
    let mut best_end_idx = 0usize;
    let mut best_phrase: Option<String> = None;

    // Scan a sliding 2-word (and 1-word merged like "oyepego") window across the transcript
    for start in 0..words.len() {
        for span in [2usize, 1usize] {
            let end = start + span;
            if end > words.len() {
                continue;
            }
            let slice = words[start..end].join(" ");
            for target in &target_phrases {
                let target_no_space = target.replace(' ', "");
                let sim = if span == 1 {
                    fuzzy_similarity(&slice, &target_no_space)
                } else {
                    fuzzy_similarity(&slice, target)
                };
                if sim > best_score {
                    best_score = sim;
                    best_end_idx = end;
                    best_phrase = Some(slice.clone());
                }
            }
        }
    }

    let triggered = best_score >= 0.84;
    let command_after_wake = if triggered && best_end_idx < words.len() {
        words[best_end_idx..].join(" ")
    } else {
        String::new()
    };

    WakeWordDetection {
        triggered,
        score: round3(best_score),
        matched_phrase: if triggered { best_phrase } else { None },
        command_after_wake,
    }
}

fn round3(v: f64) -> f64 {
    (v * 1000.0).round() / 1000.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn phonetic_handles_spanish_stt_typos() {
        assert_eq!(phonetic_es("Gym"), phonetic_es("jim"));
        assert_eq!(phonetic_es("Peggo"), phonetic_es("Pego"));
        assert_eq!(phonetic_es("Vibra"), phonetic_es("Bibra"));
        assert!(fuzzy_similarity("jim", "Gym") >= 0.95);
        assert!(fuzzy_similarity("fey", "Feid") >= 0.72);
    }

    #[test]
    fn ranks_playlists_and_tracks_with_typos() {
        let playlists = vec![
            LocalPlaylistInput {
                id: 1,
                name: "Gym Pesado".into(),
                track_count: 18,
            },
            LocalPlaylistInput {
                id: 2,
                name: "Chill Noche".into(),
                track_count: 12,
            },
        ];
        let tracks = vec![
            LocalTrackInput {
                id: "t1".into(),
                title: "Blinding Lights".into(),
                clean_title: "Blinding Lights".into(),
                artist: "The Weeknd".into(),
                album: "After Hours".into(),
                downloaded: true,
            },
            LocalTrackInput {
                id: "t2".into(),
                title: "Instant Crush".into(),
                clean_title: "Instant Crush".into(),
                artist: "Daft Punk".into(),
                album: "RAM".into(),
                downloaded: true,
            },
        ];

        let pl_report = match_local_library("jim pesado", &playlists, &tracks, 5);
        assert_eq!(pl_report.top_playlists.first().map(|p| p.id), Some(1));
        assert!(pl_report.top_playlists[0].score >= 0.90);

        let tr_report = match_local_library("blinding lites", &playlists, &tracks, 5);
        assert_eq!(tr_report.top_tracks.first().map(|t| t.id.as_str()), Some("t1"));
        assert!(tr_report.top_tracks[0].score >= 0.78);
    }

    #[test]
    fn compares_requested_songs_against_local_downloads() {
        let tracks = vec![
            LocalTrackInput {
                id: "t1".into(),
                title: "Blinding Lights".into(),
                clean_title: "Blinding Lights".into(),
                artist: "The Weeknd".into(),
                album: "".into(),
                downloaded: true,
            },
            LocalTrackInput {
                id: "t2".into(),
                title: "Starboy".into(),
                clean_title: "Starboy".into(),
                artist: "The Weeknd".into(),
                album: "".into(),
                downloaded: true,
            },
        ];
        let requested = vec![
            "Blinding Lights".to_string(),
            "Starboy".to_string(),
            "Bohemian Rhapsody".to_string(),
        ];

        let report = compare_requested_songs(&requested, &tracks);
        assert_eq!(report.total_requested, 3);
        assert_eq!(report.found_downloaded_count, 2);
        assert_eq!(report.missing_count, 1);
        assert!(report.items[0].downloaded);
        assert!(report.items[1].downloaded);
        assert!(!report.items[2].found_locally);
    }

    #[test]
    fn detects_oye_pego_wake_word_and_extracts_command() {
        let d1 = detect_wake_word("Oye peggo pon la playlist gym en aleatorio", "Oye PEGO");
        assert!(d1.triggered);
        assert!(d1.score >= 0.90);
        assert_eq!(d1.command_after_wake, "pon la playlist gym en aleatorio");

        let d2 = detect_wake_word("Hey pego", "Oye PEGO");
        assert!(d2.triggered);
        assert_eq!(d2.command_after_wake, "");

        let d3 = detect_wake_word("hola como estas hoy", "Oye PEGO");
        assert!(!d3.triggered);
    }
}
