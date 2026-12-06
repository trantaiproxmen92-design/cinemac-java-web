package io.github.openhongguo.web.signer;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BuiltinSignerTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void sm3MatchesPublishedVectorForAbc() {
        byte[] digest = SigningPrimitives.sm3Sum("abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0", HEX.formatHex(digest));
    }

    @Test
    void gorgonAndHeliosMatchGoldenSdkVectors() {
        String[][] vectors = {
                {
                        "query=abc&aid=8662&device_id=1234567890123456&iid=1234567890123457&version_code=74332&version_name=7.4.3.32&ts=1763460000&_rticket=1763460000138",
                        "-",
                        "1763460000",
                        "8404404e0800f6030cd5f47e8608297fb2ddb2c48bc2b0975826",
                        "1XzNUi2r8kKRJQp9+56mJPL82zIHMvzd1XnT6Xd8B/srJo8r"
                },
                {
                        "aid=8662&device_id=1234567890123456&iid=1234567890123457&version_name=7.4.3.32&device_platform=android&_rticket=1763460000123",
                        "7b2264725f7363656e65223a22706c61796572222c226d697865645f766964656f5f69645f6d6170223a7b2231303034223a5b2237343231303532363138383439363637225d7d7d",
                        "1763460000",
                        "8404004e0800b3e42f1f2a722d543b923da09c55ea6256937041",
                        "AhIPa+9QUH5Hm3IP8fv16LbOaFXjl1vSLBMJYZNhyrlBeEGg"
                }
        };

        byte[] emuFlags = { 0x08, 0, 0, 0, 0, 0, 0, 0 };
        for (String[] v : vectors) {
            String query = v[0];
            byte[] body = "-".equals(v[1]) ? null : HEX.parseHex(v[1]);
            int ts = Integer.parseUnsignedInt(v[2]);
            byte[] g = HEX.parseHex(v[3]);
            int gorgonRnd = (g[2] & 0xFF) | ((g[3] & 0xFF) << 8);
            assertEquals(v[3], MedusaSigner.xGorgonFlags(query, body, body != null, ts, gorgonRnd, emuFlags));

            byte[] h = Base64.getDecoder().decode(v[4]);
            int heliosRnd = SigningPrimitives.getLe32(h, 0);
            assertEquals(v[4], MedusaSigner.heliosV5(ts, heliosRnd));
        }
    }

    @Test
    void builtinSignerProducesValidHeadersForGetAndPlaybackV5() {
        BuiltinSigner signer = new BuiltinSigner();
        List<Map.Entry<String, String>> pairs = List.of(
                Map.entry("device_id", "1234567890123456"),
                Map.entry("iid", "1234567890123457"),
                Map.entry("device_type", "23127PN0CC"),
                Map.entry("device_brand", "Xiaomi"),
                Map.entry("os_version", "14"),
                Map.entry("version_name", "7.3.9.32")
        );
        RequestSigner.SignedRequest getReq = signer.signPairs(
                "GET", "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/bookmall/tab/v",
                pairs, Map.of(), null, 1763460000100L, RequestSigner.SignProfile.STANDARD
        );
        assertTrue(getReq.headers().containsKey("x-medusa"));
        assertTrue(getReq.headers().containsKey("x-gorgon"));
        assertTrue(getReq.headers().containsKey("x-helios"));
        assertTrue(getReq.url().contains("_rticket="));

        RequestSigner.SignedRequest v5Req = signer.signPairs(
                "POST", "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1",
                List.of(Map.entry("aid", "8662"), Map.entry("_rticket", ""), Map.entry("device_id", "1234567890123456")),
                Map.of(), "{\"test\":1}".getBytes(StandardCharsets.UTF_8), 1763460000100L, RequestSigner.SignProfile.PLAYBACK_V5
        );
        assertTrue(v5Req.headers().containsKey("x-medusa"));
        assertTrue(v5Req.headers().containsKey("x-helios"));
        assertTrue(v5Req.headers().containsKey("x-ss-stub"));
        assertFalse(v5Req.headers().containsKey("x-gorgon"));
    }
}
