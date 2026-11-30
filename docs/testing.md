English | [Tiếng Việt](testing.vi.md)

# Testing Fasti BPM

* [What CI runs](#what-ci-runs)
* [Running the tests locally](#running-the-tests-locally)
* [Engine tests on a real database](#engine-tests-on-a-real-database)
* [Web UI: unit and end-to-end tests](#web-ui-unit-and-end-to-end-tests)
* [Writing tests](#writing-tests)
* [Limiting the number of engine tests](#limiting-the-number-of-engine-tests)

## What CI runs

| Workflow | When | What |
|---|---|---|
| `build.yml` → Java 17, Java 21 | every pull request and push to `main` | `./mvnw verify` of the whole build (all unit tests of the engine, REST API, web applications, starter, Run); on Java 21 also the [license book](../distro/license-book/check-license-book.py) against the jars of Run and the Tomcat bundle |
| `build.yml` → Quarkus extension tests | same | the Quarkus extension with its profile `quarkus-tests` |
| `build.yml` → Spring Boot starter integration tests | same | the `*IT.java` of the starter (OIDC login and logout, REST and web applications in a real server), profile `integration-test-spring-boot-starter` |
| `build.yml` → Web UI | same | lint, type checks and unit tests of `webapps/frontend-next` |
| `build.yml` → End-to-end tests | same | the container image built from the change, the Playwright suite `e2e/specs`, then single sign-on (`e2e/sso`) against Keycloak with the realm `e2e/sso/keycloak-realm.json` |
| `databases.yml` | every pull request and push: PostgreSQL 17, MariaDB 11.4; weekly and on demand: SQL Server 2022, Oracle Free 23, Db2 12.1 | the tests of the Fasti packages of the engine (`dev/fasti/**`: audit trail, absence, workload, analytics, four-eyes, identity), whose SQL is written by hand |
| `codeql.yml` | pull requests, `main`, weekly | CodeQL for Java and JavaScript/TypeScript |
| `image-scan.yml` | weekly, and for each release image | Trivy on the supported image tags; findings go to code scanning |
| `kubernetes.yml` | changes of the Helm chart and manifests | `helm lint`, `helm template` with every value set, refusal cases and pinned images (`distro/kubernetes/validate.sh`) |

The upstream Camunda 7.24 test suites under `qa/` (integration tests in Tomcat and WildFly with
Arquillian, database upgrade tests) are kept and can be run as described below; CI does not run
them.

## Running the tests locally

The build needs Java 21 (Java 17 works too) and runs with the Maven wrapper from the root of the
repository. Build a module together with the modules it needs (`-am`):

```shell
# the engine and its tests
./mvnw -pl engine -am verify

# one test class (or a pattern) in a module
./mvnw -pl engine-rest/engine-rest -am package -Dtest=AuditRestServiceTest -Dsurefire.failIfNoSpecifiedTests=false

# the whole build without the unit tests of the web UI, as CI runs it
./mvnw verify -P '!frontend-next-tests'
```

The REST API tests run with Jersey by default; the RESTEasy profile (`-Presteasy`) needs its own
setup. The starter integration tests:

```shell
./mvnw install -DskipTests -P '!frontend-next-tests' -am -pl spring-boot-starter/starter,spring-boot-starter/starter-rest,spring-boot-starter/starter-security,spring-boot-starter/starter-mcp,spring-boot-starter/starter-test,spring-boot-starter/starter-client/spring,spring-boot-starter/starter-client/spring-boot,spring-boot-starter/starter-webapp-core,spring-boot-starter/starter-webapp
./mvnw verify -P integration-test-spring-boot-starter -f spring-boot-starter/pom.xml \
  -pl '!starter-qa/integration-test-webapp,!starter-qa/integration-test-webapp/invoice-example,!starter-qa/integration-test-webapp/runtime'
```

## Engine tests on a real database

`database/pom.xml` has a profile per database with its driver. Select `database` and the
database, and give the connection; the schema is dropped before and after the tests:

```shell
./mvnw -pl engine -am package -P database,postgresql \
  -Ddatabase.url=jdbc:postgresql://localhost:5432/fasti -Ddatabase.username=fasti -Ddatabase.password=fasti \
  -Dtest='dev/fasti/**/*Test' -Dsurefire.failIfNoSpecifiedTests=false
```

Leave out `-Dtest` to run the whole engine suite (several hours). The database must be set up as
Camunda 7 asks for it, and as `databases.yml` does it:

| Database | Profile | Setup |
|---|---|---|
| PostgreSQL | `postgresql` | none |
| MariaDB, MySQL | `mysql` | `--transaction-isolation=READ-COMMITTED`; URL with `?sendFractionalSeconds=false` |
| SQL Server | `sqlserver` | `ALLOW_SNAPSHOT_ISOLATION ON` and `READ_COMMITTED_SNAPSHOT ON` on the database |
| Oracle | `oracle` | none (tested with Oracle Free 23) |
| Db2 | `db2` | `db2set DB2_EVALUNCOMMITTED=ON DB2_SKIPINSERTED=ON DB2_SKIPDELETED=ON`, then restart the instance (see [install-docker.md](install-docker.md)) |

The databases tested with Fasti BPM, and their versions, are listed in the
[migration guide](migrate-from-camunda-7.md#limits). A database is tested in one environment
(a container), not in every hosted variant: IBM Db2 for z/OS or Amazon Aurora are other
technologies than Db2 for Linux or PostgreSQL. To check one of them, run the suite against it as
shown above.

## Web UI: unit and end-to-end tests

In `webapps/frontend-next` (Node as in `webapps/pom.xml`, `version.nodejs.frontend.next`):

```shell
npm ci
npm run lint && npm run typecheck && npm run typecheck:e2e
npm test
```

The end-to-end suite runs against a running distribution. CI starts the container image with
the administrator `demo` and absence and audit trail on:

```shell
./mvnw -pl distro/docker -am package -DskipTests
docker build -t fasti-bpm:ci distro/docker/target/docker
docker run -d -p 8080:8080 -e FASTI_ADMIN_USER=demo -e FASTI_ADMIN_PASSWORD=demo \
  -e FASTI_ABSENCE_ENABLED=true -e FASTI_AUDIT_ENABLED=true fasti-bpm:ci --webapps --rest --example
E2E_BASE_URL=http://localhost:8080/fasti/ E2E_USER=demo E2E_PASSWORD=demo npm run e2e
```

Single sign-on (`npm run e2e:sso`) needs an OpenID Connect provider: the steps "Start Keycloak
and the image with single sign-on" and "Run the single sign-on tests" of `build.yml` show the
Keycloak realm, the configuration of the image and the `E2E_OIDC_*` variables; the
[README of the web UI](../webapps/frontend-next/README.md#single-sign-on-sso) lists them all.

## Writing tests

* New tests of Fasti features go into the `dev.fasti.*` packages of their module, so that
  `databases.yml` runs them on every database.
* Engine tests that need a process engine use the JUnit 4 rules of the engine:
  `ProcessEngineBootstrapRule` (custom configuration, for example a plugin) chained with
  `ProvidedProcessEngineRule` and `ProcessEngineTestRule`, which reuse the engine across tests
  and check that each test leaves no data behind:
  ```java
  @ClassRule
  public static ProcessEngineBootstrapRule bootstrapRule = new ProcessEngineBootstrapRule(
      configuration -> configuration.getProcessEnginePlugins().add(new AbsenceSubstitutionPlugin()));
  protected ProvidedProcessEngineRule engineRule = new ProvidedProcessEngineRule(bootstrapRule);
  protected ProcessEngineTestRule testRule = new ProcessEngineTestRule(engineRule);

  @Rule
  public RuleChain ruleChain = RuleChain.outerRule(engineRule).around(testRule);
  ```
* A test that builds an engine of its own closes it, and gives its in-memory H2 database a name
  of its own without `DB_CLOSE_DELAY=-1` (databases left open filled the memory of CI).
* Identity stores that compare user ids without regard to case (LDAP, a case-insensitive
  collation) can be imitated with H2: `jdbc:h2:mem:<name>;IGNORECASE=TRUE`.
* The Spring Boot starter uses JUnit 5; its `*IT.java` start a server and run in the profile
  `integration-test-spring-boot-starter` only.

## Limiting the number of engine tests

The engine runs its tests by package with the properties `test.includes` and `test.excludes`
(packages separated by `|`; excludes win over includes):

```shell
./mvnw -pl engine -am verify -Dtest.includes=bpmn
./mvnw -pl engine -am verify "-Dtest.includes=bpmn|cmmn" -Dtest.excludes=bpmn.async
```

The profiles `testBpmn`, `testCmmn`, `testBpmnCmmn`, `testExceptBpmn`, `testExceptCmmn` and
`testExceptBpmnCmmn` hold predefined selections.

## Upstream integration suites (`qa/`)

The folders `qa/*-runtime` prepare a Tomcat or WildFly for the in-container tests of
`qa/integration-tests-engine` (Arquillian) and `qa/integration-tests-webapps`. After an install
build, compose a runtime, a suite and a database profile in `qa/`, for example:

```shell
./mvnw clean install -f qa/pom.xml -Pengine-integration,tomcat,h2
./mvnw verify -f qa/test-db-rolling-update/pom.xml -Prolling-update,h2
```
