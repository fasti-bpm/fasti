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
package dev.fasti.engine.absence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import dev.fasti.engine.absence.AbsenceService.Handover;
import org.camunda.bpm.engine.AuthorizationService;
import org.camunda.bpm.engine.IdentityService;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.ProcessEngineConfiguration;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.authorization.Authorization;
import org.camunda.bpm.engine.authorization.ProcessDefinitionPermissions;
import org.camunda.bpm.engine.authorization.Resources;
import org.camunda.bpm.engine.identity.User;
import org.camunda.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.camunda.bpm.engine.impl.cfg.StandaloneInMemProcessEngineConfiguration;
import org.camunda.bpm.engine.task.Comment;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.engine.test.util.ProcessEngineBootstrapRule;
import org.camunda.bpm.engine.test.util.ProcessEngineTestRule;
import org.camunda.bpm.engine.test.util.ProvidedProcessEngineRule;
import org.camunda.bpm.model.bpmn.Bpmn;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;

/**
 * Assigning a task (or adding a candidate user) gives that user access to it: a substitute gets
 * only tasks they could already work on, whatever the absent user chose as substitute.
 */
public class AbsenceSubstituteAccessTest {

  @ClassRule
  public static ProcessEngineBootstrapRule bootstrapRule = new ProcessEngineBootstrapRule(
      configuration -> configuration.getProcessEnginePlugins().add(new AbsenceSubstitutionPlugin()));
  protected ProvidedProcessEngineRule engineRule = new ProvidedProcessEngineRule(bootstrapRule);
  protected ProcessEngineTestRule testRule = new ProcessEngineTestRule(engineRule);

  @Rule
  public RuleChain ruleChain = RuleChain.outerRule(engineRule).around(testRule);

  protected ProcessEngineConfigurationImpl configuration;
  protected IdentityService identityService;
  protected RuntimeService runtimeService;
  protected TaskService taskService;
  protected AuthorizationService authorizationService;
  protected AbsenceService absences;

  static final BpmnModelInstance PROCESS = Bpmn.createExecutableProcess("work").camundaHistoryTimeToLive(180)
      .startEvent().userTask("task").camundaAssignee("alice").endEvent().done();
  static final BpmnModelInstance CANDIDATES = Bpmn.createExecutableProcess("pool").camundaHistoryTimeToLive(180)
      .startEvent().userTask("task").camundaCandidateUsers("alice").endEvent().done();

  @Before
  public void setUp() {
    configuration = engineRule.getProcessEngineConfiguration();
    identityService = engineRule.getIdentityService();
    runtimeService = engineRule.getRuntimeService();
    taskService = engineRule.getTaskService();
    authorizationService = engineRule.getAuthorizationService();
    absences = Absences.of(engineRule.getProcessEngine());
    for (String id : new String[] { "alice", "bob" }) {
      identityService.saveUser(identityService.newUser(id));
    }
    absences.setAbsence("alice", null, Date.from(Instant.now().plus(Duration.ofDays(1))), "bob", null);
  }

  @After
  public void tearDown() {
    identityService.clearAuthentication();
    configuration.setAuthorizationEnabled(false);
    for (Authorization authorization : authorizationService.createAuthorizationQuery().list()) {
      authorizationService.deleteAuthorization(authorization.getId());
    }
    identityService.createTenantQuery().list().forEach(t -> identityService.deleteTenant(t.getId()));
    for (User user : identityService.createUserQuery().list()) {
      identityService.deleteUser(user.getId());
    }
  }

  Task start(String key) {
    String pi = runtimeService.startProcessInstanceByKey(key).getId();
    return taskService.createTaskQuery().processInstanceId(pi).singleResult();
  }

  boolean commented(Task task, String... parts) {
    for (Comment comment : taskService.getTaskComments(task.getId())) {
      String message = comment.getFullMessage();
      boolean all = true;
      for (String part : parts) {
        all &= message.contains(part);
      }
      if (all) {
        return true;
      }
    }
    return false;
  }

