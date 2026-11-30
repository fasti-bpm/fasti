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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import dev.fasti.engine.analytics.ProcessAnalytics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

class FastiAnalyticsAutoConfigurationTest {

  private final Duration cache = ProcessAnalytics.getCacheTimeToLive();
  private final int concurrent = ProcessAnalytics.getMaxConcurrent();
  private final Duration wait = ProcessAnalytics.getMaxWait();
  private final Duration timeout = ProcessAnalytics.getStatementTimeout();

  @AfterEach
  void restore() {
    ProcessAnalytics.setCacheTimeToLive(cache);
    ProcessAnalytics.setMaxConcurrent(concurrent);
    ProcessAnalytics.setMaxWait(wait);
    ProcessAnalytics.setStatementTimeout(timeout);
  }

  @Test
  void appliesTheSettingsInASpringBootApplication() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(FastiAnalyticsAutoConfiguration.class))
        .withPropertyValues("fasti.analytics.cache-ttl=90", "fasti.analytics.max-concurrent=3",
            "fasti.analytics.max-wait=2s", "fasti.analytics.statement-timeout=1m")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(ProcessAnalytics.getCacheTimeToLive()).isEqualTo(Duration.ofSeconds(90));
          assertThat(ProcessAnalytics.getMaxConcurrent()).isEqualTo(3);
          assertThat(ProcessAnalytics.getMaxWait()).isEqualTo(Duration.ofSeconds(2));
          assertThat(ProcessAnalytics.getStatementTimeout()).isEqualTo(Duration.ofMinutes(1));
        });
  }

  @Test
  void keepsTheDefaultsWhenNothingIsSet() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(FastiAnalyticsAutoConfiguration.class))
        .run(context -> assertThat(ProcessAnalytics.getCacheTimeToLive()).isEqualTo(cache));
  }

  @Test
  void refusesNegativeAndTooLongValues() {
    assertThatThrownBy(() -> FastiAnalyticsAutoConfiguration.apply(
        new MockEnvironment().withProperty("fasti.workload.cache-ttl", "-5s")))
        .hasMessageContaining("must not be negative");
    assertThatThrownBy(() -> FastiAnalyticsAutoConfiguration.apply(
        new MockEnvironment().withProperty("fasti.analytics.max-wait", "12345678901")))
        .hasMessageContaining("too long");
  }
}
