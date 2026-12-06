# CineMac AI Studio — Java 17 Web Studio (v2.0)

[🇻🇳 Tiếng Việt](README.md) · [🇬🇧 English](README_EN.md)

A **Java 17 + Spring Boot 3.2.5** web application combining **CineMac AI Studio**'s automated dubbing/post-production pipeline with a **25+ Source Movie Repository & Batch Downloader** and integrated **Hongguo (OpenHongguo)** short-drama streaming & CENC decryption:

**Movie Repo / Hongguo (Inline Stream & CENC-AES-CTR / M3U8 Download) → Subtitle Extraction (Whisper JNI / RapidOCR ONNX / Softsub) → Master v3.0 Translation (Google AI Studio Web CDP or Gemini API) → Multi-Role AI Dubbing (Edge Neural / Google TTS / Offline Piper) → Vocal Removal & BGM Ducking → 6-Layer Anti-Copyright & Branding → MP4 Export**.

---

## 1. Key Features & Backend Architecture

| Component | Technology & Highlights | Source |
| :--- | :--- | :--- |
| **Speech-to-Text (In-Process Whisper JNI)** | `whisper-jni 1.7.1` (embedded `whisper.cpp` DLLs in JAR), defaults to **`large-v3-turbo`** (~1.6 GB) preloaded in RAM, supports **`large-v3`** (~3.1 GB, auto-download); FFmpeg vocal bandpass (`highpass=f=85,lowpass=f=7600,afftdn`), adaptive VAD / gentle No-VAD, silence-valley splitting, hallucination & script filtering | [`WhisperInProcessService.java`](src/main/java/com/cinemac/service/WhisperInProcessService.java) |
| **Hardsub OCR (In-Process RapidOCR)** | `rapidocr 0.0.7` (`ONNX_PPOCR_V4`) at 3 FPS default, automatic crop padding for thin regions, similarity-based deduplication | [`RapidOcrService.java`](src/main/java/com/cinemac/service/RapidOcrService.java) |
| **Subtitle Orchestration & Dual v5** | Default **`kep_v5` (`.SRT` → Softsub → Whisper No-VAD + OCR Hardsub Fill)** plus `auto` / `whisper_jni` / `rapid_ocr`, JSON segment cache (`_v2`) under `du_lieu/bo_dem/` | [`SubtitleService.java`](src/main/java/com/cinemac/service/SubtitleService.java) |
| **AI Studio Web CDP (Free Translation)** | Dedicated Edge profiles (`du_lieu/chrome_ai/acc_X`), controlled via **CDP WebSocket + `Runtime.evaluate`**, multi-Gmail rotation, `--headless=new` background mode & live step logs | [`CdpAiStudioService.java`](src/main/java/com/cinemac/service/CdpAiStudioService.java) |
| **Master v3.0 Translation & QA** | **12 hot-topic presets** + title auto-detection, **Glossary Lock**, monetization-safe euphemisms, `{"id","dur","max_syl","text"}` JSON protocol with 5-line sliding context, 3-tier parser + **Missed-Line Retry**, `[NV: Name \| Male/Female]` role tagging & **Gemini REST API** multi-key rotation | [`TranslationService.java`](src/main/java/com/cinemac/service/TranslationService.java) |
| **3-Engine AI Dubbing & Multi-Voice** | 1) **Edge Neural TTS** (pure Java WebSocket + `Sec-MS-GEC` v2 DRM, 3×3 parallel bursts, **auto-fallback to Google TTS**); 2) **Google TTS**; 3) **Piper Local Offline** (`.onnx`, `--length_scale` speed). 4 role-assignment modes, pronunciation dictionary, SHA-256 clip cache, `atempo` & EBU R128 `loudnorm` | [`VoiceoverService.java`](src/main/java/com/cinemac/service/VoiceoverService.java), [`EdgeTtsDrm.java`](src/main/java/com/cinemac/service/EdgeTtsDrm.java), [`VoiceCatalogService.java`](src/main/java/com/cinemac/service/VoiceCatalogService.java) |
| **Audio Post, 6-Layer Anti-Copyright & Branding** | DSP vocal removal (`stereotools + equalizer`), 4-slot BGM + **Audio Ducking** (`sidechaincompress`); **6-layer anti-copyright** (micro-pixel shift, grain, color variation, BGM pitch/tempo, GOP restructure, Lanczos overscan); `delogo` / `boxblur` text masking; **4-slot PNG Logo**, `scale2ref` **PNG Frame**, static text, 4 watermark styles, auto-probe **GPU `h264_nvenc`** (`libx264` fallback) | [`VideoRenderService.java`](src/main/java/com/cinemac/service/VideoRenderService.java) |
| **Movie Repo & Batch Downloader (25+ Sources)** | Browse, search, multi-threaded download, FFmpeg concat merge & push directly to Studio queue from **KKPhim, OPhim, NguonC, Bilibili, Douyin, YouTube, AcFun**, MacCMS catalogs (Hongniu, Baofeng, Subo, DramaBox, AI Comic, iQIYI, Tencent, Youku...) and direct links (`yt-dlp` / M3U8 / MP4). Auto-transcodes `.heic` → `.jpg` posters via FFmpeg | [`MovieRepoService.java`](src/main/java/com/cinemac/service/MovieRepoService.java), [`MovieRepoController.java`](src/main/java/com/cinemac/controller/MovieRepoController.java) |
| **Hongguo App (Integrated OpenHongguo)** | Integrated directly into the `🍎 Hồng Quả (Ngắn Tập)` tab inside Movie Repo: full catalogs (**Live-Action, Short Rank, New Releases, Motion Comic, Film, Classic, ShortPlay/Comic/AI Filters, Dynamic Categories & Search**); **CENC-AES-CTR** decryption (`CencKeyDeriver` + `Mp4CencDecryptor`), built-in request signers (`BuiltinSigner` / `MedusaSigner` / `TTEncrypt` / `F13V5`), inline browser player (`▶ Xem Tập`) & direct decrypted MP4 downloads | [`HongguoClient.java`](src/main/java/io/github/openhongguo/web/client/HongguoClient.java), [`PlaybackDeviceController.java`](src/main/java/io/github/openhongguo/web/controller/PlaybackDeviceController.java), [`Mp4CencDecryptor.java`](src/main/java/io/github/openhongguo/web/drm/Mp4CencDecryptor.java) |
| **Studio UI & Live SSE Logs** | Dark UI with **drag-and-drop preview stage**, **Movie Repo & Hongguo** (inline player + multi-threaded downloader), queue management (auto-scans `du_lieu/phim`), live **SSE** terminal logs | [`index.html`](src/main/resources/static/index.html), [`AppLogService.java`](src/main/java/com/cinemac/service/AppLogService.java), [`StudioController.java`](src/main/java/com/cinemac/controller/StudioController.java) |

