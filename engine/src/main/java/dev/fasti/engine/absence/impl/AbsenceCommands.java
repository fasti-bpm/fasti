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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.fasti.engine.absence.Absence;
import dev.fasti.engine.absence.AbsenceService.Handover;
import org.camunda.bpm.engine.AuthorizationException;
import org.camunda.bpm.engine.BadUserRequestException;
import org.camunda.bpm.engine.ProcessEngineException;
import org.camunda.bpm.engine.authorization.Permission;
import org.camunda.bpm.engine.authorization.Permissions;
import org.camunda.bpm.engine.authorization.Resources;
import org.camunda.bpm.engine.history.UserOperationLogEntry;
import org.camunda.bpm.engine.impl.TaskQueryImpl;
import org.camunda.bpm.engine.impl.cfg.CommandChecker;
import org.camunda.bpm.engine.impl.identity.Authentication;
import org.camunda.bpm.engine.impl.interceptor.Command;
import org.camunda.bpm.engine.impl.interceptor.CommandContext;
import org.camunda.bpm.engine.impl.persistence.entity.TaskEntity;
import org.camunda.bpm.engine.impl.util.ClockUtil;
import org.camunda.bpm.engine.task.Task;

/** The commands of the absence service. */
public final class AbsenceCommands {

  static final int MAX_ID_LENGTH = 64;
  static final int MAX_NOTE_LENGTH = 255;

  private AbsenceCommands() {
  }

  /** A user manages their own absence; others need the permission on the user. */
  static void checkPermission(CommandContext commandContext, Permission permission, String userId) {
    String current = commandContext.getAuthenticatedUserId();
    if (current != null && current.equals(userId)) {
      return;
    }
    commandContext.getAuthorizationManager().checkAuthorization(permission, Resources.USER, userId);
  }

  /**
   * Whether the current user may see the given user: themselves, or with {@code READ} on the user.
   * Without an authenticated user or with authorization off, anyone may.
   */
  static boolean mayRead(CommandContext commandContext, String userId) {
    try {
      checkPermission(commandContext, Permissions.READ, userId);
      return true;
    } catch (AuthorizationException e) {
      return false;
    }
  }

  static void requireUserId(String userId) {
    if (userId == null || userId.isEmpty()) {
      throw new BadUserRequestException("A user id is required.");
    }
  }

  /**
   * The id the identity store keeps for the user (absences are stored under it), or the id as
   * given for a user it does not know, or while absences cannot be read (the identity tables may
   * be missing then as well).
   */
  static String stored(CommandContext commandContext, AbsenceSettings settings, String userId) {
    if (!storageReadable(commandContext, settings)) {
      return userId;
    }
    String stored = AbsenceResolver.storedUserId(commandContext, userId);
    return stored != null ? stored : userId;
  }

  static AbsenceSettings requireEnabled(AbsenceSettings settings) {
    if (settings == null) {
      throw new BadUserRequestException("Absence substitution is not enabled on this process engine "
          + "(fasti.absence.enabled, or the plugin dev.fasti.engine.absence.AbsenceSubstitutionPlugin).");
    }
    if (!settings.isAvailable()) {
      throw new BadUserRequestException("Absence substitution is not available: " + settings.getUnavailableReason());
    }
    return settings;
  }

  /** Reads the absence of a user. */
  public static class GetAbsenceCmd implements Command<Absence> {
    protected final AbsenceSettings settings;
    protected final String userId;

    public GetAbsenceCmd(AbsenceSettings settings, String userId) {
      this.settings = settings;
      this.userId = userId;
    }

    @Override
    public Absence execute(CommandContext commandContext) {
      requireUserId(userId);
      String userId = stored(commandContext, settings, this.userId);
      checkPermission(commandContext, Permissions.READ, userId);
      return storageReadable(commandContext, settings) ? AbsenceStore.find(commandContext, userId) : null;
    }
  }

  /**
   * Whether ACT_ID_INFO can be read: not when the plugin found it missing; without the plugin (an
   * absence set by another node can still be seen) when the engine uses the identity tables.
   */
  static boolean storageReadable(CommandContext commandContext, AbsenceSettings settings) {
    return settings != null ? settings.isAvailable() : commandContext.getProcessEngineConfiguration().isDbIdentityUsed();
  }

