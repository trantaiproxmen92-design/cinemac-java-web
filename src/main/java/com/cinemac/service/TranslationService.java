package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Subtitle translation service mirroring CineMac's pipeline:
 * - Pre-filters gambling/ad spam
 * - 12 Hot Topic v3 styles, 18+ genres, 10 source / 9 target languages
 * - 5-line sliding window context across chunks for series consistency
 * - Role/gender tagging parser ([NV: Nam], [NV: Nữ], [NV: Tên | Nam/Nữ])
 * - Multi-API-key rotation + Quét Bù Câu Sót (retry missed lines) + JSON checkpointing
 */
@Service
public class TranslationService {

    private static final Pattern LINE_PATTERN = Pattern.compile(
            "^(?:[-*•]\\s*)?(?:\\*\\*)?\\[(\\d+)](?:\\*\\*)?\\s*[:\\-–]?\\s*(.+)$");
    private static final Pattern ROLE_PREFIX_PATTERN = Pattern.compile(
            "^\\[NV:\\s*([^\\]|]+?)(?:\\s*\\|\\s*([^\\]]+))?\\]\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_OBJ_PAIR_PATTERN = Pattern.compile(
            "\\{[^{}]*?\"id\"\\s*:\\s*(\\d+)[^{}]*?\"(?:vi|tr|text|translated)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"",
            Pattern.DOTALL);
    private static final Pattern JSON_OBJ_PAIR_REV_PATTERN = Pattern.compile(
            "\\{[^{}]*?\"(?:vi|tr|text|translated)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"[^{}]*?\"id\"\\s*:\\s*(\\d+)",
            Pattern.DOTALL);
    private static final List<String> AD_SPAM_KEYWORDS = List.of(
            "娛樂城", "288588", "麻將胡了", "sòng bài", "nhà cái", "cá cược", "bwd6", "字幕製作",
            "澳门新普京", "赏金女王", "中文字幕——", "字幕by"
    );

    private record TopicProfile(String title, String style, String pronouns, Map<String, String> slangAndAsrFixes) {}

