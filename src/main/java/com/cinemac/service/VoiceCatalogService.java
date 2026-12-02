package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

/**
 * Curated voice catalog with Vietnamese character personas (using Edge Neural + SSML pitch/rate),
 * Google TTS fallback/direct voices, international Edge Neural voices, and discovered offline Piper .onnx voices.
 */
@Service
public class VoiceCatalogService {

    public record VoicePreset(
            String id,
            String baseVoice,
            String name,
            String lang,
            String gender,
            String style,
            int defaultPitchHz,
            double defaultSpeed,
            String engine
    ) {}

    private final CineMacProperties props;

    public VoiceCatalogService() {
        this(new CineMacProperties());
    }

    @Autowired
    public VoiceCatalogService(CineMacProperties props) {
        this.props = props != null ? props : new CineMacProperties();
    }

    private static final List<VoicePreset> CATALOG = List.of(
            // Core Vietnamese voices & character personas
            new VoicePreset("vi-VN-HoaiMyNeural", "vi-VN-HoaiMyNeural", "Hoài My · Chuẩn Thuyết Minh (Nữ)", "vi", "F", "Chuẩn Review & Thuyết Minh", 0, 1.0, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural", "vi-VN-NamMinhNeural", "Nam Minh · Chuẩn Thuyết Minh (Nam)", "vi", "M", "Chuẩn Review & Thuyết Minh", 0, 1.0, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural#review_fast", "vi-VN-NamMinhNeural", "Hoàng Bách · Review Phim Bom Tấn (Nam)", "vi", "M", "Chuẩn Review & Thuyết Minh", -2, 1.08, "edge_neural"),
            new VoicePreset("vi-VN-HoaiMyNeural#cinema_sub", "vi-VN-HoaiMyNeural", "Linh Đan · Cinema Vietsub (Nữ)", "vi", "F", "Chuẩn Review & Thuyết Minh", 2, 1.05, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural#ceo_deep", "vi-VN-NamMinhNeural", "Đức Huy · Tổng Tài Trầm Lạnh (Nam)", "vi", "M", "Kịch Tính · Cổ Trang / Tổng Tài", -8, 0.96, "edge_neural"),
            new VoicePreset("vi-VN-HoaiMyNeural#drama_sweet", "vi-VN-HoaiMyNeural", "Bảo Ngọc · Vi Kịch Ngôn Tình (Nữ)", "vi", "F", "Kịch Tính · Cổ Trang / Tổng Tài", 5, 1.02, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural#xianxia", "vi-VN-NamMinhNeural", "Tuấn Kiệt · Thuyết Thư Cổ Trang Tu Tiên (Nam)", "vi", "M", "Kịch Tính · Cổ Trang / Tổng Tài", -5, 1.0, "edge_neural"),
            new VoicePreset("vi-VN-HoaiMyNeural#youthful", "vi-VN-HoaiMyNeural", "Thảo Vy · Trẻ Trung Hoạt Ngôn (Nữ)", "vi", "F", "Trẻ Trung · Hoạt Ngôn", 10, 1.08, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural#youth_energetic", "vi-VN-NamMinhNeural", "Minh Khôi · Hành Động Kịch Tính (Nam)", "vi", "M", "Trẻ Trung · Hoạt Ngôn", 4, 1.10, "edge_neural"),
            new VoicePreset("vi-VN-HoaiMyNeural#story_night", "vi-VN-HoaiMyNeural", "Hà My · Kể Chuyện Đêm Sâu Lắng (Nữ)", "vi", "F", "Trầm Ấm · Kể Chuyện Sâu", -5, 0.92, "edge_neural"),
            new VoicePreset("vi-VN-NamMinhNeural#doc_deep", "vi-VN-NamMinhNeural", "Quốc Khánh · Tài Liệu & Hồ Sơ (Nam)", "vi", "M", "Trầm Ấm · Kể Chuyện Sâu", -10, 0.95, "edge_neural"),
            new VoicePreset("vi-VN-HoaiMyNeural#summary_fast", "vi-VN-HoaiMyNeural", "Minh Anh · Tóm Tắt Phim Nhanh (Nữ)", "vi", "F", "Trẻ Trung · Hoạt Ngôn", 3, 1.12, "edge_neural"),

            // Popular International Edge Neural voices
            new VoicePreset("en-US-JennyNeural", "en-US-JennyNeural", "Jenny · US English (Nữ)", "en", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("en-US-GuyNeural", "en-US-GuyNeural", "Guy · US English (Nam)", "en", "M", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("en-GB-SoniaNeural", "en-GB-SoniaNeural", "Sonia · UK English (Nữ)", "en", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("zh-CN-XiaoxiaoNeural", "zh-CN-XiaoxiaoNeural", "Xiaoxiao · Tiếng Trung (Nữ)", "zh", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("zh-CN-YunxiNeural", "zh-CN-YunxiNeural", "Yunxi · Tiếng Trung (Nam)", "zh", "M", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("ja-JP-NanamiNeural", "ja-JP-NanamiNeural", "Nanami · Tiếng Nhật (Nữ)", "ja", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("ja-JP-KeitaNeural", "ja-JP-KeitaNeural", "Keita · Tiếng Nhật (Nam)", "ja", "M", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("ko-KR-SunHiNeural", "ko-KR-SunHiNeural", "SunHi · Tiếng Hàn (Nữ)", "ko", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("ko-KR-InJoonNeural", "ko-KR-InJoonNeural", "InJoon · Tiếng Hàn (Nam)", "ko", "M", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("th-TH-PremwadeeNeural", "th-TH-PremwadeeNeural", "Premwadee · Tiếng Thái (Nữ)", "th", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("fr-FR-DeniseNeural", "fr-FR-DeniseNeural", "Denise · Tiếng Pháp (Nữ)", "fr", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("es-ES-ElviraNeural", "es-ES-ElviraNeural", "Elvira · Tiếng Tây Ban Nha (Nữ)", "es", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("de-DE-KatjaNeural", "de-DE-KatjaNeural", "Katja · Tiếng Đức (Nữ)", "de", "F", "Quốc Tế", 0, 1.0, "edge_neural"),
            new VoicePreset("ru-RU-SvetlanaNeural", "ru-RU-SvetlanaNeural", "Svetlana · Tiếng Nga (Nữ)", "ru", "F", "Quốc Tế", 0, 1.0, "edge_neural"),

            // Google TTS fast HTTP voice
            new VoicePreset("google-vi-default", "vi", "Google TTS · Tiếng Việt Chuẩn (Nhanh & Ổn Định)", "vi", "F", "Google TTS", 0, 1.0, "google_tts")
    );

    private static final VoicePreset PIPER_FALLBACK_PRESET = new VoicePreset(
            "piper_local", "piper_local", "Piper Local (.onnx Offline - đặt file vào du_lieu/giong_piper)", "vi", "M", "Offline Piper", 0, 1.0, "piper"
    );

    private static final List<String> MALE_ROTATION = List.of(
            "vi-VN-NamMinhNeural",
            "vi-VN-NamMinhNeural#ceo_deep",
            "vi-VN-NamMinhNeural#youth_energetic",
            "vi-VN-NamMinhNeural#xianxia"
    );

    private static final List<String> FEMALE_ROTATION = List.of(
            "vi-VN-HoaiMyNeural",
            "vi-VN-HoaiMyNeural#drama_sweet",
            "vi-VN-HoaiMyNeural#youthful",
            "vi-VN-HoaiMyNeural#story_night"
    );

    public List<VoicePreset> listVoices() {
        List<VoicePreset> result = new ArrayList<>(CATALOG);
        List<VoicePreset> piperModels = discoverPiperVoices();
        if (piperModels.isEmpty()) {
            result.add(PIPER_FALLBACK_PRESET);
        } else {
            result.addAll(piperModels);
        }
        return result;
    }

    public List<VoicePreset> discoverPiperVoices() {
        List<VoicePreset> out = new ArrayList<>();
        Set<Path> dirs = new LinkedHashSet<>();
        if (props.getPiperModelDir() != null && !props.getPiperModelDir().isBlank()) {
            dirs.add(Paths.get(props.getPiperModelDir()).toAbsolutePath().normalize());
        }
        if (props.getDataDir() != null && !props.getDataDir().isBlank()) {
            dirs.add(Paths.get(props.getDataDir(), "giong_piper").toAbsolutePath().normalize());
        }
        Set<String> seenNames = new HashSet<>();
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.list(dir)) {
                List<Path> files = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".onnx"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path p : files) {
                    String fileName = p.getFileName().toString();
                    if (!seenNames.add(fileName)) continue;
                    String stem = fileName.substring(0, fileName.length() - 5);
                    out.add(new VoicePreset(
                            "piper:" + fileName,
                            p.toAbsolutePath().normalize().toString(),
                            "Piper Offline · " + stem + " (.onnx)",
                            "vi",
                            "M",
                            "Offline Piper",
                            0,
                            1.0,
                            "piper"
                    ));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    public VoicePreset resolvePreset(String voiceId) {
        if (voiceId == null || voiceId.isBlank()) {
            return CATALOG.get(0);
        }
        for (VoicePreset vp : listVoices()) {
            if (vp.id().equals(voiceId)) {
                return vp;
            }
        }
        if ("piper_local".equals(voiceId) || voiceId.startsWith("piper:")
                || voiceId.toLowerCase(Locale.ROOT).endsWith(".onnx")) {
            return new VoicePreset(voiceId, voiceId, voiceId, "vi", "M", "Offline Piper", 0, 1.0, "piper");
        }
        String base = voiceId.contains("#") ? voiceId.substring(0, voiceId.indexOf('#')) : voiceId;
        return new VoicePreset(voiceId, base, voiceId, "vi", "F", "Tùy chỉnh", 0, 1.0, "edge_neural");
    }

    public String recommendVoiceForTopic(String hotTopic, String genre) {
        String combined = ((hotTopic != null ? hotTopic : "") + " " + (genre != null ? genre : "")).toLowerCase(Locale.ROOT);
        if (combined.contains("ceo") || combined.contains("tong_tai")) return "vi-VN-NamMinhNeural#ceo_deep";
        if (combined.contains("xianxia") || combined.contains("historical") || combined.contains("co_trang")) return "vi-VN-NamMinhNeural#xianxia";
        if (combined.contains("crime") || combined.contains("horror") || combined.contains("hinh_su")) return "vi-VN-NamMinhNeural#doc_deep";
        if (combined.contains("comedy") || combined.contains("donghua") || combined.contains("meme")) return "vi-VN-HoaiMyNeural#youthful";
        if (combined.contains("cinema") || combined.contains("series_lock")) return "vi-VN-NamMinhNeural#review_fast";
        return "vi-VN-HoaiMyNeural";
    }

    public String pickVoiceForRole(String role, String gender, StudioSettings settings, Map<String, String> autoAssigned) {
        String mode = settings.getDubbingMode() != null ? settings.getDubbingMode() : "single";
        if ("auto_smart".equals(mode)) {
            return recommendVoiceForTopic(settings.getHotTopic(), settings.getGenre());
        }
        if ("single".equals(mode)) {
            return settings.getVoiceId() != null && !settings.getVoiceId().isBlank()
                    ? settings.getVoiceId() : "vi-VN-HoaiMyNeural";
        }

        String normGender = normalizeGender(gender, role);
        if ("dual_gender".equals(mode)) {
            if ("M".equals(normGender)) {
                return nonBlank(settings.getMaleVoiceId(), "vi-VN-NamMinhNeural");
            }
            if ("F".equals(normGender)) {
                return nonBlank(settings.getFemaleVoiceId(), "vi-VN-HoaiMyNeural");
            }
            return nonBlank(settings.getVoiceId(), "vi-VN-HoaiMyNeural");
        }

        // multi_char
        String roleKey = (role != null && !role.isBlank()) ? role.trim() : "Narrator";
        if (settings.getRoleVoiceMap() != null) {
            String mapped = settings.getRoleVoiceMap().get(roleKey);
            if (mapped != null && !mapped.isBlank()) {
                return mapped;
            }
        }
        return autoAssigned.computeIfAbsent(roleKey, k -> {
            if ("Narrator".equalsIgnoreCase(k) || "Người dẫn".equalsIgnoreCase(k)) {
                return nonBlank(settings.getVoiceId(), "vi-VN-HoaiMyNeural");
            }
            int idx = Math.abs(k.hashCode());
            if ("M".equals(normGender)) {
                return MALE_ROTATION.get(idx % MALE_ROTATION.size());
            }
            return FEMALE_ROTATION.get(idx % FEMALE_ROTATION.size());
        });
    }

    private static String normalizeGender(String gender, String role) {
        String g = gender != null ? gender.trim().toUpperCase(Locale.ROOT) : "";
        if ("M".equals(g) || "NAM".equals(g) || "MALE".equals(g)) return "M";
        if ("F".equals(g) || "NỮ".equals(g) || "NU".equals(g) || "FEMALE".equals(g)) return "F";
        String r = role != null ? role.toLowerCase(Locale.ROOT) : "";
        if (r.contains("nam") || r.contains("male") || r.contains("tổng tài") || r.contains("anh")) return "M";
        if (r.contains("nữ") || r.contains("nu") || r.contains("female") || r.contains("cô")) return "F";
        return "";
    }

    private static String nonBlank(String val, String fallback) {
        return (val != null && !val.isBlank()) ? val : fallback;
    }
}
