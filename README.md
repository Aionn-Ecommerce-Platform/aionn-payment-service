# Aionn Payment Service

Payment, settlement, and merchant payout microservice for the Aionn platform, built with Java 21 and Spring Boot 4.1.2. It owns saved payment methods, payment intents/transactions, refunds, transaction and settlement ledgers, merchant balances, merchant payouts, and COD (cash-on-delivery) reconciliation records. It does not own orders, products, or merchant profiles; those stay behind shared contract ports and integration events.

## Architecture

The service exposes REST APIs under `/api/v1/payments/**`, `/api/v1/admin/payouts/**`, and webhook endpoints on port `8085`, plus internal contract RPC endpoints under `/internal/rpc/payment/**`. State lives in PostgreSQL (`aionn_payment`) and a Kafka outbox topic; external providers are Stripe (cards, SetupIntents, Connect), VNPay, and Stripe Connect webhooks.

```mermaid
flowchart LR
    Client["Clients via gateway"] --> API["aionn-payment-service :8085"]
    Gateways["Stripe · VNPay webhooks"] --> API
    Other["Other services"] -->|"/internal/rpc/payment/**"| API

    API --> App["Application services / payment orchestrators"]

    App --> PG[("PostgreSQL · aionn_payment")]
    App --> Kafka["Kafka · aionn.payment.payment-events.v1"]
    App --> Stripe["Stripe API"]
    App --> Vnpay["VNPay"]
    App --> Catalog["aionn-catalog-service"]
    App --> Ordering["aionn-ordering-service"]
```

Service map:

- `aionn-payment-service` (`SERVER_PORT`, default `8085`): REST API for payments/methods/payouts/admin/webhooks plus internal contract RPC.
- PostgreSQL database `aionn_payment` (Flyway `V5.0`): payment_methods, payments, payment_refund_operations, transaction_ledgers, payment_preferences, merchant_balances, merchant_payouts, settlement_ledger, cod_reconciliations.
- Kafka topic `aionn.payment.payment-events.v1`: payment integration events published through the transactional outbox.
- Inbound contract ports exposed through internal RPC: `PaymentInitiatePort` (initiate payment for an order), `SavedPaymentMethodQueryPort` (saved cards for UCP checkout).
- Outbound contract calls: ordering (`OrderQueryPort`), catalog (`MerchantQueryPort`, `PlatformCommissionQueryPort`) for merchant/commission context.
- Consumed integration events: ordering (`OrderApproved`, `OrderCompleted` → settlement release), shipping (`ShipmentRegistered` → create COD reconciliation record), and `PaymentRefunded` for settlement balance adjustment.
- External providers: Stripe (`stripe-java`, cards / SetupIntent / Connect / webhooks), VNPay (redirect + IPN callbacks), Resilience4j retry/circuit breaker around provider clients; optional invoice base URL for invoice links.

## What it does

- **Payment lifecycle:** initiate payment for an order (Stripe or VNPay, idempotent request support), sync payment status with gateway, cancel uncompleted payment, refund eligible payments, list/get payments by user/order/admin. Payment statuses: `INITIATED`, `PROCESSING`, `PAID`, `FAILED`, `REFUNDED`.
- **Payment methods:** list saved methods, get/update preferred payment option, verify method, create/complete Stripe card SetupIntent, remove method. Stripe SetupIntents collect card details without handling raw card data on the server.
- **Webhooks and callbacks:** generic gateway webhook (`POST /api/v1/payments/webhooks/{gateway}`), Stripe Connect `account.updated` webhook, and VNPay return + IPN callbacks with response-code handling.
- **Settlement and ledger:** append-only transaction/settlement ledgers track order-approved/completed/refund balance changes; a nightly reconciliation compares merchant balance buckets against settlement ledger and logs mismatches.
- **Merchant payouts:** merchant balance, request payout, cancel pending payout, list payouts; admin list/count/complete/fail payouts (fail refunds balance). The optional auto-payout worker debits the merchant's available balance and creates a `PENDING` payout using previously completed bank details; it does **not** send the bank transfer itself — an operator must arrange the bank transfer and mark the payout completed.
- **COD reconciliation:** when a shipment is registered, a pending COD record is created; admins list/count and record carrier remittance (`REMITTED`).
- **Stripe Connect:** merchant onboarding link generation and account capability sync from Connect webhook updates.
- **Payment timeout:** pending payments older than the configured timeout are expired and marked failed, emitting `PaymentFailed`.
- **Admin analytics:** payment and payout analytics for `SYSTEM_ADMIN`/`CS_ADMIN`.

## API surface

All REST API responses use the shared `ApiResponse<T>` envelope. Exceptions: gateway webhook endpoints return an empty body (or `400` on failure), the VNPay return endpoint responds with a `302` redirect to the frontend, and the VNPay IPN endpoint returns `VnpayIpnResponse` directly rather than `ApiResponse`. Protected endpoints require a valid `Authorization: Bearer <access token>`; admin/merchant endpoints enforce role authorities. Webhook/callback endpoints are public but verified by provider signatures/secrets.

