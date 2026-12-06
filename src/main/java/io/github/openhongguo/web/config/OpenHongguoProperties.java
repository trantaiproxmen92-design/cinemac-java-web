package io.github.openhongguo.web.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "openhongguo")
public class OpenHongguoProperties {
    private String apiOrigin = "https://api5-normal-sinfonlinea.fqnovel.com";
    private String registerOrigin = "https://log5-applog-lq.fqnovel.com";
    private String distributionOrigin = "https://api5-normal-sinfonlinea.fqnovel.com";
    private String signerUrl = "";
    private String signerToken = "";
    private String profilePath = "anonymous.json";
    private int retryAttempts = 3;
    private int deviceResets = 2;
    private int timeoutSeconds = 30;
    private DeviceConfig device = new DeviceConfig();

    public static class DeviceConfig {
        private String brand = "Xiaomi";
        private String model = "23127PN0CC";
        private String marketName = "Xiaomi 14";
        private String osVersion = "14";
        private int osApi = 34;
        private String build = "UKQ1.230804.001";
        private String resolution = "1200*2670";
        private int dpi = 460;
        private String channel = "xiaomi_8662_64";
        private String appVersion = "7.3.9.32";
        private int versionCode = 73932;

        public String getBrand() { return brand; }
        public void setBrand(String brand) { this.brand = brand; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getMarketName() { return marketName; }
        public void setMarketName(String marketName) { this.marketName = marketName; }
        public String getOsVersion() { return osVersion; }
        public void setOsVersion(String osVersion) { this.osVersion = osVersion; }
        public int getOsApi() { return osApi; }
        public void setOsApi(int osApi) { this.osApi = osApi; }
        public String getBuild() { return build; }
        public void setBuild(String build) { this.build = build; }
        public String getResolution() { return resolution; }
        public void setResolution(String resolution) { this.resolution = resolution; }
        public int getDpi() { return dpi; }
        public void setDpi(int dpi) { this.dpi = dpi; }
        public String getChannel() { return channel; }
        public void setChannel(String channel) { this.channel = channel; }
        public String getAppVersion() { return appVersion; }
        public void setAppVersion(String appVersion) { this.appVersion = appVersion; }
        public int getVersionCode() { return versionCode; }
        public void setVersionCode(int versionCode) { this.versionCode = versionCode; }
    }

    public String getApiOrigin() { return apiOrigin; }
    public void setApiOrigin(String apiOrigin) { this.apiOrigin = apiOrigin; }
    public String getRegisterOrigin() { return registerOrigin; }
    public void setRegisterOrigin(String registerOrigin) { this.registerOrigin = registerOrigin; }
    public String getDistributionOrigin() { return distributionOrigin; }
    public void setDistributionOrigin(String distributionOrigin) { this.distributionOrigin = distributionOrigin; }
    public String getSignerUrl() { return signerUrl; }
    public void setSignerUrl(String signerUrl) { this.signerUrl = signerUrl; }
    public String getSignerToken() { return signerToken; }
    public void setSignerToken(String signerToken) { this.signerToken = signerToken; }
    public String getProfilePath() { return profilePath; }
    public void setProfilePath(String profilePath) { this.profilePath = profilePath; }
    public int getRetryAttempts() { return retryAttempts; }
    public void setRetryAttempts(int retryAttempts) { this.retryAttempts = retryAttempts; }
    public int getDeviceResets() { return deviceResets; }
    public void setDeviceResets(int deviceResets) { this.deviceResets = deviceResets; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public DeviceConfig getDevice() { return device; }
    public void setDevice(DeviceConfig device) { this.device = device; }
}
