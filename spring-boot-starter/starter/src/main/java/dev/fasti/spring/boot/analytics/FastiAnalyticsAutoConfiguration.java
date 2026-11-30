/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Fasti BPM contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.fasti.spring.boot.analytics;

import java.time.Duration;

import dev.fasti.engine.analytics.ProcessAnalytics;
import dev.fasti.engine.workload.TaskWorkloads;
import org.camunda.bpm.spring.boot.starter.property.CamundaBpmProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Applies the settings of the process analytics and the task workload (docs/process-analytics.md):
 * {@code fasti.analytics.cache-ttl}, {@code max-concurrent}, {@code max-wait},
 * {@code statement-timeout} and {@code fasti.workload.cache-ttl}. Durations take a unit
 * ({@code 60s}, {@code 2m}); a bare number means seconds. Unset settings keep the defaults of the
 * engine. They apply to every engine of the application (the settings are process-wide).
 */
@AutoConfiguration(afterName = "org.camunda.bpm.spring.boot.starter.CamundaBpmAutoConfiguration")
@ConditionalOnBooleanProperty(prefix = CamundaBpmProperties.PREFIX, name = "enabled", matchIfMissing = true)
public class FastiAnalyticsAutoConfiguration {

  public static final String ANALYTICS_CACHE_TTL = "fasti.analytics.cache-ttl";
  public static final String ANALYTICS_MAX_CONCURRENT = "fasti.analytics.max-concurrent";
  public static final String ANALYTICS_MAX_WAIT = "fasti.analytics.max-wait";
  public static final String ANALYTICS_STATEMENT_TIMEOUT = "fasti.analytics.statement-timeout";
  public static final String WORKLOAD_CACHE_TTL = "fasti.workload.cache-ttl";

  @Bean
  static InitializingBean fastiAnalyticsSettings(Environment environment) {
    return () -> apply(environment);
  }

  /** Applies the settings that are set; throws for a negative or malformed value. */
  public static void apply(Environment environment) {
    Duration analyticsCache = seconds(environment, ANALYTICS_CACHE_TTL);
    if (analyticsCache != null) {
      ProcessAnalytics.setCacheTimeToLive(analyticsCache);
    }
    Integer analyticsConcurrent = environment.getProperty(ANALYTICS_MAX_CONCURRENT, Integer.class);
    if (analyticsConcurrent != null) {
      ProcessAnalytics.setMaxConcurrent(analyticsConcurrent);
    }
    Duration analyticsWait = seconds(environment, ANALYTICS_MAX_WAIT);
    if (analyticsWait != null) {
      ProcessAnalytics.setMaxWait(analyticsWait);
    }
    Duration analyticsTimeout = seconds(environment, ANALYTICS_STATEMENT_TIMEOUT);
    if (analyticsTimeout != null) {
      ProcessAnalytics.setStatementTimeout(analyticsTimeout);
    }
    Duration workloadCache = seconds(environment, WORKLOAD_CACHE_TTL);
    if (workloadCache != null) {
      TaskWorkloads.setCacheTimeToLive(workloadCache);
    }
  }

  /** A duration setting where a bare number means seconds ({@code 60} is {@code 60s}); null when not set. */
  static Duration seconds(Environment environment, String property) {
    String value = environment.getProperty(property);
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    String trimmed = value.trim();
    if (trimmed.matches("\\d{10,}")) {
      throw new IllegalArgumentException(property + " is too long: " + value);
    }
    Duration duration = trimmed.matches("\\d+")
        ? Duration.ofSeconds(Long.parseLong(trimmed))
        : org.springframework.boot.convert.DurationStyle.detectAndParse(trimmed);
    if (duration.isNegative()) {
      throw new IllegalArgumentException(property + " must not be negative: " + value);
    }
    return duration;
  }
}
