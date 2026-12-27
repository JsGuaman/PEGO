use crate::title_cleaner;
use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::OnceLock;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "action", rename_all = "camelCase")]
pub enum VoiceCommand {
    PlayPlaylist {
        query: String,
        shuffle: Option<bool>,
    },
    PlaySongAndRadio {
        query: String,
        artist_hint: Option<String>,
        shuffle: Option<bool>,
    },
    PlayArtist {
        artist: String,
        shuffle: Option<bool>,
    },
    PlaySong {
        query: String,
        artist_hint: Option<String>,
        shuffle: Option<bool>,
    },
    PlayLibrary {
        shuffle: Option<bool>,
    },
    Next,
    Previous,
    Pause,
    Resume,
    SetShuffle {
        enabled: bool,
    },
}

fn shuffle_on_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:en\s+modo\s+aleatorio|modo\s+aleatorio|aleatoriamente|en\s+aleatorio|aleatorio|mezclado|shuffle|on\s+shuffle|shuffled|random)\b").unwrap()
    })
}

fn shuffle_off_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:en\s+modo\s+secuencial|modo\s+secuencial|en\s+secuencial|secuencial|en\s+orden|sequential|in\s+order)\b").unwrap()
    })
}

fn radio_trigger_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)(?:y\s+)?(?:genera|crea|arma|haz|inicia|start|create|generate|make)\s+(?:a\s+partir\s+de\s+(?:esta|esto|ella|esa)\s+)?(?:una\s+)?(?:lista\s+de\s+reproduccion|lista|playlist|radio|mix)(?:\s+(?:similar|parecida|relacionada))?|\b(?:radio\s+de|mix\s+de|similar\s+a|parecidas\s+a|a\s+partir\s+de\s+esta)\b").unwrap()
    })
}

fn playlist_keyword_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:la\s+|mi\s+|my\s+|the\s+)?(?:lista\s+de\s+reproduccion|playlist|lista)\b").unwrap()
    })
}

fn library_keyword_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:mi\s+musica|mis\s+canciones|mis\s+descargas|toda\s+mi\s+musica|biblioteca|my\s+music|my\s+library|downloaded\s+music|musica)\b").unwrap()
    })
}

fn artist_prefix_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:(?:pon|reproduce|escucha|toca|play)\s+)?(?:musica|canciones|temas|tracks|songs)\s+(?:de|del|by)\s+(.+)$").unwrap()
    })
}

fn leading_verbs_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:ok\s+google\s+|oye\s+google\s+)?(?:ponme|pon|reproduce|reproducir|escucha|escuchar|toca|play|listen\s+to)\s+").unwrap()
    })
}

fn trailing_noise_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:en\s+pego|on\s+pego|con\s+pego|por\s+favor|please|primero|first|y\s+reproduce|y\s+pon|y\s+reproducela|y\s+reproducelo)\b").unwrap()
    })
}

fn song_by_artist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(.+?)\s+(?:de|by)\s+([a-z0-9\s.&'-]{2,})$").unwrap()
    })
}

