package io.github.openhongguo.web.drm;

import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;
import io.github.openhongguo.web.model.SeriesModels.ContentKey;
import io.github.openhongguo.web.model.SeriesModels.PlaybackModel;
import io.github.openhongguo.web.model.SeriesModels.VideoStream;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CencKeyDeriverTest {

    @Test
    void derivesLiveSpadeAContentKey() {
        String liveSpade = "nLwSxG6JI85zhT//c7AK4HauO+lzrg7TdZwO0XWrP+J0pDypqQ==";
        PlaybackModel model = new PlaybackModel(
                "7690261304497458201",
                true,
                "cenc-aes-ctr",
                liveSpade,
                List.of(new VideoStream("1080p", "h264", 1080, 1920, 2000000, 1024, "https://example.com/v.mp4", "", "pssh", "kid_1"))
        );
        ContentKey key = CencKeyDeriver.derive(model);
        assertEquals("kid_1", key.kid());
        assertEquals("1be760855c48a8c86000eeb8c5bb1010", key.hex());
        assertEquals("1", key.algorithm());
    }

    @Test
    void rejectsGarbageMaterial() {
        for (String bad : List.of("", "not base64 !!", "AAAA", "MTIzNDU2Nzg5MDEyMzQ1Ng==")) {
            OpenHongguoException ex = assertThrows(OpenHongguoException.class, () -> CencKeyDeriver.deriveFromSpadeA(bad, "kid"));
            assertEquals(OpenHongguoErrorCode.DRM_PROTECTED, ex.getCode());
        }
    }

    @Test
    void rejectsUnprotectedPlayback() {
        PlaybackModel model = new PlaybackModel("ep_2", false, "none", "", List.of());
        OpenHongguoException ex = assertThrows(OpenHongguoException.class, () -> CencKeyDeriver.derive(model));
        assertEquals(OpenHongguoErrorCode.NOT_PROTECTED, ex.getCode());
    }
}
