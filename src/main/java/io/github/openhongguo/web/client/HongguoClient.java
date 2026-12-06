package io.github.openhongguo.web.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.config.OpenHongguoProperties;
import io.github.openhongguo.web.model.*;
import io.github.openhongguo.web.model.SeriesModels.*;
import io.github.openhongguo.web.signer.RequestSigner;
import io.github.openhongguo.web.signer.TTEncrypt;
import io.github.openhongguo.web.store.ProfileStore;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

@Service
public class HongguoClient {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX_UPPER = HexFormat.of().withUpperCase();

    private static final String AID = "8662";
    private static final String APP_NAME = "novelread";
    private static final String PACKAGE = "com.phoenix.read";
    private static final String VERSION_NAME = "7.3.9.32";
    private static final String VERSION_CODE = "73932";
    private static final int PLAYBACK_VERSION_CODE = 74332;
    private static final String PLAYBACK_VERSION_NAME = "7.4.3.32";

    private static final String PATH_REGISTER = "/service/2/device_register/";
    private static final String PATH_DISCOVER = "/reading/bookapi/bookmall/tab/v";
    private static final String PATH_CELL_CHANGE = "/reading/bookapi/bookmall/cell/change/v";
    private static final String PATH_SEARCH = "/reading/bookapi/search/tab/v";
    private static final String PATH_SUGGEST = "/reading/bookapi/search/suggest/v1/";
    private static final String PATH_CUE = "/reading/bookapi/search/cue/v1/";
    private static final String PATH_PLAN = "/reading/bookapi/plan/v1/";
    private static final String PATH_SUBSCRIBE_LIST = "/reading/user/subscribe/list/v1/";
    private static final String PATH_SERIES = "/novel/player/video_detail/v1/";
    private static final String PATH_SERIES_BATCH = "/novel/player/multi_video_detail/player/v1";
    private static final String PATH_ALBUM = "/novel/player/album_detail/v1/";
    private static final String PATH_PLAYBACK_V5 = "/novel/player/multi_video_model/player/v1";
    private static final String PATH_PLAYBACK_LEGACY = "/novel/player/video_model/v1/";
    private static final String PATH_DANMAKU = "/novel/commentapi/comment/list/%s/v1/";
    private static final String PATH_RANK_CELLS = "/reading/bookapi/bookmall/cell/change/v1/";
    private static final String PATH_RANK_ACTIVITY = "/novel/reading/activity_api/get_rank_activity/v1/";
    private static final String PATH_SHORT_FILTER = "/reading/distribution/category/landpage/v1/";
    private static final String PATH_CATEGORY = "/reading/bookapi/new_category/front/v1/";
    private static final String PATH_CATEGORY_LANDING = "/reading/bookapi/new_category/landing/v1/";
    private static final String PATH_PROFILE = "/reading/user/profile/get/v1/";
    private static final String PATH_USER_WORKS = "/novel/commentapi/user/profile/%s/v1";

    private static final String DEFAULT_RANK_CELL = "7224069876808155173";
    private static final String SHORT_RANK_CELL = "7470092475068071998";
    private static final String DEFAULT_RANK_ACTIVITY = "hongguo_actor_fans_ranklist_activity";
    private static final String DEFAULT_RANK_LIST = "hongguo_actor_fans_ranklist";
    private static final List<String> SHORT_FILTER_KEYS = List.of(
            "category_dim_epoch", "online_time", "gender", "category_dim_role",
            "genre", "creation_status", "sort", "category_dim_theme"
    );

    private final OpenHongguoProperties properties;
    private final HongguoHttpTransport transport;
    private final ProfileStore profileStore;
    private final ObjectMapper objectMapper;
    private final ReentrantLock deviceLock = new ReentrantLock();
    private volatile DeviceProfile activeDevice;

    public HongguoClient(
            OpenHongguoProperties properties,
            HongguoHttpTransport transport,
            ProfileStore profileStore,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.transport = transport;
        this.profileStore = profileStore;
        this.objectMapper = objectMapper;
        this.activeDevice = profileStore.load().filter(DeviceProfile::isGuestReady).orElse(null);
    }

    public DeviceProfile getActiveDevice() {
        return ensureDevice();
    }

    public String getSignerMode() {
        return transport.signerMode();
    }

    public DeviceProfile resetDevice() {
        deviceLock.lock();
        try {
            profileStore.reset();
            DeviceProfile fresh = registerAnonymousDevice();
            profileStore.save(fresh);
            this.activeDevice = fresh;
            return fresh;
        } finally {
            deviceLock.unlock();
        }
    }

