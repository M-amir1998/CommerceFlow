# ADR 0010: Explicitly bounded resources and opt-in local profiles

- Status: accepted
- Date: 2026-11-29

## Context

The whole platform runs on one laptop (12 logical CPUs, 15.6 GiB RAM, Docker Desktop with a
7.6 GiB VM) next to an IDE and a browser. Six JVM services, PostgreSQL, Kafka, Keycloak and Redis
already use about 2.6 GiB, and the observability stack adds about 0.5 GiB. Defaults are generous:
Tomcat allows 200 threads and 8,192 connections, Hikari allows 10 connections, and the gateway's
upstream pool is elastic. Without bounds, overload shows up as swapping or OOM kills instead of
clear, local refusals.

## Decision

- **Every queue, pool and wait has a stated limit** (table in
  [resilience.md](../architecture/resilience.md)): Tomcat 50 threads, accept-count 50, 500
  connections; Hikari 5 connections with a 3 s wait; SQL statement, lock and idle timeouts; JDBC
  socket and connect timeouts; Kafka concurrency 1 and 50 records per poll; outbox batches of
  100; a fixed gateway pool of 200; bulkhead and circuit breaker on the catalog call; rate limits
  at the edge.
- **Containers have memory and CPU limits** (512 MiB and 1 CPU per service). The JVM sizes its
  heap from the limit (`MaxRAMPercentage=60`) and exits on OutOfMemoryError, so the orchestrator
  restarts it instead of leaving it half-alive.
- **Profiles are opt-in and additive:** infrastructure only, `core`, `demo`, the observability
  overlay, and the kind cluster (which requires Compose to be stopped). Benchmarks and failure
  drills never run by default.

## Consequences

- Overload produces refusals that are visible and counted: 503 from the bulkhead, 429 from the
  rate limit, a pool timeout. It does not produce collapse. The load studies show exactly that.
- The limits are laptop-sized. The load study measured that order-service at 1 CPU caps
  completion throughput. Raising capacity is a configuration change (CPU, replicas, pool sizes),
  not a code change, but every bound must be revisited together: a larger Tomcat in front of the
  same 5 connections only moves the queue.
- Some defaults had to be learned the hard way and are documented as findings: the rate
  limiter's Redis deadline (200 ms was too tight on a 1-CPU gateway), and the JDBC socket
  timeout (without it, a frozen database hung requests indefinitely).
