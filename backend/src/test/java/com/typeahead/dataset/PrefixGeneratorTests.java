package com.typeahead.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PrefixGeneratorTests {

    @Test
    void neverSplitsASupplementaryCharacterAtTheIndexBoundary() {
        assertThat(PrefixGenerator.generatePrefixes("a🐾bc", 2)).containsExactly("a", "a🐾");
        assertThat(PrefixGenerator.generatePrefixes("🐾b", 2)).containsExactly("🐾", "🐾b");
    }

    @Test
    void emptyInputAndZeroLimitYieldNoPrefixes() {
        assertThat(PrefixGenerator.generatePrefixes(null, 2)).isEmpty();
        assertThat(PrefixGenerator.generatePrefixes("foo", 0)).isEmpty();
    }
}