    public Page<Series> discover(String channel, String cursor) {
        DiscoverChannel ch = resolveDiscoverChannel(channel);
        if (cursor != null && !cursor.isBlank()) {
            HongguoParsers.FeedContinuation cont = decodeFeedCursor(cursor);
            return callWithDeviceReset(false, d -> {
                try {
                    JsonNode root = transport.executeSigned(
                            "GET", properties.getApiOrigin(), PATH_CELL_CHANGE,
                            signedCellChangePairs(d, cont), null, null, d, RequestSigner.SignProfile.STANDARD
                    );
                    HongguoParsers.CellChangeResult more = HongguoParsers.parseCellChange(root);
                    String nextCursor = (more.hasMore() && more.nextOffset() > 0 && !more.items().isEmpty())
                            ? encodeFeedCursor(new HongguoParsers.FeedContinuation(
                            cont.cellId(),
                            more.sessionId().isBlank() ? cont.sessionId() : more.sessionId(),
                            cont.clientTemplate(), cont.showType(), cont.tabType(),
                            String.valueOf(more.nextOffset())
                    )) : "";
                    return new Page<>(more.items(), nextCursor, more.hasMore());
                } catch (OpenHongguoException e) {
                    if (e.getCode() == OpenHongguoErrorCode.END_OF_LIST) {
                        return new Page<>(List.of(), "", false);
                    }
                    throw e;
                }
            });
        }

        return callWithDeviceReset(false, d -> {
            try {
                JsonNode root = transport.executeSigned(
                        "GET", properties.getApiOrigin(), PATH_DISCOVER,
                        signedDiscoverPairs(d, ch.requestTab(), ch.bottomTab()),
                        null, null, d, RequestSigner.SignProfile.STANDARD
                );
                List<Series> items = HongguoParsers.parseDiscoverTab(root, ch.responseTab());
                HongguoParsers.FeedContinuation next = HongguoParsers.discoverContinuationTab(root, ch.responseTab());
                if (next != null) {
                    JsonNode moreRoot = transport.executeSigned(
                            "GET", properties.getApiOrigin(), PATH_CELL_CHANGE,
                            signedCellChangePairs(d, next), null, null, d, RequestSigner.SignProfile.STANDARD
                    );
                    HongguoParsers.CellChangeResult more = HongguoParsers.parseCellChange(moreRoot);
                    List<Series> merged = HongguoParsers.mergeSeries(items, more.items());
                    String nextCursor = (more.hasMore() && more.nextOffset() > 0 && !more.items().isEmpty())
                            ? encodeFeedCursor(new HongguoParsers.FeedContinuation(
                            next.cellId(),
                            more.sessionId().isBlank() ? next.sessionId() : more.sessionId(),
                            next.clientTemplate(), next.showType(), next.tabType(),
                            String.valueOf(more.nextOffset())
                    )) : "";
                    return new Page<>(merged, nextCursor, more.hasMore());
                }
                return new Page<>(items, "", false);
            } catch (OpenHongguoException e) {
                if (e.getCode() == OpenHongguoErrorCode.END_OF_LIST) {
                    return new Page<>(List.of(), "", false);
                }
                throw e;
            }
        });
    }

