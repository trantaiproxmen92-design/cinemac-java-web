# CineMac AI Studio — Java 17 Web Clone

Ứng dụng web **Java 17 + Spring Boot 3.2.5** tái hiện kiến trúc backend và giao diện dark-mode của **CineMac AI Studio**, cho phép **tách phụ đề (ASR / Hardsub OCR / Softsub) → dịch thuật qua Google AI Studio Web (miễn phí) hoặc Gemini API → lồng tiếng AI → hòa âm hậu kỳ & xuất video MP4**.

---

## 1. Tính năng & Kiến trúc Backend

| Thành phần | Công nghệ sử dụng trong Java 17 | File nguồn chính |
| :--- | :--- | :--- |
| **Dịch qua AI Studio Web (miễn phí)** | Mở Edge profile riêng (`du_lieu/chrome_ai/acc_X`), điều khiển qua **Chrome DevTools Protocol (CDP)** bằng `java.net.http.WebSocket` + `Runtime.evaluate`, xoay vòng nhiều tài khoản Gmail | [`CdpAiStudioService.java`](src/main/java/com/cinemac/service/CdpAiStudioService.java) |
| **Lọc rác & chia cụm dịch** | Lọc từ khóa quảng cáo sòng bài, chia cụm câu (`co_cum`), tạo prompt chuẩn nhịp đọc TTS (`<= 4.5` âm tiết/giây), hỗ trợ fallback **Gemini REST API** | [`TranslationService.java`](src/main/java/com/cinemac/service/TranslationService.java) |
| **Tách sub giọng nói (In-Process, không cần PATH)** | **`whisper-jni` (`1.7.1`)** bọc `whisper.cpp` (DLL nhúng sẵn trong JAR), tự tải model GGML từ HuggingFace, nạp sẵn `ggml-small.bin` vào RAM khi khởi động + **Energy VAD** cắt khoảng lặng | [`WhisperInProcessService.java`](src/main/java/com/cinemac/service/WhisperInProcessService.java) |
| **Quét chữ cứng Hardsub (In-Process, không cần PATH)** | **`rapidocr` (`0.0.7`) + `rapidocr-onnx-platform` (`ONNX_PPOCR_V4`)** kết hợp FFmpeg cắt khung hình vùng sub & gộp dòng theo độ tương đồng Levenshtein | [`RapidOcrService.java`](src/main/java/com/cinemac/service/RapidOcrService.java) |
| **Điều phối tách sub & Cache** | 3 chế độ (`auto` / `whisper_jni` / `rapid_ocr`), hỗ trợ nạp `.srt` trực tiếp và lưu đệm JSON `{"bd","kt","chu"}` tại `du_lieu/bo_dem/` | [`SubtitleService.java`](src/main/java/com/cinemac/service/SubtitleService.java) |
| **Lồng tiếng AI (TTS)** | Client WebSocket thuần Java kết nối **Microsoft Edge Neural TTS** (tự sinh token `Sec-MS-GEC` SHA-256) + hỗ trợ **Piper CLI** offline, ghép track với `ffmpeg adelay + amix` | [`VoiceoverService.java`](src/main/java/com/cinemac/service/VoiceoverService.java) |
| **Hậu kỳ & Xuất video** | `ffmpeg` trộn âm gốc + lồng tiếng (**audio ducking** `sidechaincompress`), làm mờ sub cũ (`boxblur`), đốt phụ đề `.srt` lên video | [`VideoRenderService.java`](src/main/java/com/cinemac/service/VideoRenderService.java) |
| **Theo dõi Log Live** | Bộ đệm SLF4J + phát trực tiếp qua **Server-Sent Events (SSE)** lên tab `Nhật Ký Live` trên Web UI | [`AppLogService.java`](src/main/java/com/cinemac/service/AppLogService.java) |

---

## 2. Cấu trúc thư mục dự án

```text
cinemac-java-web/
├── Chay_CineMac_Java_Web.bat                 # Script chạy trực tiếp trên Windows Desktop
├── pom.xml                                   # Maven build (Spring Boot 3.2.5, whisper-jni, rapidocr)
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
    │   │       ├── RapidOcrService.java
    │   │       ├── SubtitleService.java
    │   │       ├── TranslationService.java
    │   │       ├── VideoRenderService.java
    │   │       ├── VoiceoverService.java
    │   │       └── WhisperInProcessService.java
    │   └── resources/
    │       ├── application.yml
    │       └── static/index.html             # Giao diện Web Dark UI 4 tab + Nhật Ký Live
    └── test/java/com/cinemac/
        └── InProcessAiTest.java              # Unit test WhisperJNI, WAV/VAD, RapidOCR ONNX
```

---

## 3. Yêu cầu hệ thống

