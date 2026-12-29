package com.typeahead.dataset;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.dataset")
public record DatasetProperties(
    boolean load,
    String path,
    @Positive int batchSize,
    @Positive int prefixMaxLength
) {
}