---

## 2. Bundled AI Models (Git LFS)

Pre-packaged speech recognition and offline TTS models under `du_lieu/` via **Git LFS**:

| Model | Repo Path | Size | Notes |
| :--- | :--- | :---: | :--- |
| Whisper Turbo (Full — **Default**) | [`du_lieu/models/ggml-large-v3-turbo.bin`](du_lieu/models/ggml-large-v3-turbo.bin) | ~1.6 GB | High accuracy, default |
| Whisper Turbo (Q5_0 — Low RAM) | [`du_lieu/models/ggml-large-v3-turbo-q5_0.bin`](du_lieu/models/ggml-large-v3-turbo-q5_0.bin) | ~574 MB | Fast, lower RAM usage |
| Whisper Small | [`du_lieu/models/ggml-small.bin`](du_lieu/models/ggml-small.bin) | ~488 MB | Balanced speed |
| Whisper Tiny | [`du_lieu/models/ggml-tiny.bin`](du_lieu/models/ggml-tiny.bin) | ~78 MB | Lightweight testing |
| Whisper Large-v3 (optional) | *(Auto-downloaded from HuggingFace)* | ~3.1 GB | Maximum accuracy |
| Piper Vietnamese Offline | [`du_lieu/giong_piper/review_phim.onnx`](du_lieu/giong_piper/review_phim.onnx) (+ `.onnx.json`) | ~64 MB | Vietnamese movie-review voice |

