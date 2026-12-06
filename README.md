# CineMac AI Studio — Java 17 Web Studio (v2.0)

[🇻🇳 Tiếng Việt](README.md) · [🇬🇧 English](README_EN.md)

Ứng dụng web **Java 17 + Spring Boot 3.2.5** kết hợp trọn vẹn quy trình xử lý & lồng tiếng phim tự động của **CineMac AI Studio** với **Kho Phim & Tải Trọn Bộ** và **Hồng Quả (OpenHongguo)**:

**Kho Phim / Hồng Quả (Xem trực tiếp & Tải CENC-AES-CTR / M3U8) → Tách phụ đề chuẩn xác (Whisper JNI / RapidOCR ONNX / Softsub) → Biên dịch Master v3.0 (Google AI Studio Web CDP hoặc Gemini API) → Lồng tiếng AI đa vai (Edge Neural / Google TTS / Piper Offline) → Tách nhạc nền & Hòa âm hậu kỳ → Lách bản quyền 6 lớp & Đóng dấu thương hiệu → Xuất video MP4**.

---

## 1. Tính năng nổi bật & Kiến trúc Backend

| Thành phần | Công nghệ & Nâng cấp chính | File nguồn |
| :--- | :--- | :--- |
| **Tách sub giọng nói (In-Process Whisper JNI)** | `whisper-jni 1.7.1` (`whisper.cpp` nhúng DLL trong JAR), mặc định **`large-v3-turbo`** (~1.6 GB) nạp sẵn RAM, hỗ trợ thêm **`large-v3`** (~3.1 GB, tự tải lần đầu); lọc dải giọng nói FFmpeg (`highpass=f=85,lowpass=f=7600,afftdn`), VAD thích nghi / No-VAD dịu nhẹ, chia đoạn theo thung lũng im lặng, lọc ảo giác & sai hệ chữ gốc | [`WhisperInProcessService.java`](src/main/java/com/cinemac/service/WhisperInProcessService.java) |
| **Quét chữ cứng Hardsub (In-Process OCR)** | `rapidocr 0.0.7` (`ONNX_PPOCR_V4`) mặc định 3 FPS, tự bù đệm vùng crop khi khung che mảnh, khử trùng theo độ tương đồng văn bản | [`RapidOcrService.java`](src/main/java/com/cinemac/service/RapidOcrService.java) |
| **Điều phối tách sub & Kép v5** | Mặc định **`kep_v5` (Tự động Kép v5: `.SRT` → Softsub → Whisper No-VAD + Bù Chữ Cứng OCR)** cùng các chế độ `auto` / `whisper_jni` / `rapid_ocr`, nút **Tách Lại Sub Chuẩn**, lưu đệm JSON theo model (`_v2`) tại `du_lieu/bo_dem/` | [`SubtitleService.java`](src/main/java/com/cinemac/service/SubtitleService.java) |
| **AI Studio Web CDP (Dịch miễn phí)** | Mở Edge profile riêng (`du_lieu/chrome_ai/acc_X`), điều khiển qua **CDP WebSocket + `Runtime.evaluate`**, xoay vòng đa tài khoản Gmail, hỗ trợ chạy ngầm `--headless=new` & log từng bước live | [`CdpAiStudioService.java`](src/main/java/com/cinemac/service/CdpAiStudioService.java) |
| **Biên dịch Master v3.0 & Kiểm duyệt** | **12 preset chủ đề nóng** + tự nhận diện theo tên phim, **Glossary Lock**, uyển ngữ an toàn bật kiếm tiền YouTube, giao thức JSON `{"id","dur","max_syl","text"}` kèm 5 câu ngữ cảnh trượt, parser 3 tầng + **Quét bù câu sót**, hỗ trợ gắn thẻ vai `[NV: Tên \| Nam/Nữ]` & **Gemini REST API** xoay vòng nhiều key | [`TranslationService.java`](src/main/java/com/cinemac/service/TranslationService.java) |
| **Lồng tiếng AI 3 Engine & Đa nhân vật** | 1) **Edge Neural TTS** (WebSocket Java thuần + DRM `Sec-MS-GEC` v2, bắn song song 3 đợt × 3 luồng, **tự dự phòng Google TTS** khi Bing reset); 2) **Google TTS** (`google_tts` HTTP MP3 siêu ổn định); 3) **Piper Local Offline** (`.onnx`, chỉnh tốc độ `--length_scale`). Hỗ trợ 4 chế độ phân vai, từ điển phát âm, cache clip SHA-256, `atempo` & `loudnorm` EBU R128 | [`VoiceoverService.java`](src/main/java/com/cinemac/service/VoiceoverService.java), [`EdgeTtsDrm.java`](src/main/java/com/cinemac/service/EdgeTtsDrm.java), [`VoiceCatalogService.java`](src/main/java/com/cinemac/service/VoiceCatalogService.java) |
| **Hậu kỳ âm thanh, Lách 6 lớp & Branding** | Tách giọng gốc DSP (`stereotools + equalizer`), ghép **Nhạc nền BGM 4 ô** + **Audio Ducking** (`sidechaincompress`); **Bộ lách bản quyền 6 lớp** (dịch pixel vi mô, grain, biến thiên màu, pitch/tempo nhạc nền, tái cấu trúc GOP, Lanczos overscan); che/xóa chữ gốc pixel chuẩn (`delogo` / `boxblur`); **Logo PNG 4 ô** + delay, **Frame PNG** `scale2ref`, **Text tĩnh**, **Watermark 4 kiểu**, tự động probe **GPU `h264_nvenc`** (fallback `libx264`) | [`VideoRenderService.java`](src/main/java/com/cinemac/service/VideoRenderService.java) |
| **Kho Phim & Tải Trọn Bộ (25+ nguồn)** | Duyệt, tìm kiếm, tải đa luồng, ghép tập FFmpeg & đẩy thẳng sang hàng đợi Studio từ **KKPhim, OPhim, NguonC, Bilibili, Douyin, YouTube, AcFun**, kho MacCMS (Hồng Ngưu, Bạo Phong, Tốc Bá, DramaBox, AI Mạn Kịch, iQIYI, Tencent, Youku...) và dán link trực tiếp (`yt-dlp` / M3U8 / MP4). Tự chuyển ảnh `.heic` → `.jpg` qua FFmpeg | [`MovieRepoService.java`](src/main/java/com/cinemac/service/MovieRepoService.java), [`MovieRepoController.java`](src/main/java/com/cinemac/controller/MovieRepoController.java) |
| **Hồng Quả App (OpenHongguo tích hợp)** | Tích hợp trực tiếp vào tab `🍎 Hồng Quả (Ngắn Tập)` trong Kho Phim: đầy đủ catalog **Người Đóng (Live), Bảng Xếp Hạng, Mới Ra Mắt, Mạn Kịch (Motion), Điện Ảnh, Kinh Điển, Lọc ShortPlay/Comic/AI, Danh mục động & Tìm kiếm**; giải mã **CENC-AES-CTR** (`CencKeyDeriver` + `Mp4CencDecryptor`), signer tích hợp (`BuiltinSigner` / `MedusaSigner` / `TTEncrypt` / `F13V5`), xem trực tiếp trên trình duyệt (`▶ Xem Tập`) & tải MP4 không cần app ngoài | [`HongguoClient.java`](src/main/java/io/github/openhongguo/web/client/HongguoClient.java), [`PlaybackDeviceController.java`](src/main/java/io/github/openhongguo/web/controller/PlaybackDeviceController.java), [`Mp4CencDecryptor.java`](src/main/java/io/github/openhongguo/web/drm/Mp4CencDecryptor.java) |
| **Giao diện Studio & Log Live SSE** | Dark UI với **Sân khấu xem trước kéo-thả trực tiếp**, **Kho Phim & Hồng Quả** (trình phát inline + trình tải đa luồng), quản lý hàng đợi (tự quét `du_lieu/phim`), terminal log trực tiếp qua **SSE** | [`index.html`](src/main/resources/static/index.html), [`AppLogService.java`](src/main/java/com/cinemac/service/AppLogService.java), [`StudioController.java`](src/main/java/com/cinemac/controller/StudioController.java) |

