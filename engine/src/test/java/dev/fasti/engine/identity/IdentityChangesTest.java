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

import org.camunda.bpm.engine.IdentityService;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.ProcessEngineConfiguration;
import org.camunda.bpm.engine.identity.User;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class IdentityChangesTest {

  private ProcessEngine engine;
  private IdentityService identityService;

  @Before
  public void setUp() {
    engine = ProcessEngineConfiguration.createStandaloneInMemProcessEngineConfiguration()
        .setProcessEngineName("identity-changes")
        .setJdbcUrl("jdbc:h2:mem:identity-changes")
        .setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_CREATE_DROP)
        .setJobExecutorActivate(false)
        .buildProcessEngine();
    identityService = engine.getIdentityService();
  }

  @After
  public void tearDown() {
    CanonicalUserIds.clear();
    engine.close();
  }

  @Test
  public void shouldCountChangesOfUsersGroupsTenantsAndMemberships() {
    long start = IdentityChanges.generation(engine);

    User alice = identityService.newUser("alice");
    alice.setPassword("one");
    identityService.saveUser(alice);
    long afterUser = IdentityChanges.generation(engine);
    assertThat(afterUser).isGreaterThan(start);

    identityService.saveGroup(identityService.newGroup("staff"));
    identityService.createMembership("alice", "staff");
    identityService.saveTenant(identityService.newTenant("t1"));
    identityService.createTenantUserMembership("t1", "alice");
    alice = identityService.createUserQuery().userId("alice").singleResult();
    alice.setPassword("two");
    identityService.saveUser(alice);
    identityService.unlockUser("alice");
    long afterAll = IdentityChanges.generation(engine);
    assertThat(afterAll).isGreaterThan(afterUser);

    // reading changes nothing
    identityService.createUserQuery().list();
    identityService.checkPassword("alice", "two");
    engine.getRepositoryService().createDeploymentQuery().list();
    assertThat(IdentityChanges.generation(engine)).isEqualTo(afterAll);
  }

  @Test
  public void shouldKeepEnginesApart() {
    long other = IdentityChanges.generation((IdentityService) null);
    identityService.saveUser(identityService.newUser("bob"));

    assertThat(other).isZero();
    assertThat(IdentityChanges.generation(engine)).isPositive();
  }
}
