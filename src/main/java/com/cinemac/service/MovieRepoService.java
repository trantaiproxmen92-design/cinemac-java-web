package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Movie Repository & Multi-threaded Batch Downloader service.
 * Supports:
 * - KKPhim & OPhim (https://phimapi.com) & NguonC (https://phim.nguonc.com)
 * - Chinese VOD & Short Drama catalogs via MacCMS JSON APIs (cj.lziapi.com + cj.ffzyapi.com):
 *   iQIYI, Tencent, Youku, MangoTV, Hongguo, DramaBox, Sohu, 1905, Tudou, PPTV, Wasu, LeTV, AI Comic
 * - Bilibili, Douyin (Bilibili curated + URL), AcFun (rest/pc-direct API + yt-dlp), YouTube (yt-dlp)
 * - Direct M3U8/MP4 & Smart Webpage Title -> M3U8 fallback extraction (e.g. hongguoduanju.com)
 * - Parallel episode download queue, cancel control, FFmpeg concat merge, and local kho_phim management
 */
@Service
public class MovieRepoService {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final String LZ_API = "https://cj.lziapi.com/api.php/provide/vod/";
    private static final String FF_API = "https://cj.ffzyapi.com/api.php/provide/vod/";
    private static final String HONGNIU_API = "https://www.hongniuzy2.com/api.php/provide/vod/";
    private static final String BF_API = "https://bfzyapi.com/api.php/provide/vod/";
    private static final String SUBO_API = "https://subocaiji.com/api.php/provide/vod/";
    private static final String NGUONC_API = "https://phim.nguonc.com/api";
    private static final String ACFUN_ORIGIN = "https://www.acfun.cn/";
    private static final String HONGGUO_BASE = "https://hongguoduanju.com";
    private static final Map<String, String> HONGGUO_HEADERS = Map.of(
            "Referer", "https://hongguoduanju.com/",
            "Accept-Language", "zh-CN,zh;q=0.9"
    );

    private static final List<String> ALL_MACCMS_APIS = List.of(
            HONGNIU_API, BF_API, SUBO_API, LZ_API, FF_API
    );

    private static final Map<String, String> PREFIX_TO_API = Map.of(
            "lz:", LZ_API,
            "ff:", FF_API,
            "hn:", HONGNIU_API,
            "bf:", BF_API,
            "sb:", SUBO_API
    );

    private static String apiToPrefix(String apiBase) {
        for (Map.Entry<String, String> e : PREFIX_TO_API.entrySet()) {
            if (e.getValue().equals(apiBase)) return e.getKey();
        }
        return "lz:";
    }

    private record MacCmsSourceSpec(String label, String apiBase, String defaultTypeId, String note) {}

    private static final Map<String, MacCmsSourceSpec> MACCMS_SOURCES = Map.ofEntries(
            Map.entry("lziapi", new MacCmsSourceSpec("Kho TQ Tổng Hợp", LZ_API, "", "Tất cả phim & ngắn tập M3U8")),
            Map.entry("hongguo", new MacCmsSourceSpec("Hồng Quả (Ngắn Tập)", HONGNIU_API, "48", "Ngắn tập lật kèo/đô thị mới nhất M3U8")),
            Map.entry("hongniu", new MacCmsSourceSpec("Hồng Ngưu (Mới Nhất)", HONGNIU_API, "", "Kho Hồng Ngưu tổng hợp mới nhất M3U8")),
            Map.entry("baofeng", new MacCmsSourceSpec("Bạo Phong (174K+)", BF_API, "58", "Kho ngắn tập Bạo Phong M3U8")),
            Map.entry("subo", new MacCmsSourceSpec("Tốc Bá (Mới Nhất)", SUBO_API, "45", "Kho AI Mạn Kịch & Ngắn Tập Tốc Bá M3U8")),
            Map.entry("dramabox", new MacCmsSourceSpec("DramaBox", FF_API, "36", "Phim ngắn tập DramaBox M3U8")),
            Map.entry("iqiyi", new MacCmsSourceSpec("iQIYI", LZ_API, "13", "Phim bộ Trung Quốc M3U8")),
            Map.entry("tencent", new MacCmsSourceSpec("Tencent", FF_API, "13", "Phim bộ Tencent M3U8")),
            Map.entry("youku", new MacCmsSourceSpec("Youku", LZ_API, "2", "Phim bộ dài tập M3U8")),
            Map.entry("mangotv", new MacCmsSourceSpec("MangoTV", LZ_API, "25", "Show & giải trí M3U8")),
            Map.entry("sohu", new MacCmsSourceSpec("Sohu", LZ_API, "1", "Phim điện ảnh M3U8")),
            Map.entry("m1905", new MacCmsSourceSpec("1905 Điện Ảnh", FF_API, "1", "Phim điện ảnh HD M3U8")),
            Map.entry("tudou", new MacCmsSourceSpec("Tudou", LZ_API, "4", "Hoạt hình 3D & Anime M3U8")),
            Map.entry("pptv", new MacCmsSourceSpec("PPTV", FF_API, "4", "Hoạt hình & Anime M3U8")),
            Map.entry("wasu", new MacCmsSourceSpec("Wasu (Review)", LZ_API, "35", "Giải thích & Tóm tắt phim M3U8")),
            Map.entry("letv", new MacCmsSourceSpec("LeTV (Hành Động)", LZ_API, "6", "Phim hành động M3U8")),
            Map.entry("aimanga", new MacCmsSourceSpec("AI Mạn Kịch", HONGNIU_API, "51", "Truyện tranh động AI mới nhất M3U8"))
    );

    private final CineMacProperties props;
    private final AppLogService appLog;
    private final ObjectMapper mapper;
    private final HongguoClient hongguoClient;
    private final int serverPort;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final Map<String, String> hongguoCursors = new ConcurrentHashMap<>();
    private final Map<String, PosterPayload> posterCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PosterPayload> eldest) {
                    return size() > 240;
                }
            }
    );
    private final Map<String, DownloadJob> downloadJobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> previewLocks = new ConcurrentHashMap<>();
    private volatile Boolean hevcNvencAvailable;
    private volatile Boolean h264NvencAvailable;
    private final ExecutorService jobManagerExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "repo-dl-mgr");
        t.setDaemon(true);
        return t;
    });

    public MovieRepoService(CineMacProperties props, AppLogService appLog, ObjectMapper mapper,
                            HongguoClient hongguoClient, @Value("${server.port:8088}") int serverPort) {
        this.props = props;
        this.appLog = appLog;
        this.mapper = mapper;
        this.hongguoClient = hongguoClient;
        this.serverPort = serverPort;
    }

    public record MovieCard(
            String source,
            String id,
            String name,
            String originName,
            String posterUrl,
            String year,
            String episodeCurrent,
            String quality,
            String url
    ) {}

    public record EpisodeItem(
            int index,
            String name,
            String slug,
            String url,
            String embedUrl,
            String type,
            long durationSec,
            boolean downloaded
    ) {}

    public record ServerGroup(String serverName, List<EpisodeItem> episodes) {}

    public record MovieDetail(
            String source,
            String id,
            String name,
            String originName,
            String posterUrl,
            String year,
            String episodeCurrent,
            String episodeTotal,
            String content,
            String sourceUrl,
            List<ServerGroup> servers
    ) {}

    public record EpisodeDownloadSpec(int index, String name, String url, String type) {}

    public record BatchDownloadRequest(
            String movieName,
            String posterUrl,
            String quality,
            int threads,
            boolean createSubfolder,
            boolean skipExisting,
            List<EpisodeDownloadSpec> episodes
    ) {}

    public static class DownloadJob {
        private final String id;
        private final String movieName;
        private final String outputDir;
        private final int totalEpisodes;
        private volatile String status = "Đang chuẩn bị...";
        private volatile int progress = 0;
        private volatile int completedEpisodes = 0;
        private volatile int failedEpisodes = 0;
        private volatile boolean done = false;
        private volatile boolean cancelled = false;
        private final List<String> outputFiles = Collections.synchronizedList(new ArrayList<>());
        private final List<String> logs = Collections.synchronizedList(new ArrayList<>());
        private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();
        private final List<Future<?>> workerFutures = Collections.synchronizedList(new ArrayList<>());

        public DownloadJob(String id, String movieName, String outputDir, int totalEpisodes) {
            this.id = id;
            this.movieName = movieName;
            this.outputDir = outputDir;
            this.totalEpisodes = totalEpisodes;
        }

        public String getId() { return id; }
        public String getMovieName() { return movieName; }
        public String getOutputDir() { return outputDir; }
        public int getTotalEpisodes() { return totalEpisodes; }
        public String getStatus() { return status; }
        public int getProgress() { return progress; }
        public int getCompletedEpisodes() { return completedEpisodes; }
        public int getFailedEpisodes() { return failedEpisodes; }
        public boolean isDone() { return done; }
        public boolean isCancelled() { return cancelled; }
        public List<String> getOutputFiles() { synchronized (outputFiles) { return new ArrayList<>(outputFiles); } }
        public List<String> getLogs() { synchronized (logs) { return new ArrayList<>(logs); } }

        void appendLog(String line) {
            synchronized (logs) {
                logs.add(line);
                if (logs.size() > 150) logs.remove(0);
            }
        }
    }

    public Path khoPhimRoot() {
        return Paths.get(props.getDataDir(), "kho_phim").toAbsolutePath().normalize();
    }

    public List<Map<String, String>> listAvailableSources() {
        List<Map<String, String>> list = new ArrayList<>();
        list.add(Map.of("id", "kkphim", "label", "🎬 KKPhim (Vietsub)", "group", "vn"));
        list.add(Map.of("id", "nguonc", "label", "🎞 NguonC (33K+)", "group", "vn"));
        list.add(Map.of("id", "ophim", "label", "🎥 OPhim HD", "group", "vn"));
        list.add(Map.of("id", "bilibili", "label", "📺 Bilibili", "group", "video"));
        list.add(Map.of("id", "douyin", "label", "🎵 Douyin Hợp Tập", "group", "video"));
        list.add(Map.of("id", "youtube", "label", "▶ YouTube", "group", "video"));
        list.add(Map.of("id", "acfun", "label", "🅰 AcFun", "group", "video"));
        list.add(Map.of("id", "hongguo", "label", "🍎 Hồng Quả (Ngắn Tập)", "group", "cn"));
        list.add(Map.of("id", "hongniu", "label", "🐂 Hồng Ngưu Ngắn Tập", "group", "cn"));
        list.add(Map.of("id", "baofeng", "label", "⚡ Bạo Phong (174K+)", "group", "cn"));
        list.add(Map.of("id", "subo", "label", "🚀 Tốc Bá Ngắn Tập", "group", "cn"));
        list.add(Map.of("id", "dramabox", "label", "📱 DramaBox", "group", "cn"));
        list.add(Map.of("id", "aimanga", "label", "🤖 AI Mạn Kịch", "group", "cn"));
        list.add(Map.of("id", "iqiyi", "label", "🟩 iQIYI", "group", "cn"));
        list.add(Map.of("id", "tencent", "label", "🐧 Tencent", "group", "cn"));
        list.add(Map.of("id", "youku", "label", "🔵 Youku", "group", "cn"));
        list.add(Map.of("id", "mangotv", "label", "🥭 MangoTV", "group", "cn"));
        list.add(Map.of("id", "sohu", "label", "🦊 Sohu", "group", "cn"));
        list.add(Map.of("id", "m1905", "label", "🎥 1905 Điện Ảnh", "group", "cn"));
        list.add(Map.of("id", "tudou", "label", "🥔 Tudou", "group", "cn"));
        list.add(Map.of("id", "pptv", "label", "📺 PPTV", "group", "cn"));
        list.add(Map.of("id", "wasu", "label", "✂ Wasu Review", "group", "cn"));
        list.add(Map.of("id", "letv", "label", "🎬 LeTV", "group", "cn"));
        list.add(Map.of("id", "lziapi", "label", "🌏 Kho TQ (260K+ M3U8)", "group", "cn"));
        list.add(Map.of("id", "url", "label", "🔗 Dán Link Trực Tiếp", "group", "url"));
        return list;
    }

    public List<Map<String, String>> listKkPhimCategories() throws Exception {
        JsonNode root = getJson("https://phimapi.com/the-loai");
        JsonNode items = root.path("data").path("items");
        if (!items.isArray()) items = root.path("items");
        List<Map<String, String>> list = new ArrayList<>();
        if (items.isArray()) {
            for (JsonNode n : items) {
                String slug = n.path("slug").asText("");
                String name = n.path("name").asText("");
                if (!slug.isEmpty() && !name.isEmpty()) {
                    list.add(Map.of("slug", slug, "name", name));
                }
            }
        }
        return list;
    }

    public Map<String, Object> browse(String source, String listType, String category,
                                      String keyword, int page) throws Exception {
        String src = source != null ? source.trim().toLowerCase(Locale.ROOT) : "kkphim";
        int safePage = Math.max(1, page);
        String kw = keyword != null ? keyword.trim() : "";

        if (kw.startsWith("http://") || kw.startsWith("https://")) {
            MovieDetail direct = inspectLinks(kw);
            MovieCard card = new MovieCard(
                    "url", kw, direct.name(), direct.originName(), direct.posterUrl(), direct.year(),
                    direct.episodeTotal() + " tập", "HD", kw
            );
            return Map.of("source", src, "page", 1, "totalPages", 1, "items", List.of(card), "directDetail", direct);
        }

        if ("hongguo".equals(src)) {
            return browseHongguo(listType, category, kw, safePage);
        }

        if (MACCMS_SOURCES.containsKey(src)) {
            MacCmsSourceSpec spec = MACCMS_SOURCES.get(src);
            return browseMacCms(src, spec, kw, safePage);
        }

        return switch (src) {
            case "ophim" -> browseKkPhim("ophim", listType, category, kw, safePage);
            case "nguonc" -> browseNguonC(kw, safePage);
            case "bilibili" -> browseBilibili(kw, safePage);
            case "douyin" -> browseDouyin(kw, safePage);
            case "youtube" -> browseYoutube(kw, safePage);
            case "acfun" -> browseAcFun(kw, safePage);
            default -> browseKkPhim("kkphim", listType, category, kw, safePage);
        };
    }

    private Map<String, Object> browseKkPhim(String displaySource, String listType, String category,
                                             String kw, int page) throws Exception {
        String url;
        boolean v1Wrapped;
        if (!kw.isEmpty()) {
            url = "https://phimapi.com/v1/api/tim-kiem?keyword="
                    + URLEncoder.encode(kw, StandardCharsets.UTF_8)
                    + "&page=" + page + "&limit=24";
            v1Wrapped = true;
        } else if (category != null && !category.isBlank()) {
            url = "https://phimapi.com/v1/api/the-loai/"
                    + URLEncoder.encode(category.trim(), StandardCharsets.UTF_8)
                    + "?page=" + page + "&limit=24";
            v1Wrapped = true;
        } else if (listType != null && Set.of("phim-bo", "phim-le", "hoat-hinh", "tv-shows").contains(listType)) {
            url = "https://phimapi.com/v1/api/danh-sach/" + listType + "?page=" + page + "&limit=24";
            v1Wrapped = true;
        } else {
            url = "https://phimapi.com/danh-sach/phim-moi-cap-nhat?page=" + page;
            v1Wrapped = false;
        }

        JsonNode root = getJson(url);
        JsonNode data = v1Wrapped ? root.path("data") : root;
        String cdn = data.path("APP_DOMAIN_CDN_IMAGE").asText("https://phimimg.com");
        if (cdn.isBlank()) cdn = "https://phimimg.com";
        if (cdn.endsWith("/")) cdn = cdn.substring(0, cdn.length() - 1);

        JsonNode itemsNode = data.path("items");
        List<MovieCard> items = new ArrayList<>();
        if (itemsNode.isArray()) {
            for (JsonNode n : itemsNode) {
                String slug = n.path("slug").asText("");
                if (slug.isEmpty()) continue;
                String poster = normalizeImgUrl(n.path("poster_url").asText(""), cdn);
                if (poster.isEmpty()) poster = normalizeImgUrl(n.path("thumb_url").asText(""), cdn);
                String epCur = n.path("episode_current").asText("");
                String qual = n.path("quality").asText("HD");
                String yr = n.has("year") && !n.path("year").isNull() ? n.path("year").asText("") : "";
                items.add(new MovieCard(
                        displaySource,
                        slug,
                        n.path("name").asText(slug),
                        n.path("origin_name").asText(""),
                        poster,
                        yr,
                        epCur.isEmpty() ? "Full" : epCur,
                        qual,
                        "https://phimapi.com/phim/" + slug
                ));
            }
        }
        JsonNode pag = v1Wrapped ? data.path("params").path("pagination") : root.path("pagination");
        int totalPages = Math.max(1, pag.path("totalPages").asInt(1));
        return Map.of("source", displaySource, "page", page, "totalPages", totalPages, "items", items);
    }

    private Map<String, Object> browseNguonC(String kw, int page) throws Exception {
        String url = !kw.isEmpty()
                ? NGUONC_API + "/films/search?keyword=" + URLEncoder.encode(kw, StandardCharsets.UTF_8) + "&page=" + page
                : NGUONC_API + "/films/phim-moi-cap-nhat?page=" + page;
        JsonNode root = getJson(url);
        JsonNode itemsNode = root.path("items");
        List<MovieCard> items = new ArrayList<>();
        if (itemsNode.isArray()) {
            for (JsonNode n : itemsNode) {
                String slug = n.path("slug").asText("");
                if (slug.isEmpty()) continue;
                String poster = n.path("poster_url").asText("");
                if (poster.isBlank()) poster = n.path("thumb_url").asText("");
                String epCur = n.path("current_episode").asText("");
                String qual = n.path("quality").asText("HD");
                String yr = n.path("year").asText("");
                items.add(new MovieCard(
                        "nguonc",
                        slug,
                        n.path("name").asText(slug),
                        n.path("original_name").asText(""),
                        poster,
                        yr,
                        epCur.isEmpty() ? "Full" : epCur,
                        qual,
                        NGUONC_API + "/film/" + slug
                ));
            }
        }
        int totalPages = Math.max(1, root.path("paginate").path("total_page").asInt(1));
        return Map.of("source", "nguonc", "page", page, "totalPages", totalPages, "items", items);
    }

    private Map<String, Object> browseMacCms(String source, MacCmsSourceSpec spec, String kw, int page) throws Exception {
        StringBuilder url = new StringBuilder(spec.apiBase()).append("?ac=detail&pg=").append(page);
        if (!kw.isEmpty()) {
            url.append("&wd=").append(URLEncoder.encode(kw, StandardCharsets.UTF_8));
        } else if (spec.defaultTypeId() != null && !spec.defaultTypeId().isBlank()) {
            url.append("&t=").append(spec.defaultTypeId());
        }
        JsonNode root = getJson(url.toString());
        String hostPrefix = apiToPrefix(spec.apiBase());
        JsonNode list = root.path("list");
        List<MovieCard> items = new ArrayList<>();
        if (list.isArray()) {
            for (JsonNode n : list) {
                String vodId = n.path("vod_id").asText("");
                if (vodId.isEmpty()) continue;
                String remarks = n.path("vod_remarks").asText("");
                String yr = n.path("vod_year").asText("");
                items.add(new MovieCard(
                        source,
                        hostPrefix + vodId,
                        n.path("vod_name").asText("Phim #" + vodId),
                        n.path("vod_sub").asText(n.path("type_name").asText("")),
                        n.path("vod_pic").asText(""),
                        yr,
                        remarks.isBlank() ? n.path("type_name").asText("Full") : remarks,
                        "M3U8",
                        spec.apiBase() + "?ac=detail&ids=" + vodId
                ));
            }
        }
        int totalPages = Math.max(1, root.path("pagecount").asInt(1));
        return Map.of("source", source, "page", page, "totalPages", totalPages, "items", items);
    }

    private Map<String, Object> browseAcFun(String kw, int page) throws Exception {
        List<MovieCard> items = new ArrayList<>();
        Map<String, String> headers = Map.of("Referer", ACFUN_ORIGIN);
        if (!kw.isEmpty()) {
            String url = ACFUN_ORIGIN + "rest/pc-direct/search/video?keyword="
                    + URLEncoder.encode(kw, StandardCharsets.UTF_8) + "&pCursor=" + page;
            JsonNode root = getJson(url, headers);
            JsonNode list = root.path("videoList");
            if (list.isArray()) {
                for (JsonNode n : list) {
                    String acId = n.path("contentId").asText(n.path("dougaId").asText(""));
                    if (acId.isEmpty()) continue;
                    String videoUrl = ACFUN_ORIGIN + "v/ac" + acId;
                    String title = n.path("title").asText("").replaceAll("<[^>]+>", "");
                    long dur = n.path("playDuration").asLong(0);
                    String durStr = dur > 0 ? formatDuration(dur > 86_400 ? dur / 1000 : dur) : "AcFun";
                    items.add(new MovieCard(
                            "acfun",
                            videoUrl,
                            title.isBlank() ? ("ac" + acId) : title,
                            n.path("userName").asText(""),
                            n.path("coverUrl").asText(""),
                            "",
                            durStr,
                            "1080p",
                            videoUrl
                    ));
                }
            }
            return Map.of("source", "acfun", "page", page, "totalPages", 10, "items", items);
        }

        String url = ACFUN_ORIGIN + "rest/pc-direct/rank/channel?channelId=&subChannelId=&rankLimit=24&rankPeriod=DAY";
        JsonNode root = getJson(url, headers);
        JsonNode list = root.path("rankList");
        if (list.isArray()) {
            for (JsonNode n : list) {
                String acId = n.path("dougaId").asText(n.path("contentId").asText(""));
                if (acId.isEmpty()) continue;
                String videoUrl = ACFUN_ORIGIN + "v/ac" + acId;
                long durMs = n.path("durationMillis").asLong(0);
                String durStr = durMs > 0 ? formatDuration(durMs / 1000) : n.path("channelName").asText("AcFun");
                items.add(new MovieCard(
                        "acfun",
                        videoUrl,
                        n.path("title").asText("ac" + acId),
                        n.path("userName").asText(""),
                        n.path("coverUrl").asText(""),
                        "",
                        durStr,
                        "1080p",
                        videoUrl
                ));
            }
        }
        return Map.of("source", "acfun", "page", 1, "totalPages", 1, "items", items);
    }

    private Map<String, Object> browseBilibili(String kw, int page) throws Exception {
        if (!kw.isEmpty()) {
            return searchBilibiliApi("bilibili", kw, page);
        }
        String url = "https://api.bilibili.com/x/web-interface/popular?ps=24&pn=" + page;
        JsonNode root = getJson(url, Map.of("Referer", "https://www.bilibili.com/", "Cookie", "buvid3=0"));
        JsonNode list = root.path("data").path("list");
        List<MovieCard> items = parseBilibiliList(list, "bilibili", false);
        return Map.of("source", "bilibili", "page", page, "totalPages", 10, "items", items);
    }

    private Map<String, Object> browseDouyin(String kw, int page) throws Exception {
        String q = kw.isEmpty() ? "抖音短剧 影视解说 合集" : ("抖音 " + kw);
        try {
            Map<String, Object> res = searchBilibiliApi("douyin", q, page);
            @SuppressWarnings("unchecked")
            List<MovieCard> list = (List<MovieCard>) res.get("items");
            if (list != null && !list.isEmpty()) return res;
        } catch (Exception ignored) {}
        String url = "https://api.bilibili.com/x/web-interface/ranking/v2?rid=181&type=all";
        JsonNode root = getJson(url, Map.of("Referer", "https://www.bilibili.com/", "Cookie", "buvid3=0"));
        List<MovieCard> items = parseBilibiliList(root.path("data").path("list"), "douyin", false);
        return Map.of("source", "douyin", "page", 1, "totalPages", 1, "items", items);
    }

    private Map<String, Object> searchBilibiliApi(String displaySource, String kw, int page) throws Exception {
        String url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword="
                + URLEncoder.encode(kw, StandardCharsets.UTF_8) + "&page=" + page;
        JsonNode root = getJson(url, Map.of("Referer", "https://www.bilibili.com/", "Cookie", "buvid3=0"));
        JsonNode resArr = root.path("data").path("result");
        List<MovieCard> items = parseBilibiliList(resArr, displaySource, true);
        int totalPages = Math.max(1, Math.min(20, root.path("data").path("numPages").asInt(1)));
        return Map.of("source", displaySource, "page", page, "totalPages", totalPages, "items", items);
    }

    private List<MovieCard> parseBilibiliList(JsonNode list, String displaySource, boolean isSearchResult) {
        List<MovieCard> items = new ArrayList<>();
        if (!list.isArray()) return items;
        for (JsonNode n : list) {
            String bvid = n.path("bvid").asText("");
            if (bvid.isEmpty()) continue;
            String pic = n.path("pic").asText("");
            if (pic.startsWith("//")) pic = "https:" + pic;
            String title = n.path("title").asText(bvid).replaceAll("<[^>]+>", "").trim();
            String author = isSearchResult ? n.path("author").asText("") : n.path("owner").path("name").asText("");
            String durStr;
            if (isSearchResult) {
                durStr = n.path("duration").asText("Video");
            } else {
                long dur = n.path("duration").asLong(0);
                durStr = dur > 0 ? formatDuration(dur) : "Video";
            }
            String videoUrl = "https://www.bilibili.com/video/" + bvid;
            items.add(new MovieCard(displaySource, videoUrl, title, author, pic, "", durStr, "1080p", videoUrl));
        }
        return items;
    }

    private Map<String, Object> browseYoutube(String kw, int page) throws Exception {
        String query = kw.isEmpty() ? "phim trung quoc thuyet minh" : kw;
        return ytDlpSearch("youtube", "ytsearch18:" + query);
    }

    private Map<String, Object> ytDlpSearch(String source, String searchExpr) throws Exception {
        Path ytDlp = resolveYtDlp();
        List<String> cmd = List.of(
                ytDlp.toString(), "--flat-playlist", "--dump-single-json", "--no-warnings", searchExpr
        );
        String out = runCommandCapture(cmd, 30);
        JsonNode root = mapper.readTree(out);
        JsonNode entries = root.path("entries");
        List<MovieCard> items = new ArrayList<>();
        if (entries.isArray()) {
            for (JsonNode e : entries) {
                String id = e.path("id").asText("");
                String url = e.path("url").asText("");
                if (url.isEmpty() && !id.isEmpty() && "youtube".equals(source)) {
                    url = "https://www.youtube.com/watch?v=" + id;
                } else if (url.isEmpty() && !id.isEmpty() && ("bilibili".equals(source) || "douyin".equals(source))) {
                    url = "https://www.bilibili.com/video/" + id;
                }
                if (url.isEmpty()) continue;
                String thumb = e.path("thumbnail").asText("");
                if (thumb.isEmpty() && e.path("thumbnails").isArray() && !e.path("thumbnails").isEmpty()) {
                    thumb = e.path("thumbnails").get(0).path("url").asText("");
                }
                if (thumb.isEmpty() && "youtube".equals(source) && !id.isEmpty()) {
                    thumb = "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg";
                }
                long dur = Math.round(e.path("duration").asDouble(0));
                items.add(new MovieCard(
                        source,
                        url,
                        e.path("title").asText(id),
                        e.path("channel").asText(e.path("uploader").asText("")),
                        thumb,
                        "",
                        dur > 0 ? formatDuration(dur) : "Video",
                        "HD",
                        url
                ));
            }
        }
        return Map.of("source", source, "page", 1, "totalPages", 1, "items", items);
    }

    public MovieDetail getDetail(String source, String idOrUrl) throws Exception {
        String src = source != null ? source.trim().toLowerCase(Locale.ROOT) : "kkphim";
        String target = idOrUrl != null ? idOrUrl.trim() : "";
        if (target.isEmpty()) {
            throw new IllegalArgumentException("Thiếu mã phim hoặc đường dẫn.");
        }
        if ("url".equals(src) || target.startsWith("http://") || target.startsWith("https://")) {
            return inspectLinks(target);
        }
        if (target.startsWith("hg:") || target.startsWith("ohg:")) {
            return getHongguoDetail(target);
        }
        for (Map.Entry<String, String> e : PREFIX_TO_API.entrySet()) {
            if (target.startsWith(e.getKey())) {
                return getMacCmsDetail(src, e.getValue(), target.substring(e.getKey().length()));
            }
        }
        if ("hongguo".equals(src)) {
            return getHongguoDetail(target);
        }
        if (MACCMS_SOURCES.containsKey(src)) {
            return getMacCmsDetail(src, MACCMS_SOURCES.get(src).apiBase(), target);
        }
        if ("nguonc".equals(src)) {
            return getNguonCDetail(target);
        }
        return getKkPhimDetail(src, target);
    }

    private MovieDetail getKkPhimDetail(String displaySource, String slug) throws Exception {
        String cleanSlug = slug.replaceAll("^/+", "");
        if (cleanSlug.contains("/phim/")) {
            cleanSlug = cleanSlug.substring(cleanSlug.lastIndexOf("/phim/") + 6);
        }
        JsonNode root = getJson("https://phimapi.com/phim/" + URLEncoder.encode(cleanSlug, StandardCharsets.UTF_8));
        if (!root.path("status").asBoolean(false) && root.path("movie").isMissingNode()) {
            throw new NoSuchElementException("Không tìm thấy phim trên KKPhim: " + cleanSlug);
        }
        JsonNode mv = root.path("movie");
        String name = mv.path("name").asText(cleanSlug);
        String originName = mv.path("origin_name").asText("");
        String poster = normalizeImgUrl(mv.path("poster_url").asText(""), "https://phimimg.com");
        if (poster.isEmpty()) poster = normalizeImgUrl(mv.path("thumb_url").asText(""), "https://phimimg.com");
        String year = mv.path("year").asText("");
        String epCur = mv.path("episode_current").asText("");
        String epTot = mv.path("episode_total").asText("");
        String desc = mv.path("content").asText("").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();

        Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(name));
        List<ServerGroup> servers = new ArrayList<>();
        JsonNode epsArr = root.path("episodes");
        if (epsArr.isArray()) {
            for (JsonNode srv : epsArr) {
                String srvName = srv.path("server_name").asText("Server #1");
                List<EpisodeItem> epList = new ArrayList<>();
                JsonNode dataArr = srv.path("server_data");
                if (dataArr.isArray()) {
                    int idx = 1;
                    for (JsonNode ep : dataArr) {
                        String epName = ep.path("name").asText("Tập " + idx);
                        String epSlug = ep.path("slug").asText("tap-" + idx);
                        String m3u8 = ep.path("link_m3u8").asText("");
                        String embed = ep.path("link_embed").asText("");
                        String chosen = !m3u8.isBlank() ? m3u8 : embed;
                        String type = !m3u8.isBlank() ? "m3u8" : "ytdlp";
                        boolean exists = isEpisodeDownloaded(movieFolder, epName, idx);
                        epList.add(new EpisodeItem(idx, epName, epSlug, chosen, embed, type, 0, exists));
                        idx++;
                    }
                }
                if (!epList.isEmpty()) {
                    servers.add(new ServerGroup(srvName, epList));
                }
            }
        }
        String srcOut = ("ophim".equals(displaySource)) ? "ophim" : "kkphim";
        return new MovieDetail(
                srcOut, cleanSlug, name, originName, poster, year, epCur, epTot, desc,
                "https://kkphim.vip/phim/" + cleanSlug, servers
        );
    }

    private MovieDetail getNguonCDetail(String slug) throws Exception {
        String cleanSlug = slug.replaceAll("^/+", "");
        JsonNode root = getJson(NGUONC_API + "/film/" + URLEncoder.encode(cleanSlug, StandardCharsets.UTF_8));
        JsonNode mv = root.path("movie");
        if (mv.isMissingNode() || mv.isNull()) {
            throw new NoSuchElementException("Không tìm thấy phim trên NguonC: " + cleanSlug);
        }
        String name = mv.path("name").asText(cleanSlug);
        String originName = mv.path("original_name").asText("");
        String poster = mv.path("poster_url").asText("");
        if (poster.isBlank()) poster = mv.path("thumb_url").asText("");
        String year = mv.path("year").asText("");
        String epCur = mv.path("current_episode").asText("");
        String epTot = mv.path("total_episodes").asText("");
        String desc = mv.path("description").asText("").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();

        Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(name));
        List<ServerGroup> servers = new ArrayList<>();

        // Try direct M3U8 mirror from KKPhim by slug first (for instant FFmpeg download)
        try {
            MovieDetail kkMirror = getKkPhimDetail("kkphim", cleanSlug);
            for (ServerGroup sg : kkMirror.servers()) {
                if (sg.episodes().stream().anyMatch(e -> "m3u8".equals(e.type()))) {
                    servers.add(new ServerGroup("M3U8 Mirror · " + sg.serverName(), sg.episodes()));
                }
            }
        } catch (Exception ignored) {}

        JsonNode epsArr = mv.path("episodes");
        if (epsArr.isArray()) {
            for (JsonNode srv : epsArr) {
                String srvName = srv.path("server_name").asText("NguonC #1");
                List<EpisodeItem> epList = new ArrayList<>();
                JsonNode itemsArr = srv.path("items");
                if (itemsArr.isArray()) {
                    int idx = 1;
                    for (JsonNode ep : itemsArr) {
                        String epName = ep.path("name").asText("Tập " + idx);
                        String epSlug = ep.path("slug").asText("tap-" + idx);
                        String m3u8 = ep.path("m3u8").asText("");
                        String embed = ep.path("embed").asText("");
                        String chosen = !m3u8.isBlank() ? m3u8 : embed;
                        String type = !m3u8.isBlank() ? "m3u8" : "ytdlp";
                        boolean exists = isEpisodeDownloaded(movieFolder, epName, idx);
                        epList.add(new EpisodeItem(idx, epName, epSlug, chosen, embed, type, 0, exists));
                        idx++;
                    }
                }
                if (!epList.isEmpty()) {
                    servers.add(new ServerGroup(srvName, epList));
                }
            }
        }
        return new MovieDetail(
                "nguonc", cleanSlug, name, originName, poster, year, epCur, epTot, desc,
                "https://phim.nguonc.com/phim/" + cleanSlug, servers
        );
    }

    private MovieDetail getMacCmsDetail(String displaySource, String apiBase, String rawVodId) throws Exception {
        String vodId = rawVodId.replaceFirst("^(lz|ff|hn|bf|sb):", "");
        JsonNode root = getJson(apiBase + "?ac=detail&ids=" + URLEncoder.encode(vodId, StandardCharsets.UTF_8));
        JsonNode list = root.path("list");
        if (!list.isArray() || list.isEmpty()) {
            throw new NoSuchElementException("Không tìm thấy phim MacCMS #" + vodId);
        }
        JsonNode mv = list.get(0);
        String name = mv.path("vod_name").asText("Phim #" + vodId);
        String originName = mv.path("vod_sub").asText(mv.path("type_name").asText(""));
        String poster = mv.path("vod_pic").asText("");
        String year = mv.path("vod_year").asText("");
        String remarks = mv.path("vod_remarks").asText("");
        String epTot = mv.path("vod_total").asText("");
        String desc = mv.path("vod_content").asText("").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();

        Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(name));
        String[] playFroms = mv.path("vod_play_from").asText("").split("\\$\\$\\$", -1);
        String[] playUrls = mv.path("vod_play_url").asText("").split("\\$\\$\\$", -1);
        List<ServerGroup> m3u8Servers = new ArrayList<>();
        List<ServerGroup> otherServers = new ArrayList<>();

        for (int s = 0; s < playUrls.length; s++) {
            String srvLabel = (s < playFroms.length && !playFroms[s].isBlank()) ? playFroms[s].trim() : ("Server #" + (s + 1));
            String[] rawEps = playUrls[s].split("#");
            List<EpisodeItem> epList = new ArrayList<>();
            int idx = 1;
            for (String rawEp : rawEps) {
                String trimmed = rawEp.trim();
                if (trimmed.isEmpty()) continue;
                int dollar = trimmed.indexOf('$');
                String epName = dollar > 0 ? trimmed.substring(0, dollar).trim() : ("Tập " + idx);
                String epUrl = dollar >= 0 ? trimmed.substring(dollar + 1).trim() : trimmed;
                if (!epUrl.startsWith("http")) continue;
                boolean isDirect = isDirectStreamUrl(epUrl);
                String type = epUrl.toLowerCase(Locale.ROOT).contains(".m3u8") ? "m3u8" : (isDirect ? "mp4" : "ytdlp");
                boolean exists = isEpisodeDownloaded(movieFolder, epName, idx);
                epList.add(new EpisodeItem(idx, epName, "tap-" + idx, epUrl, isDirect ? "" : epUrl, type, 0, exists));
                idx++;
            }
            if (!epList.isEmpty()) {
                boolean hasM3u8 = epList.stream().anyMatch(e -> "m3u8".equals(e.type()));
                ServerGroup sg = new ServerGroup(srvLabel, epList);
                if (hasM3u8) m3u8Servers.add(sg);
                else otherServers.add(sg);
            }
        }
        List<ServerGroup> servers = new ArrayList<>();
        servers.addAll(m3u8Servers);
        servers.addAll(otherServers);

        if (epTot.isBlank() || "0".equals(epTot)) {
            epTot = servers.isEmpty() ? "" : String.valueOf(servers.get(0).episodes().size());
        }
        String srcOut = displaySource != null && !displaySource.isBlank() ? displaySource : "lziapi";
        return new MovieDetail(
                srcOut, apiToPrefix(apiBase) + vodId,
                name, originName, poster, year, remarks, epTot, desc,
                apiBase + "?ac=detail&ids=" + vodId, servers
        );
    }

    public MovieDetail inspectLinks(String rawInput) throws Exception {
        List<String> urls = Arrays.stream(rawInput.split("\\R+"))
                .map(String::trim)
                .filter(s -> s.startsWith("http://") || s.startsWith("https://"))
                .toList();
        if (urls.isEmpty()) {
            throw new IllegalArgumentException("Hãy dán ít nhất 1 đường dẫn http/https hợp lệ.");
        }

        // Direct .m3u8 / .mp4 links (1 or multiple lines)
        boolean allDirect = urls.stream().allMatch(MovieRepoService::isDirectStreamUrl);
        if (allDirect) {
            String title = "Video Trực Tiếp (" + urls.size() + " tập)";
            Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(title));
            List<EpisodeItem> eps = new ArrayList<>();
            for (int i = 0; i < urls.size(); i++) {
                String u = urls.get(i);
                String epName = "Tập " + String.format(Locale.ROOT, "%02d", i + 1);
                String type = u.toLowerCase(Locale.ROOT).contains(".m3u8") ? "m3u8" : "mp4";
                eps.add(new EpisodeItem(i + 1, epName, "tap-" + (i + 1), u, "", type, 0,
                        isEpisodeDownloaded(movieFolder, epName, i + 1)));
            }
            return new MovieDetail("url", urls.get(0), title, "", "", "",
                    urls.size() + " link", String.valueOf(urls.size()),
                    "Danh sách luồng M3U8/MP4 trực tiếp", urls.get(0),
                    List.of(new ServerGroup("Link Trực Tiếp", eps)));
        }

        // Single platform URL via yt-dlp --flat-playlist, with official Hongguo & Webpage Title -> M3U8 fallback
        if (urls.size() == 1) {
            String singleUrl = urls.get(0);
            if (isHongguoSeriesUrl(singleUrl)) {
                return getHongguoDetail(singleUrl);
            }
            try {
                Path ytDlp = resolveYtDlp();
                String json = runCommandCapture(List.of(
                        ytDlp.toString(), "--flat-playlist", "--dump-single-json", "--no-warnings", singleUrl
                ), 45);
                JsonNode root = mapper.readTree(json);
                String title = root.path("title").asText("Video Đa Nền Tảng");
                String thumb = root.path("thumbnail").asText("");
                if (thumb.isEmpty() && root.path("thumbnails").isArray() && !root.path("thumbnails").isEmpty()) {
                    thumb = root.path("thumbnails").get(0).path("url").asText("");
                }
                Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(title));
                List<EpisodeItem> eps = new ArrayList<>();
                JsonNode entries = root.path("entries");
                if (entries.isArray() && !entries.isEmpty()) {
                    int idx = 1;
                    for (JsonNode e : entries) {
                        String epTitle = e.path("title").asText("Tập " + idx);
                        String epUrl = e.path("webpage_url").asText(e.path("url").asText(""));
                        if (epUrl.isEmpty() && !e.path("id").asText("").isEmpty() && singleUrl.contains("youtube")) {
                            epUrl = "https://www.youtube.com/watch?v=" + e.path("id").asText("");
                        } else if (epUrl.isEmpty() && singleUrl.contains("bilibili")) {
                            epUrl = singleUrl + (singleUrl.contains("?") ? "&p=" : "?p=") + idx;
                        }
                        if (epUrl.isEmpty()) continue;
                        long dur = Math.round(e.path("duration").asDouble(0));
                        eps.add(new EpisodeItem(idx, epTitle, "tap-" + idx, epUrl, "", "ytdlp", dur,
                                isEpisodeDownloaded(movieFolder, epTitle, idx)));
                        idx++;
                    }
                } else {
                    String epUrl = root.path("webpage_url").asText(singleUrl);
                    long dur = Math.round(root.path("duration").asDouble(0));
                    eps.add(new EpisodeItem(1, title, "tap-1", epUrl, "", "ytdlp", dur,
                            isEpisodeDownloaded(movieFolder, title, 1)));
                }
                return new MovieDetail(
                        "url", singleUrl, title, root.path("uploader").asText(""), thumb, "",
                        eps.size() + " tập/video", String.valueOf(eps.size()),
                        root.path("description").asText(""), singleUrl,
                        List.of(new ServerGroup("Nguồn Link Đa Nền Tảng (yt-dlp)", eps))
                );
            } catch (Exception ytEx) {
                return fallbackResolveWebMovieUrl(singleUrl, ytEx);
            }
        }

        // Multiple pasted platform URLs
        String title = "Danh Sách Link (" + urls.size() + " video)";
        Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(title));
        List<EpisodeItem> eps = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            String epName = "Video " + String.format(Locale.ROOT, "%02d", i + 1);
            String type = isDirectStreamUrl(u) ? (u.toLowerCase(Locale.ROOT).contains(".m3u8") ? "m3u8" : "mp4") : "ytdlp";
            eps.add(new EpisodeItem(i + 1, epName, "video-" + (i + 1), u, "", type, 0,
                    isEpisodeDownloaded(movieFolder, epName, i + 1)));
        }
        return new MovieDetail("url", urls.get(0), title, "", "", "",
                urls.size() + " video", String.valueOf(urls.size()),
                "Tải hàng loạt nhiều link dán trực tiếp", urls.get(0),
                List.of(new ServerGroup("Danh Sách Link", eps)));
    }

    private MovieDetail fallbackResolveWebMovieUrl(String singleUrl, Exception ytEx) throws Exception {
        String html = "";
        try {
            html = getText(singleUrl, Map.of());
        } catch (Exception ignored) {}

        String extractedTitle = extractTitleFromWebHtml(html, singleUrl);
        if (extractedTitle.isBlank()) {
            throw ytEx;
        }

        MovieDetail mirror = findAnyMirrorMatchByTitle(extractedTitle);
        if (mirror != null) return mirror;

        String host = "";
        try { host = URI.create(singleUrl).getHost(); } catch (Exception ignored) {}
        throw new IllegalArgumentException(
                "Đã đọc tên phim «" + extractedTitle + "» từ trang web"
                        + (host != null && !host.isBlank() ? " (" + host + ")" : "")
                        + ", nhưng kho M3U8 chưa có bản mirror của bộ này và yt-dlp chưa hỗ trợ tải trực tiếp từ trang này. "
                        + "Hãy thử tìm theo tên ngắn hơn trong tab 🍎 Hồng Quả hoặc 🌏 Kho TQ.");
    }

    private static boolean isHongguoSeriesUrl(String url) {
        return url != null && Pattern.compile("hongguoduanju\\.com/(?:player/\\d+|detail\\b)", Pattern.CASE_INSENSITIVE).matcher(url).find();
    }

    public static String parseHongguoSeriesId(String input) {
        if (input == null) return "";
        String s = input.trim();
        if (s.startsWith("ohg:")) s = s.substring(4).trim();
        else if (s.startsWith("hg:")) s = s.substring(3).trim();
        if (s.matches("^\\d{10,}$")) return s;
        Matcher m = Pattern.compile("[?&]series_id=(\\d{10,})", Pattern.CASE_INSENSITIVE).matcher(s);
        if (m.find()) return m.group(1);
        Matcher m2 = Pattern.compile("/(?:player|detail)/(\\d{10,})", Pattern.CASE_INSENSITIVE).matcher(s);
        return m2.find() ? m2.group(1) : "";
    }

    public List<Map<String, String>> listHongguoCategories() {
        try {
            List<SeriesModels.CategoryTab> tabs = hongguoClient.categories("1");
            List<Map<String, String>> out = new ArrayList<>();
            for (SeriesModels.CategoryTab t : tabs) {
                if (t.categoryId() == null || t.categoryId().isBlank()) continue;
                String label = t.name() != null ? t.name() : t.categoryId();
                if (t.group() != null && !t.group().isBlank()) {
                    label += " (" + t.group() + ")";
                }
                out.add(Map.of("slug", t.categoryId(), "name", label));
            }
            return out;
        } catch (Exception e) {
            appLog.warn("MovieRepo", "Lấy danh mục Hồng Quả App thất bại: " + e.getMessage());
            return List.of();
        }
    }

    private MovieCard toHongguoMovieCard(SeriesModels.Series s) {
        String score = (s.score() != null && !s.score().isBlank())
                ? "★ " + s.score()
                : (s.category() != null && !s.category().isBlank() ? s.category() : "Hồng Quả");
        String epLabel = s.episodeCount() > 0 ? (s.episodeCount() + " tập") : (s.status() != null ? s.status() : "Hồng Quả");
        String quality = (s.hotValue() != null && !s.hotValue().isBlank()) ? ("🔥 " + s.hotValue()) : "App/CENC";
        return new MovieCard(
                "hongguo", "ohg:" + s.id(),
                s.title() != null ? s.title() : s.id(),
                score,
                s.coverUrl() != null ? s.coverUrl() : "",
                s.contentType() != null ? s.contentType() : "",
                epLabel,
                quality,
                "ohg:" + s.id()
        );
    }

    private Map<String, Object> browseHongguo(String listType, String category, String kw, int page) throws Exception {
        String cat = category != null ? category.trim() : "";
        String lt = listType != null ? listType.trim().toLowerCase(Locale.ROOT) : "ohg:discover";

        if (!kw.isEmpty()) {
            try {
                String cursorKey = "search|" + kw + "|" + page;
                String cursor = page <= 1 ? "" : hongguoCursors.getOrDefault(cursorKey, String.valueOf((page - 1) * 20));
                Page<SeriesModels.Series> res = hongguoClient.search(kw, "", cursor);
                if (res != null && res.items() != null && !res.items().isEmpty()) {
                    if (res.cursor() != null && !res.cursor().isBlank()) {
                        hongguoCursors.put("search|" + kw + "|" + (page + 1), res.cursor());
                    }
                    List<MovieCard> items = res.items().stream().map(this::toHongguoMovieCard).toList();
                    int totalPages = res.hasMore() ? Math.max(page + 1, 2) : page;
                    return Map.of("source", "hongguo", "page", page, "totalPages", totalPages, "items", items);
                }
            } catch (Exception e) {
                appLog.warn("MovieRepo", "Tìm Hồng Quả App fallback web: " + e.getMessage());
            }
            try {
                String url = HONGGUO_BASE + "/api/search/result?aid=8662&query="
                        + URLEncoder.encode(kw.length() > 80 ? kw.substring(0, 80) : kw, StandardCharsets.UTF_8)
                        + "&page=" + page;
                JsonNode root = getJson(url, HONGGUO_HEADERS);
                JsonNode searchList = root.path("searchList");
                List<MovieCard> items = new ArrayList<>();
                if (searchList.isArray()) {
                    for (JsonNode row : searchList) {
                        JsonNode vd = row.path("video_data");
                        String sid = vd.path("series_id").asText("");
                        if (sid.isEmpty()) continue;
                        String title = vd.path("series_title").asText(vd.path("series_name").asText(row.path("name").asText("")));
                        String cover = vd.path("series_cover").asText("").replace("\\/", "/");
                        int epCnt = vd.path("episode_cnt").asInt(0);
                        String right = vd.path("episode_right_text").asText("");
                        String epLabel = !right.isBlank() ? right : (epCnt > 0 ? (epCnt + " tập") : "Hồng Quả");
                        String score = vd.path("rating").asText("");
                        items.add(new MovieCard("hongguo", "hg:" + sid, title, score.isBlank() ? "Hồng Quả" : ("★ " + score),
                                cover, "", epLabel, "Web/M3U8", HONGGUO_BASE + "/player/" + sid));
                    }
                }
                if (!items.isEmpty()) {
                    int totalPages = Math.max(1, root.path("totalPages").asInt(1));
                    return Map.of("source", "hongguo", "page", page, "totalPages", totalPages, "items", items);
                }
            } catch (Exception ignored) {}
            return browseMacCms("hongguo", MACCMS_SOURCES.get("hongguo"), kw, page);
        }

        if (!cat.isEmpty() && !lt.startsWith("mirror:") && !lt.startsWith("cat:") && !lt.startsWith("rank:")) {
            String cursorKey = "cat|" + cat + "|" + page;
            String cursor = page <= 1 ? "" : hongguoCursors.getOrDefault(cursorKey, String.valueOf((page - 1) * 20));
            Page<SeriesModels.Series> res = hongguoClient.categoryLanding(cat, cursor);
            if (res.cursor() != null && !res.cursor().isBlank()) {
                hongguoCursors.put("cat|" + cat + "|" + (page + 1), res.cursor());
            }
            List<MovieCard> items = res.items().stream().map(this::toHongguoMovieCard).toList();
            int totalPages = res.hasMore() ? Math.max(page + 1, 2) : page;
            return Map.of("source", "hongguo", "page", page, "totalPages", totalPages, "items", items);
        }

        if (lt.startsWith("ohg:")) {
            String cursorKey = lt + "|" + page;
            String cursor = page <= 1 ? "" : hongguoCursors.getOrDefault(cursorKey, "");
            Page<SeriesModels.Series> seriesPage;
            if ("ohg:rank".equals(lt)) {
                String rCursor = cursor.isEmpty() && page > 1 ? String.valueOf((page - 1) * 20) : cursor;
                Page<SeriesModels.RankItem> rk = hongguoClient.shortRank("all", rCursor);
                List<SeriesModels.Series> sl = rk.items().stream().map(SeriesModels.RankItem::series).filter(Objects::nonNull).toList();
                seriesPage = new Page<>(sl, rk.cursor(), rk.hasMore());
            } else if ("ohg:rankgroup".equals(lt)) {
                Page<SeriesModels.RankItem> rk = hongguoClient.rankRows("", (page - 1) * 20);
                List<SeriesModels.Series> sl = rk.items().stream().map(SeriesModels.RankItem::series).filter(Objects::nonNull).toList();
                seriesPage = new Page<>(sl, rk.cursor(), rk.hasMore());
            } else if ("ohg:new".equals(lt)) {
                String nCursor = cursor.isEmpty() && page > 1 ? String.valueOf((page - 1) * 20) : cursor;
                seriesPage = hongguoClient.newReleases("", nCursor);
            } else if (lt.startsWith("ohg:filter:")) {
                String genre = lt.substring("ohg:filter:".length());
                String fCursor = cursor.isEmpty() && page > 1 ? String.valueOf((page - 1) * 18) : cursor;
                seriesPage = hongguoClient.shortFilter(Map.of("genre", genre, "cursor", fCursor));
            } else {
                String channel = switch (lt) {
                    case "ohg:discover:short" -> "live";
                    case "ohg:discover:comic" -> "motion";
                    case "ohg:discover:film" -> "电影";
                    case "ohg:discover:classic" -> "经典";
                    default -> "recommend";
                };
                seriesPage = hongguoClient.discover(channel, cursor);
                if ("recommend".equals(channel) && page <= 1 && (seriesPage == null || seriesPage.items() == null || seriesPage.items().isEmpty())) {
                    seriesPage = hongguoClient.discover("live", "");
                }
            }
            if (seriesPage.cursor() != null && !seriesPage.cursor().isBlank()) {
                hongguoCursors.put(lt + "|" + (page + 1), seriesPage.cursor());
            }
            List<MovieCard> items = seriesPage.items().stream().map(this::toHongguoMovieCard).toList();
            int totalPages = seriesPage.hasMore() ? Math.max(page + 1, 2) : page;
            return Map.of("source", "hongguo", "page", page, "totalPages", totalPages, "items", items);
        }

        if (lt.startsWith("mirror:")) {
            MacCmsSourceSpec spec = switch (lt) {
                case "mirror:aimanga" -> MACCMS_SOURCES.get("aimanga");
                case "mirror:baofeng" -> MACCMS_SOURCES.get("baofeng");
                default -> MACCMS_SOURCES.get("hongguo");
            };
            return browseMacCms("hongguo", spec, "", page);
        }

        boolean isRank = lt.startsWith("rank:");
        String slug;
        if (lt.startsWith("cat:") || lt.startsWith("rank:")) {
            slug = lt.substring(lt.indexOf(':') + 1);
        } else {
            slug = "real-drama";
        }
        String pageUrl = HONGGUO_BASE + (isRank ? "/rank/" : "/category/") + slug + (page > 1 ? ("?page=" + page) : "");
        String html = getText(pageUrl, HONGGUO_HEADERS);
        String arrKey = isRank ? "rankList" : "recommendList";
        String arrJson = extractJsonArrayAfterKey(html, arrKey);
        List<MovieCard> items = new ArrayList<>();
        if (arrJson != null) {
            JsonNode arr = mapper.readTree(arrJson);
            if (arr.isArray()) {
                for (JsonNode it : arr) {
                    String sid = isRank
                            ? it.path("seriesId").asText(it.path("id").asText(""))
                            : it.path("series_id").asText("");
                    if (sid.isEmpty()) continue;
                    String title = isRank ? it.path("title").asText("") : it.path("series_name").asText("");
                    String cover = (isRank ? it.path("cover").asText("") : it.path("series_cover").asText("")).replace("\\/", "/");
                    String epLabel;
                    if (isRank) {
                        int r = it.path("rank").asInt(0);
                        String heat = it.path("heatText").asText("");
                        int epN = it.path("episodeVids").isArray() ? it.path("episodeVids").size() : 0;
                        epLabel = (r > 0 ? ("#" + r + " ") : "") + (!heat.isBlank() ? heat : (epN > 0 ? (epN + " tập") : "Hot"));
                    } else {
                        String rt = it.path("episode_right_text").asText("");
                        int ec = it.path("episode_cnt").asInt(0);
                        epLabel = !rt.isBlank() ? rt : (ec > 0 ? (ec + " tập") : "Hồng Quả");
                    }
                    String rating = isRank ? "" : it.path("rating").asText("");
                    items.add(new MovieCard("hongguo", "hg:" + sid, title, rating.isBlank() ? "Hồng Quả" : ("★ " + rating),
                            cover, "", epLabel, "Web/M3U8", HONGGUO_BASE + "/player/" + sid));
                }
            }
        }
        int totalPages = 1;
        Matcher tpM = Pattern.compile("\"totalPages\"\\s*:\\s*(\\d+)").matcher(html);
        if (tpM.find()) {
            try { totalPages = Math.max(1, Integer.parseInt(tpM.group(1))); } catch (Exception ignored) {}
        }
        return Map.of("source", "hongguo", "page", page, "totalPages", totalPages, "items", items);
    }

    private MovieDetail getHongguoDetail(String rawIdOrUrl) throws Exception {
        String seriesId = parseHongguoSeriesId(rawIdOrUrl);
        if (seriesId.isEmpty()) {
            throw new IllegalArgumentException("Không nhận diện được series_id Hồng Quả: " + rawIdOrUrl);
        }

        // Prefer OpenHongguo App API (full episode list + CENC decryptable MP4 stream)
        try {
            SeriesModels.Series s = hongguoClient.getSeries(seriesId);
            Page<SeriesModels.Episode> epPage = hongguoClient.listEpisodes(seriesId, "");
            if (s != null && epPage != null && epPage.items() != null && !epPage.items().isEmpty()) {
                String seriesTitle = (s.title() != null && !s.title().isBlank()) ? s.title() : ("Hongguo " + seriesId);
                CompletableFuture<MovieDetail> mirrorFut = CompletableFuture.supplyAsync(
                        () -> findAnyMirrorMatchByTitle(seriesTitle), jobManagerExecutor);

                Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(seriesTitle));
                List<EpisodeItem> appEps = new ArrayList<>();
                for (SeriesModels.Episode ep : epPage.items()) {
                    int idx = ep.index() > 0 ? ep.index() : (appEps.size() + 1);
                    String epName = (ep.title() != null && !ep.title().isBlank())
                            ? ep.title()
                            : ("Tập " + String.format(Locale.ROOT, "%02d", idx));
                    boolean dl = isEpisodeDownloaded(movieFolder, epName, idx);
                    appEps.add(new EpisodeItem(
                            idx, epName, ep.id(),
                            "/api/hongguo/stream/" + ep.id(),
                            "/api/hongguo/playback/" + ep.id(),
                            "mp4",
                            ep.durationMs() > 0 ? ep.durationMs() / 1000L : 0,
                            dl
                    ));
                }

                List<ServerGroup> servers = new ArrayList<>();
                servers.add(new ServerGroup("🍅 Hồng Quả App (Xem & Tải CENC)", appEps));

                String cover = s.coverUrl() != null ? s.coverUrl() : "";
                try {
                    MovieDetail mDetail = mirrorFut.get(10, TimeUnit.SECONDS);
                    if (mDetail != null && !mDetail.servers().isEmpty()) {
                        for (ServerGroup sg : mDetail.servers()) {
                            servers.add(new ServerGroup("⚡ Kho M3U8 · " + sg.serverName(), sg.episodes()));
                        }
                        if (cover.isBlank() && mDetail.posterUrl() != null && !mDetail.posterUrl().isBlank()) {
                            cover = mDetail.posterUrl();
                        }
                    }
                } catch (Exception ignored) {}

                String epTot = String.valueOf(Math.max(s.episodeCount(), appEps.size()));
                return new MovieDetail(
                        "hongguo", "ohg:" + seriesId, seriesTitle,
                        s.category() != null && !s.category().isBlank() ? s.category() : "Hồng Quả App",
                        cover,
                        s.contentType() != null ? s.contentType() : "",
                        appEps.size() + " tập", epTot,
                        s.summary() != null ? s.summary() : "",
                        HONGGUO_BASE + "/player/" + seriesId,
                        servers
                );
            }
        } catch (Exception e) {
            appLog.warn("MovieRepo", "OpenHongguo detail fallback web: " + e.getMessage());
        }

        String playerHtml = getText(HONGGUO_BASE + "/player/" + seriesId, HONGGUO_HEADERS);
        String title = "";
        String cover = "";
        String desc = "";
        int totalEp = 0;
        Matcher ecM = Pattern.compile("\"episode_cnt\"\\s*:\\s*(\\d+)").matcher(playerHtml);
        if (ecM.find()) totalEp = Integer.parseInt(ecM.group(1));

        // Parse open episodes (v1_...) from JSON-LD inside player page
        Map<Integer, String> openVids = new TreeMap<>();
        Matcher ldM = Pattern.compile("<script[^>]*type=[\"']application/ld\\+json[\"'][^>]*>(.*?)</script>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(playerHtml);
        while (ldM.find()) {
            try {
                JsonNode root = mapper.readTree(ldM.group(1));
                List<JsonNode> nodes = new ArrayList<>();
                collectJsonNodes(root, nodes);
                for (JsonNode nd : nodes) {
                    String tp = nd.path("@type").asText("");
                    if ("VideoObject".equals(tp)) {
                        if (title.isBlank() && !nd.path("name").asText("").isBlank()) {
                            title = nd.path("name").asText("").replaceAll("\\s*第1集.*$", "").trim();
                        }
                        if (cover.isBlank()) {
                            if (nd.path("thumbnailUrl").isArray() && !nd.path("thumbnailUrl").isEmpty()) {
                                cover = nd.path("thumbnailUrl").get(0).asText("");
                            } else if (nd.path("image").isTextual()) {
                                cover = nd.path("image").asText("");
                            }
                        }
                        if (desc.isBlank()) desc = nd.path("description").asText("");
                        Matcher cuM = Pattern.compile("/video/public/(v1_[A-Za-z0-9_-]+)/").matcher(nd.path("contentUrl").asText(""));
                        if (cuM.find()) openVids.putIfAbsent(1, cuM.group(1));
                    } else if ("TVEpisode".equals(tp)) {
                        String u = nd.path("url").asText(nd.path("@id").asText(""));
                        Matcher vm = Pattern.compile("/player/\\d+/(v1_[A-Za-z0-9_-]+)").matcher(u);
                        int epN = nd.path("episodeNumber").asInt(0);
                        if (vm.find() && epN > 0) openVids.put(epN, vm.group(1));
                    }
                }
            } catch (Exception ignored) {}
        }

        if (title.isBlank()) title = extractTitleFromWebHtml(playerHtml, HONGGUO_BASE + "/player/" + seriesId);
        if (title.isBlank() || "红果短剧".equals(title) || cover.isBlank() || totalEp == 0) {
            try {
                String detHtml = getText(HONGGUO_BASE + "/detail?series_id=" + seriesId, HONGGUO_HEADERS);
                String t2 = extractTitleFromWebHtml(detHtml, HONGGUO_BASE + "/detail?series_id=" + seriesId);
                if (!t2.isBlank()) title = t2;
                if (cover.isBlank()) {
                    Matcher cm = Pattern.compile("\"series_cover\"\\s*:\\s*\"([^\"]+)\"").matcher(detHtml.replace("\\\"", "\""));
                    if (cm.find()) cover = cm.group(1).replace("\\u002F", "/").replace("\\/", "/");
                }
                if (totalEp == 0) {
                    Matcher tm = Pattern.compile("\"episode_cnt\"\\s*:\\s*(\\d+)").matcher(detHtml.replace("\\\"", "\""));
                    if (tm.find()) totalEp = Integer.parseInt(tm.group(1));
                }
            } catch (Exception ignored) {}
        }
        if (title.isBlank()) title = "Hongguo " + seriesId;

        final String seriesTitle = title;
        // Run MacCMS 5-mirror title lookup + Hongguo web open-episode MP4 resolution in parallel
        CompletableFuture<MovieDetail> mirrorFut = CompletableFuture.supplyAsync(
                () -> findAnyMirrorMatchByTitle(seriesTitle), jobManagerExecutor);

        List<CompletableFuture<EpisodeItem>> openFuts = new ArrayList<>();
        Path movieFolder = khoPhimRoot().resolve(sanitizeFileName(seriesTitle));
        int count = 0;
        for (Map.Entry<Integer, String> entry : openVids.entrySet()) {
            if (count++ >= 10) break;
            int epNum = entry.getKey();
            String vid = entry.getValue();
            openFuts.add(CompletableFuture.supplyAsync(() -> {
                String mp4Url = resolveHongguoWebFallbackMp4(vid);
                if (mp4Url.isBlank()) return null;
                String epName = "Tập " + String.format(Locale.ROOT, "%02d", epNum);
                boolean dl = isEpisodeDownloaded(movieFolder, epName, epNum);
                return new EpisodeItem(epNum, epName, "tap-" + epNum, mp4Url, HONGGUO_BASE + "/player/" + seriesId + "/" + vid, "mp4", 0, dl);
            }, jobManagerExecutor));
        }

        List<ServerGroup> servers = new ArrayList<>();
        try {
            MovieDetail mDetail = mirrorFut.get(14, TimeUnit.SECONDS);
            if (mDetail != null && !mDetail.servers().isEmpty()) {
                for (ServerGroup sg : mDetail.servers()) {
                    servers.add(new ServerGroup("⚡ Kho M3U8 · " + sg.serverName(), sg.episodes()));
                }
                if (cover.isBlank() && mDetail.posterUrl() != null && !mDetail.posterUrl().isBlank()) {
                    cover = mDetail.posterUrl();
                }
            }
        } catch (Exception ignored) {}

        List<EpisodeItem> openEps = new ArrayList<>();
        for (CompletableFuture<EpisodeItem> f : openFuts) {
            try {
                EpisodeItem item = f.get(10, TimeUnit.SECONDS);
                if (item != null) openEps.add(item);
            } catch (Exception ignored) {}
        }
        if (!openEps.isEmpty()) {
            openEps.sort(Comparator.comparingInt(EpisodeItem::index));
            servers.add(new ServerGroup("🍎 Hồng Quả Web · Tập Mở (360p MP4)", openEps));
        }

        String epCur = openEps.isEmpty() ? "" : ("Mở " + openEps.size() + " tập");
        String epTot = totalEp > 0 ? String.valueOf(totalEp) : (servers.isEmpty() ? "0" : String.valueOf(servers.get(0).episodes().size()));
        return new MovieDetail(
                "hongguo", "hg:" + seriesId, seriesTitle,
                servers.isEmpty() ? "Chưa có tập mở hoặc gương M3U8 công khai" : "Hồng Quả Web + Kho M3U8",
                cover, "", epCur, epTot, desc, HONGGUO_BASE + "/player/" + seriesId, servers
        );
    }

    private String resolveHongguoWebFallbackMp4(String vid) {
        try {
            String body = "{\"item_id\":\"" + vid.replace("\"", "") + "\"}";
            HttpRequest req = HttpRequest.newBuilder(URI.create(HONGGUO_BASE + "/api/video/protected/fallback-play-info"))
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", HONGGUO_BASE + "/")
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 400) {
                JsonNode root = mapper.readTree(resp.body());
                return root.path("main_url").asText("");
            }
        } catch (Exception ignored) {}
        return "";
    }

    private MovieDetail findAnyMirrorMatchByTitle(String extractedTitle) {
        if (extractedTitle == null || extractedTitle.isBlank()) return null;
        List<String> queries = buildTitleSearchQueries(extractedTitle);
        for (String q : queries) {
            List<CompletableFuture<MovieDetail>> futs = ALL_MACCMS_APIS.stream()
                    .map(api -> CompletableFuture.supplyAsync(() -> findStrongMacCmsMatch(api, q, extractedTitle), jobManagerExecutor))
                    .toList();
            MovieDetail best = null;
            for (CompletableFuture<MovieDetail> f : futs) {
                try {
                    MovieDetail match = f.get(12, TimeUnit.SECONDS);
                    if (match != null && !match.servers().isEmpty()) {
                        int eps = match.servers().get(0).episodes().size();
                        int bestEps = (best == null || best.servers().isEmpty()) ? -1 : best.servers().get(0).episodes().size();
                        if (best == null || eps > bestEps) best = match;
                    }
                } catch (Exception ignored) {}
            }
            if (best != null) return best;
        }

        // Secondary fallback: try KKPhim search by title
        for (String q : queries) {
            try {
                Map<String, Object> kk = browseKkPhim("kkphim", "moi-cap-nhat", "", q, 1);
                @SuppressWarnings("unchecked")
                List<MovieCard> items = (List<MovieCard>) kk.get("items");
                if (items != null) {
                    for (MovieCard card : items) {
                        if (isStrongTitleMatch(extractedTitle, card.name())
                                || isStrongTitleMatch(extractedTitle, card.originName())) {
                            return getKkPhimDetail("kkphim", card.id());
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static void collectJsonNodes(JsonNode node, List<JsonNode> out) {
        if (node == null || node.isMissingNode() || node.isNull()) return;
        if (node.isArray()) {
            for (JsonNode c : node) collectJsonNodes(c, out);
        } else if (node.isObject()) {
            out.add(node);
            node.fields().forEachRemaining(e -> collectJsonNodes(e.getValue(), out));
        }
    }

    static String extractJsonArrayAfterKey(String html, String key) {
        if (html == null) return null;
        int idx = html.indexOf("\"" + key + "\"");
        if (idx < 0) return null;
        int start = html.indexOf('[', idx);
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int k = start; k < html.length(); k++) {
            char c = html.charAt(k);
            if (esc) { esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == '"') { inStr = !inStr; continue; }
            if (inStr) continue;
            if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) return html.substring(start, k + 1);
            }
        }
        return null;
    }

    public static String extractTitleFromWebHtml(String html, String targetUrl) {
        if (html == null || html.isBlank()) return "";
        String decoded = html.replace("\\\"", "\"");

        // 1. If URL specifies series_id=..., prioritize matching that exact series object
        String seriesId = "";
        if (targetUrl != null) {
            Matcher idM = Pattern.compile("[?&]series_id=(\\d+)").matcher(targetUrl);
            if (idM.find()) seriesId = idM.group(1);
        }
        if (!seriesId.isEmpty()) {
            Matcher exactJson = Pattern.compile(
                    "\"series_id\"\\s*:\\s*\"" + Pattern.quote(seriesId) + "\".{0,500}?\"series_(?:title|name)\"\\s*:\\s*\"([^\"]+)\"",
                    Pattern.DOTALL
            ).matcher(decoded);
            if (exactJson.find()) {
                return cleanExtractedTitle(exactJson.group(1));
            }
            Matcher exactAlt = Pattern.compile(
                    Pattern.quote(seriesId) + ".{0,500}?alt=\"([^\"]{2,120})\"",
                    Pattern.DOTALL
            ).matcher(html);
            if (exactAlt.find()) {
                return cleanExtractedTitle(exactAlt.group(1));
            }
        }

        // 2. og:title / meta title / series_title / HTML <title>
        List<Pattern> patterns = List.of(
                Pattern.compile("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE),
                Pattern.compile("\"series_(?:title|name)\"\\s*:\\s*\"([^\"]+)\""),
                Pattern.compile("<title>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
        );
        for (Pattern p : patterns) {
            Matcher m = p.matcher(decoded);
            if (m.find()) {
                String cand = cleanExtractedTitle(m.group(1));
                if (!cand.isBlank()) return cand;
            }
        }
        return "";
    }

    private static String cleanExtractedTitle(String raw) {
        if (raw == null) return "";
        String t = raw.replaceAll("<[^>]+>", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replaceAll("\\s+", " ")
                .trim();
        t = t.replaceAll("\\s*[-_|–]\\s*(红果短剧|腾讯视频|爱奇艺|优酷|芒果TV|哔哩哔哩|bilibili|AcFun|KKPhim|OPhim).*$", "").trim();
        if (t.matches("^(红果短剧|首页|404|Error|Login|安全提示).*")) return "";
        return t;
    }

    private static List<String> buildTitleSearchQueries(String title) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        set.add(title);
        String noSeason = title.replaceAll("第[一二三四五六七八九十百0-9]+季$", "").trim();
        if (!noSeason.isBlank()) set.add(noSeason);
        String beforeColon = noSeason.split("[：:（(]", 2)[0].trim();
        if (beforeColon.length() >= 2) set.add(beforeColon);
        return new ArrayList<>(set);
    }

    private MovieDetail findStrongMacCmsMatch(String apiBase, String query, String targetTitle) {
        try {
            JsonNode root = getJson(apiBase + "?ac=detail&wd=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
            JsonNode list = root.path("list");
            if (!list.isArray()) return null;
            for (JsonNode n : list) {
                String vodId = n.path("vod_id").asText("");
                String vodName = n.path("vod_name").asText("");
                String vodSub = n.path("vod_sub").asText("");
                if (vodId.isEmpty()) continue;
                if (isStrongTitleMatch(targetTitle, vodName) || isStrongTitleMatch(targetTitle, vodSub)) {
                    MovieDetail d = getMacCmsDetail("url", apiBase, vodId);
                    if (!d.servers().isEmpty()) return d;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isStrongTitleMatch(String extractedTitle, String candidateTitle) {
        String a = normalizeTitleForCompare(extractedTitle);
        String b = normalizeTitleForCompare(candidateTitle);
        if (a.length() < 2 || b.length() < 2) return false;
        if (a.equals(b)) return true;
        String baseA = a.replaceAll("第[一二三四五六七八九十百0-9]+季$", "");
        String baseB = b.replaceAll("第[一二三四五六七八九十百0-9]+季$", "");
        if (baseA.length() >= 3 && (b.contains(baseA) || a.contains(baseB) && baseB.length() >= 3)) {
            return true;
        }
        return false;
    }

    private static String normalizeTitleForCompare(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}：:，,。！？!?.·・（）()《》【】「」\"'\\-]+", "")
                .trim();
    }

    public DownloadJob startBatchDownload(BatchDownloadRequest req) throws Exception {
        if (req == null || req.episodes() == null || req.episodes().isEmpty()) {
            throw new IllegalArgumentException("Chưa chọn tập phim nào để tải.");
        }
        String cleanTitle = sanitizeFileName(
                (req.movieName() != null && !req.movieName().isBlank()) ? req.movieName() : "Phim_Tai_Ve");
        Path outDir = req.createSubfolder() ? khoPhimRoot().resolve(cleanTitle) : khoPhimRoot();
        Files.createDirectories(outDir);

        String jobId = "dl-" + UUID.randomUUID().toString().substring(0, 8);
        DownloadJob job = new DownloadJob(jobId, cleanTitle, outDir.toString(), req.episodes().size());
        downloadJobs.put(jobId, job);

        int threads = Math.max(1, Math.min(6, req.threads() > 0 ? req.threads() : 3));
        String quality = (req.quality() != null && !req.quality().isBlank()) ? req.quality() : "best";

        jobManagerExecutor.submit(() -> runDownloadJob(job, req, outDir, quality, threads));
        appLog.info("KhoPhim", "Bắt đầu tải bộ '" + cleanTitle + "' (" + req.episodes().size() + " tập, " + threads + " luồng)");
        return job;
    }

    private void runDownloadJob(DownloadJob job, BatchDownloadRequest req, Path outDir, String quality, int threads) {
        if (req.posterUrl() != null && !req.posterUrl().isBlank()) {
            downloadPosterQuietly(req.posterUrl(), outDir.resolve("poster.jpg"));
        }

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger doneCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);
        AtomicBoolean anyStarted = new AtomicBoolean(false);

        try {
            job.status = "Đang tải (" + threads + " luồng song song)...";
            List<EpisodeDownloadSpec> eps = req.episodes();
            for (int i = 0; i < eps.size(); i++) {
                final EpisodeDownloadSpec spec = eps.get(i);
                final int ord = i + 1;
                Future<?> f = pool.submit(() -> {
                    if (job.cancelled || Thread.currentThread().isInterrupted()) return;
                    anyStarted.set(true);
                    String fileStem = buildEpisodeFileStem(spec.name(), spec.index() > 0 ? spec.index() : ord);
                    Path finalMp4 = outDir.resolve(fileStem + ".mp4");
                    Path partMp4 = outDir.resolve(fileStem + ".part.mp4");
                    try {
                        if (req.skipExisting() && Files.isRegularFile(finalMp4) && Files.size(finalMp4) > 10_000L) {
                            job.outputFiles.add(finalMp4.toString());
                            job.appendLog("Bỏ qua (đã có): " + finalMp4.getFileName());
                        } else {
                            job.appendLog("Đang tải: " + finalMp4.getFileName());
                            downloadSingleEpisode(job, spec, quality, partMp4, finalMp4);
                            job.outputFiles.add(finalMp4.toString());
                            long mb = Math.max(1, Files.size(finalMp4) / (1024 * 1024));
                            job.appendLog("Xong (" + mb + " MB): " + finalMp4.getFileName());
                            appLog.info("KhoPhim", "Tải xong: " + finalMp4.getFileName() + " (" + mb + " MB)");
                        }
                    } catch (Exception ex) {
                        try { Files.deleteIfExists(partMp4); } catch (Exception ignored) {}
                        if (!job.cancelled) {
                            failCount.incrementAndGet();
                            job.failedEpisodes = failCount.get();
                            job.appendLog("Lỗi " + finalMp4.getFileName() + ": " + ex.getMessage());
                            appLog.warn("KhoPhim", "Lỗi tải " + finalMp4.getFileName() + ": " + ex.getMessage());
                        }
                    } finally {
                        int d = doneCount.incrementAndGet();
                        job.completedEpisodes = d - failCount.get();
                        job.progress = (int) Math.min(100, Math.round((d * 100.0) / Math.max(1, eps.size())));
                    }
                });
                job.workerFutures.add(f);
            }

            pool.shutdown();
            for (Future<?> f : job.workerFutures) {
                try {
                    f.get();
                } catch (CancellationException | InterruptedException ignored) {
                } catch (ExecutionException ignored) {}
            }
            if (job.cancelled) {
                job.status = "Đã dừng theo yêu cầu";
            } else if (job.failedEpisodes > 0 && job.completedEpisodes == 0) {
                job.status = "Lỗi tải (" + job.failedEpisodes + " tập thất bại)";
            } else if (job.failedEpisodes > 0) {
                job.status = "Xong một phần (" + job.completedEpisodes + "/" + job.totalEpisodes + " tập)";
            } else {
                job.status = "Hoàn tất (" + job.completedEpisodes + "/" + job.totalEpisodes + " tập)";
            }
            job.progress = job.cancelled ? job.progress : 100;
        } finally {
            job.done = true;
            pool.shutdownNow();
        }
    }

    private void downloadSingleEpisode(DownloadJob job, EpisodeDownloadSpec spec, String quality,
                                       Path partMp4, Path finalMp4) throws Exception {
        String url = spec.url() != null ? spec.url().trim() : "";
        if (url.isEmpty()) throw new IllegalArgumentException("Tập phim không có URL tải.");
        Files.deleteIfExists(partMp4);

        if (url.startsWith("/api/hongguo/stream/")) {
            String localStreamUrl = "http://127.0.0.1:" + serverPort + url + "?download=true";
            HttpRequest req = HttpRequest.newBuilder(URI.create(localStreamUrl))
                    .timeout(Duration.ofMinutes(5))
                    .GET()
                    .build();
            HttpResponse<Path> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofFile(partMp4));
            if (resp.statusCode() >= 400 || !Files.exists(partMp4) || Files.size(partMp4) < 10_000L) {
                Files.deleteIfExists(partMp4);
                throw new IllegalStateException("Tải stream Hồng Quả thất bại (HTTP " + resp.statusCode() + ")");
            }
            Files.move(partMp4, finalMp4, StandardCopyOption.REPLACE_EXISTING);
            return;
        }

        boolean useDirectFfmpeg = "m3u8".equalsIgnoreCase(spec.type()) || "mp4".equalsIgnoreCase(spec.type())
                || isDirectStreamUrl(url);

        if (useDirectFfmpeg) {
            String extraRef = (url.contains("qznovelvod.com") || url.contains("hongguoduanju.com"))
                    ? "Referer: https://hongguoduanju.com/\r\n" : "";
            List<String> copyCmd = List.of(
                    resolveFfmpeg(), "-y",
                    "-headers", "User-Agent: " + USER_AGENT + "\r\n" + extraRef,
                    "-i", url,
                    "-c", "copy", "-bsf:a", "aac_adtstoasc",
                    "-movflags", "+faststart",
                    partMp4.toString()
            );
            ProcessResult res = runTrackedProcess(job, copyCmd);
            if (res.exitCode != 0 || !Files.exists(partMp4) || Files.size(partMp4) < 10_000L) {
                if (job.cancelled) throw new InterruptedException("Đã dừng");
                Files.deleteIfExists(partMp4);
                List<String> fallbackCmd = List.of(
                        resolveFfmpeg(), "-y",
                        "-headers", "User-Agent: " + USER_AGENT + "\r\n" + extraRef,
                        "-i", url,
                        "-c:v", "copy", "-c:a", "aac",
                        "-movflags", "+faststart",
                        partMp4.toString()
                );
                ProcessResult res2 = runTrackedProcess(job, fallbackCmd);
                if (res2.exitCode != 0 || !Files.exists(partMp4) || Files.size(partMp4) < 10_000L) {
                    throw new IllegalStateException("FFmpeg tải stream lỗi (mã " + res2.exitCode + ")");
                }
            }
        } else {
            Path ytDlp = resolveYtDlp();
            String fmt = switch (quality) {
                case "720" -> "bestvideo[height<=720][vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720]/best";
                case "1080" -> "bestvideo[height<=1080][vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080]/best";
                default -> "bestvideo[vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]/bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best";
            };
            String partBaseName = partMp4.getFileName().toString().replaceFirst("\\.mp4\\.part$", "") + ".ytpart";
            Path workDir = partMp4.getParent();
            Path ytOutTemplate = workDir.resolve(partBaseName + ".%(ext)s");
            Path expectedYtMp4 = workDir.resolve(partBaseName + ".mp4");
            try {
                cleanupYtPartFiles(workDir, partBaseName);
                List<String> cmd = buildYtDlpDownloadCmd(ytDlp, fmt, ytOutTemplate, url);
                ProcessResult res = runTrackedProcess(job, cmd);
                Path producedFile = locateYtDlpOutput(workDir, partBaseName, expectedYtMp4, partMp4);

                if ((res.exitCode != 0 || producedFile == null) && !job.cancelled && url.contains("bilibili.com")) {
                    cleanupYtPartFiles(workDir, partBaseName);
                    String fallbackFmt = "bestvideo[height<=720][vcodec^=avc]+bestaudio/best[height<=720]/best";
                    res = runTrackedProcess(job, buildYtDlpDownloadCmd(ytDlp, fallbackFmt, ytOutTemplate, url));
                    producedFile = locateYtDlpOutput(workDir, partBaseName, expectedYtMp4, partMp4);
                }

                if (res.exitCode != 0 || producedFile == null) {
                    String errDetail = lastNonBlankLine(res.output);
                    throw new IllegalStateException("yt-dlp tải lỗi (mã " + res.exitCode + ")" + (errDetail.isEmpty() ? "" : ": " + errDetail));
                }
                if (job.cancelled) throw new InterruptedException("Đã dừng");
                Files.move(producedFile, finalMp4, StandardCopyOption.REPLACE_EXISTING);
                return;
            } finally {
                cleanupYtPartFiles(workDir, partBaseName);
            }
        }

        if (job.cancelled) throw new InterruptedException("Đã dừng");
        Files.move(partMp4, finalMp4, StandardCopyOption.REPLACE_EXISTING);
    }

    private List<String> buildYtDlpDownloadCmd(Path ytDlp, String fmt, Path ytOutTemplate, String url) {
        Path ffmpegParent = Paths.get(resolveFfmpeg()).toAbsolutePath().normalize().getParent();
        List<String> cmd = new ArrayList<>(List.of(
                ytDlp.toString(),
                "--no-warnings", "--no-playlist",
                "-f", fmt,
                "--merge-output-format", "mp4",
                "-o", ytOutTemplate.toString()
        ));
        if (url.contains("bilibili.com")) {
            cmd.add("--http-chunk-size");
            cmd.add("2M");
        }
        if (ffmpegParent != null && Files.isDirectory(ffmpegParent)) {
            cmd.add("--ffmpeg-location");
            cmd.add(ffmpegParent.toString());
        }
        cmd.add(url);
        return cmd;
    }

    public Path resolveOrPreparePreviewMp4(String rawUrl) throws Exception {
        String url = rawUrl != null ? rawUrl.trim() : "";
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("URL xem trước không hợp lệ.");
        }
        String key = shortSha256Hex(url);
        Path previewDir = Paths.get(props.getDataDir(), "tam", "repo_preview");
        Files.createDirectories(previewDir);
        Path cachedMp4 = previewDir.resolve(key + ".mp4");

        synchronized (previewLocks.computeIfAbsent(key, k -> new Object())) {
            if (Files.isRegularFile(cachedMp4) && Files.size(cachedMp4) >= 10_000L) {
                return cachedMp4;
            }
            pruneOldPreviewFiles(previewDir, 12);

            String partBaseName = key + ".ytpart";
            Path ytOutTemplate = previewDir.resolve(partBaseName + ".%(ext)s");
            Path expectedMp4 = previewDir.resolve(partBaseName + ".mp4");
            String previewFmt = "bestvideo[height<=480][vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]"
                    + "/bestvideo[height<=720][vcodec^=avc]+bestaudio/best[height<=720]/best";
            try {
                cleanupYtPartFiles(previewDir, partBaseName);
                ProcessResult res = runProcessSimple(buildYtDlpDownloadCmd(resolveYtDlp(), previewFmt, ytOutTemplate, url));
                Path produced = locateYtDlpOutput(previewDir, partBaseName, expectedMp4, expectedMp4);
                if (res.exitCode != 0 || produced == null) {
                    String errDetail = lastNonBlankLine(res.output);
                    throw new IllegalStateException("Không tạo được luồng xem trước" + (errDetail.isEmpty() ? "" : ": " + errDetail));
                }
                Files.move(produced, cachedMp4, StandardCopyOption.REPLACE_EXISTING);
                return cachedMp4;
            } finally {
                cleanupYtPartFiles(previewDir, partBaseName);
            }
        }
    }

    private static void pruneOldPreviewFiles(Path previewDir, int maxKeep) {
        try (Stream<Path> s = Files.list(previewDir)) {
            List<Path> mp4s = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".mp4"))
                    .sorted(Comparator.comparingLong(p -> {
                        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
                    }))
                    .toList();
            int excess = mp4s.size() - maxKeep + 1;
            for (int i = 0; i < excess; i++) {
                Files.deleteIfExists(mp4s.get(i));
            }
        } catch (IOException ignored) {}
    }

    private static String shortSha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static Path locateYtDlpOutput(Path dir, String partBaseName, Path expectedYtMp4, Path partMp4) throws IOException {
        if (Files.isRegularFile(expectedYtMp4) && Files.size(expectedYtMp4) >= 10_000L) {
            return expectedYtMp4;
        }
        String prefix = partBaseName + ".";
        try (Stream<Path> s = Files.list(dir)) {
            Optional<Path> match = s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith(prefix) && !name.endsWith(".part") && !name.endsWith(".ytdl");
                    })
                    .filter(p -> {
                        try { return Files.size(p) >= 10_000L; } catch (IOException e) { return false; }
                    })
                    .findFirst();
            if (match.isPresent()) return match.get();
        }
        if (Files.isRegularFile(partMp4) && Files.size(partMp4) >= 10_000L) {
            return partMp4;
        }
        return null;
    }

    private static void cleanupYtPartFiles(Path dir, String partBaseName) {
        if (dir == null || !Files.isDirectory(dir)) return;
        String prefix = partBaseName + ".";
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isRegularFile)
             .filter(p -> p.getFileName().toString().startsWith(prefix))
             .forEach(p -> {
                 try { Files.deleteIfExists(p); } catch (IOException ignored) {}
             });
        } catch (IOException ignored) {}
    }

    private static String lastNonBlankLine(String text) {
        if (text == null || text.isBlank()) return "";
        String[] lines = text.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (!t.isEmpty()) return t.length() > 220 ? t.substring(0, 220) : t;
        }
        return "";
    }

    public List<DownloadJob> listDownloadJobs() {
        List<DownloadJob> list = new ArrayList<>(downloadJobs.values());
        list.sort(Comparator.comparing(DownloadJob::isDone));
        return list;
    }

    public DownloadJob cancelDownloadJob(String id) {
        DownloadJob job = downloadJobs.get(id);
        if (job == null) throw new NoSuchElementException("Không tìm thấy tác vụ tải " + id);
        job.cancelled = true;
        job.status = "Đang dừng...";
        for (Process p : job.activeProcesses) {
            try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Exception ignored) {}
            try { p.destroyForcibly(); } catch (Exception ignored) {}
        }
        synchronized (job.workerFutures) {
            for (Future<?> f : job.workerFutures) f.cancel(true);
        }
        return job;
    }

    public List<Map<String, Object>> listDownloadedFiles() {
        Path root = khoPhimRoot();
        if (!Files.isDirectory(root)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 3)) {
            List<Path> rawFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".mp4") && !n.endsWith(".part.mp4");
                    })
                    .toList();
            Map<Path, Long> folderLatestMtime = new HashMap<>();
            for (Path p : rawFiles) {
                Path parent = p.getParent();
                long mt = safeMtime(p);
                folderLatestMtime.merge(parent, mt, Math::max);
            }
            List<Path> files = rawFiles.stream()
                    .sorted((a, b) -> {
                        Path pa = a.getParent();
                        Path pb = b.getParent();
                        if (!Objects.equals(pa, pb)) {
                            int cmpTime = Long.compare(
                                    folderLatestMtime.getOrDefault(pb, 0L),
                                    folderLatestMtime.getOrDefault(pa, 0L)
                            );
                            if (cmpTime != 0) return cmpTime;
                            int cmpDir = pa.toString().compareToIgnoreCase(pb.toString());
                            if (cmpDir != 0) return cmpDir;
                        }
                        return compareEpisodePaths(a, b);
                    })
                    .toList();
            for (Path p : files) {
                String rel = root.relativize(p).toString().replace("\\", "/");
                String folder = p.getParent().equals(root) ? "(Thư mục gốc)" : p.getParent().getFileName().toString();
                long size = Files.size(p);
                out.add(Map.of(
                        "name", p.getFileName().toString(),
                        "folder", folder,
                        "relativePath", rel,
                        "path", p.toAbsolutePath().normalize().toString(),
                        "sizeBytes", size,
                        "sizeMb", Math.round((size / (1024.0 * 1024.0)) * 10.0) / 10.0
                ));
            }
        } catch (IOException ignored) {}
        return out;
    }

    public Path mergeEpisodes(List<String> paths, String outputName) throws Exception {
        if (paths == null || paths.size() < 2) {
            throw new IllegalArgumentException("Cần chọn ít nhất 2 video để ghép.");
        }
        Path root = khoPhimRoot();
        List<Path> valid = new ArrayList<>();
        for (String raw : paths) {
            Path p = resolveSafeKhoPath(raw);
            if (!Files.isRegularFile(p)) {
                throw new NoSuchElementException("Không tìm thấy file: " + raw);
            }
            valid.add(p);
        }
        valid = sortEpisodePathsAscending(valid);
        String stem = sanitizeFileName(
                (outputName != null && !outputName.isBlank()) ? outputName : "Ghep_" + System.currentTimeMillis());
        if (stem.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            stem = stem.substring(0, stem.length() - 4);
        }
        Path outFile = root.resolve(stem + ".mp4");
        String ffmpegExe = resolveFfmpeg();

        List<VideoSpec> specs = new ArrayList<>(valid.size());
        Map<VideoSpec, Integer> specCounts = new LinkedHashMap<>();
        for (Path p : valid) {
            VideoSpec sp = probeMp4VideoSpec(p, ffmpegExe);
            specs.add(sp);
            if (sp.width() > 0 && sp.height() > 0 && !"unknown".equals(sp.codec())) {
                specCounts.merge(sp, 1, Integer::sum);
            }
        }
        VideoSpec target = specCounts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(new VideoSpec("unknown", 0, 0));

        int mismatchedCount = 0;
        if (target.width() > 0 && !"unknown".equals(target.codec())) {
            for (VideoSpec sp : specs) {
                if (!sp.equals(target)) mismatchedCount++;
            }
        }
        boolean isHevc = "hevc".equals(target.codec());
        boolean isH264 = "h264".equals(target.codec());

        if ((mismatchedCount == 0 && !isHevc && target.width() > 0) || target.width() == 0) {
            Path listFile = Files.createTempFile("concat_", ".txt");
            try {
                StringBuilder sb = new StringBuilder();
                for (Path p : valid) {
                    sb.append("file '").append(p.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
                }
                Files.writeString(listFile, sb.toString(), StandardCharsets.UTF_8);

                List<String> copyCmd = List.of(
                        ffmpegExe, "-y",
                        "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                        "-c", "copy", "-movflags", "+faststart", outFile.toString()
                );
                ProcessResult r = runProcessSimple(copyCmd);
                if (r.exitCode != 0 || !Files.exists(outFile)) {
                    List<String> recodeCmd = List.of(
                            ffmpegExe, "-y",
                            "-f", "concat", "-safe", "0", "-i", listFile.toString(),
                            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "fast",
                            "-c:a", "aac", "-movflags", "+faststart", outFile.toString()
                    );
                    ProcessResult r2 = runProcessSimple(recodeCmd);
                    if (r2.exitCode != 0 || !Files.exists(outFile)) {
                        throw new IllegalStateException("FFmpeg ghép tập lỗi:\n" + r2.output);
                    }
                }
                appLog.info("KhoPhim", "Đã ghép " + valid.size() + " tập ("
                        + valid.get(0).getFileName() + " → " + valid.get(valid.size() - 1).getFileName()
                        + ") -> " + outFile.getFileName());
                return outFile;
            } finally {
                Files.deleteIfExists(listFile);
            }
        }

        String bsf = isHevc ? "hevc_mp4toannexb" : (isH264 ? "h264_mp4toannexb" : null);
        boolean useHevcNvenc = isHevc && hasGpuEncoder("hevc_nvenc");
        boolean useH264Nvenc = !isHevc && hasGpuEncoder("h264_nvenc");
        String scaleFilter = String.format(Locale.ROOT,
                "scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2,setsar=1",
                target.width(), target.height(), target.width(), target.height());

        Path mergeTmpDir = Paths.get(props.getDataDir(), "tam", "merge_" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(mergeTmpDir);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(2, valid.size()));
        try {
            Path[] tsFiles = new Path[valid.size()];
            List<Future<Void>> futs = new ArrayList<>(valid.size());
            final List<Path> validFinal = valid;
            for (int i = 0; i < validFinal.size(); i++) {
                final int idx = i;
                final Path ep = validFinal.get(idx);
                final boolean matched = specs.get(idx).equals(target);
                final Path tsOut = mergeTmpDir.resolve(String.format(Locale.ROOT, "seg_%05d.ts", idx + 1));
                tsFiles[idx] = tsOut;
                futs.add(pool.submit(() -> {
                    if (matched) {
                        List<String> cmd = new ArrayList<>(List.of(
                                ffmpegExe, "-y", "-v", "error", "-i", ep.toAbsolutePath().toString(),
                                "-c", "copy"
                        ));
                        if (bsf != null) {
                            cmd.add("-bsf:v");
                            cmd.add(bsf);
                        }
                        cmd.add(tsOut.toString());
                        ProcessResult pr = runProcessSimple(cmd);
                        if (pr.exitCode != 0 || !Files.isRegularFile(tsOut)) {
                            throw new IllegalStateException("Lỗi chuyển TS tập " + ep.getFileName() + ": " + lastNonBlankLine(pr.output));
                        }
                    } else {
                        ProcessResult pr = runNormalizeEpisodeToTs(ffmpegExe, ep, tsOut, scaleFilter, isHevc, useHevcNvenc, useH264Nvenc);
                        if ((pr.exitCode != 0 || !Files.isRegularFile(tsOut)) && (useHevcNvenc || useH264Nvenc)) {
                            Files.deleteIfExists(tsOut);
                            pr = runNormalizeEpisodeToTs(ffmpegExe, ep, tsOut, scaleFilter, isHevc, false, false);
                        }
                        if (pr.exitCode != 0 || !Files.isRegularFile(tsOut)) {
                            throw new IllegalStateException("Lỗi chuẩn hóa tập " + ep.getFileName() + ": " + lastNonBlankLine(pr.output));
                        }
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futs) {
                try {
                    f.get();
                } catch (ExecutionException ee) {
                    if (ee.getCause() instanceof Exception ex) throw ex;
                    throw new IllegalStateException(ee.getMessage(), ee);
                }
            }

            Path concatList = mergeTmpDir.resolve("concat_ts.txt");
            StringBuilder sb = new StringBuilder();
            for (Path ts : tsFiles) {
                sb.append("file '").append(ts.toAbsolutePath().toString().replace("'", "'\\''")).append("'\n");
            }
            Files.writeString(concatList, sb.toString(), StandardCharsets.UTF_8);

            List<String> muxCmd = new ArrayList<>(List.of(
                    ffmpegExe, "-y", "-v", "error",
                    "-f", "concat", "-safe", "0", "-i", concatList.toString(),
                    "-c", "copy"
            ));
            if (isHevc) {
                muxCmd.add("-tag:v");
                muxCmd.add("hev1");
            }
            muxCmd.add("-movflags");
            muxCmd.add("+faststart");
            muxCmd.add(outFile.toString());

            ProcessResult muxRes = runProcessSimple(muxCmd);
            if (muxRes.exitCode != 0 || !Files.isRegularFile(outFile)) {
                throw new IllegalStateException("FFmpeg ghép luồng TS lỗi: " + lastNonBlankLine(muxRes.output));
            }
            appLog.info("KhoPhim", "Đã ghép " + valid.size() + " tập ("
                    + valid.get(0).getFileName() + " → " + valid.get(valid.size() - 1).getFileName()
                    + " | " + (valid.size() - mismatchedCount) + " copy + " + mismatchedCount
                    + " chuẩn hóa " + target.width() + "x" + target.height() + " " + target.codec()
                    + ") -> " + outFile.getFileName());
            return outFile;
        } finally {
            pool.shutdownNow();
            deleteDirQuietly(mergeTmpDir);
        }
    }

    public record VideoSpec(String codec, int width, int height) {}

    public static VideoSpec probeMp4VideoSpec(Path mp4, String ffmpegPath) {
        try {
            long size = Files.size(mp4);
            try (SeekableByteChannel ch = Files.newByteChannel(mp4, StandardOpenOption.READ)) {
                int headLen = (int) Math.min(65536L, size);
                byte[] head = readChannelSlice(ch, 0L, headLen);
                VideoSpec sp = parseVisualSampleEntry(head);
                if (sp != null) return sp;
                if (size > 65536L) {
                    int tailLen = (int) Math.min(262144L, size);
                    byte[] tail = readChannelSlice(ch, Math.max(0L, size - tailLen), tailLen);
                    sp = parseVisualSampleEntry(tail);
                    if (sp != null) return sp;
                }
            }
        } catch (IOException ignored) {}

        if (ffmpegPath != null && !ffmpegPath.isBlank()) {
            try {
                ProcessBuilder pb = new ProcessBuilder(ffmpegPath, "-i", mp4.toString());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor(10, TimeUnit.SECONDS);
                Matcher m = Pattern.compile("Video:\\s*(hevc|h264)\\b[^\\r\\n]*?\\b(\\d{3,4})x(\\d{3,4})\\b", Pattern.CASE_INSENSITIVE).matcher(out);
                if (m.find()) {
                    return new VideoSpec(
                            m.group(1).toLowerCase(Locale.ROOT),
                            Integer.parseInt(m.group(2)),
                            Integer.parseInt(m.group(3))
                    );
                }
            } catch (Exception ignored) {}
        }
        return new VideoSpec("unknown", 0, 0);
    }

    private static byte[] readChannelSlice(SeekableByteChannel ch, long offset, int len) throws IOException {
        ch.position(offset);
        ByteBuffer buf = ByteBuffer.allocate(len);
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) break;
        }
        if (buf.position() == buf.capacity()) return buf.array();
        return Arrays.copyOf(buf.array(), buf.position());
    }

    private static VideoSpec parseVisualSampleEntry(byte[] data) {
        if (data == null || data.length < 40) return null;
        for (int i = 4; i + 32 <= data.length; i++) {
            byte b0 = data[i], b1 = data[i + 1], b2 = data[i + 2], b3 = data[i + 3];
            String codec = null;
            if ((b0 == 'h' && b1 == 'v' && b2 == 'c' && b3 == '1')
                    || (b0 == 'h' && b1 == 'e' && b2 == 'v' && b3 == '1')) {
                codec = "hevc";
            } else if ((b0 == 'a' && b1 == 'v' && b2 == 'c' && b3 == '1')
                    || (b0 == 'a' && b1 == 'v' && b2 == 'c' && b3 == '3')) {
                codec = "h264";
            }
            if (codec == null) continue;
            int boxSize = ((data[i - 4] & 0xFF) << 24)
                    | ((data[i - 3] & 0xFF) << 16)
                    | ((data[i - 2] & 0xFF) << 8)
                    | (data[i - 1] & 0xFF);
            if (boxSize < 78 || boxSize > 65536) continue;
            int w = ((data[i + 28] & 0xFF) << 8) | (data[i + 29] & 0xFF);
            int h = ((data[i + 30] & 0xFF) << 8) | (data[i + 31] & 0xFF);
            if (w >= 64 && w <= 8192 && h >= 64 && h <= 8192) {
                return new VideoSpec(codec, w, h);
            }
        }
        return null;
    }

    private boolean hasGpuEncoder(String encoderName) {
        if ("hevc_nvenc".equals(encoderName) && hevcNvencAvailable != null) return hevcNvencAvailable;
        if ("h264_nvenc".equals(encoderName) && h264NvencAvailable != null) return h264NvencAvailable;
        boolean ok = false;
        try {
            ProcessResult pr = runProcessSimple(List.of(
                    resolveFfmpeg(), "-hide_banner", "-v", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=256x256:d=0.1",
                    "-frames:v", "1", "-c:v", encoderName, "-f", "null", "-"
            ));
            ok = pr.exitCode == 0;
        } catch (Exception ignored) {}
        if ("hevc_nvenc".equals(encoderName)) hevcNvencAvailable = ok;
        if ("h264_nvenc".equals(encoderName)) h264NvencAvailable = ok;
        return ok;
    }

    private ProcessResult runNormalizeEpisodeToTs(String ffmpegExe, Path ep, Path tsOut, String scaleFilter,
                                                boolean isHevc, boolean useHevcNvenc, boolean useH264Nvenc)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of(
                ffmpegExe, "-y", "-v", "error",
                "-i", ep.toAbsolutePath().toString(),
                "-vf", scaleFilter,
                "-r", "30", "-pix_fmt", "yuv420p"
        ));
        if (isHevc) {
            if (useHevcNvenc) {
                cmd.addAll(List.of("-c:v", "hevc_nvenc", "-preset", "p4", "-cq", "22"));
            } else {
                cmd.addAll(List.of("-c:v", "libx265", "-preset", "veryfast", "-crf", "22"));
            }
        } else {
            if (useH264Nvenc) {
                cmd.addAll(List.of("-c:v", "h264_nvenc", "-preset", "p4", "-cq", "20"));
            } else {
                cmd.addAll(List.of("-c:v", "libx264", "-preset", "fast", "-crf", "20"));
            }
        }
        cmd.addAll(List.of("-c:a", "aac", "-ar", "44100", "-ac", "2", "-b:a", "128k", tsOut.toString()));
        return runProcessSimple(cmd);
    }

    private static void deleteDirQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    public static List<Path> sortEpisodePathsAscending(List<Path> paths) {
        if (paths == null || paths.size() <= 1) return paths != null ? List.copyOf(paths) : List.of();
        List<Path> sorted = new ArrayList<>(paths);
        sorted.sort(MovieRepoService::compareEpisodePaths);
        return sorted;
    }

    private static int compareEpisodePaths(Path a, Path b) {
        String fa = a.getFileName() != null ? a.getFileName().toString() : a.toString();
        String fb = b.getFileName() != null ? b.getFileName().toString() : b.toString();
        long epA = extractEpisodeNumber(fa);
        long epB = extractEpisodeNumber(fb);
        int cmpNum = Long.compare(epA, epB);
        if (cmpNum != 0) return cmpNum;
        int cmpNat = compareNatural(fa, fb);
        if (cmpNat != 0) return cmpNat;
        return a.toString().compareToIgnoreCase(b.toString());
    }

    private static final Pattern EP_LEADING_NUM = Pattern.compile("^(\\d+)");
    private static final Pattern EP_TAG_NUM = Pattern.compile("(?i)(?:tap|tập|ep|e|第|p)[_\\s-]*(\\d+)");
    private static final Pattern EP_ANY_NUM = Pattern.compile("(\\d+)");
    private static final Pattern NAT_CHUNK = Pattern.compile("(\\d+|\\D+)");

    private static long extractEpisodeNumber(String fileName) {
        if (fileName == null || fileName.isBlank()) return Long.MAX_VALUE;
        String stem = fileName.replaceFirst("(?i)\\.mp4$", "");
        Matcher m1 = EP_LEADING_NUM.matcher(stem);
        if (m1.find()) return parseSafeLong(m1.group(1));
        Matcher m2 = EP_TAG_NUM.matcher(stem);
        if (m2.find()) return parseSafeLong(m2.group(1));
        Matcher m3 = EP_ANY_NUM.matcher(stem);
        if (m3.find()) return parseSafeLong(m3.group(1));
        return Long.MAX_VALUE;
    }

    private static long parseSafeLong(String digits) {
        try {
            if (digits.length() > 15) return Long.MAX_VALUE;
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private static int compareNatural(String a, String b) {
        Matcher ma = NAT_CHUNK.matcher(a);
        Matcher mb = NAT_CHUNK.matcher(b);
        while (ma.find() && mb.find()) {
            String ca = ma.group(1);
            String cb = mb.group(1);
            boolean da = Character.isDigit(ca.charAt(0));
            boolean db = Character.isDigit(cb.charAt(0));
            int cmp;
            if (da && db) {
                String sa = ca.replaceFirst("^0+(?!$)", "");
                String sb = cb.replaceFirst("^0+(?!$)", "");
                cmp = sa.length() != sb.length() ? Integer.compare(sa.length(), sb.length()) : sa.compareTo(sb);
                if (cmp == 0) cmp = Integer.compare(ca.length(), cb.length());
            } else {
                cmp = ca.compareToIgnoreCase(cb);
            }
            if (cmp != 0) return cmp;
        }
        return Integer.compare(a.length(), b.length());
    }

    private static long safeMtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    public int deleteDownloadedFiles(List<String> paths) throws IOException {
        if (paths == null || paths.isEmpty()) return 0;
        int deleted = 0;
        Path root = khoPhimRoot();
        for (String raw : paths) {
            Path p = resolveSafeKhoPath(raw);
            if (Files.isRegularFile(p) && Files.deleteIfExists(p)) {
                deleted++;
                Path parent = p.getParent();
                if (parent != null && !parent.equals(root) && parent.startsWith(root)) {
                    try (Stream<Path> s = Files.list(parent)) {
                        List<Path> left = s.toList();
                        if (left.isEmpty() || (left.size() == 1 && left.get(0).getFileName().toString().equals("poster.jpg"))) {
                            for (Path rem : left) Files.deleteIfExists(rem);
                            Files.deleteIfExists(parent);
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        return deleted;
    }

    public List<Path> resolveSafeKhoPaths(List<String> rawPaths) {
        if (rawPaths == null) return List.of();
        List<Path> out = new ArrayList<>();
        for (String r : rawPaths) {
            Path p = resolveSafeKhoPath(r);
            if (Files.isRegularFile(p)) out.add(p);
        }
        return out;
    }

    public Path resolveSafeKhoPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Đường dẫn rỗng.");
        }
        Path root = khoPhimRoot();
        Path cand = Paths.get(rawPath.trim());
        Path resolved = cand.isAbsolute() ? cand.normalize() : root.resolve(cand).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("Đường dẫn nằm ngoài thư mục kho_phim.");
        }
        return resolved;
    }

    public record PosterPayload(byte[] bytes, String contentType) {}

    public PosterPayload fetchPoster(String imageUrl) throws Exception {
        if (imageUrl == null || (!imageUrl.startsWith("https://") && !imageUrl.startsWith("http://"))) {
            throw new IllegalArgumentException("URL ảnh không hợp lệ.");
        }
        PosterPayload cached = posterCache.get(imageUrl);
        if (cached != null) return cached;

        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(imageUrl))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (imageUrl.contains("hdslb.com") || imageUrl.contains("bilibili.com")) {
            rb.header("Referer", "https://www.bilibili.com/");
        } else if (imageUrl.contains("byteimg.com") || imageUrl.contains("hongguoduanju.com")) {
            rb.header("Referer", "https://hongguoduanju.com/");
        }
        HttpResponse<byte[]> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() >= 400 || resp.body() == null || resp.body().length == 0) {
            throw new NoSuchElementException("Không tải được ảnh bìa (" + resp.statusCode() + ")");
        }
        String ct = resp.headers().firstValue("Content-Type").orElse("image/jpeg");
        byte[] bytes = resp.body();

        if (ct.toLowerCase(Locale.ROOT).contains("heic")
                || ct.toLowerCase(Locale.ROOT).contains("heif")
                || imageUrl.toLowerCase(Locale.ROOT).contains(".heic")
                || imageUrl.toLowerCase(Locale.ROOT).contains(".heif")) {
            byte[] jpg = convertHeicToJpeg(bytes);
            if (jpg != null && jpg.length > 0) {
                bytes = jpg;
                ct = "image/jpeg";
            }
        }
        PosterPayload payload = new PosterPayload(bytes, ct);
        posterCache.put(imageUrl, payload);
        return payload;
    }

    private String resolveFfmpeg() {
        List<String> candidates = new ArrayList<>();
        if (props.getFfmpegPath() != null && !props.getFfmpegPath().isBlank()) {
            candidates.add(props.getFfmpegPath().trim());
        }
        candidates.add("./du_lieu/tools/ffmpeg.exe");
        candidates.add("ffmpeg");
        for (String c : candidates) {
            if ("ffmpeg".equals(c) || Files.isRegularFile(Paths.get(c))) return c;
        }
        return "ffmpeg";
    }

    private byte[] convertHeicToJpeg(byte[] heicBytes) {
        Path tmpIn = null;
        Path tmpOut = null;
        try {
            tmpIn = Files.createTempFile("hg_poster_", ".heic");
            tmpOut = Files.createTempFile("hg_poster_", ".jpg");
            Files.write(tmpIn, heicBytes);
            Process p = new ProcessBuilder(
                    resolveFfmpeg(), "-y",
                    "-i", tmpIn.toString(),
                    "-frames:v", "1", "-update", "1", "-q:v", "4",
                    tmpOut.toString()
            ).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            boolean finished = p.waitFor(8, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return null;
            }
            if (p.exitValue() == 0 && Files.isRegularFile(tmpOut) && Files.size(tmpOut) > 0) {
                return Files.readAllBytes(tmpOut);
            }
        } catch (Exception ignored) {
        } finally {
            try { if (tmpIn != null) Files.deleteIfExists(tmpIn); } catch (Exception ignored) {}
            try { if (tmpOut != null) Files.deleteIfExists(tmpOut); } catch (Exception ignored) {}
        }
        return null;
    }

    private Path resolveYtDlp() {
        List<String> candidates = new ArrayList<>();
        if (props.getYtDlpPath() != null && !props.getYtDlpPath().isBlank()) {
            candidates.add(props.getYtDlpPath().trim());
        }
        candidates.add(Paths.get(props.getDataDir(), "tools", "yt-dlp.exe").toString());
        candidates.add("./du_lieu/tools/yt-dlp.exe");
        for (String c : candidates) {
            try {
                Path p = Paths.get(c).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) return p;
            } catch (Exception ignored) {}
        }
        return Paths.get("yt-dlp");
    }

    private JsonNode getJson(String url) throws Exception {
        return getJson(url, Map.of());
    }

    private JsonNode getJson(String url, Map<String, String> headers) throws Exception {
        Map<String, String> allHdr = new LinkedHashMap<>(headers);
        allHdr.putIfAbsent("Accept", "application/json");
        return mapper.readTree(getText(url, allHdr));
    }

    private String getText(String url, Map<String, String> headers) throws Exception {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", USER_AGENT)
                .timeout(Duration.ofSeconds(15))
                .GET();
        headers.forEach(rb::header);
        HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400) {
            throw new IllegalStateException("API nguồn phim trả HTTP " + resp.statusCode() + " cho " + url);
        }
        return resp.body();
    }

    private void downloadPosterQuietly(String url, Path dest) {
        try {
            if (Files.isRegularFile(dest)) return;
            PosterPayload p = fetchPoster(url);
            if (p.bytes().length > 200) {
                Files.write(dest, p.bytes());
            }
        } catch (Exception ignored) {}
    }

    private record ProcessResult(int exitCode, String output) {}

    private ProcessResult runTrackedProcess(DownloadJob job, List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        job.activeProcesses.add(p);
        try {
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            return new ProcessResult(code, out);
        } finally {
            job.activeProcesses.remove(p);
        }
    }

    private ProcessResult runProcessSimple(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(p.waitFor(), out);
    }

    private String runCommandCapture(List<String> cmd, int timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        CompletableFuture<String> outFut = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
        boolean ok = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!ok) {
            p.destroyForcibly();
            throw new IllegalStateException("Lệnh phân tích link hết thời gian (" + timeoutSec + "s).");
        }
        String out = outFut.get(5, TimeUnit.SECONDS);
        if (p.exitValue() != 0) {
            throw new IllegalStateException("Không phân tích được link (mã " + p.exitValue() + "): " + out);
        }
        return out;
    }

    private static boolean isDirectStreamUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains(".m3u8") || lower.endsWith(".mp4") || lower.contains(".mp4?") || lower.contains("mime_type=video_mp4");
    }

    private static String normalizeImgUrl(String raw, String cdnBase) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        if (t.startsWith("http://") || t.startsWith("https://")) return t;
        if (t.startsWith("//")) return "https:" + t;
        if (t.startsWith("/")) return cdnBase + t;
        return cdnBase + "/" + t;
    }

    private static boolean isEpisodeDownloaded(Path movieFolder, String epName, int index) {
        String stem = buildEpisodeFileStem(epName, index);
        Path f = movieFolder.resolve(stem + ".mp4");
        try {
            return Files.isRegularFile(f) && Files.size(f) > 100_000L;
        } catch (IOException e) {
            return false;
        }
    }

    public static String buildEpisodeFileStem(String epName, int index) {
        String safe = sanitizeFileName(epName);
        if (safe.isBlank() || safe.matches("^\\d+$")) {
            return String.format(Locale.ROOT, "Tap_%02d", Math.max(1, index));
        }
        if (safe.matches("(?i)^t[aạậ][p][_\\s-]?\\d+$")) {
            String digits = safe.replaceAll("\\D+", "");
            if (!digits.isEmpty()) {
                return String.format(Locale.ROOT, "Tap_%02d", Integer.parseInt(digits));
            }
        }
        return String.format(Locale.ROOT, "%02d_%s", Math.max(1, index), safe);
    }

    public static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) return "video";
        String s = raw.replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]+", "_")
                .replaceAll("\\s+", " ")
                .trim()
                .replaceAll("^\\.+|\\.+$", "");
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return s.isEmpty() ? "video" : s;
    }

    private static String formatDuration(long sec) {
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        return h > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.ROOT, "%02d:%02d", m, s);
    }
}
