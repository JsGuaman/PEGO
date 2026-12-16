use crate::title_cleaner;
use crate::TrackDto;
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;
use url::form_urlencoded;

struct ScoredCandidate {
    track: TrackDto,
    score: f64,
}

fn track_genre_cache() -> &'static Mutex<HashMap<String, HashSet<String>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, HashSet<String>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn artist_genre_cache() -> &'static Mutex<HashMap<String, HashSet<String>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, HashSet<String>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(10))
        .user_agent("PEGO/0.3.0 (https://github.com/JsGuaman/PEGO)")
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

fn normalize_key(artist: &str, title: &str) -> String {
    title_cleaner::normalize_for_matching(&format!(
        "{} {}",
        title_cleaner::clean_artist(artist),
        title_cleaner::clean_title(title)
    ))
}

fn parse_genre_tokens(raw_genre: &str) -> HashSet<String> {
    if raw_genre.trim().is_empty() {
        return HashSet::new();
    }
    title_cleaner::normalize_for_matching(raw_genre)
        .split(' ')
        .filter(|t| t.len() >= 3 && *t != "music" && *t != "musica")
        .map(str::to_string)
        .collect()
}

fn fetch_track_genres(artist: &str, title: &str) -> HashSet<String> {
    let cache_key = normalize_key(artist, title);
    if let Ok(guard) = track_genre_cache().lock() {
        if let Some(hit) = guard.get(&cache_key) {
            return hit.clone();
        }
    }

    let genres = (|| -> Option<HashSet<String>> {
        let q = encode_q(format!("{} {title}", title_cleaner::clean_artist(artist)).trim());
        let body = execute_get(&format!(
            "https://itunes.apple.com/search?term={q}&entity=song&limit=1"
        ))?;
        let json: Value = serde_json::from_str(&body).ok()?;
        let first = json.get("results")?.as_array()?.first()?;
        let primary = first.get("primaryGenreName")?.as_str()?;
        Some(parse_genre_tokens(primary))
    })()
    .unwrap_or_default();

    if let Ok(mut guard) = track_genre_cache().lock() {
        guard.insert(cache_key, genres.clone());
    }
    genres
}

fn fetch_artist_genres(artist_name: &str) -> HashSet<String> {
    let key = artist_name.trim().to_lowercase();
    if let Ok(guard) = artist_genre_cache().lock() {
        if let Some(hit) = guard.get(&key) {
            return hit.clone();
        }
    }

    let genres = (|| -> Option<HashSet<String>> {
        let q = encode_q(artist_name.trim());
        let body = execute_get(&format!(
            "https://itunes.apple.com/search?term={q}&entity=musicArtist&limit=1"
        ))?;
        let json: Value = serde_json::from_str(&body).ok()?;
        let first = json.get("results")?.as_array()?.first()?;
        let primary = first.get("primaryGenreName")?.as_str()?;
        Some(parse_genre_tokens(primary))
    })()
    .unwrap_or_default();

    if let Ok(mut guard) = artist_genre_cache().lock() {
        guard.insert(key, genres.clone());
    }
    genres
}

fn parse_deezer_tracks(arr: &[Value]) -> Vec<TrackDto> {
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

            Some(TrackDto {
                id: format!("rec_{id}"),
                title: format!("{artist} - {title}"),
                clean_title: title.to_string(),
                artist: artist.to_string(),
                album,
                year: String::new(),
                duration_seconds: duration,
                thumbnail_url: cover.clone(),
                hd_cover_url: cover,
                source_url: String::new(),
            })
        })
        .collect()
}

fn fetch_global_discovery_tracks(limit: usize) -> Vec<TrackDto> {
    (|| -> Option<Vec<TrackDto>> {
        let body = execute_get(&format!(
            "https://api.deezer.com/chart/0/tracks?limit={limit}"
        ))?;
        let json: Value = serde_json::from_str(&body).ok()?;
        let data = json.get("data")?.as_array()?;
        Some(parse_deezer_tracks(data))
    })()
    .unwrap_or_default()
}

