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
    PlayTopArtist {
        artist: String,
        shuffle: Option<bool>,
    },
    PlayTopPlaylist {
        query: String,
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
    SetRepeat {
        mode: String,
    },
    SeekTo {
        seconds: i64,
    },
    SeekRelative {
        delta_seconds: i64,
    },
    CreatePlaylist {
        name: String,
        seed_queries: Vec<String>,
    },
    AddCurrentToPlaylist {
        playlist_query: String,
    },
    RenamePlaylist {
        old_query: String,
        new_name: String,
    },
    DeletePlaylist {
        playlist_query: String,
    },
    DownloadCurrent,
    DownloadSong {
        query: String,
    },
    CastToDevice {
        device_query: String,
    },
    DisconnectCast,
    NowPlaying,
    ShowLyrics,
    CompareLibrary {
        queries: Vec<String>,
        artist_filter: Option<String>,
    },
    AskQuestion {
        raw_query: String,
    },
    NeedsLlm {
        raw_query: String,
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
        Regex::new(r"(?i)^(?:ok\s+google\s+|oye\s+google\s+|hey\s+pego\s+|oye\s+pego\s+|jarvis\s+)?(?:ponme|pon|reproduce|reproducir|escucha|escuchar|toca|play|listen\s+to)\s+").unwrap()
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

fn seek_relative_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(adelanta|avanza|salta|forward|skip|retrocede|regresa|atrasa|rewind|back)\s+(\d+)\s*(segundos?|seg|minutos?|min)?\b").unwrap()
    })
}

fn seek_to_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:ve\s+al|ir\s+al|salta\s+al|seek\s+to)\s+(?:minuto\s+)?(\d+)(?:\s*(?::|y|con)\s*(\d+))?\b").unwrap()
    })
}

fn add_current_to_playlist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:agrega|anade|guarda|mete|add)\s+(?:esta\s+cancion|esta|la\s+cancion\s+actual|this\s+song|this)\s+(?:a|en|to)\s+(?:la\s+|mi\s+|my\s+)?(?:playlist|lista\s+de\s+reproduccion|lista)?\s*(.+)$").unwrap()
    })
}

fn create_playlist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:crea|arma|haz|create|make)\s+(?:una\s+|la\s+)?(?:nueva\s+)?(?:playlist|lista\s+de\s+reproduccion|lista)\s+(?:llamada\s+|con\s+nombre\s+|named\s+)?(.+?)(?:\s+con\s+(.+))?$").unwrap()
    })
}

fn rename_playlist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:renombra|cambia\s+el\s+nombre\s+de|rename)\s+(?:la\s+|mi\s+)?(?:playlist|lista\s+de\s+reproduccion|lista)?\s*(.+?)\s+(?:a|por|to)\s+(.+)$").unwrap()
    })
}

fn delete_playlist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:elimina|borra|delete|remove)\s+(?:la\s+|mi\s+)?(?:playlist|lista\s+de\s+reproduccion|lista)\s+(.+)$").unwrap()
    })
}

fn download_song_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:descarga|baja|download)\s+(?:la\s+cancion\s+)?(.+)$").unwrap()
    })
}

fn cast_device_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:transmite|envia|manda|conecta|cast|pon\s+el\s+audio)\s+(?:la\s+musica\s+|el\s+audio\s+|esto\s+)?(?:a|en|hacia|al|to)\s+(?:la\s+|el\s+|mi\s+)?(.+)$").unwrap()
    })
}

fn compare_artist_library_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:que\s+canciones|cuales\s+canciones|cuantas\s+canciones|tengo\s+canciones|muestrame\s+mis\s+canciones)\s+(?:de|del)\s+(.+?)(?:\s+(?:tengo|descargadas?|en\s+local|guardadas?))*$").unwrap()
    })
}

fn compare_songs_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:tengo\s+descargad[ao]s?|compara|verifica\s+si\s+tengo|revisa\s+si\s+tengo)\s+(.+)$").unwrap()
    })
}

