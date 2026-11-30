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
package org.camunda.bpm.oidc.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.FilterChain;

import dev.fasti.engine.identity.CanonicalUserIds;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.authorization.Authorization;
import org.camunda.bpm.engine.authorization.Permissions;
import org.camunda.bpm.engine.authorization.Resources;
import org.camunda.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;
import org.camunda.bpm.engine.impl.identity.Authentication;
import org.camunda.bpm.oidc.OidcSettings;
import org.camunda.bpm.webapp.impl.security.auth.AuthenticationUtil;
import org.camunda.bpm.webapp.impl.security.auth.UserAuthentication;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;

/**
 * An identity store that compares ids without regard to case (here H2 with {@code IGNORECASE},
 * like LDAP or a database with a case-insensitive collation): a login whose claim spells the
 * user id differently gets the id the engine stores, as a password login does.
 */
public class OidcAuthenticationFilterCanonicalIdTest {

  static final String ENGINE = "oidc-canonical";
  static ProcessEngine engine;

  @BeforeClass
  public static void startEngine() {
    StandaloneInMemProcessEngineConfiguration configuration = new StandaloneInMemProcessEngineConfiguration();
    configuration.setJdbcUrl("jdbc:h2:mem:oidc-canonical;IGNORECASE=TRUE");
    configuration.setProcessEngineName(ENGINE);
    configuration.setAuthorizationEnabled(true);
    configuration.setDbMetricsReporterActivate(false);
    engine = configuration.buildProcessEngine();
    engine.getIdentityService().saveUser(engine.getIdentityService().newUser("dave"));
    // the application is granted to the stored id, not to a group of the claims
    Authorization grant = engine.getAuthorizationService().createNewAuthorization(Authorization.AUTH_TYPE_GRANT);
    grant.setUserId("dave");
    grant.setResource(Resources.APPLICATION);
    grant.setResourceId("tasklist");
    grant.addPermission(Permissions.ACCESS);
    engine.getAuthorizationService().saveAuthorization(grant);
  }

  @AfterClass
  public static void stopEngine() {
    CanonicalUserIds.clear();
    engine.close();
  }

  static OidcAuthenticationFilter filter() {
    Properties p = new Properties();
    p.setProperty("fasti.security.oidc.client-id", "web");
    OidcAuthenticationFilter filter = new OidcAuthenticationFilter() {
      @Override
      protected ProcessEngine getAddressedEngine(String engineName) {
        return ENGINE.equals(engineName) ? engine : null;
      }
    };
    filter.init(OidcSettings.of(p));
    return filter;
  }

  @Test
  public void usesTheStoredUserIdAndBuildsTheAuthenticationOnce() throws Exception {
    MockServletContext context = new MockServletContext();
    MockHttpSession session = new MockHttpSession(context);
    session.setAttribute(OidcLogin.SESSION_ATTRIBUTE,
        new OidcLogin("DAVE", "d1", null, "id-token", List.of(), List.of()));
    AtomicReference<Authentication> during = new AtomicReference<>();
    FilterChain chain = (req, resp) -> during.set(engine.getIdentityService().getCurrentAuthentication());

    filter().doFilter(request(context, session), new MockHttpServletResponse(), chain);

    assertThat(during.get().getUserId()).isEqualTo("dave");
    UserAuthentication authentication = (UserAuthentication) AuthenticationUtil.getAuthsFromSession(session)
        .getAuthenticationForProcessEngine(ENGINE);
    assertThat(authentication.getIdentityId()).isEqualTo("dave");
    assertThat(authentication.getAuthorizedApps()).containsExactlyInAnyOrder("welcome", "tasklist");

    // the next request finds the authentication under the stored id and keeps it
    during.set(null);
    filter().doFilter(request(context, session), new MockHttpServletResponse(), chain);
    assertThat(during.get()).isNull();
    assertThat(AuthenticationUtil.getAuthsFromSession(session).getAuthenticationForProcessEngine(ENGINE))
        .isSameAs(authentication);
  }

  static MockHttpServletRequest request(MockServletContext context, MockHttpSession session) {
    MockHttpServletRequest request = new MockHttpServletRequest(context, "GET", "/api/admin/auth/user/" + ENGINE);
    request.setSession(session);
    return request;
  }
}
