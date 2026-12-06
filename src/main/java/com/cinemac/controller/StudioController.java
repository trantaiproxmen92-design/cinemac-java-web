package com.cinemac.controller;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.GoogleAccount;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.cinemac.model.VideoJob;
import com.cinemac.service.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api")
public class StudioController {

    private final CineMacProperties props;
    private final CdpAiStudioService cdpService;
    private final SubtitleService subtitleService;
    private final TranslationService translationService;
    private final VoiceoverService voiceoverService;
    private final VoiceCatalogService voiceCatalog;
    private final VideoRenderService videoRenderService;
    private final WhisperInProcessService whisperService;
    private final AppLogService appLog;
    private final ObjectMapper mapper;

    private static final Set<String> VIDEO_EXTENSIONS = Set.of(
            ".mp4", ".mkv", ".mov", ".avi", ".webm", ".m4v"
    );
    private static final Pattern UPLOADED_PREFIX = Pattern.compile("^([0-9a-fA-F]{8})_(.+)$");

    private final Map<String, VideoJob> jobs = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Set<String> dismissedPaths = ConcurrentHashMap.newKeySet();
    private final Set<String> runningJobs = ConcurrentHashMap.newKeySet();
    private final Map<String, Future<?>> runningTasks = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile StudioSettings settings = new StudioSettings();

    public StudioController(
            CineMacProperties props,
            CdpAiStudioService cdpService,
            SubtitleService subtitleService,
            TranslationService translationService,
            VoiceoverService voiceoverService,
            VoiceCatalogService voiceCatalog,
            VideoRenderService videoRenderService,
            WhisperInProcessService whisperService,
            AppLogService appLog,
            ObjectMapper mapper
    ) {
        this.props = props;
        this.cdpService = cdpService;
        this.subtitleService = subtitleService;
        this.translationService = translationService;
        this.voiceoverService = voiceoverService;
        this.voiceCatalog = voiceCatalog;
        this.videoRenderService = videoRenderService;
        this.whisperService = whisperService;
        this.appLog = appLog;
        this.mapper = mapper;
        loadPersistedSettings();
        loadDismissedPaths();
        scanLocalVideos();
    }

    private Path dismissedFilePath() {
        return Paths.get(props.getDataDir(), "bo_dem", "dismissed_jobs.json").toAbsolutePath().normalize();
    }

    private void loadDismissedPaths() {
        Path f = dismissedFilePath();
        if (Files.isRegularFile(f)) {
            try {
                List<String> list = mapper.readValue(f.toFile(), new TypeReference<>() {});
                if (list != null) dismissedPaths.addAll(list);
            } catch (Exception ignored) {}
        }
    }

    private void saveDismissedPaths() {
        try {
            Path f = dismissedFilePath();
            Files.createDirectories(f.getParent());
            mapper.writeValue(f.toFile(), new ArrayList<>(dismissedPaths));
        } catch (Exception e) {
            appLog.warn("Scan", "Không lưu được danh sách video đã bỏ qua: " + e.getMessage());
        }
    }

    private static String normalizePathKey(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return "";
        return Paths.get(rawPath).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
    }

    private Path settingsFilePath() {
        return Paths.get(props.getDataDir(), "cai_dat.json").toAbsolutePath().normalize();
    }

    private void loadPersistedSettings() {
        Path f = settingsFilePath();
        if (Files.exists(f)) {
            try {
                StudioSettings loaded = mapper.readValue(f.toFile(), StudioSettings.class);
                if (loaded != null) {
                    this.settings = sanitizeSettings(loaded);
                }
            } catch (Exception e) {
                appLog.warn("Settings", "Không đọc được cai_dat.json, dùng mặc định: " + e.getMessage());
            }
        }
    }

