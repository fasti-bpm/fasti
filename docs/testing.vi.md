[English](testing.md) | Tiếng Việt

# Kiểm thử Fasti BPM

* [CI chạy những gì](#ci-chạy-những-gì)
* [Chạy test trên máy](#chạy-test-trên-máy)
* [Test engine trên cơ sở dữ liệu thật](#test-engine-trên-cơ-sở-dữ-liệu-thật)
* [Giao diện web: unit test và end-to-end](#giao-diện-web-unit-test-và-end-to-end)
* [Viết test](#viết-test)
* [Giới hạn số test của engine](#giới-hạn-số-test-của-engine)

## CI chạy những gì

| Workflow | Khi nào | Nội dung |
|---|---|---|
| `build.yml` → Java 17, Java 21 | mỗi pull request và mỗi lần push lên `main` | `./mvnw verify` toàn bộ (mọi unit test của engine, REST API, ứng dụng web, starter, Run); trên Java 21 còn kiểm [license book](../distro/license-book/check-license-book.py) với các jar của Run và bản Tomcat |
| `build.yml` → Quarkus extension tests | như trên | extension Quarkus với profile `quarkus-tests` |
| `build.yml` → Spring Boot starter integration tests | như trên | các `*IT.java` của starter (đăng nhập và đăng xuất OIDC, REST và ứng dụng web trong server thật), profile `integration-test-spring-boot-starter` |
| `build.yml` → Web UI | như trên | lint, kiểm tra kiểu và unit test của `webapps/frontend-next` |
| `build.yml` → End-to-end tests | như trên | image container dựng từ thay đổi, bộ Playwright `e2e/specs`, rồi đăng nhập một lần (`e2e/sso`) với Keycloak dùng realm `e2e/sso/keycloak-realm.json` |
| `databases.yml` | mỗi pull request và push: PostgreSQL 17, MariaDB 11.4; hằng tuần và khi gọi tay: SQL Server 2022, Oracle Free 23, Db2 12.1 | test của các package Fasti trong engine (`dev/fasti/**`: audit trail, vắng mặt, workload, phân tích, bốn mắt, định danh), vốn có SQL viết tay |
| `codeql.yml` | pull request, `main`, hằng tuần | CodeQL cho Java và JavaScript/TypeScript |
| `image-scan.yml` | hằng tuần, và với image của mỗi bản phát hành | Trivy trên các tag image còn hỗ trợ; kết quả vào code scanning |
| `kubernetes.yml` | khi Helm chart và manifest thay đổi | `helm lint`, `helm template` với mọi giá trị, các trường hợp bị từ chối và image ghim digest (`distro/kubernetes/validate.sh`) |

Các bộ test gốc của Camunda 7.24 trong `qa/` (test tích hợp trong Tomcat và WildFly bằng
Arquillian, test nâng cấp cơ sở dữ liệu) vẫn giữ và chạy được như mô tả bên dưới; CI không chạy
chúng.

## Chạy test trên máy

Bản build cần Java 21 (Java 17 cũng được) và chạy bằng Maven wrapper từ thư mục gốc. Build một
module cùng các module nó cần (`-am`):

```shell
# engine và test của nó
./mvnw -pl engine -am verify

# một lớp test (hoặc một mẫu) trong một module
./mvnw -pl engine-rest/engine-rest -am package -Dtest=AuditRestServiceTest -Dsurefire.failIfNoSpecifiedTests=false

# cả bản build, không có unit test của giao diện web, như CI
./mvnw verify -P '!frontend-next-tests'
```

Test REST API mặc định chạy với Jersey; profile RESTEasy (`-Presteasy`) cần thiết lập riêng. Test
tích hợp của starter:

```shell
./mvnw install -DskipTests -P '!frontend-next-tests' -am -pl spring-boot-starter/starter,spring-boot-starter/starter-rest,spring-boot-starter/starter-security,spring-boot-starter/starter-mcp,spring-boot-starter/starter-test,spring-boot-starter/starter-client/spring,spring-boot-starter/starter-client/spring-boot,spring-boot-starter/starter-webapp-core,spring-boot-starter/starter-webapp
./mvnw verify -P integration-test-spring-boot-starter -f spring-boot-starter/pom.xml \
  -pl '!starter-qa/integration-test-webapp,!starter-qa/integration-test-webapp/invoice-example,!starter-qa/integration-test-webapp/runtime'
```

## Test engine trên cơ sở dữ liệu thật

`database/pom.xml` có một profile cho mỗi cơ sở dữ liệu kèm driver. Chọn `database` và cơ sở dữ
liệu, rồi cho thông tin kết nối; schema bị xoá trước và sau khi chạy test:

```shell
./mvnw -pl engine -am package -P database,postgresql \
  -Ddatabase.url=jdbc:postgresql://localhost:5432/fasti -Ddatabase.username=fasti -Ddatabase.password=fasti \
  -Dtest='dev/fasti/**/*Test' -Dsurefire.failIfNoSpecifiedTests=false
```

Bỏ `-Dtest` để chạy toàn bộ test của engine (vài giờ). Cơ sở dữ liệu phải được thiết lập như
Camunda 7 yêu cầu, và như `databases.yml` làm:

| Cơ sở dữ liệu | Profile | Thiết lập |
|---|---|---|
| PostgreSQL | `postgresql` | không cần |
| MariaDB, MySQL | `mysql` | `--transaction-isolation=READ-COMMITTED`; URL có `?sendFractionalSeconds=false` |
| SQL Server | `sqlserver` | `ALLOW_SNAPSHOT_ISOLATION ON` và `READ_COMMITTED_SNAPSHOT ON` cho database |
| Oracle | `oracle` | không cần (đã kiểm với Oracle Free 23) |
| Db2 | `db2` | `db2set DB2_EVALUNCOMMITTED=ON DB2_SKIPINSERTED=ON DB2_SKIPDELETED=ON`, rồi khởi động lại instance (xem [install-docker.vi.md](install-docker.vi.md)) |

Các cơ sở dữ liệu đã kiểm với Fasti BPM và phiên bản của chúng có trong
[hướng dẫn chuyển đổi](migrate-from-camunda-7.vi.md). Mỗi cơ sở dữ liệu được kiểm trong một môi
trường (một container), không phải mọi biến thể được lưu trữ: IBM Db2 for z/OS hay Amazon Aurora
là công nghệ khác với Db2 for Linux hay PostgreSQL. Muốn kiểm một trong số đó, chạy bộ test với
nó như trên.

## Giao diện web: unit test và end-to-end

Trong `webapps/frontend-next` (Node theo `version.nodejs.frontend.next` trong `webapps/pom.xml`):

```shell
npm ci
npm run lint && npm run typecheck && npm run typecheck:e2e
npm test
```

Bộ end-to-end chạy với một bản phân phối đang chạy. CI khởi động image container với quản trị
viên `demo`, bật vắng mặt và audit trail:

```shell
./mvnw -pl distro/docker -am package -DskipTests
docker build -t fasti-bpm:ci distro/docker/target/docker
docker run -d -p 8080:8080 -e FASTI_ADMIN_USER=demo -e FASTI_ADMIN_PASSWORD=demo \
  -e FASTI_ABSENCE_ENABLED=true -e FASTI_AUDIT_ENABLED=true fasti-bpm:ci --webapps --rest --example
E2E_BASE_URL=http://localhost:8080/fasti/ E2E_USER=demo E2E_PASSWORD=demo npm run e2e
```

Đăng nhập một lần (`npm run e2e:sso`) cần một nhà cung cấp OpenID Connect: các bước "Start
Keycloak and the image with single sign-on" và "Run the single sign-on tests" của `build.yml` cho
thấy realm Keycloak, cấu hình image và các biến `E2E_OIDC_*`; [README của giao diện
web](../webapps/frontend-next/README.md#single-sign-on-sso) liệt kê đủ.

## Viết test

* Test mới cho tính năng Fasti đặt trong package `dev.fasti.*` của module, để `databases.yml`
  chạy chúng trên mọi cơ sở dữ liệu.
* Test engine cần process engine dùng các rule JUnit 4 của engine: `ProcessEngineBootstrapRule`
  (cấu hình riêng, ví dụ một plugin) nối với `ProvidedProcessEngineRule` và
  `ProcessEngineTestRule`, giúp dùng lại engine giữa các test và kiểm rằng mỗi test không để lại
  dữ liệu:
  ```java
  @ClassRule
  public static ProcessEngineBootstrapRule bootstrapRule = new ProcessEngineBootstrapRule(
      configuration -> configuration.getProcessEnginePlugins().add(new AbsenceSubstitutionPlugin()));
  protected ProvidedProcessEngineRule engineRule = new ProvidedProcessEngineRule(bootstrapRule);
  protected ProcessEngineTestRule testRule = new ProcessEngineTestRule(engineRule);

  @Rule
  public RuleChain ruleChain = RuleChain.outerRule(engineRule).around(testRule);
  ```
* Test tự dựng engine thì tự đóng nó, và đặt cho cơ sở dữ liệu H2 trong bộ nhớ một tên riêng, không
  dùng `DB_CLOSE_DELAY=-1` (các database bị bỏ ngỏ từng làm đầy bộ nhớ của CI).
* Kho định danh so sánh user id không phân biệt hoa thường (LDAP, collation không phân biệt hoa
  thường) có thể mô phỏng bằng H2: `jdbc:h2:mem:<tên>;IGNORECASE=TRUE`.
* Spring Boot starter dùng JUnit 5; các `*IT.java` khởi động server và chỉ chạy trong profile
  `integration-test-spring-boot-starter`.

## Giới hạn số test của engine

Engine chọn test theo package bằng thuộc tính `test.includes` và `test.excludes` (các package cách
nhau bằng `|`; excludes thắng includes):

```shell
./mvnw -pl engine -am verify -Dtest.includes=bpmn
./mvnw -pl engine -am verify "-Dtest.includes=bpmn|cmmn" -Dtest.excludes=bpmn.async
```

Các profile `testBpmn`, `testCmmn`, `testBpmnCmmn`, `testExceptBpmn`, `testExceptCmmn` và
`testExceptBpmnCmmn` có sẵn các lựa chọn định trước.

## Bộ test tích hợp gốc (`qa/`)

Các thư mục `qa/*-runtime` chuẩn bị Tomcat hoặc WildFly cho test trong container của
`qa/integration-tests-engine` (Arquillian) và `qa/integration-tests-webapps`. Sau một bản build
install, ghép một runtime, một bộ test và một profile cơ sở dữ liệu trong `qa/`, ví dụ:

```shell
./mvnw clean install -f qa/pom.xml -Pengine-integration,tomcat,h2
./mvnw verify -f qa/test-db-rolling-update/pom.xml -Prolling-update,h2
```
