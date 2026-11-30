/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH
 * under one or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information regarding copyright
 * ownership. Camunda licenses this file to you under the Apache License,
 * Version 2.0; you may not use this file except in compliance with the License.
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
package org.camunda.bpm.spring.boot.starter.webapp.setup;

import static org.assertj.core.api.Assertions.assertThat;

import org.camunda.bpm.engine.authorization.Groups;
import org.camunda.bpm.spring.boot.starter.webapp.filter.util.FilterTestApp;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit4.SpringRunner;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = { FilterTestApp.class }, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// a fresh context: a cached one may have lost the static Cockpit runtime delegate when another
// test class closed its own context
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
public class InitialSetupDefaultIT extends AbstractInitialSetupIT {

  @Test
  public void shouldOfferInitialSetupUntilAdministratorIsCreated() throws Exception {
    // given no administrator is defined
    assertThat(identityService.createUserQuery().count()).isZero();

    // then users are sent to the setup page (of the new web UI: the classic apps are off by default)
    assertThat(requestTasklist()).endsWith("/fasti/app/next/default/setup/#/setup");

    // when
    int status = createInitialUser();

    // then
    assertThat(status).isEqualTo(204);
    assertThat(identityService.createUserQuery().userId(INITIAL_USER_ID).memberOfGroup(Groups.CAMUNDA_ADMIN).count())
        .isEqualTo(1);

    // and the setup is closed
    assertThat(requestSetupPage()).endsWith("/fasti/app/admin/default/");
    assertThat(createInitialUser()).isEqualTo(403);
  }

}
