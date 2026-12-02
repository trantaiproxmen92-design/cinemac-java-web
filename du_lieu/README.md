# Cấu trúc thư mục `du_lieu/`

Thư mục này chứa toàn bộ dữ liệu làm việc khi chạy **CineMac AI Studio Java 17 Web**:

| Thư mục / Tệp | Chức năng |
| :--- | :--- |
| `tai_khoan_google.json` | Danh sách tài khoản Gmail và cổng CDP (`9222`, `9223`, ...) dùng cho AI Studio Web |
| `chrome_ai/` | Profile Edge/Chrome riêng (`acc_1/`, `acc_2/`, ...) lưu cookie đăng nhập Gmail *(không đẩy lên GitHub để bảo mật phiên đăng nhập)* |
| `models/` | Lưu các model Whisper GGML (`ggml-small.bin`, ...) — ứng dụng tự động tải từ HuggingFace khi chạy *(không đẩy lên GitHub vì vượt giới hạn 100 MB/tệp)* |
| `bo_dem/` | Bộ nhớ đệm phụ đề đã tách dạng JSON (`{"bd", "kt", "chu"}`) để tái sử dụng không cần tách lại |
| `phim/` | Video đầu vào tải lên từ giao diện web |
| `tam/` | Tệp tạm trong quá trình tách âm thanh (`audio_16k.wav`), khung hình OCR, clip TTS từng câu |
| `xuat/` | Video MP4 hoàn chỉnh sau khi lồng tiếng và đốt phụ đề |
