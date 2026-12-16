use crate::title_cleaner;
use crate::LyricsResult;
use serde::Deserialize;
use std::time::Duration;
use url::form_urlencoded;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LrcLibResponse {
    plain_lyrics: Option<String>,
    synced_lyrics: Option<String>,
}

fn http_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(10))
        .user_agent("PEGO/0.3.0")
        .build()
}

pub fn fetch_lyrics(artist: &str, title: &str, duration_seconds: i64) -> Option<LyricsResult> {
    let (clean_artist, clean_track) = title_cleaner::extract_artist_and_track(title, artist);
    let mut query = form_urlencoded::Serializer::new(String::new());
    query.append_pair("artist_name", &clean_artist);
    query.append_pair("track_name", &clean_track);
    if duration_seconds > 0 {
        query.append_pair("duration", &duration_seconds.to_string());
    }
    let url = format!("https://lrclib.net/api/get?{}", query.finish());

    let agent = http_agent();
    if let Ok(resp) = agent.get(&url).call() {
        if let Ok(body) = resp.into_string() {
            if let Ok(parsed) = serde_json::from_str::<LrcLibResponse>(&body) {
                let plain = parsed.plain_lyrics.filter(|s| !s.trim().is_empty());
                let synced = parsed.synced_lyrics.filter(|s| !s.trim().is_empty());
                if plain.is_some() || synced.is_some() {
                    return Some(LyricsResult {
                        plain_lyrics: plain,
                        synced_lyrics: synced,
                    });
                }
            }
        }
    }

    // Fallback to LRCLIB search endpoint when exact duration/title lookup misses
    let mut search_q = form_urlencoded::Serializer::new(String::new());
    search_q.append_pair("q", &format!("{clean_artist} {clean_track}").trim().to_string());
    let search_url = format!("https://lrclib.net/api/search?{}", search_q.finish());

    let resp = agent.get(&search_url).call().ok()?;
    let body = resp.into_string().ok()?;
    let items: Vec<serde_json::Value> = serde_json::from_str(&body).ok()?;

    for item in items.into_iter().take(5) {
        let cand_title = item.get("trackName").and_then(|v| v.as_str()).unwrap_or("");
        let cand_artist = item.get("artistName").and_then(|v| v.as_str()).unwrap_or("");
        if !title_cleaner::is_good_metadata_match(&clean_track, &clean_artist, cand_title, cand_artist) {
            continue;
        }
        let plain = item
            .get("plainLyrics")
            .and_then(|v| v.as_str())
            .map(str::to_string)
            .filter(|s| !s.trim().is_empty());
        let synced = item
            .get("syncedLyrics")
            .and_then(|v| v.as_str())
            .map(str::to_string)
            .filter(|s| !s.trim().is_empty());
        if plain.is_some() || synced.is_some() {
            return Some(LyricsResult {
                plain_lyrics: plain,
                synced_lyrics: synced,
            });
        }
    }
    None
}