fn clean_spaces(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn strip_voice_filler(input: &str) -> String {
    let mut s = input.trim().to_string();
    s = leading_verbs_re().replace(&s, "").into_owned();
    s = shuffle_on_re().replace_all(&s, " ").into_owned();
    s = shuffle_off_re().replace_all(&s, " ").into_owned();
    s = trailing_noise_re().replace_all(&s, " ").into_owned();
    let trimmed = clean_spaces(&s);
    trimmed
        .trim_matches(|c: char| matches!(c, ',' | '.' | ';' | ':' | '"' | '\'' | '-' | 'y'))
        .trim()
        .to_string()
}

/// Parses a voice assistant request (Spanish or English) combining Android's optional
/// `EXTRA_MEDIA_FOCUS` / `artist` / `title` / `playlist` extras with natural-language parsing.
pub fn parse_voice_command(
    raw_query: &str,
    media_focus: Option<&str>,
    extra_artist: Option<&str>,
    extra_title: Option<&str>,
    extra_playlist: Option<&str>,
) -> VoiceCommand {
    let norm = title_cleaner::normalize_for_matching(raw_query);

    // 1. Direct transport commands (when query is purely a playback command)
    match norm.as_str() {
        "siguiente" | "siguiente cancion" | "pasa la cancion" | "next" | "next song" | "skip" => {
            return VoiceCommand::Next;
        }
        "anterior" | "cancion anterior" | "previous" | "previous song" | "back" => {
            return VoiceCommand::Previous;
        }
        "pausa" | "pausar" | "deten" | "detener" | "stop" | "pause" => {
            return VoiceCommand::Pause;
        }
        "continua" | "continuar" | "reanuda" | "reanudar" | "resume" | "play" => {
            return VoiceCommand::Resume;
        }
        "modo aleatorio" | "activar aleatorio" | "shuffle" | "shuffle on" => {
            return VoiceCommand::SetShuffle { enabled: true };
        }
        "modo secuencial" | "desactivar aleatorio" | "shuffle off" | "sequential" => {
            return VoiceCommand::SetShuffle { enabled: false };
        }
        _ => {}
    }

    // 2. Detect explicit Shuffle / Sequential mode in natural language
    let shuffle = if shuffle_on_re().is_match(&norm) {
        Some(true)
    } else if shuffle_off_re().is_match(&norm) {
        Some(false)
    } else {
        None
    };

    // 3. Detect "play song first AND generate a playlist/radio from it"
    let wants_radio = radio_trigger_re().is_match(&norm);
    if wants_radio {
        let without_radio = radio_trigger_re().replace_all(&norm, " ").into_owned();
        let cleaned = strip_voice_filler(&without_radio);
        let cleaned_song = cleaned
            .trim_start_matches("la cancion ")
            .trim_start_matches("esta cancion ")
            .trim_start_matches("cancion ")
            .trim_start_matches("song ")
            .trim()
            .to_string();

        let (song_query, artist_hint) = extract_song_and_artist(&cleaned_song, extra_title, extra_artist);
        if !song_query.is_empty() {
            return VoiceCommand::PlaySongAndRadio {
                query: song_query,
                artist_hint,
                shuffle,
            };
        }
    }

    // 4. Structured EXTRA_MEDIA_FOCUS from Google Assistant / Android MediaStore
    let focus_lower = media_focus.unwrap_or("").to_lowercase();
    if focus_lower.contains("playlist") {
        let pl_name = extra_playlist
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| extract_playlist_name(&norm));
        if !pl_name.is_empty() {
            return VoiceCommand::PlayPlaylist {
                query: pl_name,
                shuffle,
            };
        }
    }

    if focus_lower.contains("artist") {
        let artist_name = extra_artist
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| strip_voice_filler(&norm));
        if !artist_name.is_empty() {
            return VoiceCommand::PlayArtist {
                artist: artist_name,
                shuffle,
            };
        }
    }

    // 5. Explicit playlist phrasing in natural language (not radio generation)
    if let Some(pl) = extra_playlist.filter(|s| !s.trim().is_empty()) {
        return VoiceCommand::PlayPlaylist {
            query: pl.trim().to_string(),
            shuffle,
        };
    }
    if playlist_keyword_re().is_match(&norm) {
        let pl_name = extract_playlist_name(&norm);
        if !pl_name.is_empty() {
            return VoiceCommand::PlayPlaylist {
                query: pl_name,
                shuffle,
            };
        }
    }

    // 6. "Pon música de <Artista>" / "Play songs by <Artist>"
    let stripped_for_artist = shuffle_on_re().replace_all(&norm, " ").into_owned();
    let stripped_for_artist = shuffle_off_re().replace_all(&stripped_for_artist, " ").into_owned();
    let stripped_for_artist = trailing_noise_re().replace_all(&stripped_for_artist, " ").into_owned();
    let stripped_for_artist = clean_spaces(&stripped_for_artist);
    if let Some(caps) = artist_prefix_re().captures(&stripped_for_artist) {
        let artist = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !artist.is_empty() {
            return VoiceCommand::PlayArtist {
                artist: artist.to_string(),
                shuffle,
            };
        }
    }

    // 7. Generic "play my music" or empty query -> play user's library
    let cleaned = strip_voice_filler(&norm);
    if cleaned.is_empty() || library_keyword_re().is_match(&cleaned) && cleaned.split_whitespace().count() <= 3 {
        return VoiceCommand::PlayLibrary {
            shuffle: shuffle.or(Some(true)),
        };
    }

    // 8. Default: play specific song (or smart match against playlist/artist/song)
    let cleaned_song = cleaned
        .trim_start_matches("la cancion ")
        .trim_start_matches("cancion ")
        .trim_start_matches("song ")
        .trim()
        .to_string();
    let (song_query, artist_hint) = extract_song_and_artist(&cleaned_song, extra_title, extra_artist);
    VoiceCommand::PlaySong {
        query: song_query,
        artist_hint,
        shuffle,
    }
}

