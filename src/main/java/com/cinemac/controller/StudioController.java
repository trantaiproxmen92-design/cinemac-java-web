package com.cinemac.controller;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.GoogleAccount;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.cinemac.model.VideoJob;
import com.cinemac.service.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;

@RestController
@RequestMapping("/api")
public class StudioController {

    private final CineMacProperties props;
    private final CdpAiStudioService cdpService;
    private final SubtitleService subtitleService;
    private final TranslationService translationService;
    private final VoiceoverService voiceoverService;
    private final VideoRenderService videoRenderService;
    private final WhisperInProcessService whisperService;
    private final AppLogService appLog;

    private final Map<String, VideoJob> jobs = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile StudioSettings settings = new StudioSettings();

    public StudioController(
            CineMacProperties props,
            CdpAiStudioService cdpService,
            SubtitleService subtitleService,
            TranslationService translationService,
            VoiceoverService voiceoverService,
            VideoRenderService videoRenderService,
            WhisperInProcessService whisperService,
            AppLogService appLog
    ) {
        this.props = props;
        this.cdpService = cdpService;
        this.subtitleService = subtitleService;
        this.translationService = translationService;
        this.voiceoverService = voiceoverService;
        this.videoRenderService = videoRenderService;
        this.whisperService = whisperService;
        this.appLog = appLog;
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
        this.settings = updated;
        return this.settings;
    }

    @GetMapping("/accounts")
    public List<GoogleAccount> listAccounts() {
        return cdpService.listAccounts();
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

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleError(Exception ex) {
        appLog.error("API", "Lỗi xử lý yêu cầu API", ex);
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        return ResponseEntity.status(500).body(Map.of("error", msg));
    }

    @GetMapping("/jobs")
    public Collection<VideoJob> listJobs() {
        return jobs.values();
    }

    @GetMapping("/jobs/{id}")
    public ResponseEntity<VideoJob> getJob(@PathVariable String id) {
        VideoJob job = jobs.get(id);
        return job != null ? ResponseEntity.ok(job) : ResponseEntity.notFound().build();
    }

    @PostMapping("/jobs/upload")
    public VideoJob uploadVideo(
            @RequestParam("video") MultipartFile video,
            @RequestParam(value = "srt", required = false) MultipartFile srt
    ) throws Exception {
        String id = UUID.randomUUID().toString().substring(0, 8);
        Path uploadDir = Paths.get(props.getDataDir(), "phim");
        Files.createDirectories(uploadDir);

        String safeName = Objects.requireNonNullElse(video.getOriginalFilename(), "video.mp4");
        Path videoPath = uploadDir.resolve(id + "_" + safeName);
        video.transferTo(videoPath);

        VideoJob job = new VideoJob(id, safeName, videoPath.toAbsolutePath().toString());
        if (srt != null && !srt.isEmpty()) {
            String srtText = new String(srt.getBytes(), StandardCharsets.UTF_8);
            job.setSegments(subtitleService.parseSrt(srtText));
            job.setStatus("Đã nạp SRT (" + job.getSegments().size() + " câu)");
        }
        jobs.put(id, job);
        return job;
    }

    @GetMapping(value = "/jobs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(@PathVariable String id) {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> emitters.getOrDefault(id, List.of()).remove(emitter));
        emitter.onTimeout(() -> emitters.getOrDefault(id, List.of()).remove(emitter));
        return emitter;
    }

    @PostMapping("/jobs/{id}/extract-translate")
    public Map<String, Object> extractAndTranslate(@PathVariable String id) {
        VideoJob job = requireJob(id);
        executor.submit(() -> runExtractAndTranslate(job));
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/export")
    public Map<String, Object> exportVideo(@PathVariable String id) {
        VideoJob job = requireJob(id);
        executor.submit(() -> runVoiceAndExport(job));
        return Map.of("started", true, "jobId", id);
    }

    @PostMapping("/jobs/{id}/auto")
    public Map<String, Object> runAutoPipeline(@PathVariable String id) {
        VideoJob job = requireJob(id);
        executor.submit(() -> {
            if (runExtractAndTranslate(job)) {
                runVoiceAndExport(job);
            }
        });
        return Map.of("started", true, "jobId", id);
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
                .body(subtitleService.toSrt(job.getSegments(), true));
    }

    @PostMapping(value = "/tts/preview", produces = "audio/mpeg")
    public ResponseEntity<byte[]> previewTts(@RequestBody Map<String, String> body) throws Exception {
        String text = body.getOrDefault("text", "Xin chào, đây là giọng đọc thử nghiệm từ CineMac Java Web.");
        byte[] audio = voiceoverService.synthesizePreview(text, settings);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/mpeg"))
                .body(audio);
    }

    private boolean runExtractAndTranslate(VideoJob job) {
        try {
            emit(job, "Đang tách phụ đề...", 15);
            if (job.getSegments().isEmpty()) {
                List<SubtitleSegment> extracted = subtitleService.extractSubtitles(
                        job.getId(), Paths.get(job.getInputPath()), settings,
                        msg -> emit(job, msg, 25));
                job.setSegments(extracted);
            }
            emit(job, "Đã có " + job.getSegments().size() + " câu. Đang dịch qua " + settings.getAiProvider() + "...", 40);
            translationService.translateSegments(job.getSegments(), settings, msg -> emit(job, msg, 55));
            job.setStatus("Đã dịch xong (" + job.getSegments().size() + " câu)");
            emit(job, "Hoàn tất Tách & Dịch Sub!", 65);
            return true;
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
                emit(job, "Đang tạo giọng lồng tiếng (" + settings.getVoiceEngine() + ")...", 75);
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
                em.complete();
            }
        }
    }

    private VideoJob requireJob(String id) {
        VideoJob job = jobs.get(id);
        if (job == null) throw new IllegalArgumentException("Không tìm thấy job " + id);
        return job;
    }
}
