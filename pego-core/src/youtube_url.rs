use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::OnceLock;
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum ParsedYouTubeInput {
    PlaylistUrl {
        url: String,
        #[serde(rename = "listId")]
        list_id: String,
    },
    VideoUrl {
        url: String,
    },
    SearchQuery {
        query: String,
    },
}

fn url_regex() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)https?://[^\s]+").unwrap())
}

pub fn extract_first_url(text: &str) -> Option<String> {
    url_regex().find(text).map(|m| m.as_str().to_string())
}

pub fn parse(raw_input: &str) -> ParsedYouTubeInput {
    let trimmed = raw_input.trim();
    let candidate_url = match extract_first_url(trimmed) {
        Some(u) => u,
        None => {
            return ParsedYouTubeInput::SearchQuery {
                query: trimmed.to_string(),
            }
        }
    };

    let parsed = match Url::parse(&candidate_url) {
        Ok(u) => u,
        Err(_) => {
            return ParsedYouTubeInput::SearchQuery {
                query: trimmed.to_string(),
            }
        }
    };

    let host = parsed.host_str().unwrap_or("").to_lowercase();
    let is_youtube_host = host.contains("youtube.com") || host.contains("youtu.be");
    if !is_youtube_host {
        return ParsedYouTubeInput::SearchQuery {
            query: trimmed.to_string(),
        };
    }

    let mut list_id: Option<String> = None;
    for (k, v) in parsed.query_pairs() {
        if k == "list" && !v.trim().is_empty() {
            list_id = Some(v.into_owned());
            break;
        }
    }

    if let Some(id) = list_id {
        ParsedYouTubeInput::PlaylistUrl {
            url: format!("https://www.youtube.com/playlist?list={id}"),
            list_id: id,
        }
    } else {
        ParsedYouTubeInput::VideoUrl { url: candidate_url }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_playlist_video_and_query() {
        assert_eq!(
            parse("https://www.youtube.com/playlist?list=PL12345"),
            ParsedYouTubeInput::PlaylistUrl {
                url: "https://www.youtube.com/playlist?list=PL12345".into(),
                list_id: "PL12345".into()
            }
        );
        assert_eq!(
            parse("https://youtu.be/dQw4w9WgXcQ"),
            ParsedYouTubeInput::VideoUrl {
                url: "https://youtu.be/dQw4w9WgXcQ".into()
            }
        );
        assert_eq!(
            parse("daft punk get lucky"),
            ParsedYouTubeInput::SearchQuery {
                query: "daft punk get lucky".into()
            }
        );
    }

    #[test]
    fn extracts_url_from_shared_text() {
        let shared = "Mira esta canción https://music.youtube.com/watch?v=abc123&list=PL999 brutal";
        assert_eq!(
            parse(shared),
            ParsedYouTubeInput::PlaylistUrl {
                url: "https://www.youtube.com/playlist?list=PL999".into(),
                list_id: "PL999".into()
            }
        );
    }
}
