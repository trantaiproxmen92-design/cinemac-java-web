package io.github.openhongguo.web.model;

import java.time.Instant;

public record DeviceProfile(
        String deviceId,
        String installId,
        String cdid,
        String openudid,
        String clientudid,
        String oaid,
        String reqId,
        String ttreq,
        String storeRegion,
        String storeRegionSrc,
        String deviceBrand,
        String deviceModel,
        String osVersion,
        int osApi,
        String build,
        String resolution,
        int dpi,
        String channel,
        String appVersion,
        int versionCode,
        Instant createdAt
) {
    public String maskedDeviceId() {
        if (deviceId == null || deviceId.length() <= 6) {
            return "***";
        }
        return deviceId.substring(0, 3) + "***" + deviceId.substring(deviceId.length() - 3);
    }

    public boolean isGuestReady() {
        return notZero(deviceId) && notZero(installId)
                && notBlank(cdid) && notBlank(openudid)
                && notBlank(oaid) && notBlank(reqId)
                && notBlank(ttreq);
    }

    public String guestCookie() {
        return "passport_csrf_token=; passport_csrf_token_default=; store-region="
                + nonNull(storeRegion)
                + "; store-region-src=" + nonNull(storeRegionSrc)
                + "; install_id=" + nonNull(installId)
                + "; ttreq=" + nonNull(ttreq);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static boolean notZero(String s) {
        return notBlank(s) && !"0".equals(s);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
