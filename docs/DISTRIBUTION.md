# Guía de Distribución y Promoción de PEGO (Fuera de Google Play)

Todo lo técnico ya quedó automatizado en este repositorio:
- ✅ **Actualizador integrado en PEGO** (`AppUpdateManager.kt`) conectado a tus GitHub Releases.
- ✅ **Metadatos Fastlane bilingües** (`fastlane/metadata/android/es-ES/` y `en-US/`) listos para ser leídos automáticamente por **IzzyOnDroid** y **F-Droid**.
- ✅ **README optimizado + Topics SEO de GitHub + Release oficial `v1.0.0` con APK firmado**.

Aquí tienes los **3 pasos manuales rápidos** (toman ~10 minutos en total) para darle máxima visibilidad en la comunidad Android Open Source:

---

## Paso 1: Enviar PEGO a **IzzyOnDroid** (La tienda FOSS más rápida y popular junto a F-Droid)

IzzyOnDroid publica apps directamente tomando tu APK firmado desde **GitHub Releases** + tus metadatos de `fastlane/metadata/android/` (suele aprobarse en pocos días, mucho más rápido que F-Droid oficial).

1. Abre: **https://gitlab.com/IzzyOnDroid/repo/-/issues/new** (inicia sesión con GitLab o cuenta de GitHub).
2. Título del issue:
   ```text
   [App Request] PEGO - Rust-powered Music Player with Voice Match & MCP AI Agent
   ```
3. Copia y pega este cuerpo:
   ```markdown
   - **App Name:** PEGO
   - **Package ID:** `com.pego.music`
   - **License:** GPL-3.0-only
   - **Source Code:** https://github.com/JsGuaman/PEGO
   - **Releases / Signed APKs:** https://github.com/JsGuaman/PEGO/releases
   - **Fastlane Metadata:** Yes (`fastlane/metadata/android/en-US` and `es-ES` already included in repo)
   - **Anti-Features:** NonFreeNet (optional user-configured LLM API / YouTube extraction; works 100% offline for local library & Rust Voice Match)
   - **Description:** Open-source Android music player with a native Rust core (`pego-core`), 3-sample personal Voice Match wake-word engine in an isolated process, embedded 17-tool MCP AI agent (BYOK Gemini/Ollama), public track valuation rankings (Deezer + ListenBrainz), pure-Rust DLNA/UPnP casting, synced lyrics (LRCLIB), HD PSNR cover editor, and Media3 audio trimmer.
   ```

---

## Paso 2: Compartir en **Reddit** (Mayor fuente de usuarios y estrellas en GitHub)

Publica en **`r/fossdroid`** y **`r/androidapps`** (en inglés tiene 10x más alcance):

**Título sugerido:**
> `[DEV] PEGO v1.0.0 – Open-source Android music player with a native Rust core, offline Voice Match ("Oye PEGO"), embedded 17-tool MCP AI agent & DLNA casting (GPL-3.0)`

**Texto listo para pegar:**
> Hi everyone! I built **PEGO**, an open-source (GPL-3.0) ad-free music player for Android powered by **Jetpack Compose + Media3 + a native Rust core (`pego-core`)**.
>
> **What makes it different:**
> - **Native Rust core (`libpego_core.so`, 16 KB aligned):** audio tagging (`lofty`), PSNR HD cover art validation, Spanish/English phonetic matching, public track ranking, and pure-Rust DLNA/UPnP casting.
> - **"Oye PEGO" Personal Voice Match:** enroll 3 samples of your own voice (100% offline Rust MFCC+DTW running in an isolated `:oye_pego` process, zero bloat).
> - **Embedded 17-Tool MCP Agent (BYOK):** connect your own Google Gemini API key, local Ollama/LM Studio (works great over Tailscale!), or any OpenAI-compatible endpoint to run complex multi-step music commands, or switch to *Rust-only offline mode*.
> - **Public Track Ratings:** ranks artist top tracks and local playlists combining Deezer rank + ListenBrainz global listens.
> - **Built-in GitHub Releases updater + Obtainium support.**
>
> **GitHub & APK:** https://github.com/JsGuaman/PEGO
> **Latest Release:** https://github.com/JsGuaman/PEGO/releases/latest
>
> Feedback, bug reports, and feature ideas are super welcome!

---

## Paso 3: Listados y directorios gratuitos (Opcional, +visibilidad SEO)

- **Obtainium Crowd-Sourced App Configs:** agrega PEGO en `https://apps.obtainium.im` (botón *Add App* con `https://github.com/JsGuaman/PEGO`) para que cualquier usuario de Obtainium lo encuentre buscando "PEGO".
- **OpenAPK / AlternativeTo:** crea la ficha gratuita en `https://alternativeto.net` como alternativa open-source a Spotify / YouTube Music / Poweramp.
- **Comunidades en español (Telegram / X / TikTok dev):** un video corto de 30 segundos diciendo *"Oye PEGO, busca las 5 mejores canciones de Daft Punk, compara con mis descargas y ponlas en aleatorio"* genera muchísimo interés orgánico porque casi ninguna app móvil tiene un agente MCP local por voz.
