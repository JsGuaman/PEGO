use crate::image_quality;
use crate::AudioTagsResult;
use lofty::config::WriteOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey, Tag, TagExt};
use std::path::Path;

/// Writes metadata tags (title, artist, album, year, lyrics) and normalized JPEG/PNG front cover
/// artwork directly into an audio file (.m4a, .mp3, .flac, .ogg, .opus) using pure-Rust `lofty`.
pub fn write_tags(
    audio_path: &Path,
    cover_path: Option<&Path>,
    title: &str,
    artist: &str,
    album: &str,
    year: &str,
    lyrics: Option<&str>,
) -> bool {
    let mut tagged_file = match Probe::open(audio_path).and_then(|p| p.read()) {
        Ok(f) => f,
        Err(_) => return false,
    };

    let tag_type = tagged_file.primary_tag_type();
    if tagged_file.tag(tag_type).is_none() {
        tagged_file.insert_tag(Tag::new(tag_type));
    }

    let tag = match tagged_file.tag_mut(tag_type) {
        Some(t) => t,
        None => return false,
    };

    if !title.trim().is_empty() {
        tag.set_title(title.to_string());
    }
    if !artist.trim().is_empty() {
        tag.set_artist(artist.to_string());
    }
    if !album.trim().is_empty() {
        tag.set_album(album.to_string());
    }
    if let Ok(parsed_year) = year.trim().parse::<u32>() {
        tag.set_year(parsed_year);
    }
    if let Some(lyr) = lyrics {
        if !lyr.trim().is_empty() {
            tag.insert_text(ItemKey::Lyrics, lyr.to_string());
        }
    }

    if let Some(cp) = cover_path {
        if let Some((bytes, mime_str)) = image_quality::normalize_cover_bytes(cp) {
            let mime = match mime_str {
                "image/png" => MimeType::Png,
                _ => MimeType::Jpeg,
            };
            let pic = Picture::new_unchecked(
                PictureType::CoverFront,
                Some(mime),
                None,
                bytes,
            );
            while !tag.pictures().is_empty() {
                tag.remove_picture(0);
            }
            tag.push_picture(pic);
        }
    }

    tag.save_to_path(audio_path, WriteOptions::default()).is_ok()
}

/// Reads metadata tags, duration, and optionally extracts the embedded front cover to [extract_cover_out].
pub fn read_tags(audio_path: &Path, extract_cover_out: Option<&Path>) -> Option<AudioTagsResult> {
    let tagged_file = Probe::open(audio_path).ok()?.read().ok()?;
    let duration_seconds = tagged_file.properties().duration().as_secs() as i64;

    let tag = tagged_file
        .primary_tag()
        .or_else(|| tagged_file.first_tag());

    let mut title = String::new();
    let mut artist = String::new();
    let mut album = String::new();
    let mut year = String::new();
    let mut lyrics = None;
    let mut has_cover = false;

    if let Some(t) = tag {
        if let Some(v) = t.title() {
            title = v.to_string();
        }
        if let Some(v) = t.artist() {
            artist = v.to_string();
        }
        if let Some(v) = t.album() {
            album = v.to_string();
        }
        if let Some(y) = t.year() {
            year = y.to_string();
        }
        if let Some(lyr) = t.get_string(&ItemKey::Lyrics) {
            if !lyr.trim().is_empty() {
                lyrics = Some(lyr.to_string());
            }
        }
        if let Some(pic) = t.pictures().first() {
            if !pic.data().is_empty() {
                has_cover = true;
                if let Some(out_path) = extract_cover_out {
                    if let Some(parent) = out_path.parent() {
                        let _ = std::fs::create_dir_all(parent);
                    }
                    let _ = std::fs::write(out_path, pic.data());
                }
            }
        }
    }

    Some(AudioTagsResult {
        title,
        artist,
        album,
        year,
        lyrics,
        duration_seconds,
        has_cover,
    })
}

pub fn has_embedded_cover(audio_path: &Path) -> bool {
    let tagged_file = match Probe::open(audio_path).and_then(|p| p.read()) {
        Ok(f) => f,
        Err(_) => return false,
    };
    tagged_file
        .primary_tag()
        .or_else(|| tagged_file.first_tag())
        .and_then(|t| t.pictures().first())
        .map(|p| !p.data().is_empty())
        .unwrap_or(false)
}
