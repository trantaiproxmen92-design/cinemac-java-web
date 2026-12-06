package com.cinemac;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.cinemac.service.AppLogService;
import com.cinemac.service.RapidOcrService;
import com.cinemac.service.VoiceoverService;
import com.cinemac.service.WhisperInProcessService;
import io.github.givimad.whisperjni.WhisperJNI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InProcessAiTest {

    @Test
    void kepV5MergesOnlyMissingOcrLinesAndLargeV3IsSupported() {
        assertEquals("large-v3", WhisperInProcessService.sanitizeModelName("large-v3"));
        assertEquals("large-v3-turbo", WhisperInProcessService.sanitizeModelName("không-có"));

        List<SubtitleSegment> whisper = List.of(
                new SubtitleSegment(1, 0.0, 3.0, "叶先生,您来晚了。"),
                new SubtitleSegment(2, 10.0, 13.0, "我说过去吧。")
        );
        List<SubtitleSegment> ocr = List.of(
                new SubtitleSegment(1, 0.1, 2.9, "叶先生您来晚了"),     // trùng nội dung + thời gian -> bỏ
                new SubtitleSegment(2, 5.0, 7.0, "你可以走了。"),         // Whisper sót -> chèn
                new SubtitleSegment(3, 10.2, 12.8, "完全不同的字"),       // trùng thời gian -> bỏ
                new SubtitleSegment(4, 15.0, 16.0, "DC"),                 // rác ASCII < 2 chữ Hán -> bỏ
                new SubtitleSegment(5, 20.0, 20.2, "太短了")              // < 0.55s -> bỏ
        );
        List<SubtitleSegment> merged = com.cinemac.service.SubtitleService.mergeOcrIntoWhisper(whisper, ocr, "zh");
        assertEquals(3, merged.size());
        assertEquals("你可以走了。", merged.get(1).getChu());
        assertEquals(2, merged.get(1).getIndex());
        assertEquals(3, merged.get(2).getIndex());

        List<SubtitleSegment> rawHallu = List.of(
                new SubtitleSegment(1, 1.0, 2.5, "字幕志愿者 李宗盛"),
                new SubtitleSegment(2, 3.0, 4.5, "estoy hot"),
                new SubtitleSegment(3, 5.0, 6.5, "顾星晚，我们分手吧。")
        );
        List<SubtitleSegment> cleaned = WhisperInProcessService.postProcessSegments(rawHallu, new double[0], 0.01, "zh");
        assertEquals(1, cleaned.size());
        assertEquals("顾星晚，我们分手吧。", cleaned.get(0).getChu());
    }

    @Test
    void whisperJniNativeLibraryLoadsWithoutPath() throws Exception {
        WhisperJNI.loadLibrary();
        WhisperJNI jni = new WhisperJNI();
        assertNotNull(jni.getSystemInfo());
    }

    @Test
    void wavParserHandlesMetadataChunkAndVadSkipsSilence(@TempDir Path tempDir) throws Exception {
        // 1s silence + 1s tone (speech proxy) + 1s silence at 16kHz
        int totalSamples = 16000 * 3;
        short[] pcm = new short[totalSamples];
        for (int i = 16000; i < 32000; i++) {
            pcm[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 16000.0) * 12000);
        }

        ByteArrayOutputStream wav = new ByteArrayOutputStream();
        byte[] fmtBody = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 1).putShort((short) 1).putInt(16000)
                .putInt(32000).putShort((short) 2).putShort((short) 16).array();
        byte[] listBody = "INFOINAM\u0004\u0000\u0000\u0000test".getBytes(StandardCharsets.US_ASCII);
        byte[] dataBody = new byte[pcm.length * 2];
        ByteBuffer.wrap(dataBody).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm);

        int riffSize = 4 + (8 + fmtBody.length) + (8 + listBody.length) + (8 + dataBody.length);
        wav.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        wav.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(riffSize).array());
        wav.write("WAVE".getBytes(StandardCharsets.US_ASCII));

        wav.write("fmt ".getBytes(StandardCharsets.US_ASCII));
        wav.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(fmtBody.length).array());
        wav.write(fmtBody);

        wav.write("LIST".getBytes(StandardCharsets.US_ASCII));
        wav.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(listBody.length).array());
        wav.write(listBody);

        wav.write("data".getBytes(StandardCharsets.US_ASCII));
        wav.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(dataBody.length).array());
        wav.write(dataBody);

        Path wavPath = tempDir.resolve("test_with_list.wav");
        Files.write(wavPath, wav.toByteArray());

        float[] floats = WhisperInProcessService.readWav16kMonoFloat(wavPath);
        assertEquals(totalSamples, floats.length);

        List<WhisperInProcessService.SpeechChunk> chunks = WhisperInProcessService.detectSpeechChunks(floats, true);
        assertEquals(1, chunks.size(), "VAD should isolate only the middle speech region");
        assertTrue(chunks.get(0).startSeconds() >= 0.5 && chunks.get(0).startSeconds() <= 1.05);
        assertTrue(chunks.get(0).endSample() <= 32000 + 16000);
    }

    @Test
    void rapidOcrInitializesAndReadsTextFromImage(@TempDir Path tempDir) throws Exception {
        BufferedImage img = new BufferedImage(480, 120, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 480, 120);
        g.setColor(Color.BLACK);
        g.setFont(new Font("Arial", Font.BOLD, 42));
        g.drawString("CINEMAC 2026", 60, 75);
        g.dispose();

        Path png = tempDir.resolve("ocr_test.png");
        ImageIO.write(img, "png", png.toFile());

        RapidOcrService ocr = new RapidOcrService(new CineMacProperties(), new AppLogService());
        String text = ocr.recognizeImage(png);
        assertNotNull(text);
        assertTrue(text.toUpperCase().contains("CINEMAC"), "Expected OCR text to contain CINEMAC, got: " + text);
    }

    @Test
    void edgeNeuralTtsSynthesizesVietnameseAudio() throws Exception {
        VoiceoverService tts = new VoiceoverService(new CineMacProperties(), new AppLogService());
        StudioSettings settings = new StudioSettings();
        settings.setVoiceEngine("edge_neural");
        settings.setVoiceId("vi-VN-HoaiMyNeural");
        settings.setVoiceSpeed(1.0);

        byte[] audio = tts.synthesizePreview("Xin chào, đây là giọng đọc thử nghiệm.", settings);
        assertNotNull(audio);
        assertTrue(audio.length > 1000, "Expected MP3 audio bytes > 1000, got: " + audio.length);
    }

    @Test
    void adaptiveVadValleySplitAndPostProcessingWork() {
        int sr = 16000;
        int totalSec = 35;
        float[] samples = new float[sr * totalSec];
        // Constant noisy floor ~0.025 (rain/music), higher than old fixed 0.012 threshold
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (float) (0.025 * Math.sin(2 * Math.PI * 120 * i / (double) sr));
        }
        // Dialogue burst 1: 4s - 18s
        for (int i = 4 * sr; i < 18 * sr; i++) {
            samples[i] += (float) (0.22 * Math.sin(2 * Math.PI * 440 * i / (double) sr));
        }
        // Quiet valley at 18s - 20.5s (floor only ~0.025, vs speech ~0.22)
        // Dialogue burst 2: 20.5s - 34s
        for (int i = (int) (20.5 * sr); i < 34 * sr; i++) {
            samples[i] += (float) (0.22 * Math.sin(2 * Math.PI * 520 * i / (double) sr));
        }

        double[] frameRms = WhisperInProcessService.computeFrameRms(samples);
        double th = WhisperInProcessService.computeAdaptiveThreshold(frameRms);
        assertTrue(th > 0.018 && th <= 0.035, "Adaptive threshold should adapt above 0.025 noise floor, got: " + th);

        List<WhisperInProcessService.SpeechChunk> chunks = WhisperInProcessService.detectSpeechChunks(samples, true);
        assertTrue(chunks.size() >= 2, "Expected VAD to split across the 18-20.5s quiet valley, got " + chunks.size());

        // Test post-processing: hallucination filter + leading noise trim + punctuation/valley split
        float[] segAudio = new float[10 * sr];
        for (int i = 0; i < 4 * sr; i++) {
            segAudio[i] = 0.005f;
        }
        // Speech clause 1: 4.0s - 6.3s
        for (int i = 4 * sr; i < (int) (6.3 * sr); i++) {
            segAudio[i] = (float) (0.20 * Math.sin(2 * Math.PI * 400 * i / (double) sr));
        }
        // Quiet pause: 6.3s - 6.8s
        for (int i = (int) (6.3 * sr); i < (int) (6.8 * sr); i++) {
            segAudio[i] = 0.004f;
        }
        // Speech clause 2: 6.8s - 9.0s
        for (int i = (int) (6.8 * sr); i < 9 * sr; i++) {
            segAudio[i] = (float) (0.20 * Math.sin(2 * Math.PI * 400 * i / (double) sr));
        }
        double[] segRms = WhisperInProcessService.computeFrameRms(segAudio);
        double segTh = WhisperInProcessService.computeAdaptiveThreshold(segRms);

        List<SubtitleSegment> raw = List.of(
                new SubtitleSegment(1, 0.0, 10.0, "叶先生，您来晚了。顾星晚半年前就出狱了。"),
                new SubtitleSegment(2, 10.0, 12.0, "请不吝点赞订阅转发打赏！")
        );
        List<SubtitleSegment> processed = WhisperInProcessService.postProcessSegments(raw, segRms, segTh);
        assertEquals(2, processed.size(), "Hallucination dropped & 2 sentences split around pause");
        assertTrue(processed.get(0).getBd() > 3.5, "Leading silence should be trimmed cleanly, got bd=" + processed.get(0).getBd());
        assertEquals("叶先生，您来晚了。", processed.get(0).getChu());
        assertEquals("顾星晚半年前就出狱了。", processed.get(1).getChu());
        assertTrue(processed.get(0).getKt() >= 6.0 && processed.get(0).getKt() <= 7.1,
                "Split should snap near the 6.5s valley, got kt=" + processed.get(0).getKt());
    }

    @Test
    void hardsubRichOcrAnchorsDriftedWhisperAndTrimWavSilenceWorks(@TempDir Path tempDir) throws Exception {
        List<SubtitleSegment> whisper = List.of(
                new SubtitleSegment(1, 0.3, 2.5, "爸爸,是爸爸。"),
                new SubtitleSegment(2, 18.0, 20.8, "哥,我妈妈的判决下来了。"),
                new SubtitleSegment(3, 47.6, 50.0, "不,我凉水破了。"),
                new SubtitleSegment(4, 53.79, 56.04, "是个千金。"),
                new SubtitleSegment(5, 68.79, 70.56, "天生,"),
                new SubtitleSegment(6, 73.65, 75.30, "有你,"),
                new SubtitleSegment(7, 82.5, 84.2, "学满什么啊,")
        );
        List<SubtitleSegment> ocr = List.of(
                new SubtitleSegment(1, 2.33, 3.00, "是爸爸"),
                new SubtitleSegment(2, 19.33, 20.67, "我妈妈的判决下来了"),
                new SubtitleSegment(3, 60.33, 61.00, "恭喜顾先生"),
                new SubtitleSegment(4, 61.00, 62.00, "母女平安"),
                new SubtitleSegment(5, 62.00, 62.80, "是个千金"),
                new SubtitleSegment(6, 70.60, 71.40, "言深"),
                new SubtitleSegment(7, 82.53, 84.24, "圆满什么啊")
        );

        List<SubtitleSegment> merged = com.cinemac.service.SubtitleService.mergeOcrIntoWhisper(whisper, ocr, "zh");
        assertTrue(merged.stream().anyMatch(s -> "恭喜顾先生".equals(s.getChu()) && Math.abs(s.getBd() - 60.33) < 0.05));
        assertTrue(merged.stream().anyMatch(s -> "母女平安".equals(s.getChu()) && Math.abs(s.getBd() - 61.00) < 0.05));
        assertEquals(1, merged.stream().filter(s -> s.getChu().contains("是个千金")).count());
        assertTrue(merged.stream().anyMatch(s -> "是个千金".equals(s.getChu()) && Math.abs(s.getBd() - 62.00) < 0.05),
                "OCR hardsub timestamp 62.00 should override drifted 53.79");
        assertTrue(merged.stream().anyMatch(s -> "言深".equals(s.getChu()) && Math.abs(s.getBd() - 70.60) < 0.05));
        assertTrue(merged.stream().anyMatch(s -> s.getChu().contains("有你")),
                "Non-overlapping Whisper gap segment should still be retained");
        assertEquals(0, merged.stream().filter(s -> s.getChu().contains("学满什么啊")).count());

        // Synthetic 16kHz mono PCM16 WAV: 200ms silence + 400ms tone + 200ms silence (total 0.80s)
        int sr = 16000;
        int totalSamples = (int) (sr * 0.80);
        short[] pcm = new short[totalSamples];
        for (int i = (int) (sr * 0.20); i < (int) (sr * 0.60); i++) {
            pcm[i] = (short) (Math.sin(2 * Math.PI * 440 * i / (double) sr) * 10000);
        }
        ByteBuffer wavBuf = ByteBuffer.allocate(44 + totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        wavBuf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        wavBuf.putInt(36 + totalSamples * 2);
        wavBuf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        wavBuf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        wavBuf.putInt(16);
        wavBuf.putShort((short) 1);
        wavBuf.putShort((short) 1);
        wavBuf.putInt(sr);
        wavBuf.putInt(sr * 2);
        wavBuf.putShort((short) 2);
        wavBuf.putShort((short) 16);
        wavBuf.put("data".getBytes(StandardCharsets.US_ASCII));
        wavBuf.putInt(totalSamples * 2);
        for (short s : pcm) wavBuf.putShort(s);

        Path wavPath = tempDir.resolve("piper_silence.wav");
        Files.write(wavPath, wavBuf.array());
        VoiceoverService.trimWavSilence(wavPath);

        long dataBytes = Files.size(wavPath) - 44;
        double trimmedDur = (dataBytes / 2.0) / sr;
        assertTrue(trimmedDur < 0.55 && trimmedDur > 0.38,
                "Expected trimmed WAV duration ~0.46s, got: " + trimmedDur);
    }

    @Test
    void sortEpisodePathsAscendingOrdersFrom01ToEnd() {
        List<Path> input = List.of(
                Path.of("C:/tmp/67_第67集.mp4"),
                Path.of("C:/tmp/10_第10集.mp4"),
                Path.of("C:/tmp/02_第2集.mp4"),
                Path.of("C:/tmp/Tap_3.mp4"),
                Path.of("C:/tmp/01_第1集.mp4")
        );
        List<String> sortedNames = com.cinemac.service.MovieRepoService.sortEpisodePathsAscending(input)
                .stream()
                .map(p -> p.getFileName().toString())
                .toList();
        assertEquals(
                List.of("01_第1集.mp4", "02_第2集.mp4", "Tap_3.mp4", "10_第10集.mp4", "67_第67集.mp4"),
                sortedNames
        );
    }

    @Test
    void probeMp4VideoSpecDetectsResolutionAndCodecMismatch(@TempDir Path tempDir) throws Exception {
        byte[] box1924 = syntheticVisualSampleEntry("hvc1", 1924, 1080);
        byte[] box1920 = syntheticVisualSampleEntry("hvc1", 1920, 1080);
        byte[] boxAvc = syntheticVisualSampleEntry("avc1", 1280, 720);

        Path f1 = tempDir.resolve("ep1.mp4");
        Path f2 = tempDir.resolve("ep2.mp4");
        Path f3 = tempDir.resolve("ep3.mp4");
        Files.write(f1, box1924);
        Files.write(f2, box1920);
        Files.write(f3, boxAvc);

        assertEquals(new com.cinemac.service.MovieRepoService.VideoSpec("hevc", 1924, 1080),
                com.cinemac.service.MovieRepoService.probeMp4VideoSpec(f1, null));
        assertEquals(new com.cinemac.service.MovieRepoService.VideoSpec("hevc", 1920, 1080),
                com.cinemac.service.MovieRepoService.probeMp4VideoSpec(f2, null));
        assertEquals(new com.cinemac.service.MovieRepoService.VideoSpec("h264", 1280, 720),
                com.cinemac.service.MovieRepoService.probeMp4VideoSpec(f3, null));
    }

    private static byte[] syntheticVisualSampleEntry(String fourCc, int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(90).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(90); // boxSize >= 78
        buf.put(fourCc.getBytes(StandardCharsets.US_ASCII)); // offset 4..7
        buf.position(32); // offset +28 from fourCc start
        buf.putShort((short) width);
        buf.putShort((short) height);
        return buf.array();
    }
}
