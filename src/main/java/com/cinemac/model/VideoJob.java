package com.cinemac.model;

import java.util.ArrayList;
import java.util.List;

public class VideoJob {
    private String id;
    private String fileName;
    private String inputPath;
    private String outputPath;
    private String status = "Chờ xử lý";
    private int progress = 0;
    private String lastMessage = "";
    private List<SubtitleSegment> segments = new ArrayList<>();

    public VideoJob() {}

    public VideoJob(String id, String fileName, String inputPath) {
        this.id = id;
        this.fileName = fileName;
        this.inputPath = inputPath;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getFileName() { return fileName; }
    public void setFileName(String fileName) { this.fileName = fileName; }
    public String getInputPath() { return inputPath; }
    public void setInputPath(String inputPath) { this.inputPath = inputPath; }
    public String getOutputPath() { return outputPath; }
    public void setOutputPath(String outputPath) { this.outputPath = outputPath; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public int getProgress() { return progress; }
    public void setProgress(int progress) { this.progress = progress; }
    public String getLastMessage() { return lastMessage; }
    public void setLastMessage(String lastMessage) { this.lastMessage = lastMessage; }
    public List<SubtitleSegment> getSegments() { return segments; }
    public void setSegments(List<SubtitleSegment> segments) { this.segments = segments; }
}
