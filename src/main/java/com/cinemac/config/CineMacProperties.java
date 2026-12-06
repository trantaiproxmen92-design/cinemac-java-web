package com.cinemac.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

@ConfigurationProperties(prefix = "cinemac")
public class CineMacProperties {
    private String dataDir = "./du_lieu";
    private String ffmpegPath = "ffmpeg";
    private String ffprobePath = "ffprobe";
    private String browserPath = "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe";
    private String whisperModelDir = "./du_lieu/models";
    private String whisperModelBaseUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main";
    private boolean whisperPreload = true;
    private String whisperDefaultModel = "large-v3-turbo";
    private String piperCmd = "./du_lieu/piper_venv/Scripts/piper.exe";
    private String piperModelDir = "./du_lieu/giong_piper";
    private String ytDlpPath = "./du_lieu/tools/yt-dlp.exe";
    private String aistudioUrl = "https://aistudio.google.com/prompts/new_chat";

    public String getDataDir() { return dataDir; }
    public void setDataDir(String dataDir) { this.dataDir = dataDir; }
    public String getFfmpegPath() {
        if (ffmpegPath != null && !ffmpegPath.isBlank()) {
            Path p = Paths.get(ffmpegPath.trim());
            if (Files.isRegularFile(p)) return p.toString();
        }
        for (String c : List.of(
                "./du_lieu/tools/ffmpeg.exe")) {
            if (Files.isRegularFile(Paths.get(c))) return c;
        }
        return (ffmpegPath != null && !ffmpegPath.isBlank()) ? ffmpegPath : "ffmpeg";
    }
    public void setFfmpegPath(String ffmpegPath) { this.ffmpegPath = ffmpegPath; }
    public String getFfprobePath() {
        if (ffprobePath != null && !ffprobePath.isBlank()) {
            Path p = Paths.get(ffprobePath.trim());
            if (Files.isRegularFile(p)) return p.toString();
        }
        Path ffParent = Paths.get(getFfmpegPath()).toAbsolutePath().normalize().getParent();
        if (ffParent != null) {
            Path sib = ffParent.resolve("ffprobe.exe");
            if (Files.isRegularFile(sib)) return sib.toString();
        }
        if (Files.isRegularFile(Paths.get("./du_lieu/tools/ffprobe.exe"))) return "./du_lieu/tools/ffprobe.exe";
        return (ffprobePath != null && !ffprobePath.isBlank()) ? ffprobePath : "ffprobe";
    }
    public void setFfprobePath(String ffprobePath) { this.ffprobePath = ffprobePath; }
    public String getBrowserPath() { return browserPath; }
    public void setBrowserPath(String browserPath) { this.browserPath = browserPath; }
    public String getWhisperModelDir() { return whisperModelDir; }
    public void setWhisperModelDir(String whisperModelDir) { this.whisperModelDir = whisperModelDir; }
    public String getWhisperModelBaseUrl() { return whisperModelBaseUrl; }
    public void setWhisperModelBaseUrl(String whisperModelBaseUrl) { this.whisperModelBaseUrl = whisperModelBaseUrl; }
    public boolean isWhisperPreload() { return whisperPreload; }
    public void setWhisperPreload(boolean whisperPreload) { this.whisperPreload = whisperPreload; }
    public String getWhisperDefaultModel() { return whisperDefaultModel; }
    public void setWhisperDefaultModel(String whisperDefaultModel) { this.whisperDefaultModel = whisperDefaultModel; }
    public String getPiperCmd() { return piperCmd; }
    public void setPiperCmd(String piperCmd) { this.piperCmd = piperCmd; }
    public String getPiperModelDir() { return piperModelDir; }
    public void setPiperModelDir(String piperModelDir) { this.piperModelDir = piperModelDir; }
    public String getYtDlpPath() { return ytDlpPath; }
    public void setYtDlpPath(String ytDlpPath) { this.ytDlpPath = ytDlpPath; }
    public String getAistudioUrl() { return aistudioUrl; }
    public void setAistudioUrl(String aistudioUrl) { this.aistudioUrl = aistudioUrl; }
}