fn top_playlist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:(?:ponme|pon|reproduce|reproducir|escucha|toca|play)\s+)?(?:las\s+mejores(?:\s+canciones)?|lo\s+mejor|las\s+mas\s+(?:valoradas|populares|escuchadas)|top(?:\s+canciones)?)\s+(?:de\s+)?(?:la\s+|mi\s+|my\s+|the\s+)?(?:lista\s+de\s+reproduccion|playlist|lista)\s+(.+)$").unwrap()
    })
}

fn top_artist_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:(?:ponme|pon|reproduce|reproducir|escucha|toca|play)\s+)?(?:las\s+mejores(?:\s+canciones)?|lo\s+mejor|los\s+(?:mejores\s+)?exitos|las\s+mas\s+(?:valoradas|populares|escuchadas)|top\s+(?:canciones|hits))\s+(?:de|del|by)\s+(.+)$").unwrap()
    })
}

fn question_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:quien|quienes|cual|cuales|por\s+que|porque|como|cuando|donde|cuanto|cuantos|cuantas|que\s+significa|que\s+es|que\s+album|que\s+genero|de\s+que\s+trata|de\s+quien\s+es|dime|explicame|explica|cuentame|sabes|opinas|recomiendame|sugiereme|historia\s+de|hablame\s+de)\b").unwrap()
    })
}

fn complex_llm_cue_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\b(?:menos\s+|sin\s+|pero\s+|triste|alegre|relajad[ao]|motivad[ao]|para\s+dormir|para\s+estudiar|para\s+entrenar|para\s+correr|estado\s+de\s+animo|recomiendame|sugiereme|elige\s+\d+|armame\s+algo|dime\s+cual|explica|por\s+que)\b").unwrap()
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
    let trimmed = trimmed
        .trim_matches(|c: char| matches!(c, ',' | '.' | ';' | ':' | '"' | '\'' | '-'))
        .trim();
    trimmed
        .trim_end_matches(" y")
        .trim_start_matches("y ")
        .trim()
        .to_string()
}

