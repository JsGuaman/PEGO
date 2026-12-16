use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{Ipv4Addr, SocketAddrV4, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DlnaDevice {
    pub id: String,
    pub name: String,
    pub manufacturer: String,
    pub model: String,
    pub location: String,
    pub av_transport_url: String,
    pub rendering_control_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct DlnaPositionInfo {
    pub position_seconds: i64,
    pub duration_seconds: i64,
}

#[derive(Debug, Clone, Default)]
struct HostedMedia {
    audio_path: Option<PathBuf>,
    audio_mime: String,
    cover_path: Option<PathBuf>,
    token: u64,
}

struct MediaServerState {
    port: u16,
    hosted: Mutex<HostedMedia>,
    counter: AtomicU64,
}

fn server_state() -> Option<&'static MediaServerState> {
    static STATE: OnceLock<Option<MediaServerState>> = OnceLock::new();
    STATE
        .get_or_init(|| {
            let listener = TcpListener::bind("0.0.0.0:0").ok()?;
            let port = listener.local_addr().ok()?.port();
            let state = MediaServerState {
                port,
                hosted: Mutex::new(HostedMedia::default()),
                counter: AtomicU64::new(1),
            };
            // Spawn detached server thread using a leaked reference via global lookup once initialized
            std::thread::spawn(move || {
                for stream in listener.incoming().flatten() {
                    std::thread::spawn(move || {
                        let _ = handle_http_client(stream);
                    });
                }
            });
            Some(state)
        })
        .as_ref()
}

/// Ensures the embedded Rust HTTP media server is listening and registers local audio + optional cover.
/// Returns `(port, audio_path_suffix, cover_path_suffix)`.
pub fn host_local_media(
    audio_path: &str,
    cover_path: Option<&str>,
    mime_type: &str,
) -> Option<(u16, String, Option<String>)> {
    let state = server_state()?;
    let audio_buf = PathBuf::from(audio_path);
    if !audio_buf.exists() {
        return None;
    }
    let cover_buf = cover_path
        .filter(|p| !p.trim().is_empty())
        .map(PathBuf::from)
        .filter(|p| p.exists());

    let token = state.counter.fetch_add(1, Ordering::SeqCst);
    let ext = audio_buf
        .extension()
        .and_then(|e| e.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("m4a")
        .to_string();
    let mime = if mime_type.trim().is_empty() {
        "audio/mp4"
    } else {
        mime_type
    };

    if let Ok(mut guard) = state.hosted.lock() {
        guard.audio_path = Some(audio_buf);
        guard.audio_mime = mime.to_string();
        guard.cover_path = cover_buf.clone();
        guard.token = token;
    }

    let audio_uri_path = format!("/track/{token}.{ext}");
    let cover_uri_path = cover_buf.map(|_| format!("/cover/{token}.jpg"));
    Some((state.port, audio_uri_path, cover_uri_path))
}

fn handle_http_client(mut stream: TcpStream) -> std::io::Result<()> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(15)));

    let mut reader = BufReader::new(stream.try_clone()?);
    let mut request_line = String::new();
    if reader.read_line(&mut request_line)? == 0 {
        return Ok(());
    }

    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("/");

    let mut range_header: Option<String> = None;
    loop {
        let mut line = String::new();
        let n = reader.read_line(&mut line)?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        let lower = line.to_ascii_lowercase();
        if let Some(rest) = lower.strip_prefix("range:") {
            range_header = Some(rest.trim().to_string());
        }
    }

    let state = match server_state() {
        Some(s) => s,
        None => return Ok(()),
    };
    let hosted = match state.hosted.lock() {
        Ok(g) => g.clone(),
        Err(_) => return Ok(()),
    };

    let (file_path, content_type) = if path.starts_with("/track/") {
        match hosted.audio_path {
            Some(p) => (p, hosted.audio_mime),
            None => {
                stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
                return Ok(());
            }
        }
    } else if path.starts_with("/cover/") {
        match hosted.cover_path {
            Some(p) => (p, "image/jpeg".to_string()),
            None => {
                stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
                return Ok(());
            }
        }
    } else {
        stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
        return Ok(());
    };

    let mut file = match File::open(&file_path) {
        Ok(f) => f,
        Err(_) => {
            stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
            return Ok(());
        }
    };
    let total_len = file.metadata()?.len();
    if total_len == 0 {
        stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
        return Ok(());
    }

    let dlna_headers = concat!(
        "Accept-Ranges: bytes\r\n",
        "transferMode.dlna.org: Streaming\r\n",
        "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n",
        "Access-Control-Allow-Origin: *\r\n",
        "Connection: close\r\n"
    );

    let (status_line, start, end) = if let Some(ref rh) = range_header {
        if let Some((s, e)) = parse_byte_range(rh, total_len) {
            ("HTTP/1.1 206 Partial Content", s, e)
        } else {
            let resp = format!(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total_len}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            );
            stream.write_all(resp.as_bytes())?;
            return Ok(());
        }
    } else {
        ("HTTP/1.1 200 OK", 0, total_len - 1)
    };

    let content_length = end - start + 1;
    let mut headers = format!(
        "{status_line}\r\nContent-Type: {content_type}\r\nContent-Length: {content_length}\r\n"
    );
    if status_line.contains("206") {
        headers.push_str(&format!("Content-Range: bytes {start}-{end}/{total_len}\r\n"));
    }
    headers.push_str(dlna_headers);
    headers.push_str("\r\n");
    stream.write_all(headers.as_bytes())?;

    if method.eq_ignore_ascii_case("HEAD") {
        return Ok(());
    }

    file.seek(SeekFrom::Start(start))?;
    let mut remaining = content_length;
    let mut buf = [0u8; 32 * 1024];
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        let n = file.read(&mut buf[..to_read])?;
        if n == 0 {
            break;
        }
        stream.write_all(&buf[..n])?;
        remaining -= n as u64;
    }
    Ok(())
}

