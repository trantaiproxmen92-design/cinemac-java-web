package com.cinemac.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Mirrors CineMac's cached subtitle JSON format: {"bd": startSec, "kt": endSec, "chu": text}
 * extended with translated text, speaker role, gender, and translation status for multi-character dubbing.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SubtitleSegment {
    private int index;
    private double bd;
    private double kt;
    private String chu;
    private String translated;
    private String role = "Narrator";
    private String gender = "";
    private String voiceId;
    private boolean translatedOk = false;

    public SubtitleSegment() {}

    public SubtitleSegment(int index, double bd, double kt, String chu) {
        this.index = index;
        this.bd = bd;
        this.kt = kt;
        this.chu = chu;
    }

    public int getIndex() { return index; }
    public void setIndex(int index) { this.index = index; }
    public double getBd() { return bd; }
    public void setBd(double bd) { this.bd = bd; }
    public double getKt() { return kt; }
    public void setKt(double kt) { this.kt = kt; }
    public String getChu() { return chu; }
    public void setChu(String chu) { this.chu = chu; }
    public String getTranslated() { return translated; }
    public void setTranslated(String translated) { this.translated = translated; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getGender() { return gender; }
    public void setGender(String gender) { this.gender = gender; }
    public String getVoiceId() { return voiceId; }
    public void setVoiceId(String voiceId) { this.voiceId = voiceId; }
    public boolean isTranslatedOk() { return translatedOk; }
    public void setTranslatedOk(boolean translatedOk) { this.translatedOk = translatedOk; }
}
