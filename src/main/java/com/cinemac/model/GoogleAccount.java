package com.cinemac.model;

public class GoogleAccount {
    private String id;
    private String label;
    private String email = "Chưa đăng nhập";
    private int debugPort;
    private boolean enabledAiStudio = true;
    private int tabCount = 2;
    private String linkPrompt = "https://aistudio.google.com/prompts/new_chat";
    private String status = "Chưa kiểm tra";

    public GoogleAccount() {}

    public GoogleAccount(String id, String label, int debugPort) {
        this.id = id;
        this.label = label;
        this.debugPort = debugPort;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public int getDebugPort() { return debugPort; }
    public void setDebugPort(int debugPort) { this.debugPort = debugPort; }
    public boolean isEnabledAiStudio() { return enabledAiStudio; }
    public void setEnabledAiStudio(boolean enabledAiStudio) { this.enabledAiStudio = enabledAiStudio; }
    public int getTabCount() { return tabCount; }
    public void setTabCount(int tabCount) { this.tabCount = tabCount; }
    public String getLinkPrompt() { return linkPrompt; }
    public void setLinkPrompt(String linkPrompt) { this.linkPrompt = linkPrompt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
