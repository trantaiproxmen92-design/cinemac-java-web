package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.GoogleAccount;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure Java 17 Chrome DevTools Protocol (CDP) automation service.
 * - Opens a clean normal Edge window (no automation/debug flags) so Google Sign-In never blocks Gmail login
 * - Launches Edge in headless CDP mode (`--remote-allow-origins=*`) for background translation
 * - Persists account status in `du_lieu/tai_khoan_google.json`
 */
@Service
public class CdpAiStudioService {

    private final CineMacProperties props;
    private final ObjectMapper mapper;
    private final AppLogService appLog;
    private final HttpClient httpClient;
    private final Map<String, Process> runningBrowsers = new ConcurrentHashMap<>();
    private final Map<String, GoogleAccount> accounts = new ConcurrentHashMap<>();
    private final Map<String, Object> accountLocks = new ConcurrentHashMap<>();

    public CdpAiStudioService(CineMacProperties props, ObjectMapper mapper, AppLogService appLog) {
        this.props = props;
        this.mapper = mapper;
        this.appLog = appLog;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        initAccounts();
    }

    private void initAccounts() {
        Path file = accountsFilePath();
        if (Files.exists(file)) {
            try {
                Map<String, GoogleAccount> loaded = mapper.readValue(file.toFile(), new TypeReference<>() {});
                if (loaded != null && !loaded.isEmpty()) {
                    accounts.putAll(loaded);
                    return;
                }
            } catch (Exception e) {
                appLog.warn("CDP", "Không đọc được tai_khoan_google.json, dùng mặc định: " + e.getMessage());
            }
        }
        accounts.put("1", new GoogleAccount("1", "Tài khoản Gmail #1", 9222));
        accounts.put("2", new GoogleAccount("2", "Tài khoản Gmail #2", 9223));
        saveAccounts();
    }

    private Path accountsFilePath() {
        return Paths.get(props.getDataDir(), "tai_khoan_google.json");
    }

