/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Fasti BPM contributors
 */
package org.camunda.bpm.spring.boot.starter.webapp.filter.security.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.camunda.bpm.spring.boot.starter.webapp.filter.util.FilterTestApp;
import org.camunda.bpm.spring.boot.starter.webapp.filter.util.HttpClientRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.junit4.SpringRunner;

/**
 * The APIs of the web applications must not be accessible without
 * authentication, no matter how the URI of a protected resource is spelled:
 * the server resolves a resource from the normalized path of a request,
 * without path parameters.
 */
@RunWith(SpringRunner.class)
@SpringBootTest(classes = { FilterTestApp.class }, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// a fresh context: a cached one may have lost the static Cockpit runtime delegate when another
// test class closed its own context (then plugin APIs and pages of the web UI fail)
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.BEFORE_CLASS)
public class SecurityFilterRequestPathIT {

  protected static final int UNAUTHORIZED = 401;

  @Rule
  public HttpClientRule httpClientRule = new HttpClientRule();

  @LocalServerPort
  public int port;

  @Test
  public void shouldRejectAnonymousRequestToEngineApi() throws IOException {
    assertThat(request("/fasti/api/engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
  }

  @Test
  public void shouldRejectAnonymousRequestWithPathParameters() throws IOException {
    assertThat(request("/fasti/api/engine/engine;foo=bar/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine/engine;/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine/engine;jsessionid=42/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine;foo=bar/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api;foo/engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine/engine/default;foo/user")).isEqualTo(UNAUTHORIZED);
  }

  @Test
  public void shouldRejectAnonymousRequestWithUnnormalizedPath() throws IOException {
    assertThat(request("/fasti//api/engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api//engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine//engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/./engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/app/../api/engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/cockpit/plugin/base/static/../../../../engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
  }

  @Test
  public void shouldRejectAnonymousRequestWithEncodedPath() throws IOException {
    assertThat(request("/fasti/api/%65ngine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/%61pi/engine/engine/default/user")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/engine/%65ngine/default/user")).isEqualTo(UNAUTHORIZED);
  }

  @Test
  public void shouldRejectAnonymousRequestToPluginApis() throws IOException {
    assertThat(request("/fasti/api/cockpit/plugin/base/default/process-definition/statistics-count")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/cockpit/plugin/base;foo/default/process-definition/statistics-count")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/cockpit/plugin;foo/base/default/process-definition/statistics-count")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/cockpit;foo/plugin/base/default/process-definition/statistics-count")).isEqualTo(UNAUTHORIZED);
    assertThat(request("/fasti/api/admin;foo/plugin/adminPlugins/default/metrics/aggregated")).isEqualTo(UNAUTHORIZED);
  }

  @Test
  public void shouldServeEngineNamesToAnonymousRequest() throws IOException {
    assertThat(request("/fasti/api/engine/engine/")).isEqualTo(200);
  }

  protected int request(String path) throws IOException {
    return httpClientRule.performRequest("http://localhost:" + port + path).getResponseCode();
  }

}
