use crate::title_cleaner;
use crate::TrackDto;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;
use url::form_urlencoded;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct RankedTrackDto {
    pub track: TrackDto,
    /// Composite public valuation score 0..=100 combining Deezer rank + ListenBrainz global listens/users
    pub public_score: i32,
    pub deezer_rank: i64,
    pub listen_count: i64,
    pub listener_count: i64,
    pub stats_label: String,
}

fn track_rank_cache() -> &'static Mutex<HashMap<String, (i64, i64, i64)>> {
    static CACHE: OnceLock<Mutex<HashMap<String, (i64, i64, i64)>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(8))
        .user_agent("PEGO/0.8.0 (https://github.com/JsGuaman/PEGO)")
        .build()
}

fn encode_q(raw: &str) -> String {
    form_urlencoded::byte_serialize(raw.as_bytes()).collect()
}

fn execute_get(url: &str) -> Option<String> {
    let resp = http_agent().get(url).call().ok()?;
    if resp.status() >= 200 && resp.status() < 300 {
        resp.into_string().ok()
    } else {
        None
    }
}

fn normalize_track_key(artist: &str, title: &str) -> String {
    title_cleaner::normalize_for_matching(&format!(
        "{} {}",
        title_cleaner::clean_artist(artist),
        title_cleaner::clean_title(title)
    ))
}