fn parse_byte_range(header: &str, total_len: u64) -> Option<(u64, u64)> {
    let spec = header.trim().strip_prefix("bytes=")?;
    let first_range = spec.split(',').next()?.trim();
    let (start_str, end_str) = first_range.split_once('-')?;
    if start_str.is_empty() {
        let suffix: u64 = end_str.trim().parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = total_len.saturating_sub(suffix);
        Some((start, total_len - 1))
    } else {
        let start: u64 = start_str.trim().parse().ok()?;
        if start >= total_len {
            return None;
        }
        let end = if end_str.trim().is_empty() {
            total_len - 1
        } else {
            end_str.trim().parse::<u64>().ok()?.min(total_len - 1)
        };
        if start > end {
            return None;
        }
        Some((start, end))
    }
}

/// Discovers UPnP/DLNA MediaRenderer devices on the local Wi-Fi network via SSDP multicast.
pub fn discover_renderers(timeout_ms: u64) -> Vec<DlnaDevice> {
    let socket = match UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 0)) {
        Ok(s) => s,
        Err(_) => return Vec::new(),
    };
    let _ = socket.set_read_timeout(Some(Duration::from_millis(250)));
    let _ = socket.set_multicast_ttl_v4(4);

    let multicast_addr = SocketAddrV4::new(Ipv4Addr::new(239, 255, 255, 250), 1900);
    let search_targets = [
        "urn:schemas-upnp-org:service:AVTransport:1",
        "urn:schemas-upnp-org:device:MediaRenderer:1",
    ];

    for st in search_targets {
        let payload = format!(
            "M-SEARCH * HTTP/1.1\r\n\
             HOST: 239.255.255.250:1900\r\n\
             MAN: \"ssdp:discover\"\r\n\
             MX: 2\r\n\
             ST: {st}\r\n\
             USER-AGENT: PEGO/0.3.1 UPnP/1.1\r\n\r\n"
        );
        let _ = socket.send_to(payload.as_bytes(), multicast_addr);
    }

    let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(600, 6000));
    let mut locations = HashSet::new();
    let mut buf = [0u8; 4096];

    while Instant::now() < deadline {
        match socket.recv_from(&mut buf) {
            Ok((n, _)) => {
                if let Ok(text) = std::str::from_utf8(&buf[..n]) {
                    if let Some(loc) = extract_ssdp_location(text) {
                        locations.insert(loc);
                    }
                }
            }
            Err(_) => continue,
        }
    }

    let loc_list: Vec<String> = locations.into_iter().collect();
    let mut devices: Vec<DlnaDevice> = std::thread::scope(|s| {
        let handles: Vec<_> = loc_list
            .iter()
            .map(|loc| s.spawn(move || fetch_and_parse_device(loc)))
            .collect();
        handles
            .into_iter()
            .filter_map(|h| h.join().ok().flatten())
            .collect()
    });

    // Deduplicate by av_transport_url and sort alphabetically
    let mut seen_ctrl = HashSet::new();
    devices.retain(|d| seen_ctrl.insert(d.av_transport_url.clone()));
    devices.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    devices
}

