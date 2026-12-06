package io.github.openhongguo.web.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.drm.CencKeyDeriver;
import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Response parsers matching internal/protocol/parse.go and danmaku.go.
 */
final class HongguoParsers {
    private HongguoParsers() {}

    record FeedContinuation(
            String cellId,
            String sessionId,
            String clientTemplate,
            String showType,
            String tabType,
            String offset
    ) {}

    record CellChangeResult(List<Series> items, boolean hasMore, int nextOffset, String sessionId) {}

    record ShortRankParsed(List<RankItem> items, boolean hasMore, int nextOffset, String sessionId, String content, String board) {}

    record ShortFilterParsed(List<FilterOption> rows, List<Series> items, boolean hasMore, int nextOffset, String sessionId) {}

    static List<Series> parseDiscoverTab(JsonNode root, int tabType) {
        List<Series> items = new ArrayList<>();
        for (JsonNode tab : root.path("data").path("tab_item")) {
            if (tab.path("tab_type").asInt(-999) != tabType) {
                continue;
            }
            for (JsonNode cell : tab.path("cell_data")) {
                appendCatalogCell(items, cell);
            }
        }
        return items;
    }

    static FeedContinuation discoverContinuationTab(JsonNode root, int tabType) {
        FeedContinuation fallback = null;
        for (JsonNode tab : root.path("data").path("tab_item")) {
            if (tab.path("tab_type").asInt(-999) != tabType) {
                continue;
            }
            String session = tab.path("session_id").asText("");
            if (session.isBlank()) {
                continue;
            }
            int template = tab.path("client_template").asInt(0);
            for (JsonNode cell : tab.path("cell_data")) {
                String id = cell.path("cell_id_str").asText("");
                int showType = cell.path("show_type").asInt(0);
                if (id.isBlank() || showType == 0) {
                    continue;
                }
                FeedContinuation next = new FeedContinuation(
                        id,
                        session,
                        template > 0 ? String.valueOf(template) : "",
                        String.valueOf(showType),
                        String.valueOf(tabType),
                        "0"
                );
                if (cell.path("cell_data").isArray() && !cell.path("cell_data").isEmpty()) {
                    return next;
                }
                if (fallback == null) {
                    fallback = next;
                }
            }
        }
        return fallback;
    }

    static CellChangeResult parseCellChange(JsonNode root) {
        JsonNode data = root.path("data");
        List<Series> items = new ArrayList<>();
        appendCatalogCell(items, data.path("cell_view"));
        return new CellChangeResult(
                items,
                data.path("has_more").asBoolean(false),
                data.path("next_offset").asInt(0),
                data.path("session_id").asText("")
        );
    }

    static List<Series> mergeSeries(List<Series> base, List<Series> extra) {
        Set<String> seen = new LinkedHashSet<>();
        List<Series> out = new ArrayList<>(base.size() + extra.size());
        for (Series s : base) {
            if (s.id() != null && !s.id().isBlank() && seen.add(s.id())) {
                out.add(s);
            }
        }
        for (Series s : extra) {
            if (s.id() != null && !s.id().isBlank() && seen.add(s.id())) {
                out.add(s);
            }
        }
        return out;
    }

    private static void appendCatalogCell(List<Series> out, JsonNode cell) {
        if (cell == null || cell.isMissingNode() || cell.isNull()) {
            return;
        }
        JsonNode videoData = cell.path("video_data");
        if (videoData.isArray()) {
            for (JsonNode v : videoData) {
                addCatalogVideo(out, v);
            }
        } else if (videoData.isObject()) {
            addCatalogVideo(out, videoData);
        }

        JsonNode cards = cell.path("video_detail").path("video_detail_list");
        if (cards.isArray()) {
            for (JsonNode card : cards) {
                addSeriesCard(out, card);
            }
        }

        JsonNode books = cell.path("book_data");
        if (books.isArray()) {
            for (JsonNode b : books) {
                addCatalogBook(out, b);
            }
        } else if (books.isObject()) {
            addCatalogBook(out, books);
        }

        for (JsonNode nested : cell.path("cell_data")) {
            appendCatalogCell(out, nested);
        }
    }

    private static void addCatalogVideo(List<Series> out, JsonNode v) {
        JsonNode detail = v.path("video_detail");
        String title = detail.path("series_title").asText("").trim();
        if (title.isEmpty()) {
            title = v.path("title").asText("").trim();
        }
        String id = textOrNum(v.path("series_id"));
        if (!id.isEmpty() && !title.isEmpty()) {
            int count = detail.path("episode_cnt").asInt(0);
            if (count == 0 && detail.path("video_list").isArray()) {
                count = detail.path("video_list").size();
            }
            out.add(new Series(
                    id, title, detail.path("series_cover").asText(""),
                    detail.path("series_intro").asText(""), "", count,
                    "", "SHORT_PLAY", "", "", List.of(), ""
            ));
            return;
        }
        for (JsonNode card : detail.path("video_detail_list")) {
            addSeriesCard(out, card);
        }
    }

