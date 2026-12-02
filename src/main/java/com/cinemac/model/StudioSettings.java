package com.cinemac.model;

public class StudioSettings {
    // AI provider & translation settings (matching cai_dat.json)
    private String aiProvider = "aistudio_web"; // aistudio_web | gemini_api
    private String geminiApiKey = "";
    private String model = "gemini-2.5-flash";
    private boolean hideBrowser = true;
    private boolean clearChatAfter = true;
    private int chunkSize = 140;
    private int threads = 2;
    private int timeoutSec = 180;

    // Source & output video settings
    private String subtitleMode = "auto"; // auto | whisper_jni | rapid_ocr
    private String whisperModel = "small"; // tiny | base | small | medium
    private boolean vadEnabled = true;
    private double ocrFps = 2.0;
    private String sourceLang = "zh";
    private String targetLang = "vi";
    private String hotTopic = "auto";
    private String genre = "auto";
    private String glossary = "";
    private int originalVolume = 20;
    private boolean duckingEnabled = true;
    private int duckingPercent = 65;

    // Subtitle burn-in & blur settings
    private boolean burnSubtitles = true;
    private String fontName = "Arial";
    private int fontSize = 52;
    private int posY = 88;
    private boolean blurEnabled = false;
    private int blurX = 8;
    private int blurY = 82;
    private int blurW = 84;
    private int blurH = 12;

    // Voiceover settings
    private boolean voiceoverEnabled = true;
    private String voiceEngine = "edge_neural"; // edge_neural | piper
    private String voiceId = "vi-VN-HoaiMyNeural";
    private double voiceSpeed = 1.0;
    private double maxSyncSpeed = 1.40;

    public String getAiProvider() { return aiProvider; }
    public void setAiProvider(String aiProvider) { this.aiProvider = aiProvider; }
    public String getGeminiApiKey() { return geminiApiKey; }
    public void setGeminiApiKey(String geminiApiKey) { this.geminiApiKey = geminiApiKey; }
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
    public boolean isBlurEnabled() { return blurEnabled; }
    public void setBlurEnabled(boolean blurEnabled) { this.blurEnabled = blurEnabled; }
    public int getBlurX() { return blurX; }
    public void setBlurX(int blurX) { this.blurX = blurX; }
    public int getBlurY() { return blurY; }
    public void setBlurY(int blurY) { this.blurY = blurY; }
    public int getBlurW() { return blurW; }
    public void setBlurW(int blurW) { this.blurW = blurW; }
    public int getBlurH() { return blurH; }
    public void setBlurH(int blurH) { this.blurH = blurH; }
    public boolean isVoiceoverEnabled() { return voiceoverEnabled; }
    public void setVoiceoverEnabled(boolean voiceoverEnabled) { this.voiceoverEnabled = voiceoverEnabled; }
    public String getVoiceEngine() { return voiceEngine; }
    public void setVoiceEngine(String voiceEngine) { this.voiceEngine = voiceEngine; }
    public String getVoiceId() { return voiceId; }
    public void setVoiceId(String voiceId) { this.voiceId = voiceId; }
    public double getVoiceSpeed() { return voiceSpeed; }
    public void setVoiceSpeed(double voiceSpeed) { this.voiceSpeed = voiceSpeed; }
    public double getMaxSyncSpeed() { return maxSyncSpeed; }
    public void setMaxSyncSpeed(double maxSyncSpeed) { this.maxSyncSpeed = maxSyncSpeed; }
}
