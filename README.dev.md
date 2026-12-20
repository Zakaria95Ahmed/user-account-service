# NovaBank User-Account Service — Local Dev Notes

## Runtime Requirements
- **Java 21 (LTS)**
- **Apache Maven 3.9.x** (this repository uses installed `mvn`, not `mvnw`)
- **Docker** (for Testcontainers and local Postgres/Kafka/Redis)

## Dev / Test Seeded Accounts
Liquibase changeset `2025-01-003-seed-dev-test-users-and-accounts` runs **only** when
`LIQUIBASE_CONTEXTS` is set to `dev` or `test` (the default is `prod`, which skips it).

| Email | Role | Account Number | Balance | Dev Password |
| :--- | :--- | :--- | :--- | :--- |
| `alice@novabank.local` | `CUSTOMER` | `0010000001` | `1000.0000 USD` | `password` |
| `bob@novabank.local` | `CUSTOMER` | `0010000002` | `500.0000 USD` | `password` |

> **Never** enable `LIQUIBASE_CONTEXTS=dev` or `test` in production.

## Regenerating a BCrypt Hash Locally
To generate a fresh BCrypt hash using this service's exact Spring Security `BCryptPasswordEncoder`:

### PowerShell (Windows)
```powershell
mvn -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
'System.out.println(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("YourDevPassword123!")); /exit' | jshell --class-path (Get-Content target/cp.txt) -
```

### Bash (Linux / macOS)
```powershell
mvn -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
echo 'System.out.println(new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("YourDevPassword123!")); /exit' | jshell --class-path "$(cat target/cp.txt)" -
```


---

## عدد الاختبارات المتوقعة في `mvn clean verify`

إجمالي الاختبارات المتوقع تشغيلها ونجاحها: **17 اختبار** موزعة على 5 كلاسات:
* `UseraccountserviceApplicationTests` — **1**
* `LiquibaseProdContextTests` — **2**
* `LiquibaseTestContextTests` — **2**
* `BootstrapAdminConcurrencyTests` — **1**
* `Phase0aWebAndSecurityTests` — **11**

## أمر التحقق
```powershell
$env:TESTCONTAINERS_RYUK_CONTAINER_IMAGE="testcontainers/ryuk:0.13.0"
mvn clean verify 
```
```