    private static final Map<String, TopicProfile> TOPIC_PROFILES = Map.ofEntries(
            Map.entry("cinema", new TopicProfile(
                    "Phim Điện Ảnh",
                    "Thoại đời thực điện ảnh, giàu cảm xúc, cô đọng, gọt bỏ từ thừa, nhấn nhá đúng tâm lý nhân vật",
                    "Tôi/Anh/Chú/Đại ca - Cô/Em/Cậu/Sếp (linh hoạt đúng quan hệ nhân vật điện ảnh)",
                    Map.ofEntries(
                            Map.entry("票房 / 杀青 / 替身", "doanh thu phòng vé / đóng máy / diễn viên đóng thế"),
                            Map.entry("老大 / 线人 / 收网", "đại ca / tay trong mật báo / cất vó"),
                            Map.entry("跑龙套 / 封杀 / 影帝", "đóng vai quần chúng / phong sát / Ảnh đế")
                    ))),
            Map.entry("series_lock", new TopicProfile(
                    "Trọn Bộ (Khóa tên 5 câu trượt)",
                    "Thoại liền mạch xuyên suốt nhiều tập, khóa chặt tên nhân vật & xưng hô thống nhất từ đầu đến cuối",
                    "Xưng hô nhất quán theo ngữ cảnh trước và bảng tên riêng đã khóa",
                    Map.of("下集预告 / 上集回顾", "giới thiệu tập sau / tóm tắt tập trước"))),
            Map.entry("ceo_drama", new TopicProfile(
                    "Tổng Tài · Vi Kịch",
                    "Nhịp nhanh, gãy gọn, dứt khoát, đối đáp sắc bén, nhấn mạnh cao trào vả mặt và cảm xúc kịch tính",
                    "Anh/Tổng giám đốc/Chủ tịch/Cô - Em/Tôi (linh hoạt quan hệ yêu hận, hôn nhân, thương trường)",
                    Map.ofEntries(
                            Map.entry("白月光 / 替身 / 离婚协议", "bạch nguyệt quang / người thế thân / đơn ly hôn"),
                            Map.entry("净身出户 / 谅解书 / 少爷", "ra đi tay trắng / giấy bãi nại / thiếu gia"),
                            Map.entry("甲方 / 画大饼 / 绿茶", "nhà đầu tư / hứa hão / ả trà xanh thảo mai")
                    ))),
            Map.entry("xianxia", new TopicProfile(
                    "Tu Tiên · Huyền Huyễn",
                    "Hào sảng, cổ kính, chuẩn thuật ngữ cảnh giới, pháp bảo, tông môn và chiêu thức Hán-Việt",
                    "Tại hạ / Bổn tọa / Sư huynh - Sư muội / Đạo hữu / Tiền bối - Vãn bối",
                    Map.ofEntries(
                            Map.entry("灵石 / 零食 / 渡劫", "linh thạch / độ kiếp"),
                            Map.entry("道侣 / 道理 / 飞升", "đạo lữ / phi thăng"),
                            Map.entry("宗门 / 秘境 / 丹药", "tông môn / bí cảnh / đan dược")
                    ))),
            Map.entry("historical", new TopicProfile(
                    "Cổ Trang · Kiếm Hiệp",
                    "Văn phong cổ phong trang nhã, dứt khoát chuẩn giang hồ / triều đình, tuyệt đối tránh từ hiện đại",
                    "Bổn vương / Bổn cung / Tại hạ / Cô nương / Huynh - Muội / Thần - Bệ hạ",
                    Map.ofEntries(
                            Map.entry("京城 / 回京 / 圣旨", "kinh thành / về kinh / thánh chỉ"),
                            Map.entry("大夫 / 医馆 / 银两", "đại phu / y quán / ngân lượng"),
                            Map.entry("犬子 / 拙荆 / 身契", "con trai ta / thê tử của ta / khế ước bán thân")
                    ))),
            Map.entry("crime_horror", new TopicProfile(
                    "Hình Sự · Kinh Dị (Sạch YT)",
                    "Kịch tính, súc tích, chuẩn thuật ngữ điều tra pháp y nhưng dùng uyển ngữ sạch an toàn YouTube",
                    "Tôi / Đội trưởng / Hung thủ / Nạn nhân / Pháp y",
                    Map.ofEntries(
                            Map.entry("嫌疑人 / 法医 / 案发现场", "nghi phạm / pháp y / hiện trường vụ án"),
                            Map.entry("线人 / 收网 / 口供", "tay trong / cất vó / lời khai")
                    ))),
            Map.entry("donghua_3d", new TopicProfile(
                    "Hoạt Hình 3D (Donghua)",
                    "Khí thế hào hùng, tên chiêu thức, danh hiệu và cảnh giới dõng dạc, nhịp nhanh chuẩn lồng tiếng",
                    "Ta / Ngươi / Huynh / Sư phụ / Đệ tử",
                    Map.ofEntries(
                            Map.entry("魂环 / 斗气 / 武魂", "hồn hoàn / đấu khí / võ hồn"),
                            Map.entry("境界 / 突破 / 杀招", "cảnh giới / đột phá / sát chiêu")
                    ))),
            Map.entry("comedy_meme", new TopicProfile(
                    "Sa Điêu · Hài Meme",
                    "Hài hước, bắt trend khẩu ngữ Việt Nam duyên dáng, gãy gọn, giữ nhịp bật cười cho TTS",
                    "Ông / Bà / Tao / Mày / Bro / Cả nhà (linh hoạt theo tình huống hài)",
                    Map.ofEntries(
                            Map.entry("牛逼 / 破防 / 社死", "quá đỉnh / chạm đúng nỗi đau / quê độ chín mặt"),
                            Map.entry("白嫖 / 躺平 / 画大饼", "xem chùa / nằm yên mặc kệ / hứa hão")
                    ))),
            Map.entry("ai_shanhai", new TopicProfile(
                    "Phim AI · Sơn Hải Kinh",
                    "Huyền bí, sử thi, chuẩn tên dị thú thượng cổ và thần thoại Sơn Hải Kinh",
                    "Ta / Ngươi / Thần thú / Cổ tộc",
                    Map.of("异兽 / 洪荒 / 封印", "dị thú / hồng hoang / phong ấn"))),
            Map.entry("food_vlog", new TopicProfile(
                    "Ẩm Thực · Tam Nông · Vlog",
                    "Gần gũi, mộc mạc, miêu tả hương vị món ăn hấp dẫn, đời thường như người Việt kể chuyện",
                    "Mình / Cả nhà / Bà con / Bác / Em",
                    Map.ofEntries(
                            Map.entry("下饭 / 爆炒 / 勾芡", "đưa cơm / xào lửa lớn / xuống bột sánh"),
                            Map.entry("赶海 / 起笼 / 青口", "ra bãi bắt hải sản / kéo lồng / vẹm xanh")
                    ))),
            Map.entry("survival", new TopicProfile(
                    "Sinh Tồn · Khám Phá",
                    "Thực tế, súc tích, rõ thao tác kỹ năng sinh tồn, dựng trại, săn bắt và thời tiết",
                    "Tôi / Anh em / Cả nhà",
                    Map.ofEntries(
                            Map.entry("庇护所 / 生火 / 空军", "lều trú ẩn / nhóm lửa / về tay trắng"),
                            Map.entry("面包蟹 / 藤壶 / 潮汐", "cua nâu / hà biển / thủy triều")
                    )))
    );