fn extract_ssdp_location(response: &str) -> Option<String> {
    for line in response.lines() {
        let trimmed = line.trim();
        if trimmed.len() > 9 && trimmed[..9].eq_ignore_ascii_case("location:") {
            let val = trimmed[9..].trim();
            if val.starts_with("http://") || val.starts_with("https://") {
                return Some(val.to_string());
            }
        }
    }
    None
}

fn soap_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(3))
        .timeout_read(Duration::from_secs(6))
        .user_agent("PEGO/0.3.1 UPnP/1.1")
        .build()
}

fn fetch_and_parse_device(location: &str) -> Option<DlnaDevice> {
    let xml = soap_agent().get(location).call().ok()?.into_string().ok()?;
    parse_device_description_xml(location, &xml)
}

pub fn parse_device_description_xml(location: &str, xml: &str) -> Option<DlnaDevice> {
    let base_url = Url::parse(location).ok()?;

    let av_ctrl = find_service_control_url(xml, "AVTransport")?;
    let av_transport_url = resolve_upnp_url(&base_url, &av_ctrl)?;
    let rendering_control_url = find_service_control_url(xml, "RenderingControl")
        .and_then(|c| resolve_upnp_url(&base_url, &c))
        .unwrap_or_default();

    let name = extract_xml_tag(xml, "friendlyName")
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| base_url.host_str().unwrap_or("Dispositivo DLNA").to_string());
    let manufacturer = extract_xml_tag(xml, "manufacturer").unwrap_or_default();
    let model = extract_xml_tag(xml, "modelName").unwrap_or_default();
    let id = extract_xml_tag(xml, "UDN")
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| av_transport_url.clone());

    Some(DlnaDevice {
        id,
        name: decode_xml_entities(&name),
        manufacturer: decode_xml_entities(&manufacturer),
        model: decode_xml_entities(&model),
        location: location.to_string(),
        av_transport_url,
        rendering_control_url,
    })
}

fn resolve_upnp_url(base: &Url, raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return Some(trimmed.to_string());
    }
    base.join(trimmed).ok().map(|u| u.to_string())
}

fn find_service_control_url(xml: &str, service_keyword: &str) -> Option<String> {
    let mut rest = xml;
    while let Some(start) = find_tag_open(rest, "service") {
        let after_start = &rest[start..];
        let end = find_tag_close(after_start, "service")?;
        let block = &after_start[..end];
        if let Some(st) = extract_xml_tag(block, "serviceType") {
            if st.contains(service_keyword) {
                if let Some(ctrl) = extract_xml_tag(block, "controlURL") {
                    if !ctrl.trim().is_empty() {
                        return Some(ctrl.trim().to_string());
                    }
                }
            }
        }
        rest = &after_start[end..];
    }
    None
}

fn find_tag_open(xml: &str, tag: &str) -> Option<usize> {
    let lower = xml.to_ascii_lowercase();
    let needle_a = format!("<{}", tag.to_ascii_lowercase());
    let mut offset = 0;
    while let Some(idx) = lower[offset..].find(&needle_a) {
        let abs = offset + idx;
        let next_ch = lower.as_bytes().get(abs + needle_a.len()).copied();
        if matches!(next_ch, Some(b'>') | Some(b' ') | Some(b'\t') | Some(b'\r') | Some(b'\n')) {
            return Some(abs);
        }
        offset = abs + needle_a.len();
    }
    None
}

