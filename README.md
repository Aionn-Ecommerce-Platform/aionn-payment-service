# aionn-payment-service

Payment domain service for Aionn microservices. Scaffolded from the migration plan (../AIONN-MICROSERVICES-MIGRATION-PLAN.md); parity source is ionn-modulith-backend/modules/payment.

## Trạng thái
- Skeleton Spring Boot 4.1.2 / Java 21 + CI/ruleset; domain/application/adapter/persistence sẽ được port từ modulith ở Phase 2.

## Chạy local
`ash
./gradlew test
./gradlew bootRun
`

## CI
- \uild-test\: \./gradlew clean test bootJar\
- \docker-build\: \docker build\ (verify only, không push)
- Không có CD/deploy.