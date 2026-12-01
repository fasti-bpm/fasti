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
package dev.fasti.engine.absence.impl;

import java.util.List;

import dev.fasti.engine.foureyes.impl.FourEyesGuard;
import org.camunda.bpm.engine.authorization.Authorization;
import org.camunda.bpm.engine.authorization.Permissions;
import org.camunda.bpm.engine.authorization.ProcessDefinitionPermissions;
import org.camunda.bpm.engine.authorization.Resources;
import org.camunda.bpm.engine.identity.Group;
import org.camunda.bpm.engine.impl.db.entitymanager.cache.DbEntityCache;
import org.camunda.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.camunda.bpm.engine.impl.interceptor.CommandContext;
import org.camunda.bpm.engine.impl.persistence.entity.AuthorizationEntity;
import org.camunda.bpm.engine.impl.persistence.entity.AuthorizationManager;
import org.camunda.bpm.engine.impl.persistence.entity.TaskEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether a substitute may take over a task: assigning a task (or adding a candidate user) gives
 * that user access to it, so a substitute gets only tasks they could already work on.
 * <ul>
 * <li>Four-eyes: not a task whose rule excludes the substitute, who completed a step it checks.</li>
 * <li>Tenant (with the tenant check on): a task of a tenant only to a member of that tenant,
 * directly or through a group.</li>
 * <li>Authorization (when enabled): {@code READ} on the task or {@code READ_TASK} on its process
 * definition, through the substitute's own grants or those of their groups.</li>
 * </ul>
 * Administrators may take over every task except one the four-eyes rule keeps from them. If the
 * identity store cannot answer (for example tenants with LDAP), the task stays where it is.
 */
public final class SubstituteAccess {

  private static final Logger LOG = LoggerFactory.getLogger(SubstituteAccess.class);

  /** Why a substitute may not take over a task, or {@code null} if they may. */
  public enum Refusal {
    FOUR_EYES("the four-eyes control of the task excludes them"),
    TENANT("they are not a member of the tenant of the task"),
    AUTHORIZATION("they may not read the task");

    private final String reason;

    Refusal(String reason) {
      this.reason = reason;
    }

    public String getReason() {
      return reason;
    }
  }

  private SubstituteAccess() {
  }

  /** {@code null} if the substitute may take over the task, otherwise why not. */
  public static Refusal check(CommandContext commandContext, TaskEntity task, String substitute) {
    if (FourEyesGuard.excludes(commandContext, task, substitute)) {
      return Refusal.FOUR_EYES;
    }
    ProcessEngineConfigurationImpl configuration = commandContext.getProcessEngineConfiguration();
    boolean tenantCheck = task.getTenantId() != null && configuration.isTenantCheckEnabled();
    boolean authorization = configuration.isAuthorizationEnabled();
    if (!tenantCheck && !authorization) {
      return null;
    }
    List<String> groups;
    try {
      groups = groupsOf(commandContext, substitute);
      if (isAdmin(configuration, substitute, groups)) {
        return null;
      }
      if (tenantCheck && !isTenantMember(commandContext, substitute, task.getTenantId())) {
        return Refusal.TENANT;
      }
    } catch (RuntimeException e) {
      LOG.warn("Task {}: cannot read the groups or tenants of substitute {}, the task stays where it is: {}",
          task.getId(), substitute, e.getMessage());
      return tenantCheck ? Refusal.TENANT : Refusal.AUTHORIZATION;
    }
    if (authorization && !mayRead(commandContext, task, substitute, groups)) {
      return Refusal.AUTHORIZATION;
    }
    return null;
  }

  static List<String> groupsOf(CommandContext commandContext, String userId) {
    return commandContext.runWithoutAuthorization(() -> commandContext.getReadOnlyIdentityProvider()
        .createGroupQuery().groupMember(userId).list().stream().map(Group::getId).toList());
  }

  static boolean isAdmin(ProcessEngineConfigurationImpl configuration, String userId, List<String> groups) {
    List<String> adminUsers = configuration.getAdminUsers();
    if (adminUsers != null && adminUsers.contains(userId)) {
      return true;
    }
    List<String> adminGroups = configuration.getAdminGroups();
    return adminGroups != null && groups.stream().anyMatch(adminGroups::contains);
  }

  static boolean isTenantMember(CommandContext commandContext, String userId, String tenantId) {
    Long count = commandContext.runWithoutAuthorization(() -> commandContext.getReadOnlyIdentityProvider()
        .createTenantQuery().userMember(userId).includingGroupsOfUser(true).tenantId(tenantId).count());
    return count != null && count > 0;
  }

  static boolean mayRead(CommandContext commandContext, TaskEntity task, String userId, List<String> groups) {
    // a manager of its own: the one of the command remembers per command whether revocations
    // exist, for whichever user it checked first, and would mix the caller up with the substitute
    AuthorizationManager authorizations = new AuthorizationManager();
    if (pendingReadGrant(commandContext, task, userId, groups)
        || authorizations.isAuthorized(userId, groups, Permissions.READ, Resources.TASK, task.getId())) {
      return true;
    }
    String key = task.getProcessDefinition() == null ? null : task.getProcessDefinition().getKey();
    return key != null
        && authorizations.isAuthorized(userId, groups, ProcessDefinitionPermissions.READ_TASK,
            Resources.PROCESS_DEFINITION, key);
  }

  /**
   * Whether the command is about to grant the user READ on the task. A new task gets its default
   * authorizations (a candidate user or group may read it) in this command, but they reach the
   * database only when it ends, so the query of {@link AuthorizationManager} does not see them yet
   * when the task is created or assigned.
   */
  static boolean pendingReadGrant(CommandContext commandContext, TaskEntity task, String userId, List<String> groups) {
    DbEntityCache cache = commandContext.getDbEntityManager().getDbEntityCache();
    return commandContext.getDbEntityManager().getCachedEntitiesByType(AuthorizationEntity.class).stream()
        .filter(cache::isTransient)
        .anyMatch(grant -> grant.getAuthorizationType() == Authorization.AUTH_TYPE_GRANT
            && grant.getResourceType() == Resources.TASK.resourceType()
            && task.getId().equals(grant.getResourceId())
            && (userId.equals(grant.getUserId()) || (grant.getGroupId() != null && groups.contains(grant.getGroupId())))
            && grant.isPermissionGranted(Permissions.READ));
  }
}
