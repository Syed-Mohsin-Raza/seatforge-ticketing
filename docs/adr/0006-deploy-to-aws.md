# ADR-0006: Deploy SeatForge to AWS ECS Fargate with RDS and ElastiCache

- **Status:** Proposed
- **Date:** 2026-11-04

## Context

SeatForge runs locally via `docker-compose.yml`: Postgres, Redis, LocalStack
(SNS/SQS), hold-svc, and the other Java and Go services, started manually.
The architecture is proven end-to-end in a browser. The next milestone is a
real deployment so the project is portfolio-visible and the cross-service
boundary from ADR-0001 is demonstrated over a real network, not `localhost`.

Constraints:

- The deploy must keep hold-svc and payment-svc as separate network peers.
  Collapsing them into one container would defeat ADR-0001.
- The AWS account is on the credit-based Free plan: up to $200 in credits
  ($100 at sign-up and up to $100 more for completing activities). The plan
  ends after 6 months or when the credits run out, whichever comes first, and
  the account closes unless it is upgraded to the Paid plan. Credits expire
  12 months after account creation. Every service in this ADR consumes
  credits at its on-demand price; the old 12-month, 750-hour free tier does
  not apply. Cost matters.
- The operator is in Pakistan. Region latency matters.
- gRPC between services must work. Some AWS compute options do not support it.
- The JWT secret and DB password must not sit in plaintext task definitions
  (ADR-0005 already committed to Secrets Manager for the JWT).
- Users send passwords and JWTs (ADR-0005), so traffic from the browser must
  use HTTPS.

## Decision

### Compute: ECS Fargate

Use **Amazon ECS with Fargate** for all four long-running services
(`booking-api`, `hold-svc`, `payment-svc`, `notification-svc`) and the
frontend. Fargate runs containers on AWS-managed compute, so there are no
EC2 instances to patch or scale.

Rejected:

- **Lambda** — cannot host persistent gRPC servers or long-running SQS
  consumers. `hold-svc` and `notification-svc` are wrong shapes for Lambda.
- **EC2** — cheaper per hour but adds OS management, patching, and scaling
  work that is not the point of this milestone.
- **EKS** — Kubernetes is overkill for five services and adds control-plane
  cost (~$73/month).

### Database: RDS PostgreSQL `db.t4g.micro`

