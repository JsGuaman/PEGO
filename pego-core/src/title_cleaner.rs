use regex::Regex;
use std::collections::HashSet;
use std::sync::OnceLock;
use unicode_normalization::UnicodeNormalization;

const NON_ORIGINAL_KEYWORDS: &[&str] = &[
    "cover",
    "karaoke",
    "instrumental",
    "remix",
    "8d audio",
    "8d",
    "nightcore",
    "slowed",
    "reverb",
    "sped up",
    "mashup",
    "tribute",
    "parody",
    "parodia",
    "reaction",
    "reaccion",
    "tutorial",
    "piano version",
    "guitar cover",
    "drum cover",
    "bass cover",
    "acoustic cover",
    "en vivo",
    "concierto",
    "live at",
    "bootleg",
    "acapella",
    "a cappella",
];

fn noise_patterns() -> &'static [Regex] {
    static PATTERNS: OnceLock<Vec<Regex>> = OnceLock::new();
    PATTERNS.get_or_init(|| {
        vec![
            Regex::new(r"(?i)\((?:official\s*(?:music\s*)?video|official\s*audio|lyric\s*video|lyrics?|audio|visualizer|hd|hq|4k|remastered.*?|explicit|clean|live.*?)\)").unwrap(),
            Regex::new(r"(?i)\[(?:official\s*(?:music\s*)?video|official\s*audio|lyric\s*video|lyrics?|audio|visualizer|hd|hq|4k|remastered.*?|explicit|clean|live.*?)\]").unwrap(),
            Regex::new(r"\s*\|\s*.*$").unwrap(),
            Regex::new(r"(?i)\s+(?:ft\.?|feat\.?)\s+.*$").unwrap(),
        ]
    })
}

fn artist_suffix_pattern() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\s*-\s*Topic$").unwrap())
}

fn vevo_pattern() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)VEVO").unwrap())
}

fn primary_artist_split() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\s*(?:,|feat\.?|ft\.?)\s*").unwrap())
}

fn multi_space() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\s{2,}").unwrap())
}

fn non_alnum_space() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"[^a-z0-9\s]").unwrap())
}

fn any_whitespace() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\s+").unwrap())
}

fn is_combining_mark(c: char) -> bool {
    matches!(
        c as u32,
        0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x20D0..=0x20FF
            | 0xFE20..=0xFE2F
    )
}

pub fn clean_artist(raw_artist: &str) -> String {
    let no_topic = artist_suffix_pattern().replace_all(raw_artist, "");
    let no_vevo = vevo_pattern().replace_all(&no_topic, "");
    no_vevo.trim().to_string()
}

pub fn extract_primary_artist(raw_artist: &str) -> String {
    let cleaned = clean_artist(raw_artist);
    let first = primary_artist_split()
        .split(&cleaned)
        .next()
        .map(str::trim)
        .unwrap_or("");
    if first.is_empty() {
        cleaned
    } else {
        first.to_string()
    }
}

pub fn clean_title(raw_title: &str) -> String {
    let mut result = raw_title.trim().to_string();
    for pattern in noise_patterns() {
        result = pattern.replace_all(&result, "").into_owned();
    }
    multi_space().replace_all(&result, " ").trim().to_string()
}

pub fn extract_artist_and_track(raw_title: &str, raw_uploader: &str) -> (String, String) {
    let cleaned_title = clean_title(raw_title);
    let cleaned_uploader = clean_artist(raw_uploader);

    if let Some(dash_index) = cleaned_title.find(" - ") {
        if dash_index > 0 && dash_index + 3 < cleaned_title.len() {
            let possible_artist = cleaned_title[..dash_index].trim();
            let possible_track = cleaned_title[dash_index + 3..].trim();
            if !possible_artist.is_empty() && !possible_track.is_empty() {
                return (possible_artist.to_string(), possible_track.to_string());
            }
        }
    }
    (cleaned_uploader, cleaned_title)
}

pub fn normalize_for_matching(text: &str) -> String {
    let stripped: String = text
        .to_lowercase()
        .nfd()
        .filter(|&c| !is_combining_mark(c))
        .collect();
    let alnum = non_alnum_space().replace_all(&stripped, " ");
    any_whitespace().replace_all(&alnum, " ").trim().to_string()
}

