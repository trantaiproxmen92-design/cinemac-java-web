# CineMac AI Studio — Java 17 Web Studio (v2.0)

Ứng dụng web **Java 17 + Spring Boot 3.2.5** tái hiện trọn vẹn quy trình xử lý phim tự động của **CineMac AI Studio**: **Tách phụ đề chuẩn xác (Whisper JNI / RapidOCR ONNX / Softsub) → Biên dịch Master v3.0 (Google AI Studio Web miễn phí qua CDP hoặc Gemini API) → Lồng tiếng AI đa vai (Edge Neural / Google TTS / Piper Offline) → Tách nhạc nền & Hòa âm hậu kỳ → Lách bản quyền 6 lớp & Đóng dấu thương hiệu kênh → Xuất video MP4**.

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
| **Giao diện Studio & Log Live SSE** | Dark UI 4 tab với **Sân khấu xem trước kéo-thả trực tiếp**: phụ đề luôn nằm sắc nét **trên** khung làm mờ, kéo logo/khung blur bằng chuột, chỉnh sửa từng câu/phân vai, quản lý hàng đợi (tự quét `du_lieu/phim`, xóa 1 hoặc xóa tất cả), terminal log trực tiếp qua **SSE** | [`index.html`](src/main/resources/static/index.html), [`AppLogService.java`](src/main/java/com/cinemac/service/AppLogService.java), [`StudioController.java`](src/main/java/com/cinemac/controller/StudioController.java) |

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
│   └── phim/ | bo_dem/ | tam/ | xuat/        # Thư mục runtime (video nguồn, cache sub, file tạm, MP4 xuất)
└── src/
    ├── main/
    │   ├── java/com/cinemac/
    │   │   ├── CineMacApplication.java
    │   │   ├── config/CineMacProperties.java
    │   │   ├── controller/StudioController.java
    │   │   ├── model/
    │   │   │   ├── GoogleAccount.java
    │   │   │   ├── StudioSettings.java
    │   │   │   ├── SubtitleSegment.java
    │   │   │   └── VideoJob.java
    │   │   └── service/
    │   │       ├── AppLogService.java
    │   │       ├── CdpAiStudioService.java
    │   │       ├── EdgeTtsDrm.java
    │   │       ├── RapidOcrService.java
    │   │       ├── SubtitleService.java
    │   │       ├── TranslationService.java
    │   │       ├── VideoRenderService.java
    │   │       ├── VoiceCatalogService.java
    │   │       ├── VoiceoverService.java
    │   │       └── WhisperInProcessService.java
    │   └── resources/
    │       ├── application.yml
    │       └── static/index.html
    └── test/java/com/cinemac/
        ├── InProcessAiTest.java
        └── StudioFunctionalTest.java         # Bộ test chức năng end-to-end (TTS, Whisper/OCR, Render, Queue)
```

---

## 4. Yêu cầu hệ thống & Cài đặt nhanh (Windows)

* **Java 17** (`JDK 17+`)
* **Apache Maven 3.9+** (để build từ mã nguồn)
* **FFmpeg & FFprobe** (`ffmpeg.exe`, `ffprobe.exe`)
* **Microsoft Edge** (hoặc trình duyệt nhân Chromium) để dịch qua AI Studio Web CDP
* **Git LFS** (nếu clone lại các model `.bin` / `.onnx` từ GitHub)

### (Tùy chọn) Kích hoạt **Piper Local Offline TTS** trên máy mới
Do `review_phim.onnx` dùng bộ phoneme mở rộng của `piper-tts` v1.8.0 (Python), nếu bạn chuyển sang máy mới chưa có thư mục `du_lieu/piper_venv/`, hãy tạo 1 venv Python 3.10+ gọn nhẹ:
```powershell
python -m venv du_lieu\piper_venv
du_lieu\piper_venv\Scripts\pip.exe install piper-tts
```
*(Hệ thống đã cấu hình sẵn `piper-cmd: ./du_lieu/piper_venv/Scripts/piper.exe` và tự quét mọi file `*.onnx` trong `du_lieu/giong_piper/`.)*

---

## 5. Cấu hình (`src/main/resources/application.yml`)

Chỉnh đường dẫn FFmpeg / FFprobe / Edge cho đúng với máy của bạn trong [`src/main/resources/application.yml`](src/main/resources/application.yml):

```yaml
server:
  port: 8088

spring:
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
  whisper-model-base-url: https://huggingface.co/ggerganov/whisper.cpp/resolve/main
  whisper-preload: true
  whisper-default-model: large-v3-turbo
  piper-cmd: ./du_lieu/piper_venv/Scripts/piper.exe
  piper-model-dir: ./du_lieu/giong_piper
  aistudio-url: https://aistudio.google.com/prompts/new_chat
