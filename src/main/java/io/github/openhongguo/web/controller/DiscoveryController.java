package io.github.openhongguo.web.controller;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels.Series;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/hongguo")
public class DiscoveryController {
    private final HongguoClient client;

    public DiscoveryController(HongguoClient client) {
        this.client = client;
    }

    @GetMapping("/discover")
    public Page<Series> discover(
            @RequestParam(defaultValue = "recommend") String channel,
            @RequestParam(required = false) String cursor
    ) {
        return client.discover(channel, cursor);
    }

    @GetMapping("/search")
    public Page<Series> search(
            @RequestParam String q,
            @RequestParam(required = false) String filter,
            @RequestParam(required = false) String cursor
    ) {
        return client.search(q, filter, cursor);
    }

    @GetMapping("/suggest")
    public List<String> suggest(@RequestParam(defaultValue = "") String prefix) {
        return client.suggest(prefix);
    }

    @GetMapping("/hot-search")
    public JsonNode hotSearch() {
        return client.hotSearch();
    }

    @GetMapping("/search-cues")
    public List<String> searchCues() {
        return client.searchCues();
    }

    @GetMapping("/new-releases")
    public Page<Series> newReleases(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String cursor
    ) {
        return client.newReleases(date, cursor);
    }
}