pub fn token_overlap_score(expected: &str, candidate: &str) -> f64 {
    let expected_norm = normalize_for_matching(expected);
    let candidate_norm = normalize_for_matching(candidate);

    let expected_tokens: HashSet<&str> = expected_norm
        .split(' ')
        .filter(|t| t.len() >= 2)
        .collect();
    let candidate_tokens: HashSet<&str> = candidate_norm
        .split(' ')
        .filter(|t| t.len() >= 2)
        .collect();

    if expected_tokens.is_empty() || candidate_tokens.is_empty() {
        return 0.0;
    }
    let intersection = expected_tokens.intersection(&candidate_tokens).count();
    intersection as f64 / expected_tokens.len() as f64
}

pub fn is_good_metadata_match(
    expected_title: &str,
    expected_artist: &str,
    candidate_title: &str,
    candidate_artist: &str,
) -> bool {
    let clean_expected_title = clean_title(expected_title);
    let title_score = token_overlap_score(&clean_expected_title, &clean_title(candidate_title));
    if title_score < 0.6 {
        return false;
    }

    let clean_expected_artist = clean_artist(expected_artist);
    if clean_expected_artist.trim().is_empty() {
        return title_score >= 0.8;
    }

    let artist_score = token_overlap_score(&clean_expected_artist, &clean_artist(candidate_artist));
    let artist_in_title_score = token_overlap_score(&clean_expected_artist, expected_title);
    artist_score >= 0.5 || artist_in_title_score >= 0.5
}

pub fn is_likely_original_track(raw_title: &str, raw_artist: &str, user_query: &str) -> bool {
    let normalized_query = normalize_for_matching(user_query);
    let combined_normalized = normalize_for_matching(&format!("{raw_title} {raw_artist}"));

    for &keyword in NON_ORIGINAL_KEYWORDS {
        if normalized_query.contains(keyword) {
            continue;
        }
        let pattern = format!(r"\b{}\b", regex::escape(keyword));
        if let Ok(re) = Regex::new(&pattern) {
            if re.is_match(&combined_normalized) {
                return false;
            }
        }
    }
    true
}

pub fn is_explicit_artist_match(
    target_artist: &str,
    candidate_artist: &str,
    candidate_title: &str,
) -> bool {
    let norm_target = normalize_for_matching(&extract_primary_artist(target_artist));
    if norm_target.is_empty() {
        return false;
    }

    let norm_cand_artist = normalize_for_matching(&clean_artist(candidate_artist));
    let norm_cand_title = normalize_for_matching(candidate_title);

    let escaped = regex::escape(&norm_target);
    let boundary_regex = match Regex::new(&format!(r"\b{escaped}\b")) {
        Ok(re) => re,
        Err(_) => return false,
    };

    if boundary_regex.is_match(&norm_cand_artist) {
        return true;
    }

    if let Ok(collab_regex) = Regex::new(&format!(r"\b(?:feat|ft|with|con|y|x)\s+[^-]*\b{escaped}\b")) {
        if collab_regex.is_match(&norm_cand_title) {
            return true;
        }
    }

    if let Some(raw_dash) = candidate_title.find(" - ") {
        if raw_dash > 0 {
            let left_part = normalize_for_matching(&candidate_title[..raw_dash]);
            if boundary_regex.is_match(&left_part) {
                return true;
            }
        }
    }

    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cleans_video_noise_and_topic() {
        assert_eq!(clean_title("Blinding Lights (Official Music Video) [4K]"), "Blinding Lights");
        assert_eq!(clean_artist("The Weeknd - Topic"), "The Weeknd");
        assert_eq!(clean_artist("BadBunnyVEVO"), "BadBunny");
    }

    #[test]
    fn extracts_artist_and_track_from_dash() {
        let (artist, track) = extract_artist_and_track("Daft Punk - Instant Crush (Official Video)", "DaftPunkVEVO");
        assert_eq!(artist, "Daft Punk");
        assert_eq!(track, "Instant Crush");
    }

    #[test]
    fn normalizes_accents() {
        assert_eq!(normalize_for_matching("Canción de Corazón!"), "cancion de corazon");
    }

    #[test]
    fn detects_original_vs_cover() {
        assert!(is_likely_original_track("Viva La Vida (Official Video)", "Coldplay", "viva la vida"));
        assert!(!is_likely_original_track("Viva La Vida (Acoustic Cover)", "Someone", "viva la vida"));
        assert!(is_likely_original_track("Viva La Vida (Remix)", "DJ", "viva la vida remix"));
    }

    #[test]
    fn explicit_artist_matching() {
        assert!(is_explicit_artist_match("Bad Bunny", "Bad Bunny - Topic", "Tití Me Preguntó"));
        assert!(is_explicit_artist_match("Bad Bunny", "Tainy", "Mojabi Ghost feat. Bad Bunny"));
        assert!(!is_explicit_artist_match("Bad Bunny", "Shakira", "Hips Don't Lie"));
    }
}
