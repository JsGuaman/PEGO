use crate::{
    assistant_matcher, audio_tagger, dlna, image_quality, lyrics, metadata_enricher,
    recommendations, title_cleaner, track_ranking, voice_command, voice_match, youtube_url,
    TrackDto,
};
use jni::objects::{JClass, JIntArray, JShortArray, JString};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::AssertUnwindSafe;
use std::path::Path;

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn to_jstring(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn to_optional_jstring(env: &JNIEnv, value: Option<String>) -> jstring {
    match value {
        Some(v) => to_jstring(env, &v),
        None => std::ptr::null_mut(),
    }
}

fn safe_jstring<F>(env: &mut JNIEnv, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv) -> jstring,
{
    std::panic::catch_unwind(AssertUnwindSafe(|| f(env))).unwrap_or(std::ptr::null_mut())
}

// --- TitleCleaner ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeCleanArtist(
    mut env: JNIEnv,
    _class: JClass,
    raw_artist: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &raw_artist);
        to_jstring(env, &title_cleaner::clean_artist(&input))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeExtractPrimaryArtist(
    mut env: JNIEnv,
    _class: JClass,
    raw_artist: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &raw_artist);
        to_jstring(env, &title_cleaner::extract_primary_artist(&input))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeCleanTitle(
    mut env: JNIEnv,
    _class: JClass,
    raw_title: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &raw_title);
        to_jstring(env, &title_cleaner::clean_title(&input))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeExtractArtistAndTrackJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_title: JString,
    raw_uploader: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let title = get_string(env, &raw_title);
        let uploader = get_string(env, &raw_uploader);
        let (artist, track) = title_cleaner::extract_artist_and_track(&title, &uploader);
        let json = serde_json::json!({ "artist": artist, "track": track }).to_string();
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeNormalizeForMatching(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &text);
        to_jstring(env, &title_cleaner::normalize_for_matching(&input))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeTokenOverlapScore(
    mut env: JNIEnv,
    _class: JClass,
    expected: JString,
    candidate: JString,
) -> jdouble {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        let e = get_string(&mut env, &expected);
        let c = get_string(&mut env, &candidate);
        title_cleaner::token_overlap_score(&e, &c)
    }))
    .unwrap_or(0.0)
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeIsGoodMetadataMatch(
    mut env: JNIEnv,
    _class: JClass,
    expected_title: JString,
    expected_artist: JString,
    candidate_title: JString,
    candidate_artist: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let et = get_string(&mut env, &expected_title);
        let ea = get_string(&mut env, &expected_artist);
        let ct = get_string(&mut env, &candidate_title);
        let ca = get_string(&mut env, &candidate_artist);
        title_cleaner::is_good_metadata_match(&et, &ea, &ct, &ca)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeIsLikelyOriginalTrack(
    mut env: JNIEnv,
    _class: JClass,
    raw_title: JString,
    raw_artist: JString,
    user_query: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let rt = get_string(&mut env, &raw_title);
        let ra = get_string(&mut env, &raw_artist);
        let uq = get_string(&mut env, &user_query);
        title_cleaner::is_likely_original_track(&rt, &ra, &uq)
    }))
    .unwrap_or(true);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeIsExplicitArtistMatch(
    mut env: JNIEnv,
    _class: JClass,
    target_artist: JString,
    candidate_artist: JString,
    candidate_title: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ta = get_string(&mut env, &target_artist);
        let ca = get_string(&mut env, &candidate_artist);
        let ct = get_string(&mut env, &candidate_title);
        title_cleaner::is_explicit_artist_match(&ta, &ca, &ct)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

// --- YouTubeUrlParser ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeExtractFirstUrl(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &text);
        to_optional_jstring(env, youtube_url::extract_first_url(&input))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeParseYouTubeInputJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_input: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let input = get_string(env, &raw_input);
        let parsed = youtube_url::parse(&input);
        let json = serde_json::to_string(&parsed).unwrap_or_default();
        to_jstring(env, &json)
    })
}

