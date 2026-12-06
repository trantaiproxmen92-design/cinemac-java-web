package io.github.openhongguo.web.controller;

import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/hongguo")
public class SeriesController {
    private final HongguoClient client;

    public SeriesController(HongguoClient client) {
        this.client = client;
    }

    @GetMapping("/series/{id}")
    public Series getSeries(@PathVariable String id) {
        return client.getSeries(id);
    }

    @PostMapping("/series/batch")
    public List<Series> getSeriesBatch(@RequestBody List<String> ids) {
        return client.getSeriesBatch(ids);
    }

    @GetMapping("/series/{id}/episodes")
    public Page<Episode> listEpisodes(
            @PathVariable String id,
            @RequestParam(required = false) String cursor
    ) {
        return client.listEpisodes(id, cursor);
    }

    @GetMapping("/series/{id}/seasons")
    public List<Season> seasons(@PathVariable String id) {
        return client.seasons(id);
    }

    @GetMapping("/series/{id}/recommend")
    public List<Series> recommend(@PathVariable String id) {
        return client.seriesRecommend(id);
    }

    @GetMapping("/episodes/{episodeId}/danmaku")
    public Page<DanmakuItem> listDanmaku(
            @PathVariable String episodeId,
            @RequestParam String seriesId,
            @RequestParam(defaultValue = "0") long startMs
    ) {
        return client.listDanmaku(seriesId, episodeId, startMs);
    }

    @GetMapping("/albums/{albumId}")
    public Album getAlbum(@PathVariable String albumId) {
        return client.getAlbum(albumId);
    }
}