    private static final Map<String, String> YOUTUBE_SAFE_EUPHEMISMS = Map.of(
            "分尸 / 碎尸", "phi tang thi thể / sát hại dã man",
            "强奸 / 奸杀", "làm nhục / xâm hại rồi sát hại",
            "自杀 / 割腕 / 上吊", "tự vẫn / quyên sinh / nghĩ quẩn",
            "春药 / 迷药", "mê dược / thuốc mê",
            "尸体 / 腐尸", "thi thể / hài cốt"
    );

    private static final Map<String, String> LANG_NAMES = Map.ofEntries(
            Map.entry("auto", "Tự động nhận diện"),
            Map.entry("zh", "Tiếng Trung"),
            Map.entry("en", "Tiếng Anh"),
            Map.entry("ja", "Tiếng Nhật"),
            Map.entry("ko", "Tiếng Hàn"),
            Map.entry("th", "Tiếng Thái"),
            Map.entry("ru", "Tiếng Nga"),
            Map.entry("fr", "Tiếng Pháp"),
            Map.entry("es", "Tiếng Tây Ban Nha"),
            Map.entry("vi", "Tiếng Việt (tự nhiên chuẩn lồng tiếng)"),
            Map.entry("id", "Tiếng Indonesia")
    );

    private static final Map<String, String> GENRE_HINTS = Map.ofEntries(
            Map.entry("auto", "AI tự phân tích thể loại."),
            Map.entry("historical_transmigrate", "Cổ trang Xuyên không"),
            Map.entry("xianxia", "Tiên hiệp Huyền huyễn"),
            Map.entry("wuxia", "Võ hiệp Kiếm hiệp Cổ đại"),
            Map.entry("palace", "Cung đấu Gia đấu"),
            Map.entry("ceo", "Hào môn Thế gia / Tổng tài"),
            Map.entry("school", "Thanh xuân Vườn trường"),
            Map.entry("romcom", "Hài hước Lãng mạn"),
            Map.entry("crime", "Trinh thám / Phá án Hình sự"),
            Map.entry("action_survival", "Hành động Phiêu lưu / Sinh tồn"),
            Map.entry("scifi", "Khoa học Viễn tưởng / Mạt thế"),
            Map.entry("war_history", "Chiến tranh Lịch sử / Dân quốc"),
            Map.entry("modern_family", "Hiện đại Đô thị / Gia đình"),
            Map.entry("faithful", "Dịch sát nghĩa Chuẩn xác"),
            Map.entry("true_case", "Hồ sơ Vụ án / Trọng án Thực tế"),
            Map.entry("horror", "Kinh dị Tâm linh / Dân gian"),
            Map.entry("comedy", "Hài hước & Giải trí"),
            Map.entry("food", "Ẩm thực & Nấu ăn")
    );

    private final CineMacProperties props;
    private final CdpAiStudioService cdpService;
    private final ObjectMapper mapper;
    private final AppLogService appLog;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public TranslationService(CineMacProperties props, CdpAiStudioService cdpService,
                              ObjectMapper mapper, AppLogService appLog) {
        this.props = props;
        this.cdpService = cdpService;
        this.mapper = mapper;
        this.appLog = appLog;
    }

    public List<SubtitleSegment> translateSegments(
            List<SubtitleSegment> segments,
            StudioSettings settings,
            Consumer<String> progressLog
    ) throws Exception {
        return translateSegments(segments, settings, "", progressLog);
    }

