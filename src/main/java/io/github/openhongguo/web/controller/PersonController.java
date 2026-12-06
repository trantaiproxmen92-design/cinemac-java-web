package io.github.openhongguo.web.controller;

import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.model.Page;
import io.github.openhongguo.web.model.SeriesModels.PersonProfile;
import io.github.openhongguo.web.model.SeriesModels.Series;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/hongguo/persons")
public class PersonController {
    private final HongguoClient client;

    public PersonController(HongguoClient client) {
        this.client = client;
    }

    @GetMapping("/{userId}")
    public PersonProfile person(@PathVariable String userId) {
        return client.person(userId);
    }

    @GetMapping("/{userId}/works")
    public Page<Series> personWorks(
            @PathVariable String userId,
            @RequestParam(required = false) String cursor
    ) {
        return client.personWorks(userId, cursor);
    }
}
