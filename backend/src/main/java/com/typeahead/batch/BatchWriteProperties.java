package com.typeahead.batch;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.batch")
public record BatchWriteProperties(
    boolean enabled,
    @Positive long flushIntervalMs,
    @Positive int maxEvents,
    @Positive int maxDrainEvents
) {
}