  /** Validates and stores the absence of a user. */
  public static class SetAbsenceCmd implements Command<Absence> {
    protected final AbsenceSettings settings;
    protected final String userId;
    protected final Date from;
    protected final Date until;
    protected final String substituteId;
    protected final String note;

    public SetAbsenceCmd(AbsenceSettings settings, String userId, Date from, Date until, String substituteId, String note) {
      this.settings = settings;
      this.userId = userId;
      this.from = from;
      this.until = until;
      this.substituteId = substituteId;
      this.note = note;
    }

    @Override
    public Absence execute(CommandContext commandContext) {
      requireEnabled(settings);
      requireUserId(userId);
      // on the ids the identity store keeps, which the absence is stored under, as the other
      // commands check them
      checkPermission(commandContext, Permissions.UPDATE, stored(commandContext, settings, userId));

      Date now = ClockUtil.getCurrentTime();
      Date start = from != null ? from : now;
      if (until == null) {
        throw new BadUserRequestException("The end of the absence (until) is required.");
      }
      if (!until.after(now)) {
        throw new BadUserRequestException("The end of the absence must be in the future.");
      }
      if (!until.after(start)) {
        throw new BadUserRequestException("The end of the absence must be after its start.");
      }
      if (substituteId == null || substituteId.isEmpty()) {
        throw new BadUserRequestException("A substitute is required.");
      }
      if (substituteId.equals(userId)) {
        throw new BadUserRequestException("A user cannot be their own substitute.");
      }
      if (substituteId.length() > MAX_ID_LENGTH) {
        throw new BadUserRequestException("The substitute id is too long.");
      }
      String trimmedNote = note == null || note.trim().isEmpty() ? null : note.trim();
      if (trimmedNote != null && (trimmedNote.length() > MAX_NOTE_LENGTH || tooLongForDb2(commandContext, trimmedNote))) {
        throw new BadUserRequestException("The note may have at most " + MAX_NOTE_LENGTH + " characters.");
      }
      // before the other absences are read: a concurrent write that would close a circle with
      // this one waits here and then sees this absence
      AbsenceStore.lock(commandContext);
      // the ids the identity store keeps: an identity store that ignores case finds "Alice" for
      // "alice", and the absence must apply to the id tasks are assigned to
      String storedUserId = AbsenceResolver.storedUserId(commandContext, userId);
      if (storedUserId == null) {
        throw new BadUserRequestException("User '" + userId + "' does not exist.");
      }
      String storedSubstituteId = AbsenceResolver.storedUserId(commandContext, substituteId);
      if (storedSubstituteId != null && !mayRead(commandContext, storedSubstituteId)) {
        storedSubstituteId = null;
      }
      if (storedUserId.equals(storedSubstituteId)) {
        throw new BadUserRequestException("A user cannot be their own substitute.");
      }
      // one answer for a substitute the caller may not see, one that does not exist and one whose
      // own substitutes lead back: it tells nothing about other users or their absences
      if (storedSubstituteId == null
          || leadsBack(commandContext, storedUserId, storedSubstituteId, start.before(now) ? now : start)) {
        throw new BadUserRequestException("The substitute '" + substituteId + "' cannot be chosen: there is no "
            + "such user you may see, or tasks would come back to '" + userId + "' through the substitutes "
            + "of absent substitutes. Choose someone else.");
      }
      AbsenceStore.deleteEnded(commandContext, now);

      Absence absence = new Absence(storedUserId, start, until, storedSubstituteId, trimmedNote);
      AbsenceStore.save(commandContext, absence);
      return absence;
    }

    /**
     * Whether following the substitutes leads back to the user at some time of the new absence
     * (from {@code start}): each absence on the way narrows the time in which all users passed
     * so far are away together, and the walk ends where none is left.
     */
    protected boolean leadsBack(CommandContext commandContext, String userId, String substituteId, Date start) {
      Date from = start;
      Date to = until;
      Set<String> passed = new HashSet<>();
      String current = substituteId;
      for (int hop = 0; hop < settings.getMaxHops() * 2 && current != null && passed.add(current); hop++) {
        Absence next = AbsenceStore.find(commandContext, current);
        if (next == null || !next.overlaps(from, to)) {
          return false;
        }
        if (next.getFrom().after(from)) {
          from = next.getFrom();
        }
        if (next.getUntil().before(to)) {
          to = next.getUntil();
        }
        if (userId.equals(next.getSubstituteId())) {
          return true;
        }
        current = next.getSubstituteId();
      }
      return false;
    }

