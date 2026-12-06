package com.cinemac.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class StudioSettings {
    // AI provider & translation settings
    private String externalWatchDir = "";
    private String aiProvider = "aistudio_web"; // aistudio_web | gemini_api
    private String geminiApiKey = "";
    private String geminiApiKeys = "";
    private String model = "gemini-2.5-flash";
    private boolean hideBrowser = true;
    private boolean clearChatAfter = true;
    private int chunkSize = 140;
    private int threads = 2;
    private int timeoutSec = 180;
    private String roleTagMode = "clean"; // clean | gender | multi_char
    private boolean keepRoleTagInSrt = false;
    private boolean skipAiTranslate = false;

    // Source & output video settings
    private String subtitleMode = "kep_v5"; // kep_v5 | auto | whisper_jni | rapid_ocr | srt_only | srt_translated
    private String whisperModel = "large-v3-turbo"; // large-v3 | large-v3-turbo | large-v3-turbo-q5_0 | medium-q5_0 | medium | small | base | tiny
    private boolean vadEnabled = true;
    private double ocrFps = 3.0;
    private String sourceLang = "zh";
    private String targetLang = "vi";
    private String hotTopic = "auto";
    private String genre = "auto";
    private String glossary = "";
    private int originalVolume = 20;
    private boolean muteOriginal = false;
    private boolean duckingEnabled = true;
    private int duckingPercent = 65;

    // Subtitle burn-in, styling & video post-processing
    private boolean burnSubtitles = true;
    private String subAnimation = "none"; // none | pop | fade | slide | karaoke
    private String fontName = "Arial";
    private int fontSize = 52;
    private int subScale = 100;
    private int posY = 88;
    private String subTextColor = "#FFFFFF";
    private String subOutlineColor = "#000000";
    private int subOutlineWidth = 2;
    private boolean subBgBox = false;
    private String subBgColor = "#000000";
    private int subBgOpacity = 78;
    private boolean subGlowEnabled = false;
    private String subGlowColor = "#38bdf8";
    private int subGlowRadius = 25;
    private double subDelaySec = 0.0;
    private boolean autoAlignSubAndBlur = false;
    private boolean blurEnabled = false;
    private String blurMode = "boxblur"; // boxblur | delogo
    private int blurStrength = 20;
    private int blurX = 8;
    private int blurY = 82;
    private int blurW = 84;
    private int blurH = 12;
    private boolean flipHorizontal = false;
    private String outputPreset = "original"; // original | 1080p | 2k | 4k | 720p | portrait_9_16
    private int outputFps = 0; // 0 = original, 24, 25, 30, 60
    private int zoomPercent = 100; // 100..150
    private boolean loopVideoIfShort = false;
    private double trimStartSec = 0.0;
    private double trimEndSec = 0.0;

    // AI vocal separation, GPU & BGM mixing
    private boolean vocalRemoveEnabled = false;
    private String vocalRemoveMode = "dsp_fast"; // dsp_fast | ai_deep
    private int bgAfterSepVolume = 85;
    private boolean gpuEnabled = false;
    private String bgmPath = "";
    private List<String> bgmSlots = new ArrayList<>(List.of("", "", "", ""));
    private int bgmVolume = 20;
    private boolean bgmLoop = true;

    // 6-layer anti-copyright & color/transform
    private boolean antiCopyAll = false;
    private boolean antiCopyMicroShift = false;
    private boolean antiCopyGrain = false;
    private boolean antiCopyColorShift = false;
    private boolean antiCopyAudioMod = false;
    private boolean antiCopyGop = false;
    private boolean antiCopyOverscan = false;
    private double rotateDeg = 0.0;
    private String colorEffect = "none"; // none | vignette | sharpen | vintage
    private int brightness = 0;
    private int contrast = 100;
    private int saturation = 100;

    // Channel branding: 4 logo slots, frame PNG, static text & watermark
    private boolean logoEnabled = false;
    private String logoPath = "";
    private List<String> logoSlots = new ArrayList<>(List.of("", "", "", ""));
    private int logoSize = 12;
    private int logoX = 4;
    private int logoY = 4;
    private double logoDelaySec = 0.0;
    private boolean frameEnabled = false;
    private String framePath = "";
    private boolean staticTextEnabled = false;
    private String staticText = "";
    private String staticTextColor = "#FFFFFF";
    private int staticTextSize = 34;
    private int staticTextY = 92;
    private boolean watermarkEnabled = false;
    private String watermarkText = "";
    private String watermarkColor = "#FFFFFF";
    private String watermarkMode = "bounce"; // bounce | wave | corners | fixed

    // Voiceover & multi-character dubbing settings
    private boolean voiceoverEnabled = true;
    private String dubbingMode = "single"; // single | dual_gender | multi_char | auto_smart
    private String voiceEngine = "edge_neural"; // edge_neural | piper
    private String voiceId = "vi-VN-HoaiMyNeural";
    private String maleVoiceId = "vi-VN-NamMinhNeural";
    private String femaleVoiceId = "vi-VN-HoaiMyNeural";
    private double voiceSpeed = 1.0;
    private int voicePitchHz = 0;
    private double maxSyncSpeed = 1.40;
    private String syncMode = "smart"; // smart | strict | natural
    private double silenceGapSec = 0.15;
    private int ttsThreads = 2;
    private boolean loudnormEnabled = true;
    private boolean smoothGenderPronouns = true;
    private double piperNoiseScale = 0.67;
    private double piperNoiseW = 0.80;
    private String pronunciationDict = "";
    private Map<String, String> roleVoiceMap = new LinkedHashMap<>();

    public String getExternalWatchDir() { return externalWatchDir; }
    public void setExternalWatchDir(String externalWatchDir) { this.externalWatchDir = externalWatchDir; }
    public String getAiProvider() { return aiProvider; }
    public void setAiProvider(String aiProvider) { this.aiProvider = aiProvider; }
    public String getGeminiApiKey() { return geminiApiKey; }
    public void setGeminiApiKey(String geminiApiKey) { this.geminiApiKey = geminiApiKey; }
    public String getGeminiApiKeys() { return geminiApiKeys; }
    public void setGeminiApiKeys(String geminiApiKeys) { this.geminiApiKeys = geminiApiKeys; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public boolean isHideBrowser() { return hideBrowser; }
    public void setHideBrowser(boolean hideBrowser) { this.hideBrowser = hideBrowser; }
    public boolean isClearChatAfter() { return clearChatAfter; }
    public void setClearChatAfter(boolean clearChatAfter) { this.clearChatAfter = clearChatAfter; }
    public int getChunkSize() { return chunkSize; }
    public void setChunkSize(int chunkSize) { this.chunkSize = chunkSize; }
    public int getThreads() { return threads; }
    public void setThreads(int threads) { this.threads = threads; }
    public int getTimeoutSec() { return timeoutSec; }
    public void setTimeoutSec(int timeoutSec) { this.timeoutSec = timeoutSec; }
    public String getRoleTagMode() { return roleTagMode; }
    public void setRoleTagMode(String roleTagMode) { this.roleTagMode = roleTagMode; }
    public boolean isKeepRoleTagInSrt() { return keepRoleTagInSrt; }
    public void setKeepRoleTagInSrt(boolean keepRoleTagInSrt) { this.keepRoleTagInSrt = keepRoleTagInSrt; }

    public String getSubtitleMode() { return subtitleMode; }
    public void setSubtitleMode(String subtitleMode) { this.subtitleMode = subtitleMode; }
    public String getWhisperModel() { return whisperModel; }
    public void setWhisperModel(String whisperModel) { this.whisperModel = whisperModel; }
    public boolean isVadEnabled() { return vadEnabled; }
    public void setVadEnabled(boolean vadEnabled) { this.vadEnabled = vadEnabled; }
    public double getOcrFps() { return ocrFps; }
    public void setOcrFps(double ocrFps) { this.ocrFps = ocrFps; }
    public String getSourceLang() { return sourceLang; }
    public void setSourceLang(String sourceLang) { this.sourceLang = sourceLang; }
    public String getTargetLang() { return targetLang; }
    public void setTargetLang(String targetLang) { this.targetLang = targetLang; }
    public String getHotTopic() { return hotTopic; }
    public void setHotTopic(String hotTopic) { this.hotTopic = hotTopic; }
    public String getGenre() { return genre; }
    public void setGenre(String genre) { this.genre = genre; }
    public String getGlossary() { return glossary; }
    public void setGlossary(String glossary) { this.glossary = glossary; }
    public int getOriginalVolume() { return originalVolume; }
    public void setOriginalVolume(int originalVolume) { this.originalVolume = originalVolume; }
    public boolean isMuteOriginal() { return muteOriginal; }
    public void setMuteOriginal(boolean muteOriginal) { this.muteOriginal = muteOriginal; }
    public boolean isDuckingEnabled() { return duckingEnabled; }
    public void setDuckingEnabled(boolean duckingEnabled) { this.duckingEnabled = duckingEnabled; }
    public int getDuckingPercent() { return duckingPercent; }
    public void setDuckingPercent(int duckingPercent) { this.duckingPercent = duckingPercent; }

    public boolean isBurnSubtitles() { return burnSubtitles; }
    public void setBurnSubtitles(boolean burnSubtitles) { this.burnSubtitles = burnSubtitles; }
    public String getFontName() { return fontName; }
    public void setFontName(String fontName) { this.fontName = fontName; }
    public int getFontSize() { return fontSize; }
    public void setFontSize(int fontSize) { this.fontSize = fontSize; }
    public int getPosY() { return posY; }
    public void setPosY(int posY) { this.posY = posY; }
    public String getSubTextColor() { return subTextColor; }
    public void setSubTextColor(String subTextColor) { this.subTextColor = subTextColor; }
    public String getSubOutlineColor() { return subOutlineColor; }
    public void setSubOutlineColor(String subOutlineColor) { this.subOutlineColor = subOutlineColor; }
    public int getSubOutlineWidth() { return subOutlineWidth; }
    public void setSubOutlineWidth(int subOutlineWidth) { this.subOutlineWidth = subOutlineWidth; }
    public boolean isSubBgBox() { return subBgBox; }
    public void setSubBgBox(boolean subBgBox) { this.subBgBox = subBgBox; }
    public boolean isBlurEnabled() { return blurEnabled; }
    public void setBlurEnabled(boolean blurEnabled) { this.blurEnabled = blurEnabled; }
    public String getBlurMode() { return blurMode; }
    public void setBlurMode(String blurMode) { this.blurMode = blurMode; }
    public int getBlurX() { return blurX; }
    public void setBlurX(int blurX) { this.blurX = blurX; }
    public int getBlurY() { return blurY; }
    public void setBlurY(int blurY) { this.blurY = blurY; }
    public int getBlurW() { return blurW; }
    public void setBlurW(int blurW) { this.blurW = blurW; }
    public int getBlurH() { return blurH; }
    public void setBlurH(int blurH) { this.blurH = blurH; }
    public boolean isFlipHorizontal() { return flipHorizontal; }
    public void setFlipHorizontal(boolean flipHorizontal) { this.flipHorizontal = flipHorizontal; }
    public String getOutputPreset() { return outputPreset; }
    public void setOutputPreset(String outputPreset) { this.outputPreset = outputPreset; }

    public boolean isVoiceoverEnabled() { return voiceoverEnabled; }
    public void setVoiceoverEnabled(boolean voiceoverEnabled) { this.voiceoverEnabled = voiceoverEnabled; }
    public String getDubbingMode() { return dubbingMode; }
    public void setDubbingMode(String dubbingMode) { this.dubbingMode = dubbingMode; }
    public String getVoiceEngine() { return voiceEngine; }
    public void setVoiceEngine(String voiceEngine) { this.voiceEngine = voiceEngine; }
    public String getVoiceId() { return voiceId; }
    public void setVoiceId(String voiceId) { this.voiceId = voiceId; }
    public String getMaleVoiceId() { return maleVoiceId; }
    public void setMaleVoiceId(String maleVoiceId) { this.maleVoiceId = maleVoiceId; }
    public String getFemaleVoiceId() { return femaleVoiceId; }
    public void setFemaleVoiceId(String femaleVoiceId) { this.femaleVoiceId = femaleVoiceId; }
    public double getVoiceSpeed() { return voiceSpeed; }
    public void setVoiceSpeed(double voiceSpeed) { this.voiceSpeed = voiceSpeed; }
    public int getVoicePitchHz() { return voicePitchHz; }
    public void setVoicePitchHz(int voicePitchHz) { this.voicePitchHz = voicePitchHz; }
    public double getMaxSyncSpeed() { return maxSyncSpeed; }
    public void setMaxSyncSpeed(double maxSyncSpeed) { this.maxSyncSpeed = maxSyncSpeed; }
    public String getSyncMode() { return syncMode; }
    public void setSyncMode(String syncMode) { this.syncMode = syncMode; }
    public double getSilenceGapSec() { return silenceGapSec; }
    public void setSilenceGapSec(double silenceGapSec) { this.silenceGapSec = silenceGapSec; }
    public int getTtsThreads() { return ttsThreads; }
    public void setTtsThreads(int ttsThreads) { this.ttsThreads = ttsThreads; }
    public boolean isLoudnormEnabled() { return loudnormEnabled; }
    public void setLoudnormEnabled(boolean loudnormEnabled) { this.loudnormEnabled = loudnormEnabled; }
    public String getPronunciationDict() { return pronunciationDict; }
    public void setPronunciationDict(String pronunciationDict) { this.pronunciationDict = pronunciationDict; }
    public Map<String, String> getRoleVoiceMap() { return roleVoiceMap; }
    public void setRoleVoiceMap(Map<String, String> roleVoiceMap) {
        this.roleVoiceMap = roleVoiceMap != null ? roleVoiceMap : new LinkedHashMap<>();
    }

    public boolean isVocalRemoveEnabled() { return vocalRemoveEnabled; }
    public void setVocalRemoveEnabled(boolean vocalRemoveEnabled) { this.vocalRemoveEnabled = vocalRemoveEnabled; }
    public String getVocalRemoveMode() { return vocalRemoveMode; }
    public void setVocalRemoveMode(String vocalRemoveMode) { this.vocalRemoveMode = vocalRemoveMode; }
    public int getBgAfterSepVolume() { return bgAfterSepVolume; }
    public void setBgAfterSepVolume(int bgAfterSepVolume) { this.bgAfterSepVolume = bgAfterSepVolume; }
    public boolean isGpuEnabled() { return gpuEnabled; }
    public void setGpuEnabled(boolean gpuEnabled) { this.gpuEnabled = gpuEnabled; }
    public String getBgmPath() { return bgmPath; }
    public void setBgmPath(String bgmPath) { this.bgmPath = bgmPath; }
    public List<String> getBgmSlots() { return bgmSlots; }
    public void setBgmSlots(List<String> bgmSlots) {
        this.bgmSlots = bgmSlots != null ? new ArrayList<>(bgmSlots) : new ArrayList<>(List.of("", "", "", ""));
    }
    public int getBgmVolume() { return bgmVolume; }
    public void setBgmVolume(int bgmVolume) { this.bgmVolume = bgmVolume; }
    public boolean isBgmLoop() { return bgmLoop; }
    public void setBgmLoop(boolean bgmLoop) { this.bgmLoop = bgmLoop; }

    public boolean isAntiCopyAll() { return antiCopyAll; }
    public void setAntiCopyAll(boolean antiCopyAll) { this.antiCopyAll = antiCopyAll; }
    public boolean isAntiCopyMicroShift() { return antiCopyMicroShift; }
    public void setAntiCopyMicroShift(boolean antiCopyMicroShift) { this.antiCopyMicroShift = antiCopyMicroShift; }
    public boolean isAntiCopyGrain() { return antiCopyGrain; }
    public void setAntiCopyGrain(boolean antiCopyGrain) { this.antiCopyGrain = antiCopyGrain; }
    public boolean isAntiCopyColorShift() { return antiCopyColorShift; }
    public void setAntiCopyColorShift(boolean antiCopyColorShift) { this.antiCopyColorShift = antiCopyColorShift; }
    public boolean isAntiCopyAudioMod() { return antiCopyAudioMod; }
    public void setAntiCopyAudioMod(boolean antiCopyAudioMod) { this.antiCopyAudioMod = antiCopyAudioMod; }
    public boolean isAntiCopyGop() { return antiCopyGop; }
    public void setAntiCopyGop(boolean antiCopyGop) { this.antiCopyGop = antiCopyGop; }
    public boolean isAntiCopyOverscan() { return antiCopyOverscan; }
    public void setAntiCopyOverscan(boolean antiCopyOverscan) { this.antiCopyOverscan = antiCopyOverscan; }
    public double getRotateDeg() { return rotateDeg; }
    public void setRotateDeg(double rotateDeg) { this.rotateDeg = rotateDeg; }
    public String getColorEffect() { return colorEffect; }
    public void setColorEffect(String colorEffect) { this.colorEffect = colorEffect; }
    public int getBrightness() { return brightness; }
    public void setBrightness(int brightness) { this.brightness = brightness; }
    public int getContrast() { return contrast; }
    public void setContrast(int contrast) { this.contrast = contrast; }
    public int getSaturation() { return saturation; }
    public void setSaturation(int saturation) { this.saturation = saturation; }

    public boolean isLogoEnabled() { return logoEnabled; }
    public void setLogoEnabled(boolean logoEnabled) { this.logoEnabled = logoEnabled; }
    public String getLogoPath() { return logoPath; }
    public void setLogoPath(String logoPath) { this.logoPath = logoPath; }
    public List<String> getLogoSlots() { return logoSlots; }
    public void setLogoSlots(List<String> logoSlots) {
        this.logoSlots = logoSlots != null ? new ArrayList<>(logoSlots) : new ArrayList<>(List.of("", "", "", ""));
    }
    public int getLogoSize() { return logoSize; }
    public void setLogoSize(int logoSize) { this.logoSize = logoSize; }
    public int getLogoX() { return logoX; }
    public void setLogoX(int logoX) { this.logoX = logoX; }
    public int getLogoY() { return logoY; }
    public void setLogoY(int logoY) { this.logoY = logoY; }
    public double getLogoDelaySec() { return logoDelaySec; }
    public void setLogoDelaySec(double logoDelaySec) { this.logoDelaySec = logoDelaySec; }
    public boolean isFrameEnabled() { return frameEnabled; }
    public void setFrameEnabled(boolean frameEnabled) { this.frameEnabled = frameEnabled; }
    public String getFramePath() { return framePath; }
    public void setFramePath(String framePath) { this.framePath = framePath; }
    public boolean isStaticTextEnabled() { return staticTextEnabled; }
    public void setStaticTextEnabled(boolean staticTextEnabled) { this.staticTextEnabled = staticTextEnabled; }
    public String getStaticText() { return staticText; }
    public void setStaticText(String staticText) { this.staticText = staticText; }
    public String getStaticTextColor() { return staticTextColor; }
    public void setStaticTextColor(String staticTextColor) { this.staticTextColor = staticTextColor; }
    public boolean isWatermarkEnabled() { return watermarkEnabled; }
    public void setWatermarkEnabled(boolean watermarkEnabled) { this.watermarkEnabled = watermarkEnabled; }
    public String getWatermarkText() { return watermarkText; }
    public void setWatermarkText(String watermarkText) { this.watermarkText = watermarkText; }
    public String getWatermarkColor() { return watermarkColor; }
    public void setWatermarkColor(String watermarkColor) { this.watermarkColor = watermarkColor; }
    public String getWatermarkMode() { return watermarkMode; }
    public void setWatermarkMode(String watermarkMode) { this.watermarkMode = watermarkMode; }

    public boolean isSkipAiTranslate() { return skipAiTranslate; }
    public void setSkipAiTranslate(boolean skipAiTranslate) { this.skipAiTranslate = skipAiTranslate; }
    public String getSubAnimation() { return subAnimation; }
    public void setSubAnimation(String subAnimation) { this.subAnimation = subAnimation; }
    public int getSubScale() { return subScale; }
    public void setSubScale(int subScale) { this.subScale = subScale; }
    public String getSubBgColor() { return subBgColor; }
    public void setSubBgColor(String subBgColor) { this.subBgColor = subBgColor; }
    public int getSubBgOpacity() { return subBgOpacity; }
    public void setSubBgOpacity(int subBgOpacity) { this.subBgOpacity = subBgOpacity; }
    public boolean isSubGlowEnabled() { return subGlowEnabled; }
    public void setSubGlowEnabled(boolean subGlowEnabled) { this.subGlowEnabled = subGlowEnabled; }
    public String getSubGlowColor() { return subGlowColor; }
    public void setSubGlowColor(String subGlowColor) { this.subGlowColor = subGlowColor; }
    public int getSubGlowRadius() { return subGlowRadius; }
    public void setSubGlowRadius(int subGlowRadius) { this.subGlowRadius = subGlowRadius; }
    public double getSubDelaySec() { return subDelaySec; }
    public void setSubDelaySec(double subDelaySec) { this.subDelaySec = subDelaySec; }
    public boolean isAutoAlignSubAndBlur() { return autoAlignSubAndBlur; }
    public void setAutoAlignSubAndBlur(boolean autoAlignSubAndBlur) { this.autoAlignSubAndBlur = autoAlignSubAndBlur; }
    public int getBlurStrength() { return blurStrength; }
    public void setBlurStrength(int blurStrength) { this.blurStrength = blurStrength; }
    public int getOutputFps() { return outputFps; }
    public void setOutputFps(int outputFps) { this.outputFps = outputFps; }
    public int getZoomPercent() { return zoomPercent; }
    public void setZoomPercent(int zoomPercent) { this.zoomPercent = zoomPercent; }
    public boolean isLoopVideoIfShort() { return loopVideoIfShort; }
    public void setLoopVideoIfShort(boolean loopVideoIfShort) { this.loopVideoIfShort = loopVideoIfShort; }
    public double getTrimStartSec() { return trimStartSec; }
    public void setTrimStartSec(double trimStartSec) { this.trimStartSec = trimStartSec; }
    public double getTrimEndSec() { return trimEndSec; }
    public void setTrimEndSec(double trimEndSec) { this.trimEndSec = trimEndSec; }
    public int getStaticTextSize() { return staticTextSize; }
    public void setStaticTextSize(int staticTextSize) { this.staticTextSize = staticTextSize; }
    public int getStaticTextY() { return staticTextY; }
    public void setStaticTextY(int staticTextY) { this.staticTextY = staticTextY; }
    public boolean isSmoothGenderPronouns() { return smoothGenderPronouns; }
    public void setSmoothGenderPronouns(boolean smoothGenderPronouns) { this.smoothGenderPronouns = smoothGenderPronouns; }
    public double getPiperNoiseScale() { return piperNoiseScale; }
    public void setPiperNoiseScale(double piperNoiseScale) { this.piperNoiseScale = piperNoiseScale; }
    public double getPiperNoiseW() { return piperNoiseW; }
    public void setPiperNoiseW(double piperNoiseW) { this.piperNoiseW = piperNoiseW; }
}