/// Computes a unified 0..=100 Public Valuation Score from:
/// - Deezer live global popularity `rank` (0 .. 1,000,000)
/// - ListenBrainz (metabrainz/listenbrainz-server) global `total_listen_count` + `total_user_count`
pub fn compute_public_score(deezer_rank: i64, listen_count: i64, listener_count: i64) -> i32 {
    // 1. Deezer rank component [0..100] (top mainstream hits sit around 650k..990k)
    let dz_norm = if deezer_rank > 0 {
        ((deezer_rank as f64 / 1_000_000.0).clamp(0.0, 1.0).powf(0.65) * 100.0).clamp(0.0, 100.0)
    } else {
        0.0
    };

    // 2. ListenBrainz log-scaled listener/listen component [0..100]
    // 100k listens -> ~71, 1M listens -> ~86, 3M+ listens -> ~96
    let lb_norm = if listen_count > 0 || listener_count > 0 {
        let listen_part = if listen_count > 0 {
            (((listen_count as f64).log10() - 1.5) / 5.2).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let user_part = if listener_count > 0 {
            (((listener_count as f64).log10() - 1.0) / 4.5).clamp(0.0, 1.0)
        } else {
            listen_part
        };
        ((listen_part * 0.55 + user_part * 0.45) * 100.0).clamp(0.0, 100.0)
    } else {
        0.0
    };

    let combined = match (deezer_rank > 0, listen_count > 0 || listener_count > 0) {
        (true, true) => dz_norm * 0.58 + lb_norm * 0.42,
        (true, false) => dz_norm,
        (false, true) => lb_norm,
        (false, false) => 0.0,
    };

    combined.round().clamp(0.0, 100.0) as i32
}

pub fn format_stats_label(score: i32, listen_count: i64, deezer_rank: i64) -> String {
    if score <= 0 {
        return String::new();
    }
    if listen_count >= 1_000_000 {
        format!("★ {} · {:.1}M escuchas", score, listen_count as f64 / 1_000_000.0)
    } else if listen_count >= 1_000 {
        format!("★ {} · {}K escuchas", score, listen_count / 1_000)
    } else if deezer_rank > 0 {
        format!("★ {}/100", score)
    } else {
        format!("★ {}", score)
    }
}

struct DeezerRankedItem {
    track: TrackDto,
    rank: i64,
}

fn fetch_deezer_artist_top_with_rank(target_artist: &str, limit: usize) -> Vec<DeezerRankedItem> {
    let encoded = encode_q(target_artist);
    let body = match execute_get(&format!(
        "https://api.deezer.com/search/artist?q={encoded}&limit=4"
    )) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let json: Value = match serde_json::from_str(&body) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let artists = match json.get("data").and_then(|v| v.as_array()) {
        Some(a) => a,
        None => return Vec::new(),
    };

    for obj in artists {
        let name = obj.get("name").and_then(|v| v.as_str()).unwrap_or("");
        if title_cleaner::is_explicit_artist_match(target_artist, name, name) {
            let artist_id = obj.get("id").and_then(|v| v.as_i64()).unwrap_or(-1);
            if artist_id > 0 {
                let top_url = format!(
                    "https://api.deezer.com/artist/{artist_id}/top?limit={}",
                    limit.clamp(5, 50)
                );
                if let Some(top_body) = execute_get(&top_url) {
                    if let Ok(top_json) = serde_json::from_str::<Value>(&top_body) {
                        if let Some(arr) = top_json.get("data").and_then(|v| v.as_array()) {
                            return parse_deezer_ranked(arr);
                        }
                    }
                }
            }
        }
    }
    Vec::new()
}

fn parse_deezer_ranked(arr: &[Value]) -> Vec<DeezerRankedItem> {
    arr.iter()
        .filter_map(|item| {
            let id = item.get("id").and_then(|v| v.as_i64()).unwrap_or(0);
            let title_short = item.get("title_short").and_then(|v| v.as_str()).unwrap_or("");
            let title_full = item.get("title").and_then(|v| v.as_str()).unwrap_or("");
            let title = if title_short.trim().is_empty() {
                title_full
            } else {
                title_short
            };
            let artist = item
                .get("artist")
                .and_then(|a| a.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or("");
            if title.trim().is_empty() || artist.trim().is_empty() {
                return None;
            }
            let rank = item.get("rank").and_then(|v| v.as_i64()).unwrap_or(0);
            let album_obj = item.get("album");
            let album = album_obj
                .and_then(|a| a.get("title"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            let cover = [
                album_obj.and_then(|a| a.get("cover_xl")).and_then(|v| v.as_str()),
                album_obj.and_then(|a| a.get("cover_big")).and_then(|v| v.as_str()),
                album_obj.and_then(|a| a.get("cover_medium")).and_then(|v| v.as_str()),
            ]
            .into_iter()
            .flatten()
            .find(|s| !s.trim().is_empty())
            .unwrap_or("")
            .to_string();
            let duration = item.get("duration").and_then(|v| v.as_i64()).unwrap_or(0);

            Some(DeezerRankedItem {
                track: TrackDto {
                    id: format!("top_{id}"),
                    title: format!("{artist} - {title}"),
                    clean_title: title.to_string(),
                    artist: artist.to_string(),
                    album,
                    year: String::new(),
                    duration_seconds: duration,
                    thumbnail_url: cover.clone(),
                    hd_cover_url: cover,
                    source_url: String::new(),
                },
                rank,
            })
        })
        .collect()
}

/// Fetches ListenBrainz public top recordings for an artist (`metabrainz/listenbrainz-server`)
/// returning normalized title -> (total_listen_count, total_user_count, display_title).
fn fetch_listenbrainz_artist_top(target_artist: &str) -> Vec<(String, i64, i64)> {
    // 1. Lookup artist MBID via MusicBrainz (best effort; graceful empty if rate-limited)
    let mb_url = format!(
        "https://musicbrainz.org/ws/2/artist/?query={}&limit=1&fmt=json",
        encode_q(&format!("artist:\"{target_artist}\""))
    );
    let mb_body = match execute_get(&mb_url) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let mb_json: Value = match serde_json::from_str(&mb_body) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let mbid = match mb_json
        .get("artists")
        .and_then(|v| v.as_array())
        .and_then(|a| a.first())
        .and_then(|o| o.get("id"))
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
    {
        Some(id) => id,
        None => return Vec::new(),
    };

    // 2. Query ListenBrainz Popularity API (free, no auth)
    let lb_url = format!(
        "https://api.listenbrainz.org/1/popularity/top-recordings-for-artist/{mbid}"
    );
    let lb_body = match execute_get(&lb_url) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let arr = match serde_json::from_str::<Value>(&lb_body)
        .ok()
        .and_then(|v| v.as_array().cloned())
    {
        Some(a) => a,
        None => return Vec::new(),
    };

    arr.into_iter()
        .take(40)
        .filter_map(|item| {
            let title = item.get("recording_name").and_then(|v| v.as_str())?.trim();
            if title.is_empty() {
                return None;
            }
            let listens = item.get("total_listen_count").and_then(|v| v.as_i64()).unwrap_or(0);
            let users = item.get("total_user_count").and_then(|v| v.as_i64()).unwrap_or(0);
            Some((title.to_string(), listens, users))
        })
        .collect()
}

/// Returns the public top-rated tracks for an artist, combining Deezer live `rank` +
/// ListenBrainz global listen/listener statistics, merging with any already-downloaded local tracks.
pub fn rank_artist_top_tracks(
    raw_artist: &str,
    downloaded_tracks: &[TrackDto],
    limit: usize,
) -> Vec<RankedTrackDto> {
    let target_artist = title_cleaner::extract_primary_artist(raw_artist);
    if target_artist.trim().is_empty() {
        return Vec::new();
    }

    let (dz_top, lb_top) = std::thread::scope(|s| {
        let h1 = s.spawn(|| fetch_deezer_artist_top_with_rank(&target_artist, 35));
        let h2 = s.spawn(|| fetch_listenbrainz_artist_top(&target_artist));
        (
            h1.join().ok().unwrap_or_default(),
            h2.join().ok().unwrap_or_default(),
        )
    });

    // Map ListenBrainz counts by normalized clean title
    let mut lb_by_title: HashMap<String, (i64, i64)> = HashMap::new();
    for (title, listens, users) in &lb_top {
        let key = title_cleaner::normalize_for_matching(&title_cleaner::clean_title(title));
        if !key.is_empty() {
            lb_by_title
                .entry(key)
                .and_modify(|e| {
                    e.0 = e.0.max(*listens);
                    e.1 = e.1.max(*users);
                })
                .or_insert((*listens, *users));
        }
    }

    // Map user's already-downloaded tracks of this artist so we reuse local copies & covers
    let mut owned_by_title: HashMap<String, &TrackDto> = HashMap::new();
    for tr in downloaded_tracks {
        if title_cleaner::is_explicit_artist_match(&target_artist, &tr.artist, &tr.title) {
            let t = if tr.clean_title.trim().is_empty() {
                &tr.title
            } else {
                &tr.clean_title
            };
            let key = title_cleaner::normalize_for_matching(&title_cleaner::clean_title(t));
            owned_by_title.entry(key).or_insert(tr);
        }
    }

    let mut seen_titles = HashSet::new();
    let mut ranked: Vec<RankedTrackDto> = Vec::new();

    for item in dz_top {
        if !title_cleaner::is_likely_original_track(&item.track.title, &item.track.artist, "") {
            continue;
        }
        let clean_t = title_cleaner::clean_title(&item.track.clean_title);
        let t_key = title_cleaner::normalize_for_matching(&clean_t);
        if t_key.is_empty() || !seen_titles.insert(t_key.clone()) {
            continue;
        }

        let (listens, users) = lb_by_title.get(&t_key).copied().unwrap_or((0, 0));
        let score = compute_public_score(item.rank, listens, users);
        let track = if let Some(owned) = owned_by_title.get(&t_key) {
            (*owned).clone()
        } else {
            item.track
        };

        // Cache stats for instant future playlist ranking
        if let Ok(mut guard) = track_rank_cache().lock() {
            guard.insert(
                normalize_track_key(&track.artist, &clean_t),
                (item.rank, listens, users),
            );
        }

        ranked.push(RankedTrackDto {
            stats_label: format_stats_label(score, listens, item.rank),
            track,
            public_score: score,
            deezer_rank: item.rank,
            listen_count: listens,
            listener_count: users,
        });
    }

    // Also include high-listen ListenBrainz tracks not already in Deezer top list
    for (title, listens, users) in lb_top {
        let clean_t = title_cleaner::clean_title(&title);
        let t_key = title_cleaner::normalize_for_matching(&clean_t);
        if t_key.is_empty() || !seen_titles.insert(t_key.clone()) {
            continue;
        }
        if !title_cleaner::is_likely_original_track(&title, &target_artist, "") {
            continue;
        }
        let score = compute_public_score(0, listens, users);
        if score < 55 {
            continue;
        }
        let track = if let Some(owned) = owned_by_title.get(&t_key) {
            (*owned).clone()
        } else {
            TrackDto {
                id: format!("lb_{}", t_key.replace(' ', "_")),
                title: format!("{target_artist} - {clean_t}"),
                clean_title: clean_t.clone(),
                artist: target_artist.clone(),
                album: String::new(),
                year: String::new(),
                duration_seconds: 0,
                thumbnail_url: String::new(),
                hd_cover_url: String::new(),
                source_url: String::new(),
            }
        };
        ranked.push(RankedTrackDto {
            stats_label: format_stats_label(score, listens, 0),
            track,
            public_score: score,
            deezer_rank: 0,
            listen_count: listens,
            listener_count: users,
        });
    }

    ranked.sort_by(|a, b| {
        b.public_score
            .cmp(&a.public_score)
            .then_with(|| b.deezer_rank.cmp(&a.deezer_rank))
            .then_with(|| b.listen_count.cmp(&a.listen_count))
    });
    ranked.truncate(limit.clamp(1, 40));
    ranked
}

fn fetch_single_track_public_stats(track: &TrackDto) -> (i64, i64, i64) {
    let clean_t = if track.clean_title.trim().is_empty() {
        title_cleaner::clean_title(&track.title)
    } else {
        title_cleaner::clean_title(&track.clean_title)
    };
    let clean_a = title_cleaner::clean_artist(&track.artist);
    let cache_key = normalize_track_key(&clean_a, &clean_t);

    if let Ok(guard) = track_rank_cache().lock() {
        if let Some(&cached) = guard.get(&cache_key) {
            return cached;
        }
    }

    let q = encode_q(format!("{clean_a} {clean_t}").trim());
    let mut dz_rank = 0_i64;
    if let Some(body) = execute_get(&format!("https://api.deezer.com/search/track?q={q}&limit=4")) {
        if let Ok(json) = serde_json::from_str::<Value>(&body) {
            if let Some(arr) = json.get("data").and_then(|v| v.as_array()) {
                for item in arr {
                    let cand_t = item.get("title").and_then(|v| v.as_str()).unwrap_or("");
                    let cand_a = item
                        .get("artist")
                        .and_then(|a| a.get("name"))
                        .and_then(|v| v.as_str())
                        .unwrap_or("");
                    if title_cleaner::is_good_metadata_match(&clean_t, &clean_a, cand_t, cand_a) {
                        dz_rank = item.get("rank").and_then(|v| v.as_i64()).unwrap_or(0);
                        break;
                    }
                }
                if dz_rank == 0 {
                    dz_rank = arr
                        .first()
                        .and_then(|o| o.get("rank"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(0);
                }
            }
        }
    }

    let res = (dz_rank, 0_i64, 0_i64);
    if let Ok(mut guard) = track_rank_cache().lock() {
        guard.insert(cache_key, res);
    }
    res
}

/// Scores and sorts a list of tracks (e.g., an existing local playlist) by public valuation
/// in parallel using Deezer live `rank` + cached ListenBrainz statistics.
pub fn rank_tracks_by_public_score(tracks: &[TrackDto]) -> Vec<RankedTrackDto> {
    if tracks.is_empty() {
        return Vec::new();
    }

    // Score tracks concurrently in small batches of 6 to respect public API politeness & finish in <2s
    let mut results: Vec<RankedTrackDto> = Vec::with_capacity(tracks.len());
    for chunk in tracks.chunks(6) {
        let batch: Vec<RankedTrackDto> = std::thread::scope(|s| {
            let handles: Vec<_> = chunk
                .iter()
                .map(|tr| {
                    s.spawn(move || {
                        let (dz_rank, listens, users) = fetch_single_track_public_stats(tr);
                        let score = compute_public_score(dz_rank, listens, users);
                        RankedTrackDto {
                            stats_label: format_stats_label(score, listens, dz_rank),
                            track: tr.clone(),
                            public_score: score,
                            deezer_rank: dz_rank,
                            listen_count: listens,
                            listener_count: users,
                        }
                    })
                })
                .collect();
            handles
                .into_iter()
                .filter_map(|h| h.join().ok())
                .collect()
        });
        results.extend(batch);
    }

    results.sort_by(|a, b| {
        b.public_score
            .cmp(&a.public_score)
            .then_with(|| b.deezer_rank.cmp(&a.deezer_rank))
            .then_with(|| b.listen_count.cmp(&a.listen_count))
    });
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn public_score_blends_deezer_rank_and_listenbrainz() {
        let classic_hit = compute_public_score(954_234, 2_536_925, 220_546);
        let mid_track = compute_public_score(420_000, 45_000, 5_000);
        let obscure = compute_public_score(50_000, 500, 120);

        assert!(classic_hit >= 90, "Expected >=90, got {classic_hit}");
        assert!(classic_hit > mid_track);
        assert!(mid_track > obscure);
    }

    #[test]
    fn formats_human_readable_stats_badge() {
        assert_eq!(format_stats_label(96, 2_536_925, 950_000), "★ 96 · 2.5M escuchas");
        assert_eq!(format_stats_label(82, 45_000, 600_000), "★ 82 · 45K escuchas");
        assert_eq!(format_stats_label(88, 0, 820_000), "★ 88/100");
    }
}