    private static void addSeriesCard(List<Series> out, JsonNode card) {
        String id = textOrNum(card.path("series_id_str"));
        if (id.isEmpty()) {
            id = textOrNum(card.path("series_id"));
        }
        String title = card.path("series_title").asText("").trim();
        if (id.isEmpty() || title.isEmpty()) {
            return;
        }
        out.add(new Series(
                id, title, card.path("series_cover").asText(""),
                card.path("series_intro").asText(""), "", card.path("episode_cnt").asInt(0),
                "", "SHORT_PLAY", "", "", List.of(), ""
        ));
    }

    private static void addCatalogBook(List<Series> out, JsonNode b) {
        String id = textOrNum(b.path("book_id"));
        String title = b.path("book_name").asText("").trim();
        if (id.isEmpty() || title.isEmpty()) {
            return;
        }
        out.add(new Series(
                id, title, b.path("thumb_url").asText(""),
                b.path("abstract").asText("").trim(), b.path("category").asText(""),
                b.path("serial_count").asInt(0), "", "BOOK", "", "", List.of(), ""
        ));
    }

    static Page<Series> parseSearchTab(JsonNode root, int tabType, int requestOffset) {
        List<Series> items = new ArrayList<>();
        boolean hasMore = false;
        int nextOffset = 0;

        for (JsonNode tab : root.path("search_tabs")) {
            if (tab.path("tab_type").asInt(-999) != tabType) {
                continue;
            }
            hasMore = tab.path("has_more").asBoolean(false);
            nextOffset = tab.path("next_offset").asInt(0);
            for (JsonNode row : tab.path("data")) {
                JsonNode videoData = row.path("video_data");
                if (videoData.isArray()) {
                    for (JsonNode v : videoData) addSearchVideo(items, v);
                } else if (videoData.isObject()) {
                    addSearchVideo(items, videoData);
                }
                JsonNode books = row.path("book_data");
                if (books.isArray()) {
                    for (JsonNode b : books) addCatalogBook(items, b);
                } else if (books.isObject()) {
                    addCatalogBook(items, books);
                }
            }
        }
        String nextCursor = (hasMore && nextOffset > requestOffset) ? String.valueOf(nextOffset) : "";
        return new Page<>(items, nextCursor, hasMore);
    }

    private static void addSearchVideo(List<Series> out, JsonNode v) {
        JsonNode detail = v.path("video_detail");
        String title = detail.path("series_title").asText("").trim();
        String id = textOrNum(v.path("series_id"));
        if (!id.isEmpty() && !title.isEmpty()) {
            out.add(new Series(
                    id, title, detail.path("series_cover").asText(""),
                    detail.path("series_intro").asText(""), "", detail.path("episode_cnt").asInt(0),
                    "", "SHORT_PLAY", "", "", List.of(), ""
            ));
            return;
        }
        for (JsonNode card : detail.path("video_detail_list")) {
            addSeriesCard(out, card);
        }
    }