---

## 2. Kho Model AI có sẵn trong Repo (Git LFS)

Toàn bộ các model nhận diện giọng nói và lồng tiếng offline đã được đóng gói sẵn bằng **Git LFS** ngay trong thư mục `du_lieu/`:

| Loại Model | Đường dẫn trong Repo | Dung lượng | Ghi chú |
| :--- | :--- | :---: | :--- |
| Whisper Turbo (Full — **Mặc định**) | [`du_lieu/models/ggml-large-v3-turbo.bin`](du_lieu/models/ggml-large-v3-turbo.bin) | ~1.6 GB | Chính xác cao, dùng mặc định |
| Whisper Turbo (Q5_0 — Nhẹ RAM) | [`du_lieu/models/ggml-large-v3-turbo-q5_0.bin`](du_lieu/models/ggml-large-v3-turbo-q5_0.bin) | ~574 MB | Nhanh, tiết kiệm RAM |
| Whisper Small | [`du_lieu/models/ggml-small.bin`](du_lieu/models/ggml-small.bin) | ~488 MB | Cân bằng tốc độ |
| Whisper Tiny | [`du_lieu/models/ggml-tiny.bin`](du_lieu/models/ggml-tiny.bin) | ~78 MB | Siêu nhẹ (dùng test nhanh) |
| Whisper Large-v3 (tùy chọn) | *(Tự tải từ HuggingFace khi chọn)* | ~3.1 GB | Chính xác tối đa cho máy khỏe |
| Piper Tiếng Việt Offline | [`du_lieu/giong_piper/review_phim.onnx`](du_lieu/giong_piper/review_phim.onnx) (+ `.onnx.json`) | ~64 MB | Giọng Review Phim tiếng Việt offline |