| Route group | Purpose |
| --- | --- |
| `/api/v1/payments` | Initiate, sync, cancel, refund, admin list, get payment, payments by order (owner/merchant/admin scoped). |
| `/api/v1/payments/methods` | Saved methods list/remove/verify, preference get/update, Stripe SetupIntent create/complete (authenticated). |
| `/api/v1/payments/merchant` | Merchant balance, payouts list/request/cancel (`MERCHANT`). |
| `/api/v1/payments/stripe-connect` | Stripe Connect onboarding link (`MERCHANT`). |
| `/api/v1/payments/webhooks/{gateway}` | Gateway webhook endpoint. |
| `/api/v1/payments/webhooks/stripe-connect` | Stripe Connect `account.updated` webhook. |
| `/api/v1/payments/vnpay/return`, `/api/v1/payments/vnpay/ipn` | VNPay browser return and IPN callbacks. |
| `/api/v1/payments/admin/cod-reconciliations` | COD reconciliation list/count/record remittance (`SYSTEM_ADMIN`). |
| `/api/v1/payments/admin/analytics` | Payment/payout analytics (`SYSTEM_ADMIN` or `CS_ADMIN`). |
| `/api/v1/admin/payouts` | Payout list/count (`SYSTEM_ADMIN` or `CS_ADMIN`); mark payout complete or failed requires `SYSTEM_ADMIN`. |
| `/internal/rpc/payment/**` | Internal contract RPC for ordering/other services; blocked from outside by the gateway. |

## Data and messaging

Flyway `V5.0__init_payment_schema.sql` creates `payment_methods`, `payments`, `payment_refund_operations`, `transaction_ledgers`, `payment_preferences`, `merchant_balances`, `merchant_payouts`, `settlement_ledger`, and `cod_reconciliations`.

Integration events published to Kafka through the outbox: `PaymentCapturedIntegrationEvent` (emitted after a successful capture flow, consumed by ordering), `PaymentFailedIntegrationEvent`, and `PaymentRefundedIntegrationEvent`. Consumed events: `OrderApprovedIntegrationEvent`, `OrderCompletedIntegrationEvent`, `PaymentRefundedIntegrationEvent` (settlement), and `ShipmentRegisteredIntegrationEvent` (COD reconciliation).

### Stripe Connect settlement rollout (V5.2)

Payments now persist their Stripe Connect destination account (`payments.connected_account_id`) before the PaymentIntent is authorized, so capture webhooks and settlement cannot race initiation and classify a destination charge as an internal `SALE`.

Payments captured before V5.2 have `connected_account_id = NULL`. `SettlementService` classifies such legacy Stripe payments by reading `transfer_data.destination` from the PaymentIntent at approval time; if Stripe cannot be reached the settlement event fails and is retried instead of crediting the internal balance. For rollout safety, drain pending `OrderApproved` events and/or backfill `payments.connected_account_id` from each legacy PaymentIntent's `transfer_data.destination` before enabling settlement for legacy payments. Correcting any duplicate internal `SALE` credits already recorded is a separate remediation task.

## Background jobs

Scheduled jobs use ShedLock so only one instance runs each task:

| Job | Schedule | Purpose |
| --- | --- | --- |
| Payment timeout | Fixed delay, default `60000ms`, timeout `15min`, batch `100` | Expire pending payments past the timeout and mark them failed. Controlled by `PAYMENT_TIMEOUT_ENABLED`. |
| Auto payout | Cron default `0 0 2 * * *`, batch `50` | Debit eligible merchant balances and create `PENDING` payouts using previously completed bank details; does not transfer funds (an operator completes payouts after the bank transfer). Disabled by default (`PAYMENT_AUTO_PAYOUT_ENABLED=false`). |
| Settlement reconciliation | Cron `0 11 4 * * *` (04:11 daily) | Reconcile merchant balance buckets against settlement ledger entries and log mismatches. |

## Configuration

Secrets are supplied through environment variables (local `envs/payment.env`; Kubernetes `aionn-runtime` plus `aionn-db-payment`). Never commit real values.

