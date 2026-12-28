<p align="center">
  <img src="app/src/main/res/drawable-nodpi/ic_launcher_logo.png" width="112" alt="PEGO Logo" />
</p>

<h1 align="center">PEGO</h1>

<p align="center">
  <strong>Open-source Android Music Player powered by a Native Rust Core, Personal Voice Match & Embedded LLM MCP Agent</strong><br/>
  Reproductor musical open-source para Android con núcleo nativo en Rust, Voice Match personal, Agente IA MCP y transmisión DLNA.
</p>

<p align="center">
  <a href="https://github.com/JsGuaman/PEGO/releases/latest">
    <img src="https://img.shields.io/github/v/release/JsGuaman/PEGO?label=Descargar%20APK&color=1DB954&style=for-the-badge" alt="Latest Release" />
  </a>
  <a href="https://github.com/JsGuaman/PEGO/releases">
    <img src="https://img.shields.io/github/downloads/JsGuaman/PEGO/total?label=Descargas&color=222222&style=for-the-badge" alt="Downloads" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge" alt="GPL-3.0" />
  </a>
  <a href="https://ko-fi.com/jsguaman">
    <img src="https://img.shields.io/badge/Ko--fi-Apoyar%20PEGO-FF5E5B?logo=ko-fi&logoColor=white&style=for-the-badge" alt="Ko-fi" />
  </a>
</p>

---

## Descarga e instalación / Download

1. **Descarga directa (APK firmado):** ve a [**GitHub Releases (última versión)**](https://github.com/JsGuaman/PEGO/releases/latest) y descarga `PEGO-v1.0.0.apk`.
   - PEGO incluye **comprobador de actualizaciones integrado** para avisarte y actualizar con 1 toque cuando salga una nueva versión.
2. **Actualizaciones automáticas con Obtainium (Recomendado):**
   - Instala [Obtainium](https://github.com/ImranR98/Obtainium) y agrega esta URL:
     ```text
     https://github.com/JsGuaman/PEGO
     ```

---

## Qué hace único a PEGO / Key Features

- **Núcleo Nativo en Rust (`pego-core`, 16 KB page-aligned):**
  - Etiquetado de audio puro en Rust (`lofty` para M4A/MP3/FLAC/OGG), validación de calidad de portadas HD por **PSNR >= 20 dB**, enriquecimiento paralelo (iTunes / Deezer / MusicBrainz), motor de búsqueda difusa/fonética y servidor HTTP Range 206.
- **Asistente de Voz `"Oye PEGO"` con Voice Match + Agente MCP:**
  - **Voice Match personal 100% offline en Rust (MFCC + ΔMFCC + DTW):** entrena tu propia voz con 3 muestras diciendo *"Oye PEGO"* (corre en un proceso Android aislado `:oye_pego`, independiente del reproductor).
  - **Servidor MCP embebido (17 herramientas):** conecta tu propia API Key de **Google AI Studio (Gemini)**, **Ollama / LM Studio** (incluso vía Tailscale) o cualquier API compatible con OpenAI para ejecutar órdenes complejas multipaso (*"busca las 5 mejor valoradas de Daft Punk, compara con mis descargas, crea una playlist y ponla en aleatorio"*).
  - **4 modos seleccionables:** `LLM MCP (Control Total IA)`, `Híbrido Inteligente (Rust + MCP)`, `Solo preguntas IA + Órdenes Rust`, y `Solo Rust 100% Offline`.
  - Compatible con **Asistente Digital de Android (`ACTION_ASSIST`)** y mosaico en Ajustes Rápidos.
- **Ranking Público de Valoración (Deezer + ListenBrainz):**
  - Al entrar en cualquier artista ves primero **"Más valoradas por el público"** con insignia de puntaje y escuchas globales.
  - Ordena cualquier playlist o artista por valoración pública con un comando de voz.
- **Transmisión DLNA / UPnP y Bluetooth / Alexa:**
  - Descubrimiento SSDP y control SOAP AVTransport escritos en Rust puro + selector rápido de salidas Bluetooth/Alexa.
- **Experiencia Spotify-grade sin anuncios ni rastreo:**
  - Reproducción en segundo plano (`MediaLibraryService`), cola visible y sincronizada con notificaciones/pantalla de bloqueo, gestos de deslizamiento horizontal en reproductor mini y completo, modo aleatorio sobre toda la lista, letras sincronizadas (**LRCLIB**), editor de portadas HD y recortador de audio nativo (`Media3 Transformer`).

---

## Stack Técnico

| Capa | Tecnología |
|---|---|
| **Core Nativo** | **Rust** (`pego-core` → `libpego_core.so` para `arm64-v8a`, `armeabi-v7a`, `x86_64`), `lofty`, `ureq`, `image`, `serde`, `regex` |
| **UI & App** | Kotlin, Jetpack Compose, Material 3, Coil (`RGB_565`) |
| **Audio & Media** | Jetpack Media3 (`ExoPlayer`, `MediaLibraryService`, `Transformer`, `OkHttpDataSource`, `SimpleCache`) |
| **IA & Voz** | Embedded MCP Server (17 tools), OpenAI-compatible LLM Client (Gemini / Ollama / Groq), Rust MFCC+DTW Voice Match |
| **Datos** | Room, WorkManager, Coroutines & Flow |

---

## Compilación desde el código fuente / Build from Source

Requisitos: **Rust** (targets `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`), **Android NDK r27+**, **JDK 17+** y **Android SDK (`compileSdk = 36`, `minSdk = 24`)**.

```powershell
# 1. Ejecutar pruebas unitarias de Rust y compilar librerías nativas para Android
cd pego-core; cargo test; cargo build --release; cd ..
.\scripts\build-rust-android.ps1

# 2. Ejecutar pruebas JVM+JNI y compilar APK
.\gradlew.bat testDebugUnitTest assembleDebug
```

Para generar APK `release` firmado, define `PEGO_KEYSTORE_PATH`, `PEGO_KEYSTORE_PASS`, `PEGO_KEY_ALIAS` y `PEGO_KEY_PASS`:

```powershell
.\gradlew.bat assembleRelease
```

---

## Apoyar el proyecto / Support

Si PEGO te resulta útil y quieres impulsar nuevas funciones:

[![Ko-fi](https://img.shields.io/badge/Ko--fi-Apoyar%20a%20PEGO-FF5E5B?logo=ko-fi&logoColor=white&style=for-the-badge)](https://ko-fi.com/jsguaman)

## Licencia y Aviso

Licenciado bajo **GNU General Public License v3.0 (GPL-3.0)** — consulta [LICENSE](LICENSE).

PEGO es un reproductor y gestor de audio open-source. No aloja ni distribuye contenido protegido por derechos de autor; cada usuario es responsable del uso de la aplicación y del cumplimiento de los términos de servicio aplicables.