  @Test
  public void shouldNotGiveATaskToASubstituteWhoMayNotReadIt() {
    testRule.deploy(PROCESS);
    configuration.setAuthorizationEnabled(true);

    Task task = start("work");

    assertThat(task.getAssignee()).isEqualTo("alice");
    assertThat(commented(task, "Not assigned to bob", "may not read the task")).isTrue();

    // with READ_TASK on the process definition, bob could work on it anyway: he gets it
    Authorization grant = authorizationService.createNewAuthorization(Authorization.AUTH_TYPE_GRANT);
    grant.setUserId("bob");
    grant.setResource(Resources.PROCESS_DEFINITION);
    grant.setResourceId("work");
    grant.addPermission(ProcessDefinitionPermissions.READ_TASK);
    authorizationService.saveAuthorization(grant);

    assertThat(start("work").getAssignee()).isEqualTo("bob");
  }

  @Test
  public void shouldGiveATaskToASubstituteWhoIsACandidateOfIt() {
    // the default authorizations of the candidates are written only when the command ends
    testRule.deploy(Bpmn.createExecutableProcess("team").camundaHistoryTimeToLive(180)
        .startEvent().userTask("task").camundaAssignee("alice").camundaCandidateGroups("accounting")
        .endEvent().done());
    identityService.saveGroup(identityService.newGroup("accounting"));
    identityService.createMembership("bob", "accounting");
    configuration.setAuthorizationEnabled(true);
    try {
      assertThat(start("team").getAssignee()).isEqualTo("bob");
    } finally {
      configuration.setAuthorizationEnabled(false);
      identityService.deleteGroup("accounting");
    }
  }

  @Test
  public void shouldHonourARevocationOfTheSubstitute() {
    testRule.deploy(PROCESS);
    // bob may read the tasks through his group, but that is revoked for him
    identityService.saveGroup(identityService.newGroup("staff"));
    identityService.createMembership("bob", "staff");
    Authorization group = authorizationService.createNewAuthorization(Authorization.AUTH_TYPE_GRANT);
    group.setGroupId("staff");
    group.setResource(Resources.PROCESS_DEFINITION);
    group.setResourceId("work");
    group.addPermission(ProcessDefinitionPermissions.READ_TASK);
    authorizationService.saveAuthorization(group);
    Authorization revoke = authorizationService.createNewAuthorization(Authorization.AUTH_TYPE_REVOKE);
    revoke.setUserId("bob");
    revoke.setResource(Resources.PROCESS_DEFINITION);
    revoke.setResourceId("work");
    revoke.removePermission(ProcessDefinitionPermissions.READ_TASK);
    authorizationService.saveAuthorization(revoke);
    // carol, who has no revocation, starts the process: the checks of her command come first
    identityService.saveUser(identityService.newUser("carol"));
    Authorization start = authorizationService.createNewAuthorization(Authorization.AUTH_TYPE_GRANT);
    start.setUserId("carol");
    start.setResource(Resources.PROCESS_DEFINITION);
    start.setResourceId("work");
    start.addPermission(ProcessDefinitionPermissions.CREATE_INSTANCE);
    authorizationService.saveAuthorization(start);
    Authorization instance = authorizationService.createNewAuthorization(Authorization.AUTH_TYPE_GRANT);
    instance.setUserId("carol");
    instance.setResource(Resources.PROCESS_INSTANCE);
    instance.setResourceId("*");
    instance.addPermission(org.camunda.bpm.engine.authorization.Permissions.CREATE);
    authorizationService.saveAuthorization(instance);
    configuration.setAuthorizationEnabled(true);
    try {
      identityService.setAuthentication("carol", null);
      String pi = runtimeService.startProcessInstanceByKey("work").getId();
      identityService.clearAuthentication();
      configuration.setAuthorizationEnabled(false);

      assertThat(taskService.createTaskQuery().processInstanceId(pi).singleResult().getAssignee()).isEqualTo("alice");
    } finally {
      identityService.clearAuthentication();
      identityService.deleteGroup("staff");
    }
  }

  @Test
  public void shouldGiveAnAdministratorEveryTask() {
    testRule.deploy(PROCESS);
    configuration.setAuthorizationEnabled(true);
    identityService.saveGroup(identityService.newGroup("camunda-admin"));
    identityService.createMembership("bob", "camunda-admin");
    try {
      assertThat(start("work").getAssignee()).isEqualTo("bob");
    } finally {
      identityService.deleteGroup("camunda-admin");
    }
  }