fn split_song_list(raw: &str) -> Vec<String> {
    let cleaned = raw.replace(" y ", ",").replace(" and ", ",");
    cleaned
        .split(',')
        .map(|s| s.trim().trim_matches('"').trim_matches('\'').to_string())
        .filter(|s| s.len() >= 2)
        .collect()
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
    let norm_no_wake = Regex::new(r"(?i)^(?:hey\s+pego|oye\s+pego|ok\s+google|oye\s+google|jarvis)\s+")
        .unwrap()
        .replace(&norm, "")
        .trim()
        .to_string();
    let q = norm_no_wake.as_str();

    // 1. Direct transport, repeat, lyrics, now-playing, download-current, cast-disconnect
    match q {
        "siguiente" | "siguiente cancion" | "pasa la cancion" | "cambia la cancion" | "next"
        | "next song" | "skip" => return VoiceCommand::Next,
        "anterior" | "cancion anterior" | "previous" | "previous song" | "back" => {
            return VoiceCommand::Previous;
        }
        "pausa" | "pausar" | "deten" | "detener" | "para la musica" | "stop" | "pause" => {
            return VoiceCommand::Pause;
        }
        "continua" | "continuar" | "reanuda" | "reanudar" | "sigue" | "resume" | "play" => {
            return VoiceCommand::Resume;
        }
        "modo aleatorio" | "activar aleatorio" | "pon aleatorio" | "shuffle" | "shuffle on" => {
            return VoiceCommand::SetShuffle { enabled: true };
        }
        "modo secuencial" | "desactivar aleatorio" | "quita aleatorio" | "shuffle off"
        | "sequential" => return VoiceCommand::SetShuffle { enabled: false },
        "repetir una" | "repetir esta cancion" | "bucle en esta" | "repeat one" => {
            return VoiceCommand::SetRepeat { mode: "one".into() };
        }
        "repetir todo" | "repetir lista" | "activar repeticion" | "repeat all" => {
            return VoiceCommand::SetRepeat { mode: "all".into() };
        }
        "desactivar repeticion" | "no repetir" | "quita repeticion" | "repeat off" => {
            return VoiceCommand::SetRepeat { mode: "off".into() };
        }
        "descarga esta" | "descarga esta cancion" | "descargar esta cancion"
        | "descarga la cancion actual" | "download this" | "download this song" => {
            return VoiceCommand::DownloadCurrent;
        }
        "pon la letra" | "muestra la letra" | "ver letra" | "abrir letra" | "letra"
        | "show lyrics" | "lyrics" => {
            return VoiceCommand::ShowLyrics;
        }
        "que suena" | "que esta sonando" | "que cancion esta sonando" | "que cancion es esta"
        | "que sigue" | "que sigue en la cola" | "now playing" | "what is playing" => {
            return VoiceCommand::NowPlaying;
        }
        "desconecta transmision" | "deja de transmitir" | "pasa el audio al telefono"
        | "vuelve al telefono" | "disconnect cast" => {
            return VoiceCommand::DisconnectCast;
        }
        _ => {}
    }

    // 2. Relative / absolute seek
    if let Some(caps) = seek_relative_re().captures(q) {
        let verb = caps.get(1).map(|m| m.as_str()).unwrap_or("");
        let amount: i64 = caps.get(2).and_then(|m| m.as_str().parse().ok()).unwrap_or(15);
        let unit = caps.get(3).map(|m| m.as_str()).unwrap_or("seg");
        let mult = if unit.starts_with("min") { 60 } else { 1 };
        let is_back = matches!(verb, "retrocede" | "regresa" | "atrasa" | "rewind" | "back");
        let delta = amount * mult * if is_back { -1 } else { 1 };
        return VoiceCommand::SeekRelative {
            delta_seconds: delta,
        };
    }

    if let Some(caps) = seek_to_re().captures(q) {
        let mins: i64 = caps.get(1).and_then(|m| m.as_str().parse().ok()).unwrap_or(0);
        let secs: i64 = caps.get(2).and_then(|m| m.as_str().parse().ok()).unwrap_or(0);
        return VoiceCommand::SeekTo {
            seconds: mins * 60 + secs,
        };
    }

    // 2b. Explicit questions go ONLY to the LLM (never executed as playback orders!)
    // (Direct "qué está sonando" was already handled in step 1, and local library comparison below)
    let has_q_mark = raw_query.contains('?') || raw_query.contains('¿');
    let starts_with_order = Regex::new(r"(?i)^(?:ponme|pon|reproduce|reproducir|escucha|toca|play|crea|agrega|anade|guarda|renombra|elimina|borra|descarga|baja|transmite|envia|manda|conecta|adelanta|retrocede|pausa|continua|siguiente|anterior)\b")
        .unwrap()
        .is_match(q);
    if media_focus.is_none()
        && extra_playlist.is_none()
        && extra_title.is_none()
        && !starts_with_order
        && !compare_artist_library_re().is_match(q)
        && !compare_songs_re().is_match(q)
        && (has_q_mark || question_re().is_match(q))
    {
        return VoiceCommand::AskQuestion {
            raw_query: raw_query.trim().to_string(),
        };
    }

    // 3. Complex mood / multi-step cues
    if media_focus.is_none()
        && extra_playlist.is_none()
        && extra_title.is_none()
        && complex_llm_cue_re().is_match(q)
    {
        return VoiceCommand::NeedsLlm {
            raw_query: raw_query.trim().to_string(),
        };
    }

    // 4. Playlist management & comparison actions (total control)
    if let Some(caps) = add_current_to_playlist_re().captures(q) {
        let target = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !target.is_empty() {
            return VoiceCommand::AddCurrentToPlaylist {
                playlist_query: target.to_string(),
            };
        }
    }

    if let Some(caps) = rename_playlist_re().captures(q) {
        let old_q = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        let new_n = caps.get(2).map(|m| m.as_str().trim()).unwrap_or("");
        if !old_q.is_empty() && !new_n.is_empty() {
            return VoiceCommand::RenamePlaylist {
                old_query: old_q.to_string(),
                new_name: new_n.to_string(),
            };
        }
    }

    if let Some(caps) = delete_playlist_re().captures(q) {
        let target = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !target.is_empty() {
            return VoiceCommand::DeletePlaylist {
                playlist_query: target.to_string(),
            };
        }
    }

    // Compare local library ("qué canciones de Feid tengo descargadas" / "tengo descargada X y Y")
    if let Some(caps) = compare_artist_library_re().captures(q) {
        let artist = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !artist.is_empty() {
            return VoiceCommand::CompareLibrary {
                queries: vec![],
                artist_filter: Some(artist.to_string()),
            };
        }
    }

    if let Some(caps) = compare_songs_re().captures(q) {
        let rest = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        let queries = split_song_list(rest);
        if !queries.is_empty() {
            return VoiceCommand::CompareLibrary {
                queries,
                artist_filter: None,
            };
        }
    }

    // Download specific song ("descarga Blinding Lights")
    if let Some(caps) = download_song_re().captures(q) {
        let target = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !target.is_empty() {
            return VoiceCommand::DownloadSong {
                query: target.to_string(),
            };
        }
    }

    // Cast to DLNA / Bluetooth / Alexa ("transmite a la tele", "envía el audio a alexa")
    if let Some(caps) = cast_device_re().captures(q) {
        let dev = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !dev.is_empty() {
            if dev.contains("telefono") || dev.contains("celular") || dev.contains("phone") {
                return VoiceCommand::DisconnectCast;
            }
            return VoiceCommand::CastToDevice {
                device_query: dev.to_string(),
            };
        }
    }

    // 5. Detect explicit Shuffle / Sequential mode in natural language
    let shuffle = if shuffle_on_re().is_match(q) {
        Some(true)
    } else if shuffle_off_re().is_match(q) {
        Some(false)
    } else {
        None
    };

    // 5b. "Pon las mejores canciones de la playlist <X>" / "Pon las mejores canciones de <Artista>"
    let q_no_mode = shuffle_on_re().replace_all(q, " ").into_owned();
    let q_no_mode = shuffle_off_re().replace_all(&q_no_mode, " ").into_owned();
    let q_no_mode = trailing_noise_re().replace_all(&q_no_mode, " ").into_owned();
    let q_no_mode = clean_spaces(&q_no_mode);

    if let Some(caps) = top_playlist_re().captures(&q_no_mode) {
        let pl = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !pl.is_empty() {
            return VoiceCommand::PlayTopPlaylist {
                query: pl.to_string(),
                shuffle,
            };
        }
    }

    if let Some(caps) = top_artist_re().captures(&q_no_mode) {
        let artist = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        if !artist.is_empty() {
            return VoiceCommand::PlayTopArtist {
                artist: artist.to_string(),
                shuffle,
            };
        }
    }

    // 6. Create playlist ("crea una playlist llamada Viaje con Blinding Lights y Starboy")
    // Must be checked BEFORE radio_trigger_re so explicit "crea una playlist llamada X..." doesn't match radio.
    if let Some(caps) = create_playlist_re().captures(q) {
        let pl_name = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
        let seeds = caps
            .get(2)
            .map(|m| split_song_list(m.as_str()))
            .unwrap_or_default();
        if !pl_name.is_empty() && !pl_name.starts_with("a partir de") && !pl_name.starts_with("similar") {
            return VoiceCommand::CreatePlaylist {
                name: pl_name.to_string(),
                seed_queries: seeds,
            };
        }
    }

    // 7. Detect "play song first AND generate a playlist/radio from it"
    let wants_radio = radio_trigger_re().is_match(q);
    if wants_radio {
        let without_radio = radio_trigger_re().replace_all(q, " ").into_owned();
        let cleaned = strip_voice_filler(&without_radio);
        let cleaned_song = cleaned
            .trim_start_matches("la cancion ")
            .trim_start_matches("esta cancion ")
            .trim_start_matches("cancion ")
            .trim_start_matches("song ")
            .trim()
            .to_string();

        let (song_query, artist_hint) =
            extract_song_and_artist(&cleaned_song, extra_title, extra_artist);
        if !song_query.is_empty() {
            return VoiceCommand::PlaySongAndRadio {
                query: song_query,
                artist_hint,
                shuffle,
            };
        }
    }

    // 8. Structured EXTRA_MEDIA_FOCUS from Google Assistant / Android MediaStore
    let focus_lower = media_focus.unwrap_or("").to_lowercase();
    if focus_lower.contains("playlist") {
        let pl_name = extra_playlist
            .filter(|s| !s.trim().is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| extract_playlist_name(q));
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
            .unwrap_or_else(|| strip_voice_filler(q));
        if !artist_name.is_empty() {
            return VoiceCommand::PlayArtist {
                artist: artist_name,
                shuffle,
            };
        }
    }

    // 9. Explicit playlist phrasing in natural language
    if let Some(pl) = extra_playlist.filter(|s| !s.trim().is_empty()) {
        return VoiceCommand::PlayPlaylist {
            query: pl.trim().to_string(),
            shuffle,
        };
    }
    if playlist_keyword_re().is_match(q) {
        let pl_name = extract_playlist_name(q);
        if !pl_name.is_empty() {
            return VoiceCommand::PlayPlaylist {
                query: pl_name,
                shuffle,
            };
        }
    }

    // 10. "Pon música de <Artista>" / "Play songs by <Artist>"
    let stripped_for_artist = shuffle_on_re().replace_all(q, " ").into_owned();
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

    // 11. Generic "play my music" or empty query -> play user's library
    let cleaned = strip_voice_filler(q);
    if cleaned.is_empty()
        || (library_keyword_re().is_match(&cleaned) && cleaned.split_whitespace().count() <= 3)
    {
        return VoiceCommand::PlayLibrary {
            shuffle: shuffle.or(Some(true)),
        };
    }

    // 12. Default: play specific song (or smart fuzzy match against playlist/artist/song)
    let cleaned_song = cleaned
        .trim_start_matches("la cancion ")
        .trim_start_matches("cancion ")
        .trim_start_matches("song ")
        .trim()
        .to_string();
    let (song_query, artist_hint) =
        extract_song_and_artist(&cleaned_song, extra_title, extra_artist);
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
        let cmd = parse_voice_command(
            "pon música de Bad Bunny en aleatorio",
            None,
            None,
            None,
            None,
        );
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

    #[test]
    fn parses_total_control_jarvis_commands() {
        assert_eq!(
            parse_voice_command("agrega esta canción a mi playlist gym", None, None, None, None),
            VoiceCommand::AddCurrentToPlaylist {
                playlist_query: "gym".into()
            }
        );
        assert_eq!(
            parse_voice_command(
                "crea una playlist llamada Viaje con Blinding Lights y Starboy",
                None,
                None,
                None,
                None
            ),
            VoiceCommand::CreatePlaylist {
                name: "viaje".into(),
                seed_queries: vec!["blinding lights".into(), "starboy".into()]
            }
        );
        assert_eq!(
            parse_voice_command("adelanta 30 segundos", None, None, None, None),
            VoiceCommand::SeekRelative { delta_seconds: 30 }
        );
        assert_eq!(
            parse_voice_command("qué canciones de Daft Punk tengo descargadas", None, None, None, None),
            VoiceCommand::CompareLibrary {
                queries: vec![],
                artist_filter: Some("daft punk".into())
            }
        );
        assert_eq!(
            parse_voice_command("transmite a la tele", None, None, None, None),
            VoiceCommand::CastToDevice {
                device_query: "tele".into()
            }
        );
        assert!(matches!(
            parse_voice_command(
                "ármame algo relajado para estudiar sin reggaeton",
                None,
                None,
                None,
                None
            ),
            VoiceCommand::NeedsLlm { .. }
        ));
        assert_eq!(
            parse_voice_command("pon las mejores canciones de Daft Punk", None, None, None, None),
            VoiceCommand::PlayTopArtist {
                artist: "daft punk".into(),
                shuffle: None
            }
        );
        assert_eq!(
            parse_voice_command(
                "pon las mejores canciones de la playlist gym en aleatorio",
                None,
                None,
                None,
                None
            ),
            VoiceCommand::PlayTopPlaylist {
                query: "gym".into(),
                shuffle: Some(true)
            }
        );
        assert!(matches!(
            parse_voice_command("¿Cuál es el mejor álbum de Daft Punk?", None, None, None, None),
            VoiceCommand::AskQuestion { .. }
        ));
    }
}