// --- ImageQualityEvaluator ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeComputePsnr(
    env: JNIEnv,
    _class: JClass,
    reference_pixels: JIntArray,
    test_pixels: JIntArray,
) -> jdouble {
    std::panic::catch_unwind(AssertUnwindSafe(|| {
        let len1 = env.get_array_length(&reference_pixels).unwrap_or(0) as usize;
        let len2 = env.get_array_length(&test_pixels).unwrap_or(0) as usize;
        if len1 != len2 {
            return -1.0;
        }
        let mut buf1 = vec![0_i32; len1];
        let mut buf2 = vec![0_i32; len2];
        if env.get_int_array_region(&reference_pixels, 0, &mut buf1).is_err()
            || env.get_int_array_region(&test_pixels, 0, &mut buf2).is_err()
        {
            return 0.0;
        }
        image_quality::compute_psnr(&buf1, &buf2).unwrap_or(-1.0)
    }))
    .unwrap_or(-1.0)
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeEvaluateCoverFileJson(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    min_psnr_db: jdouble,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let path_str = get_string(env, &file_path);
        let res = image_quality::evaluate_file(Path::new(&path_str), min_psnr_db)
            .and_then(|r| serde_json::to_string(&r).ok());
        to_optional_jstring(env, res)
    })
}

// --- MetadataEnricher ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeEnrichMetadataJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_title: JString,
    raw_artist: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let rt = get_string(env, &raw_title);
        let ra = get_string(env, &raw_artist);
        let meta = metadata_enricher::enrich(&rt, &ra);
        let json = serde_json::to_string(&meta).unwrap_or_default();
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeSearchCoverCandidatesJson(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let q = get_string(env, &query);
        let list = metadata_enricher::search_cover_candidates(&q);
        let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}

// --- LyricsRepository ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeFetchLyricsJson(
    mut env: JNIEnv,
    _class: JClass,
    artist: JString,
    title: JString,
    duration_seconds: jlong,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let a = get_string(env, &artist);
        let t = get_string(env, &title);
        let res = lyrics::fetch_lyrics(&a, &t, duration_seconds)
            .and_then(|r| serde_json::to_string(&r).ok());
        to_optional_jstring(env, res)
    })
}

// --- RecommendationEngine ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeRecommendForLibraryJson(
    mut env: JNIEnv,
    _class: JClass,
    downloaded_json: JString,
    yt_related_json: JString,
    limit: jint,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let dl_str = get_string(env, &downloaded_json);
        let yt_str = get_string(env, &yt_related_json);
        let downloaded: Vec<TrackDto> = serde_json::from_str(&dl_str).unwrap_or_default();
        let yt_related: Vec<Vec<TrackDto>> = serde_json::from_str(&yt_str).unwrap_or_default();
        let recs = recommendations::recommend_for_library(
            &downloaded,
            &yt_related,
            limit.max(1) as usize,
        );
        let json = serde_json::to_string(&recs).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeRecommendStrictForArtistJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_artist: JString,
    downloaded_json: JString,
    yt_tracks_json: JString,
    limit: jint,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let artist = get_string(env, &raw_artist);
        let dl_str = get_string(env, &downloaded_json);
        let yt_str = get_string(env, &yt_tracks_json);
        let downloaded: Vec<TrackDto> = serde_json::from_str(&dl_str).unwrap_or_default();
        let yt_tracks: Vec<TrackDto> = serde_json::from_str(&yt_str).unwrap_or_default();
        let recs = recommendations::recommend_strict_for_artist(
            &artist,
            &downloaded,
            &yt_tracks,
            limit.max(1) as usize,
        );
        let json = serde_json::to_string(&recs).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}