    public List<SubtitleSegment> translateSegments(
            List<SubtitleSegment> segments,
            StudioSettings settings,
            String videoTitle,
            Consumer<String> progressLog
    ) throws Exception {
        if (segments == null || segments.isEmpty()) {
            appLog.warn("Translate", "Không có câu phụ đề nào để dịch.");
            return segments;
        }

        int chunkSize = Math.max(10, settings.getChunkSize());
        List<List<SubtitleSegment>> chunks = new ArrayList<>();
        for (int i = 0; i < segments.size(); i += chunkSize) {
            chunks.add(segments.subList(i, Math.min(i + chunkSize, segments.size())));
        }

        List<String> apiKeys = resolveApiKeys(settings);
        if ("gemini_api".equals(settings.getAiProvider()) && apiKeys.isEmpty()) {
            throw new IllegalStateException("Vui lòng nhập Gemini API Key khi chọn nguồn Gemini REST API.");
        }

        List<String> readyAccounts = cdpService.getReadyAccountIds();
        List<SubtitleSegment> prevTail = List.of();

        for (int c = 0; c < chunks.size(); c++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Đã dừng dịch theo yêu cầu.");
            }
            List<SubtitleSegment> chunk = chunks.get(c);
            String prompt = buildPrompt(chunk, prevTail, settings, videoTitle);
            String msg = "Đang dịch cụm " + (c + 1) + "/" + chunks.size() + " (" + chunk.size() + " câu) qua " + settings.getAiProvider() + "...";
            progressLog.accept(msg);
            appLog.info("Translate", msg);

            String responseText;
            if ("gemini_api".equals(settings.getAiProvider())) {
                String key = apiKeys.get(c % apiKeys.size());
                responseText = callGeminiApi(key, settings, prompt);
            } else {
                String accId = readyAccounts.get(c % readyAccounts.size());
                responseText = cdpService.runPromptOnAiStudio(accId, prompt, settings.getTimeoutSec());
            }

            applyTranslatedResponse(chunk, responseText);
            prevTail = chunk.subList(Math.max(0, chunk.size() - 5), chunk.size());
        }
        return segments;
    }

    public int retryMissedSegments(
            List<SubtitleSegment> allSegments,
            StudioSettings settings,
            Consumer<String> progressLog
    ) throws Exception {
        return retryMissedSegments(allSegments, settings, "", progressLog);
    }

    public int retryMissedSegments(
            List<SubtitleSegment> allSegments,
            StudioSettings settings,
            String videoTitle,
            Consumer<String> progressLog
    ) throws Exception {
        if (allSegments == null || allSegments.isEmpty()) return 0;
        List<SubtitleSegment> missed = new ArrayList<>();
        for (SubtitleSegment seg : allSegments) {
            boolean emptyTrans = seg.getTranslated() == null || seg.getTranslated().isBlank();
            if (!seg.isTranslatedOk() || emptyTrans) {
                missed.add(seg);
            }
        }
        if (missed.isEmpty()) {
            progressLog.accept("Không còn câu sót nào cần dịch bù.");
            return 0;
        }
        String msg = "Quét bù câu sót: tìm thấy " + missed.size() + " câu chưa dịch, đang dịch lại...";
        progressLog.accept(msg);
        appLog.info("Translate", msg);
        translateSegments(missed, settings, videoTitle, progressLog);
        int fixed = 0;
        for (SubtitleSegment seg : missed) {
            if (seg.isTranslatedOk()) fixed++;
        }
        return fixed;
    }

    public Map<String, Object> testGeminiApiKey(String apiKey, String model) throws Exception {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Vui lòng nhập API Key để kiểm tra.");
        }
        StudioSettings temp = new StudioSettings();
        temp.setModel(model != null && !model.isBlank() ? model : "gemini-2.5-flash");
        temp.setTimeoutSec(20);
        long t0 = System.currentTimeMillis();
        String reply = callGeminiApi(apiKey.trim(), temp, "Reply with exactly: OK");
        long elapsedMs = System.currentTimeMillis() - t0;
        return Map.of(
                "ok", !reply.isBlank(),
                "model", temp.getModel(),
                "elapsedMs", elapsedMs,
                "reply", reply.trim()
        );
    }

    public void saveCheckpoint(String jobId, List<SubtitleSegment> segments) {
        if (jobId == null || segments == null || segments.isEmpty()) return;
        try {
            Path f = checkpointPath(jobId);
            Files.createDirectories(f.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(f.toFile(), segments);
        } catch (Exception e) {
            appLog.warn("Translate", "Lỗi lưu checkpoint " + jobId + ": " + e.getMessage());
        }
    }

    public List<SubtitleSegment> loadCheckpoint(String jobId) {
        try {
            Path f = checkpointPath(jobId);
            if (Files.isRegularFile(f)) {
                List<SubtitleSegment> segs = mapper.readValue(f.toFile(), new TypeReference<>() {});
                if (segs != null && !segs.isEmpty()) return segs;
            }
        } catch (Exception e) {
            appLog.warn("Translate", "Không đọc được checkpoint " + jobId + ": " + e.getMessage());
        }
        return List.of();
    }

    private Path checkpointPath(String jobId) {
        return Paths.get(props.getDataDir(), "bo_dem", jobId + "_translated.json").toAbsolutePath().normalize();
    }

    private String buildPrompt(List<SubtitleSegment> chunk, List<SubtitleSegment> prevTail, StudioSettings settings) {
        return buildPrompt(chunk, prevTail, settings, "");
    }

    private String buildPrompt(List<SubtitleSegment> chunk, List<SubtitleSegment> prevTail,
                               StudioSettings settings, String videoTitle) {
        String srcCode = nonBlank(settings.getSourceLang(), "zh");
        String tgtCode = nonBlank(settings.getTargetLang(), "vi");
        String srcName = LANG_NAMES.getOrDefault(srcCode, srcCode);
        String tgtName = LANG_NAMES.getOrDefault(tgtCode, tgtCode);
        boolean isZhToVi = ("zh".equalsIgnoreCase(srcCode) || "auto".equalsIgnoreCase(srcCode))
                && "vi".equalsIgnoreCase(tgtCode);
        String outField = "vi".equalsIgnoreCase(tgtCode) ? "vi" : "tr";

        String cleanTitle = stripVideoExtension(videoTitle);
        TopicProfile profile = resolveEffectiveTopic(nonBlank(settings.getHotTopic(), "auto"), cleanTitle);
        String genreHint = GENRE_HINTS.getOrDefault(nonBlank(settings.getGenre(), "auto"), GENRE_HINTS.get("auto"));
        String roleMode = nonBlank(settings.getRoleTagMode(), "clean");

        // Build Glossary Lock profile dynamically from settings.glossary
        Map<String, String> suaLoiAsr = new LinkedHashMap<>();
        List<String> nameLocks = new ArrayList<>();
        if (settings.getGlossary() != null && !settings.getGlossary().isBlank()) {
            for (String entry : settings.getGlossary().split("[\\r\\n;]+")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) continue;
                int sep = trimmed.indexOf('=');
                if (sep < 0) sep = trimmed.indexOf("->");
                if (sep > 0) {
                    String k = trimmed.substring(0, sep).trim();
                    String v = trimmed.substring(sep + (trimmed.charAt(sep) == '=' ? 1 : 2)).trim();
                    if (!k.isEmpty() && !v.isEmpty()) suaLoiAsr.put(k, v);
                    nameLocks.add(trimmed);
                } else {
                    nameLocks.add(trimmed);
                }
            }
        }

        Map<String, Object> glossaryProfile = new LinkedHashMap<>();
        glossaryProfile.put("the_loai", !cleanTitle.isEmpty()
                ? "Tự nhận diện theo tiêu đề «" + cleanTitle + "»"
                : genreHint);
        glossaryProfile.put("giong_van", "Khẩu ngữ " + tgtName + " bản địa mượt mà, tròn hơi TTS");
        glossaryProfile.put("sua_loi_asr", suaLoiAsr);
        glossaryProfile.put("bang_xung_ho_va_ten_rieng", nameLocks);

        StringBuilder sb = new StringBuilder();
        sb.append("Bạn là Tổng Đạo diễn Biên dịch Lồng tiếng & Kiểm duyệt Nội dung ")
          .append(srcName).append(" - ").append(tgtName).append(" chuyên nghiệp (Master v3.0).\n")
          .append("Hãy dịch danh sách phụ đề đầu vào sang ").append(tgtName)
          .append(" dựa trên HỒ SƠ NGỮ CẢNH & KHÓA THUẬT NGỮ (GLOSSARY LOCK) sau:\n")
          .append(toPrettyJsonQuiet(glossaryProfile)).append("\n");

        sb.append("[CHẾ ĐỘ BƠM PROMPT ĐỘNG MASTER v3.0 — KHÓA THEO CHỦ ĐỀ HOT & NỀN TẢNG]:\n");
        sb.append("Chủ đề trọng tâm: «").append(profile.title()).append("»\n");
        sb.append("Văn phong bắt buộc: ").append(profile.style()).append("\n");
        sb.append("Khung xưng hô chuẩn: ").append(profile.pronouns()).append("\n");
        sb.append("Bảng khóa từ lóng, meme & sửa đồng âm ASR chuyên biệt của chủ đề này:\n")
          .append(toJsonQuiet(profile.slangAndAsrFixes())).append("\n");
        sb.append("Quy tắc phòng vệ theo Nguồn Nền Tảng: Nguồn tổng hợp dễ bị chèn câu quảng cáo sòng bài/nhà cái lậu giữa tập: tuyệt đối bỏ qua hoặc dịch thành câu chuyển cảnh an toàn nếu sót mẩu quảng cáo web cá cược.\n");
        if (isZhToVi) {
            sb.append("Uyển ngữ an toàn Bật Kiếm Tiền YouTube (tránh gậy bạo lực/nhạy cảm): ")
              .append(toJsonQuiet(YOUTUBE_SAFE_EUPHEMISMS)).append("\n");
        }
        if (!cleanTitle.isEmpty()) {
            sb.append("Tiêu đề gốc của video: «").append(cleanTitle).append("»\n");
        }
        sb.append("Quy tắc thể loại chọn thêm: ").append(genreHint).append("\n");

        if ("gender".equals(roleMode)) {
            sb.append("Chế độ 2 giọng Nam/Nữ: BẮT ĐẦU chuỗi \"").append(outField)
              .append("\" bằng [NV: Nam] hoặc [NV: Nữ], ví dụ: \"[NV: Nam] Xin chào.\"\n");
        } else if ("multi_char".equals(roleMode)) {
            sb.append("Chế độ phân vai đa nhân vật: BẮT ĐẦU chuỗi \"").append(outField)
              .append("\" bằng [NV: Tên Nhân Vật | Nam] hoặc [NV: Tên Nhân Vật | Nữ], ví dụ: \"[NV: Tiêu Viêm | Nam] Xin chào.\"\n");
        } else {
            sb.append("Chế độ 1 giọng đọc xuyên suốt: KHÔNG gắn thẻ [NV: ...] ở đầu dòng.\n");
        }

        sb.append("7 QUY TẮC SỐNG CÒN & MODULE KIỂM DUYỆT AN TOÀN YOUTUBE (VI PHẠM SẼ HỎNG FILE LỒNG TIẾNG TTS):\n")
          .append("1. ĐỐI CHIẾU CHÍNH XÁC 100% THEO id (BẢO TOÀN CẤU TRÚC SRT — 0% ĐƯỢC KHUYẾT DÒNG):\n")
          .append("Đầu vào là mảng JSON [{\"id\": số, \"dur\": thời_lượng_giây, \"max_syl\": số_âm_tiết_tối_đa, \"text\": \"...\"}].\n")
          .append("BẮT BUỘC trả về DUY NHẤT mảng JSON [{\"id\": số, \"").append(outField)
          .append("\": \"bản dịch\"}] có ĐẦY ĐỦ 100% các id của đầu vào (1-đối-1 tuyệt đối). KHÔNG gộp 2 id, KHÔNG bỏ sót id, KHÔNG để rỗng! Bên trong chuỗi dịch dùng nháy đơn '...' hoặc «...», tuyệt đối KHÔNG dùng ngoặc kép \" chưa escape.\n")
          .append("2. CHỐNG ĐỨT CÂU & CẤM TREO TỪ CUỐI DÒNG:\n")
          .append("Đọc lướt các dòng liền kề để chia vế câu tự nhiên sao cho mỗi id đều đọc tròn hơi. CẤM để liên từ/giới từ/số đếm (\"Nhưng\", \"Tuy\", \"Mà\", \"Vì\", \"Bởi\", \"Nếu\", \"Là\", \"Của\", \"Với\", \"Một\") nằm trơ trọi cuối dòng trên.\n")
          .append("3. KHẨU NGỮ ĐỜI THỰC 100% — KHÔNG DỊCH MÁY CONVERT:\n")
          .append("Cấm để lọt chữ Hán/Nhật/Hàn hoặc tên Pinyin/tiếng Anh chưa Việt hóa trong bản dịch.\n")
          .append("4. KIỂM SOÁT MẬT ĐỘ ÂM TIẾT THEO GIÂY (SPS <= 4.5 ÂM TIẾT/GIÂY):\n")
          .append("Mỗi mục có sẵn dur và max_syl = round(dur * 4.5). Với câu ngắn dur < 1.5s, cắt bớt chủ ngữ/hư từ rườm rà, dùng câu rút gọn sắc bén đúng số âm tiết gợi ý.\n");

        if (isZhToVi) {
            sb.append("5. MODULE CẤM TỤC TĨU ĐA NGHĨA TIẾNG TRUNG & CỜ BẠC LẬU:\n")
              .append("Cấm từ thô tục/18+: 操(tổ chức linh đình/lo lắng/thao tác/khí tiết), 干(làm gì/làm việc/chăm chỉ), 日 lẻ(hôm nay/sau này), 下面给你吃(nấu mì cho ăn), 叫床(gọi dậy), 牛逼(quá đỉnh), 绿茶/白莲花(trà xanh/giả nai); nếu sót spam sòng bài/nhà cái (\"澳门新普京\",\"娱乐城\",\"麻将胡了\",\"中文字幕\"), dịch thành câu chuyển cảnh ngắn (\"Thời gian thấm thoắt trôi đi...\").\n")
              .append("6. CHỐNG LẠC ĐỀ ĐA NGÁCH & SỬA ĐỒNG ÂM ASR:\n")
              .append("Tự quy chiếu Pinyin nếu gặp từ vô nghĩa do nhận diện giọng nói (ASR) nhầm âm đồng âm rồi dịch đúng nghĩa ngữ cảnh.\n");
        }
        sb.append("7. ĐỊNH DẠNG ĐẦU RA: CHỈ TRẢ VỀ MẢNG JSON HỢP LỆ [{\"id\": ..., \"").append(outField)
          .append("\": \"...\"}], không bọc lời chào hay giải thích.\n");

        if (prevTail != null && !prevTail.isEmpty()) {
            List<Map<String, Object>> ctxList = new ArrayList<>(prevTail.size());
            String srcKey = "zh".equalsIgnoreCase(srcCode) ? "zh" : "src";
            for (SubtitleSegment prev : prevTail) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", prev.getIndex());
                item.put(srcKey, prev.getChu() != null ? prev.getChu().trim() : "");
                item.put(outField, prev.getTranslated() != null && !prev.getTranslated().isBlank()
                        ? prev.getTranslated() : prev.getChu());
                ctxList.add(item);
            }
            sb.append("\nNgữ cảnh 5 câu trước (CHỈ ĐỌC ĐỂ NỐI MẠCH CÂU & KHÓA XƯNG HÔ/TÊN RIÊNG, KHÔNG xuất lại trong JSON):\n")
              .append(toJsonQuiet(ctxList)).append("\n");
        }

        List<Map<String, Object>> inputRows = new ArrayList<>(chunk.size());
        for (SubtitleSegment seg : chunk) {
            double dur = Math.max(0.4, Math.round((seg.getKt() - seg.getBd()) * 100.0) / 100.0);
            int maxSyl = Math.max(4, (int) Math.round(dur * 4.5));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", seg.getIndex());
            row.put("dur", dur);
            row.put("max_syl", maxSyl);
            row.put("text", preFilter(seg.getChu()));
            inputRows.add(row);
        }
        sb.append("\nHãy dịch đầy đủ ").append(chunk.size())
          .append(" dòng sau và trả về đúng JSON Schema [{\"id\": số, \"").append(outField).append("\": \"...\"}]:\n")
          .append(toJsonQuiet(inputRows)).append("\n");
        return sb.toString();
    }

    private TopicProfile resolveEffectiveTopic(String hotTopic, String cleanTitle) {
        if (!"auto".equalsIgnoreCase(hotTopic) && TOPIC_PROFILES.containsKey(hotTopic)) {
            return TOPIC_PROFILES.get(hotTopic);
        }
        String t = cleanTitle.toLowerCase(Locale.ROOT);
        if (t.matches(".*(tu tiên|tiên hiệp|đấu phá|huyền huyễn|ma tôn|thần tôn|kiếm đạo|tông môn).*")) {
            return TOPIC_PROFILES.get("xianxia");
        }
        if (t.matches(".*(cổ trang|kiếm hiệp|vương gia|hoàng hậu|hoàng đế|cung đấu|thế tử|công chúa|trạng nguyên).*")) {
            return TOPIC_PROFILES.get("historical");
        }
        if (t.matches(".*(tổng tài|hào môn|bạch nguyệt quang|bai yueguang|ly hôn|chủ tịch|vi kịch|cô vợ|phu nhân|tổng giám đốc|báo thù).*")) {
            return TOPIC_PROFILES.get("ceo_drama");
        }
        if (t.matches(".*(hình sự|phá án|kinh dị|án mạng|trinh thám|ma quái|hồ sơ vụ án).*")) {
            return TOPIC_PROFILES.get("crime_horror");
        }
        if (t.matches(".*(donghua|hoạt hình 3d|3d|anime).*")) {
            return TOPIC_PROFILES.get("donghua_3d");
        }
        if (t.matches(".*(ẩm thực|nấu ăn|tam nông|mukbang|bữa cơm|hải sản|món ngon).*")) {
            return TOPIC_PROFILES.get("food_vlog");
        }
        if (t.matches(".*(sinh tồn|khám phá|hoang đảo|câu cá|rừng sâu).*")) {
            return TOPIC_PROFILES.get("survival");
        }
        return TOPIC_PROFILES.get("cinema");
    }

    private static String stripVideoExtension(String videoTitle) {
        if (videoTitle == null || videoTitle.isBlank()) return "";
        String s = videoTitle.trim();
        int dot = s.lastIndexOf('.');
        if (dot > 0 && s.length() - dot <= 5) {
            s = s.substring(0, dot);
        }
        return s.trim();
    }

    private String toJsonQuiet(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String toPrettyJsonQuiet(Object value) {
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String preFilter(String text) {
        if (text == null) return "";
        for (String kw : AD_SPAM_KEYWORDS) {
            if (text.contains(kw)) {
                return "...";
            }
        }
        return text.trim();
    }

    private void applyTranslatedResponse(List<SubtitleSegment> chunk, String responseText) {
        Map<Integer, String> parsed = new HashMap<>();
        if (responseText != null && !responseText.isBlank()) {
            // 1) Preferred Master v3.0 JSON array output (including inside ```json blocks)
            parseJsonArrayResponse(responseText, parsed);

            // 2) Per-object regex recovery if JSON array had truncation / syntax blemishes
            if (parsed.size() < chunk.size()) {
                extractJsonObjectsByRegex(responseText, JSON_OBJ_PAIR_PATTERN, 1, 2, parsed);
                extractJsonObjectsByRegex(responseText, JSON_OBJ_PAIR_REV_PATTERN, 2, 1, parsed);
            }

            // 3) Legacy [STT] line fallback for any remaining unmatched rows
            if (parsed.size() < chunk.size()) {
                for (String line : responseText.split("\\R")) {
                    Matcher m = LINE_PATTERN.matcher(line.trim());
                    if (m.matches()) {
                        int id = Integer.parseInt(m.group(1));
                        if (!parsed.containsKey(id)) {
                            String val = m.group(2).trim();
                            if (val.endsWith("**") && !val.startsWith("**")) {
                                val = val.substring(0, val.length() - 2).trim();
                            }
                            parsed.put(id, val);
                        }
                    }
                }
            }
        }
        int matched = 0;
        for (SubtitleSegment seg : chunk) {
            String rawTr = parsed.get(seg.getIndex());
            if (rawTr != null && !rawTr.isBlank()) {
                matched++;
                parseRoleAndSetTranslation(seg, rawTr);
                seg.setTranslatedOk(true);
            } else {
                seg.setTranslated(seg.getChu());
                seg.setTranslatedOk(false);
            }
        }
        String logMsg = "Đã ghép " + matched + "/" + chunk.size() + " dòng dịch";
        if (matched < chunk.size()) {
            appLog.warn("Translate", logMsg + " (" + (chunk.size() - matched) + " câu sót giữ nguyên câu gốc)");
        } else {
            appLog.info("Translate", logMsg);
        }
    }

    private void parseJsonArrayResponse(String responseText, Map<Integer, String> out) {
        int start = 0;
        while (start < responseText.length()) {
            int open = responseText.indexOf('[', start);
            if (open < 0) break;
            int close = findMatchingBracket(responseText, open);
            if (close > open) {
                String candidate = responseText.substring(open, close + 1);
                if (candidate.contains("\"id\"")) {
                    try {
                        JsonNode root = mapper.readTree(candidate);
                        if (root.isArray()) {
                            for (JsonNode node : root) {
                                if (!node.has("id")) continue;
                                int id = node.path("id").asInt(-1);
                                if (id < 0) continue;
                                String tr = firstText(node, "vi", "tr", "text", "translated");
                                if (!tr.isBlank()) {
                                    out.putIfAbsent(id, tr.trim());
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
                start = close + 1;
            } else {
                start = open + 1;
            }
        }
    }

    private static int findMatchingBracket(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        boolean escape = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (inStr) {
                if (c == '\\') escape = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private void extractJsonObjectsByRegex(String text, Pattern p, int idGroup, int valGroup, Map<Integer, String> out) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            try {
                int id = Integer.parseInt(m.group(idGroup));
                if (out.containsKey(id)) continue;
                String rawEscaped = m.group(valGroup);
                String decoded = mapper.readValue("\"" + rawEscaped + "\"", String.class);
                if (decoded != null && !decoded.isBlank()) {
                    out.put(id, decoded.trim());
                }
            } catch (Exception ignored) {}
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String k : keys) {
            if (node.has(k) && !node.path(k).isNull()) {
                String v = node.path(k).asText("");
                if (!v.isBlank()) return v;
            }
        }
        return "";
    }

    private void parseRoleAndSetTranslation(SubtitleSegment seg, String rawText) {
        String clean = rawText.trim();
        Matcher rm = ROLE_PREFIX_PATTERN.matcher(clean);
        if (rm.matches()) {
            String roleName = rm.group(1).trim();
            String genderPart = rm.group(2) != null ? rm.group(2).trim() : "";
            String dialogue = rm.group(3) != null ? rm.group(3).trim() : "";

            String detectedGender = detectGender(genderPart, roleName);
            if (!detectedGender.isEmpty()) {
                seg.setGender(detectedGender);
            }
            if (!roleName.isEmpty()) {
                seg.setRole(roleName);
            }
            seg.setTranslated(dialogue.isEmpty() ? clean : dialogue);
        } else {
            seg.setTranslated(clean);
        }
    }

    private static String detectGender(String genderPart, String roleName) {
        String combined = (genderPart + " " + roleName).toLowerCase(Locale.ROOT);
        if (combined.contains("nam") || combined.contains("male") || combined.equals("m")) return "M";
        if (combined.contains("nữ") || combined.contains("nu") || combined.contains("female") || combined.equals("f")) return "F";
        return "";
    }

    private List<String> resolveApiKeys(StudioSettings settings) {
        List<String> keys = new ArrayList<>();
        if (settings.getGeminiApiKeys() != null && !settings.getGeminiApiKeys().isBlank()) {
            for (String part : settings.getGeminiApiKeys().split("[\\r\\n,;]+")) {
                String k = part.trim();
                if (!k.isEmpty()) keys.add(k);
            }
        }
        if (keys.isEmpty() && settings.getGeminiApiKey() != null && !settings.getGeminiApiKey().isBlank()) {
            keys.add(settings.getGeminiApiKey().trim());
        }
        return keys;
    }

    private String callGeminiApi(String apiKey, StudioSettings settings, String prompt) throws Exception {
        String model = nonBlank(settings.getModel(), "gemini-2.5-flash");
        String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                + model + ":generateContent?key=" + apiKey.trim();

        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt))))
        );
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(Math.max(15, settings.getTimeoutSec())))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() >= 400) {
            throw new IllegalStateException("Gemini API lỗi " + res.statusCode() + ": " + res.body());
        }
        JsonNode root = mapper.readTree(res.body());
        return root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("");
    }

    private static String nonBlank(String val, String fallback) {
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }
}
