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
    private volatile String cachedDesktopName;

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

    public List<String> getReadyAccountIds() {
        List<String> ready = new ArrayList<>();
        for (GoogleAccount acc : listAccounts()) {
            if (!acc.isEnabledAiStudio()) continue;
            String st = acc.getStatus() != null ? acc.getStatus() : "";
            if (st.contains("Chưa đăng nhập") || st.contains("Chưa thấy phiên")) continue;
            if (st.contains("Sẵn sàng") || st.contains("Đang chạy ngầm") || isPortAlive(acc.getDebugPort())) {
                ready.add(acc.getId());
            }
        }
        return ready.isEmpty() ? List.of("1") : ready;
    }

    private Path profileDirFor(String accountId) {
        return Paths.get(props.getDataDir(), "chrome_ai", "acc_" + accountId).toAbsolutePath().normalize();
    }

    private Object lockFor(String accountId) {
        return accountLocks.computeIfAbsent(accountId, k -> new Object());
    }

    public Map<String, Object> getDesktopEnvironment() {
        boolean isWin = isWindows();
        String desktopName = isWin ? detectWindowsDesktopName() : "Default";
        boolean interactive = !isWin || "Default".equalsIgnoreCase(desktopName);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("isWindows", isWin);
        info.put("desktopName", desktopName);
        info.put("interactiveDesktop", interactive);
        info.put("browserPath", props.getBrowserPath());
        info.put("workingDir", Paths.get("").toAbsolutePath().normalize().toString());
        info.put("batPath", Paths.get("Chay_CineMac_Java_Web.bat").toAbsolutePath().normalize().toString());
        return info;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String encodePowerShell(String script) {
        return Base64.getEncoder().encodeToString(
                script.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
    }

    private String detectWindowsDesktopName() {
        String existing = cachedDesktopName;
        if (existing != null) return existing;
        try {
            String psScript = """
                    Add-Type -TypeDefinition @"
                    using System;
                    using System.Runtime.InteropServices;
                    using System.Text;
                    public class CineMacDesktopDiag {
                        [DllImport("user32.dll")] public static extern IntPtr GetThreadDesktop(int dwThreadId);
                        [DllImport("kernel32.dll")] public static extern int GetCurrentThreadId();
                        [DllImport("user32.dll", CharSet=CharSet.Unicode)]
                        public static extern bool GetUserObjectInformationW(IntPtr hObj, int nIndex, byte[] pvInfo, int nLength, out int lpnLengthNeeded);
                        public static string GetName() {
                            IntPtr h = GetThreadDesktop(GetCurrentThreadId());
                            int needed = 0;
                            GetUserObjectInformationW(h, 2, null, 0, out needed);
                            if (needed <= 0) return "unknown";
                            byte[] buf = new byte[needed];
                            if (!GetUserObjectInformationW(h, 2, buf, buf.Length, out needed)) return "unknown";
                            return Encoding.Unicode.GetString(buf).TrimEnd('\\0');
                        }
                    }
                    "@
                    Write-Output ([CineMacDesktopDiag]::GetName())
                    """;
            Process p = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-OutputFormat", "Text", "-EncodedCommand", encodePowerShell(psScript))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished || p.exitValue() != 0 || out.isBlank()) {
                return "unknown";
            }
            String lastLine = out.lines().map(String::trim).filter(s -> !s.isEmpty()).reduce((a, b) -> b).orElse("unknown");
            cachedDesktopName = lastLine;
            return lastLine;
        } catch (Exception e) {
            appLog.warn("CDP", "Không kiểm tra được Windows desktop hiện tại: " + e.getMessage());
            return "unknown";
        }
    }

    /**
     * Step 1 (headless=false): Open visible Edge window without debug/automation flags
     * so Google Sign-In never blocks Gmail login, and bring it to foreground on Windows.
     * Step 2 (headless=true): Restart Edge in headless CDP mode (`--remote-allow-origins=*`) and verify login.
     */
    public GoogleAccount openLoginBrowser(String accountId, boolean headless) throws Exception {
        synchronized (lockFor(accountId)) {
            return openLoginBrowserInternal(accountId, headless);
        }
    }

    private GoogleAccount openLoginBrowserInternal(String accountId, boolean headless) throws Exception {
        Path browserExe = Paths.get(props.getBrowserPath()).toAbsolutePath().normalize();
        if (!Files.exists(browserExe)) {
            throw new IllegalStateException("Không tìm thấy trình duyệt Edge tại: " + browserExe);
        }

        GoogleAccount acc = accounts.get(accountId);
        if (acc == null) {
            int numericId;
            try {
                numericId = Integer.parseInt(accountId);
            } catch (NumberFormatException e) {
                throw new NoSuchElementException("Không tìm thấy tài khoản #" + accountId);
            }
            acc = accounts.computeIfAbsent(accountId,
                    id -> new GoogleAccount(id, "Tài khoản Gmail #" + id, 9221 + numericId));
        }

        stopBrowser(accountId);

        Path profileDir = profileDirFor(accountId);
        Files.createDirectories(profileDir);

        if (headless) {
            List<String> cmd = List.of(
                    browserExe.toString(),
                    "--headless=new",
                    "--remote-debugging-port=" + acc.getDebugPort(),
                    "--remote-allow-origins=*",
                    "--user-data-dir=" + profileDir,
                    "--profile-directory=Default",
                    "--disable-background-mode",
                    "--no-first-run",
                    "--no-default-browser-check",
                    "--user-agent=Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0",
                    "--disable-blink-features=AutomationControlled",
                    "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions",
                    "--disable-background-timer-throttling",
                    "--disable-backgrounding-occluded-windows",
                    "--disable-renderer-backgrounding",
                    props.getAistudioUrl()
            );
            appLog.info("CDP", "Đang mở Edge chạy ngầm cho Tài khoản #" + accountId + " trên port " + acc.getDebugPort());
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            runningBrowsers.put(accountId, p);

            waitForDebugPort(acc.getDebugPort(), 15);
            waitForInitialTabNavigation(acc.getDebugPort(), 10);
            return checkAccountStatus(accountId);
        }

        String loginUrl = "https://accounts.google.com/ServiceLogin?continue="
                + java.net.URLEncoder.encode(props.getAistudioUrl(), java.nio.charset.StandardCharsets.UTF_8);

        List<String> cmd = List.of(
                browserExe.toString(),
                "--user-data-dir=" + profileDir,
                "--profile-directory=Default",
                "--disable-background-mode",
                "--no-first-run",
                "--no-default-browser-check",
                "--new-window",
                "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions",
                "--window-position=90,55",
                "--window-size=1220,820",
                loginUrl
        );

        appLog.info("CDP", "Đang mở cửa sổ Edge hiển thị cho Tài khoản #" + accountId + " (" + profileDir + ")...");
        Process p = new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        runningBrowsers.put(accountId, p);

        if (isWindows()) {
            waitAndFocusEdgeWindow(accountId, profileDir, 6);
        }

        acc.setStatus("Đang mở cửa sổ đăng nhập Gmail — hãy đăng nhập rồi bấm Xác Nhận");
        saveAccounts();
        return acc;
    }

    private void waitAndFocusEdgeWindow(String accountId, Path profileDir, int maxWaitSec) {
        String escapedProfile = profileDir.toString().toLowerCase(Locale.ROOT).replace("'", "''");
        String psScript = """
                Add-Type -TypeDefinition @"
                using System;
                using System.Runtime.InteropServices;
                public class CineMacWinFocus {
                    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
                    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
                    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);
                }
                "@
                $target = '%s'
                $deadline = (Get-Date).AddSeconds(%d)
                $foundHandle = [IntPtr]::Zero
                $foundPid = 0
                $hasAnyProc = $false
                while ((Get-Date) -lt $deadline) {
                    $procs = Get-CimInstance Win32_Process -Filter "Name = 'msedge.exe'" |
                        Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($target) }
                    if ($procs) { $hasAnyProc = $true }
                    foreach ($cp in $procs) {
                        $gp = Get-Process -Id $cp.ProcessId -ErrorAction SilentlyContinue
                        if ($gp -and $gp.MainWindowHandle -ne 0) {
                            $foundHandle = $gp.MainWindowHandle
                            $foundPid = $gp.Id
                            break
                        }
                    }
                    if ($foundHandle -ne [IntPtr]::Zero) { break }
                    Start-Sleep -Milliseconds 300
                }
                if ($foundHandle -ne [IntPtr]::Zero) {
                    [CineMacWinFocus]::ShowWindow($foundHandle, 9) | Out-Null
                    [CineMacWinFocus]::SetWindowPos($foundHandle, [IntPtr](-1), 0, 0, 0, 0, 0x0043) | Out-Null
                    [CineMacWinFocus]::SetWindowPos($foundHandle, [IntPtr](-2), 0, 0, 0, 0, 0x0043) | Out-Null
                    [CineMacWinFocus]::SetForegroundWindow($foundHandle) | Out-Null
                    Write-Output "FOCUSED|$foundPid|$foundHandle"
                } elseif ($hasAnyProc) {
                    Write-Output "RUNNING_NO_HANDLE"
                } else {
                    Write-Output "NO_PROCESS"
                }
                """.formatted(escapedProfile, maxWaitSec);

        try {
            Process p = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-OutputFormat", "Text", "-EncodedCommand", encodePowerShell(psScript))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            p.waitFor(maxWaitSec + 5, TimeUnit.SECONDS);
            String result = out.lines().map(String::trim).filter(s -> !s.isEmpty()).reduce((a, b) -> b).orElse("NO_PROCESS");
            if (result.startsWith("FOCUSED|")) {
                appLog.info("CDP", "Đã mở và đưa cửa sổ Edge Tài khoản #" + accountId + " lên phía trước (" + result + ")");
            } else if ("RUNNING_NO_HANDLE".equals(result)) {
                appLog.warn("CDP", "Tiến trình Edge Tài khoản #" + accountId + " đang chạy nhưng chưa nhận được MainWindowHandle.");
            } else {
                throw new IllegalStateException("Không khởi chạy được cửa sổ Edge cho Tài khoản #" + accountId + " (" + result + ").");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            appLog.warn("CDP", "Không focus được cửa sổ Edge Tài khoản #" + accountId + ": " + e.getMessage());
        }
    }

    public GoogleAccount checkAccountStatus(String accountId) {
        synchronized (lockFor(accountId)) {
            return checkAccountStatusInternal(accountId);
        }
    }

    private GoogleAccount checkAccountStatusInternal(String accountId) {
        GoogleAccount acc = accounts.get(accountId);
        if (acc == null) {
            throw new NoSuchElementException("Không tìm thấy tài khoản #" + accountId);
        }
        if (!isPortAlive(acc.getDebugPort())) {
            acc.setStatus("Chưa chạy ngầm (Port " + acc.getDebugPort() + " đóng)");
            saveAccounts();
            return acc;
        }
        try {
            JsonNode list = fetchTabsSettled(acc.getDebugPort(), 3);
            String detectedUrl = "";
            String pageWsUrl = "";
            StringBuilder tabsLog = new StringBuilder();
            for (JsonNode tab : list) {
                if ("page".equals(tab.path("type").asText())) {
                    String title = tab.path("title").asText("");
                    String url = tab.path("url").asText("");
                    String ws = tab.path("webSocketDebuggerUrl").asText("");
                    if (!tabsLog.isEmpty()) tabsLog.append(" | ");
                    tabsLog.append("\"").append(title).append("\" (").append(url).append(")");
                    if (detectedUrl.isEmpty() || url.contains("aistudio.google.com") || url.contains("accounts.google.com")) {
                        detectedUrl = url;
                        pageWsUrl = ws;
                    }
                }
            }
            if (!tabsLog.isEmpty()) {
                appLog.info("CDP", "[Acc #" + accountId + "] Các tab đang mở (port " + acc.getDebugPort() + "): " + tabsLog);
            }

            boolean hasGoogleAuthCookie = !pageWsUrl.isBlank() && hasGoogleAuthCookie(accountId, pageWsUrl);

            if (detectedUrl.contains("accounts.google.com")) {
                acc.setStatus("Chưa đăng nhập Gmail (vui lòng bấm Mở Cửa Sổ Login)");
                appLog.warn("CDP", "Tài khoản #" + accountId + " bị chuyển hướng tới trang đăng nhập: " + detectedUrl);
            } else if (detectedUrl.contains("aistudio.google.com") && hasGoogleAuthCookie) {
                acc.setStatus("Sẵn sàng chạy ngầm (Port " + acc.getDebugPort() + ")");
                appLog.info("CDP", "Tài khoản #" + accountId + " đã đăng nhập & sẵn sàng chạy ngầm trên port " + acc.getDebugPort());
            } else if (detectedUrl.contains("aistudio.google.com")) {
                acc.setStatus("Chưa thấy phiên đăng nhập Gmail trên AI Studio (hãy bấm 1. Mở Cửa Sổ Login và đăng nhập lại)");
                appLog.warn("CDP", "Tài khoản #" + accountId + " đang ở AI Studio nhưng thiếu cookie xác thực Google.");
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

    private JsonNode fetchTabsSettled(int port, int maxWaitSec) throws Exception {
        long deadline = System.currentTimeMillis() + maxWaitSec * 1000L;
        JsonNode list = mapper.createArrayNode();
        while (true) {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            list = mapper.readTree(res.body());
            boolean needsSettle = false;
            for (JsonNode tab : list) {
                if ("page".equals(tab.path("type").asText())) {
                    String url = tab.path("url").asText("");
                    String title = tab.path("title").asText("");
                    if (url.contains("aistudio.google.com") && title.isBlank()) {
                        needsSettle = true;
                        break;
                    }
                }
            }
            if (!needsSettle || System.currentTimeMillis() >= deadline) {
                return list;
            }
            Thread.sleep(500);
        }
    }

    private boolean hasGoogleAuthCookie(String accountId, String pageWsUrl) {
        Set<String> authCookieNames = Set.of("SID", "__Secure-1PSID", "__Secure-3PSID", "SAPISID", "__Secure-1PAPISID");
        try (CdpSession cdp = new CdpSession(httpClient, mapper, pageWsUrl)) {
            JsonNode res = cdp.call("Storage.getCookies", Map.of());
            JsonNode cookies = res.path("result").path("cookies");
            int total = 0;
            int authMatches = 0;
            if (cookies.isArray()) {
                for (JsonNode c : cookies) {
                    total++;
                    String domain = c.path("domain").asText("");
                    String name = c.path("name").asText("");
                    if (domain.contains("google.com") && authCookieNames.contains(name)) {
                        authMatches++;
                    }
                }
            }
            appLog.info("CDP", "[Acc #" + accountId + "] Kiểm tra cookie CDP: tổng=" + total + ", cookie xác thực Google=" + authMatches);
            return authMatches > 0;
        } catch (Exception e) {
            appLog.warn("CDP", "[Acc #" + accountId + "] Không đọc được cookie CDP: " + e.getMessage());
            return false;
        }
    }

    public GoogleAccount stopAccountBrowser(String accountId) {
        synchronized (lockFor(accountId)) {
            GoogleAccount acc = accounts.get(accountId);
            if (acc == null) {
                throw new NoSuchElementException("Không tìm thấy tài khoản #" + accountId);
            }
            stopBrowser(accountId);
            acc.setStatus("Đã tắt trình duyệt");
            saveAccounts();
            return acc;
        }
    }

    public void stopBrowser(String accountId) {
        GoogleAccount acc = accounts.get(accountId);
        int port = acc != null ? acc.getDebugPort() : -1;

        // Step A: If headless CDP is alive, ask Edge to close gracefully via Browser.close so cookies flush cleanly
        if (port > 0 && isPortAlive(port)) {
            closeGracefullyViaCdp(port);
        }

        Process existing = runningBrowsers.remove(accountId);
        Path profileDir = profileDirFor(accountId);
        String exactProfilePath = profileDir.toString().toLowerCase(Locale.ROOT);

        if (isWindows()) {
            try {
                String escapedPath = exactProfilePath.replace("'", "''");
                String psScript = """
                        $target = '%s'
                        $closedWindow = $false
                        $noWindowSince = $null
                        $procs = Get-CimInstance Win32_Process -Filter "Name = 'msedge.exe'" |
                            Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($target) }
                        foreach ($cp in $procs) {
                            $gp = Get-Process -Id $cp.ProcessId -ErrorAction SilentlyContinue
                            if ($gp -and $gp.MainWindowHandle -ne 0) {
                                if ($gp.CloseMainWindow()) { $closedWindow = $true }
                            }
                        }
                        $deadline = (Get-Date).AddSeconds(8)
                        $graceful = $true
                        while ((Get-Date) -lt $deadline) {
                            $alive = Get-CimInstance Win32_Process -Filter "Name = 'msedge.exe'" |
                                Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($target) }
                            if (-not $alive) { break }
                            $openWins = 0
                            foreach ($cp in $alive) {
                                $gp = Get-Process -Id $cp.ProcessId -ErrorAction SilentlyContinue
                                if ($gp -and $gp.MainWindowHandle -ne 0) { $openWins++ }
                            }
                            if ($closedWindow -and $openWins -eq 0) {
                                if (-not $noWindowSince) { $noWindowSince = Get-Date }
                                elseif (((Get-Date) - $noWindowSince).TotalMilliseconds -ge 2500) { break }
                            }
                            Start-Sleep -Milliseconds 250
                        }
                        $remaining = Get-CimInstance Win32_Process -Filter "Name = 'msedge.exe'" |
                            Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($target) }
                        $forced = 0
                        foreach ($cp in $remaining) {
                            $graceful = $false
                            Stop-Process -Id $cp.ProcessId -Force -ErrorAction SilentlyContinue
                            $forced++
                        }
                        $totalSeen = ($procs | Measure-Object).Count
                        if ($totalSeen -eq 0 -and $forced -eq 0) {
                            Write-Output "NONE"
                        } elseif ($graceful) {
                            Write-Output "GRACEFUL|$totalSeen"
                        } else {
                            Write-Output "FORCED|$totalSeen|$forced"
                        }
                        """.formatted(escapedPath);
                Process p = new ProcessBuilder(
                        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                        "-OutputFormat", "Text", "-EncodedCommand", encodePowerShell(psScript))
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
                p.waitFor(12, TimeUnit.SECONDS);
                String summary = out.lines().map(String::trim).filter(s -> !s.isEmpty()).reduce((a, b) -> b).orElse("NONE");
                if (!"NONE".equals(summary)) {
                    appLog.info("CDP", "Đóng Edge Tài khoản #" + accountId + " (" + summary + ")");
                }
            } catch (Exception e) {
                appLog.warn("CDP", "Lỗi đóng tiến trình Edge cho Tài khoản #" + accountId + ": " + e.getMessage());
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
                    if (ph.isAlive()) ph.destroy();
                } catch (Exception ignored) {}
            }
            long waitEnd = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < waitEnd && targets.stream().anyMatch(ProcessHandle::isAlive)) {
                try { Thread.sleep(200); } catch (InterruptedException e) { break; }
            }
            for (ProcessHandle ph : targets) {
                if (ph.isAlive()) {
                    try { ph.destroyForcibly(); } catch (Exception ignored) {}
                }
            }
        }

        if (existing != null && existing.isAlive()) {
            try {
                if (!existing.waitFor(1, TimeUnit.SECONDS)) {
                    existing.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        // Wait up to 3s for Edge profile lockfile and CDP port to release
        Path lockFile = profileDir.resolve("lockfile");
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            boolean locked = Files.exists(lockFile);
            boolean portBusy = port > 0 && isPortAlive(port);
            if (!locked && !portBusy) break;
            try { Thread.sleep(150); } catch (InterruptedException ignored) { break; }
        }
    }

    private void closeGracefullyViaCdp(int port) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                    .timeout(Duration.ofSeconds(2)).GET().build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            String browserWs = mapper.readTree(res.body()).path("webSocketDebuggerUrl").asText("");
            if (!browserWs.isBlank()) {
                try (CdpSession cdp = new CdpSession(httpClient, mapper, browserWs)) {
                    cdp.call("Browser.close", Map.of());
                }
                Thread.sleep(400);
            }
        } catch (Exception ignored) {}
    }

    /**
     * Connects to the running browser's CDP WebSocket and runs a prompt on AI Studio Web.
     */
    public String runPromptOnAiStudio(String accountId, String prompt, int timeoutSec) throws Exception {
        return runPromptOnAiStudio(accountId, prompt, timeoutSec, null);
    }

    public String runPromptOnAiStudio(String accountId, String prompt, int timeoutSec, Path imagePng) throws Exception {
        GoogleAccount acc = accounts.get(accountId);
        if (acc == null) {
            throw new NoSuchElementException("Không tìm thấy tài khoản #" + accountId);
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
                        ta.focus();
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
            if (imagePng != null && Files.isRegularFile(imagePng)) {
                try {
                    String b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(imagePng));
                    String pasteImgJs = """
                        (() => {
                            const b64 = %s;
                            const bin = atob(b64);
                            const arr = new Uint8Array(bin.length);
                            for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                            const file = new File([arr], 'storyboard_6frames.png', { type: 'image/png' });
                            const dt = new DataTransfer();
                            dt.items.add(file);
                            const target = document.querySelector('textarea[aria-label*="prompt" i], ms-prompt-input-wrapper textarea, textarea, [contenteditable="true"]');
                            if (!target) return 'NO_TARGET';
                            target.focus();
                            const evt = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
                            target.dispatchEvent(evt);
                            return 'PASTED';
                        })()
                        """.formatted(mapper.writeValueAsString(b64));
                    String pasteRes = cdp.evalString(pasteImgJs);
                    appLog.info("CDP", "[Acc #" + accountId + "] Đính kèm bảng 6 khung hình: " + pasteRes);
                    Thread.sleep(1500);
                } catch (Exception imgEx) {
                    appLog.warn("CDP", "[Acc #" + accountId + "] Bỏ qua đính kèm ảnh: " + imgEx.getMessage());
                }
            }
            Thread.sleep(600);

            String clickRunJs = """
                (() => {
                    const selectors = [
                        'ms-run-button button',
                        'button.ctrl-enter-submits',
                        'button.run-button'
                    ];
                    let btn = null;
                    let matched = '';
                    for (const sel of selectors) {
                        const cand = document.querySelector(sel);
                        if (cand) { btn = cand; matched = sel; break; }
                    }
                    if (!btn) {
                        for (const b of document.querySelectorAll('button')) {
                            const aria = (b.getAttribute('aria-label') || '').toLowerCase();
                            const txt = (b.innerText || '').trim().toLowerCase();
                            if (aria.includes('settings') || aria.includes('toggle')) continue;
                            if (/^run\\b/.test(txt) || /^run\\b/.test(aria)) {
                                btn = b;
                                matched = 'text:' + txt.split(/\\s+/)[0];
                                break;
                            }
                        }
                    }
                    if (!btn) return 'NOT_FOUND';
                    if (btn.disabled || btn.getAttribute('aria-disabled') === 'true') {
                        return 'DISABLED|' + matched;
                    }
                    btn.click();
                    return 'CLICKED|' + matched;
                })()
                """;
            String clickRes = cdp.evalString(clickRunJs);
            if (clickRes.startsWith("CLICKED")) {
                appLog.info("CDP", "[Acc #" + accountId + "] Đã bấm nút Run (" + clickRes + "), xác nhận gửi prompt...");
            } else {
                appLog.info("CDP", "[Acc #" + accountId + "] Không bấm được nút Run (" + clickRes + "), gửi phím tắt Ctrl+Enter...");
                sendCtrlEnterToPrompt(cdp);
            }

            Thread.sleep(800);
            String verifySubmittedJs = """
                (() => {
                    const ta = document.querySelector('textarea[aria-label*="prompt" i], ms-prompt-input-wrapper textarea, textarea');
                    const taLen = ta ? (ta.value || '').trim().length : 0;
                    const turns = document.querySelectorAll('ms-chat-turn').length;
                    const runBtn = document.querySelector('ms-run-button button, button.ctrl-enter-submits');
                    const btnTxt = runBtn ? (runBtn.innerText || '').trim().toLowerCase() : '';
                    const isStopping = /stop|cancel/.test(btnTxt) || !!document.querySelector('button[aria-label*="Stop" i]');
                    if (taLen === 0 || turns > 0 || isStopping) return 'SUBMITTED';
                    return 'STILL_PENDING|' + taLen;
                })()
                """;
            String subState = cdp.evalString(verifySubmittedJs);
            if (!"SUBMITTED".equals(subState)) {
                appLog.warn("CDP", "[Acc #" + accountId + "] Prompt chưa được gửi (" + subState + "), gửi lại Ctrl+Enter...");
                sendCtrlEnterToPrompt(cdp);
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

    private void sendCtrlEnterToPrompt(CdpSession cdp) throws Exception {
        cdp.evalString("(() => { const ta = document.querySelector('textarea[aria-label*=\"prompt\" i], ms-prompt-input-wrapper textarea, textarea, [contenteditable=\"true\"]'); if (ta) ta.focus(); return 'OK'; })()");
        cdp.call("Input.dispatchKeyEvent", Map.of(
                "type", "keyDown", "modifiers", 2, "windowsVirtualKeyCode", 13, "key", "Enter"));
        cdp.call("Input.dispatchKeyEvent", Map.of(
                "type", "keyUp", "modifiers", 2, "windowsVirtualKeyCode", 13, "key", "Enter"));
    }

    private String pollAiStudioResponse(CdpSession cdp, String accountId, long sessionStartMs, int timeoutSec) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        String lastText = "";
        int lastLoggedLen = 0;
        int stableTicks = 0;
        int tick = 0;

        String extractJs = """
            (() => {
                const runBtn = document.querySelector('ms-run-button button, button.ctrl-enter-submits');
                const runBtnTxt = runBtn ? (runBtn.innerText || '').trim().toLowerCase() : '';
                const runBtnAria = runBtn ? (runBtn.getAttribute('aria-label') || '').toLowerCase() : '';
                const stopBtn = document.querySelector('button[aria-label*="Stop" i]')
                    || (runBtn && (runBtn.classList.contains('stoppable') || /stop|cancel/.test(runBtnTxt) || /stop|cancel/.test(runBtnAria)));
                const spinner = document.querySelector('ms-chat-turn mat-progress-spinner, ms-chat-turn [role="progressbar"]');

                let modelTurns = Array.from(document.querySelectorAll('ms-chat-turn')).filter(t => {
                    const role = t.getAttribute('data-turn-role') || '';
                    if (role === 'User') return false;
                    return role === 'Model' || !!t.querySelector('[data-turn-role="Model"], .model-prompt-container');
                });
                if (modelTurns.length === 0) {
                    modelTurns = Array.from(document.querySelectorAll('[data-turn-role="Model"], .model-prompt-container'));
                }

                let text = '';
                if (modelTurns.length > 0) {
                    const lastTurn = modelTurns[modelTurns.length - 1];
                    const nodes = Array.from(lastTurn.querySelectorAll('ms-cmark-node'))
                        .filter(el => !el.closest('ms-thought-chunk, .thought-container, mat-expansion-panel'))
                        .filter(el => !el.parentElement || !el.parentElement.closest('ms-cmark-node'));
                    if (nodes.length > 0) {
                        text = nodes.map(n => (n.innerText || '').trim()).filter(Boolean).join('\\n');
                    } else {
                        const container = lastTurn.querySelector('.turn-content, .model-prompt-container') || lastTurn;
                        const clone = container.cloneNode(true);
                        clone.querySelectorAll('ms-thought-chunk, .thought-container, mat-expansion-panel, button, mat-icon, .turn-footer').forEach(e => e.remove());
                        text = (clone.innerText || '').trim();
                    }
                }
                return JSON.stringify({
                    generating: !!(stopBtn || spinner),
                    text: text.trim(),
                    modelTurnsCount: modelTurns.length
                });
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

    private void waitForInitialTabNavigation(int port, int maxSec) {
        long deadline = System.currentTimeMillis() + maxSec * 1000L;
        int stableAiStudioCount = 0;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json"))
                        .timeout(Duration.ofSeconds(2)).GET().build();
                HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                JsonNode list = mapper.readTree(res.body());
                for (JsonNode tab : list) {
                    if ("page".equals(tab.path("type").asText())) {
                        String url = tab.path("url").asText("");
                        String title = tab.path("title").asText("");
                        if (url.contains("accounts.google.com")) {
                            return;
                        }
                        if (url.contains("aistudio.google.com") && !title.isBlank()) {
                            stableAiStudioCount++;
                            if (stableAiStudioCount >= 3) {
                                return;
                            }
                        } else if (!url.isBlank() && !"about:blank".equals(url) && !url.contains("aistudio.google.com")) {
                            return;
                        }
                    }
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(500); } catch (InterruptedException e) { break; }
        }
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
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            failAllPending(new IOException("CDP WebSocket đã đóng (" + statusCode + "): " + reason));
            return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            failAllPending(error);
        }

        private void failAllPending(Throwable error) {
            for (Integer id : List.copyOf(pending.keySet())) {
                CompletableFuture<JsonNode> fut = pending.remove(id);
                if (fut != null) fut.completeExceptionally(error);
            }
        }

        @Override
        public void close() {
            failAllPending(new IOException("CDP session closed"));
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS); }
            catch (Exception ignored) {}
        }
    }
}