fn find_tag_close(xml: &str, tag: &str) -> Option<usize> {
    let lower = xml.to_ascii_lowercase();
    let needle = format!("</{}>", tag.to_ascii_lowercase());
    lower.find(&needle).map(|i| i + needle.len())
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open_pos = find_tag_open(xml, tag)?;
    let after_open = &xml[open_pos..];
    let gt = after_open.find('>')?;
    let content_start = &after_open[gt + 1..];
    let lower = content_start.to_ascii_lowercase();
    let close_needle = format!("</{}>", tag.to_ascii_lowercase());
    let close_pos = lower.find(&close_needle)?;
    Some(content_start[..close_pos].trim().to_string())
}

fn escape_xml(input: &str) -> String {
    input
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn decode_xml_entities(input: &str) -> String {
    input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
}

fn format_dlna_duration(seconds: i64) -> String {
    let s = seconds.max(0);
    let h = s / 3600;
    let m = (s % 3600) / 60;
    let sec = s % 60;
    format!("{h:02}:{m:02}:{sec:02}")
}

fn parse_dlna_duration(raw: &str) -> i64 {
    let clean = raw.split('.').next().unwrap_or(raw).trim();
    let parts: Vec<&str> = clean.split(':').collect();
    if parts.len() != 3 {
        return 0;
    }
    let h = parts[0].parse::<i64>().unwrap_or(0);
    let m = parts[1].parse::<i64>().unwrap_or(0);
    let s = parts[2].parse::<i64>().unwrap_or(0);
    (h * 3600 + m * 60 + s).max(0)
}

fn send_soap_action(control_url: &str, service_urn: &str, action: &str, body_inner: &str) -> Option<String> {
    let envelope = format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
         <s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
         s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">\
         <s:Body><u:{action} xmlns:u=\"{service_urn}\">{body_inner}</u:{action}></s:Body>\
         </s:Envelope>"
    );
    let soap_action = format!("\"{service_urn}#{action}\"");
    let resp = soap_agent()
        .post(control_url)
        .set("Content-Type", "text/xml; charset=\"utf-8\"")
        .set("SOAPACTION", &soap_action)
        .send_string(&envelope)
        .ok()?;
    if resp.status() >= 200 && resp.status() < 300 {
        Some(resp.into_string().unwrap_or_default())
    } else {
        None
    }
}

pub fn cast_track(
    av_transport_url: &str,
    media_url: &str,
    cover_url: &str,
    title: &str,
    artist: &str,
    album: &str,
    duration_seconds: i64,
    mime_type: &str,
) -> bool {
    const URN: &str = "urn:schemas-upnp-org:service:AVTransport:1";
    let mime = if mime_type.trim().is_empty() {
        "audio/mp4"
    } else {
        mime_type
    };
    let dur_attr = if duration_seconds > 0 {
        format!(" duration=\"{}\"", format_dlna_duration(duration_seconds))
    } else {
        String::new()
    };
    let art_tag = if !cover_url.trim().is_empty() {
        format!(
            "<upnp:albumArtURI>{}</upnp:albumArtURI>",
            escape_xml(cover_url)
        )
    } else {
        String::new()
    };

    let didl = format!(
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" \
         xmlns:dc=\"http://purl.org/dc/elements/1.1/\" \
         xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">\
         <item id=\"0\" parentID=\"-1\" restricted=\"1\">\
         <dc:title>{}</dc:title>\
         <upnp:artist>{}</upnp:artist>\
         <upnp:album>{}</upnp:album>\
         {art_tag}\
         <upnp:class>object.item.audioItem.musicTrack</upnp:class>\
         <res protocolInfo=\"http-get:*:{mime}:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\"{dur_attr}>{}</res>\
         </item></DIDL-Lite>",
        escape_xml(title),
        escape_xml(artist),
        escape_xml(album),
        escape_xml(media_url),
    );

    // Stop previous track best-effort before loading new URI
    let _ = stop(av_transport_url);

    let set_body = format!(
        "<InstanceID>0</InstanceID>\
         <CurrentURI>{}</CurrentURI>\
         <CurrentURIMetaData>{}</CurrentURIMetaData>",
        escape_xml(media_url),
        escape_xml(&didl)
    );

    if send_soap_action(av_transport_url, URN, "SetAVTransportURI", &set_body).is_none() {
        return false;
    }

    play(av_transport_url)
}

pub fn play(av_transport_url: &str) -> bool {
    send_soap_action(
        av_transport_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "Play",
        "<InstanceID>0</InstanceID><Speed>1</Speed>",
    )
    .is_some()
}