> **Lưu ý khi clone repo về máy mới:** Cài đặt [Git LFS](https://git-lfs.com/) trước khi clone hoặc chạy:
> ```powershell
> git lfs install
> git lfs pull
> ```

---

## 3. Cấu trúc thư mục dự án

```text
cinemac-java-web/
├── Chay_CineMac_Java_Web.bat                 # Chạy trực tiếp trên Windows Desktop (tắt server cũ cổng 8088)
├── Rebuild_Va_Chay.bat                       # Build lại JAR & khởi chạy nhanh
├── Mo_Login_Gmail_Acc1.bat                   # Mở Edge sạch profile #1 để đăng nhập Google AI Studio
├── Mo_Login_Gmail_Acc2.bat                   # Mở Edge sạch profile #2 để đăng nhập Google AI Studio
├── pom.xml                                   # Maven (Spring Boot 3.2.5, whisper-jni 1.7.1, rapidocr 0.0.7)
├── du_lieu/
│   ├── cai_dat.json                          # Cấu hình lưu trữ của người dùng
│   ├── tai_khoan_google.json                 # Cấu hình 2 tài khoản AI Studio CDP
│   ├── models/                               # 4 file Whisper GGML (.bin) track qua Git LFS
│   ├── giong_piper/                          # review_phim.onnx + review_phim.onnx.json
│   └── phim/ | kho_phim/ | bo_dem/ | tam/ | xuat/  # Thư mục runtime
└── src/
    ├── main/
    │   ├── java/
    │   │   ├── com/cinemac/
    │   │   │   ├── CineMacApplication.java
    │   │   │   ├── config/CineMacProperties.java
    │   │   │   ├── controller/
    │   │   │   │   ├── MovieRepoController.java
    │   │   │   │   └── StudioController.java
    │   │   │   ├── model/                    # GoogleAccount, StudioSettings, SubtitleSegment, VideoJob
    │   │   │   └── service/                  # Whisper, RapidOCR, Subtitle, CDP, Translation, TTS, Render, MovieRepo
    │   │   └── io/github/openhongguo/web/
    │   │       ├── client/                   # HongguoClient, HongguoHttpTransport, HongguoParsers, PlaybackUrlDecoder
    │   │       ├── config/                   # OpenHongguoProperties
    │   │       ├── controller/               # /api/hongguo/** (Discovery, Series, RankCategory, Person, PlaybackDevice)
    │   │       ├── drm/                      # CencKeyDeriver, Mp4CencDecryptor
    │   │       ├── model/                    # DeviceProfile, Page, SeriesModels, OpenHongguoErrorCode
    │   │       ├── signer/                   # BuiltinSigner, MedusaSigner, TTEncrypt, AesV3Cipher, F13V5
    │   │       └── store/                    # FileProfileStore
    │   └── resources/
    │       ├── application.yml
    │       └── static/
    │           ├── index.html                # Giao diện chính (Studio + Kho Phim & Hồng Quả)
    │           └── hongguo.html / hongguo.css / hongguo.js  # Giao diện Hồng Quả độc lập (/hongguo.html)
    └── test/java/
        ├── com/cinemac/                      # InProcessAiTest, StudioFunctionalTest
        └── io/github/openhongguo/web/        # CencKeyDeriverTest, Mp4CencDecryptorTest, BuiltinSignerTest
```

---

## 4. Yêu cầu hệ thống & Cài đặt nhanh (Windows)

* **Java 17** (`JDK 17+`)
* **Apache Maven 3.9+** (để build từ mã nguồn)
* **FFmpeg & FFprobe** (`ffmpeg.exe`, `ffprobe.exe`)
* **Microsoft Edge** (hoặc trình duyệt nhân Chromium) để dịch qua AI Studio Web CDP
* **Git LFS** (nếu clone lại các model `.bin` / `.onnx` từ GitHub)

### (Tùy chọn) Kích hoạt **Piper Local Offline TTS** trên máy mới
```powershell
python -m venv du_lieu\piper_venv
du_lieu\piper_venv\Scripts\pip.exe install piper-tts
```

---

## 5. Cấu hình (`src/main/resources/application.yml`)

Chỉnh đường dẫn FFmpeg / FFprobe / Edge / Hồng Quả trong [`src/main/resources/application.yml`](src/main/resources/application.yml):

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

## 6. Build, Kiểm thử & Khởi chạy

### Chạy unit test & build JAR
```powershell
mvn package "-Dtest=CencKeyDeriverTest,Mp4CencDecryptorTest,BuiltinSignerTest,InProcessAiTest"
```
*(Chạy toàn bộ kể cả `StudioFunctionalTest` cần `ffmpeg.exe` hợp lệ: `mvn clean test package`)*

### Khởi chạy Web App
* **Cách 1 (khuyên dùng trên Windows):** Nháy đúp [`Chay_CineMac_Java_Web.bat`](Chay_CineMac_Java_Web.bat) hoặc [`Rebuild_Va_Chay.bat`](Rebuild_Va_Chay.bat).
* **Cách 2 (dòng lệnh):**
  ```powershell
  java -Djava.net.preferIPv4Stack=true -jar target/cinemac-java-web-2.0.0.jar
  ```
Mở trình duyệt tại **`http://localhost:8088`**.

---

## 7. Hướng dẫn đăng nhập AI Studio Web (2 bước)

1. Vào **`http://localhost:8088`** → bấm **`🔑 Login AI Studio & Hướng Dẫn`**.
2. Ở Tài khoản Gmail #1 (hoặc #2), bấm **`1. Mở Cửa Sổ Login Gmail`** (hoặc chạy [`Mo_Login_Gmail_Acc1.bat`](Mo_Login_Gmail_Acc1.bat) / [`Mo_Login_Gmail_Acc2.bat`](Mo_Login_Gmail_Acc2.bat)) → đăng nhập Gmail.
3. Khi thấy giao diện chat `aistudio.google.com`, bấm **`2. Xác Nhận & Chuyển Chạy Ngầm`** → Edge chuyển sang `--headless=new` gắn cổng CDP (`9222` / `9223`).

---

## 8. Danh sách REST & SSE API

### Studio & Hậu kỳ (`/api/**`)
| Method | Endpoint | Mô tả |
| :--- | :--- | :--- |
| `GET` / `POST` | `/api/settings` | Đọc / lưu & chuẩn hóa toàn bộ cấu hình xử lý |
| `GET` | `/api/models/whisper` | Kiểm tra danh sách model GGML & trạng thái nạp RAM |
| `POST` | `/api/ai/test-key` | Kiểm tra Gemini REST API Key |
| `GET` / `POST` | `/api/accounts/**` | Quản lý vòng đời trình duyệt Edge CDP cho từng tài khoản |
| `POST` / `GET` / `DELETE` | `/api/jobs/**` | Upload, quét, tách sub, dịch, xuất MP4, SSE `/events`, tải video/SRT |
| `GET` / `POST` | `/api/tts/voices` · `/api/tts/preview` | Lấy kho giọng (Edge / Google / Piper `.onnx`) & nghe thử |
| `POST` / `GET` | `/api/assets/upload` · `/api/assets/file` | Tải lên & phục vụ tài nguyên BGM, Logo PNG, Frame PNG |
| `GET` | `/api/logs` · `/api/logs/stream` | Lấy log gần nhất / stream Nhật Ký Live qua SSE |

### Kho Phim & Tải Trọn Bộ (`/api/repo/**`)
| Method | Endpoint | Mô tả |
| :--- | :--- | :--- |
| `GET` | `/api/repo/sources` · `/categories` · `/hongguo/categories` | Danh sách nguồn phim & thể loại KKPhim / Hồng Quả |
| `GET` | `/api/repo/browse` · `/detail` | Duyệt / tìm kiếm catalog & lấy danh sách tập theo máy chủ |
| `POST` | `/api/repo/inspect-links` · `/download` · `/downloads/{id}/cancel` | Phân tích link & tải đa luồng |
| `GET` / `POST` | `/api/repo/downloads` · `/files` · `/files/delete` · `/merge` · `/push-to-queue` | Theo dõi tiến trình, xóa, ghép tập FFmpeg & đẩy sang Studio |
| `GET` | `/api/repo/poster` | Proxy ảnh bìa (tự chuyển `.heic`/`.heif` → `image/jpeg` qua FFmpeg) |

### Hồng Quả App / OpenHongguo (`/api/hongguo/**`)
| Method | Endpoint | Mô tả |
| :--- | :--- | :--- |
| `GET` | `/api/hongguo/discover` · `/search` · `/new-releases` · `/hot-search` | Khám phá, tìm kiếm, mới ra mắt, hot search |
| `GET` | `/api/hongguo/rank/short` · `/rank/groups` · `/rank/rows` · `/categories` · `/filter` | Bảng xếp hạng, danh mục, bộ lọc |
| `GET` / `POST` | `/api/hongguo/series/{id}` · `/episodes` · `/seasons` · `/recommend` · `/batch` | Chi tiết bộ phim, danh sách tập, phần & gợi ý |
| `GET` | `/api/hongguo/playback/{episodeId}` · `/stream/{episodeId}` | Resolve playback key & stream/tải MP4 đã giải mã CENC-AES-CTR |
| `GET` / `POST` | `/api/hongguo/device` · `/device/reset` · `/health` | Trạng thái thiết bị ẩn danh & reset profile |