    private StudioSettings sanitizeSettings(StudioSettings s) {
        if (s == null) return new StudioSettings();
        s.setChunkSize(Math.max(10, s.getChunkSize()));
        s.setTimeoutSec(Math.max(10, s.getTimeoutSec()));
        s.setOriginalVolume(Math.max(0, Math.min(100, s.getOriginalVolume())));
        s.setDuckingPercent(Math.max(0, Math.min(100, s.getDuckingPercent())));
        double speed = Double.isFinite(s.getVoiceSpeed()) && s.getVoiceSpeed() > 0 ? s.getVoiceSpeed() : 1.0;
        s.setVoiceSpeed(Math.max(0.5, Math.min(2.0, speed)));
        s.setVoicePitchHz(Math.max(-25, Math.min(25, s.getVoicePitchHz())));
        double maxSync = Double.isFinite(s.getMaxSyncSpeed()) && s.getMaxSyncSpeed() >= 1.0 ? s.getMaxSyncSpeed() : 1.4;
        s.setMaxSyncSpeed(Math.max(1.0, Math.min(2.0, maxSync)));
        double gap = Double.isFinite(s.getSilenceGapSec()) && s.getSilenceGapSec() >= 0 ? s.getSilenceGapSec() : 0.15;
        s.setSilenceGapSec(Math.max(0.0, Math.min(2.0, gap)));
        s.setTtsThreads(Math.max(1, Math.min(8, s.getTtsThreads() > 0 ? s.getTtsThreads() : 2)));
        s.setFontSize(Math.max(12, Math.min(120, s.getFontSize() > 0 ? s.getFontSize() : 52)));
        s.setPosY(Math.max(10, Math.min(98, s.getPosY() > 0 ? s.getPosY() : 88)));
        s.setSubOutlineWidth(Math.max(0, Math.min(8, s.getSubOutlineWidth())));
        if (s.getRoleVoiceMap() == null) s.setRoleVoiceMap(new LinkedHashMap<>());
        int bx = Math.max(0, Math.min(99, s.getBlurX()));
        int by = Math.max(0, Math.min(99, s.getBlurY()));
        int bw = Math.max(1, Math.min(100 - bx, s.getBlurW() > 0 ? s.getBlurW() : 84));
        int bh = Math.max(1, Math.min(100 - by, s.getBlurH() > 0 ? s.getBlurH() : 12));
        s.setBlurX(bx);
        s.setBlurY(by);
        s.setBlurW(bw);
        s.setBlurH(bh);

        s.setBgAfterSepVolume(Math.max(0, Math.min(150, s.getBgAfterSepVolume())));
        s.setBgmVolume(Math.max(0, Math.min(100, s.getBgmVolume())));
        s.setBgmSlots(padSlots(s.getBgmSlots()));
        double rot = Double.isFinite(s.getRotateDeg()) ? s.getRotateDeg() : 0.0;
        s.setRotateDeg(Math.max(-5.0, Math.min(5.0, rot)));
        s.setBrightness(Math.max(-30, Math.min(30, s.getBrightness())));
        s.setContrast(Math.max(70, Math.min(150, s.getContrast() > 0 ? s.getContrast() : 100)));
        s.setSaturation(Math.max(60, Math.min(160, s.getSaturation() > 0 ? s.getSaturation() : 100)));
        s.setLogoSlots(padSlots(s.getLogoSlots()));
        s.setLogoSize(Math.max(4, Math.min(45, s.getLogoSize() > 0 ? s.getLogoSize() : 12)));
        s.setLogoX(Math.max(0, Math.min(90, s.getLogoX())));
        s.setLogoY(Math.max(0, Math.min(90, s.getLogoY())));
        double delay = Double.isFinite(s.getLogoDelaySec()) && s.getLogoDelaySec() >= 0 ? s.getLogoDelaySec() : 0.0;
        s.setLogoDelaySec(delay);
        s.setExternalWatchDir(s.getExternalWatchDir() != null ? s.getExternalWatchDir().trim() : "");
        return s;
    }

    private static List<String> padSlots(List<String> raw) {
        List<String> out = new ArrayList<>(4);
        if (raw != null) {
            for (int i = 0; i < 4 && i < raw.size(); i++) {
                out.add(raw.get(i) != null ? raw.get(i) : "");
            }
        }
        while (out.size() < 4) out.add("");
        return out;
    }

    @GetMapping("/logs")
    public List<AppLogService.LogEntry> getRecentLogs() {
        return appLog.getRecentLogs();
    }

    @GetMapping(value = "/logs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLogs() {
        return appLog.subscribe();
    }

    @GetMapping("/models/whisper")
    public Map<String, Object> getWhisperModels() {
        return whisperService.getModelStatus();
    }

    @GetMapping("/settings")
    public StudioSettings getSettings() {
        return settings;
    }

