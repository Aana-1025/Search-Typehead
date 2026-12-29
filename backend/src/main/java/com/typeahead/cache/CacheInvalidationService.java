package com.typeahead.cache;

import org.springframework.stereotype.Service;

import com.typeahead.dataset.PrefixGenerator;

@Service
public class CacheInvalidationService {

    private final CacheProperties cacheProperties;
    private final SuggestionCacheService suggestionCacheService;

    public CacheInvalidationService(CacheProperties cacheProperties, SuggestionCacheService suggestionCacheService) {
        this.cacheProperties = cacheProperties;
        this.suggestionCacheService = suggestionCacheService;
    }

    public void invalidateQueryPrefixes(String normalizedQuery, int prefixMaxLength) {
        if (!cacheProperties.enabled() || normalizedQuery == null || normalizedQuery.isEmpty()) {
            return;
        }

        suggestionCacheService.evictPrefixes(PrefixGenerator.generatePrefixes(normalizedQuery, prefixMaxLength));
    }
}