fn extract_playlist_name(norm: &str) -> String {
    let without_kw = playlist_keyword_re().replace_all(norm, " ").into_owned();
    let cleaned = strip_voice_filler(&without_kw);
    cleaned
        .trim_start_matches("de ")
        .trim_start_matches("llamada ")
        .trim_start_matches("named ")
        .trim()
        .to_string()
}

fn extract_song_and_artist(
    cleaned_query: &str,
    extra_title: Option<&str>,
    extra_artist: Option<&str>,
) -> (String, Option<String>) {
    let title_from_extra = extra_title.map(str::trim).filter(|s| !s.is_empty());
    let artist_from_extra = extra_artist.map(str::trim).filter(|s| !s.is_empty());

    if let Some(t) = title_from_extra {
        return (t.to_string(), artist_from_extra.map(str::to_string));
    }

    if let Some(caps) = song_by_artist_re().captures(cleaned_query) {
        let title_part = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        let artist_part = caps.get(2).map(|m| m.as_str().trim()).unwrap_or("");
        if !title_part.is_empty() && !artist_part.is_empty() {
            return (title_part.to_string(), Some(artist_part.to_string()));
        }
    }

    (
        cleaned_query.to_string(),
        artist_from_extra.map(str::to_string),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_playlist_with_shuffle_in_spanish() {
        let cmd = parse_voice_command(
            "pon la lista de reproducción gym y reproduce en modo aleatorio",
            None,
            None,
            None,
            None,
        );
        assert_eq!(
            cmd,
            VoiceCommand::PlayPlaylist {
                query: "gym".into(),
                shuffle: Some(true)
            }
        );
    }

    #[test]
    fn parses_playlist_sequential() {
        let cmd = parse_voice_command(
            "reproduce mi playlist favoritas en modo secuencial",
            None,
            None,
            None,
            None,
        );
        assert_eq!(
            cmd,
            VoiceCommand::PlayPlaylist {
                query: "favoritas".into(),
                shuffle: Some(false)
            }
        );
    }

    #[test]
    fn parses_song_first_and_generate_radio_playlist() {
        let cmd = parse_voice_command(
            "reproduce Blinding Lights primero y genera a partir de esta una lista de reproducción",
            None,
            None,
            None,
            None,
        );
        assert_eq!(
            cmd,
            VoiceCommand::PlaySongAndRadio {
                query: "blinding lights".into(),
                artist_hint: None,
                shuffle: None
            }
        );
    }

    #[test]
    fn parses_song_by_artist_with_radio() {
        let cmd = parse_voice_command(
            "pon Instant Crush de Daft Punk y crea una playlist similar",
            None,
            None,
            None,
            None,
        );
        assert_eq!(
            cmd,
            VoiceCommand::PlaySongAndRadio {
                query: "instant crush".into(),
                artist_hint: Some("daft punk".into()),
                shuffle: None
            }
        );
    }

    #[test]
    fn parses_artist_with_shuffle() {
        let cmd = parse_voice_command("pon música de Bad Bunny en aleatorio", None, None, None, None);
        assert_eq!(
            cmd,
            VoiceCommand::PlayArtist {
                artist: "bad bunny".into(),
                shuffle: Some(true)
            }
        );
    }

    #[test]
    fn parses_empty_query_as_library_shuffle() {
        let cmd = parse_voice_command("", None, None, None, None);
        assert_eq!(cmd, VoiceCommand::PlayLibrary { shuffle: Some(true) });
    }
}