  @Test
  public void shouldNotGiveATaskOfATenantToASubstituteOutsideIt() {
    testRule.deployForTenant("t1", PROCESS);
    identityService.saveTenant(identityService.newTenant("t1"));

    Task task = start("work");

    assertThat(task.getAssignee()).isEqualTo("alice");
    assertThat(commented(task, "Not assigned to bob", "tenant")).isTrue();

    identityService.createTenantUserMembership("t1", "bob");
    assertThat(start("work").getAssignee()).isEqualTo("bob");
  }

  @Test
  public void shouldNotAddACandidateWhoMayNotReadTheTask() {
    testRule.deploy(CANDIDATES);
    configuration.setAuthorizationEnabled(true);

    Task task = start("pool");

    assertThat(taskService.createTaskQuery().taskId(task.getId()).taskCandidateUser("bob").count()).isZero();
    assertThat(taskService.createTaskQuery().taskId(task.getId()).taskCandidateUser("alice").count()).isOne();
  }

  @Test
  public void shouldLeaveTasksAtHandoverThatTheSubstituteCouldNotWorkOn() {
    testRule.deployForTenant("t1", PROCESS);
    testRule.deploy(Bpmn.createExecutableProcess("other").camundaHistoryTimeToLive(180)
        .startEvent().userTask("task").endEvent().done());
    identityService.saveTenant(identityService.newTenant("t1"));
    absences.clearAbsence("alice");
    Task ofTenant = start("work");
    Task open = start("other");
    taskService.setAssignee(open.getId(), "alice");
    absences.setAbsence("alice", null, Date.from(Instant.now().plus(Duration.ofDays(1))), "bob", null);

    Handover handover = absences.handOverTasks("alice", 10);

    assertThat(handover.getHandedOver()).isEqualTo(1);
    assertThat(handover.getNotForSubstitute()).isEqualTo(1);
    assertThat(handover.getRemaining()).isEqualTo(1);
    assertThat(taskService.createTaskQuery().taskId(ofTenant.getId()).singleResult().getAssignee()).isEqualTo("alice");
    assertThat(taskService.createTaskQuery().taskId(open.getId()).singleResult().getAssignee()).isEqualTo("bob");
  }

  @Test
  public void shouldStoreTheIdsTheIdentityStoreKeeps() {
    // an identity store that compares ids without regard to case (H2 IGNORECASE, like LDAP or a
    // _ci collation): tasks are assigned to "alice", so the absence must be stored for "alice"
    StandaloneInMemProcessEngineConfiguration ignoreCase = new StandaloneInMemProcessEngineConfiguration();
    ignoreCase.setJdbcUrl("jdbc:h2:mem:absence-ignorecase;IGNORECASE=TRUE");
    ignoreCase.setProcessEngineName("absence-ignorecase");
    ignoreCase.setDatabaseSchemaUpdate(ProcessEngineConfiguration.DB_SCHEMA_UPDATE_CREATE_DROP);
    ignoreCase.setDbMetricsReporterActivate(false);
    ignoreCase.getProcessEnginePlugins().add(new AbsenceSubstitutionPlugin());
    ProcessEngine engine = ignoreCase.buildProcessEngine();
    try {
      IdentityService identity = engine.getIdentityService();
      identity.saveUser(identity.newUser("alice"));
      identity.saveUser(identity.newUser("bob"));
      AbsenceService service = Absences.of(engine);

      Absence absence = service.setAbsence("ALICE", null, Date.from(Instant.now().plus(Duration.ofDays(1))), "Bob",
          null);

      assertThat(absence.getUserId()).isEqualTo("alice");
      assertThat(absence.getSubstituteId()).isEqualTo("bob");
      // the other operations find it under any spelling the store accepts
      assertThat(service.getAbsence("Alice").getSubstituteId()).isEqualTo("bob");
      assertThat(service.getAbsencesSubstitutedBy("BOB")).extracting(Absence::getUserId).containsExactly("alice");
      assertThat(service.resolveSubstitute("ALICE")).isEqualTo("bob");
      engine.getRepositoryService().createDeployment().addModelInstance("work.bpmn", PROCESS).deploy();
      String pi = engine.getRuntimeService().startProcessInstanceByKey("work").getId();
      assertThat(engine.getTaskService().createTaskQuery().processInstanceId(pi).singleResult().getAssignee())
          .isEqualTo("bob");

      service.clearAbsence("ALICE");
      assertThat(service.getAbsence("alice")).isNull();
    } finally {
      engine.close();
    }
  }
}