// --- AudioTagger (lofty pure-Rust MP4/MP3/FLAC/OGG/OPUS) ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeWriteAudioTags(
    mut env: JNIEnv,
    _class: JClass,
    audio_path: JString,
    cover_path: JString,
    title: JString,
    artist: JString,
    album: JString,
    year: JString,
    lyrics_text: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ap = get_string(&mut env, &audio_path);
        let cp = get_string(&mut env, &cover_path);
        let t = get_string(&mut env, &title);
        let a = get_string(&mut env, &artist);
        let al = get_string(&mut env, &album);
        let y = get_string(&mut env, &year);
        let lyr = get_string(&mut env, &lyrics_text);
        let cover_opt = if cp.trim().is_empty() {
            None
        } else {
            Some(Path::new(cp.as_str()))
        };
        let lyrics_opt = if lyr.trim().is_empty() {
            None
        } else {
            Some(lyr.as_str())
        };
        audio_tagger::write_tags(Path::new(&ap), cover_opt, &t, &a, &al, &y, lyrics_opt)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeReadAudioTagsJson(
    mut env: JNIEnv,
    _class: JClass,
    audio_path: JString,
    extract_cover_out: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let ap = get_string(env, &audio_path);
        let out = get_string(env, &extract_cover_out);
        let out_opt = if out.trim().is_empty() {
            None
        } else {
            Some(Path::new(out.as_str()))
        };
        let res = audio_tagger::read_tags(Path::new(&ap), out_opt)
            .and_then(|r| serde_json::to_string(&r).ok());
        to_optional_jstring(env, res)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeHasEmbeddedCover(
    mut env: JNIEnv,
    _class: JClass,
    audio_path: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ap = get_string(&mut env, &audio_path);
        audio_tagger::has_embedded_cover(Path::new(&ap))
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

// --- DLNA / UPnP MediaRenderer & Local HTTP Server ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDiscoverDlnaDevicesJson(
    mut env: JNIEnv,
    _class: JClass,
    timeout_ms: jlong,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let devices = dlna::discover_renderers(timeout_ms.max(600) as u64);
        let json = serde_json::to_string(&devices).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeHostLocalMediaJson(
    mut env: JNIEnv,
    _class: JClass,
    audio_path: JString,
    cover_path: JString,
    mime_type: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let ap = get_string(env, &audio_path);
        let cp = get_string(env, &cover_path);
        let mt = get_string(env, &mime_type);
        let cp_opt = if cp.trim().is_empty() { None } else { Some(cp.as_str()) };
        let res = dlna::host_local_media(&ap, cp_opt, &mt).map(|(port, audio_uri, cover_uri)| {
            serde_json::json!({
                "port": port,
                "audioPath": audio_uri,
                "coverPath": cover_uri.unwrap_or_default()
            })
            .to_string()
        });
        to_optional_jstring(env, res)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaCastTrack(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
    media_url: JString,
    cover_url: JString,
    title: JString,
    artist: JString,
    album: JString,
    duration_seconds: jlong,
    mime_type: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ctrl = get_string(&mut env, &av_transport_url);
        let media = get_string(&mut env, &media_url);
        let cover = get_string(&mut env, &cover_url);
        let t = get_string(&mut env, &title);
        let a = get_string(&mut env, &artist);
        let al = get_string(&mut env, &album);
        let mt = get_string(&mut env, &mime_type);
        dlna::cast_track(&ctrl, &media, &cover, &t, &a, &al, duration_seconds, &mt)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaPlay(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ctrl = get_string(&mut env, &av_transport_url);
        dlna::play(&ctrl)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaPause(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ctrl = get_string(&mut env, &av_transport_url);
        dlna::pause(&ctrl)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaStop(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ctrl = get_string(&mut env, &av_transport_url);
        dlna::stop(&ctrl)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaSeek(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
    position_seconds: jlong,
) -> jboolean {
    let ok = std::panic::catch_unwind(AssertUnwindSafe(|| {
        let ctrl = get_string(&mut env, &av_transport_url);
        dlna::seek(&ctrl, position_seconds)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDlnaGetPositionInfoJson(
    mut env: JNIEnv,
    _class: JClass,
    av_transport_url: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let ctrl = get_string(env, &av_transport_url);
        let res = dlna::get_position_info(&ctrl)
            .and_then(|info| serde_json::to_string(&info).ok());
        to_optional_jstring(env, res)
    })
}

// --- Voice Assistant Command NLU ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeParseVoiceCommandJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_query: JString,
    media_focus: JString,
    extra_artist: JString,
    extra_title: JString,
    extra_playlist: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let q = get_string(env, &raw_query);
        let mf = get_string(env, &media_focus);
        let ea = get_string(env, &extra_artist);
        let et = get_string(env, &extra_title);
        let ep = get_string(env, &extra_playlist);

        let cmd = voice_command::parse_voice_command(
            &q,
            if mf.trim().is_empty() { None } else { Some(mf.as_str()) },
            if ea.trim().is_empty() { None } else { Some(ea.as_str()) },
            if et.trim().is_empty() { None } else { Some(et.as_str()) },
            if ep.trim().is_empty() { None } else { Some(ep.as_str()) },
        );
        let json = serde_json::to_string(&cmd).unwrap_or_default();
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeMatchLocalLibraryJson(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    playlists_json: JString,
    tracks_json: JString,
    top_k: jint,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let q = get_string(env, &query);
        let pl_str = get_string(env, &playlists_json);
        let tr_str = get_string(env, &tracks_json);
        let playlists: Vec<assistant_matcher::LocalPlaylistInput> =
            serde_json::from_str(&pl_str).unwrap_or_default();
        let tracks: Vec<assistant_matcher::LocalTrackInput> =
            serde_json::from_str(&tr_str).unwrap_or_default();
        let report =
            assistant_matcher::match_local_library(&q, &playlists, &tracks, top_k.max(1) as usize);
        let json = serde_json::to_string(&report).unwrap_or_else(|_| "{}".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeCompareRequestedSongsJson(
    mut env: JNIEnv,
    _class: JClass,
    requested_queries_json: JString,
    tracks_json: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let req_str = get_string(env, &requested_queries_json);
        let tr_str = get_string(env, &tracks_json);
        let requested: Vec<String> = serde_json::from_str(&req_str).unwrap_or_default();
        let tracks: Vec<assistant_matcher::LocalTrackInput> =
            serde_json::from_str(&tr_str).unwrap_or_default();
        let report = assistant_matcher::compare_requested_songs(&requested, &tracks);
        let json = serde_json::to_string(&report).unwrap_or_else(|_| "{}".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeDetectWakeWordJson(
    mut env: JNIEnv,
    _class: JClass,
    transcript: JString,
    custom_wake_word: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let tr = get_string(env, &transcript);
        let ww = get_string(env, &custom_wake_word);
        let res = assistant_matcher::detect_wake_word(&tr, &ww);
        let json = serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string());
        to_jstring(env, &json)
    })
}

// --- Personal Voice Match Enrollment & Banded DTW Wake-Word Engine ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeExtractVoiceSampleJson(
    mut env: JNIEnv,
    _class: JClass,
    pcm16: JShortArray,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let len = env.get_array_length(&pcm16).unwrap_or(0) as usize;
        let mut buf = vec![0_i16; len];
        if len > 0 && env.get_short_array_region(&pcm16, 0, &mut buf).is_err() {
            return to_jstring(env, r#"{"accepted":false,"reason":"Error leyendo audio"}"#);
        }
        let res = voice_match::extract_enrollment_sample(&buf);
        let json = serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeBuildVoiceProfileJson(
    mut env: JNIEnv,
    _class: JClass,
    wake_word: JString,
    templates_json: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let ww = get_string(env, &wake_word);
        let t_str = get_string(env, &templates_json);
        let templates: Vec<voice_match::VoiceTemplate> =
            serde_json::from_str(&t_str).unwrap_or_default();
        let res = voice_match::build_voice_profile(&ww, templates)
            .and_then(|p| serde_json::to_string(&p).ok());
        to_optional_jstring(env, res)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeMatchLiveVoiceJson(
    mut env: JNIEnv,
    _class: JClass,
    pcm16: JShortArray,
    profile_json: JString,
    sensitivity_offset: jfloat,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let len = env.get_array_length(&pcm16).unwrap_or(0) as usize;
        let mut buf = vec![0_i16; len];
        if len > 0 && env.get_short_array_region(&pcm16, 0, &mut buf).is_err() {
            return to_jstring(env, r#"{"matched":false,"bestSimilarity":0.0}"#);
        }
        let p_str = get_string(env, &profile_json);
        let profile: voice_match::VoiceMatchProfile = match serde_json::from_str(&p_str) {
            Ok(p) => p,
            Err(_) => return to_jstring(env, r#"{"matched":false,"bestSimilarity":0.0}"#),
        };
        let score = voice_match::match_live_audio(&buf, &profile, sensitivity_offset);
        let json = serde_json::to_string(&score).unwrap_or_else(|_| "{}".to_string());
        to_jstring(env, &json)
    })
}

// --- Public Track Popularity & Valuation Ranking (Deezer Rank + ListenBrainz) ---

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeRankArtistTopTracksJson(
    mut env: JNIEnv,
    _class: JClass,
    raw_artist: JString,
    downloaded_json: JString,
    limit: jint,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let artist = get_string(env, &raw_artist);
        let dl_str = get_string(env, &downloaded_json);
        let downloaded: Vec<TrackDto> = serde_json::from_str(&dl_str).unwrap_or_default();
        let ranked =
            track_ranking::rank_artist_top_tracks(&artist, &downloaded, limit.max(1) as usize);
        let json = serde_json::to_string(&ranked).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_pego_music_core_nativebridge_PegoRustCore_nativeRankPlaylistTracksJson(
    mut env: JNIEnv,
    _class: JClass,
    tracks_json: JString,
) -> jstring {
    safe_jstring(&mut env, |env| {
        let tr_str = get_string(env, &tracks_json);
        let tracks: Vec<TrackDto> = serde_json::from_str(&tr_str).unwrap_or_default();
        let ranked = track_ranking::rank_tracks_by_public_score(&tracks);
        let json = serde_json::to_string(&ranked).unwrap_or_else(|_| "[]".to_string());
        to_jstring(env, &json)
    })
}
