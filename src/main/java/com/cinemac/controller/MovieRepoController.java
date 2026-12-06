package com.cinemac.controller;

import com.cinemac.model.VideoJob;
import com.cinemac.service.MovieRepoService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.*;

@RestController
@RequestMapping("/api/repo")
public class MovieRepoController {

    private final MovieRepoService repoService;
    private final StudioController studioController;

    public MovieRepoController(MovieRepoService repoService, StudioController studioController) {
        this.repoService = repoService;
        this.studioController = studioController;
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException ex) {
        return ResponseEntity.status(404).body(Map.of("error", Objects.requireNonNullElse(ex.getMessage(), "Không tìm thấy")));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(400).body(Map.of("error", Objects.requireNonNullElse(ex.getMessage(), "Yêu cầu không hợp lệ")));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleError(Exception ex) {
        return ResponseEntity.status(500).body(Map.of("error", Objects.requireNonNullElse(ex.getMessage(), ex.getClass().getSimpleName())));
    }

    @GetMapping("/sources")
    public List<Map<String, String>> sources() {
        return repoService.listAvailableSources();
    }

    @GetMapping("/categories")
    public List<Map<String, String>> categories() throws Exception {
        return repoService.listKkPhimCategories();
    }

    @GetMapping("/hongguo/categories")
    public List<Map<String, String>> hongguoCategories() {
        return repoService.listHongguoCategories();
    }

    @GetMapping("/browse")
    public Map<String, Object> browse(
            @RequestParam(value = "source", defaultValue = "kkphim") String source,
            @RequestParam(value = "listType", defaultValue = "moi-cap-nhat") String listType,
            @RequestParam(value = "category", defaultValue = "") String category,
            @RequestParam(value = "keyword", defaultValue = "") String keyword,
            @RequestParam(value = "page", defaultValue = "1") int page
    ) throws Exception {
        return repoService.browse(source, listType, category, keyword, page);
    }

    @GetMapping("/detail")
    public MovieRepoService.MovieDetail detail(
            @RequestParam(value = "source", defaultValue = "kkphim") String source,
            @RequestParam("id") String id
    ) throws Exception {
        return repoService.getDetail(source, id);
    }

    @PostMapping("/inspect-links")
    public MovieRepoService.MovieDetail inspectLinks(@RequestBody Map<String, String> body) throws Exception {
        String links = body != null ? body.get("links") : "";
        return repoService.inspectLinks(links);
    }

    @PostMapping("/download")
    public MovieRepoService.DownloadJob startDownload(@RequestBody MovieRepoService.BatchDownloadRequest req) throws Exception {
        return repoService.startBatchDownload(req);
    }

    @GetMapping("/downloads")
    public List<MovieRepoService.DownloadJob> listDownloads() {
        return repoService.listDownloadJobs();
    }

    @PostMapping("/downloads/{id}/cancel")
    public MovieRepoService.DownloadJob cancelDownload(@PathVariable String id) {
        return repoService.cancelDownloadJob(id);
    }

    @GetMapping("/files")
    public List<Map<String, Object>> listDownloadedFiles() {
        return repoService.listDownloadedFiles();
    }

    @PostMapping("/files/delete")
    public Map<String, Object> deleteFiles(@RequestBody Map<String, List<String>> body) throws Exception {
        List<String> paths = body != null ? body.get("paths") : List.of();
        int deleted = repoService.deleteDownloadedFiles(paths);
        return Map.of("deleted", deleted);
    }

    @PostMapping("/merge")
    public Map<String, Object> mergeEpisodes(@RequestBody Map<String, Object> body) throws Exception {
        @SuppressWarnings("unchecked")
        List<String> paths = body != null && body.get("paths") instanceof List<?> l
                ? l.stream().map(String::valueOf).toList() : List.of();
        String outputName = body != null && body.get("outputName") != null
                ? String.valueOf(body.get("outputName")) : "";
        boolean pushQueue = body == null || !Boolean.FALSE.equals(body.get("pushToQueue"));
        Path out = repoService.mergeEpisodes(paths, outputName);
        List<VideoJob> jobs = pushQueue ? studioController.enqueueExternalVideos(List.of(out)) : List.of();
        return Map.of(
                "outputPath", out.toString(),
                "fileName", out.getFileName().toString(),
                "enqueuedJobs", jobs
        );
    }

    @PostMapping("/push-to-queue")
    public List<VideoJob> pushToQueue(@RequestBody Map<String, List<String>> body) throws Exception {
        List<String> rawPaths = body != null ? body.get("paths") : List.of();
        List<Path> valid = repoService.resolveSafeKhoPaths(rawPaths);
        if (valid.isEmpty()) {
            throw new IllegalArgumentException("Chưa chọn file video hợp lệ nào để đưa vào hàng đợi.");
        }
        return studioController.enqueueExternalVideos(valid);
    }

    @GetMapping("/poster")
    public ResponseEntity<byte[]> proxyPoster(@RequestParam("u") String url) throws Exception {
        MovieRepoService.PosterPayload payload = repoService.fetchPoster(url);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(payload.contentType()))
                .body(payload.bytes());
    }

    @GetMapping("/preview-video")
    public ResponseEntity<Resource> previewVideo(@RequestParam("url") String url) throws Exception {
        Path mp4 = repoService.resolveOrPreparePreviewMp4(url);
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("video/mp4"))
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .body(new FileSystemResource(mp4));
    }
}