fn fetch_genre_matched_artist_candidates(
    seed_artist: &str,
    preferred_genres: &HashSet<String>,
) -> Vec<ScoredCandidate> {
    let mut collected = Vec::new();

    // 1. Deezer similar artists + top tracks, filtered by genre alignment
    if let Some(body) = execute_get(&format!(
        "https://api.deezer.com/search/artist?q={}&limit=1",
        encode_q(seed_artist)
    )) {
        if let Ok(json) = serde_json::from_str::<Value>(&body) {
            if let Some(artist_id) = json
                .get("data")
                .and_then(|v| v.as_array())
                .and_then(|a| a.first())
                .and_then(|o| o.get("id"))
                .and_then(|v| v.as_i64())
                .filter(|&id| id > 0)
            {
                if let Some(top_body) = execute_get(&format!(
                    "https://api.deezer.com/artist/{artist_id}/top?limit=4"
                )) {
                    if let Ok(top_json) = serde_json::from_str::<Value>(&top_body) {
                        if let Some(arr) = top_json.get("data").and_then(|v| v.as_array()) {
                            for track in parse_deezer_tracks(arr) {
                                collected.push(ScoredCandidate { track, score: 2.6 });
                            }
                        }
                    }
                }

                if let Some(rel_body) = execute_get(&format!(
                    "https://api.deezer.com/artist/{artist_id}/related?limit=6"
                )) {
                    if let Ok(rel_json) = serde_json::from_str::<Value>(&rel_body) {
                        if let Some(rel_arr) = rel_json.get("data").and_then(|v| v.as_array()) {
                            let mut matched_count = 0usize;
                            for rel_obj in rel_arr {
                                if matched_count >= 2 {
                                    break;
                                }
                                let rel_id = rel_obj.get("id").and_then(|v| v.as_i64()).unwrap_or(-1);
                                let rel_name = rel_obj.get("name").and_then(|v| v.as_str()).unwrap_or("");
                                if rel_id <= 0 || rel_name.trim().is_empty() {
                                    continue;
                                }
                                let rel_genres = fetch_artist_genres(rel_name);
                                let genre_overlap = if preferred_genres.is_empty() || rel_genres.is_empty() {
                                    0.5
                                } else if preferred_genres.intersection(&rel_genres).next().is_some() {
                                    2.0
                                } else {
                                    continue;
                                };
                                matched_count += 1;
                                if let Some(top_body) = execute_get(&format!(
                                    "https://api.deezer.com/artist/{rel_id}/top?limit=3"
                                )) {
                                    if let Ok(top_json) = serde_json::from_str::<Value>(&top_body) {
                                        if let Some(arr) = top_json.get("data").and_then(|v| v.as_array()) {
                                            for track in parse_deezer_tracks(arr) {
                                                collected.push(ScoredCandidate {
                                                    track,
                                                    score: 1.5 + genre_overlap,
                                                });
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. ListenBrainz Labs collaborative similar artists (genre-verified)
    if let Some(mb_body) = execute_get(&format!(
        "https://musicbrainz.org/ws/2/artist/?query={}&limit=1&fmt=json",
        encode_q(&format!("artist:\"{seed_artist}\""))
    )) {
        if let Ok(mb_json) = serde_json::from_str::<Value>(&mb_body) {
            if let Some(mbid) = mb_json
                .get("artists")
                .and_then(|v| v.as_array())
                .and_then(|a| a.first())
                .and_then(|o| o.get("id"))
                .and_then(|v| v.as_str())
                .filter(|s| !s.trim().is_empty())
            {
                let lb_url = format!(
                    "https://labs.api.listenbrainz.org/similar-artists/json?artist_mbid={mbid}&algorithm=session_based_days_7500_session_300_contribution_5_threshold_10_limiter_100_skip_normalized"
                );
                if let Some(lb_body) = execute_get(&lb_url) {
                    if let Ok(Value::Array(sim_arr)) = serde_json::from_str::<Value>(&lb_body) {
                        let mut matched = 0usize;
                        for sim_obj in sim_arr.iter().take(5) {
                            if matched >= 2 {
                                break;
                            }
                            let sim_name = sim_obj.get("name").and_then(|v| v.as_str()).unwrap_or("");
                            if sim_name.trim().is_empty() {
                                continue;
                            }
                            let sim_genres = fetch_artist_genres(sim_name);
                            if !preferred_genres.is_empty()
                                && !sim_genres.is_empty()
                                && preferred_genres.intersection(&sim_genres).next().is_none()
                            {
                                continue;
                            }
                            matched += 1;
                            if let Some(tr_body) = execute_get(&format!(
                                "https://api.deezer.com/search/track?q=artist:\"{}\"&limit=3",
                                encode_q(sim_name)
                            )) {
                                if let Ok(tr_json) = serde_json::from_str::<Value>(&tr_body) {
                                    if let Some(arr) = tr_json.get("data").and_then(|v| v.as_array()) {
                                        for track in parse_deezer_tracks(arr) {
                                            collected.push(ScoredCandidate { track, score: 2.4 });
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    collected
}

pub fn recommend_for_library(
    downloaded_tracks: &[TrackDto],
    yt_related_lists: &[Vec<TrackDto>],
    limit: usize,
) -> Vec<TrackDto> {
    if downloaded_tracks.is_empty() {
        return fetch_global_discovery_tracks(limit);
    }

    let owned_ids: HashSet<&str> = downloaded_tracks.iter().map(|t| t.id.as_str()).collect();
    let owned_keys: HashSet<String> = downloaded_tracks
        .iter()
        .map(|t| {
            let title = if t.clean_title.trim().is_empty() {
                &t.title
            } else {
                &t.clean_title
            };
            normalize_key(&t.artist, title)
        })
        .collect();

    let mut artist_counts: HashMap<String, usize> = HashMap::new();
    for track in downloaded_tracks {
        let cleaned = title_cleaner::clean_artist(&track.artist);
        if !cleaned.is_empty() && !cleaned.eq_ignore_ascii_case("Artista desconocido") {
            *artist_counts.entry(cleaned.to_lowercase()).or_insert(0) += 1;
        }
    }
    let mut artist_vec: Vec<(String, usize)> = artist_counts
        .iter()
        .map(|(k, &v)| (k.clone(), v))
        .collect();
    artist_vec.sort_by(|a, b| b.1.cmp(&a.1));
    let top_artists: Vec<String> = artist_vec.into_iter().take(5).map(|(k, _)| k).collect();

    let preferred_genres: HashSet<String> = std::thread::scope(|s| {
        let handles: Vec<_> = downloaded_tracks
            .iter()
            .take(8)
            .map(|t| {
                let title = if t.clean_title.trim().is_empty() {
                    t.title.as_str()
                } else {
                    t.clean_title.as_str()
                };
                let artist = t.artist.as_str();
                s.spawn(move || fetch_track_genres(artist, title))
            })
            .collect();
        let mut set = HashSet::new();
        for h in handles {
            if let Ok(g) = h.join() {
                set.extend(g);
            }
        }
        set
    });

    let user_allows_remix_or_live = downloaded_tracks.iter().any(|t| {
        let lower = t.title.to_lowercase();
        lower.contains("remix") || lower.contains("live") || lower.contains("en vivo")
    });

    let artist_discovery_lists: Vec<ScoredCandidate> = std::thread::scope(|s| {
        let handles: Vec<_> = top_artists
            .iter()
            .take(3)
            .map(|seed| {
                let genres_ref = &preferred_genres;
                s.spawn(move || fetch_genre_matched_artist_candidates(seed, genres_ref))
            })
            .collect();
        let mut all = Vec::new();
        for h in handles {
            if let Ok(list) = h.join() {
                all.extend(list);
            }
        }
        all
    });

    let mut candidate_map: HashMap<String, ScoredCandidate> = HashMap::new();
    let mut insertion_order: Vec<String> = Vec::new();

    for (seed_idx, list) in yt_related_lists.iter().enumerate() {
        let recency_weight = if seed_idx == 0 { 3.0 } else { 2.2 };
        for (pos, track) in list.iter().enumerate() {
            let key = normalize_key(&track.artist, &track.clean_title);
            if owned_ids.contains(track.id.as_str()) || owned_keys.contains(&key) {
                continue;
            }
            if !user_allows_remix_or_live
                && !title_cleaner::is_likely_original_track(&track.title, &track.artist, "")
            {
                continue;
            }
            let pos_score = (1.0 - (pos as f64 * 0.04)).max(0.2);
            let artist_bonus = if artist_counts.contains_key(&track.artist.to_lowercase()) {
                1.2
            } else {
                0.0
            };
            if let Some(existing) = candidate_map.get_mut(&key) {
                existing.score += recency_weight + 2.0 + pos_score;
            } else {
                insertion_order.push(key.clone());
                candidate_map.insert(
                    key,
                    ScoredCandidate {
                        track: track.clone(),
                        score: recency_weight + pos_score + artist_bonus,
                    },
                );
            }
        }
    }

    for scored in artist_discovery_lists {
        let key = normalize_key(&scored.track.artist, &scored.track.clean_title);
        if owned_ids.contains(scored.track.id.as_str()) || owned_keys.contains(&key) {
            continue;
        }
        if !user_allows_remix_or_live
            && !title_cleaner::is_likely_original_track(&scored.track.title, &scored.track.artist, "")
        {
            continue;
        }
        if let Some(existing) = candidate_map.get_mut(&key) {
            existing.score += scored.score + 1.5;
        } else {
            insertion_order.push(key.clone());
            candidate_map.insert(key, scored);
        }
    }

    let mut ranked: Vec<ScoredCandidate> = insertion_order
        .into_iter()
        .filter_map(|k| candidate_map.remove(&k))
        .collect();
    ranked.sort_by(|a, b| b.score.total_cmp(&a.score));

    let mut per_artist_count: HashMap<String, usize> = HashMap::new();
    let mut final_selection = Vec::new();
    for entry in ranked {
        let artist_key = title_cleaner::normalize_for_matching(&entry.track.artist);
        let count = per_artist_count.entry(artist_key).or_insert(0);
        if *count >= 2 {
            continue;
        }
        *count += 1;
        final_selection.push(entry.track);
        if final_selection.len() >= limit {
            break;
        }
    }

    if final_selection.is_empty() {
        fetch_global_discovery_tracks(limit)
    } else {
        final_selection
    }
}

fn fetch_deezer_artist_top_tracks(target_artist: &str) -> Vec<TrackDto> {
    let encoded = encode_q(target_artist);
    let body = match execute_get(&format!(
        "https://api.deezer.com/search/artist?q={encoded}&limit=3"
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
                if let Some(top_body) = execute_get(&format!(
                    "https://api.deezer.com/artist/{artist_id}/top?limit=25"
                )) {
                    if let Ok(top_json) = serde_json::from_str::<Value>(&top_body) {
                        if let Some(arr) = top_json.get("data").and_then(|v| v.as_array()) {
                            return parse_deezer_tracks(arr);
                        }
                    }
                }
            }
        }
    }
    Vec::new()
}

fn fetch_deezer_explicit_collabs(target_artist: &str) -> Vec<TrackDto> {
    let encoded = encode_q(target_artist);
    let body = match execute_get(&format!(
        "https://api.deezer.com/search/track?q={encoded}&limit=20"
    )) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let json: Value = match serde_json::from_str(&body) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    match json.get("data").and_then(|v| v.as_array()) {
        Some(arr) => parse_deezer_tracks(arr),
        None => Vec::new(),
    }
}

pub fn recommend_strict_for_artist(
    raw_artist: &str,
    downloaded_tracks: &[TrackDto],
    yt_tracks: &[TrackDto],
    limit: usize,
) -> Vec<TrackDto> {
    let target_artist = title_cleaner::extract_primary_artist(raw_artist);
    if target_artist.trim().is_empty() {
        return Vec::new();
    }

    let owned_ids: HashSet<&str> = downloaded_tracks.iter().map(|t| t.id.as_str()).collect();
    let owned_keys: HashSet<String> = downloaded_tracks
        .iter()
        .map(|t| {
            let title = if t.clean_title.trim().is_empty() {
                &t.title
            } else {
                &t.clean_title
            };
            normalize_key(&t.artist, title)
        })
        .collect();

    let (d1, d2) = std::thread::scope(|s| {
        let h1 = s.spawn(|| fetch_deezer_artist_top_tracks(&target_artist));
        let h2 = s.spawn(|| fetch_deezer_explicit_collabs(&target_artist));
        (
            h1.join().ok().unwrap_or_default(),
            h2.join().ok().unwrap_or_default(),
        )
    });

    let mut seen_keys = HashSet::new();
    let mut result = Vec::new();

    for track in d1
        .into_iter()
        .chain(d2.into_iter())
        .chain(yt_tracks.iter().cloned())
    {
        let title_for_key = if track.clean_title.trim().is_empty() {
            &track.title
        } else {
            &track.clean_title
        };
        let key = normalize_key(&track.artist, title_for_key);
        if owned_ids.contains(track.id.as_str()) || owned_keys.contains(&key) {
            continue;
        }
        let explicit =
            title_cleaner::is_explicit_artist_match(&target_artist, &track.artist, &track.title);
        let original =
            title_cleaner::is_likely_original_track(&track.title, &track.artist, &target_artist);
        if explicit && original && seen_keys.insert(key) {
            result.push(track);
            if result.len() >= limit {
                break;
            }
        }
    }

    result
}