    private synchronized void saveAccounts() {
        try {
            Path file = accountsFilePath();
            Files.createDirectories(file.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), accounts);
        } catch (Exception e) {
            appLog.warn("CDP", "Lỗi lưu tai_khoan_google.json: " + e.getMessage());
        }
    }

    public List<GoogleAccount> listAccounts() {
        List<GoogleAccount> list = new ArrayList<>(accounts.values());
        list.sort(Comparator.comparing(GoogleAccount::getId));
        return list;
    }

    private Path profileDirFor(String accountId) {
        return Paths.get(props.getDataDir(), "chrome_ai", "acc_" + accountId).toAbsolutePath().normalize();
    }

    private Object lockFor(String accountId) {
        return accountLocks.computeIfAbsent(accountId, k -> new Object());
    }

    /**
     * Step 1 (headless=false): Open visible Edge window (via Start-Process -WindowStyle Normal)
     * without debug/automation flags so Google allows Gmail login.
     * Step 2 (headless=true): Restart Edge in headless CDP mode (`--remote-allow-origins=*`) and verify login.
     */
    public GoogleAccount openLoginBrowser(String accountId, boolean headless) throws Exception {
        synchronized (lockFor(accountId)) {
            return openLoginBrowserInternal(accountId, headless);
        }
    }

    private GoogleAccount openLoginBrowserInternal(String accountId, boolean headless) throws Exception {
        Path browserExe = Paths.get(props.getBrowserPath());
        if (!Files.exists(browserExe)) {
            throw new IllegalStateException("Không tìm thấy trình duyệt Edge tại: " + props.getBrowserPath());
        }

        GoogleAccount acc = accounts.computeIfAbsent(accountId,
                id -> new GoogleAccount(id, "Tài khoản Gmail #" + id, 9221 + Integer.parseInt(id)));

        stopBrowser(accountId);

        Path profileDir = profileDirFor(accountId);
        Files.createDirectories(profileDir);

        if (headless) {
            List<String> cmd = List.of(
                    props.getBrowserPath(),
                    "--headless=new",
                    "--remote-debugging-port=" + acc.getDebugPort(),
                    "--remote-allow-origins=*",
                    "--user-data-dir=" + profileDir,
                    "--no-first-run",
                    "--no-default-browser-check",
                    "--disable-blink-features=AutomationControlled",
                    "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions",
                    "--disable-background-timer-throttling",
                    "--disable-backgrounding-occluded-windows",
                    "--disable-renderer-backgrounding",
                    props.getAistudioUrl()
            );
            appLog.info("CDP", "Đang mở Edge chạy ngầm cho Tài khoản #" + accountId + " trên port " + acc.getDebugPort());
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            runningBrowsers.put(accountId, p);

            waitForDebugPort(acc.getDebugPort(), 15);
            return checkAccountStatus(accountId);
        }

        String loginUrl = "https://accounts.google.com/ServiceLogin?continue="
                + java.net.URLEncoder.encode(props.getAistudioUrl(), java.nio.charset.StandardCharsets.UTF_8);

        List<String> edgeArgs = List.of(
                "--user-data-dir=" + profileDir,
                "--no-first-run",
                "--no-default-browser-check",
                "--new-window",
                "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions",
                "--window-position=90,55",
                "--window-size=1220,820",
                loginUrl
        );

        appLog.info("CDP", "Đang mở cửa sổ Edge hiển thị cho Tài khoản #" + accountId + " (" + profileDir + ")...");
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            String psArgs = edgeArgs.stream()
                    .map(a -> "'" + a.replace("'", "''") + "'")
                    .collect(java.util.stream.Collectors.joining(","));
            String psScript = "Start-Process -FilePath '"
                    + props.getBrowserPath().replace("'", "''")
                    + "' -WindowStyle Normal -ArgumentList @(" + psArgs + ")";
            Process p = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", psScript)
                    .redirectErrorStream(true)
                    .start();
            p.waitFor(5, TimeUnit.SECONDS);
        } else {
            List<String> cmd = new ArrayList<>();
            cmd.add(props.getBrowserPath());
            cmd.addAll(edgeArgs);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            runningBrowsers.put(accountId, p);
        }

        acc.setStatus("Đang mở cửa sổ đăng nhập Gmail — hãy đăng nhập rồi bấm Xác Nhận");
        saveAccounts();
        return acc;
    }

    public GoogleAccount checkAccountStatus(String accountId) {
        synchronized (lockFor(accountId)) {
            return checkAccountStatusInternal(accountId);
        }
    }

    private GoogleAccount checkAccountStatusInternal(String accountId) {
        GoogleAccount acc = accounts.get(accountId);
        if (acc == null) {
            throw new IllegalArgumentException("Không tìm thấy tài khoản #" + accountId);
        }
        if (!isPortAlive(acc.getDebugPort())) {
            acc.setStatus("Chưa chạy ngầm (Port " + acc.getDebugPort() + " đóng)");
            saveAccounts();
            return acc;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + acc.getDebugPort() + "/json"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode list = mapper.readTree(res.body());
            String detectedUrl = "";
            StringBuilder tabsLog = new StringBuilder();
            for (JsonNode tab : list) {
                if ("page".equals(tab.path("type").asText())) {
                    String title = tab.path("title").asText("");
                    String url = tab.path("url").asText("");
                    if (!tabsLog.isEmpty()) tabsLog.append(" | ");
                    tabsLog.append("\"").append(title).append("\" (").append(url).append(")");
                    if (detectedUrl.isEmpty() || url.contains("aistudio.google.com") || url.contains("accounts.google.com")) {
                        detectedUrl = url;
                    }
                }
            }
            if (!tabsLog.isEmpty()) {
                appLog.info("CDP", "[Acc #" + accountId + "] Các tab đang mở (port " + acc.getDebugPort() + "): " + tabsLog);
            }
            if (detectedUrl.contains("accounts.google.com")) {
                acc.setStatus("Chưa đăng nhập Gmail (vui lòng bấm Mở Cửa Sổ Login)");
                appLog.warn("CDP", "Tài khoản #" + accountId + " bị chuyển hướng tới trang đăng nhập: " + detectedUrl);
            } else if (detectedUrl.contains("aistudio.google.com")) {
                acc.setStatus("Sẵn sàng chạy ngầm (Port " + acc.getDebugPort() + ")");
                appLog.info("CDP", "Tài khoản #" + accountId + " đã đăng nhập & sẵn sàng chạy ngầm trên port " + acc.getDebugPort());
            } else {
                acc.setStatus("Đang chạy ngầm (Port " + acc.getDebugPort() + ")");
                appLog.info("CDP", "Tài khoản #" + accountId + " đang chạy ngầm, URL tab hiện tại: " + detectedUrl);
            }
        } catch (Exception e) {
            acc.setStatus("Lỗi kiểm tra CDP: " + e.getMessage());
            appLog.error("CDP", "Lỗi kiểm tra trạng thái Tài khoản #" + accountId, e);
        }
        saveAccounts();
        return acc;
    }

    public GoogleAccount stopAccountBrowser(String accountId) {
        synchronized (lockFor(accountId)) {
            GoogleAccount acc = accounts.get(accountId);
            if (acc == null) {
                throw new IllegalArgumentException("Không tìm thấy tài khoản #" + accountId);
            }
            stopBrowser(accountId);
            acc.setStatus("Đã tắt trình duyệt");
            saveAccounts();
            return acc;
        }
    }

    public void stopBrowser(String accountId) {
        int killed = 0;
        Process existing = runningBrowsers.remove(accountId);
        if (existing != null && existing.isAlive()) {
            existing.destroy();
            killed++;
        }

        Path profileDir = profileDirFor(accountId);
        String exactProfilePath = profileDir.toString().toLowerCase(Locale.ROOT);

        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            try {
                String escapedPath = exactProfilePath.replace("'", "''");
                String psScript = "$n=0; Get-CimInstance Win32_Process -Filter \"Name = 'msedge.exe'\" | "
                        + "Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains('" + escapedPath + "') } | "
                        + "ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue; $n++ }; "
                        + "Write-Output $n";
                Process p = new ProcessBuilder(
                        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", psScript)
                        .redirectErrorStream(true)
                        .start();
                String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
                p.waitFor(5, TimeUnit.SECONDS);
                if (!out.isEmpty()) {
                    try { killed += Integer.parseInt(out.lines().reduce((a, b) -> b).orElse("0").trim()); }
                    catch (NumberFormatException ignored) {}
                }
            } catch (Exception e) {
                appLog.warn("CDP", "Lỗi đóng tiến trình Edge qua WMI cho Tài khoản #" + accountId + ": " + e.getMessage());
            }
        } else {
            List<ProcessHandle> targets = ProcessHandle.allProcesses()
                    .filter(ph -> {
                        Optional<String> cmd = ph.info().commandLine();
                        return cmd.isPresent() && cmd.get().toLowerCase(Locale.ROOT).contains(exactProfilePath);
                    })
                    .toList();
            for (ProcessHandle ph : targets) {
                try {
                    if (ph.isAlive()) {
                        ph.destroy();
                        killed++;
                    }
                } catch (Exception ignored) {}
            }
            for (ProcessHandle ph : targets) {
                if (ph.isAlive()) {
                    try { ph.destroyForcibly(); } catch (Exception ignored) {}
                }
            }
        }

        // Wait up to 3s for Edge profile lockfile and CDP port to release
        Path lockFile = profileDir.resolve("lockfile");
        GoogleAccount acc = accounts.get(accountId);
        int port = acc != null ? acc.getDebugPort() : -1;
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            boolean locked = Files.exists(lockFile);
            boolean portBusy = port > 0 && isPortAlive(port);
            if (!locked && !portBusy) break;
            try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
        }

        if (killed > 0) {
            appLog.info("CDP", "Đã đóng " + killed + " tiến trình Edge của Tài khoản #" + accountId);
        }
    }

    /**
     * Connects to the running browser's CDP WebSocket and runs a prompt on AI Studio Web.
     */
    public String runPromptOnAiStudio(String accountId, String prompt, int timeoutSec) throws Exception {
        GoogleAccount acc = accounts.get(accountId);
        if (acc == null) {
            throw new IllegalArgumentException("Không tìm thấy tài khoản #" + accountId);
        }

        if (!isPortAlive(acc.getDebugPort())) {
            appLog.info("CDP", "Tài khoản #" + accountId + " chưa mở CDP port, tự khởi động chạy ngầm...");
            openLoginBrowser(accountId, true);
        }

        long startMs = System.currentTimeMillis();
        int promptLines = prompt.split("\\R").length;
        appLog.info("CDP", String.format(Locale.ROOT,
                "[Acc #%s] Bắt đầu phiên dịch AI Studio chạy ngầm (port %d, %d ký tự, %d dòng)",
                accountId, acc.getDebugPort(), prompt.length(), promptLines));

        String wsUrl = createOrGetAiStudioTabWsUrl(acc.getDebugPort());
        appLog.info("CDP", "[Acc #" + accountId + "] Đã kết nối WebSocket CDP: " + wsUrl);

        try (CdpSession cdp = new CdpSession(httpClient, mapper, wsUrl)) {
            appLog.info("CDP", "[Acc #" + accountId + "] Đang điều hướng tới " + props.getAistudioUrl());
            cdp.call("Page.navigate", Map.of("url", props.getAistudioUrl()));
            Thread.sleep(3000);

            String currentUrl = cdp.evalString("window.location.href");
            String pageTitle = cdp.evalString("document.title");
            appLog.info("CDP", String.format(Locale.ROOT,
                    "[Acc #%s] Đang ở trang: title=\"%s\" | url=%s", accountId, pageTitle, currentUrl));
            if (currentUrl.contains("accounts.google.com")) {
                acc.setStatus("Chưa đăng nhập Gmail (vui lòng bấm Mở Cửa Sổ Login)");
                saveAccounts();
                throw new IllegalStateException("Tài khoản #" + accountId + " chưa đăng nhập Gmail. Hãy mở 'Login AI Studio' để đăng nhập trước.");
            }

            String waitInputJs = """
                (() => {
                    const el = document.querySelector('textarea[aria-label*="prompt" i], textarea, ms-prompt-input-wrapper textarea, [contenteditable="true"]');
                    return el ? true : false;
                })()
                """;
            waitForJsTrue(cdp, accountId, waitInputJs, 25);

            String escapedPrompt = mapper.writeValueAsString(prompt);
            String injectJs = """
                (() => {
                    const text = %s;
                    const ta = document.querySelector('textarea[aria-label*="prompt" i], ms-prompt-input-wrapper textarea, textarea');
                    if (ta) {
                        const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                        setter.call(ta, text);
                        ta.dispatchEvent(new Event('input', { bubbles: true }));
                        ta.dispatchEvent(new Event('change', { bubbles: true }));
                        return 'TEXTAREA_OK';
                    }
                    const ce = document.querySelector('[contenteditable="true"]');
                    if (ce) {
                        ce.focus();
                        ce.innerText = text;
                        ce.dispatchEvent(new InputEvent('input', { bubbles: true }));
                        return 'CE_OK';
                    }
                    return 'NO_INPUT';
                })()
                """.formatted(escapedPrompt);

            String injectRes = cdp.evalString(injectJs);
            String promptPreview = previewLine(prompt, 80);
            appLog.info("CDP", String.format(Locale.ROOT,
                    "[Acc #%s] Đã bơm prompt (%s | %d ký tự): \"%s\"",
                    accountId, injectRes, prompt.length(), promptPreview));
            if ("NO_INPUT".equals(injectRes)) {
                throw new IllegalStateException("Không tìm thấy ô nhập prompt trên AI Studio (có thể chưa đăng nhập Gmail).");
            }
            Thread.sleep(600);

            String clickRunJs = """
                (() => {
                    const btn = document.querySelector('button[aria-label*="Run" i], button.run-button, ms-run-button button');
                    if (btn && !btn.disabled) { btn.click(); return 'CLICKED'; }
                    return 'NOT_FOUND';
                })()
                """;
            String clickRes = cdp.evalString(clickRunJs);
            if ("CLICKED".equals(clickRes)) {
                appLog.info("CDP", "[Acc #" + accountId + "] Đã bấm nút Run, chờ AI Studio sinh câu trả lời...");
            } else {
                appLog.info("CDP", "[Acc #" + accountId + "] Không thấy nút Run (" + clickRes + "), gửi phím tắt Ctrl+Enter...");
                cdp.call("Input.dispatchKeyEvent", Map.of(
                        "type", "keyDown", "modifiers", 2, "windowsVirtualKeyCode", 13, "key", "Enter"));
                cdp.call("Input.dispatchKeyEvent", Map.of(
                        "type", "keyUp", "modifiers", 2, "windowsVirtualKeyCode", 13, "key", "Enter"));
            }

            String reply = pollAiStudioResponse(cdp, accountId, startMs, timeoutSec);
            double totalSec = (System.currentTimeMillis() - startMs) / 1000.0;
            int replyLines = reply.isEmpty() ? 0 : reply.split("\\R").length;
            appLog.info("CDP", String.format(Locale.ROOT,
                    "[Acc #%s] Hoàn tất bản dịch sau %.1fs (%d ký tự, %d dòng) | mẫu dòng đầu: \"%s\"",
                    accountId, totalSec, reply.length(), replyLines, previewLine(reply, 80)));
            return reply;
        }
    }

    private String pollAiStudioResponse(CdpSession cdp, String accountId, long sessionStartMs, int timeoutSec) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        String lastText = "";
        int lastLoggedLen = 0;
        int stableTicks = 0;
        int tick = 0;

        String extractJs = """
            (() => {
                const stopBtn = document.querySelector('button[aria-label*="Stop" i]');
                const turns = document.querySelectorAll('ms-chat-turn[data-turn-role="Model"], .model-prompt-container, ms-cmark-node');
                let text = '';
                if (turns.length > 0) {
                    text = turns[turns.length - 1].innerText || '';
                }
                return JSON.stringify({ generating: !!stopBtn, text: text.trim() });
            })()
            """;

        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1200);
            tick++;
            String raw = cdp.evalString(extractJs);
            if (raw == null || raw.isBlank()) continue;
            JsonNode node = mapper.readTree(raw);
            boolean generating = node.path("generating").asBoolean(false);
            String text = node.path("text").asText("");

            if (tick % 2 == 0 || (text.length() - lastLoggedLen >= 80)) {
                double elapsedSec = (System.currentTimeMillis() - sessionStartMs) / 1000.0;
                int lines = text.isEmpty() ? 0 : text.split("\\R").length;
                String statusStr = generating ? "đang sinh" : "chờ ổn định";
                String latestLine = lastLinePreview(text, 80);
                appLog.info("CDP", String.format(Locale.ROOT,
                        "[Acc #%s] AI Studio đang trả kết quả... (%.1fs | %d ký tự, %d dòng | trạng thái: %s) | dòng mới nhất: \"%s\"",
                        accountId, elapsedSec, text.length(), lines, statusStr, latestLine));
                lastLoggedLen = text.length();
            }

            if (!text.isEmpty() && text.equals(lastText) && !generating) {
                stableTicks++;
                if (stableTicks >= 2) {
                    return text;
                }
            } else {
                stableTicks = 0;
                lastText = text;
            }
        }
        if (!lastText.isEmpty()) {
            appLog.warn("CDP", "[Acc #" + accountId + "] Hết timeout nhưng đã thu được văn bản tạm thời (" + lastText.length() + " ký tự).");
            return lastText;
        }
        throw new TimeoutException("AI Studio Web phản hồi quá thời gian (" + timeoutSec + "s).");
    }

    private void waitForJsTrue(CdpSession cdp, String accountId, String js, int maxSeconds) throws Exception {
        long startMs = System.currentTimeMillis();
        long deadline = startMs + maxSeconds * 1000L;
        long nextLogMs = startMs;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(cdp.evalBoolean(js))) {
                double sec = (System.currentTimeMillis() - startMs) / 1000.0;
                appLog.info("CDP", String.format(Locale.ROOT, "[Acc #%s] Đã thấy ô nhập prompt sau %.1fs", accountId, sec));
                return;
            }
            long now = System.currentTimeMillis();
            if (now >= nextLogMs) {
                double sec = (now - startMs) / 1000.0;
                String title = cdp.evalString("document.title");
                String url = cdp.evalString("window.location.href");
                appLog.info("CDP", String.format(Locale.ROOT,
                        "[Acc #%s] Đang chờ ô nhập prompt... (%.1fs | title=\"%s\" | url=%s)",
                        accountId, sec, title, url));
                nextLogMs = now + 4000L;
            }
            Thread.sleep(700);
        }
        throw new TimeoutException("Hết thời gian chờ phần tử trên AI Studio Web.");
    }

    private static String previewLine(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        String first = text.split("\\R", 2)[0].trim();
        return first.length() <= maxLen ? first : first.substring(0, maxLen) + "...";
    }

    private static String lastLinePreview(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        String[] lines = text.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (!t.isEmpty()) {
                return t.length() <= maxLen ? t : t.substring(0, maxLen) + "...";
            }
        }
        return "";
    }

    private boolean isPortAlive(int port) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                    .timeout(Duration.ofSeconds(2)).GET().build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private void waitForDebugPort(int port, int maxSec) throws InterruptedException {
        for (int i = 0; i < maxSec * 2; i++) {
            if (isPortAlive(port)) return;
            Thread.sleep(500);
        }
        throw new IllegalStateException("Trình duyệt không mở được cổng CDP " + port + " (có thể profile đang bị tiến trình Edge khác giữ).");
    }

    private String createOrGetAiStudioTabWsUrl(int port) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode list = mapper.readTree(res.body());
        for (JsonNode tab : list) {
            if ("page".equals(tab.path("type").asText()) && tab.has("webSocketDebuggerUrl")) {
                return tab.get("webSocketDebuggerUrl").asText();
            }
        }
        HttpRequest newTab = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/new?" + props.getAistudioUrl()))
                .PUT(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> newRes = httpClient.send(newTab, HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(newRes.body()).get("webSocketDebuggerUrl").asText();
    }

    @PreDestroy
    public void shutdown() {
        for (String id : List.copyOf(runningBrowsers.keySet())) {
            stopBrowser(id);
        }
    }

    private static class CdpSession implements AutoCloseable, WebSocket.Listener {
        private final ObjectMapper mapper;
        private final WebSocket ws;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final StringBuilder frameBuffer = new StringBuilder();

        CdpSession(HttpClient client, ObjectMapper mapper, String wsUrl) throws Exception {
            this.mapper = mapper;
            this.ws = client.newWebSocketBuilder()
                    .buildAsync(URI.create(wsUrl), this)
                    .get(10, TimeUnit.SECONDS);
        }

        JsonNode call(String method, Map<String, ?> params) throws Exception {
            int id = seq.getAndIncrement();
            ObjectNode payload = mapper.createObjectNode();
            payload.put("id", id);
            payload.put("method", method);
            if (params != null) {
                payload.set("params", mapper.valueToTree(params));
            }
            CompletableFuture<JsonNode> fut = new CompletableFuture<>();
            pending.put(id, fut);
            ws.sendText(mapper.writeValueAsString(payload), true);
            return fut.get(30, TimeUnit.SECONDS);
        }

        String evalString(String js) throws Exception {
            JsonNode res = call("Runtime.evaluate", Map.of("expression", js, "returnByValue", true));
            return res.path("result").path("result").path("value").asText("");
        }

        Boolean evalBoolean(String js) throws Exception {
            JsonNode res = call("Runtime.evaluate", Map.of("expression", js, "returnByValue", true));
            return res.path("result").path("result").path("value").asBoolean(false);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            frameBuffer.append(data);
            if (last) {
                String msg = frameBuffer.toString();
                frameBuffer.setLength(0);
                try {
                    JsonNode node = mapper.readTree(msg);
                    if (node.has("id")) {
                        CompletableFuture<JsonNode> fut = pending.remove(node.get("id").asInt());
                        if (fut != null) fut.complete(node);
                    }
                } catch (Exception ignored) {}
            }
            return WebSocket.Listener.super.onText(webSocket, data, last);
        }

        @Override
        public void close() {
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS); }
            catch (Exception ignored) {}
        }
    }
}
