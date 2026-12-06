package com.cinemac;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.GoogleAccount;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.cinemac.model.VideoJob;
import com.cinemac.service.SubtitleService;
import com.cinemac.service.TranslationService;
import com.cinemac.service.VoiceoverService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudioFunctionalTest {

    @TempDir
    static Path sharedTempDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("cinemac.data-dir", () -> sharedTempDir.toAbsolutePath().toString());
        registry.add("cinemac.whisper-preload", () -> "false");
        registry.add("cinemac.whisper-model-dir", () -> "D:/Project/cinemac-java-web/du_lieu/models");
    }

    @Autowired
    private TestRestTemplate rest;

    @org.springframework.boot.test.web.server.LocalServerPort
    private int localPort;

    @Autowired
    private CineMacProperties props;

    @Autowired
    private SubtitleService subtitleService;

    @Autowired
    private TranslationService translationService;

    @Autowired
    private VoiceoverService voiceoverService;

    @Autowired
    private com.cinemac.service.CdpAiStudioService cdpService;

    @Autowired
    private ObjectMapper mapper;

    @Test
    void settingsLogsModelsAndAccountsApiWork() {
        // 1. Settings persistence + sanitization
        StudioSettings bad = new StudioSettings();
        bad.setChunkSize(2);
        bad.setOriginalVolume(250);
        bad.setVoiceSpeed(5.0);
        bad.setBlurX(95);
        bad.setBlurW(50);

        ResponseEntity<StudioSettings> saved = rest.postForEntity("/api/settings", bad, StudioSettings.class);
        assertEquals(HttpStatus.OK, saved.getStatusCode());
        assertNotNull(saved.getBody());
        assertEquals(10, saved.getBody().getChunkSize());
        assertEquals(100, saved.getBody().getOriginalVolume());
        assertEquals(2.0, saved.getBody().getVoiceSpeed());
        assertEquals(5, saved.getBody().getBlurW());

        ResponseEntity<StudioSettings> fetched = rest.getForEntity("/api/settings", StudioSettings.class);
        assertEquals(HttpStatus.OK, fetched.getStatusCode());
        assertEquals(100, fetched.getBody().getOriginalVolume());
        assertTrue(Files.exists(sharedTempDir.resolve("cai_dat.json")));

        // Restore default settings
        rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);

        // 2. Whisper model status & logs
        ResponseEntity<Map> models = rest.getForEntity("/api/models/whisper", Map.class);
        assertEquals(HttpStatus.OK, models.getStatusCode());
        assertTrue(models.getBody().containsKey("downloaded"));

        ResponseEntity<List> logs = rest.getForEntity("/api/logs", List.class);
        assertEquals(HttpStatus.OK, logs.getStatusCode());

        // 3. Accounts API
        ResponseEntity<GoogleAccount[]> accs = rest.getForEntity("/api/accounts", GoogleAccount[].class);
        assertEquals(HttpStatus.OK, accs.getStatusCode());
        assertTrue(accs.getBody().length >= 2);

        ResponseEntity<GoogleAccount> check1 = rest.postForEntity("/api/accounts/1/check", null, GoogleAccount.class);
        assertEquals(HttpStatus.OK, check1.getStatusCode());

        ResponseEntity<Map> checkMissing = rest.postForEntity("/api/accounts/999/check", null, Map.class);
        assertEquals(HttpStatus.NOT_FOUND, checkMissing.getStatusCode());

        // 4. Desktop environment check + visible login guard on hidden desktop
        ResponseEntity<Map> envRes = rest.getForEntity("/api/accounts/environment", Map.class);
        assertEquals(HttpStatus.OK, envRes.getStatusCode());
        assertNotNull(envRes.getBody());
        assertTrue(envRes.getBody().containsKey("desktopName"));
        assertTrue(envRes.getBody().containsKey("interactiveDesktop"));
        assertTrue(envRes.getBody().containsKey("browserPath"));
        String desktopName = String.valueOf(envRes.getBody().get("desktopName"));
        assertFalse(desktopName.isBlank());
        assertFalse(desktopName.contains("FullyQualifiedErrorId"), "Unexpected PowerShell error: " + desktopName);
        assertNotEquals("unknown", desktopName, "Desktop detection should succeed");

        if (Boolean.FALSE.equals(envRes.getBody().get("interactiveDesktop"))) {
            ResponseEntity<Map> loginRes = rest.postForEntity("/api/accounts/1/login", null, Map.class);
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, loginRes.getStatusCode());
            assertTrue(String.valueOf(loginRes.getBody().get("error")).contains("Chay_CineMac_Java_Web.bat"));
        }
    }

    @Test
    void headlessCdpDoesNotFalselyReportLoggedInAndHidesHeadlessUserAgent() throws Exception {
        try {
            GoogleAccount acc = cdpService.openLoginBrowser("2", true);
            assertNotNull(acc);
            assertFalse(acc.getStatus().contains("Sẵn sàng chạy ngầm"),
                    "Unauthenticated profile must not falsely report ready: " + acc.getStatus());

            java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create("http://127.0.0.1:9223/json/version")).GET().build();
            java.net.http.HttpResponse<String> verRes = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, verRes.statusCode());
            String ua = mapper.readTree(verRes.body()).path("User-Agent").asText("");
            assertFalse(ua.contains("HeadlessChrome"), "Headless UA leaked: " + ua);

            GoogleAccount checked = cdpService.checkAccountStatus("2");
            assertFalse(checked.getStatus().contains("Sẵn sàng chạy ngầm"),
                    "Repeated check must stay unauthenticated: " + checked.getStatus());
        } finally {
            cdpService.stopAccountBrowser("2");
        }
    }

    @Test
    void ttsPreviewWorksAndPiperErrorIsClear() {
        // Default Edge Neural TTS preview with text
        ResponseEntity<byte[]> ok = rest.postForEntity("/api/tts/preview",
                Map.of("text", "Xin chào, kiểm tra âm thanh."), byte[].class);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertNotNull(ok.getBody());
        assertTrue(ok.getBody().length > 1000);

        // Blank text falls back to default text
        ResponseEntity<byte[]> blank = rest.postForEntity("/api/tts/preview",
                Map.of("text", "   "), byte[].class);
        assertEquals(HttpStatus.OK, blank.getStatusCode());
        assertTrue(blank.getBody().length > 1000);

        // Piper missing binary returns clear Vietnamese error
        StudioSettings piperSettings = new StudioSettings();
        piperSettings.setVoiceEngine("piper");
        piperSettings.setVoiceId("missing.onnx");
        rest.postForEntity("/api/settings", piperSettings, StudioSettings.class);
        try {
            ResponseEntity<String> piperRes = rest.postForEntity("/api/tts/preview",
                    Map.of("text", "Test piper"), String.class);
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, piperRes.getStatusCode());
            assertTrue(piperRes.getBody().contains("Piper TTS"));
        } finally {
            rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
        }
    }

    @Test
    void subtitleExtractionSupportsSoftsubRapidOcrAndWhisperJni(@TempDir Path workDir) throws Exception {
        // 1. Parse BOM + CRLF SRT
        String bomSrt = "\uFEFF1\r\n00:00:00,200 --> 00:00:01,500\r\n<i>Xin chào</i>\r\n\r\n2\r\n00:00:01,800 --> 00:00:03,000\r\nThế giới\r\n";
        List<SubtitleSegment> parsed = subtitleService.parseSrt(bomSrt);
        assertEquals(2, parsed.size());
        assertEquals("<i>Xin chào</i>", parsed.get(0).getChu());

        // 2. Auto mode with softsub stream
        Path rawVid = workDir.resolve("base.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=black:s=320x240:d=2",
                "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono",
                "-t", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", rawVid.toString()
        );
        Path srtFile = workDir.resolve("soft.srt");
        Files.writeString(srtFile, "1\n00:00:00,100 --> 00:00:01,500\nSoftsub line one\n", StandardCharsets.UTF_8);
        Path softVid = workDir.resolve("softsub.mp4");
        runFfmpeg(
                "-i", rawVid.toString(), "-i", srtFile.toString(),
                "-c:v", "copy", "-c:a", "copy", "-c:s", "mov_text", softVid.toString()
        );
        StudioSettings autoSet = new StudioSettings();
        autoSet.setSubtitleMode("auto");
        List<SubtitleSegment> softExtracted = subtitleService.extractSubtitles("test_soft", softVid, autoSet, m -> {});
        assertEquals(1, softExtracted.size());
        assertTrue(softExtracted.get(0).getChu().contains("Softsub line one"));

        // 3. RapidOCR mode with hardsub drawtext
        Path hardVid = workDir.resolve("hardsub.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=white:s=640x360:d=2:r=10",
                "-vf", "drawtext=fontfile='C\\:/Windows/Fonts/arial.ttf':text='CINEMAC STUDIO':fontcolor=black:fontsize=44:x=(w-text_w)/2:y=h*0.84",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", hardVid.toString()
        );
        StudioSettings ocrSet = new StudioSettings();
        ocrSet.setSubtitleMode("rapid_ocr");
        ocrSet.setOcrFps(2.0);
        ocrSet.setBlurX(5);
        ocrSet.setBlurY(75);
        ocrSet.setBlurW(90);
        ocrSet.setBlurH(20);
        List<SubtitleSegment> ocrExtracted = subtitleService.extractSubtitles("test_ocr", hardVid, ocrSet, m -> {});
        assertFalse(ocrExtracted.isEmpty(), "RapidOCR should detect hardsub text");
        String joinedOcr = ocrExtracted.stream().map(SubtitleSegment::getChu).reduce("", (a, b) -> a + " " + b).toUpperCase();
        assertTrue(joinedOcr.contains("CINEMAC"), "Expected CINEMAC in OCR output, got: " + joinedOcr);

        // 4. Whisper JNI on silent video gives clear error
        StudioSettings whisperSet = new StudioSettings();
        whisperSet.setSubtitleMode("whisper_jni");
        IllegalStateException noAudioEx = assertThrows(IllegalStateException.class,
                () -> subtitleService.extractSubtitles("test_noaudio", hardVid, whisperSet, m -> {}));
        assertTrue(noAudioEx.getMessage().contains("không có luồng âm thanh"));

        // 5. Whisper JNI on real English speech synthesized by Edge Neural TTS
        StudioSettings enTtsSet = new StudioSettings();
        enTtsSet.setVoiceEngine("edge_neural");
        enTtsSet.setVoiceId("en-US-JennyNeural");
        byte[] speechMp3 = voiceoverService.synthesizePreview("Hello world, this is a test video.", enTtsSet);
        Path speechMp3File = workDir.resolve("speech.mp3");
        Files.write(speechMp3File, speechMp3);

        Path speechVid = workDir.resolve("speech.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=black:s=320x240:d=3",
                "-i", speechMp3File.toString(),
                "-shortest", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", speechVid.toString()
        );
        whisperSet.setWhisperModel("tiny");
        whisperSet.setSourceLang("en");
        whisperSet.setVadEnabled(true);
        List<SubtitleSegment> whisperSegs = subtitleService.extractSubtitles("test_whisper", speechVid, whisperSet, m -> {});
        assertFalse(whisperSegs.isEmpty(), "Whisper JNI should transcribe real speech audio");
    }

    @Test
    void translationValidationAndParsingWork() throws Exception {
        // Missing API key with gemini_api throws clear error
        StudioSettings s = new StudioSettings();
        s.setAiProvider("gemini_api");
        s.setGeminiApiKey("");
        List<SubtitleSegment> segs = List.of(new SubtitleSegment(1, 0, 1.5, "Hello"));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> translationService.translateSegments(segs, s, m -> {}));
        assertTrue(ex.getMessage().contains("Gemini API Key"));

        // Spam preFilter + resilient response parsing via reflection-free helper check
        var method = TranslationService.class.getDeclaredMethod("applyTranslatedResponse", List.class, String.class);
        method.setAccessible(true);
        List<SubtitleSegment> chunk = List.of(
                new SubtitleSegment(1, 0, 1, "orig1"),
                new SubtitleSegment(2, 1, 2, "orig2")
        );
        method.invoke(translationService, chunk, "- **[1]**: Xin chào bạn**\n[2] - Tạm biệt");
        assertEquals("Xin chào bạn", chunk.get(0).getTranslated());
        assertEquals("Tạm biệt", chunk.get(1).getTranslated());
    }

    @Test
    void uploadExportAndDownloadEndToEndAcrossConfigurations(@TempDir Path workDir) throws Exception {
        // Generate valid 320x240 video WITH audio and 320x240 video WITHOUT audio
        Path vidWithAudio = workDir.resolve("with_audio.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=navy:s=320x240:d=2.5:r=15",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=2.5",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", vidWithAudio.toString()
        );

        Path vidNoAudio = workDir.resolve("no_audio.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=darkgreen:s=320x240:d=2.5:r=15",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", vidNoAudio.toString()
        );

        String srtText = "1\n00:00:00,100 --> 00:00:01,200\nXin chào mọi người.\n\n2\n00:00:01,300 --> 00:00:02,200\nĐây là bản test hoàn chỉnh.\n";

        // Test 400 on empty upload & 404 on missing job
        ResponseEntity<Map> missing = rest.getForEntity("/api/jobs/nonexistent", Map.class);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

        // Case A: Audio + Voiceover + Ducking + Burn Subtitles + Blur on small 320x240 video
        StudioSettings sA = new StudioSettings();
        sA.setVoiceoverEnabled(true);
        sA.setDuckingEnabled(true);
        sA.setBurnSubtitles(true);
        sA.setBlurEnabled(true);
        rest.postForEntity("/api/settings", sA, StudioSettings.class);

        VideoJob jobA = uploadJob(vidWithAudio, srtText);
        assertEquals(2, jobA.getSegments().size());
        ResponseEntity<Map> expA = rest.postForEntity("/api/jobs/" + jobA.getId() + "/export", null, Map.class);
        assertEquals(HttpStatus.OK, expA.getStatusCode());
        VideoJob doneA = waitForJobExport(jobA.getId());
        assertEquals("Hoàn thành xuất video", doneA.getStatus(), doneA.getLastMessage());
        assertTrue(Files.exists(Path.of(doneA.getOutputPath())));
        assertHasStreams(Path.of(doneA.getOutputPath()), true, true);

        // Verify /video, /download, /srt endpoints
        ResponseEntity<byte[]> dl = rest.getForEntity("/api/jobs/" + jobA.getId() + "/download", byte[].class);
        assertEquals(HttpStatus.OK, dl.getStatusCode());
        assertTrue(dl.getBody().length > 1000);

        ResponseEntity<byte[]> streamVid = rest.getForEntity("/api/jobs/" + jobA.getId() + "/video?type=output", byte[].class);
        assertEquals(HttpStatus.OK, streamVid.getStatusCode());

        ResponseEntity<String> srtOut = rest.getForEntity("/api/jobs/" + jobA.getId() + "/srt", String.class);
        assertEquals(HttpStatus.OK, srtOut.getStatusCode());
        assertTrue(srtOut.getBody().contains("Xin chào mọi người."));

        // Case B: Silent video WITHOUT audio + Voiceover enabled
        StudioSettings sB = new StudioSettings();
        sB.setVoiceoverEnabled(true);
        sB.setBurnSubtitles(true);
        sB.setBlurEnabled(false);
        rest.postForEntity("/api/settings", sB, StudioSettings.class);

        VideoJob jobB = uploadJob(vidNoAudio, srtText);
        rest.postForEntity("/api/jobs/" + jobB.getId() + "/export", null, Map.class);
        VideoJob doneB = waitForJobExport(jobB.getId());
        assertEquals("Hoàn thành xuất video", doneB.getStatus(), doneB.getLastMessage());
        assertHasStreams(Path.of(doneB.getOutputPath()), true, true);

        // Case C: Voiceover disabled + burnSubtitles=true + NO segments (empty SRT safety)
        StudioSettings sC = new StudioSettings();
        sC.setVoiceoverEnabled(false);
        sC.setBurnSubtitles(true);
        rest.postForEntity("/api/settings", sC, StudioSettings.class);

        VideoJob jobC = uploadJob(vidWithAudio, null);
        rest.postForEntity("/api/jobs/" + jobC.getId() + "/export", null, Map.class);
        VideoJob doneC = waitForJobExport(jobC.getId());
        assertEquals("Hoàn thành xuất video", doneC.getStatus(), doneC.getLastMessage());

        // Restore clean defaults
        rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
    }

    @Test
    void autoScanLocalPhimDirAndAttachSrtWork() throws Exception {
        Path phimDir = sharedTempDir.resolve("phim");
        Files.createDirectories(phimDir);
        Path unicodeVid = phimDir.resolve("Phim thử nghiệm, Tập 01.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=black:s=320x240:d=1",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", unicodeVid.toString()
        );

        ResponseEntity<VideoJob[]> scannedRes = rest.postForEntity("/api/jobs/scan", null, VideoJob[].class);
        assertEquals(HttpStatus.OK, scannedRes.getStatusCode());
        assertNotNull(scannedRes.getBody());
        VideoJob found = java.util.Arrays.stream(scannedRes.getBody())
                .filter(j -> "Phim thử nghiệm, Tập 01.mp4".equals(j.getFileName()))
                .findFirst()
                .orElse(null);
        assertNotNull(found, "Video in du_lieu/phim should be auto-scanned into queue");

        // Re-scanning / listing does not duplicate
        ResponseEntity<VideoJob[]> listRes = rest.getForEntity("/api/jobs", VideoJob[].class);
        long count = java.util.Arrays.stream(listRes.getBody())
                .filter(j -> "Phim thử nghiệm, Tập 01.mp4".equals(j.getFileName()))
                .count();
        assertEquals(1, count);

        // Video preview stream works on Unicode filename
        ResponseEntity<byte[]> vidRes = rest.getForEntity("/api/jobs/" + found.getId() + "/video", byte[].class);
        assertEquals(HttpStatus.OK, vidRes.getStatusCode());
        assertTrue(vidRes.getBody().length > 100);

        // Attach .srt directly to scanned job
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        String srtContent = "1\n00:00:00,000 --> 00:00:00,900\nCâu thử nghiệm gắn thêm.\n";
        body.add("srt", new ByteArrayResource(srtContent.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() { return "extra.srt"; }
        });
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<VideoJob> attached = rest.postForEntity(
                "/api/jobs/" + found.getId() + "/srt",
                new HttpEntity<>(body, headers),
                VideoJob.class);
        assertEquals(HttpStatus.OK, attached.getStatusCode());
        assertEquals(1, attached.getBody().getSegments().size());
        assertEquals("Câu thử nghiệm gắn thêm.", attached.getBody().getSegments().get(0).getChu());
    }

    @Test
    void voiceCatalogPitchAndPronunciationDictWork() {
        ResponseEntity<List> voicesRes = rest.getForEntity("/api/tts/voices", List.class);
        assertEquals(HttpStatus.OK, voicesRes.getStatusCode());
        assertNotNull(voicesRes.getBody());
        assertTrue(voicesRes.getBody().size() >= 20);

        String spoken = VoiceoverService.applyPronunciationDict(
                "Hôm nay dùng AI của 11Labs để lồng tiếng.",
                "AI = ây ai\n11Labs = i le vờn láp");
        assertEquals("Hôm nay dùng ây ai của i le vờn láp để lồng tiếng.", spoken);

        ResponseEntity<byte[]> ceoAudio = rest.postForEntity("/api/tts/preview",
                Map.of(
                        "text", "Hợp đồng này ký ngay lập tức.",
                        "voiceId", "vi-VN-NamMinhNeural#ceo_deep",
                        "pitchHz", -4,
                        "speed", 1.05
                ), byte[].class);
        assertEquals(HttpStatus.OK, ceoAudio.getStatusCode());
        assertNotNull(ceoAudio.getBody());
        assertTrue(ceoAudio.getBody().length > 1000);
    }

    @Test
    void roleTagParsingSlidingWindowAndInlineEditWork(@TempDir Path workDir) throws Exception {
        StudioSettings s = new StudioSettings();
        s.setHotTopic("xianxia");
        s.setGenre("xianxia");
        s.setRoleTagMode("multi_char");
        s.setGlossary("Tiêu Viêm = Tiêu Viêm");

        SubtitleSegment prev = new SubtitleSegment(1, 0, 1, "萧炎来了");
        prev.setTranslated("Tiêu Viêm đến rồi.");
        SubtitleSegment cur = new SubtitleSegment(2, 1, 2, "你好");

        var buildPromptMethod = TranslationService.class.getDeclaredMethod(
                "buildPrompt", List.class, List.class, StudioSettings.class);
        buildPromptMethod.setAccessible(true);
        String prompt = (String) buildPromptMethod.invoke(translationService, List.of(cur), List.of(prev), s);
        assertTrue(prompt.contains("Tu Tiên"));
        assertTrue(prompt.contains("Ngữ cảnh 5 câu trước"));
        assertTrue(prompt.contains("Tiêu Viêm đến rồi."));
        assertTrue(prompt.contains("[NV: Tên Nhân Vật | Nam]"));

        var applyMethod = TranslationService.class.getDeclaredMethod(
                "applyTranslatedResponse", List.class, String.class);
        applyMethod.setAccessible(true);
        SubtitleSegment s1 = new SubtitleSegment(1, 0, 1.2, "a");
        SubtitleSegment s2 = new SubtitleSegment(2, 1.3, 2.5, "b");
        applyMethod.invoke(translationService, List.of(s1, s2),
                "[1] [NV: Tiêu Viêm | Nam] Đừng hòng chạy thoát.\n[2] [NV: Mỹ Đỗ Toa | Nữ] Ngươi dám!");
        assertEquals("Tiêu Viêm", s1.getRole());
        assertEquals("M", s1.getGender());
        assertEquals("Đừng hòng chạy thoát.", s1.getTranslated());
        assertTrue(s1.isTranslatedOk());
        assertEquals("Mỹ Đỗ Toa", s2.getRole());
        assertEquals("F", s2.getGender());
        assertEquals("Ngươi dám!", s2.getTranslated());

        // Test PUT /api/jobs/{id}/segments + srt_translated mode skipping AI
        Path vid = workDir.resolve("role_test.mp4");
        runFfmpeg("-f", "lavfi", "-i", "color=c=black:s=320x240:d=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", vid.toString());
        VideoJob job = uploadJob(vid, "1\n00:00:00,100 --> 00:00:01,500\nBản dịch sẵn.\n");

        StudioSettings srtTrans = new StudioSettings();
        srtTrans.setSubtitleMode("srt_translated");
        rest.postForEntity("/api/settings", srtTrans, StudioSettings.class);
        rest.postForEntity("/api/jobs/" + job.getId() + "/extract-translate", null, Map.class);
        long deadline = System.currentTimeMillis() + 10_000L;
        VideoJob ready = null;
        while (System.currentTimeMillis() < deadline) {
            ready = rest.getForObject("/api/jobs/" + job.getId(), VideoJob.class);
            if (ready != null && ready.getProgress() == 65) break;
            Thread.sleep(200);
        }
        assertNotNull(ready);
        assertEquals(65, ready.getProgress());
        assertEquals("Bản dịch sẵn.", ready.getSegments().get(0).getTranslated());

        // Inline edit segments via PUT
        ready.getSegments().get(0).setTranslated("Đã sửa câu thoại.");
        ready.getSegments().get(0).setRole("Tổng Tài");
        ready.getSegments().get(0).setGender("M");
        ResponseEntity<VideoJob> putRes = rest.exchange(
                "/api/jobs/" + job.getId() + "/segments",
                HttpMethod.PUT,
                new HttpEntity<>(ready.getSegments()),
                VideoJob.class);
        assertEquals(HttpStatus.OK, putRes.getStatusCode());
        assertEquals("Đã sửa câu thoại.", putRes.getBody().getSegments().get(0).getTranslated());
        assertTrue(Files.exists(sharedTempDir.resolve("bo_dem").resolve(job.getId() + "_translated.json")));

        rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
    }

    @Test
    void styledSubtitlesDelogoFlipMuteDualGenderAndSmartSyncExport(@TempDir Path workDir) throws Exception {
        Path vid = workDir.resolve("styled_input.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=navy:s=640x360:d=3:r=15",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", vid.toString()
        );
        String srt = "1\n00:00:00,100 --> 00:00:01,100\nCâu thoại đầu tiên hơi dài một chút để kích hoạt đồng bộ.\n\n"
                + "2\n00:00:01,200 --> 00:00:02,600\nCâu trả lời của nhân vật nữ.\n";
        VideoJob job = uploadJob(vid, srt);

        job.getSegments().get(0).setRole("Nam Chính");
        job.getSegments().get(0).setGender("M");
        job.getSegments().get(0).setTranslated("Câu thoại đầu tiên hơi dài một chút để kích hoạt đồng bộ.");
        job.getSegments().get(1).setRole("Nữ Chính");
        job.getSegments().get(1).setGender("F");
        job.getSegments().get(1).setTranslated("Câu trả lời của nhân vật nữ.");
        rest.put("/api/jobs/" + job.getId() + "/segments", job.getSegments());

        StudioSettings s = new StudioSettings();
        s.setVoiceoverEnabled(true);
        s.setDubbingMode("dual_gender");
        s.setMaleVoiceId("vi-VN-NamMinhNeural#ceo_deep");
        s.setFemaleVoiceId("vi-VN-HoaiMyNeural#drama_sweet");
        s.setSyncMode("smart");
        s.setMaxSyncSpeed(1.45);
        s.setLoudnormEnabled(true);
        s.setMuteOriginal(true);
        s.setBurnSubtitles(true);
        s.setSubTextColor("#FDE047");
        s.setSubOutlineColor("#000000");
        s.setSubOutlineWidth(3);
        s.setSubBgBox(true);
        s.setPosY(85);
        s.setBlurEnabled(true);
        s.setBlurMode("delogo");
        s.setBlurX(10);
        s.setBlurY(80);
        s.setBlurW(80);
        s.setBlurH(12);
        s.setFlipHorizontal(true);
        s.setOutputPreset("720p");
        rest.postForEntity("/api/settings", s, StudioSettings.class);

        try {
            rest.postForEntity("/api/jobs/" + job.getId() + "/export", null, Map.class);
            VideoJob done = waitForJobExport(job.getId());
            assertEquals("Hoàn thành xuất video", done.getStatus(), done.getLastMessage());
            Path outMp4 = Path.of(done.getOutputPath());
            assertTrue(Files.exists(outMp4));
            assertHasStreams(outMp4, true, true);
        } finally {
            rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
        }
    }

    @Test
    void multiSegmentPacedEdgeTtsAndClipCacheWork(@TempDir Path workDir) throws Exception {
        StudioSettings s = new StudioSettings();
        s.setVoiceEngine("edge_neural");
        s.setVoiceId("vi-VN-HoaiMyNeural");
        s.setTtsThreads(4); // Verifies internal cap (<=2) + handshake pacing prevents Connection reset
        s.setLoudnormEnabled(true);

        List<SubtitleSegment> segs = new java.util.ArrayList<>();
        String[] lines = {
                "Câu thoại thứ nhất.",
                "Câu thoại thứ hai.",
                "Câu thoại thứ ba.",
                "Câu thoại thứ tư.",
                "Câu thoại thứ năm."
        };
        for (int i = 0; i < lines.length; i++) {
            SubtitleSegment seg = new SubtitleSegment(i + 1, i * 1.5, (i + 1) * 1.5 - 0.1, lines[i]);
            seg.setTranslated(lines[i]);
            segs.add(seg);
        }

        Path merged1 = voiceoverService.buildFullVoiceoverTrack("cachetest", segs, s, msg -> {});
        assertTrue(Files.exists(merged1));
        assertTrue(Files.size(merged1) > 10_000, "Merged voiceover track should be > 10KB");

        Path ttsDir = sharedTempDir.resolve("tam").resolve("cachetest").resolve("tts");
        List<Path> clips1;
        try (var stream = Files.list(ttsDir)) {
            clips1 = stream.filter(p -> p.getFileName().toString().startsWith("seg_")
                    && p.getFileName().toString().endsWith(".mp3")).sorted().toList();
        }
        assertEquals(5, clips1.size());
        Map<Path, java.nio.file.attribute.FileTime> mtimes1 = new java.util.HashMap<>();
        for (Path p : clips1) {
            mtimes1.put(p, Files.getLastModifiedTime(p));
        }

        Thread.sleep(50);
        Path merged2 = voiceoverService.buildFullVoiceoverTrack("cachetest", segs, s, msg -> {});
        assertTrue(Files.exists(merged2));

        List<Path> clips2;
        try (var stream = Files.list(ttsDir)) {
            clips2 = stream.filter(p -> p.getFileName().toString().startsWith("seg_")
                    && p.getFileName().toString().endsWith(".mp3")).sorted().toList();
        }
        assertEquals(clips1, clips2);
        for (Path p : clips2) {
            assertEquals(mtimes1.get(p), Files.getLastModifiedTime(p),
                    "Cached MP3 clip should be reused without re-synthesizing: " + p.getFileName());
        }
    }

    @Test
    void masterV3DynamicPromptAndJsonResponseParserWork() throws Exception {
        var build4Method = TranslationService.class.getDeclaredMethod(
                "buildPrompt", List.class, List.class, StudioSettings.class, String.class);
        build4Method.setAccessible(true);
        var applyMethod = TranslationService.class.getDeclaredMethod(
                "applyTranslatedResponse", List.class, String.class);
        applyMethod.setAccessible(true);

        StudioSettings s = new StudioSettings();
        s.setHotTopic("auto");
        s.setGlossary("叶建 = Nghiêm Cẩn\nBạch Nguyệt Quang = Bạch Nguyệt Quang");

        SubtitleSegment prev = new SubtitleSegment(35, 28.0, 29.5, "严谨。");
        prev.setTranslated("Nghiêm Cẩn.");
        SubtitleSegment s36 = new SubtitleSegment(36, 30.0, 31.5, "真是个不孝女");
        SubtitleSegment s37 = new SubtitleSegment(37, 31.6, 32.38, "燕先生");

        // 1) Dynamic prompt adapts to video 1 (CEO drama title -> Tổng Tài · Vi Kịch profile + dur/max_syl)
        String promptCeo = (String) build4Method.invoke(
                translationService, List.of(s36, s37), List.of(prev), s,
                "Yanlu, Bai Yueguang của bạn đã trở về Trung Quốc - Tập 01.mp4");
        assertTrue(promptCeo.contains("Yanlu, Bai Yueguang của bạn đã trở về Trung Quốc - Tập 01"));
        assertTrue(promptCeo.contains("Tổng Tài · Vi Kịch"));
        assertTrue(promptCeo.contains("\"max_syl\":7"));
        assertTrue(promptCeo.contains("\"dur\":1.5"));
        assertTrue(promptCeo.contains("Nghiêm Cẩn"));

        // 2) Dynamic prompt adapts to video 2 (Xianxia title -> Tu Tiên profile)
        String promptXianxia = (String) build4Method.invoke(
                translationService, List.of(s36), List.of(), s,
                "Đấu Phá Thương Khung - Tu Tiên Tập 05.mkv");
        assertTrue(promptXianxia.contains("Đấu Phá Thương Khung - Tu Tiên Tập 05"));
        assertTrue(promptXianxia.contains("Tu Tiên · Huyền Huyễn"));

        // 3) Dual-mode parser handles AI Studio JSON output wrapped with markdown/UI noise & role tags
        String aiStudioJsonReply = "json\ncontent_copy\n```json\n"
                + "[{\"id\": 36, \"vi\": \"[NV: Diệp Tiên Sinh | Nam] Đúng là đứa con bất hiếu.\"}, "
                + "{\"id\": 37, \"vi\": \"Yến tiên sinh.\"}]\n```";
        applyMethod.invoke(translationService, List.of(s36, s37), aiStudioJsonReply);
        assertEquals("Diệp Tiên Sinh", s36.getRole());
        assertEquals("M", s36.getGender());
        assertEquals("Đúng là đứa con bất hiếu.", s36.getTranslated());
        assertTrue(s36.isTranslatedOk());
        assertEquals("Yến tiên sinh.", s37.getTranslated());
        assertTrue(s37.isTranslatedOk());

        // 4) Per-object regex recovery when closing bracket is missing (truncated reply)
        SubtitleSegment s38 = new SubtitleSegment(38, 33.0, 35.0, "你怎么来接他呀");
        String truncatedJson = "[{\"id\": 38, \"vi\": \"Sao anh lại tới đón cô ấy thế?\"";
        applyMethod.invoke(translationService, List.of(s38), truncatedJson);
        assertEquals("Sao anh lại tới đón cô ấy thế?", s38.getTranslated());
        assertTrue(s38.isTranslatedOk());
    }

    @Test
    void queueDeleteDismissAndRescanWork(@TempDir Path workDir) throws Exception {
        Path phimDir = sharedTempDir.resolve("phim");
        Files.createDirectories(phimDir);
        Path localVid = phimDir.resolve("video_can_xoa.mp4");
        runFfmpeg("-f", "lavfi", "-i", "color=c=black:s=320x240:d=1",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", localVid.toString());

        ResponseEntity<VideoJob[]> scanned = rest.postForEntity("/api/jobs/scan", null, VideoJob[].class);
        assertEquals(HttpStatus.OK, scanned.getStatusCode());
        VideoJob target = java.util.Arrays.stream(scanned.getBody())
                .filter(j -> "video_can_xoa.mp4".equals(j.getFileName()))
                .findFirst().orElse(null);
        assertNotNull(target);

        // DELETE /api/jobs/{id} removes from queue & suppresses auto re-add on GET /api/jobs
        ResponseEntity<Map> delRes = rest.exchange(
                "/api/jobs/" + target.getId(), HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.OK, delRes.getStatusCode());
        assertEquals(Boolean.TRUE, delRes.getBody().get("deleted"));
        assertTrue(Files.exists(localVid), "Original file must be preserved when deleteFile=false");

        VideoJob[] afterDel = rest.getForObject("/api/jobs", VideoJob[].class);
        assertFalse(java.util.Arrays.stream(afterDel).anyMatch(j -> target.getId().equals(j.getId())));

        // POST /api/jobs/scan explicitly brings dismissed files back
        VideoJob[] rescanned = rest.postForEntity("/api/jobs/scan", null, VideoJob[].class).getBody();
        assertTrue(java.util.Arrays.stream(rescanned).anyMatch(j -> "video_can_xoa.mp4".equals(j.getFileName())));

        // DELETE /api/jobs clears the whole queue
        ResponseEntity<Map> clearRes = rest.exchange("/api/jobs", HttpMethod.DELETE, null, Map.class);
        assertEquals(HttpStatus.OK, clearRes.getStatusCode());
        VideoJob[] afterClear = rest.getForObject("/api/jobs", VideoJob[].class);
        assertEquals(0, afterClear.length);
    }

    @Test
    void vocalRemovalBgmSixLayerAntiCopyAndBrandingExport(@TempDir Path workDir) throws Exception {
        Path vid = workDir.resolve("brand_input.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=navy:s=640x360:d=2:r=15",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", vid.toString()
        );

        // Create PNG logo, PNG frame, and short BGM WAV
        Path logoPng = workDir.resolve("logo.png");
        java.awt.image.BufferedImage logoImg = new java.awt.image.BufferedImage(120, 60, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var lg = logoImg.createGraphics();
        lg.setColor(new java.awt.Color(245, 158, 11, 220));
        lg.fillRect(0, 0, 120, 60);
        lg.dispose();
        javax.imageio.ImageIO.write(logoImg, "png", logoPng.toFile());

        Path framePng = workDir.resolve("frame.png");
        java.awt.image.BufferedImage frameImg = new java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var fg = frameImg.createGraphics();
        fg.setColor(new java.awt.Color(59, 130, 246, 180));
        fg.setStroke(new java.awt.BasicStroke(8));
        fg.drawRect(4, 4, 632, 352);
        fg.dispose();
        javax.imageio.ImageIO.write(frameImg, "png", framePng.toFile());

        Path bgmWav = workDir.resolve("bgm.wav");
        runFfmpeg("-f", "lavfi", "-i", "sine=frequency=220:duration=1", "-ar", "44100", "-ac", "2", bgmWav.toString());

        Map logoUp = uploadAsset("logo", logoPng);
        Map frameUp = uploadAsset("frame", framePng);
        Map bgmUp = uploadAsset("bgm", bgmWav);
        assertEquals(HttpStatus.OK, rest.getForEntity((String) logoUp.get("url"), byte[].class).getStatusCode());

        VideoJob job = uploadJob(vid, "1\n00:00:00,100 --> 00:00:01,500\nKiểm thử bộ lách sáu lớp và logo.\n");
        job.getSegments().get(0).setTranslated("Kiểm thử bộ lách sáu lớp và logo.");
        rest.put("/api/jobs/" + job.getId() + "/segments", job.getSegments());

        StudioSettings s = new StudioSettings();
        s.setVoiceoverEnabled(false); // isolate FFmpeg filter graph speed & determinism
        s.setVocalRemoveEnabled(true);
        s.setVocalRemoveMode("dsp_fast");
        s.setBgAfterSepVolume(80);
        s.setBgmPath((String) bgmUp.get("path"));
        s.setBgmVolume(25);
        s.setBgmLoop(true);
        s.setAntiCopyAll(true);
        s.setRotateDeg(1.2);
        s.setColorEffect("vignette");
        s.setBrightness(4);
        s.setContrast(105);
        s.setSaturation(110);
        s.setLogoEnabled(true);
        s.setLogoPath((String) logoUp.get("path"));
        s.setLogoSize(14);
        s.setLogoX(5);
        s.setLogoY(5);
        s.setFrameEnabled(true);
        s.setFramePath((String) frameUp.get("path"));
        s.setStaticTextEnabled(true);
        s.setStaticText("Review Phim Hay");
        s.setWatermarkEnabled(true);
        s.setWatermarkText("CineMac Watermark");
        s.setWatermarkMode("bounce");
        rest.postForEntity("/api/settings", s, StudioSettings.class);

        try {
            rest.postForEntity("/api/jobs/" + job.getId() + "/export", null, Map.class);
            VideoJob done = waitForJobExport(job.getId());
            assertEquals("Hoàn thành xuất video", done.getStatus(), done.getLastMessage());
            Path outMp4 = Path.of(done.getOutputPath());
            assertTrue(Files.exists(outMp4));
            assertHasStreams(outMp4, true, true);
        } finally {
            rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
        }
    }

    @Test
    void piperLocalGoogleTtsAndEdgeNameMappingWork() throws Exception {
        assertEquals("Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)",
                VoiceoverService.toFullEdgeVoiceName("vi-VN-HoaiMyNeural"));

        ResponseEntity<List> voicesRes = rest.getForEntity("/api/tts/voices", List.class);
        assertEquals(HttpStatus.OK, voicesRes.getStatusCode());
        assertNotNull(voicesRes.getBody());
        List<String> ids = voicesRes.getBody().stream()
                .map(o -> String.valueOf(((Map<?, ?>) o).get("id")))
                .toList();
        assertTrue(ids.contains("google-vi-default"), "Expected google-vi-default in voices: " + ids);
        assertTrue(ids.contains("piper:review_phim.onnx"), "Expected piper:review_phim.onnx in voices: " + ids);

        StudioSettings piperSet = new StudioSettings();
        piperSet.setVoiceEngine("piper");
        piperSet.setVoiceId("piper:review_phim.onnx");
        rest.postForEntity("/api/settings", piperSet, StudioSettings.class);
        try {
            ResponseEntity<byte[]> wavRes = rest.postForEntity("/api/tts/preview",
                    Map.of("text", "Xin chào, đây là giọng Piper thử nghiệm."), byte[].class);
            assertEquals(HttpStatus.OK, wavRes.getStatusCode());
            assertNotNull(wavRes.getBody());
            assertTrue(wavRes.getBody().length > 2000, "Piper WAV too small: " + wavRes.getBody().length);
            assertEquals("RIFF", new String(wavRes.getBody(), 0, 4, StandardCharsets.US_ASCII));
            assertEquals("audio/wav", String.valueOf(wavRes.getHeaders().getContentType()));

            piperSet.setVoiceId("vi-VN-HoaiMyNeural");
            rest.postForEntity("/api/settings", piperSet, StudioSettings.class);
            ResponseEntity<byte[]> autoWavRes = rest.postForEntity("/api/tts/preview",
                    Map.of("text", "Tự động chọn model nội bộ."), byte[].class);
            assertEquals(HttpStatus.OK, autoWavRes.getStatusCode());
            assertNotNull(autoWavRes.getBody());
            assertTrue(autoWavRes.getBody().length > 2000);
            assertEquals("RIFF", new String(autoWavRes.getBody(), 0, 4, StandardCharsets.US_ASCII));

            StudioSettings googleSet = new StudioSettings();
            googleSet.setVoiceEngine("google_tts");
            googleSet.setVoiceId("google-vi-default");
            rest.postForEntity("/api/settings", googleSet, StudioSettings.class);
            ResponseEntity<byte[]> googleRes = rest.postForEntity("/api/tts/preview",
                    Map.of("text", "Xin chào, đây là giọng Google TTS."), byte[].class);
            assertEquals(HttpStatus.OK, googleRes.getStatusCode());
            assertNotNull(googleRes.getBody());
            assertTrue(googleRes.getBody().length > 2000, "Google MP3 too small: " + googleRes.getBody().length);
            assertEquals("audio/mpeg", String.valueOf(googleRes.getHeaders().getContentType()));
        } finally {
            rest.postForEntity("/api/settings", new StudioSettings(), StudioSettings.class);
        }
    }

    @Test
    void movieRepoBrowseInspectBatchDownloadMergeAndPushWork(@TempDir Path workDir) throws Exception {
        // 0. Sources registry + multi-source live checks (Hongguo/MacCMS, NguonC, AcFun, OPhim) + HTML title extractor
        ResponseEntity<List> sourcesRes = rest.getForEntity("/api/repo/sources", List.class);
        assertEquals(HttpStatus.OK, sourcesRes.getStatusCode());
        assertNotNull(sourcesRes.getBody());
        assertTrue(sourcesRes.getBody().size() >= 25, "Should expose all 25+ Movie Repo sources");

        String fakeHongguoHtml = "{\"series_id\":\"7711747072818416665\",\"episode_cnt\":171,\"series_title\":\"废土黑作坊：从造一级弹开始第二季\"}";
        assertEquals("废土黑作坊：从造一级弹开始第二季",
                com.cinemac.service.MovieRepoService.extractTitleFromWebHtml(
                        fakeHongguoHtml, "https://hongguoduanju.com/detail?series_id=7711747072818416665"));
        assertTrue(com.cinemac.service.MovieRepoService.isStrongTitleMatch(
                "废土黑作坊：从造一级弹开始第二季", "废土黑作坊：从造一级弹开始"));
        assertFalse(com.cinemac.service.MovieRepoService.isStrongTitleMatch(
                "废土黑作坊：从造一级弹开始第二季", "废土天灾，我觉醒采集术"));

        assertEquals("7711747072818416665", com.cinemac.service.MovieRepoService.parseHongguoSeriesId(
                "https://hongguoduanju.com/detail?series_id=7711747072818416665"));
        assertEquals("7503745441910017049", com.cinemac.service.MovieRepoService.parseHongguoSeriesId(
                "https://hongguoduanju.com/player/7503745441910017049/v1_abc"));

        // Hongguo Official Web (cat:real-drama, rank:hot-drama, search) + Hybrid M3U8 Mirror & Open MP4 Detail
        ResponseEntity<Map> hgRes = rest.getForEntity("/api/repo/browse?source=hongguo&listType=cat:real-drama&page=1", Map.class);
        assertEquals(HttpStatus.OK, hgRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hgItems = (List<Map<String, Object>>) hgRes.getBody().get("items");
        assertFalse(hgItems.isEmpty(), "Hongguo official web cat:real-drama should return items");
        assertTrue(String.valueOf(hgItems.get(0).get("id")).startsWith("hg:"), "Official Hongguo items should carry hg: prefix");

        ResponseEntity<Map> hgRankRes = rest.getForEntity("/api/repo/browse?source=hongguo&listType=rank:hot-drama&page=1", Map.class);
        assertEquals(HttpStatus.OK, hgRankRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hgRankItems = (List<Map<String, Object>>) hgRankRes.getBody().get("items");
        assertFalse(hgRankItems.isEmpty(), "Hongguo rank:hot-drama should return items");

        ResponseEntity<Map> hgDet = rest.getForEntity("/api/repo/detail?source=hongguo&id=hg:7503745441910017049", Map.class);
        assertEquals(HttpStatus.OK, hgDet.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hgServers = (List<Map<String, Object>>) hgDet.getBody().get("servers");
        assertFalse(hgServers.isEmpty(), "Hongguo hybrid detail should include M3U8 mirror & open web MP4 servers");

        ResponseEntity<Map> hgUrlInsp = rest.postForEntity("/api/repo/inspect-links",
                Map.of("links", "https://hongguoduanju.com/detail?series_id=7711747072818416665"), Map.class);
        assertEquals(HttpStatus.OK, hgUrlInsp.getStatusCode());
        assertTrue(String.valueOf(hgUrlInsp.getBody().get("name")).contains("废土黑作坊"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hgUrlServers = (List<Map<String, Object>>) hgUrlInsp.getBody().get("servers");
        assertFalse(hgUrlServers.isEmpty(), "Hongguo detail URL inspect should resolve open web MP4 episodes");

        // NguonC browse + detail
        ResponseEntity<Map> ncRes = rest.getForEntity("/api/repo/browse?source=nguonc&page=1", Map.class);
        assertEquals(HttpStatus.OK, ncRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ncItems = (List<Map<String, Object>>) ncRes.getBody().get("items");
        assertFalse(ncItems.isEmpty(), "NguonC browse should return items");
        ResponseEntity<Map> ncDet = rest.getForEntity(
                "/api/repo/detail?source=nguonc&id=" + ncItems.get(0).get("id"), Map.class);
        assertEquals(HttpStatus.OK, ncDet.getStatusCode());

        // AcFun rank browse & Douyin curated Bilibili browse
        ResponseEntity<Map> acRes = rest.getForEntity("/api/repo/browse?source=acfun&page=1", Map.class);
        assertEquals(HttpStatus.OK, acRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> acItems = (List<Map<String, Object>>) acRes.getBody().get("items");
        assertFalse(acItems.isEmpty(), "AcFun rank browse should return items");

        ResponseEntity<Map> dyRes = rest.getForEntity("/api/repo/browse?source=douyin&page=1", Map.class);
        assertEquals(HttpStatus.OK, dyRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dyItems = (List<Map<String, Object>>) dyRes.getBody().get("items");
        assertFalse(dyItems.isEmpty(), "Douyin browse should return items");
        assertFalse(String.valueOf(dyItems.get(0).get("posterUrl")).isEmpty(), "Douyin items should include cover image");

        // Baofeng & Subo fast MacCMS sources
        for (String extraSrc : List.of("baofeng", "subo", "hongniu")) {
            ResponseEntity<Map> exRes = rest.getForEntity("/api/repo/browse?source=" + extraSrc + "&page=1", Map.class);
            assertEquals(HttpStatus.OK, exRes.getStatusCode());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> exItems = (List<Map<String, Object>>) exRes.getBody().get("items");
            assertFalse(exItems.isEmpty(), extraSrc + " browse should return items");
        }

        // External sync folder (/api/jobs/sync-folder)
        Path extRoot = Files.createDirectories(workDir.resolve("ext_sync_root"));
        Path extSub = Files.createDirectories(extRoot.resolve("Bo_Moi"));
        Path extVid = extSub.resolve("Tap_01.mp4");
        runFfmpeg("-f", "lavfi", "-i", "testsrc=size=320x240:rate=15:d=2",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", extVid.toString());
        ResponseEntity<Map> syncRes = rest.postForEntity("/api/jobs/sync-folder",
                Map.of("path", extRoot.toString()), Map.class);
        assertEquals(HttpStatus.OK, syncRes.getStatusCode());
        assertTrue(((Number) syncRes.getBody().get("addedCount")).intValue() >= 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> syncedJobs = (List<Map<String, Object>>) syncRes.getBody().get("jobs");
        Map<String, Object> matchedExtJob = syncedJobs.stream()
                .filter(j -> String.valueOf(j.get("fileName")).contains("Bo_Moi - Tap_01.mp4"))
                .findFirst()
                .orElse(null);
        assertNotNull(matchedExtJob, "External folder video should appear in queue with series folder prefix");
        // Removing from queue (even with deleteFile=true) must NOT delete external user file outside du_lieu/phim
        rest.delete("/api/jobs/" + matchedExtJob.get("id") + "?deleteFile=true");
        assertTrue(Files.exists(extVid), "External file outside du_lieu/phim must remain safe on disk");
        // Clear externalWatchDir cleanly
        ResponseEntity<Map> clearSync = rest.postForEntity("/api/jobs/sync-folder", Map.of("path", ""), Map.class);
        assertEquals(HttpStatus.OK, clearSync.getStatusCode());

        // 1. Live KKPhim categories + browse + detail
        ResponseEntity<List> catsRes = rest.getForEntity("/api/repo/categories", List.class);
        assertEquals(HttpStatus.OK, catsRes.getStatusCode());
        assertNotNull(catsRes.getBody());
        assertFalse(catsRes.getBody().isEmpty(), "KKPhim categories should load");

        ResponseEntity<Map> browseRes = rest.getForEntity("/api/repo/browse?source=kkphim&page=1", Map.class);
        assertEquals(HttpStatus.OK, browseRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) browseRes.getBody().get("items");
        assertNotNull(items);
        assertFalse(items.isEmpty(), "KKPhim page 1 items should not be empty");

        String firstSlug = String.valueOf(items.get(0).get("id"));
        ResponseEntity<Map> detailRes = rest.getForEntity("/api/repo/detail?source=kkphim&id=" + firstSlug, Map.class);
        assertEquals(HttpStatus.OK, detailRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> servers = (List<Map<String, Object>>) detailRes.getBody().get("servers");
        assertNotNull(servers);
        assertFalse(servers.isEmpty(), "Movie detail should contain at least 1 server");

        // 2. Direct multi-link .m3u8 inspection
        ResponseEntity<Map> inspectRes = rest.postForEntity("/api/repo/inspect-links",
                Map.of("links", "https://example.com/a/index.m3u8\nhttps://example.com/b/index.m3u8"), Map.class);
        assertEquals(HttpStatus.OK, inspectRes.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inspectServers = (List<Map<String, Object>>) inspectRes.getBody().get("servers");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inspectEps = (List<Map<String, Object>>) inspectServers.get(0).get("episodes");
        assertEquals(2, inspectEps.size());

        // 3. Batch download 2 MP4 episodes (>50KB each) via local HTTP stream, push to queue, merge, delete
        Path epSrc1 = workDir.resolve("ep_src1.mp4");
        Path epSrc2 = workDir.resolve("ep_src2.mp4");
        runFfmpeg("-f", "lavfi", "-i", "testsrc=size=640x360:rate=15:d=3",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", epSrc1.toString());
        runFfmpeg("-f", "lavfi", "-i", "testsrc=size=640x360:rate=15:d=3",
                "-f", "lavfi", "-i", "sine=frequency=550:duration=3",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", epSrc2.toString());
        VideoJob j1 = uploadJob(epSrc1, null);
        VideoJob j2 = uploadJob(epSrc2, null);
        String stream1 = "http://127.0.0.1:" + localPort + "/api/jobs/" + j1.getId() + "/video";
        String stream2 = "http://127.0.0.1:" + localPort + "/api/jobs/" + j2.getId() + "/video";

        ResponseEntity<Map> dlRes = rest.postForEntity("/api/repo/download", Map.of(
                "movieName", "Bo Phim Test",
                "posterUrl", "",
                "quality", "best",
                "threads", 2,
                "createSubfolder", true,
                "skipExisting", true,
                "episodes", List.of(
                        Map.of("index", 1, "name", "Tập 01", "url", stream1, "type", "mp4"),
                        Map.of("index", 2, "name", "Tập 02", "url", stream2, "type", "mp4")
                )
        ), Map.class);
        assertEquals(HttpStatus.OK, dlRes.getStatusCode());
        String dlId = String.valueOf(dlRes.getBody().get("id"));

        Map finalDl = null;
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            ResponseEntity<List> listDl = rest.getForEntity("/api/repo/downloads", List.class);
            for (Object o : listDl.getBody()) {
                Map m = (Map) o;
                if (dlId.equals(m.get("id")) && Boolean.TRUE.equals(m.get("done"))) {
                    finalDl = m;
                    break;
                }
            }
            if (finalDl != null) break;
            Thread.sleep(300);
        }
        assertNotNull(finalDl, "Batch download should complete");
        assertEquals(2, ((Number) finalDl.get("completedEpisodes")).intValue(), String.valueOf(finalDl.get("logs")));
        @SuppressWarnings("unchecked")
        List<String> outFiles = (List<String>) finalDl.get("outputFiles");
        assertEquals(2, outFiles.size());

        // Push to studio queue
        ResponseEntity<VideoJob[]> pushedRes = rest.postForEntity("/api/repo/push-to-queue",
                Map.of("paths", List.of(outFiles.get(0))), VideoJob[].class);
        assertEquals(HttpStatus.OK, pushedRes.getStatusCode());
        assertEquals(1, pushedRes.getBody().length);

        // Merge 2 episodes & push merged MP4 to queue
        ResponseEntity<Map> mergeRes = rest.postForEntity("/api/repo/merge",
                Map.of("paths", outFiles, "outputName", "Bo_Phim_Test_Full", "pushToQueue", true), Map.class);
        assertEquals(HttpStatus.OK, mergeRes.getStatusCode());
        Path mergedPath = Path.of(String.valueOf(mergeRes.getBody().get("outputPath")));
        assertTrue(Files.exists(mergedPath));
        assertHasStreams(mergedPath, true, true);

        // Delete downloaded & merged files
        List<String> toDel = new java.util.ArrayList<>(outFiles);
        toDel.add(mergedPath.toString());
        ResponseEntity<Map> delRes = rest.postForEntity("/api/repo/files/delete", Map.of("paths", toDel), Map.class);
        assertEquals(HttpStatus.OK, delRes.getStatusCode());
        assertEquals(3, ((Number) delRes.getBody().get("deleted")).intValue());
    }

    private Map uploadAsset(String kind, Path file) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("kind", kind);
        body.add("file", new FileSystemResource(file));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<Map> res = rest.postForEntity("/api/assets/upload", new HttpEntity<>(body, headers), Map.class);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        return res.getBody();
    }

    private VideoJob uploadJob(Path videoPath, String srtContent) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("video", new FileSystemResource(videoPath));
        if (srtContent != null) {
            ByteArrayResource srtRes = new ByteArrayResource(srtContent.getBytes(StandardCharsets.UTF_8)) {
                @Override
                public String getFilename() {
                    return "sub.srt";
                }
            };
            body.add("srt", srtRes);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<VideoJob> res = rest.postForEntity("/api/jobs/upload", new HttpEntity<>(body, headers), VideoJob.class);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        return res.getBody();
    }

    private VideoJob waitForJobExport(String jobId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000L;
        while (System.currentTimeMillis() < deadline) {
            VideoJob job = rest.getForObject("/api/jobs/" + jobId, VideoJob.class);
            if (job != null && (job.getProgress() == 100 || job.getStatus().startsWith("Lỗi"))) {
                return job;
            }
            Thread.sleep(500);
        }
        fail("Timed out waiting for job " + jobId);
        return null;
    }

    private void assertHasStreams(Path mp4, boolean expectVideo, boolean expectAudio) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                props.getFfprobePath(), "-v", "quiet", "-print_format", "json", "-show_streams", mp4.toString()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String json = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor());
        JsonNode root = mapper.readTree(json);
        boolean hasV = false, hasA = false;
        for (JsonNode s : root.path("streams")) {
            String type = s.path("codec_type").asText();
            if ("video".equals(type)) hasV = true;
            if ("audio".equals(type)) hasA = true;
        }
        assertEquals(expectVideo, hasV, "Video stream mismatch in " + mp4);
        assertEquals(expectAudio, hasA, "Audio stream mismatch in " + mp4);
    }

    private void runFfmpeg(String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = props.getFfmpegPath();
        cmd[1] = "-y";
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "FFmpeg test setup failed:\n" + out);
    }
}