    protected boolean tooLongForDb2(CommandContext commandContext, String value) {
      // DB2 counts VARCHAR lengths in bytes
      return "db2".equals(commandContext.getProcessEngineConfiguration().getDatabaseType())
          && value.getBytes(StandardCharsets.UTF_8).length > MAX_NOTE_LENGTH;
    }
  }

  /** Removes the absence of a user. */
  public static class ClearAbsenceCmd implements Command<Void> {
    protected final AbsenceSettings settings;
    protected final String userId;

    public ClearAbsenceCmd(AbsenceSettings settings, String userId) {
      this.settings = settings;
      this.userId = userId;
    }

    @Override
    public Void execute(CommandContext commandContext) {
      requireUserId(userId);
      String userId = stored(commandContext, settings, this.userId);
      checkPermission(commandContext, Permissions.UPDATE, userId);
      if (storageReadable(commandContext, settings)) {
        AbsenceStore.delete(commandContext, userId);
        if (settings != null) {
          AbsenceStore.deleteEnded(commandContext, ClockUtil.getCurrentTime());
        }
      }
      return null;
    }
  }

  /** The active absences whose tasks go to a user now. */
  public static class GetSubstitutedAbsencesCmd implements Command<List<Absence>> {
    protected final AbsenceSettings settings;
    protected final String userId;

    public GetSubstitutedAbsencesCmd(AbsenceSettings settings, String userId) {
      this.settings = settings;
      this.userId = userId;
    }

    @Override
    public List<Absence> execute(CommandContext commandContext) {
      requireUserId(userId);
      String userId = stored(commandContext, settings, this.userId);
      checkPermission(commandContext, Permissions.READ, userId);
      List<Absence> result = new ArrayList<>();
      if (settings == null || !settings.isAvailable()) {
        return result;
      }
      Date now = ClockUtil.getCurrentTime();
      // one statement for all absences; the walks below are answered from it
      Map<String, Absence> all = AbsenceStore.findAll(commandContext);
      for (Absence absence : all.values()) {
        if (absence.isActiveAt(now)
            && userId.equals(AbsenceResolver.follow(commandContext, settings.getMaxHops(), absence.getUserId(),
                absence.getSubstituteId(), now))) {
          result.add(absence);
        }
      }
      return result;
    }
  }

  /**
   * The present substitute of a user who is absent now. Absent substitutes are followed as far as
   * the caller may see them ({@code READ} on each); from there on the answer is the direct
   * substitute, so that it tells nothing about the absence of a user the caller may not see.
   */
  public static class ResolveSubstituteCmd implements Command<String> {
    protected final AbsenceSettings settings;
    protected final String userId;

    public ResolveSubstituteCmd(AbsenceSettings settings, String userId) {
      this.settings = settings;
      this.userId = userId;
    }

    @Override
    public String execute(CommandContext commandContext) {
      requireUserId(userId);
      String userId = stored(commandContext, settings, this.userId);
      checkPermission(commandContext, Permissions.READ, userId);
      if (settings == null || !settings.isAvailable()) {
        return null;
      }
      Date now = ClockUtil.getCurrentTime();
      Absence absence = AbsenceStore.find(commandContext, userId);
      if (absence == null || !absence.isActiveAt(now)) {
        return null;
      }
      return AbsenceResolver.follow(commandContext, settings.getMaxHops(), userId, absence.getSubstituteId(), now,
          user -> mayRead(commandContext, user));
    }
  }

  /**
   * Hands the active tasks of a user over to the substitute of their absence (also an upcoming
   * one). The caller must be allowed to manage the absence of the user and, like with the task
   * API, to assign each task ({@code TASK_ASSIGN} or {@code UPDATE} on the task or its process
   * definition, and a tenant of the caller); tasks the caller may not assign stay and are
   * counted. Administrators may assign every task. Each task is assigned like with the task API
   * (operation log entry "Assign" when a user is authenticated) and gets a comment and the
   * substitution marks.
   */
  public static class HandOverTasksCmd implements Command<Handover> {
    protected final AbsenceSettings settings;
    protected final String userId;
    protected final int maxTasks;

    /** How many pages of tasks one call looks at when the caller may not assign some of them. */
    protected static final int MAX_PAGES = 20;

