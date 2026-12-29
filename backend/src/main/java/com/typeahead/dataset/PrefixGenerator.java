package com.typeahead.dataset;

import java.util.ArrayList;
import java.util.List;

public final class PrefixGenerator {

    private PrefixGenerator() {
    }

    public static List<String> generatePrefixes(String normalizedQuery, int prefixMaxLength) {
        String safeQuery = normalizedQuery == null ? "" : normalizedQuery;
        int prefixLimit = Math.min(safeQuery.codePointCount(0, safeQuery.length()), Math.max(0, prefixMaxLength));
        List<String> prefixes = new ArrayList<>(prefixLimit);
        int end = 0;
        for (int length = 1; length <= prefixLimit; length++) {
            end += Character.charCount(safeQuery.codePointAt(end));
            prefixes.add(safeQuery.substring(0, end));
        }
        return prefixes;
    }
}
