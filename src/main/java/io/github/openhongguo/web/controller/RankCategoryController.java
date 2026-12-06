package io.github.openhongguo.web.controller;

import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/hongguo")
public class RankCategoryController {
    private final HongguoClient client;

    public RankCategoryController(HongguoClient client) {
        this.client = client;
    }

    @GetMapping("/rank/short")
    public Page<RankItem> shortRank(
            @RequestParam(required = false) String rankType,
            @RequestParam(required = false) String cursor
    ) {
        return client.shortRank(rankType, cursor);
    }

    @GetMapping("/rank/groups")
    public List<RankGroup> rankGroups() {
        return client.rankGroups();
    }

    @GetMapping("/rank/rows")
    public Page<RankItem> rankRows(
            @RequestParam String cellId,
            @RequestParam(defaultValue = "0") int offset
    ) {
        return client.rankRows(cellId, offset);
    }

    @GetMapping("/rank/activity")
    public Page<RankItem> ranking(
            @RequestParam String activityId,
            @RequestParam String rankListId
    ) {
        return client.ranking(activityId, rankListId);
    }

    @GetMapping("/filter/panel")
    public FilterPanel shortFilterPanel(@RequestParam(required = false) String genre) {
        return client.shortFilterPanel(genre);
    }

    @GetMapping("/filter")
    public Page<Series> shortFilter(@RequestParam Map<String, String> params) {
        return client.shortFilter(params);
    }

    @GetMapping("/categories")
    public List<CategoryTab> categories(@RequestParam(required = false) String categoryId) {
        return client.categories(categoryId);
    }

    @GetMapping("/categories/{categoryId}/landing")
    public Page<Series> categoryLanding(
            @PathVariable String categoryId,
            @RequestParam(required = false) String cursor
    ) {
        return client.categoryLanding(categoryId, cursor);
    }
}
