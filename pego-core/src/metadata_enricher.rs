use crate::title_cleaner;
use crate::{CoverCandidate, EnrichedMetadata};
use serde_json::Value;
use std::collections::HashSet;
use std::time::Duration;
use url::form_urlencoded;

fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(10))
        .user_agent("PEGO/0.3.0 (https://github.com/JsGuaman/PEGO)")
        .build()
}

fn encode_query_value(raw: &str) -> String {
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

pub fn enrich(raw_title: &str, raw_artist: &str) -> EnrichedMetadata {
    let (artist, track) = title_cleaner::extract_artist_and_track(raw_title, raw_artist);
    let fallback = EnrichedMetadata {
        title: if track.trim().is_empty() {
            raw_title.to_string()
        } else {
            track.clone()
        },
        artist: if artist.trim().is_empty() {
            raw_artist.to_string()
        } else {
            artist.clone()
        },
        album: String::new(),
        year: String::new(),
        cover_url: String::new(),
    };

    let (itunes_res, deezer_res) = std::thread::scope(|s| {
        let h1 = s.spawn(|| fetch_from_itunes(&artist, &track));
        let h2 = s.spawn(|| fetch_from_deezer(&artist, &track));
        (h1.join().ok().flatten(), h2.join().ok().flatten())
    });

    if let Some(meta) = itunes_res {
        return meta;
    }
    if let Some(meta) = deezer_res {
        return meta;
    }
    if let Some(meta) = fetch_from_musicbrainz(&artist, &track) {
        return meta;
    }

    fallback
}

pub fn search_cover_candidates(query: &str) -> Vec<CoverCandidate> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let encoded = encode_query_value(trimmed);

    let (itunes_list, deezer_list) = std::thread::scope(|s| {
        let enc1 = encoded.clone();
        let h1 = s.spawn(move || search_itunes_albums(&enc1));
        let enc2 = encoded;
        let h2 = s.spawn(move || search_deezer_albums(&enc2));
        (
            h1.join().ok().unwrap_or_default(),
            h2.join().ok().unwrap_or_default(),
        )
    });

    let mut seen = HashSet::new();
    let mut combined = Vec::new();
    for cand in itunes_list.into_iter().chain(deezer_list.into_iter()) {
        if seen.insert(cand.image_url.clone()) {
            combined.push(cand);
        }
    }
    combined
}

fn search_itunes_albums(encoded_query: &str) -> Vec<CoverCandidate> {
    let url = format!("https://itunes.apple.com/search?term={encoded_query}&entity=album&limit=8");
    let body = match execute_get(&url) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let json: Value = match serde_json::from_str(&body) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let results = match json.get("results").and_then(|v| v.as_array()) {
        Some(a) => a,
        None => return Vec::new(),
    };

    results
        .iter()
        .filter_map(|item| {
            let art100 = item.get("artworkUrl100").and_then(|v| v.as_str()).unwrap_or("");
            let art_hd = art100
                .replace("100x100bb", "600x600bb")
                .replace("100x100", "600x600");
            if art_hd.trim().is_empty() {
                return None;
            }
            let collection = item
                .get("collectionName")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            let artist = item
                .get("artistName")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            Some(CoverCandidate {
                title: collection.clone(),
                artist,
                album: collection,
                image_url: art_hd,
                source: "iTunes".to_string(),
            })
        })
        .collect()
}