    static List<String> parseSuggest(JsonNode root) {
        JsonNode data = root.path("data");
        List<String> out = new ArrayList<>();
        for (String field : List.of("query_result_v2", "suggest_result")) {
            JsonNode arr = data.path(field);
            if (arr.isArray() && !arr.isEmpty()) {
                for (JsonNode r : arr) {
                    String name = r.path("name").asText("").trim();
                    if (!name.isEmpty()) {
                        out.add(name);
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        }
        for (JsonNode w : data.path("query_result")) {
            String t = w.asText("").trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    static List<String> parseCues(JsonNode root) {
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode row : root.path("data_v1")) {
            String t = row.path("text").asText("").trim();
            if (!t.isEmpty()) {
                seen.add(t);
            }
        }
        return new ArrayList<>(seen);
    }

    static JsonNode parseHotSearch(JsonNode root, ObjectMapper mapper) {
        List<Map<String, Object>> guesses = new ArrayList<>();
        List<Map<String, Object>> boards = new ArrayList<>();
        for (JsonNode c : root.path("data")) {
            JsonNode lynxNode = c.path("lynx_data");
            if (lynxNode.isMissingNode() || lynxNode.isNull()) continue;
            JsonNode cells;
            try {
                if (lynxNode.isTextual()) {
                    cells = mapper.readTree(lynxNode.asText());
                } else {
                    cells = lynxNode;
                }
            } catch (Exception e) {
                continue;
            }
            if (!cells.isArray()) continue;
            for (JsonNode cell : cells) {
                List<Map<String, Object>> cellRows = extractHotRows(cell.path("video_data"));
                if (!cellRows.isEmpty()) {
                    guesses.addAll(cellRows);
                }
                for (JsonNode b : cell.path("cell_data")) {
                    List<Map<String, Object>> bItems = extractHotRows(b.path("video_data"));
                    List<Map<String, Object>> topics = new ArrayList<>();
                    for (JsonNode t : b.path("video_topic")) {
                        Map<String, Object> topic = new LinkedHashMap<>();
                        topic.put("id", textOrNum(t.path("topic_id")));
                        topic.put("title", t.path("title").asText(""));
                        topic.put("url", t.path("url").asText(""));
                        if (t.path("secondary_info_list").isArray() && !t.path("secondary_info_list").isEmpty()) {
                            topic.put("heat", t.path("secondary_info_list").get(0).path("content").asText(""));
                        }
                        topics.add(topic);
                    }
                    if (!bItems.isEmpty() || !topics.isEmpty()) {
                        Map<String, Object> board = new LinkedHashMap<>();
                        board.put("name", b.path("cell_name").asText(""));
                        board.put("items", bItems);
                        if (!topics.isEmpty()) board.put("topics", topics);
                        boards.add(board);
                    }
                }
            }
        }
        return mapper.valueToTree(Map.of("guesses", guesses, "boards", boards));
    }

    private static List<Map<String, Object>> extractHotRows(JsonNode rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!rows.isArray()) return out;
        int pos = 1;
        for (JsonNode r : rows) {
            String id = textOrNum(r.path("series_id"));
            if (id.isEmpty()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", pos++);
            m.put("seriesId", id);
            m.put("title", r.path("title").asText(""));
            m.put("coverUrl", r.path("cover").asText(""));
            m.put("episodeCount", r.path("episode_cnt").asInt(0));
            m.put("score", r.path("card_tips").asText(""));
            m.put("heat", r.path("rec_text").asText(""));
            m.put("tag", r.path("tag_info").path("text").asText(""));
            out.add(m);
        }
        return out;
    }

    static Page<Series> parseNewReleases(JsonNode root) {
        JsonNode d = root.path("data");
        List<Series> items = new ArrayList<>();
        for (JsonNode it : d.path("subscribe_items")) {
            JsonNode row = it.path("subscribe_data");
            String id;
            String title;
            String desc;
            String cover;
            int epCount = 0;
            if (row.isObject()) {
                id = textOrNum(row.path("series_id"));
                title = row.path("title").asText("");
                desc = row.path("video_desc").asText("");
                cover = row.path("cover").asText("");
                epCount = row.path("episode_cnt").asInt(0);
            } else {
                id = textOrNum(it.path("item_id"));
                title = it.path("name").asText("");
                desc = it.path("item_desc").asText("");
                cover = it.path("cover").asText("");
            }
            if (id.isEmpty() || "0".equals(id) || title.isBlank()) {
                continue;
            }
            String heat = it.path("is_online").asBoolean(false)
                    && it.path("rec_tags").isArray() && !it.path("rec_tags").isEmpty()
                    ? it.path("rec_tags").get(0).path("content").asText("")
                    : it.path("expected_rec_text").asText("");
            List<String> cats = new ArrayList<>();
            for (JsonNode cat : it.path("categories")) {
                cats.add(cat.asText(""));
            }
            items.add(new Series(
                    id, title, cover, desc, cats.isEmpty() ? "" : cats.get(0), epCount,
                    it.path("is_online").asBoolean(false) ? "online" : "upcoming",
                    "SHORT_PLAY", "", heat, cats, ""
            ));
        }
        boolean hasMore = d.path("has_more").asBoolean(false);
        int nextOffset = d.path("next_offset").asInt(0);
        String cursor = hasMore && nextOffset > 0 ? String.valueOf(nextOffset) : "";
        return new Page<>(items, cursor, hasMore);
    }

    record ParsedSeriesDetail(Series series, List<Episode> episodes) {}

    static ParsedSeriesDetail parseSeriesPayload(JsonNode payload) {
        JsonNode v = payload.path("video_data");
        String id = textOrNum(v.path("series_id_str"));
        if (id.isEmpty()) {
            id = textOrNum(v.path("series_id"));
        }
        String title = v.path("series_title").asText("");
        if (id.isEmpty() || title.isEmpty()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "Series response missing id or title");
        }
        String intro = v.path("series_intro").asText("");
        List<String> tags = new ArrayList<>();
        for (JsonNode st : v.path("series_sub_title_list")) {
            String t = st.asText("").trim();
            if (!t.isEmpty()) tags.add(t);
        }
        JsonNode list = v.path("video_list");
        int epCount = v.path("episode_cnt").asInt(0);
        if (epCount == 0 && list.isArray()) {
            epCount = list.size();
        }
        Series series = new Series(
                id,
                title,
                v.path("series_cover").asText(""),
                intro,
                tags.isEmpty() ? "" : tags.get(0),
                epCount,
                String.valueOf(v.path("series_status").asInt(0)),
                String.valueOf(v.path("content_type").asInt(1004)),
                "",
                String.valueOf(v.path("hot_score").asLong(0)),
                tags,
                textOrNum(v.path("related_album_id"))
        );

        int shift = 0;
        if (list.isArray() && !list.isEmpty()) {
            int minIdx = Integer.MAX_VALUE;
            for (JsonNode e : list) {
                minIdx = Math.min(minIdx, e.path("vid_index").asInt(0));
            }
            if (minIdx == 0) {
                shift = 1;
            }
        }
        boolean sharedTitle = list.isArray() && list.size() > 1;
        String shared = "";
        if (sharedTitle) {
            for (int i = 0; i < list.size(); i++) {
                String t = list.get(i).path("title").asText("").trim();
                if (i == 0) shared = t;
                else if (!t.equals(shared)) {
                    sharedTitle = false;
                    break;
                }
            }
        }

        List<Episode> episodes = new ArrayList<>();
        for (JsonNode e : list) {
            String eid = textOrNum(e.path("vid"));
            if (eid.isEmpty()) continue;
            int number = e.path("vid_index").asInt(0) + shift;
            String epSeriesId = textOrNum(e.path("series_id"));
            if (epSeriesId.isEmpty()) epSeriesId = id;
            String epTitle = e.path("title").asText("").trim();
            if (epTitle.isEmpty() || epTitle.equals(intro.trim()) || (sharedTitle && epTitle.equals(shared))) {
                epTitle = "第" + number + "集";
            }
            String cover = e.path("episode_cover").asText("");
            if (cover.isEmpty()) cover = e.path("cover").asText("");
            episodes.add(new Episode(
                    eid,
                    epSeriesId,
                    number,
                    epTitle,
                    e.path("duration").asLong(0L) * 1000L,
                    !e.path("disable_play").asBoolean(false),
                    cover
            ));
        }
        return new ParsedSeriesDetail(series, episodes);
    }

    static Album parseAlbum(JsonNode root, String albumId, ObjectMapper mapper) {
        JsonNode rawAlbum = root.path("data").path("album_data");
        JsonNode album = unwrapJsonObject(rawAlbum, mapper);
        if (album == null) {
            throw new OpenHongguoException(OpenHongguoErrorCode.ALBUM_UNAVAILABLE, "Album unavailable: " + albumId);
        }
        String id = textOrNum(album.path("album_id_str"));
        if (id.isEmpty()) id = textOrNum(album.path("album_id"));
        if (id.isEmpty()) id = albumId;
        JsonNode list = album.path("series_list");
        if (!list.isArray() || list.isEmpty()) {
            list = album.path("video_list");
        }
        List<Season> seasons = new ArrayList<>();
        for (JsonNode r : list) {
            String sid = textOrNum(r.path("series_id_str"));
            if (sid.isEmpty()) sid = textOrNum(r.path("series_id"));
            seasons.add(new Season(
                    sid,
                    r.path("season_index").asInt(1),
                    r.path("series_title").asText(""),
                    r.path("episode_cnt").asInt(0)
            ));
        }
        return new Album(id, album.path("album_title").asText(""), album.path("album_cover").asText(""), seasons);
    }

    static List<Season> parseSeasons(JsonNode root) {
        List<Season> out = new ArrayList<>();
        for (JsonNode c : root.path("data")) {
            if (c.path("show_type").asInt(0) != 547) continue;
            for (JsonNode r : c.path("video_data")) {
                String sid = textOrNum(r.path("series_id"));
                if (sid.isEmpty()) continue;
                out.add(new Season(
                        sid,
                        r.path("season_index").asInt(1),
                        r.path("title").asText(""),
                        r.path("episode_cnt").asInt(0)
                ));
            }
        }
        return out;
    }

    static List<Series> parsePlanRecommend(JsonNode root) {
        List<Series> fallback = new ArrayList<>();
        for (JsonNode c : root.path("data")) {
            List<Series> items = new ArrayList<>();
            for (JsonNode r : c.path("video_data")) addPlanRow(items, r);
            if (items.isEmpty()) {
                for (JsonNode r : c.path("cell_data")) addPlanRow(items, r);
            }
            if (c.path("show_type").asInt(0) == 160 && !items.isEmpty()) {
                return items;
            }
            if (fallback.isEmpty() && !items.isEmpty()) {
                fallback = items;
            }
        }
        return fallback;
    }

    private static void addPlanRow(List<Series> out, JsonNode r) {
        String id = textOrNum(r.path("series_id_str"));
        if (id.isEmpty()) id = textOrNum(r.path("series_id"));
        if (id.isEmpty()) id = textOrNum(r.path("vid"));
        String title = r.path("series_title").asText("").trim();
        if (title.isEmpty()) title = r.path("title").asText("").trim();
        if (id.isEmpty() || title.isEmpty()) return;
        String cover = r.path("series_cover").asText("");
        if (cover.isEmpty()) cover = r.path("cover").asText("");
        out.add(new Series(
                id, title, cover, r.path("series_intro").asText(""), "",
                r.path("episode_cnt").asInt(0), String.valueOf(r.path("series_status").asInt(0)),
                "SHORT_PLAY", "", "", List.of(), ""
        ));
    }

    static Page<DanmakuItem> parseDanmaku(JsonNode root) {
        JsonNode data = root.path("data");
        List<DanmakuItem> items = new ArrayList<>();
        for (JsonNode row : data.path("data_list")) {
            JsonNode c = row.path("comment");
            if (!c.isObject()) continue;
            JsonNode offsetNode = c.path("expand").path("offset_time");
            if (offsetNode.isMissingNode() || offsetNode.isNull()) continue;
            long offset = offsetNode.asLong(-1L);
            if (offset < 0) continue;
            String text = c.path("common").path("content").path("text").asText("").trim();
            if (text.isEmpty()) continue;
            items.add(new DanmakuItem(textOrNum(c.path("comment_id")), offset, text, "#FFFFFF", ""));
        }
        items.sort(Comparator.comparingLong(DanmakuItem::offsetMs));
        JsonNode info = data.path("common_list_info");
        return new Page<>(items, info.path("cursor").asText(""), info.path("has_more").asBoolean(false));
    }

    static ShortRankParsed parseShortRank(JsonNode root, ObjectMapper mapper) {
        JsonNode d = root.path("data");
        List<RankItem> items = new ArrayList<>();
        String selectedContent = "";
        String selectedBoard = "";
        for (JsonNode c : d.path("cell_view").path("cell_selector").path("outer_row").path("items")) {
            if (c.path("is_selected").asBoolean(false)) {
                selectedContent = textOrNum(c.path("selector_item_id"));
                for (JsonNode b : c.path("sub_cell_selector").path("outer_row").path("items")) {
                    if (b.path("is_selected").asBoolean(false)) {
                        selectedBoard = textOrNum(b.path("selector_item_id"));
                    }
                }
            }
        }
        for (JsonNode cell : d.path("cell_view").path("cell_data")) {
            for (JsonNode v : cell.path("video_data")) {
                String id = textOrNum(v.path("series_id"));
                String title = v.path("title").asText("").trim();
                if (id.isEmpty() || title.isEmpty()) continue;
                int rank = recommendRank(v.path("recommend_info"), mapper);
                if (rank <= 0) rank = items.size() + 1;
                String score = v.path("rec_text_item").path("RecommendText").asText("");
                Series s = new Series(
                        id, title, v.path("cover").asText(""), "", "",
                        v.path("episode_cnt").asInt(0), "", "SHORT_PLAY", score, score, List.of(), ""
                );
                items.add(new RankItem(rank, s, score));
            }
            for (JsonNode u : cell.path("ugc_user_data")) {
                JsonNode b = u.path("user_info").path("base_info");
                String id = textOrNum(b.path("actor_id_str"));
                if (id.isEmpty()) id = textOrNum(b.path("user_id"));
                String name = b.path("user_name").asText("").trim();
                if (id.isEmpty() || name.isEmpty()) continue;
                String score = u.path("rec_text_item").path("RecommendText").asText("");
                Series s = new Series(
                        id, name, b.path("user_avatar").asText(""),
                        u.path("intro").asText(""), "Actor", 0, "", "PERSON", score, score, List.of(), ""
                );
                items.add(new RankItem(items.size() + 1, s, score));
            }
        }
        return new ShortRankParsed(
                items,
                d.path("has_more").asBoolean(false),
                d.path("next_offset").asInt(0),
                textOrNum(d.path("session_id")),
                selectedContent,
                selectedBoard
        );
    }

    static List<RankGroup> parseRankGroups(JsonNode root) {
        List<RankGroup> groups = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        walkRankGroups(root, groups, seen);
        return groups;
    }

    private static void walkRankGroups(JsonNode node, List<RankGroup> out, Set<String> seen) {
        if (node.isObject()) {
            JsonNode rankData = node.get("rank_with_category_data");
            if (rankData != null && rankData.isObject()) {
                for (JsonNode item : rankData.path("rank_algo_list")) {
                    String algo = textOrNum(item.path("rank_algo"));
                    String name = item.path("rank_name").asText("").trim();
                    if (!algo.isEmpty() && !name.isEmpty() && seen.add(algo)) {
                        out.add(new RankGroup(algo, name, ""));
                    }
                }
            }
            Iterator<JsonNode> it = node.elements();
            while (it.hasNext()) walkRankGroups(it.next(), out, seen);
        } else if (node.isArray()) {
            for (JsonNode child : node) walkRankGroups(child, out, seen);
        }
    }

    static Page<RankItem> parseRankRows(JsonNode root, ObjectMapper mapper) {
        JsonNode d = root.path("data");
        List<RankItem> items = new ArrayList<>();
        for (JsonNode b : d.path("cell_view").path("book_data")) {
            String id = textOrNum(b.path("book_id"));
            String title = b.path("book_name").asText("").trim();
            if (id.isEmpty() || title.isEmpty()) continue;
            int rank = recommendRank(b.path("recommend_info"), mapper);
            if (rank <= 0) rank = items.size() + 1;
            String score = textOrNum(b.path("rank_score"));
            Series s = new Series(
                    id, title, b.path("thumb_url").asText(""), "", "",
                    0, "", "BOOK", score, score, List.of(), ""
            );
            items.add(new RankItem(rank, s, score));
        }
        boolean hasMore = d.path("has_more").asBoolean(false);
        int nextOffset = d.path("next_offset").asInt(0);
        return new Page<>(items, hasMore ? String.valueOf(nextOffset) : "", hasMore);
    }

    static Page<RankItem> parseRanking(JsonNode root) {
        JsonNode rl = root.path("data").path("rank_list");
        List<RankItem> items = new ArrayList<>();
        for (JsonNode it : rl.path("items")) {
            int rank = it.path("rank_item_basic").path("index").asInt(items.size() + 1);
            long votes = it.path("rank_item_basic").path("vote_count").asLong(0);
            String actorName = it.path("actor_info").path("name").asText("");
            JsonNode pl = it.path("playlet_info");
            String sid = pl.path("id").asText("");
            String title = pl.path("title").asText("");
            String cover = pl.path("cover").asText("");
            if (title.isEmpty()) title = actorName;
            Series s = new Series(sid, title, cover, "", "", 0, "", "SHORT_PLAY", "", String.valueOf(votes), List.of(), "");
            items.add(new RankItem(rank, s, String.valueOf(votes)));
        }
        JsonNode tp = rl.path("turn_page_info");
        boolean hasMore = tp.path("has_more").asBoolean(false);
        return new Page<>(items, hasMore ? String.valueOf(tp.path("next_offset").asInt(0)) : "", hasMore);
    }

    static ShortFilterParsed parseShortFilter(JsonNode root) {
        JsonNode d = root.path("data");
        List<FilterOption> rows = new ArrayList<>();
        for (JsonNode r : d.path("selector_rows")) {
            String key = r.path("type").asText("");
            if (key.isEmpty()) continue;
            List<Map<String, String>> vals = new ArrayList<>();
            for (JsonNode it : r.path("items")) {
                String id = textOrNum(it.path("selector_item_id"));
                if (!id.isEmpty()) {
                    vals.add(Map.of("id", id, "name", it.path("show_name").asText("")));
                }
            }
            rows.add(new FilterOption(key, r.path("row_name").asText(""), vals));
        }
        List<Series> items = new ArrayList<>();
        for (JsonNode r : d.path("video_data")) {
            addPlanRow(items, r);
        }
        return new ShortFilterParsed(
                rows,
                items,
                d.path("has_more").asBoolean(false),
                d.path("next_offset").asInt(0),
                textOrNum(d.path("session_id"))
        );
    }

    static List<CategoryTab> parseCategoryFront(JsonNode root, String categoryId) {
        JsonNode cfg = root.path("data").path("category_tab_config");
        JsonNode names = cfg.path("tab_name_list");
        JsonNode tabs = cfg.path("tab_type_list");
        List<CategoryTab> out = new ArrayList<>();
        for (int i = 0; i < tabs.size(); i++) {
            String val = textOrNum(tabs.get(i));
            String name = i < names.size() ? names.get(i).asText("") : val;
            out.add(new CategoryTab(categoryId + ":" + val, name, "tab_" + val));
        }
        return out;
    }

    static Page<Series> parseCategoryLanding(JsonNode root) {
        JsonNode d = root.path("data");
        List<Series> items = new ArrayList<>();
        for (JsonNode b : d.path("book_info")) {
            String id = textOrNum(b.path("book_id"));
            String title = b.path("book_name").asText("").trim();
            if (id.isEmpty() || title.isEmpty()) continue;
            items.add(new Series(
                    id, title, b.path("thumb_url").asText(""),
                    b.path("abstract").asText("").trim(), b.path("category").asText(""),
                    0, "", "BOOK", textOrNum(b.path("score")), "", List.of(), ""
            ));
        }
        boolean hasMore = d.path("has_more").asBoolean(false);
        int offset = d.path("offset").asInt(0);
        return new Page<>(items, hasMore ? String.valueOf(offset) : "", hasMore);
    }

    static PersonProfile parseProfile(JsonNode root, String userId) {
        JsonNode u = root.path("data").path("ugc_user");
        JsonNode base = u.path("base_info");
        List<String> roles = new ArrayList<>();
        for (JsonNode t : u.path("user_tag").path("sub_title_list")) {
            String txt = t.path("text").asText("").trim();
            if (!txt.isEmpty()) roles.add(txt);
        }
        for (JsonNode t : u.path("user_expand").path("sub_title_list")) {
            String txt = t.path("text").asText("").trim();
            if (!txt.isEmpty()) roles.add(txt);
        }
        String uid = textOrNum(u.path("user_id"));
        if (uid.isEmpty()) uid = userId;
        return new PersonProfile(uid, base.path("user_name").asText("").trim(),
                base.path("user_avatar").asText(""), base.path("description").asText(""), roles);
    }

    static Page<Series> parseUserWorks(JsonNode root) {
        JsonNode d = root.path("data");
        List<Series> items = new ArrayList<>();
        for (JsonNode row : d.path("data_list")) {
            JsonNode v = row.path("video");
            if (!v.isObject()) continue;
            String id = textOrNum(v.path("video_id"));
            String title = v.path("common").path("title").asText("").trim();
            if (id.isEmpty() || title.isEmpty()) continue;
            List<String> tags = new ArrayList<>();
            for (JsonNode t : v.path("expand").path("sub_title_list")) {
                String txt = t.path("text").asText("").trim();
                if (!txt.isEmpty()) tags.add(txt);
            }
            items.add(new Series(
                    id, title, v.path("common").path("cover").asText(""),
                    v.path("common").path("intro").asText(""), "",
                    v.path("expand").path("episode_cnt").asInt(0), "", "SHORT_PLAY",
                    "", String.valueOf(v.path("stat").path("hot").asLong(0)), tags, ""
            ));
        }
        JsonNode info = d.path("common_list_info");
        boolean hasMore = info.path("has_more").asBoolean(false);
        return new Page<>(items, hasMore ? info.path("cursor").asText("") : "", hasMore);
    }

    static PlaybackResult parsePlayback(JsonNode root, String episodeId, ObjectMapper mapper) {
        JsonNode data = root.path("data");
        JsonNode entry = data;
        if (entry.has("1004") && entry.get("1004").isObject()) {
            entry = entry.get("1004");
        }
        if (!entry.has("video_model")) {
            JsonNode row = entry.get(episodeId);
            if (row == null || !row.isObject()) {
                throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "Playback model missing for episode " + episodeId);
            }
            entry = row;
        }
        JsonNode videoModel = unwrapJsonObject(entry.path("video_model"), mapper);
        if (videoModel == null) {
            throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "Playback model missing");
        }
        String keySeed = videoModel.path("key_seed").asText("");
        List<JsonNode> rawItems = collectVideoListNodes(videoModel);
        if (rawItems.isEmpty()) {
            JsonNode dynList = videoModel.path("dynamic_video").path("dynamic_video_list");
            if (dynList.isArray()) {
                for (JsonNode n : dynList) rawItems.add(n);
            }
        }

        List<VideoStream> streams = new ArrayList<>();
        String wrappedSpadeA = "";
        int protectedCount = 0;
        String detectedMethod = "";

        for (JsonNode it : rawItems) {
            JsonNode meta = it.path("video_meta");
            String mainUrl = firstDecodedUrl(keySeed, it.path("main_url").asText(""), it.path("backup_url").asText(""),
                    it.path("backup_url_1").asText(""), it.path("backup_url_2").asText(""));
            if (mainUrl.isEmpty()) continue;
            String backupUrl = secondDecodedUrl(mainUrl, keySeed, it.path("main_url").asText(""),
                    it.path("backup_url").asText(""), it.path("backup_url_1").asText(""), it.path("backup_url_2").asText(""));

            String def = firstNonBlank(meta.path("definition").asText(""), it.path("definition").asText(""), "auto");
            String codec = firstNonBlank(meta.path("codec_type").asText(""), it.path("codec_type").asText(""), "h264");
            int w = meta.path("vwidth").asInt(0) != 0 ? meta.path("vwidth").asInt(0) : it.path("vwidth").asInt(0);
            int h = meta.path("vheight").asInt(0) != 0 ? meta.path("vheight").asInt(0) : it.path("vheight").asInt(0);
            long br = meta.path("bitrate").asLong(0L) != 0 ? meta.path("bitrate").asLong(0L) : it.path("bitrate").asLong(0L);
            long sz = meta.path("size").asLong(0L) != 0 ? meta.path("size").asLong(0L) : it.path("size").asLong(0L);

            JsonNode encInfo = it.path("encrypt_info");
            String kid = firstNonBlank(encInfo.path("kid").asText(""), it.path("kid").asText(""), "");
            String spadeA = firstNonBlank(encInfo.path("spade_a").asText(""), it.path("spade_a").asText(""), "");
            String method = firstNonBlank(it.path("encryption_method").asText(""), encInfo.path("encryption_method").asText(""), "");
            boolean isItemProtected = !spadeA.isEmpty() || !kid.isEmpty() || !method.isEmpty()
                    || encInfo.path("encrypt").asBoolean(false) || it.path("encrypt").asBoolean(false)
                    || !it.path("gear_des_key").asText("").isEmpty();

            if (isItemProtected) {
                protectedCount++;
                if (detectedMethod.isEmpty()) detectedMethod = method.isEmpty() ? "cenc-aes-ctr" : method;
            }
            if (wrappedSpadeA.isEmpty() && !spadeA.isEmpty()) {
                wrappedSpadeA = spadeA;
            }

            streams.add(new VideoStream(def, codec, w, h, br, sz, mainUrl, backupUrl, it.path("pssh").asText(""), kid));
        }

        if (streams.isEmpty()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "Playback model unavailable");
        }
        boolean isProtected = protectedCount == streams.size() && protectedCount > 0;
        PlaybackModel model = new PlaybackModel(
                episodeId,
                isProtected,
                isProtected ? (detectedMethod.isEmpty() ? "cenc-aes-ctr" : detectedMethod) : "none",
                "",
                streams
        );
        ContentKey contentKey = null;
        String keyError = null;
        if (isProtected) {
            try {
                String kid = streams.stream().map(VideoStream::kid).filter(k -> k != null && !k.isBlank()).findFirst().orElse("");
                contentKey = CencKeyDeriver.deriveFromSpadeA(wrappedSpadeA, kid);
            } catch (OpenHongguoException e) {
                keyError = e.getMessage();
            }
        }
        return new PlaybackResult(model, contentKey, keyError);
    }

