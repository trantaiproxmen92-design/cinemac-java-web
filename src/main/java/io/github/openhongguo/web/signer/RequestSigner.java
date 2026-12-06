package io.github.openhongguo.web.signer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public interface RequestSigner {
    enum SignProfile {
        STANDARD,
        PLAYBACK_V5,
        PLAYBACK_LEGACY
    }

    record SignedRequest(String url, Map<String, String> headers, long ticketMillis) {}

    Map<String, String> sign(String method, String url, Map<String, String> headers, byte[] body);

    default SignedRequest signPairs(
            String method,
            String basePathUrl,
            List<Map.Entry<String, String>> orderedQueryPairs,
            Map<String, String> baseHeaders,
            byte[] body,
            long nowMillis,
            SignProfile profile
    ) {
        List<Map.Entry<String, String>> pairs = new ArrayList<>(orderedQueryPairs);
        if (profile == SignProfile.PLAYBACK_V5) {
            boolean replaced = false;
            for (int i = 0; i < pairs.size(); i++) {
                if ("_rticket".equals(pairs.get(i).getKey())) {
                    pairs.set(i, Map.entry("_rticket", Long.toString(nowMillis)));
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                pairs.add(Map.entry("_rticket", Long.toString(nowMillis)));
            }
        } else {
            pairs.add(Map.entry("ts", Long.toString(nowMillis / 1000L)));
            pairs.add(Map.entry("_rticket", Long.toString(nowMillis)));
        }
        String query = SigningPrimitives.encodeQuery(pairs);
        String fullUrl = query.isEmpty() ? basePathUrl : basePathUrl + "?" + query;
        Map<String, String> headers = sign(method, fullUrl, baseHeaders, body);
        return new SignedRequest(fullUrl, headers, nowMillis);
    }

    String mode();
}
