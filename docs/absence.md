English | [Tiếng Việt](absence.vi.md)

# Substitutes during absence

> **New in 1.1.0.** The 1.0.x releases and images do not have this feature; its settings have no
> effect there.

Work should not wait for someone on leave. A user records an absence (from, until, a substitute
and an optional note); while the absence is active, user tasks created for or assigned to that
user go to the substitute. Asked for on the forum in
[2788](https://forum.camunda.io/t/2788) and [38199](https://forum.camunda.io/t/38199).

## What happens during an absence

- **A task for the absent user goes to the substitute**: when a BPMN user task or a CMMN human
  task is created with the absent user as assignee, or is assigned to them later (task API,
  delegation, the web UI), the engine assigns it to the substitute instead.
- **Absent substitutes are followed**: if the substitute is away as well, their substitute
  gets the task, at most `max-hops` users far (default 5). The first present user wins. If the
  way leads back to a user already passed, a substitute no longer exists, or every user in
  reach is away, the task stays with the absent user (nothing is lost).
- **Absent candidate users**: when a task is created, the substitute of each absent candidate
  user becomes a candidate user as well; the absent user stays one
  (`substitute-candidates`, default `true`).
- **The absent user is evidently there** when they assign a task to themselves (claim): that is
  never redirected.
- **A substitute only gets tasks they could work on.** Assigning a task, or adding a candidate
  user, gives that user access to it; the substitute a user chose must not widen who sees their
  work. A task stays with the absent user, with a comment saying why ("Not assigned to bob as
  substitute for alice, who is absent: …"), if the four-eyes control of the task excludes the
  substitute (they completed a step it checks), if the task belongs to a tenant the substitute is
  not a member of (directly or through a group), or, with authorization checks on, if the
  substitute may not read it (`READ` on the task or `READ_TASK` on its process definition,
  granted to them or their groups). Administrators may take over every task the four-eyes
  control allows. If the identity store cannot list the groups or tenants of the substitute
  (for example tenants with LDAP), the task stays as well.
- **Ids are stored as the identity store keeps them**: with an identity store that ignores case
  (LDAP, a database with a case-insensitive collation), an absence set for `ALICE` with substitute
  `Bob` is stored for `alice` and `bob`, the ids tasks are assigned to.
- **Substitutions are recorded**: when the assignee is substituted, the task gets a comment
  such as "Assigned to bob as substitute for alice, who is absent." and the local task variables
  `fasti_absentAssignee` (the absent user) and `fasti_absenceSubstitute` (who got the task). A
  substitute added as candidate user leaves a comment only ("Candidate user bob added as
  substitute for alice, who is absent."), no variables. Comments need history: at history level
  `none` no comment is written, so there only the variables mark a substituted assignee.
  The variables can be queried (`POST /task` with
  `{"taskVariables": [{"name": "fasti_absentAssignee", "operator": "eq", "value": "alice"}]}`;
  the `GET` syntax `name_operator_value` cannot hold the underscores of the names) and stay in
  the history (`includeDeleted`). They are removed once the task moves on from the substitute, for example back to
  the absent user after their return. The two variables are for display and queries: anyone
  who may change the variables of the task can change them, and no permission or four-eyes
  decision depends on them (the engine only reads `fasti_absenceSubstitute` to see that a task
  already went to a substitute).
- **Tasks the user had before the absence** are not moved automatically: the user (or an
  administrator) hands them over explicitly with **Hand over my open tasks now**. Suspended
  tasks stay. When a user is authenticated, each handover is in the operation log as
  "Assign".

Not covered: tasks created without a process or case (`TaskService#newTask`) are only moved by
the handover, and candidate users added to a task after it was created get no substitute.

## In the web UI

- **Preferences → Absence**: set from (empty for now), until, the substitute (with user search)
  and a note; end the absence; hand over your open tasks now.
- **Tasklist**: a banner says when you are away or about to be, and for whom you stand in.
  Cards of tasks held for an absent user show "For *name*"; the task details say
  "Assigned to you as substitute for *name*".
- **Admin → Users → a user → Absence**: the same for any user, for administrators.

## REST API

All below `/engine-rest/user/{id}/absence` (also in the OpenAPI document):

| Method and path | What it does |
|---|---|
| `GET /user/{id}/absence` | The absence (`status`: `none`, `upcoming`, `active`, `ended`), `enabled` and, while active, `effectiveSubstituteId`: who gets the tasks now. Absent substitutes are followed as far as the caller has `READ` on them; otherwise it is the substitute of the absence itself |
| `PUT /user/{id}/absence` | Sets it: `{"from": "...", "until": "...", "substituteId": "bob", "note": "..."}`; `from` optional |
| `DELETE /user/{id}/absence` | Ends it |
| `POST /user/{id}/absence/handover?maxTasks=500` | Hands the open tasks over now: `{"substituteId", "handedOver", "remaining", "notAllowed", "notForSubstitute"}`; `notAllowed` counts tasks the caller may not assign, `notForSubstitute` tasks the substitute could not work on (see above); both stay |
| `GET /user/{id}/absence/substituting` | The absences active now whose tasks go to this user |

Dates use the date format of the REST API (`yyyy-MM-dd'T'HH:mm:ss.SSSZ`, with time zone). The
engine compares them with its clock in UTC, so absences work across time zones.

Validation (`400`): an end is required, after the start and in the future; the substitute
must differ from the user, exist, and be a user the caller may see (`READ` on the user, as the
user search needs); a substitute whose own substitutes lead back to the user while they are
all absent is refused; the note has at most 255 characters. A substitute that does not exist,
one the caller may not see and one that leads back get the same answer ("… cannot be
chosen …"), so the request tells nothing about other users or their absences.

**Authorization**: a user manages their own absence. The absence of another user needs
`READ` (to see) or `UPDATE` (to change, hand over) on that user (resource `USER`), which
members of `camunda-admin` have. The handover also needs the permission to assign each task,
as the task API does (`TASK_ASSIGN` or `UPDATE` on the task, or `TASK_ASSIGN` or `UPDATE_TASK`
on its process definition): a task without it stays with the user and is counted in
`notAllowed`. Tasks of a tenant the caller does not belong to are not looked at; they stay as
well and only count in `remaining`. With the default task permission (`UPDATE`) an assignee may
hand over their own tasks; with `defaultUserPermissionForTask=TASK_WORK` they may not, and
someone with `TASK_ASSIGN` or an administrator (member of an admin group) does it. Without
authorization checks, as everywhere in the engine, anyone may.

Java: `Absences.of(processEngine)` returns the `AbsenceService` with the same operations.

## Turning it on

| Distribution | Setting |
|---|---|
| Fasti BPM Run | On in `default.yml` (`fasti.absence.enabled: true`); off in `production.yml` until you uncomment it |
| Spring Boot starter | `fasti.absence.enabled=true` (off by default) |
| Container image | `FASTI_ABSENCE_ENABLED=true` (off by default) |
| Tomcat, WildFly | Uncomment the plugin `dev.fasti.engine.absence.AbsenceSubstitutionPlugin` in `bpm-platform.xml` / `standalone.xml` |

Further properties: `fasti.absence.max-hops` (default `5`) and
`fasti.absence.substitute-candidates` (default `true`); for Tomcat and WildFly the plugin
properties `maxHops` and `substituteCandidates`.

Why off by default for embedded engines and existing databases: the setting changes how tasks
are assigned, and every node of a cluster should agree on it. Nothing changes until a user
records an absence; the cost is one small query of the user info per task assignment.

## Storage and compatibility

Absences are stored as user info of the identity service (table `ACT_ID_INFO`, keys
`fasti.absence.from`, `fasti.absence.until`, `fasti.absence.substitute`, `fasti.absence.note`,
times as ISO-8601 instants in UTC). **The database schema stays that of Camunda 7.24**: no new
table or column, rollback stays possible.

- **Camunda 7.24 nodes** on the same database ignore absences (they do not substitute) and
  keep the user info untouched. Turn the feature on for every Fasti node at once.
- **LDAP and other read-only identity providers**: users cannot be changed through the engine,
  but their user info lives in the engine database, so absences work. The substitute must be a
  user the identity provider knows.
- **Single sign-on**: the same; the substitute must be known to the identity service.
- **Without the identity tables** (`dbIdentityUsed=false` and no `ACT_ID_*` tables) absences
  cannot be stored: the plugin logs why, the REST API answers `enabled: false` with the reason,
  and the web UI says the feature is not available.
- Deleting a user (through the engine) deletes their absence with the other user info.
- Ended absences are removed the next time any absence is set or ended, so the table holds
  current and upcoming absences only. Until then `GET /user/{id}/absence` still answers
  `status: ended`.
- The Camunda 7.24 schema has no index on `ACT_ID_INFO (USER_ID_, …)`, and Fasti does not add
  one to the schema. Without such an index every lookup reads the table: a command looks a user
  up once, the first user a command asks for is read alone, and the second makes the command read
  all absences with one statement, which answers every later lookup (a chain of three substitutes
  sends two statements instead of four). With the optional index `FASTI_IDX_ID_INFO_USER`
  ([performance](performance.md)), which an administrator creates, each lookup is an index seek
  and users are read one by one. The engine checks for the index at start. The list "who do I
  stand in for" reads all absences with one statement.
- Writes of absences hold the exclusive lock of the engine (the row of `ACT_GE_PROPERTY` that
  deployments lock), so two first writes for the same user at the same time cannot mix, and two
  users who name each other at the same time are not both accepted (the check for a way back
  runs under the lock). Like the engine for deployments, Fasti takes no such lock on H2, which
  is meant for development.
