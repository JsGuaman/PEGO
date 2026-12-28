pub mod assistant_matcher;
pub mod audio_tagger;
pub mod dlna;
pub mod image_quality;
pub mod jni_bridge;
pub mod lyrics;
pub mod metadata_enricher;
pub mod recommendations;
pub mod title_cleaner;
pub mod track_ranking;
pub mod voice_command;
pub mod voice_match;
pub mod youtube_url;

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct EnrichedMetadata {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub year: String,
    pub cover_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CoverCandidate {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub image_url: String,
    pub source: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct LyricsResult {
    pub plain_lyrics: Option<String>,
    pub synced_lyrics: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CoverQualityResult {
    pub psnr_db: f64,
    pub width: u32,
    pub height: u32,
    pub is_acceptable: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TrackDto {
    pub id: String,
    pub title: String,
    pub clean_title: String,
    pub artist: String,
    #[serde(default)]
    pub album: String,
    #[serde(default)]
    pub year: String,
    #[serde(default)]
    pub duration_seconds: i64,
    #[serde(default)]
    pub thumbnail_url: String,
    #[serde(default)]
    pub hd_cover_url: String,
    #[serde(default)]
    pub source_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct AudioTagsResult {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub year: String,
    pub lyrics: Option<String>,
    pub duration_seconds: i64,
    pub has_cover: bool,
}