| Variable | Default | Purpose |
| --- | --- | --- |
| `SERVER_PORT` | `8085` | HTTP port. |
| `POSTGRES_HOST`, `POSTGRES_LOCAL_PORT`, `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | `localhost`, `5432`, `aionn_payment`, `postgres`, `postgres` | Payment database connection. |
| `DB_POOL_MAX_SIZE`, `DB_POOL_MIN_IDLE` | `10`, `2` | Hikari pool bounds. |
| `REDIS_HOST`, `REDIS_LOCAL_PORT`, `REDIS_PASSWORD` | `localhost`, `6379`, empty | Standard platform Redis connection. |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | unset | Kafka bootstrap servers; enables outbox publishing when set. |
| `EUREKA_CLIENT_ENABLED`, `EUREKA_URL` | `true`, `http://localhost:8761/eureka/` | Eureka discovery in local Compose; Kubernetes disables it and uses Service DNS. |
| `STRIPE_ENABLED`, `STRIPE_API_KEY`, `STRIPE_WEBHOOK_SECRET` | `true`, required, required | Stripe provider credentials and webhook verification. |
| `VNPAY_ENABLED`, `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`, `VNPAY_RETURN_URL` | `true`, required, required, required | VNPay credentials and callback URL. |
| `VNPAY_PAY_URL`, `VNPAY_API_URL`, `VNPAY_FRONTEND_RETURN_URL` | VNPay sandbox URLs, `http://localhost:3000/payments/return` | VNPay endpoints. |
| `VNPAY_VERSION`, `VNPAY_COMMAND`, `VNPAY_CURR_CODE`, `VNPAY_LOCALE`, `VNPAY_EXPIRE_MINUTES` | `2.1.0`, `pay`, `VND`, `vn`, `15` | VNPay request parameters. |
| `PAYMENT_DEFAULTS_CURRENCY`, `PAYMENT_INVOICE_BASE_URL`, `PAYMENT_INVOICE_PROVIDER` | `VND`, `http://localhost:8080/invoices/`, `local` | Defaults and invoice settings. With the `prod` profile, `payment.invoice.provider=local` is rejected at startup; no remote invoice provider implementation exists in this service yet, so the startup guard must be satisfied before a production deployment. |
| `PAYMENT_TIMEOUT_ENABLED`, `..._MINUTES`, `..._DELAY_MS`, `..._BATCH` | `true`, `15`, `60000`, `100` | Payment timeout policy. |
| `PAYMENT_AUTO_PAYOUT_ENABLED`, `..._CRON`, `..._THRESHOLD`, `..._RESERVE_PERCENT`, `..._RESERVE_AMOUNT`, `..._CURRENCY`, `..._BATCH` | `false`, `0 0 2 * * *`, `100000`, `10`, `0`, `VND`, `50` | Auto-payout policy. |
| `PAYMENT_ANALYTICS_ZONE`, `..._DEFAULT_RANGE_DAYS`, `..._MAX_RANGE_DAYS` | `UTC`, `30`, `366` | Admin analytics limits. |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`, `OTEL_TRACES_SAMPLER_PROBABILITY` | `http://localhost:4318/v1/traces`, `1.0` | OpenTelemetry trace export. |

## Development

Requires Java 21 and a working Docker-compatible container runtime (`ServiceContextSmokeTest` starts PostgreSQL and Redis with Testcontainers). Tests use JUnit 5, Spring slices, and Testcontainers for the full Spring context smoke test. The build resolves `com.aionn.platform:shared-*` artifacts from GitHub Packages or `mavenLocal`; set `GITHUB_ACTOR` and `GITHUB_TOKEN` (or Gradle properties `gpr.user`/`gpr.key`) before building a clean checkout, or install the shared artifacts to `mavenLocal`.

```bash
chmod +x ./gradlew
./gradlew test
./gradlew bootRun
./gradlew bootJar
```

Build and run the container image (the Dockerfile copies the already-built boot jar). The example joins the workspace Compose network `aionn_default` (project name `aionn`) so `postgres-payment`, `redis`, `kafka`, and other service names resolve; start the Compose dependencies first and set the placeholder values locally. It is a Stripe-only example (`VNPAY_ENABLED=false`); enable VNPay with `VNPAY_ENABLED=true` plus `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`, and `VNPAY_RETURN_URL`:

```bash
chmod +x ./gradlew
export POSTGRES_PASSWORD='change-me'
export REDIS_PASSWORD='redis'
export STRIPE_API_KEY='sk_test_change_me'
export STRIPE_WEBHOOK_SECRET='whsec_change_me'
./gradlew bootJar
docker build -t aionn-payment-service .
docker run --rm -p 8085:8085 --network aionn_default \
  -e POSTGRES_HOST=postgres-payment \
  -e POSTGRES_USER=aionn_payment_app \
  -e POSTGRES_PASSWORD="$POSTGRES_PASSWORD" \
  -e REDIS_HOST=redis \
  -e REDIS_PASSWORD="$REDIS_PASSWORD" \
  -e EUREKA_URL=http://aionn-discovery:8761/eureka/ \
  -e SPRING_KAFKA_BOOTSTRAP_SERVERS=kafka:9092 \
  -e STRIPE_API_KEY="$STRIPE_API_KEY" \
  -e STRIPE_WEBHOOK_SECRET="$STRIPE_WEBHOOK_SECRET" \
  -e VNPAY_ENABLED=false \
  aionn-payment-service
```

In the workspace Docker Compose stack, start it with `infra/scripts/start-local.ps1`; the service connects to `postgres-payment`, Redis, Eureka, and Kafka, and reads optional provider overrides from `envs/payment.env`. Local demo saved-card test methods (`pm_local_visa`, `pm_local_3ds`) can be seeded with `infra/scripts/seed-demo.ps1`. In Kubernetes, `aionn-infra` runs `aionn-payment-service` as one Deployment with startup/readiness/liveness probes on `/actuator/health*`.