```

---

## 6. Build, Kiểm thử & Khởi chạy

### Build JAR & chạy toàn bộ 21 bài kiểm thử (`InProcessAiTest` + `StudioFunctionalTest`)
```powershell
mvn clean test package
```

### Khởi chạy Web App
* **Cách 1 (khuyên dùng trên Windows):** Nháy đúp [`Chay_CineMac_Java_Web.bat`](Chay_CineMac_Java_Web.bat) (chạy trên Desktop tương tác để mở được cửa sổ Edge đăng nhập Google AI Studio), hoặc dùng [`Rebuild_Va_Chay.bat`](Rebuild_Va_Chay.bat) khi vừa sửa code.
* **Cách 2 (dòng lệnh):**
  ```powershell
  java -Djava.net.preferIPv4Stack=true -jar target/cinemac-java-web-2.0.0.jar
  ```
Sau đó mở trình duyệt tại **`http://localhost:8088`**.

---

## 7. Hướng dẫn đăng nhập AI Studio Web (2 bước)

1. Vào **`http://localhost:8088`** → bấm **`🔑 Login AI Studio & Hướng Dẫn`**.
2. Ở Tài khoản Gmail #1 (hoặc #2), bấm **`1. Mở Cửa Sổ Login Gmail`** (hoặc chạy trực tiếp [`Mo_Login_Gmail_Acc1.bat`](Mo_Login_Gmail_Acc1.bat) / [`Mo_Login_Gmail_Acc2.bat`](Mo_Login_Gmail_Acc2.bat) trên Desktop) → đăng nhập Gmail như bình thường.
3. Khi đã thấy giao diện chat của `aistudio.google.com`, bấm **`2. Xác Nhận & Chuyển Chạy Ngầm`** → ứng dụng chuyển Edge sang chế độ `--headless=new` gắn cổng CDP (`9222` / `9223`) và lưu phiên trong `du_lieu/chrome_ai/acc_X`.

---

## 8. Danh sách REST & SSE API

| Method | Endpoint | Mô tả |
| :--- | :--- | :--- |
| `GET` / `POST` | `/api/settings` | Đọc / lưu & chuẩn hóa toàn bộ cấu hình xử lý |
| `GET` | `/api/models/whisper` | Kiểm tra danh sách model GGML & trạng thái nạp RAM |
| `POST` | `/api/ai/test-key` | Kiểm tra Gemini REST API Key |
| `GET` | `/api/accounts` / `/api/accounts/environment` | Danh sách tài khoản CDP & kiểm tra Desktop tương tác |
| `POST` | `/api/accounts/{id}/login` · `headless` · `check` · `stop` | Quản lý vòng đời trình duyệt Edge CDP cho từng tài khoản |
| `POST` | `/api/jobs/upload` · `/api/jobs/scan` | Tải video (+ `.srt` tùy chọn) hoặc quét lại thư mục `du_lieu/phim` |
| `GET` | `/api/jobs` · `/api/jobs/{id}` | Xem hàng đợi & chi tiết job / danh sách câu phụ đề |
| `DELETE` | `/api/jobs/{id}` · `/api/jobs` | Xóa 1 video hoặc xóa toàn bộ danh sách khỏi hàng đợi |
| `POST` | `/api/jobs/{id}/srt` · `PUT /api/jobs/{id}/segments` | Nạp tệp `.srt` hoặc lưu chỉnh sửa phụ đề / phân vai inline |
| `POST` | `/api/jobs/{id}/extract-translate` · `re-extract` · `retry-missed` | Tách & dịch sub / Tách lại sub chuẩn / Quét bù các câu dịch sót |
| `POST` | `/api/jobs/{id}/export` · `auto` · `cancel` | Xuất video MP4 / Chạy tự động A → Z / Dừng tiến trình |
| `GET` | `/api/jobs/{id}/events` | Stream tiến độ từng job theo thời gian thực qua SSE |
| `GET` | `/api/jobs/{id}/video` · `download` · `srt` | Xem trước video, tải video MP4 đã xuất hoặc tải phụ đề `.srt` |
| `GET` / `POST` | `/api/tts/voices` · `/api/tts/preview` | Lấy kho giọng (Edge / Google / Piper `.onnx`) & nghe thử (`mp3`/`wav`) |
| `POST` / `GET` | `/api/assets/upload` · `/api/assets/file` | Tải lên & phục vụ tài nguyên BGM, Logo PNG, Frame PNG |
| `GET` | `/api/logs` · `/api/logs/stream` | Lấy log gần nhất / stream Nhật Ký Live qua SSE |
