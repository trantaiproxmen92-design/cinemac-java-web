package com.cinemac.service;

import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Subtitle translation service mirroring CineMac's pipeline:
 * - Pre-filters gambling/ad spam & normalizes ASR errors
 * - Builds structured prompt with TTS pacing rules (<= 4.5 syllables/sec)
 * - Chunks subtitles and translates via AI Studio Web (CDP) or Gemini REST API
 */
@Service
public class TranslationService {

    private static final Pattern LINE_PATTERN = Pattern.compile("^\\[(\\d+)]\\s*(.+)$");
    private static final List<String> AD_SPAM_KEYWORDS = List.of(
            "娛樂城", "288588", "麻將胡了", "sòng bài", "nhà cái", "cá cược", "bwd6", "字幕製作"
    );

    private final CdpAiStudioService cdpService;
    private final ObjectMapper mapper;
    private final AppLogService appLog;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public TranslationService(CdpAiStudioService cdpService, ObjectMapper mapper, AppLogService appLog) {
        this.cdpService = cdpService;
        this.mapper = mapper;
        this.appLog = appLog;
    }

    public List<SubtitleSegment> translateSegments(
            List<SubtitleSegment> segments,
            StudioSettings settings,
            java.util.function.Consumer<String> progressLog
    ) throws Exception {
        int chunkSize = Math.max(10, settings.getChunkSize());
        List<List<SubtitleSegment>> chunks = new ArrayList<>();
        for (int i = 0; i < segments.size(); i += chunkSize) {
            chunks.add(segments.subList(i, Math.min(i + chunkSize, segments.size())));
        }

        int accountIdx = 1;
        for (int c = 0; c < chunks.size(); c++) {
            List<SubtitleSegment> chunk = chunks.get(c);
            String prompt = buildPrompt(chunk, settings);
            String msg = "Đang dịch cụm " + (c + 1) + "/" + chunks.size() + " (" + chunk.size() + " câu) qua " + settings.getAiProvider() + "...";
            progressLog.accept(msg);
            appLog.info("Translate", msg);

            String responseText;
            if ("gemini_api".equals(settings.getAiProvider()) && settings.getGeminiApiKey() != null && !settings.getGeminiApiKey().isBlank()) {
                responseText = callGeminiApi(settings, prompt);
            } else {
                String accId = String.valueOf(accountIdx);
                responseText = cdpService.runPromptOnAiStudio(accId, prompt, settings.getTimeoutSec());
                accountIdx = (accountIdx % 2) + 1;
            }

            applyTranslatedResponse(chunk, responseText);
        }
        return segments;
    }

    private String buildPrompt(List<SubtitleSegment> chunk, StudioSettings settings) {
        StringBuilder sb = new StringBuilder();
        sb.append("Bạn là chuyên gia dịch phụ đề phim sang tiếng Việt chuẩn lồng tiếng (TTS).\n");
        sb.append("Quy tắc bắt buộc:\n");
        sb.append("1. Giữ nguyên định dạng [STT] ở đầu mỗi dòng, trả về đúng số dòng.\n");
        sb.append("2. Dịch ngắn gọn, tự nhiên, tốc độ đọc <= 4.5 âm tiết/giây.\n");
        sb.append("3. KHÔNG kết câu bằng từ lửng (là, và, với, của, thì, mà, vì, nên...).\n");
        sb.append("4. Bỏ qua / thay bằng '...' nếu gặp quảng cáo sòng bài/nhà cái.\n");
        if (settings.getGlossary() != null && !settings.getGlossary().isBlank()) {
            sb.append("5. Từ điển tên riêng/xưng hô: ").append(settings.getGlossary()).append("\n");
        }
        sb.append("\nDanh sách câu cần dịch:\n");
        for (SubtitleSegment seg : chunk) {
            String clean = preFilter(seg.getChu());
            sb.append("[").append(seg.getIndex()).append("] ").append(clean).append("\n");
        }
        return sb.toString();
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
        for (String line : responseText.split("\\R")) {
            Matcher m = LINE_PATTERN.matcher(line.trim());
            if (m.matches()) {
                parsed.put(Integer.parseInt(m.group(1)), m.group(2).trim());
            }
        }
        int matched = 0;
        for (SubtitleSegment seg : chunk) {
            String tr = parsed.get(seg.getIndex());
            if (tr != null) {
                matched++;
                seg.setTranslated(tr);
            } else {
                seg.setTranslated(seg.getChu());
            }
        }
        String logMsg = "Đã ghép " + matched + "/" + chunk.size() + " dòng dịch";
        if (matched < chunk.size()) {
            appLog.warn("Translate", logMsg + " (một số dòng giữ nguyên câu gốc)");
        } else {
            appLog.info("Translate", logMsg);
        }
    }

    private String callGeminiApi(StudioSettings settings, String prompt) throws Exception {
        String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                + settings.getModel() + ":generateContent?key=" + settings.getGeminiApiKey().trim();

        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt))))
        );
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(settings.getTimeoutSec()))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() >= 400) {
            throw new IllegalStateException("Gemini API lỗi " + res.statusCode() + ": " + res.body());
        }
        JsonNode root = mapper.readTree(res.body());
        return root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("");
    }
}