    public Page<Series> search(String query, String filter, String cursor) {
        if (query == null || query.isBlank()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "Search query must not be blank");
        }
        int offset = parseOffset(cursor);
        String selectedItems = mapSearchFilter(filter);
        return callWithDeviceReset(false, d -> {
            try {
                List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
                pairs.add(Map.entry("query", query.trim()));
                pairs.add(Map.entry("tab_type", "11"));
                pairs.add(Map.entry("count", "20"));
                pairs.add(Map.entry("offset", String.valueOf(offset)));
                pairs.add(Map.entry("use_correct", "true"));
                pairs.add(Map.entry("bookshelf_search_plan", "4"));
                pairs.add(Map.entry("search_source", "1"));
                pairs.add(Map.entry("tab_name", "feed"));
                pairs.add(Map.entry("bookstore_tab", "16"));
                pairs.add(Map.entry("user_is_login", "0"));
                if (!selectedItems.isEmpty()) {
                    pairs.add(Map.entry("selected_items", selectedItems));
                }
                JsonNode root = transport.executeSigned(
                        "GET", properties.getApiOrigin(), PATH_SEARCH,
                        pairs, null, null, d, RequestSigner.SignProfile.STANDARD
                );
                return HongguoParsers.parseSearchTab(root, 11, offset);
            } catch (OpenHongguoException e) {
                if (e.getCode() == OpenHongguoErrorCode.END_OF_LIST) {
                    return new Page<>(List.of(), "", false);
                }
                throw e;
            }
        });
    }

    public List<String> suggest(String prefix) {
        String pfx = prefix == null ? "" : prefix.trim();
        if (pfx.isEmpty()) {
            return List.of();
        }
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("q", pfx));
            pairs.add(Map.entry("count", "10"));
            pairs.add(Map.entry("search_source", "1"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_SUGGEST,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseSuggest(root);
        });
    }

    public JsonNode hotSearch() {
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("user_is_login", "0"));
            pairs.add(Map.entry("bookstore_tab", "16"));
            pairs.add(Map.entry("bookstore_tab_type", "16"));
            pairs.add(Map.entry("scene", "10"));
            pairs.add(Map.entry("limit", "0"));
            pairs.add(Map.entry("tab_name", "feed"));
            pairs.add(Map.entry("from", "search_input_page"));
            pairs.add(Map.entry("query_history_removed", "false"));
            pairs.add(Map.entry("offset", "0"));
            pairs.add(Map.entry("search_middle_page_version", "4"));
            pairs.add(Map.entry("search_source", "1"));
            pairs.add(Map.entry("new_search_middle_page", "true"));
            pairs.add(Map.entry("hot_word_exchange", "false"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_PLAN,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseHotSearch(root, objectMapper);
        });
    }

    public List<String> searchCues() {
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("cue_type", "1"));
            pairs.add(Map.entry("limit", "20"));
            pairs.add(Map.entry("search_source", "1"));
            pairs.add(Map.entry("tab_name", "feed"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_CUE,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseCues(root);
        });
    }

    public Page<Series> newReleases(String date, String cursor) {
        int offset = parseOffset(cursor);
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("order_experiment", "descend"));
            pairs.add(Map.entry("offset", String.valueOf(offset)));
            if (date != null && !date.isBlank()) {
                pairs.add(Map.entry("target_date", date.trim()));
            }
            pairs.add(Map.entry("active_panel", "5"));
            pairs.add(Map.entry("session_id", ""));
            pairs.add(Map.entry("version", "0"));
            pairs.add(Map.entry("gender_type", "2"));
            pairs.add(Map.entry("tab_type", "5"));
            pairs.add(Map.entry("filter_type", "gender"));
            pairs.add(Map.entry("subscribe_list_opt", "0"));
            pairs.add(Map.entry("tab_style", "2"));
            pairs.add(Map.entry("need_calendar_schema", "true"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_SUBSCRIBE_LIST,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseNewReleases(root);
        });
    }

    public Series getSeries(String seriesId) {
        return fetchSeriesDetail(seriesId).series();
    }

    public Page<Episode> listEpisodes(String seriesId, String cursor) {
        return new Page<>(fetchSeriesDetail(seriesId).episodes(), "", false);
    }

    private HongguoParsers.ParsedSeriesDetail fetchSeriesDetail(String seriesId) {
        byte[] body = toJsonBytes(Map.of(
                "series_id", seriesId,
                "biz_param", Map.of(
                        "caller_scene", "single_col",
                        "detail_page_version", 0,
                        "from_video_id", "",
                        "need_all_video_definition", false,
                        "need_mp4_align", false,
                        "source", 4,
                        "video_id_type", 1
                )
        ));
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getApiOrigin(), PATH_SERIES,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseSeriesPayload(root.path("data"));
        });
    }

    public List<Series> getSeriesBatch(List<String> seriesIds) {
        if (seriesIds == null || seriesIds.isEmpty()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "seriesIds must not be empty");
        }
        byte[] body = toJsonBytes(Map.of(
                "series_id", String.join(",", seriesIds),
                "dr_scene", "player",
                "biz_param", Map.of(
                        "detail_page_version", 0,
                        "need_all_video_definition", false,
                        "need_mp4_align", false,
                        "source", 7,
                        "use_os_player", false,
                        "use_server_dns", false
                )
        ));
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getApiOrigin(), PATH_SERIES_BATCH,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            List<Series> out = new ArrayList<>();
            root.path("data").fields().forEachRemaining(entry ->
                    out.add(HongguoParsers.parseSeriesPayload(entry.getValue()).series()));
            return out;
        });
    }

    public Page<DanmakuItem> listDanmaku(String seriesId, String episodeId, long startMs) {
        byte[] body = toJsonBytes(Map.ofEntries(
                Map.entry("aid", 8662),
                Map.entry("comment_source", 601),
                Map.entry("server_channel", 1000),
                Map.entry("comment_type", 20),
                Map.entry("compliance_status", 0),
                Map.entry("count", 90),
                Map.entry("cursor", ""),
                Map.entry("group_id", episodeId),
                Map.entry("group_type", 30),
                Map.entry("sort", 1),
                Map.entry("business_param", Map.of(
                        "book_id", seriesId,
                        "start_offset_time", Math.max(0L, startMs),
                        "playlet_item_duration", 60 * 60 * 1000,
                        "need_danmaku_guide_type", List.of(1, 3, 4, 2)
                ))
        ));
        String path = String.format(PATH_DANMAKU, episodeId);
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getApiOrigin(), path,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseDanmaku(root);
        });
    }

    public List<Season> seasons(String seriesId) {
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("book_id", seriesId));
            pairs.add(Map.entry("from", "single_col_same_ip_series"));
            pairs.add(Map.entry("scene", "10"));
            pairs.add(Map.entry("session_uuid", UUID.randomUUID().toString()));
            pairs.add(Map.entry("user_is_login", "0"));
            pairs.add(Map.entry("filter_ids", seriesId));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_PLAN,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseSeasons(root);
        });
    }

    public List<Series> seriesRecommend(String seriesId) {
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("book_id", seriesId));
            pairs.add(Map.entry("from", "select_panel_recommend"));
            pairs.add(Map.entry("scene", "10"));
            pairs.add(Map.entry("session_uuid", UUID.randomUUID().toString()));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_PLAN,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parsePlanRecommend(root);
        });
    }

    public Album getAlbum(String albumId) {
        byte[] body = toJsonBytes(Map.of(
                "album_id", albumId,
                "biz_param", Map.of("video_platform", 3),
                "need_video_detail_info", true,
                "series_ids", List.of()
        ));
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getApiOrigin(), PATH_ALBUM,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseAlbum(root, albumId, objectMapper);
        });
    }

    public Page<RankItem> shortRank(String rankType, String cursor) {
        String content = (rankType == null || rankType.isBlank()) ? "all" : rankType.trim();
        int offset = parseOffset(cursor);
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("cell_id", SHORT_RANK_CELL));
            pairs.add(Map.entry("tab_type", "26"));
            pairs.add(Map.entry("selected_items", content));
            pairs.add(Map.entry("offset", String.valueOf(offset)));
            pairs.add(Map.entry("limit", "0"));
            pairs.add(Map.entry("client_req_type", "2"));
            pairs.add(Map.entry("client_template", "2"));
            pairs.add(Map.entry("unlimited_selector_change_type", offset > 0 ? "2" : "1"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_RANK_CELLS,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            HongguoParsers.ShortRankParsed parsed = HongguoParsers.parseShortRank(root, objectMapper);
            String nextCursor = (parsed.hasMore() && parsed.nextOffset() > offset) ? String.valueOf(parsed.nextOffset()) : "";
            return new Page<>(parsed.items(), nextCursor, parsed.hasMore());
        });
    }

    public FilterPanel shortFilterPanel(String genre) {
        String scene = switch (genre == null ? "" : genre.trim()) {
            case "", "short_play" -> "default";
            case "comic_series", "ai_series" -> genre.trim();
            default -> throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "Unknown genre: " + genre);
        };
        byte[] body = toJsonBytes(Map.of(
                "req_scene", scene,
                "need_selector_panel", false,
                "req_type", "only_panel"
        ));
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getDistributionOrigin(), PATH_SHORT_FILTER,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            HongguoParsers.ShortFilterParsed parsed = HongguoParsers.parseShortFilter(root);
            return new FilterPanel(genre == null ? "" : genre, parsed.rows());
        });
    }

    public Page<Series> shortFilter(Map<String, String> params) {
        String genre = params == null ? "" : params.getOrDefault("genre", "");
        String scene = ("comic_series".equals(genre) || "ai_series".equals(genre)) ? genre : "default";
        int offset = parseOffset(params == null ? null : params.get("cursor"));
        Map<String, List<String>> selectItems = new LinkedHashMap<>();
        for (String key : SHORT_FILTER_KEYS) {
            String val = params == null ? null : params.get(key);
            if (val != null && !val.isBlank()) {
                selectItems.put(key, Arrays.stream(val.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
            } else {
                selectItems.put(key, List.of());
            }
        }
        byte[] body = toJsonBytes(Map.of(
                "filter_ids", "",
                "req_scene", scene,
                "offset", offset,
                "limit", 18,
                "need_selector_panel", false,
                "select_items", selectItems,
                "session_id", "",
                "req_type", "only_content"
        ));
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "POST", properties.getDistributionOrigin(), PATH_SHORT_FILTER,
                    deviceQueryPairs(d), body, null, d, RequestSigner.SignProfile.STANDARD
            );
            HongguoParsers.ShortFilterParsed parsed = HongguoParsers.parseShortFilter(root);
            String next = (parsed.hasMore() && parsed.nextOffset() > offset) ? String.valueOf(parsed.nextOffset()) : "";
            return new Page<>(parsed.items(), next, parsed.hasMore());
        });
    }

    public List<RankGroup> rankGroups() {
        return callWithDeviceReset(false, d -> {
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_DISCOVER,
                    signedDiscoverPairs(d, "11", "0"),
                    null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseRankGroups(root);
        });
    }

    public Page<RankItem> rankRows(String cellId, int offset) {
        String cid = (cellId == null || cellId.isBlank()) ? DEFAULT_RANK_CELL : cellId.trim();
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("cell_id", cid));
            pairs.add(Map.entry("show_type", "169"));
            pairs.add(Map.entry("offset", String.valueOf(Math.max(0, offset))));
            pairs.add(Map.entry("limit", "20"));
            pairs.add(Map.entry("change_type", "1"));
            pairs.add(Map.entry("tab_type", "11"));
            pairs.add(Map.entry("client_req_type", "3"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_RANK_CELLS,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseRankRows(root, objectMapper);
        });
    }

    public Page<RankItem> ranking(String activityId, String rankListId) {
        String aid = (activityId == null || activityId.isBlank()) ? DEFAULT_RANK_ACTIVITY : activityId;
        String rlid = (rankListId == null || rankListId.isBlank()) ? DEFAULT_RANK_LIST : rankListId;
        byte[] body = toJsonBytes(Map.of(
                "activity_id", aid,
                "rank_list_id", rlid,
                "offset", 0,
                "count", 50
        ));
        String url = properties.getDistributionOrigin().replaceAll("/+$", "") + PATH_RANK_ACTIVITY;
        DeviceProfile d = ensureDevice();
        HongguoHttpTransport.RawResponse resp = transport.executeRaw(
                "POST",
                url,
                Map.of("Content-Type", "application/json", "User-Agent", transport.buildUserAgent(d, properties.getDevice().getVersionCode())),
                body
        );
        return HongguoParsers.parseRanking(transport.parseAndValidateJson(resp.body()));
    }

    public List<CategoryTab> categories(String categoryId) {
        String cid = (categoryId == null || categoryId.isBlank()) ? "1" : categoryId.trim();
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("category_id", cid));
            pairs.add(Map.entry("count", "20"));
            pairs.add(Map.entry("offset", "0"));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_CATEGORY,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseCategoryFront(root, cid);
        });
    }

    public Page<Series> categoryLanding(String categoryId, String cursor) {
        int offset = parseOffset(cursor);
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("category_id", categoryId));
            pairs.add(Map.entry("count", "20"));
            pairs.add(Map.entry("offset", String.valueOf(offset)));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_CATEGORY_LANDING,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseCategoryLanding(root);
        });
    }

    public PersonProfile person(String userId) {
        return callWithDeviceReset(false, d -> {
            List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
            pairs.add(Map.entry("user_id", userId));
            pairs.add(Map.entry("user_is_login", "0"));
            JsonNode root = transport.executeSigned(
                    "GET", properties.getApiOrigin(), PATH_PROFILE,
                    pairs, null, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseProfile(root, userId);
        });
    }

    public Page<Series> personWorks(String userId, String cursor) {
        String path = String.format(PATH_USER_WORKS, userId);
        return callWithDeviceReset(false, d -> {
            byte[] tabsBody = toJsonBytes(Map.of(
                    "aid", 8662,
                    "comment_source", 1506,
                    "extra_param", Map.of("enter_source", "12"),
                    "locate_album_id", "",
                    "sort", "time_desc",
                    "target_user_id", userId
            ));
            JsonNode tabsRoot = transport.executeSigned(
                    "POST", properties.getApiOrigin(), path,
                    deviceQueryPairs(d), tabsBody, null, d, RequestSigner.SignProfile.STANDARD
            );
            int[] tabSub = resolveWorksTab(tabsRoot);
            if (tabSub == null) {
                return new Page<>(List.of(), "", false);
            }
            byte[] worksBody = toJsonBytes(Map.of(
                    "comment_source", 1506,
                    "count", 18,
                    "cursor", cursor == null ? "" : cursor,
                    "extra_param", Map.of("is_video_tab_comment", "1"),
                    "locate_post_id", "",
                    "profile_user_type", 0,
                    "sort", "time_desc",
                    "sub_tab_type", tabSub[1],
                    "tab_type", tabSub[0],
                    "target_user_id", userId
            ));
            JsonNode worksRoot = transport.executeSigned(
                    "POST", properties.getApiOrigin(), path,
                    deviceQueryPairs(d), worksBody, null, d, RequestSigner.SignProfile.STANDARD
            );
            return HongguoParsers.parseUserWorks(worksRoot);
        });
    }

    private int[] resolveWorksTab(JsonNode root) {
        JsonNode tabs = root.path("data").path("tabs");
        if ((!tabs.isArray() || tabs.isEmpty()) && root.path("data").path("hightlight").isObject()) {
            tabs = objectMapper.createArrayNode().add(root.path("data").path("hightlight"));
        }
        for (JsonNode t : tabs) {
            for (JsonNode s : t.path("sub_tabs")) {
                if ("剧作".equals(s.path("name").asText(""))) {
                    return new int[] { t.path("tab_type").asInt(0), s.path("tab_type").asInt(0) };
                }
            }
        }
        for (JsonNode t : tabs) {
            if ("剧作".equals(t.path("name").asText("")) && t.path("sub_tabs").isArray() && !t.path("sub_tabs").isEmpty()) {
                JsonNode chosen = t.path("sub_tabs").get(0);
                for (JsonNode s : t.path("sub_tabs")) {
                    if ("全部".equals(s.path("name").asText(""))) {
                        chosen = s;
                        break;
                    }
                }
                return new int[] { t.path("tab_type").asInt(0), chosen.path("tab_type").asInt(0) };
            }
        }
        return null;
    }

    public PlaybackResult resolvePlayback(String episodeId) {
        byte[] v5Body = gzipBytes(toJsonBytes(Map.of(
                "biz_param", Map.of(
                        "detail_page_version", 0,
                        "device_level", 1,
                        "disable_digg_stat", false,
                        "disable_video_relate_book", false,
                        "need_all_video_definition", true,
                        "need_mp4_align", false,
                        "use_os_player", false,
                        "use_server_dns", false,
                        "video_platform", 1024
                ),
                "mixed_video_id_map", Map.of("1004", List.of(episodeId)),
                "dr_scene", "player"
        )));

        return callWithDeviceReset(true, d -> {
            Map<String, String> v5Headers = new LinkedHashMap<>();
            v5Headers.put("User-Agent", transport.buildUserAgent(d, PLAYBACK_VERSION_CODE));
            v5Headers.put("Accept", "application/json; charset=utf-8,application/x-protobuf");
            v5Headers.put("x-xs-from-web", "0");
            v5Headers.put("Content-Encoding", "gzip");

            OpenHongguoException v5Error = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    JsonNode root = transport.executeSigned(
                            "POST", properties.getApiOrigin(), PATH_PLAYBACK_V5,
                            playbackV5Pairs(d), v5Body, v5Headers, d, RequestSigner.SignProfile.PLAYBACK_V5
                    );
                    return HongguoParsers.parsePlayback(root, episodeId, objectMapper);
                } catch (OpenHongguoException e) {
                    v5Error = e;
                    if (e.getCode() != OpenHongguoErrorCode.ANONYMOUS_LIMITED || attempt == 1) {
                        break;
                    }
                    try {
                        Thread.sleep(300L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Interrupted", ie);
                    }
                }
            }

            if (v5Error != null
                    && v5Error.getCode() != OpenHongguoErrorCode.ANONYMOUS_LIMITED
                    && v5Error.getCode() != OpenHongguoErrorCode.CONTENT_UNAVAILABLE) {
                throw v5Error;
            }

            byte[] legacyBody = toJsonBytes(Map.of(
                    "video_id", episodeId,
                    "biz_param", Map.of(
                            "video_id_type", 0,
                            "need_all_video_definition", true,
                            "video_platform", 3
                    )
            ));
            JsonNode root = transport.executeSigned(
                    "POST", properties.getApiOrigin(), PATH_PLAYBACK_LEGACY,
                    deviceQueryPairs(d), legacyBody, null, d, RequestSigner.SignProfile.PLAYBACK_LEGACY
            );
            return HongguoParsers.parsePlayback(root, episodeId, objectMapper);
        });
    }

    private <T> T callWithDeviceReset(boolean resetOnAnonymousLimited, Function<DeviceProfile, T> fn) {
        int maxResets = Math.max(0, properties.getDeviceResets());
        DeviceProfile current = ensureDevice();

        for (int resetCount = 0; ; resetCount++) {
            try {
                return fn.apply(current);
            } catch (OpenHongguoException e) {
                boolean shouldReset = e.getCode() == OpenHongguoErrorCode.DEVICE_REJECTED
                        || (resetOnAnonymousLimited && e.getCode() == OpenHongguoErrorCode.ANONYMOUS_LIMITED);
                if (!shouldReset || resetCount >= maxResets) {
                    throw e;
                }
                current = resetDeviceIfStale(current);
            }
        }
    }

    private DeviceProfile resetDeviceIfStale(DeviceProfile failedDevice) {
        deviceLock.lock();
        try {
            if (activeDevice != null && !Objects.equals(activeDevice.deviceId(), failedDevice.deviceId())) {
                return activeDevice;
            }
            profileStore.reset();
            DeviceProfile fresh = registerAnonymousDevice();
            profileStore.save(fresh);
            this.activeDevice = fresh;
            return fresh;
        } finally {
            deviceLock.unlock();
        }
    }

    private DeviceProfile ensureDevice() {
        DeviceProfile current = this.activeDevice;
        if (current != null && current.isGuestReady()) {
            return current;
        }
        deviceLock.lock();
        try {
            if (this.activeDevice != null && this.activeDevice.isGuestReady()) {
                return this.activeDevice;
            }
            Optional<DeviceProfile> stored = profileStore.load().filter(DeviceProfile::isGuestReady);
            if (stored.isPresent()) {
                this.activeDevice = stored.get();
                return this.activeDevice;
            }
            DeviceProfile fresh = registerAnonymousDevice();
            profileStore.save(fresh);
            this.activeDevice = fresh;
            return fresh;
        } finally {
            deviceLock.unlock();
        }
    }

    private DeviceProfile registerAnonymousDevice() {
        OpenHongguoProperties.DeviceConfig cfg = properties.getDevice();
        String cdid = UUID.randomUUID().toString();
        String openudid = randomHex(16);
        String clientudid = UUID.randomUUID().toString();
        String oaid = UUID.randomUUID().toString();
        String reqId = UUID.randomUUID().toString();
        Instant now = Instant.now();

        byte[] plaintext = buildBootstrapPlaintext(cfg, cdid, openudid, clientudid, oaid, reqId, now.toEpochMilli());
        byte[] gz = gzipWithOs255(plaintext);
        byte[] encryptedBody = TTEncrypt.encrypt(gz);

        String url = properties.getRegisterOrigin().replaceAll("/+$", "")
                + PATH_REGISTER + "?req_id=" + reqId + "&tt_data=a";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", transport.buildUserAgent(null, cfg.getVersionCode()));
        headers.put("Content-Type", "application/octet-stream;tt-data=a");
        headers.put("log-encode-type", "gzip");
        headers.put("sdk-version", "2");
        headers.put("passport-sdk-version", "5051452");
        headers.put("x-vc-bdturing-sdk-version", "4.0.3.cn");
        headers.put("x-ss-dp", AID);
        headers.put("X-SS-STUB", md5Upper(encryptedBody));

        HongguoHttpTransport.RawResponse resp = transport.executeRaw("POST", url, headers, encryptedBody);
        JsonNode json = transport.parseAndValidateJson(resp.body());
        String deviceId = HongguoParsers.textOrNum(json.path("device_id_str"));
        String installId = HongguoParsers.textOrNum(json.path("install_id_str"));
        if (deviceId.isEmpty() || "0".equals(deviceId) || installId.isEmpty() || "0".equals(installId)) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DEVICE_REJECTED,
                    "Anonymous registration returned no valid device_id/install_id");
        }
        String ttreq = resp.cookies().getOrDefault("ttreq", "");
        String storeRegion = resp.cookies().getOrDefault("store-region", "");
        String storeRegionSrc = resp.cookies().getOrDefault("store-region-src", "");

        return new DeviceProfile(
                deviceId, installId, cdid, openudid, clientudid, oaid, reqId,
                ttreq, storeRegion, storeRegionSrc,
                cfg.getBrand(), cfg.getModel(), cfg.getOsVersion(), cfg.getOsApi(),
                cfg.getBuild(), cfg.getResolution(), cfg.getDpi(), cfg.getChannel(),
                VERSION_NAME, Integer.parseInt(VERSION_CODE), now
        );
    }

    private byte[] buildBootstrapPlaintext(
            OpenHongguoProperties.DeviceConfig cfg,
            String cdid, String openudid, String clientudid, String oaid, String reqId, long genTimeMs
    ) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("display_name", "红果免费短剧");
        header.put("update_version_code", Integer.parseInt(VERSION_CODE));
        header.put("manifest_version_code", Integer.parseInt(VERSION_CODE));
        header.put("app_version_minor", VERSION_NAME);
        header.put("aid", Integer.parseInt(AID));
        header.put("channel", cfg.getChannel());
        header.put("package", PACKAGE);
        header.put("app_version", VERSION_NAME);
        header.put("version_code", Integer.parseInt(VERSION_CODE));
        header.put("os", "Android");
        header.put("os_version", cfg.getOsVersion());
        header.put("os_api", cfg.getOsApi());
        header.put("device_model", cfg.getModel());
        header.put("device_brand", cfg.getBrand());
        header.put("device_manufacturer", cfg.getBrand());
        header.put("cpu_abi", "arm64-v8a");
        header.put("language", "zh");
        header.put("timezone", 8);
        header.put("access", "wifi");
        header.put("region", "CN");
        header.put("tz_name", "Asia/Shanghai");
        header.put("tz_offset", 28800);
        header.put("cdid", cdid);
        header.put("openudid", openudid);
        header.put("clientudid", clientudid);
        header.put("ipv6_list", List.of());
        header.put("sim_serial_number", List.of());
        Map<String, Object> oaidMap = new LinkedHashMap<>();
        oaidMap.put("req_id", oaid);
        oaidMap.put("hw_id_version_code", "0");
        oaidMap.put("take_ms", "6");
        oaidMap.put("is_track_limited", "false");
        oaidMap.put("query_times", "1");
        oaidMap.put("id", oaid);
        oaidMap.put("time", String.valueOf(genTimeMs - 200L));
        header.put("oaid", oaidMap);
        header.put("oaid_may_support", true);
        header.put("req_id", reqId);
        header.put("device_platform", "android");
        header.put("guest_mode", 0);
        header.put("is_system_app", 0);
        header.put("sdk_flavor", "china");
        header.put("device_id", "0");
        header.put("install_id", "0");

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("magic_tag", "ss_app_log");
        root.put("header", header);
        root.put("_gen_time", genTimeMs);
        return toJsonBytes(root);
    }

    private List<Map.Entry<String, String>> deviceQueryPairs(DeviceProfile d) {
        String channel = nonBlank(d.channel(), properties.getDevice().getChannel());
        String model = nonBlank(d.deviceModel(), properties.getDevice().getModel());
        String brand = nonBlank(d.deviceBrand(), properties.getDevice().getBrand());
        String osVer = nonBlank(d.osVersion(), properties.getDevice().getOsVersion());
        int osApi = d.osApi() > 0 ? d.osApi() : properties.getDevice().getOsApi();
        String res = nonBlank(d.resolution(), properties.getDevice().getResolution());
        int dpi = d.dpi() > 0 ? d.dpi() : properties.getDevice().getDpi();

        return List.of(
                Map.entry("iid", d.installId()),
                Map.entry("device_id", d.deviceId()),
                Map.entry("ac", "wifi"),
                Map.entry("channel", channel),
                Map.entry("aid", AID),
                Map.entry("app_name", APP_NAME),
                Map.entry("cdid", d.cdid()),
                Map.entry("version_code", VERSION_CODE),
                Map.entry("version_name", VERSION_NAME),
                Map.entry("device_platform", "android"),
                Map.entry("os", "android"),
                Map.entry("ssmix", "a"),
                Map.entry("device_type", model),
                Map.entry("device_brand", brand),
                Map.entry("language", "zh"),
                Map.entry("os_api", String.valueOf(osApi)),
                Map.entry("os_version", osVer),
                Map.entry("manifest_version_code", VERSION_CODE),
                Map.entry("resolution", res),
                Map.entry("dpi", String.valueOf(dpi)),
                Map.entry("update_version_code", VERSION_CODE),
                Map.entry("host_abi", "arm64-v8a"),
                Map.entry("dragon_device_type", "phone"),
                Map.entry("pv_player", VERSION_CODE),
                Map.entry("compliance_status", "0"),
                Map.entry("need_personal_recommend", "1"),
                Map.entry("player_so_load", "1"),
                Map.entry("is_android_pad_screen", "0"),
                Map.entry("openudid", d.openudid())
        );
    }

    private List<Map.Entry<String, String>> playbackV5Pairs(DeviceProfile d) {
        String channel = nonBlank(d.channel(), properties.getDevice().getChannel());
        String model = nonBlank(d.deviceModel(), properties.getDevice().getModel());
        String brand = nonBlank(d.deviceBrand(), properties.getDevice().getBrand());
        String osVer = nonBlank(d.osVersion(), properties.getDevice().getOsVersion());
        int osApi = d.osApi() > 0 ? d.osApi() : properties.getDevice().getOsApi();
        String res = nonBlank(d.resolution(), properties.getDevice().getResolution());
        int dpi = d.dpi() > 0 ? d.dpi() : properties.getDevice().getDpi();
        String ver = String.valueOf(PLAYBACK_VERSION_CODE);

        return List.of(
                Map.entry("device_platform", "android"),
                Map.entry("os", "android"),
                Map.entry("ssmix", "a"),
                Map.entry("_rticket", ""),
                Map.entry("cdid", d.cdid()),
                Map.entry("channel", channel),
                Map.entry("aid", AID),
                Map.entry("app_name", APP_NAME),
                Map.entry("version_code", ver),
                Map.entry("version_name", PLAYBACK_VERSION_NAME),
                Map.entry("manifest_version_code", ver),
                Map.entry("update_version_code", ver),
                Map.entry("resolution", res),
                Map.entry("dpi", String.valueOf(dpi)),
                Map.entry("device_type", model),
                Map.entry("device_brand", brand),
                Map.entry("language", "zh"),
                Map.entry("os_api", String.valueOf(osApi)),
                Map.entry("os_version", osVer),
                Map.entry("ac", "wifi"),
                Map.entry("host_abi", "arm64-v8a"),
                Map.entry("dragon_device_type", "phone"),
                Map.entry("pv_player", ver),
                Map.entry("compliance_status", "0"),
                Map.entry("need_personal_recommend", "1"),
                Map.entry("player_so_load", "1"),
                Map.entry("is_android_pad_screen", "0"),
                Map.entry("iid", d.installId()),
                Map.entry("device_id", d.deviceId())
        );
    }

    private List<Map.Entry<String, String>> signedDiscoverPairs(DeviceProfile d, String tabType, String bottom) {
        List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
        pairs.add(Map.entry("tab_type", tabType));
        pairs.add(Map.entry("offset", "0"));
        pairs.add(Map.entry("client_req_type", "3"));
        pairs.add(Map.entry("bottom_tab_type", bottom));
        pairs.add(Map.entry("bottom_tab_type_list", "7,0,1,2,3,4"));
        return pairs;
    }

    private List<Map.Entry<String, String>> signedCellChangePairs(DeviceProfile d, HongguoParsers.FeedContinuation cont) {
        List<Map.Entry<String, String>> pairs = new ArrayList<>(deviceQueryPairs(d));
        pairs.add(Map.entry("cell_id", cont.cellId()));
        pairs.add(Map.entry("offset", cont.offset() == null || cont.offset().isBlank() ? "0" : cont.offset()));
        pairs.add(Map.entry("limit", "20"));
        pairs.add(Map.entry("change_type", "0"));
        pairs.add(Map.entry("tab_type", cont.tabType()));
        pairs.add(Map.entry("show_type", cont.showType()));
        pairs.add(Map.entry("client_req_type", "2"));
        pairs.add(Map.entry("session_id", cont.sessionId()));
        if (cont.clientTemplate() != null && !cont.clientTemplate().isBlank()) {
            pairs.add(Map.entry("client_template", cont.clientTemplate()));
        }
        return pairs;
    }

    private record DiscoverChannel(String requestTab, int responseTab, String bottomTab) {}

    private static DiscoverChannel resolveDiscoverChannel(String channel) {
        String c = channel == null ? "" : channel.trim();
        return switch (c) {
            case "", "推荐", "recommend" -> new DiscoverChannel("-1", 16, "7");
            case "漫剧", "motion" -> new DiscoverChannel("36", 36, "7");
            case "真人剧", "live" -> new DiscoverChannel("39", 39, "7");
            case "找剧" -> new DiscoverChannel("8", 8, "0");
            case "首页真人剧" -> new DiscoverChannel("38", 38, "0");
            case "首页漫剧" -> new DiscoverChannel("32", 32, "0");
            case "电影" -> new DiscoverChannel("14", 14, "0");
            case "听书" -> new DiscoverChannel("5", 5, "0");
            case "小说" -> new DiscoverChannel("2", 2, "0");
            case "社区" -> new DiscoverChannel("33", 33, "10");
            case "漫画" -> new DiscoverChannel("9", 9, "0");
            case "大视听" -> new DiscoverChannel("19", 19, "0");
            case "经典" -> new DiscoverChannel("11", 11, "0");
            case "知识" -> new DiscoverChannel("12", 12, "0");
            default -> throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "Unknown discover channel: " + channel);
        };
    }

    private static String mapSearchFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return "";
        }
        List<String> out = new ArrayList<>();
        for (String part : filter.split(",")) {
            String p = part.trim();
            switch (p) {
                case "ShortPlay", "真人剧", "content_type_short_play" -> out.add("content_type_short_play");
                case "Comic", "漫剧", "content_type_dynamic_comic" -> out.add("content_type_dynamic_comic");
                case "AIComic", "AI剧", "content_type_ai_dynamic_comic" -> out.add("content_type_ai_dynamic_comic");
                case "Film", "影视剧", "content_type_long_video" -> out.add("content_type_long_video");
                case "Unwatched", "未看过", "search_range_unread" -> out.add("search_range_unread");
                default -> {
                    if (!p.isEmpty()) out.add(p);
                }
            }
        }
        return String.join(",", out);
    }

    private String encodeFeedCursor(HongguoParsers.FeedContinuation c) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(toJsonBytes(c));
    }

    private HongguoParsers.FeedContinuation decodeFeedCursor(String cursor) {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(cursor);
            return objectMapper.readValue(raw, HongguoParsers.FeedContinuation.class);
        } catch (Exception e) {
            throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "Invalid discover cursor", e);
        }
    }

    private static int parseOffset(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(cursor.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private byte[] toJsonBytes(Object obj) {
        try {
            return objectMapper.writeValueAsBytes(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    private static byte[] gzipBytes(byte[] raw) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(raw);
            gos.finish();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to gzip body", e);
        }
    }

    private static byte[] gzipWithOs255(byte[] raw) {
        byte[] gz = gzipBytes(raw);
        if (gz.length > 9) {
            gz[9] = (byte) 255;
        }
        return gz;
    }

    private static String md5Upper(byte[] data) {
        try {
            return HEX_UPPER.formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    private static String randomHex(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(Integer.toHexString(RANDOM.nextInt(16)));
        }
        return sb.toString();
    }

    private static String nonBlank(String val, String fallback) {
        return (val != null && !val.isBlank()) ? val : fallback;
    }
}