fn search_deezer_albums(encoded_query: &str) -> Vec<CoverCandidate> {
    let url = format!("https://api.deezer.com/search/album?q={encoded_query}&limit=8");
    let body = match execute_get(&url) {
        Some(b) => b,
        None => return Vec::new(),
    };
    let json: Value = match serde_json::from_str(&body) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let data = match json.get("data").and_then(|v| v.as_array()) {
        Some(a) => a,
        None => return Vec::new(),
    };

    data.iter()
        .filter_map(|item| {
            let cover = first_non_empty(&[
                item.get("cover_xl").and_then(|v| v.as_str()),
                item.get("cover_big").and_then(|v| v.as_str()),
                item.get("cover_medium").and_then(|v| v.as_str()),
            ]);
            if cover.is_empty() {
                return None;
            }
            let title = item
                .get("title")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            let artist = item
                .get("artist")
                .and_then(|a| a.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            Some(CoverCandidate {
                title: title.clone(),
                artist,
                album: title,
                image_url: cover,
                source: "Deezer".to_string(),
            })
        })
        .collect()
}

fn fetch_from_itunes(artist: &str, track: &str) -> Option<EnrichedMetadata> {
    let query = encode_query_value(format!("{artist} {track}").trim());
    let url = format!("https://itunes.apple.com/search?term={query}&entity=song&limit=5");
    let body = execute_get(&url)?;
    let json: Value = serde_json::from_str(&body).ok()?;
    let results = json.get("results")?.as_array()?;

    for item in results {
        let cand_title = item.get("trackName").and_then(|v| v.as_str()).unwrap_or("");
        let cand_artist = item.get("artistName").and_then(|v| v.as_str()).unwrap_or("");
        if !title_cleaner::is_good_metadata_match(track, artist, cand_title, cand_artist) {
            continue;
        }
        let art100 = item.get("artworkUrl100").and_then(|v| v.as_str()).unwrap_or("");
        let art_hd = art100
            .replace("100x100bb", "600x600bb")
            .replace("100x100", "600x600");
        let release_date = item.get("releaseDate").and_then(|v| v.as_str()).unwrap_or("");
        let year = release_date.chars().take(4).collect::<String>();

        return Some(EnrichedMetadata {
            title: if cand_title.trim().is_empty() {
                track.to_string()
            } else {
                cand_title.to_string()
            },
            artist: if cand_artist.trim().is_empty() {
                artist.to_string()
            } else {
                cand_artist.to_string()
            },
            album: item
                .get("collectionName")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            year,
            cover_url: art_hd,
        });
    }
    None
}

fn fetch_from_deezer(artist: &str, track: &str) -> Option<EnrichedMetadata> {
    let query = encode_query_value(format!("{artist} {track}").trim());
    let url = format!("https://api.deezer.com/search?q={query}&limit=5");
    let body = execute_get(&url)?;
    let json: Value = serde_json::from_str(&body).ok()?;
    let data = json.get("data")?.as_array()?;

    for item in data {
        let cand_title = item.get("title").and_then(|v| v.as_str()).unwrap_or("");
        let cand_artist = item
            .get("artist")
            .and_then(|a| a.get("name"))
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if !title_cleaner::is_good_metadata_match(track, artist, cand_title, cand_artist) {
            continue;
        }
        let album_obj = item.get("album");
        let cover = first_non_empty(&[
            album_obj.and_then(|a| a.get("cover_xl")).and_then(|v| v.as_str()),
            album_obj.and_then(|a| a.get("cover_big")).and_then(|v| v.as_str()),
            album_obj.and_then(|a| a.get("cover_medium")).and_then(|v| v.as_str()),
        ]);
        let album = album_obj
            .and_then(|a| a.get("title"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();

        return Some(EnrichedMetadata {
            title: if cand_title.trim().is_empty() {
                track.to_string()
            } else {
                cand_title.to_string()
            },
            artist: if cand_artist.trim().is_empty() {
                artist.to_string()
            } else {
                cand_artist.to_string()
            },
            album,
            year: String::new(),
            cover_url: cover,
        });
    }
    None
}

fn fetch_from_musicbrainz(artist: &str, track: &str) -> Option<EnrichedMetadata> {
    let q = encode_query_value(&format!("recording:\"{track}\" AND artist:\"{artist}\""));
    let url = format!("https://musicbrainz.org/ws/2/recording/?query={q}&limit=3&fmt=json");
    let body = execute_get(&url)?;
    let json: Value = serde_json::from_str(&body).ok()?;
    let recordings = json.get("recordings")?.as_array()?;

    for rec in recordings {
        let rec_title = rec.get("title").and_then(|v| v.as_str()).unwrap_or("");
        let rec_artist = rec
            .get("artist-credit")
            .and_then(|c| c.as_array())
            .and_then(|a| a.first())
            .and_then(|c| c.get("name"))
            .and_then(|v| v.as_str())
            .unwrap_or(artist);

        if !title_cleaner::is_good_metadata_match(track, artist, rec_title, rec_artist) {
            continue;
        }

        let first_release = rec
            .get("releases")
            .and_then(|r| r.as_array())
            .and_then(|a| a.first());
        let release_id = first_release
            .and_then(|r| r.get("id"))
            .and_then(|v| v.as_str())
            .unwrap_or("");
        let album = first_release
            .and_then(|r| r.get("title"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let date = first_release
            .and_then(|r| r.get("date"))
            .and_then(|v| v.as_str())
            .unwrap_or("");
        let year = date.chars().take(4).collect::<String>();
        let cover_url = if release_id.trim().is_empty() {
            String::new()
        } else {
            format!("https://coverartarchive.org/release/{release_id}/front-500")
        };

        return Some(EnrichedMetadata {
            title: if rec_title.trim().is_empty() {
                track.to_string()
            } else {
                rec_title.to_string()
            },
            artist: if rec_artist.trim().is_empty() {
                artist.to_string()
            } else {
                rec_artist.to_string()
            },
            album,
            year,
            cover_url,
        });
    }
    None
}

fn first_non_empty(candidates: &[Option<&str>]) -> String {
    for c in candidates {
        if let Some(s) = c {
            if !s.trim().is_empty() {
                return s.to_string();
            }
        }
    }
    String::new()
}