> **Cloning on a new machine:** Install [Git LFS](https://git-lfs.com/) first:
> ```powershell
> git lfs install
> git lfs pull
> ```

---

## 3. Project Structure

```text
cinemac-java-web/
├── Chay_CineMac_Java_Web.bat                 # Launch on Windows Desktop (stops old port 8088)
├── Rebuild_Va_Chay.bat                       # Rebuild JAR & launch
├── Mo_Login_Gmail_Acc1.bat / Acc2.bat        # Clean Edge profile #1/#2 for AI Studio Gmail login
├── pom.xml                                   # Maven (Spring Boot 3.2.5, whisper-jni 1.7.1, rapidocr 0.0.7)
├── du_lieu/
│   ├── cai_dat.json                          # Persisted user settings
│   ├── tai_khoan_google.json                 # AI Studio CDP account config
│   ├── models/                               # 4 Whisper GGML (.bin) models via Git LFS
│   ├── giong_piper/                          # review_phim.onnx + review_phim.onnx.json
│   └── phim/ | kho_phim/ | bo_dem/ | tam/ | xuat/  # Runtime directories
└── src/
    ├── main/
    │   ├── java/
    │   │   ├── com/cinemac/                  # CineMac Studio + MovieRepo
    │   │   └── io/github/openhongguo/web/    # OpenHongguo client, DRM CENC, signers, /api/hongguo/**
    │   └── resources/
    │       ├── application.yml
    │       └── static/
    │           ├── index.html                # Main UI (Studio + Movie Repo & Hongguo)
    │           └── hongguo.html / hongguo.css / hongguo.js  # Standalone Hongguo view (/hongguo.html)
    └── test/java/
        ├── com/cinemac/                      # InProcessAiTest, StudioFunctionalTest
        └── io/github/openhongguo/web/        # CencKeyDeriverTest, Mp4CencDecryptorTest, BuiltinSignerTest
```

---

## 4. Requirements & Setup (Windows)

* **Java 17** (`JDK 17+`)
* **Apache Maven 3.9+**
* **FFmpeg & FFprobe** (`ffmpeg.exe`, `ffprobe.exe`)
* **Microsoft Edge** (or Chromium-based browser) for AI Studio Web CDP
* **Git LFS** (for `.bin` / `.onnx` models)

### (Optional) Enable **Piper Local Offline TTS**
```powershell
python -m venv du_lieu\piper_venv
du_lieu\piper_venv\Scripts\pip.exe install piper-tts
```

---

## 5. Configuration (`src/main/resources/application.yml`)

Update FFmpeg / FFprobe / Edge / Hongguo settings in [`src/main/resources/application.yml`](src/main/resources/application.yml):

```yaml
server:
  port: 8088

spring:
  mvc:
    async:
      request-timeout: -1
  servlet:
    multipart:
      max-file-size: 2GB
      max-request-size: 2GB

cinemac:
  data-dir: ./du_lieu
  ffmpeg-path: D:/Project/PhuongAIStudio/resources/vendor/ffmpeg/ffmpeg.exe
  ffprobe-path: D:/Project/PhuongAIStudio/resources/vendor/ffprobe/bin/win32/x64/ffprobe.exe
  browser-path: C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe
  whisper-model-dir: ./du_lieu/models
  whisper-default-model: large-v3-turbo
  piper-cmd: ./du_lieu/piper_venv/Scripts/piper.exe
  piper-model-dir: ./du_lieu/giong_piper
  yt-dlp-path: ./du_lieu/tools/yt-dlp.exe

openhongguo:
  api-origin: ${OHG_API_ORIGIN:https://api5-normal-sinfonlinea.fqnovel.com}
  register-origin: ${OHG_REGISTER_ORIGIN:https://log5-applog-lq.fqnovel.com}
  distribution-origin: ${OHG_DISTRIBUTION_ORIGIN:https://api5-normal-sinfonlinea.fqnovel.com}
  profile-path: ${OHG_PROFILE_PATH:./du_lieu/hongguo_anonymous.json}
  retry-attempts: 3
  device-resets: 2
  timeout-seconds: 30
```

---

## 6. Build, Test & Run

### Run unit tests & build JAR
```powershell
mvn package "-Dtest=CencKeyDeriverTest,Mp4CencDecryptorTest,BuiltinSignerTest,InProcessAiTest"
```
*(Full suite including `StudioFunctionalTest` requires valid `ffmpeg.exe`: `mvn clean test package`)*

### Start Web App
* **Option 1 (Windows Desktop):** Double-click [`Chay_CineMac_Java_Web.bat`](Chay_CineMac_Java_Web.bat) or [`Rebuild_Va_Chay.bat`](Rebuild_Va_Chay.bat).
* **Option 2 (CLI):**
  ```powershell
  java -Djava.net.preferIPv4Stack=true -jar target/cinemac-java-web-2.0.0.jar
  ```
Open **`http://localhost:8088`** in your browser.

---

## 7. REST & SSE API Overview

* **Studio (`/api/**`)**: `/api/settings`, `/api/models/whisper`, `/api/ai/test-key`, `/api/accounts/**`, `/api/jobs/**` (upload, scan, extract-translate, export, auto, SSE `/events`, video/srt), `/api/tts/**`, `/api/assets/**`, `/api/logs/**`.
* **Movie Repo (`/api/repo/**`)**: `/api/repo/sources`, `/categories`, `/hongguo/categories`, `/browse`, `/detail`, `/inspect-links`, `/download`, `/downloads`, `/files`, `/merge`, `/push-to-queue`, `/poster` (auto HEIC → JPEG).
* **Hongguo App (`/api/hongguo/**`)**: `/discover`, `/search`, `/new-releases`, `/hot-search`, `/rank/short`, `/rank/groups`, `/rank/rows`, `/categories`, `/filter`, `/series/{id}`, `/series/{id}/episodes`, `/playback/{episodeId}`, `/stream/{episodeId}` (CENC-AES-CTR decrypted MP4), `/device`, `/device/reset`, `/health`.