* **Java 17** (JDK 17 trở lên)
* **Apache Maven 3.9+** (để build từ mã nguồn)
* **FFmpeg & FFprobe** (`ffmpeg.exe`, `ffprobe.exe`)
* **Microsoft Edge** (hoặc Chrome/Chromium) để chạy tính năng dịch qua `https://aistudio.google.com/prompts/new_chat`

*(Whisper ASR và RapidOCR ONNX đã được nhúng sẵn qua thư viện Maven nên **không cần** cài Python, `whisper` hay `rapidocr` vào `PATH`.)*

---

## 4. Cấu hình (`src/main/resources/application.yml`)

Trước khi chạy trên máy khác, hãy chỉnh các đường dẫn cho đúng với máy của bạn trong [`src/main/resources/application.yml`](src/main/resources/application.yml):

```yaml
server:
  port: 8088

cinemac:
  data-dir: ./du_lieu
  ffmpeg-path: C:/path/to/ffmpeg.exe
  ffprobe-path: C:/path/to/ffprobe.exe
  browser-path: C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe
  whisper-model-dir: ./du_lieu/models
  whisper-model-base-url: https://huggingface.co/ggerganov/whisper.cpp/resolve/main
  whisper-preload: true
  whisper-default-model: small
  piper-cmd: piper
  aistudio-url: https://aistudio.google.com/prompts/new_chat
```

---

## 5. Build & Chạy ứng dụng

### Build file `.jar` và chạy Unit Test
```powershell
mvn clean test package
```

### Khởi chạy Web App
* **Cách 1 (khuyên dùng trên Windows):** Nháy đúp file [`Chay_CineMac_Java_Web.bat`](Chay_CineMac_Java_Web.bat) để server chạy trực tiếp trên Desktop tương tác của bạn (giúp cửa sổ Edge đăng nhập Gmail hiển thị được lên màn hình).
* **Cách 2 (dòng lệnh):**
  ```powershell
  java -jar target/cinemac-java-web-2.0.0.jar
  ```
Sau đó truy cập: **`http://localhost:8088`**

---

## 6. Hướng dẫn đăng nhập AI Studio Web (2 bước)

1. Mở **`http://localhost:8088`** → bấm **`Login AI Studio & Hướng Dẫn`**.
2. Ở Tài khoản Gmail #1 (hoặc #2), bấm **`1. Mở Cửa Sổ Login Gmail`** → hệ thống mở cửa sổ Edge sạch (không gắn cờ automation) vào trang đăng nhập Google → bạn đăng nhập Gmail như bình thường.
3. Sau khi đăng nhập xong và thấy giao diện `aistudio.google.com`, quay lại web bấm **`2. Xác Nhận & Chuyển Chạy Ngầm`** → app đóng cửa sổ hiển thị, khởi động lại Edge ở chế độ `--headless=new` gắn cổng CDP (`9222` / `9223`) và lưu phiên đăng nhập trong `du_lieu/chrome_ai/acc_X`.

---

## 7. Danh sách REST & SSE API

| Method | Endpoint | Mô tả |
| :--- | :--- | :--- |
| `GET` / `POST` | `/api/settings` | Đọc / lưu cấu hình xử lý, AI, TTS, sub và blur |
| `GET` | `/api/models/whisper` | Kiểm tra model GGML đã tải và trạng thái nạp RAM |
| `GET` | `/api/accounts` | Danh sách tài khoản Gmail / cổng CDP |
| `POST` | `/api/accounts/{id}/login` | Mở cửa sổ Edge sạch để đăng nhập Gmail |
| `POST` | `/api/accounts/{id}/headless` | Chuyển tài khoản sang chế độ chạy ngầm CDP & kiểm tra đăng nhập |
| `POST` | `/api/accounts/{id}/check` | Kiểm tra trạng thái tab AI Studio qua CDP |
| `POST` | `/api/accounts/{id}/stop` | Tắt tiến trình Edge của tài khoản |
| `POST` | `/api/jobs/upload` | Tải lên video (và tùy chọn file `.srt`) |
| `GET` | `/api/jobs` / `/api/jobs/{id}` | Xem danh sách / chi tiết job và phụ đề |
| `GET` | `/api/jobs/{id}/events` | Stream tiến độ xử lý từng job qua SSE |
| `POST` | `/api/jobs/{id}/extract-translate` | Chạy bước `1. Tách & Dịch Sub` |
| `POST` | `/api/jobs/{id}/export` | Chạy bước `2. Xuất Video` (TTS + FFmpeg) |
| `POST` | `/api/jobs/{id}/auto` | Chạy toàn bộ quy trình `A → Z` |
| `GET` | `/api/jobs/{id}/download` | Tải video MP4 đã xuất |
| `GET` | `/api/jobs/{id}/srt` | Tải file phụ đề `.srt` đã dịch |
| `POST` | `/api/tts/preview` | Nghe thử giọng đọc TTS (`audio/mpeg`) |
| `GET` | `/api/logs` / `/api/logs/stream` | Lấy log gần nhất / stream log hệ thống qua SSE |