Use a single **RDS PostgreSQL** instance, shared by `booking-api`,
`hold-svc`, and `payment-svc` (per ADR-0001's "shared PostgreSQL" decision).
`db.t4g.micro` is the smallest Graviton instance and is eligible to use Free
Tier credits (~$15/month, estimate). The instance is **not publicly
accessible**.

Connection budget. `db.t4g.micro` has 1 GiB of RAM, and RDS derives the
default `max_connections` from instance memory (roughly 100 on this size;
confirm the actual value after provisioning). Keep the default instead of
raising it, and size the pools to fit:

| Service | Pool size |
|---|---|
| hold-svc | 20 |
| booking-api | 10 |
| payment-svc | 10 |

This totals 40 connections and leaves headroom, including for ECS rolling
deployments, where old and new tasks run at the same time and the pools
briefly double. The hold-svc value is lower than the 100 used in the local
tests (ADR-0002). That test measured lower throughput at a pool of 20 (354
req/s) than at 100 (496 req/s). This is accepted for a demo and should be
revisited with a load test against the deployed stack. PgBouncer is deferred
until more than one instance of any service runs (ADR-0002 follow-up).

Rejected:

- **Aurora Serverless v2** — it can now scale to 0 ACU and pause when idle,
  but always-on services with open connection pools are likely to keep it
  awake, resuming from a pause adds latency to the first request, and the
  0.5 ACU baseline (~$43/month) costs more than RDS micro. Not worth it for
  a portfolio demo.
- **Separate databases per service** — ADR-0001 explicitly chose a shared
  database to preserve the single-transaction correctness guarantee.

### Cache: in-process memory (ElastiCache rejected)

ElastiCache is a paid managed cache. Under the new AWS account model, its
hourly cost consumes the $200 service credit, which expires after 6 months
or when exhausted, whichever comes first. For a portfolio demo shown to
recruiters over 2–3 months, spending credit on a cache that provides no
visible value is the wrong tradeoff.

The only cache in the application is the event seat summary
(`SeatAvailabilityCache`). It stores small JSON objects per event, and the
demo workload does not create read pressure that justifies a distributed
cache. Replace it with an in-process `ConcurrentHashMap` with TTL
expiration. If memory pressure ever appears, bypass the cache entirely and
query PostgreSQL directly; the summary query is cheap at demo scale.

Redis remains in `docker-compose.yml` for local development. The
architecture still demonstrates that a cache can be introduced when
warranted; the deploy simply declines to pay for one that isn't.

### Networking: public subnets, no NAT Gateway

Place ECS tasks and RDS in **public subnets** with security groups that
restrict ingress:

- ALB security group: `0.0.0.0/0` on 80/443.
- ECS task security groups: ingress only from the ALB security group, and
  from each other on the gRPC ports (9090, 9091).
- RDS security group: ingress only from the ECS task security groups on 5432.

ECS tasks get public IPs so they can pull images from ECR and reach AWS
services through the Internet Gateway. This avoids the ~$30/month NAT
Gateway cost, but public IPv4 addresses are billed too (about $3.65/month
each, so ~$18/month for five tasks). It is **demo-grade, not
production-grade**: tasks are protected only by security groups. A
production deploy would use private subnets plus NAT.

Rejected:

- **Private subnets + NAT Gateway** — correct for production, but adds
  ~$60/month for two AZs. Not justified for a portfolio demo.
- **Private subnets + VPC endpoints** — each interface endpoint costs about
  $7.30/month per AZ. ECR (two endpoints), Secrets Manager, SNS, SQS, and
  CloudWatch Logs would cost roughly $44/month, more than the IPv4 charges
  they would replace.

### Service discovery: AWS Cloud Map (DNS)

Fargate task IPs change on every deploy, so services must not use static
addresses. Register each service with **ECS service discovery (AWS Cloud
Map, DNS-based)** under a private namespace, for example
`hold-svc.seatforge.local:9090`. `HoldServiceClient` and the payment client
use these names. Each service runs a single task, so DNS resolution is
sufficient.

Revisit **ECS Service Connect** when running multiple tasks per service. It
adds health-aware load balancing and faster failover for gRPC, but runs a
sidecar in every task (about 0.25 vCPU and 64 MiB each, an estimated
$7/month per task) that is not justified for a single task.

### HTTPS: custom domain and ACM certificate

Register a domain (~$10/year) and request a free **ACM certificate**,
validated through DNS. Attach it to the ALB's 443 listener and redirect port
80 to 443. DNS can be hosted at the registrar or any provider; Route 53 is
optional (a hosted zone costs $0.50/month).

Rejected:

- **HTTP only** — passwords and JWTs would travel in plaintext.
- **Self-signed certificate** — browsers show a security warning, which is a
  worse demo than a real certificate.
- **CloudFront default domain** — gives HTTPS without a custom domain, but
  the connection from CloudFront to the ALB would be plain HTTP.

### Secrets: AWS Secrets Manager

Store the following in **Secrets Manager**, injected into ECS task
definitions as environment variables via the `secrets` field:

- `SEATFORGE_JWT_SECRET` (per ADR-0005)
- `SPRING_DATASOURCE_PASSWORD`
- `DATABASE_URL` (for hold-svc, includes the password)

Cost: $0.40/secret/month. Three secrets = ~$1.20/month.

### Messaging: SNS and SQS provisioned in AWS

The `seatforge-bookings` SNS topic, the `seatforge-notifications` queue, and
its DLQ (ADR-0004) are provisioned in AWS by the same infrastructure code,
mirroring `infra/localstack/init-aws.sh`, including the redrive policy of 3
receives.

### Provisioning and delivery

- **Infrastructure as code:** HashiCorp Terraform, in `infra/terraform/`.
  Terraform is chosen over AWS CDK for this portfolio project because it
  demonstrates the most widely adopted IaC tool and produces a reviewable
  `terraform plan` before every apply.
- **Container registry:** Amazon ECR.
- **CI/CD:** a GitHub Actions workflow that runs `terraform plan` on pull
  requests and `terraform apply` on merge to `main`, after building and
  pushing images to ECR.

### Region: `me-central-1` (UAE)

Deploy to **UAE (`me-central-1`)**. Approximate median latency from Pakistan
is ~37–39ms, versus ~89ms for Mumbai and ~250ms for `us-east-1`.

This requires changing `seatforge.aws.region` in `application.yml` from
`us-east-1` to `me-central-1`. LocalStack remains on `us-east-1` locally;
that is a mock and does not need to match the deploy region.

Before provisioning, confirm in the console that `db.t4g.micro`,
`cache.t3.micro`, Fargate, SNS, and SQS are available in this region.
Middle East regions are typically more expensive than `us-east-1`, so all
cost figures in this ADR are likely lower bounds.

### Scope: all five services

Deploy all five: `booking-api`, `hold-svc`, `payment-svc`,
`notification-svc`, `frontend`. A partial deploy (booking-api + frontend
only) would leave `holdSeat` and `confirmBooking` broken, because they
depend on hold-svc and payment-svc respectively.

### Cost control

Running everything 24/7 will probably exhaust the credits well before the
6-month window ends. Create an **AWS Budgets** alert on the credit balance
and apply these levers in order as needed:

1. Scale ECS services to zero tasks when the demo is not in use.
2. Stop the RDS instance while idle (RDS restarts a stopped instance
   automatically after 7 days).
3. Drop ElastiCache and query the database directly.
4. Use ARM (Graviton) Fargate tasks where the images support it.

## Consequences

### Positive

- The cross-service boundary from ADR-0001 is real: hold-svc and
  payment-svc are separate Fargate tasks reachable over the VPC.
- Each service scales independently.
- CloudWatch log groups per service give operational visibility.
- A public HTTPS URL exists. The project is demoable without
  `docker-compose`.
- Secrets are encrypted at rest, not visible in task definitions.
- The whole stack is defined as code and can be recreated or destroyed.

### Negative

- **Cost:** an estimate of the fixed items, before regional uplift, is RDS
  ~$15, ElastiCache ~$12, ALB ~$16, public IPv4 ~$18, and Secrets Manager
  ~$1, about $62/month. Fargate compute for five always-on tasks adds an
  estimated $45–65/month depending on task sizes (Java services need about
  1 GiB). Total: roughly $100–125/month. At that rate $200 in credits lasts
  about two months, not six. These are estimates; confirm them with the AWS
  Pricing Calculator before building.
- **Credit and plan limits:** the Free plan closes the account after 6
  months unless it is upgraded, and some services are restricted on the Free
  plan. Check that ALB and ElastiCache are available on it.
- **No mTLS between services** (ADR-0001 follow-up). gRPC is plaintext on
  the VPC. Acceptable for a demo; not for production.
- **Small connection pools.** hold-svc runs with a pool of 20, which lowers
  throughput compared with the local tests.
- **No PgBouncer.** Pools must be re-planned before scaling out.
- **Public subnets for ECS tasks.** Demo-grade, not production-grade.
- **DNS-based discovery.** No health-aware client-side load balancing or
  fast failover; acceptable at one task per service.
- **No autoscaling tuning.** Each service runs at minimum capacity.
- **Java cold starts** (~30s for booking-api/payment-svc) are not optimized.
  ECS health check grace periods must allow for them.
- **A domain is required** (~$10/year) for HTTPS.

### Neutral

- `notification-svc` consumes SQS; it has no ALB and no public endpoint.
- Frontend and backend share one ALB with path-based routing (`/api/*` →
  booking-api, everything else → frontend).

## Alternatives considered

- **App Runner** — does not support HTTP/2, which gRPC requires.
  Rejected.
- **Lambda** — see Compute. Rejected.
- **Single container** — defeats ADR-0001's cross-language demonstration.
  Rejected.
- **`us-east-1`** — cheapest and most-documented, but ~250ms from Pakistan.
  Rejected in favor of `me-central-1`.

## Follow-up work

- Run the AWS Pricing Calculator for `me-central-1` and update the cost
  figures in this ADR before building.
- Set up the AWS Budgets alert on the credit balance.
- Re-run the load test against the deployed stack and revisit the pool sizes
  (ADR-0002).
- PgBouncer in front of RDS, and ECS Service Connect, before running more
  than one instance of each service.
- mTLS between services (ADR-0001).
- Autoscaling policies tuned by a load test from a separate host.
- CloudWatch alarms: booking failure rate, gRPC error rate, hold latency p95,
  DLQ depth.
- Cost review after the first week: is ElastiCache worth it, or should the
  summary cache be dropped to save ~$12/month?
- Configure a remote Terraform backend (S3 + DynamoDB locking) before
  storing real secrets in state. Until then, state is local and excluded
  from git.

**Added 2026-12-16 (post-ADR):** the first deployment targets ap-south-1 (Mumbai) instead of me-central-1
and runs for about one month before being destroyed. ElastiCache is not used: booking-api runs with
seatforge.cache.type=memory (an in-process cache), which is correct for a single task because the cache is only a
read optimisation. The `aws` Spring profile reads every environment-specific value from environment variables,
loads the demo seed data, and the services use the task role through the default AWS credential chain.
