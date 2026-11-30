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
package dev.fasti.engine.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.camunda.bpm.engine.IdentityService;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.ProcessEngineConfiguration;
import org.camunda.bpm.engine.ProcessEngineException;
import org.camunda.bpm.engine.identity.User;
import org.camunda.bpm.engine.identity.UserQuery;
import org.camunda.bpm.engine.impl.identity.Authentication;
import org.junit.After;
import org.junit.Test;

public class CanonicalUserIdsTest {

  private ProcessEngine engine;

  @After
  public void tearDown() {
    CanonicalUserIds.clear();
    if (engine != null) {
      engine.close();
    }
  }

  /** An identity store that compares ids without regard to case, like LDAP or a _ci collation. */
  private IdentityService caseInsensitiveStore(boolean authorization) {
    engine = ProcessEngineConfiguration.createStandaloneInMemProcessEngineConfiguration()
        .setProcessEngineName("canonical-user-ids")
        .setJdbcUrl("jdbc:h2:mem:canonical-user-ids;IGNORECASE=TRUE")
        .setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_CREATE_DROP)
        .setAuthorizationEnabled(authorization)
        .setJobExecutorActivate(false)
        .buildProcessEngine();
    IdentityService identityService = engine.getIdentityService();
    identityService.saveUser(identityService.newUser("alice"));
    return identityService;
  }

  @Test
  public void shouldReturnTheStoredIdForAnotherSpelling() {
    IdentityService identityService = caseInsensitiveStore(false);

    assertThat(CanonicalUserIds.of(identityService, "ALICE")).isEqualTo("alice");
    assertThat(CanonicalUserIds.of(engine, "Alice")).isEqualTo("alice");
    assertThat(CanonicalUserIds.of(identityService, "alice")).isEqualTo("alice");
  }

  @Test
  public void shouldKeepTheIdOfAnUnknownUser() {
    IdentityService identityService = caseInsensitiveStore(false);

    assertThat(CanonicalUserIds.of(identityService, "Bob")).isEqualTo("Bob");
    assertThat(CanonicalUserIds.of(identityService, null)).isNull();
    assertThat(CanonicalUserIds.of(identityService, "")).isEmpty();
    assertThat(CanonicalUserIds.of((ProcessEngine) null, "Bob")).isEqualTo("Bob");
  }

  @Test
  public void shouldFindTheUserWithoutTheIdentityOfTheRequestAndRestoreIt() {
    IdentityService identityService = caseInsensitiveStore(true);
    // a user without READ on users: a query under this identity finds nobody
    identityService.setAuthentication("mallory", List.of("staff"), List.of("t1"));
    try {
      assertThat(identityService.createUserQuery().userId("ALICE").count()).isZero();

      assertThat(CanonicalUserIds.of(identityService, "ALICE")).isEqualTo("alice");

      Authentication restored = identityService.getCurrentAuthentication();
      assertThat(restored.getUserId()).isEqualTo("mallory");
      assertThat(restored.getGroupIds()).containsExactly("staff");
      assertThat(restored.getTenantIds()).containsExactly("t1");
    } finally {
      identityService.clearAuthentication();
    }
  }

  @Test
  public void shouldForgetAfterAChangeOfUsers() {
    IdentityService identityService = caseInsensitiveStore(false);
    assertThat(CanonicalUserIds.of(identityService, "ALICE")).isEqualTo("alice");

    // a change through the engine: the next lookup reads the store again
    identityService.deleteUser("alice");
    identityService.saveUser(identityService.newUser("Alice"));
    assertThat(CanonicalUserIds.of(identityService, "ALICE")).isEqualTo("Alice");
  }

  @Test
  public void shouldQueryOncePerSpellingAndEngine() {
    IdentityService first = store("alice");
    IdentityService second = store("ALICE");

    for (int i = 0; i < 3; i++) {
      assertThat(CanonicalUserIds.of(first, "Alice")).isEqualTo("alice");
      assertThat(CanonicalUserIds.of(second, "Alice")).isEqualTo("ALICE");
    }
    verify(first, times(1)).createUserQuery();
    verify(second, times(1)).createUserQuery();
  }

  @Test
  public void shouldPassOnAFailureOfTheStoreAndNotCacheIt() {
    IdentityService identityService = mock(IdentityService.class);
    UserQuery query = mock(UserQuery.class);
    when(identityService.createUserQuery()).thenReturn(query);
    when(query.userId("Alice")).thenReturn(query);
    when(query.singleResult()).thenThrow(new ProcessEngineException("LDAP server unavailable"))
        .thenReturn(user("alice"));

    // never the id as given: the request must not go on under an id the store did not confirm
    assertThatThrownBy(() -> CanonicalUserIds.of(identityService, "Alice"))
        .isInstanceOf(ProcessEngineException.class).hasMessageContaining("unavailable");
    assertThat(CanonicalUserIds.of(identityService, "Alice")).isEqualTo("alice");
    assertThat(CanonicalUserIds.of(identityService, "Alice")).isEqualTo("alice");
    verify(identityService, times(2)).createUserQuery();
  }

  @Test
  public void shouldNotCacheALookupThatAClearOvertook() {
    IdentityService identityService = mock(IdentityService.class);
    UserQuery query = mock(UserQuery.class);
    when(identityService.createUserQuery()).thenReturn(query);
    when(query.userId("Alice")).thenReturn(query);
    User old = user("alice");
    // identities change (and the cache is cleared) while the store is read
    when(query.singleResult()).thenAnswer(invocation -> {
      CanonicalUserIds.clear();
      return old;
    }).thenReturn(user("Alice"));

    assertThat(CanonicalUserIds.of(identityService, "Alice")).isEqualTo("alice");
    assertThat(CanonicalUserIds.of(identityService, "Alice")).isEqualTo("Alice");
    assertThat(CanonicalUserIds.of(identityService, "Alice")).isEqualTo("Alice");
    verify(identityService, times(2)).createUserQuery();
  }

  @Test
  public void shouldKeepAndCacheAnAmbiguousId() {
    IdentityService identityService = mock(IdentityService.class);
    UserQuery query = mock(UserQuery.class);
    when(identityService.createUserQuery()).thenReturn(query);
    when(query.userId("alice")).thenReturn(query);
    when(query.singleResult()).thenThrow(new ProcessEngineException("Query return 2 results instead of max 1"));

    assertThat(CanonicalUserIds.of(identityService, "alice")).isEqualTo("alice");
    assertThat(CanonicalUserIds.of(identityService, "alice")).isEqualTo("alice");
    verify(identityService, times(1)).createUserQuery();
    verify(identityService, never()).setAuthentication(org.mockito.ArgumentMatchers.<Authentication>any());
  }

  private static IdentityService store(String storedId) {
    IdentityService identityService = mock(IdentityService.class);
    UserQuery query = mock(UserQuery.class);
    when(identityService.createUserQuery()).thenReturn(query);
    when(query.userId(org.mockito.ArgumentMatchers.anyString())).thenReturn(query);
    User user = user(storedId);
    when(query.singleResult()).thenReturn(user);
    return identityService;
  }

  private static User user(String id) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(id);
    return user;
  }
}