    @PostMapping("/settings")
    public StudioSettings saveSettings(@RequestBody StudioSettings updated) {
        StudioSettings clean = sanitizeSettings(updated);
        this.settings = clean;
        try {
            Path f = settingsFilePath();
            Files.createDirectories(f.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(f.toFile(), clean);
        } catch (Exception e) {
            appLog.warn("Settings", "Lỗi lưu cai_dat.json: " + e.getMessage());
        }
        return this.settings;
    }

    @PostMapping("/ai/test-key")
    public Map<String, Object> testGeminiKey(@RequestBody(required = false) Map<String, String> body) throws Exception {
        String key = body != null ? body.get("apiKey") : null;
        if (key == null || key.isBlank()) {
            if (settings.getGeminiApiKeys() != null && !settings.getGeminiApiKeys().isBlank()) {
                key = settings.getGeminiApiKeys().split("[\\r\\n,;]+")[0].trim();
            } else {
                key = settings.getGeminiApiKey();
            }
        }
        String model = (body != null && body.get("model") != null && !body.get("model").isBlank())
                ? body.get("model") : settings.getModel();
        return translationService.testGeminiApiKey(key, model);
    }

    @GetMapping("/accounts")
    public List<GoogleAccount> listAccounts() {
        return cdpService.listAccounts();
    }

    @GetMapping("/accounts/environment")
    public Map<String, Object> getAccountEnvironment() {
        return cdpService.getDesktopEnvironment();
    }

    @PostMapping("/accounts/{id}/login")
    public GoogleAccount openLogin(@PathVariable String id) throws Exception {
        return cdpService.openLoginBrowser(id, false);
    }

    @PostMapping("/accounts/{id}/headless")
    public GoogleAccount switchHeadless(@PathVariable String id) throws Exception {
        return cdpService.openLoginBrowser(id, true);
    }

    @PostMapping("/accounts/{id}/check")
    public GoogleAccount checkAccount(@PathVariable String id) {
        return cdpService.checkAccountStatus(id);
    }

    @PostMapping("/accounts/{id}/stop")
    public GoogleAccount stopAccount(@PathVariable String id) {
        return cdpService.stopAccountBrowser(id);
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "Không tìm thấy tài nguyên";
        return ResponseEntity.status(404).body(Map.of("error", msg));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "Yêu cầu không hợp lệ";
        return ResponseEntity.status(400).body(Map.of("error", msg));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> handleConflictOrState(IllegalStateException ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "Trạng thái không hợp lệ";
        if (msg.contains("đang được xử lý")) {
            appLog.warn("API", msg);
            return ResponseEntity.status(409).body(Map.of("error", msg));
        }
        appLog.error("API", "Lỗi trạng thái API", ex);
        return ResponseEntity.status(500).body(Map.of("error", msg));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleAsyncDisconnect(AsyncRequestNotUsableException ignored) {
        // Benign SSE/streaming client disconnect when browser tab closes or refreshes
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleError(Exception ex) {
        if (isClientDisconnect(ex)) {
            return null;
        }
        appLog.error("API", "Lỗi xử lý yêu cầu API", ex);
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        return ResponseEntity.status(500).body(Map.of("error", msg));
    }

    private static boolean isClientDisconnect(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof AsyncRequestNotUsableException) return true;
            String cls = cur.getClass().getSimpleName();
            if ("ClientAbortException".equals(cls)) return true;
            if (cur instanceof IOException && cur.getMessage() != null) {
                String m = cur.getMessage().toLowerCase(Locale.ROOT);
                if (m.contains("aborted") || m.contains("broken pipe") || m.contains("connection reset by peer")) {
                    return true;
                }
            }
        }
        return false;
    }

    @GetMapping("/jobs")
    public List<VideoJob> listJobs() {
        scanLocalVideos();
        synchronized (jobs) {
            return new ArrayList<>(jobs.values());
        }
    }

    @PostMapping("/jobs/scan")
    public List<VideoJob> scanJobsEndpoint() {
        dismissedPaths.clear();
        saveDismissedPaths();
        scanLocalVideos();
        synchronized (jobs) {
            return new ArrayList<>(jobs.values());
        }
    }

    @PostMapping("/jobs/sync-folder")
    public Map<String, Object> syncExternalFolder(@RequestBody(required = false) Map<String, String> body) {
        String raw = body != null && body.get("path") != null ? body.get("path").trim() : settings.getExternalWatchDir();
        String normDir = "";
        if (raw != null && !raw.isBlank()) {
            Path p = Paths.get(raw).toAbsolutePath().normalize();
            if (!Files.isDirectory(p)) {
                throw new IllegalArgumentException("Thư mục đồng bộ không tồn tại: " + raw);
            }
            normDir = p.toString();
            String prefixKey = normalizePathKey(normDir);
            dismissedPaths.removeIf(k -> k.startsWith(prefixKey));
            saveDismissedPaths();
        }
        settings.setExternalWatchDir(normDir);
        saveSettings(settings);

        int before = jobs.size();
        scanLocalVideos();
        List<VideoJob> current;
        synchronized (jobs) {
            current = new ArrayList<>(jobs.values());
        }
        int added = Math.max(0, current.size() - before);
        appLog.info("Scan", normDir.isEmpty()
                ? "Đã xóa liên kết thư mục đồng bộ ngoài."
                : ("Đồng bộ thư mục ngoài '" + normDir + "': nạp thêm " + added + " video."));
        return Map.of(
                "externalWatchDir", normDir,
                "addedCount", added,
                "jobs", current
        );
    }

    @DeleteMapping("/jobs/{id}")
    public Map<String, Object> deleteJob(
            @PathVariable String id,
            @RequestParam(value = "deleteFile", defaultValue = "false") boolean deleteFile
    ) {
        VideoJob job = requireJob(id);
        Future<?> fut = runningTasks.remove(id);
        if (fut != null) {
            fut.cancel(true);
        }
        runningJobs.remove(id);
        List<SseEmitter> list = emitters.remove(id);
        if (list != null) {
            for (SseEmitter em : list) {
                try { em.complete(); } catch (Exception ignored) {}
            }
        }
        jobs.remove(id);
        String key = normalizePathKey(job.getInputPath());
        if (!key.isEmpty()) {
            dismissedPaths.add(key);
            saveDismissedPaths();
        }
        if (deleteFile && job.getInputPath() != null) {
            try {
                Path phimDir = Paths.get(props.getDataDir(), "phim").toAbsolutePath().normalize();
                Path target = Paths.get(job.getInputPath()).toAbsolutePath().normalize();
                if (target.startsWith(phimDir)) {
                    Files.deleteIfExists(target);
                }
            } catch (Exception ignored) {}
        }
        appLog.info("Queue", "Đã xóa video khỏi hàng đợi: " + job.getFileName() + " (ID: " + id + ")");
        return Map.of("deleted", true, "id", id);
    }

    @DeleteMapping("/jobs")
    public Map<String, Object> clearAllJobs() {
        int count;
        synchronized (jobs) {
            count = jobs.size();
            for (String id : new ArrayList<>(jobs.keySet())) {
                Future<?> fut = runningTasks.remove(id);
                if (fut != null) fut.cancel(true);
                runningJobs.remove(id);
                List<SseEmitter> list = emitters.remove(id);
                if (list != null) {
                    for (SseEmitter em : list) {
                        try { em.complete(); } catch (Exception ignored) {}
                    }
                }
                VideoJob j = jobs.get(id);
                if (j != null) {
                    String key = normalizePathKey(j.getInputPath());
                    if (!key.isEmpty()) dismissedPaths.add(key);
                }
            }
            jobs.clear();
        }
        saveDismissedPaths();
        appLog.info("Queue", "Đã xóa toàn bộ " + count + " video khỏi hàng đợi.");
        return Map.of("cleared", count);
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<VideoJob> getJob(@PathVariable String id) {
        VideoJob job = jobs.get(id);
        return job != null ? ResponseEntity.ok(job) : ResponseEntity.notFound().build();
    }

    @PostMapping("/jobs/{id}/srt")
    public VideoJob attachSrt(
            @PathVariable String id,
            @RequestParam(value = "srt", required = false) MultipartFile srt
    ) throws Exception {
        VideoJob job = requireJob(id);
        if (srt == null || srt.isEmpty()) {
            throw new IllegalArgumentException("Vui lòng chọn file .srt hợp lệ (không được để trống).");
        }
        String srtText = new String(srt.getBytes(), StandardCharsets.UTF_8);
        List<SubtitleSegment> segs = subtitleService.parseSrt(srtText);
        job.setSegments(segs);
        job.setStatus("Đã nạp SRT (" + segs.size() + " câu)");
        appLog.info("Job-" + id, "Đã đính kèm file .srt (" + segs.size() + " câu)");
        return job;
    }

    @PutMapping("/jobs/{id}/segments")
    public VideoJob updateSegments(
            @PathVariable String id,
            @RequestBody List<SubtitleSegment> updatedSegments
    ) {
        VideoJob job = requireJob(id);
        if (updatedSegments == null) {
            throw new IllegalArgumentException("Danh sách phụ đề không hợp lệ.");
        }
        job.setSegments(updatedSegments);
        translationService.saveCheckpoint(id, updatedSegments);
        job.setStatus("Đã lưu chỉnh sửa (" + updatedSegments.size() + " câu)");
        appLog.info("Job-" + id, "Đã lưu chỉnh sửa phụ đề / phân vai (" + updatedSegments.size() + " câu)");
        return job;
    }

    public List<VideoJob> enqueueExternalVideos(List<Path> files) throws IOException {
        Path phimDir = Paths.get(props.getDataDir(), "phim").toAbsolutePath().normalize();
        Files.createDirectories(phimDir);
        Path repoRoot = Paths.get(props.getDataDir(), "kho_phim").toAbsolutePath().normalize();

        List<String> expectedKeys = new ArrayList<>();
        for (Path src : files) {
            if (src == null || !Files.isRegularFile(src)) continue;
            Path normSrc = src.toAbsolutePath().normalize();
            String baseName = normSrc.getFileName().toString();
            String targetName = baseName;
            if (normSrc.startsWith(repoRoot) && normSrc.getParent() != null && !normSrc.getParent().equals(repoRoot)) {
                String folder = normSrc.getParent().getFileName().toString();
                if (!baseName.startsWith(folder)) {
                    targetName = folder + " - " + baseName;
                }
            }
            if (targetName.length() > 140) {
                targetName = targetName.substring(0, 130) + ".mp4";
            }
            Path dest = phimDir.resolve(targetName).normalize();
            if (!Files.exists(dest)) {
                try {
                    Files.createLink(dest, normSrc);
                } catch (Exception e) {
                    Files.copy(normSrc, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            String key = normalizePathKey(dest.toString());
            dismissedPaths.remove(key);
            expectedKeys.add(key);
        }
        saveDismissedPaths();
        scanLocalVideos();

        List<VideoJob> added = new ArrayList<>();
        synchronized (jobs) {
            for (VideoJob j : jobs.values()) {
                if (expectedKeys.contains(normalizePathKey(j.getInputPath()))) {
                    added.add(j);
                }
            }
        }
        return added;
    }

    private void scanLocalVideos() {
        Path phimDir = Paths.get(props.getDataDir(), "phim").toAbsolutePath().normalize();
        Path outDir = Paths.get(props.getDataDir(), "xuat").toAbsolutePath().normalize();
        synchronized (jobs) {
            Set<String> existingPaths = new HashSet<>();
            for (VideoJob j : jobs.values()) {
                if (j.getInputPath() != null) {
                    existingPaths.add(normalizePathKey(j.getInputPath()));
                }
            }
            if (Files.isDirectory(phimDir)) {
                scanDirectoryIntoJobs(phimDir, phimDir, outDir, existingPaths, 1, false);
            }
            String ext = settings != null ? settings.getExternalWatchDir() : "";
            if (ext != null && !ext.isBlank()) {
                Path extDir = Paths.get(ext).toAbsolutePath().normalize();
                if (Files.isDirectory(extDir) && !extDir.equals(phimDir) && !extDir.equals(outDir)) {
                    scanDirectoryIntoJobs(extDir, extDir, outDir, existingPaths, 3, true);
                }
            }
        }
    }

    private void scanDirectoryIntoJobs(Path baseDir, Path sourceRoot, Path outDir,
                                       Set<String> existingPaths, int maxDepth, boolean includeParentPrefix) {
        List<Path> candidates;
        try (Stream<Path> stream = Files.walk(baseDir, maxDepth)) {
            candidates = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        String lower = n.toLowerCase(Locale.ROOT);
                        return !n.startsWith(".") && !lower.endsWith(".part.mp4") && isVideoFile(n);
                    })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        } catch (Exception e) {
            appLog.warn("Scan", "Không quét được thư mục " + baseDir + ": " + e.getMessage());
            return;
        }
        for (Path p : candidates) {
            Path norm = p.toAbsolutePath().normalize();
            String key = normalizePathKey(norm.toString());
            if (existingPaths.contains(key) || dismissedPaths.contains(key)) {
                continue;
            }
            String fileName = norm.getFileName().toString();
            String id;
            String displayName;
            Matcher m = UPLOADED_PREFIX.matcher(fileName);
            if (!includeParentPrefix && m.matches()) {
                id = m.group(1).toLowerCase(Locale.ROOT);
                displayName = m.group(2);
            } else {
                id = includeParentPrefix ? shortSha256(norm.toString()) : shortSha256(fileName);
                displayName = fileName;
                if (includeParentPrefix && norm.getParent() != null && !norm.getParent().equals(sourceRoot)) {
                    String folder = norm.getParent().getFileName().toString();
                    if (!fileName.startsWith(folder)) {
                        displayName = folder + " - " + fileName;
                    }
                }
            }
            while (jobs.containsKey(id)) {
                id = UUID.randomUUID().toString().substring(0, 8);
            }

            VideoJob job = new VideoJob(id, displayName, norm.toString());
            List<SubtitleSegment> checkpoint = translationService.loadCheckpoint(id);
            if (!checkpoint.isEmpty()) {
                job.setSegments(checkpoint);
                job.setStatus("Đã khôi phục bản dịch (" + checkpoint.size() + " câu)");
                job.setProgress(65);
            } else {
                int dot = fileName.lastIndexOf('.');
                String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
                Path siblingSrt = norm.getParent().resolve(stem + ".srt");
                if (Files.isRegularFile(siblingSrt)) {
                    try {
                        String srtText = Files.readString(siblingSrt, StandardCharsets.UTF_8);
                        List<SubtitleSegment> segs = subtitleService.parseSrt(srtText);
                        if (!segs.isEmpty()) {
                            job.setSegments(segs);
                            job.setStatus("Đã nạp SRT (" + segs.size() + " câu)");
                        }
                    } catch (Exception ignored) {}
                }
            }
            Path dubbedOut = outDir.resolve(id + "_dubbed.mp4");
            if (Files.isRegularFile(dubbedOut)) {
                job.setOutputPath(dubbedOut.toString());
                job.setProgress(100);
                job.setStatus("Hoàn thành xuất video");
            }
            jobs.put(id, job);
            existingPaths.add(key);
            appLog.info("Scan", "Đã nạp tự động video từ " + (includeParentPrefix ? "thư mục ngoài" : "du_lieu/phim")
                    + ": " + displayName + " (ID: " + id + ")");
        }
    }

    private static boolean isVideoFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : VIDEO_EXTENSIONS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    private static String shortSha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return UUID.randomUUID().toString().substring(0, 8);
        }
    }

    @PostMapping("/jobs/upload")
    public VideoJob uploadVideo(
            @RequestParam(value = "video", required = false) MultipartFile video,
            @RequestParam(value = "srt", required = false) MultipartFile srt
    ) throws Exception {
        if (video == null || video.isEmpty()) {
            throw new IllegalArgumentException("Vui lòng chọn file video hợp lệ (không được để trống).");
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        Path uploadDir = Paths.get(props.getDataDir(), "phim").toAbsolutePath().normalize();
        Files.createDirectories(uploadDir);

        String originalName = Objects.requireNonNullElse(video.getOriginalFilename(), "video.mp4");
        String displayName = Paths.get(originalName).getFileName().toString();
        String safeFileName = displayName.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safeFileName.isBlank() || ".".equals(safeFileName) || "..".equals(safeFileName)) {
            safeFileName = "video.mp4";
        }
        Path videoPath = uploadDir.resolve(id + "_" + safeFileName).normalize();
        if (!videoPath.startsWith(uploadDir)) {
            throw new IllegalArgumentException("Tên file không hợp lệ.");
        }
        video.transferTo(videoPath);

        VideoJob job = new VideoJob(id, displayName, videoPath.toAbsolutePath().toString());
        dismissedPaths.remove(normalizePathKey(job.getInputPath()));
        if (srt != null && !srt.isEmpty()) {
            String srtText = new String(srt.getBytes(), StandardCharsets.UTF_8);
            job.setSegments(subtitleService.parseSrt(srtText));
            job.setStatus("Đã nạp SRT (" + job.getSegments().size() + " câu)");
        }
        jobs.put(id, job);
        appLog.info("Job-" + id, "Đã tải lên video: " + displayName + " (" + job.getSegments().size() + " câu SRT)");
        return job;
    }

    @GetMapping(value = "/jobs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(@PathVariable String id) {
        SseEmitter emitter = new SseEmitter(0L);
        List<SseEmitter> list = emitters.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        emitter.onError(e -> list.remove(emitter));
        return emitter;
    }

    @PostMapping("/jobs/{id}/extract-translate")
    public Map<String, Object> extractAndTranslate(@PathVariable String id) {
        VideoJob job = requireJob(id);
        acquireJobExecution(id);
        Future<?> fut = executor.submit(() -> {
            try {
                runExtractAndTranslate(job, false);
            } finally {
                runningTasks.remove(id);
                runningJobs.remove(id);
            }
        });
        runningTasks.put(id, fut);
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/re-extract")
    public Map<String, Object> reExtractAndTranslate(@PathVariable String id) {
        VideoJob job = requireJob(id);
        acquireJobExecution(id);
        Future<?> fut = executor.submit(() -> {
            try {
                job.setSegments(new ArrayList<>());
                try {
                    Files.deleteIfExists(Paths.get(props.getDataDir(), "bo_dem", job.getId() + "_translated.json"));
                } catch (IOException ignored) {}
                runExtractAndTranslate(job, true);
            } finally {
                runningTasks.remove(id);
                runningJobs.remove(id);
            }
        });
        runningTasks.put(id, fut);
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/retry-missed")
    public Map<String, Object> retryMissed(@PathVariable String id) {
        VideoJob job = requireJob(id);
        acquireJobExecution(id);
        Future<?> fut = executor.submit(() -> {
            try {
                emit(job, "Đang quét & dịch bù câu sót...", 45);
                int fixed = translationService.retryMissedSegments(
                        job.getSegments(), settings, job.getFileName(), msg -> emit(job, msg, 55));
                translationService.saveCheckpoint(job.getId(), job.getSegments());
                long totalOk = job.getSegments().stream().filter(SubtitleSegment::isTranslatedOk).count();
                job.setStatus("Đã dịch bù +" + fixed + " câu (" + totalOk + "/" + job.getSegments().size() + ")");
                emit(job, "Hoàn tất Quét Bù Câu Sót! (+" + fixed + " câu)", 65);
            } catch (Exception e) {
                appLog.error("Job-" + job.getId(), "Quét bù câu sót thất bại", e);
                job.setStatus("Lỗi: " + e.getMessage());
                emit(job, "LỖI: " + e.getMessage(), job.getProgress());
            } finally {
                runningTasks.remove(id);
                runningJobs.remove(id);
            }
        });
        runningTasks.put(id, fut);
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/export")
    public Map<String, Object> exportVideo(@PathVariable String id) {
        VideoJob job = requireJob(id);
        acquireJobExecution(id);
        Future<?> fut = executor.submit(() -> {
            try {
                runVoiceAndExport(job);
            } finally {
                runningTasks.remove(id);
                runningJobs.remove(id);
            }
        });
        runningTasks.put(id, fut);
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/auto")
    public Map<String, Object> runAutoPipeline(@PathVariable String id) {
        VideoJob job = requireJob(id);
        acquireJobExecution(id);
        Future<?> fut = executor.submit(() -> {
            try {
                if (runExtractAndTranslate(job)) {
                    runVoiceAndExport(job);
                }
            } finally {
                runningTasks.remove(id);
                runningJobs.remove(id);
            }
        });
        runningTasks.put(id, fut);
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/cancel")
    public VideoJob cancelJob(@PathVariable String id) {
        VideoJob job = requireJob(id);
        Future<?> fut = runningTasks.remove(id);
        if (fut != null) {
            fut.cancel(true);
        }
        runningJobs.remove(id);
        job.setStatus("Đã dừng theo yêu cầu");
        emit(job, "Đã dừng xử lý theo yêu cầu.", job.getProgress());
        return job;
    }

    @GetMapping("/jobs/{id}/video")
    public ResponseEntity<Resource> streamVideo(
            @PathVariable String id,
            @RequestParam(value = "type", required = false) String type
    ) throws Exception {
        VideoJob job = requireJob(id);
        String targetPath;
        if ("input".equalsIgnoreCase(type)) {
            targetPath = job.getInputPath();
        } else if ("output".equalsIgnoreCase(type)) {
            targetPath = job.getOutputPath();
        } else {
            targetPath = (job.getOutputPath() != null && Files.exists(Paths.get(job.getOutputPath())))
                    ? job.getOutputPath() : job.getInputPath();
        }
        if (targetPath == null) return ResponseEntity.notFound().build();
        Path p = Paths.get(targetPath);
        if (!Files.exists(p)) return ResponseEntity.notFound().build();

        String probed = Files.probeContentType(p);
        MediaType mediaType = (probed != null && probed.startsWith("video/"))
                ? MediaType.parseMediaType(probed)
                : MediaType.parseMediaType("video/mp4");

        return ResponseEntity.ok()
                .contentType(mediaType)
                .body(new FileSystemResource(p));
    }

    @GetMapping("/jobs/{id}/download")
    public ResponseEntity<Resource> downloadOutput(@PathVariable String id) {
        VideoJob job = requireJob(id);
        if (job.getOutputPath() == null) return ResponseEntity.notFound().build();
        Path p = Paths.get(job.getOutputPath());
        if (!Files.exists(p)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + p.getFileName() + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(p));
    }

    @GetMapping(value = "/jobs/{id}/srt", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> downloadSrt(@PathVariable String id) {
        VideoJob job = requireJob(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + id + "_vi.srt\"")
                .body(subtitleService.toSrt(job.getSegments(), true, settings.isKeepRoleTagInSrt()));
    }

    @GetMapping("/tts/voices")
    public List<VoiceCatalogService.VoicePreset> listVoices() {
        return voiceCatalog.listVoices();
    }

    @PostMapping("/assets/upload")
    public Map<String, Object> uploadAsset(
            @RequestParam(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "kind", defaultValue = "logo") String kind
    ) throws Exception {
        String cleanKind = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("bgm", "logo", "frame").contains(cleanKind)) {
            throw new IllegalArgumentException("Loại tài nguyên không hợp lệ (chỉ hỗ trợ bgm, logo, frame).");
        }
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Vui lòng chọn tệp hợp lệ (không được để trống).");
        }
        Path dir = Paths.get(props.getDataDir(), "tai_nguyen", cleanKind).toAbsolutePath().normalize();
        Files.createDirectories(dir);

        String orig = Paths.get(Objects.requireNonNullElse(file.getOriginalFilename(), cleanKind + ".bin"))
                .getFileName().toString();
        String safe = orig.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isBlank() || ".".equals(safe) || "..".equals(safe)) {
            safe = cleanKind + ".bin";
        }
        String savedName = UUID.randomUUID().toString().substring(0, 8) + "_" + safe;
        Path dest = dir.resolve(savedName).normalize();
        if (!dest.startsWith(dir)) {
            throw new IllegalArgumentException("Tên file không hợp lệ.");
        }
        file.transferTo(dest);

        String url = "/api/assets/file?kind=" + cleanKind + "&name=" + savedName;
        appLog.info("Asset", "Đã tải lên " + cleanKind + ": " + orig + " -> " + savedName);
        return Map.of(
                "kind", cleanKind,
                "fileName", orig,
                "savedName", savedName,
                "path", dest.toAbsolutePath().toString(),
                "url", url
        );
    }

    @GetMapping("/assets/file")
    public ResponseEntity<Resource> serveAsset(
            @RequestParam("kind") String kind,
            @RequestParam("name") String name
    ) throws Exception {
        String cleanKind = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("bgm", "logo", "frame").contains(cleanKind) || name == null || name.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        Path baseDir = Paths.get(props.getDataDir(), "tai_nguyen", cleanKind).toAbsolutePath().normalize();
        Path resolved = baseDir.resolve(Paths.get(name).getFileName().toString()).normalize();
        if (!resolved.startsWith(baseDir) || !Files.isRegularFile(resolved)) {
            return ResponseEntity.notFound().build();
        }
        String probed = Files.probeContentType(resolved);
        MediaType mt = probed != null ? MediaType.parseMediaType(probed) : guessAssetMediaType(resolved);
        return ResponseEntity.ok().contentType(mt).body(new FileSystemResource(resolved));
    }

    private static MediaType guessAssetMediaType(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return MediaType.IMAGE_PNG;
        if (n.endsWith(".webp")) return MediaType.parseMediaType("image/webp");
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return MediaType.IMAGE_JPEG;
        if (n.endsWith(".mp3")) return MediaType.parseMediaType("audio/mpeg");
        if (n.endsWith(".wav")) return MediaType.parseMediaType("audio/wav");
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    @PostMapping("/tts/preview")
    public ResponseEntity<byte[]> previewTts(@RequestBody(required = false) Map<String, Object> body) throws Exception {
        String text = body != null && body.get("text") != null ? String.valueOf(body.get("text")) : null;
        String voiceOverride = body != null && body.get("voiceId") != null ? String.valueOf(body.get("voiceId")) : null;
        Double speedOverride = parseNullableDouble(body != null ? body.get("speed") : null);
        Integer pitchOverride = parseNullableInt(body != null ? body.get("pitchHz") : null);

        byte[] audio = voiceoverService.synthesizePreview(text, voiceOverride, speedOverride, pitchOverride, settings);
        String effectiveVoice = (voiceOverride != null && !voiceOverride.isBlank()) ? voiceOverride : settings.getVoiceId();
        boolean isPiper = "piper".equals(settings.getVoiceEngine()) || VoiceoverService.isPiperVoiceRef(effectiveVoice);
        MediaType audioType = isPiper
                ? MediaType.parseMediaType("audio/wav")
                : MediaType.parseMediaType("audio/mpeg");
        return ResponseEntity.ok()
                .contentType(audioType)
                .body(audio);
    }

    private static Double parseNullableDouble(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.doubleValue();
        try {
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseNullableInt(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try {
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void acquireJobExecution(String id) {
        if (!runningJobs.add(id)) {
            throw new IllegalStateException("Video này đang được xử lý, vui lòng đợi hoàn tất.");
        }
    }

    private boolean runExtractAndTranslate(VideoJob job) {
        return runExtractAndTranslate(job, false);
    }

    private boolean runExtractAndTranslate(VideoJob job, boolean forceReextract) {
        try {
            String subMode = settings.getSubtitleMode() != null ? settings.getSubtitleMode() : "auto";
            if ("srt_translated".equals(subMode)) {
                if (job.getSegments().isEmpty()) {
                    throw new IllegalStateException("Chế độ srt_translated yêu cầu đính kèm tệp .srt đã dịch trước.");
                }
                for (SubtitleSegment seg : job.getSegments()) {
                    if (seg.getTranslated() == null || seg.getTranslated().isBlank()) {
                        seg.setTranslated(seg.getChu());
                    }
                    seg.setTranslatedOk(true);
                }
                translationService.saveCheckpoint(job.getId(), job.getSegments());
                job.setStatus("Đã nạp SRT bản dịch (" + job.getSegments().size() + " câu)");
                emit(job, "Đã nạp sẵn bản dịch SRT (" + job.getSegments().size() + " câu)!", 65);
                return true;
            }

            emit(job, forceReextract ? "Đang tách lại phụ đề chuẩn..." : "Đang tách phụ đề...", 15);
            if (forceReextract || job.getSegments().isEmpty()) {
                List<SubtitleSegment> extracted = subtitleService.extractSubtitles(
                        job.getId(), Paths.get(job.getInputPath()), settings, forceReextract,
                        msg -> emit(job, msg, 25));
                job.setSegments(extracted);
            }
            if (settings.isSkipAiTranslate()) {
                for (SubtitleSegment seg : job.getSegments()) {
                    if (seg.getTranslated() == null || seg.getTranslated().isBlank()) {
                        seg.setTranslated(seg.getChu());
                    }
                    seg.setTranslatedOk(true);
                }
                translationService.saveCheckpoint(job.getId(), job.getSegments());
                job.setStatus("Giữ nguyên phụ đề gốc (" + job.getSegments().size() + " câu · Offline)");
                emit(job, "Bỏ qua dịch AI — giữ nguyên phụ đề gốc!", 65);
                return true;
            }
            emit(job, "Đã có " + job.getSegments().size() + " câu. Đang dịch qua " + settings.getAiProvider() + "...", 40);
            translationService.translateSegments(job.getSegments(), settings, job.getFileName(),
                    Paths.get(job.getInputPath()), msg -> emit(job, msg, 55));
            translationService.saveCheckpoint(job.getId(), job.getSegments());
            long okCount = job.getSegments().stream().filter(SubtitleSegment::isTranslatedOk).count();
            job.setStatus("Đã dịch xong (" + okCount + "/" + job.getSegments().size() + " câu)");
            emit(job, "Hoàn tất Tách & Dịch Sub!", 65);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            job.setStatus("Đã dừng theo yêu cầu");
            emit(job, "Đã dừng Tách & Dịch Sub.", job.getProgress());
            return false;
        } catch (Exception e) {
            appLog.error("Job-" + job.getId(), "Tách & Dịch Sub thất bại", e);
            job.setStatus("Lỗi: " + e.getMessage());
            emit(job, "LỖI: " + e.getMessage(), job.getProgress());
            return false;
        }
    }

    private void runVoiceAndExport(VideoJob job) {
        try {
            Path voiceTrack = null;
            if (settings.isVoiceoverEnabled()) {
                emit(job, "Đang tạo giọng lồng tiếng (" + settings.getDubbingMode() + " / " + settings.getVoiceEngine() + ")...", 75);
                voiceTrack = voiceoverService.buildFullVoiceoverTrack(
                        job.getId(), job.getSegments(), settings, msg -> emit(job, msg, 82));
            }
            emit(job, "Đang render & ghép âm thanh hậu kỳ bằng FFmpeg...", 90);
            Path outMp4 = videoRenderService.renderVideo(
                    job.getId(), Paths.get(job.getInputPath()), job.getSegments(),
                    voiceTrack, settings, msg -> emit(job, msg, 95));
            job.setOutputPath(outMp4.toAbsolutePath().toString());
            job.setStatus("Hoàn thành xuất video");
            emit(job, "Hoàn tất xuất video: " + outMp4.getFileName(), 100);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            job.setStatus("Đã dừng theo yêu cầu");
            emit(job, "Đã dừng Xuất Video.", job.getProgress());
        } catch (Exception e) {
            appLog.error("Job-" + job.getId(), "Xuất video thất bại", e);
            job.setStatus("Lỗi xuất: " + e.getMessage());
            emit(job, "LỖI XUẤT: " + e.getMessage(), job.getProgress());
        }
    }

    private void emit(VideoJob job, String message, int progress) {
        job.setProgress(progress);
        job.setLastMessage(message);
        appLog.info("Job-" + job.getId(), "[" + progress + "%] " + message);
        List<SseEmitter> list = emitters.getOrDefault(job.getId(), List.of());
        for (SseEmitter em : list) {
            try {
                em.send(Map.of("progress", progress, "message", message, "status", job.getStatus()));
            } catch (Exception e) {
                list.remove(em);
                em.complete();
            }
        }
    }

    private VideoJob requireJob(String id) {
        VideoJob job = jobs.get(id);
        if (job == null) throw new NoSuchElementException("Không tìm thấy job " + id);
        return job;
    }
}
