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

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.camunda.bpm.engine.IdentityService;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.impl.cfg.TransactionState;
import org.camunda.bpm.engine.impl.cmd.CreateMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.CreateTenantGroupMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.CreateTenantUserMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteGroupCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteTenantCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteTenantGroupMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteTenantUserMembershipCmd;
import org.camunda.bpm.engine.impl.cmd.DeleteUserCmd;
import org.camunda.bpm.engine.impl.cmd.SaveGroupCmd;
import org.camunda.bpm.engine.impl.cmd.SaveTenantCmd;
import org.camunda.bpm.engine.impl.cmd.SaveUserCmd;
import org.camunda.bpm.engine.impl.cmd.UnlockUserCmd;
import org.camunda.bpm.engine.impl.context.Context;
import org.camunda.bpm.engine.impl.interceptor.Command;
import org.camunda.bpm.engine.impl.interceptor.CommandContext;
import org.camunda.bpm.engine.impl.interceptor.CommandInterceptor;

/**
 * Counts the committed changes of users, groups, tenants and memberships made through the
 * identity service of an engine, whichever API they came from (REST, web applications, Java).
 * <p>
 * A cache of something read from the identity store (a checked password, the groups of a user,
 * the stored spelling of a user id) remembers the {@link #generation} it read under and treats
 * its entry as gone once the generation moved on. The generation is read before the identity
 * store, so a change that commits during the read is never cached as current. Changes made on
 * another node, or directly in LDAP, are not seen here; caches expire those by time.
 */
public final class IdentityChanges {

  static final Set<Class<?>> COMMANDS = Set.of(
      SaveUserCmd.class, DeleteUserCmd.class, UnlockUserCmd.class,
      SaveGroupCmd.class, DeleteGroupCmd.class, CreateMembershipCmd.class, DeleteMembershipCmd.class,
      SaveTenantCmd.class, DeleteTenantCmd.class,
      CreateTenantUserMembershipCmd.class, DeleteTenantUserMembershipCmd.class,
      CreateTenantGroupMembershipCmd.class, DeleteTenantGroupMembershipCmd.class);

  /** Per identity service, that is per engine. */
  private static final Map<IdentityService, AtomicLong> GENERATIONS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private IdentityChanges() {
  }

  /** The number of identity changes committed on this node so far; 0 for an unknown engine. */
  public static long generation(ProcessEngine engine) {
    return engine == null ? 0 : generation(engine.getIdentityService());
  }

  /** The number of identity changes committed on this node so far. */
  public static long generation(IdentityService identityService) {
    if (identityService == null) {
      return 0;
    }
    AtomicLong generation = GENERATIONS.get(identityService);
    return generation == null ? 0 : generation.get();
  }

  /** Records a change of the identity data of the engine of this identity service. */
  public static void changed(IdentityService identityService) {
    if (identityService != null) {
      GENERATIONS.computeIfAbsent(identityService, key -> new AtomicLong()).incrementAndGet();
    }
  }

  /** Whether the command changes users, groups, tenants or memberships. */
  public static boolean isIdentityChange(Command<?> command) {
    return command != null && COMMANDS.contains(command.getClass());
  }

  /**
   * Part of every engine (after the custom interceptors, so inside the command context): counts a
   * change once its transaction committed.
   */
  public static class Interceptor extends CommandInterceptor {

    @Override
    public <T> T execute(Command<T> command) {
      T result = next.execute(command);
      if (isIdentityChange(command)) {
        CommandContext commandContext = Context.getCommandContext();
        if (commandContext != null) {
          IdentityService identityService = commandContext.getProcessEngineConfiguration().getIdentityService();
          // now, at the commit and at a rollback: a cache filled in between may hold a state that
          // is not the committed one (the old state, or the uncommitted change itself)
          changed(identityService);
          commandContext.getTransactionContext()
              .addTransactionListener(TransactionState.COMMITTED, committed -> changed(identityService));
          commandContext.getTransactionContext()
              .addTransactionListener(TransactionState.ROLLED_BACK, rolledBack -> changed(identityService));
        }
      }
      return result;
    }
  }
}