    public HandOverTasksCmd(AbsenceSettings settings, String userId, int maxTasks) {
      this.settings = settings;
      this.userId = userId;
      this.maxTasks = maxTasks;
    }

    @Override
    public Handover execute(CommandContext commandContext) {
      requireEnabled(settings);
      requireUserId(userId);
      String userId = stored(commandContext, settings, this.userId);
      checkPermission(commandContext, Permissions.UPDATE, userId);
      Date now = ClockUtil.getCurrentTime();
      Absence absence = AbsenceStore.find(commandContext, userId);
      if (absence == null || !now.before(absence.getUntil())) {
        throw new BadUserRequestException("User '" + userId + "' has no current or upcoming absence.");
      }
      String substitute = AbsenceResolver.follow(commandContext, settings.getMaxHops(), userId, absence.getSubstituteId(), now);
      if (substitute == null) {
        throw new BadUserRequestException("No present substitute can be found for '" + userId + "'.");
      }

      TaskQueryImpl all = new TaskQueryImpl();
      all.taskAssignee(userId);
      long assigned = countWithoutChecks(commandContext, all);
      // found regardless of READ on the task (so that the ones left behind can be counted), but
      // only in the tenants of the caller; whether the caller may assign is checked per task
      TaskQueryImpl active = new TaskQueryImpl();
      // the id makes the order total, so that the pages below neither repeat nor skip a task
      active.taskAssignee(userId).active().orderByTaskCreateTime().asc().orderByTaskId().asc();
      int limit = Math.max(1, maxTasks);
      boolean checkEachTask = !isAdmin(commandContext);
      String message = "Handed over to " + substitute + " as substitute for " + userId + ", who is absent from "
          + absence.getFrom().toInstant() + " until " + absence.getUntil().toInstant() + ".";
      int count = 0;
      int notAllowed = 0;
      int notForSubstitute = 0;
      for (int page = 0; page < MAX_PAGES && count < limit; page++) {
        // the task manager pages with the values of the query; the assignments of this command
        // are not flushed yet, so the pages do not shift
        active.setFirstResult(page * limit);
        active.setMaxResults(limit);
        List<Task> tasks = commandContext.runWithoutAuthorization(() -> active.executeList(commandContext, null));
        for (Task each : tasks) {
          if (count == limit) {
            break;
          }
          TaskEntity task = (TaskEntity) each;
          if (checkEachTask && !mayAssign(commandContext, task)) {
            notAllowed++;
            continue;
          }
          // assigning gives the substitute access to the task: only one they could work on
          if (SubstituteAccess.check(commandContext, task, substitute) != null) {
            notForSubstitute++;
            continue;
          }
          SubstitutionRecorder.markSubstituted(task, userId, substitute);
          SubstitutionRecorder.comment(commandContext, task, message);
          task.setAssignee(substitute);
          task.triggerUpdateEvent();
          task.logUserOperation(UserOperationLogEntry.OPERATION_TYPE_ASSIGN);
          count++;
        }
        if (tasks.size() < limit) {
          break;
        }
      }
      return new Handover(substitute, count, Math.max(0, assigned - count), notAllowed, notForSubstitute);
    }

    /** Whether the checks of the engine (authorization, tenant) let the current user assign the task. */
    protected boolean mayAssign(CommandContext commandContext, TaskEntity task) {
      try {
        for (CommandChecker checker : commandContext.getProcessEngineConfiguration().getCommandCheckers()) {
          checker.checkTaskAssign(task);
        }
        return true;
      } catch (ProcessEngineException e) {
        // the tenant check refuses with a plain ProcessEngineException
        if (e instanceof AuthorizationException || e.getClass() == ProcessEngineException.class) {
          return false;
        }
        throw e;
      }
    }

    protected boolean isAdmin(CommandContext commandContext) {
      Authentication authentication = commandContext.getAuthentication();
      return authentication != null && commandContext.getAuthorizationManager().isCamundaAdmin(authentication);
    }

    protected long countWithoutChecks(CommandContext commandContext, TaskQueryImpl query) {
      boolean tenantCheck = commandContext.isTenantCheckEnabled();
      commandContext.disableTenantCheck();
      try {
        return commandContext.runWithoutAuthorization(() -> query.executeCount(commandContext));
      } finally {
        if (tenantCheck) {
          commandContext.enableTenantCheck();
        }
      }
    }
  }
}