pub fn pause(av_transport_url: &str) -> bool {
    send_soap_action(
        av_transport_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "Pause",
        "<InstanceID>0</InstanceID>",
    )
    .is_some()
}

pub fn stop(av_transport_url: &str) -> bool {
    send_soap_action(
        av_transport_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "Stop",
        "<InstanceID>0</InstanceID>",
    )
    .is_some()
}

pub fn seek(av_transport_url: &str, position_seconds: i64) -> bool {
    let target = format_dlna_duration(position_seconds);
    let body = format!(
        "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>{target}</Target>"
    );
    send_soap_action(
        av_transport_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "Seek",
        &body,
    )
    .is_some()
}

pub fn set_volume(rendering_control_url: &str, volume_0_to_100: i32) -> bool {
    if rendering_control_url.trim().is_empty() {
        return false;
    }
    let vol = volume_0_to_100.clamp(0, 100);
    let body = format!(
        "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>{vol}</DesiredVolume>"
    );
    send_soap_action(
        rendering_control_url,
        "urn:schemas-upnp-org:service:RenderingControl:1",
        "SetVolume",
        &body,
    )
    .is_some()
}

pub fn get_position_info(av_transport_url: &str) -> Option<DlnaPositionInfo> {
    let xml = send_soap_action(
        av_transport_url,
        "urn:schemas-upnp-org:service:AVTransport:1",
        "GetPositionInfo",
        "<InstanceID>0</InstanceID>",
    )?;
    let pos = extract_xml_tag(&xml, "RelTime")
        .map(|s| parse_dlna_duration(&s))
        .unwrap_or(0);
    let dur = extract_xml_tag(&xml, "TrackDuration")
        .map(|s| parse_dlna_duration(&s))
        .unwrap_or(0);
    Some(DlnaPositionInfo {
        position_seconds: pos,
        duration_seconds: dur,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_upnp_renderer_description_xml() {
        let xml = r#"
        <root>
          <device>
            <friendlyName>Sala Samsung TV &amp; Bar</friendlyName>
            <manufacturer>Samsung</manufacturer>
            <modelName>QLED55</modelName>
            <UDN>uuid:1234-abcd</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/upnp/control/AVTransport1</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>upnp/control/RenderingControl1</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
        "#;
        let dev = parse_device_description_xml("http://192.168.1.50:9197/dmr", xml).unwrap();
        assert_eq!(dev.name, "Sala Samsung TV & Bar");
        assert_eq!(dev.id, "uuid:1234-abcd");
        assert_eq!(
            dev.av_transport_url,
            "http://192.168.1.50:9197/upnp/control/AVTransport1"
        );
        assert_eq!(
            dev.rendering_control_url,
            "http://192.168.1.50:9197/upnp/control/RenderingControl1"
        );
    }

    #[test]
    fn formats_and_parses_dlna_time() {
        assert_eq!(format_dlna_duration(0), "00:00:00");
        assert_eq!(format_dlna_duration(215), "00:03:35");
        assert_eq!(format_dlna_duration(3661), "01:01:01");
        assert_eq!(parse_dlna_duration("00:03:35"), 215);
        assert_eq!(parse_dlna_duration("01:01:01.500"), 3661);
    }

    #[test]
    fn serves_local_audio_with_http_range_206() {
        let tmp = std::env::temp_dir().join("pego_dlna_range_test.m4a");
        std::fs::write(&tmp, b"0123456789ABCDEF").unwrap();
        let (port, path, _) = host_local_media(tmp.to_str().unwrap(), None, "audio/mp4").unwrap();

        let url = format!("http://127.0.0.1:{port}{path}");
        let resp = ureq::get(&url).set("Range", "bytes=2-7").call().unwrap();
        assert_eq!(resp.status(), 206);
        assert_eq!(resp.header("Content-Range"), Some("bytes 2-7/16"));
        assert_eq!(resp.into_string().unwrap(), "234567");

        let head = ureq::head(&url).call().unwrap();
        assert_eq!(head.status(), 200);
        assert_eq!(head.header("Content-Length"), Some("16"));

        let _ = std::fs::remove_file(&tmp);
    }
}
