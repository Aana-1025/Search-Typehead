package com.typeahead.search;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SearchController {

    private final SearchService searchService;

    public SearchController(SearchService searchService) {
        this.searchService = searchService;
    }

    @PostMapping("/search")
    public SearchResponse search(
        @RequestBody(required = false) SearchRequest request,
        @RequestHeader(value = "Idempotency-Key", required = false) String key
    ) {
        UUID id = null;
        if (key != null) {
            try {
                id = UUID.fromString(key);
                if (!id.toString().equalsIgnoreCase(key)) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUID");
            }
        }
        return searchService.search(request, id);
    }
}
