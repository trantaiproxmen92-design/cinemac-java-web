package com.cinemac;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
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
}