    private static List<JsonNode> collectVideoListNodes(JsonNode videoModel) {
        List<JsonNode> rawItems = new ArrayList<>();
        JsonNode vl = videoModel.path("video_list");
        if (vl.isArray()) {
            for (JsonNode n : vl) rawItems.add(n);
        } else if (vl.isObject()) {
            List<String> keys = new ArrayList<>();
            vl.fieldNames().forEachRemaining(keys::add);
            keys.sort(String::compareTo);
            for (String k : keys) {
                JsonNode n = vl.get(k);
                if (n != null && n.isObject()) {
                    if (!n.has("definition") && !n.path("video_meta").has("definition") && n instanceof com.fasterxml.jackson.databind.node.ObjectNode on) {
                        on.put("definition", k);
                    }
                    rawItems.add(n);
                }
            }
        }
        return rawItems;
    }

    private static String firstDecodedUrl(String seed, String... rawValues) {
        for (String v : rawValues) {
            String decoded = PlaybackUrlDecoder.decode(v, seed);
            if (!decoded.isEmpty()) return decoded;
        }
        return "";
    }

    private static String secondDecodedUrl(String first, String seed, String... rawValues) {
        for (String v : rawValues) {
            String decoded = PlaybackUrlDecoder.decode(v, seed);
            if (!decoded.isEmpty() && !decoded.equals(first)) return decoded;
        }
        return "";
    }

    private static int recommendRank(JsonNode raw, ObjectMapper mapper) {
        JsonNode obj = unwrapJsonObject(raw, mapper);
        return obj == null ? 0 : obj.path("rank").asInt(0);
    }

    private static JsonNode unwrapJsonObject(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isObject()) return node;
        if (node.isTextual()) {
            String s = node.asText("").trim();
            if (s.startsWith("{")) {
                try {
                    JsonNode parsed = mapper.readTree(s);
                    return parsed.isObject() ? parsed : null;
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    static String textOrNum(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "";
        if (node.isTextual()) return node.asText("").trim();
        if (node.isNumber()) return node.asText("").trim();
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
