package io.github.openhongguo.web.signer;

import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.github.openhongguo.web.signer.SigningPrimitives.*;

/**
 * Built-in portable Java signer implementation matching beilunyang/openhongguo internal/protocol/sign.
 */
public class BuiltinSigner implements RequestSigner {
    private static final HexFormat HEX_UPPER = HexFormat.of().withUpperCase();

    @Override
    public Map<String, String> sign(String method, String url, Map<String, String> headers, byte[] body) {
        URI uri = URI.create(url);
        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        long nowMillis = System.currentTimeMillis();
        String ticketStr = queryValue(query, "_rticket");
        if (!ticketStr.isEmpty()) {
            try {
                nowMillis = Long.parseLong(ticketStr);
            } catch (NumberFormatException ignored) {
            }
        }
        int ts = (int) (nowMillis / 1000L);
        MedusaSigner.MedusaV5Input input = MedusaSigner.MedusaV5Input.tryBuild(query, body, ts);
        if (input == null) {
            // Fall back to stepping ts if raw query lacks an adjustable _rticket
            return buildStandardHeaders(query, body, nowMillis, ts, null, null);
        }
        return buildStandardHeaders(query, body, nowMillis, ts, input, MedusaSigner.Entropy.draw());
    }

    @Override
    public SignedRequest signPairs(
            String method,
            String basePathUrl,
            List<Map.Entry<String, String>> orderedQueryPairs,
            Map<String, String> baseHeaders,
            byte[] body,
            long nowMillis,
            SignProfile profile
    ) {
        if (profile == SignProfile.PLAYBACK_V5) {
            return signPlaybackV5(basePathUrl, orderedQueryPairs, body, nowMillis);
        }

        String query = "";
        long ticket = nowMillis;
        int khronos = (int) (nowMillis / 1000L);
        MedusaSigner.MedusaV5Input medusaIn = null;

        for (int offset = 0; offset < 256; offset++) {
            ticket = nowMillis + offset;
            khronos = (int) (ticket / 1000L);
            List<Map.Entry<String, String>> withTicket = new ArrayList<>(orderedQueryPairs.size() + 2);
            withTicket.addAll(orderedQueryPairs);
            withTicket.add(Map.entry("ts", Integer.toUnsignedString(khronos)));
            withTicket.add(Map.entry("_rticket", Long.toString(ticket)));
            query = encodeQuery(withTicket);
            medusaIn = MedusaSigner.MedusaV5Input.tryBuild(query, body, khronos);
            if (medusaIn != null) {
                break;
            }
        }

        MedusaSigner.Entropy ent = MedusaSigner.Entropy.draw();
        Map<String, String> headers = buildStandardHeaders(query, body, ticket, khronos, medusaIn, ent);

        if (profile == SignProfile.PLAYBACK_LEGACY) {
            byte[] bodyMd5 = (body != null && body.length > 0) ? md5Raw(body) : new byte[16];
            String aid = queryValue(query, "aid");
            if (aid.isEmpty()) aid = "1967";
            headers.put("x-argus", PlaybackLegacySigner.argusHeader(
                    query, bodyMd5, khronos, PlaybackLegacySigner.randomInt(),
                    aid, queryValue(query, "device_id"), queryValue(query, "iid")
            ));
            headers.put("x-ladon", PlaybackLegacySigner.ladonHeader(
                    khronos, PlaybackLegacySigner.randomInt(), aid
            ));
            headers.remove("x-medusa");
        }

        String fullUrl = query.isEmpty() ? basePathUrl : basePathUrl + "?" + query;
        return new SignedRequest(fullUrl, headers, ticket);
    }

    private SignedRequest signPlaybackV5(
            String basePathUrl,
            List<Map.Entry<String, String>> orderedQueryPairs,
            byte[] body,
            long nowMillis
    ) {
        int ts = (int) (nowMillis / 1000L);
        List<Map.Entry<String, String>> withTicket = new ArrayList<>(orderedQueryPairs);
        int slot = -1;
        for (int i = 0; i < withTicket.size(); i++) {
            if ("_rticket".equals(withTicket.get(i).getKey())) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            withTicket.add(Map.entry("_rticket", ""));
            slot = withTicket.size() - 1;
        }

        for (int offset = 0; offset < 1024; offset++) {
            long ticket = nowMillis + offset;
            withTicket.set(slot, Map.entry("_rticket", Long.toString(ticket)));
            String query = encodeQuery(withTicket);
            MedusaSigner.MedusaV5Input medusaIn = MedusaSigner.MedusaV5Input.tryBuild(query, body, ts);
            if (medusaIn == null) {
                continue;
            }
            MedusaSigner.Entropy ent = MedusaSigner.Entropy.draw();
            String deviceId = queryValue(query, "device_id");
            MedusaSigner.MedusaDevice device = MedusaSigner.MedusaDevice.fromQuery(query, deviceId);

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("x-khronos", Integer.toUnsignedString(ts));
            headers.put("x-helios", MedusaSigner.heliosV5(ts, ent.heliosRandom()));
            headers.put("x-medusa", MedusaSigner.assembleMedusaV5(medusaIn, deviceId, device, ent));
            if (body != null) {
                headers.put("Content-Type", "application/json; charset=utf-8");
                headers.put("x-ss-stub", HEX_UPPER.formatHex(md5Raw(body)));
            }
            return new SignedRequest(basePathUrl + "?" + query, headers, ticket);
        }
        throw new OpenHongguoException(OpenHongguoErrorCode.SIGNER_UNAVAILABLE, "playback V5 signing branch unavailable");
    }

    private Map<String, String> buildStandardHeaders(
            String query,
            byte[] body,
            long ticket,
            int khronos,
            MedusaSigner.MedusaV5Input medusaIn,
            MedusaSigner.Entropy ent
    ) {
        if (ent == null) {
            ent = MedusaSigner.Entropy.draw();
        }
        boolean hasBody = body != null;
        String deviceId = queryValue(query, "device_id");
        MedusaSigner.MedusaDevice device = MedusaSigner.MedusaDevice.fromQuery(query, deviceId);
        byte[] flags = MedusaSigner.flagsFor(device);

        Map<String, String> out = new LinkedHashMap<>();
        out.put("Accept", "application/json; charset=utf-8,application/x-protobuf");
        out.put("x-xs-from-web", "0");
        out.put("x-ss-req-ticket", Long.toString(ticket));
        out.put("x-tt-request-tag", "t=0;n=0");
        out.put("sdk-version", "2");
        out.put("passport-sdk-version", "50561");
        out.put("x-vc-bdturing-sdk-version", "3.7.2.cn");
        out.put("x-khronos", Integer.toUnsignedString(khronos));
        out.put("x-ladon", Base64.getEncoder().encodeToString(be32(khronos)));
        out.put("x-argus", Base64.getEncoder().encodeToString(le32(khronos)));
        out.put("x-gorgon", MedusaSigner.xGorgonFlags(query, body, hasBody, khronos, ent.gorgonRandom(), flags));
        out.put("x-helios", MedusaSigner.heliosV5(khronos, ent.heliosRandom()));
        if (medusaIn != null) {
            out.put("x-medusa", MedusaSigner.assembleMedusaV5(medusaIn, deviceId, device, ent));
        }
        out.put("x-tt-dt", "");
        if (hasBody) {
            out.put("Content-Type", "application/json; charset=UTF-8");
            out.put("x-ss-stub", HEX_UPPER.formatHex(md5Raw(body)));
        }
        return out;
    }

    @Override
    public String mode() {
        return "builtin";
    }
}
