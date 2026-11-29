# Kubernetes (Helm chart and local kind deployment)

`deployment/helm/commerceflow` is one application chart for the six services, each one
toggleable. PostgreSQL, Kafka, Redis and Keycloak are **external** to the chart.
`deployment/k8s-local/dependencies.yaml` provides development-only single instances of them for
a local kind cluster. They have no persistence and no high availability, and are not
production-grade.

## What the chart renders (per enabled service)

| Object | Notes |
|---|---|
| Deployment | Rolling update with `maxSurge 1`, `maxUnavailable 0`. Non-root uid 10001, read-only root filesystem, all capabilities dropped, `RuntimeDefault` seccomp, no privilege escalation, `/tmp` as a 64 Mi emptyDir. Requests 100m / 384Mi, limits 1 CPU / 512Mi. Prometheus scrape annotations |
| Service | ClusterIP. The gateway also exposes its management port (metrics), which is never routed publicly |
| ServiceAccount | `automountServiceAccountToken: false`. No Role or RoleBinding: no service calls the Kubernetes API (least privilege is none) |
| NetworkPolicy | (Rendered and applied; enforcement not verified, see the recorded run.) Default deny for ingress to every CommerceFlow pod. The gateway is open on its HTTP port. Each other service accepts only its declared callers (`order-service` from `api-gateway`; `product-service` from `order-service` and `api-gateway`). Metrics ports accept the monitoring namespace. Egress stays open, so services can reach the external dependencies |
| HorizontalPodAutoscaler | Optional (`hpa.enabled`), for the stateless HTTP services only (gateway, catalog). Kafka consumers are not autoscaled: partitions and the database pool bound them. Needs metrics-server |
| PodDisruptionBudget | Rendered only when replicas > 1 (`maxUnavailable: 1`). With one replica a PDB only blocks node drains |
| Ingress | Optional, off by default, with TLS from an existing secret |

Secrets are never created by the chart. Deployments reference `global.existingSecret` (database
and Redis passwords). `deployment/k8s-local/up.sh` creates a dev secret from the generated
`.env`, using a temporary file that is deleted at once.

## Probes and shutdown

| Probe | Path | Why |
|---|---|---|
| startup | liveness path, every 5 s, up to 150 s | First start includes JIT and Flyway. Liveness only begins once the app has started |
| liveness | `/actuator/health/liveness` (gateway: `/livez`) | Process health only. Spring's liveness group does not include the database, Kafka or Redis, so a dependency outage never restarts every pod |
| readiness | `/actuator/health/readiness` (gateway: `/readyz`) | Whether the pod should receive traffic now |

On termination, a `preStop` sleep of 5 s gives endpoint removal time to propagate. Then Spring's
graceful shutdown finishes in-flight requests. Kafka consumers leave their group on close, so
their partitions move at once (a crash, by contrast, waits for the 45 s session timeout, as
measured in the failure drills). `terminationGracePeriodSeconds` is 40.

## Migrations and rolling updates

Flyway runs at startup in every replica. Concurrent starts are safe: Flyway serializes on a
PostgreSQL advisory lock, so one replica migrates while the others wait, then validate. Schema
changes are additive (expand, then contract; see the `trace_parent` migrations). Event contracts
are versioned. That is what makes `maxUnavailable: 0` rolling updates safe: old and new pods of
adjacent versions run side by side for a while.

## Validation (no cluster needed)

```bash
deployment/helm/validate.sh
```

This runs `helm lint --strict` and renders the chart twice: with the defaults (25 objects) and with
every optional feature on (`ci/all-features-values.yaml`: HPA, PDB, ingress with TLS, trace export;
26 objects). Both renders are validated against the Kubernetes 1.31 schemas with kubeconform in
strict mode. Helm and kubeconform run as pinned containers. This proves the manifests are
well-formed, not that the services run on Kubernetes. The local deployment below does that.

## Local deployment (kind)

```bash
docker compose --profile demo stop     # the cluster needs the memory
deployment/k8s-local/up.sh             # kind cluster, dependencies, chart, demo
deployment/k8s-local/down.sh           # delete the cluster
```

`up.sh` downloads kind v0.33.0 into `.local/bin` and checks its checksum. It keeps its
kubeconfig in `target/k8s-local`, so `~/.kube/config` is never changed. It loads the locally
built images into the cluster, deploys the dependencies and the chart, port-forwards the gateway,
Keycloak and the admin APIs to the same local ports as Compose, and runs the same demo
(`scripts/demo/Demo.java`).

### Recorded run (2026-11-29, Windows 11, Docker Desktop with a WSL2 VM)

| Step | Result |
|---|---|
| kind v0.33.0 download | checksum verified, stored in `.local/bin` |
| Cluster with the default image (Kubernetes 1.37.0) | **failed**: the control plane never came up. From 1.35 on, the kubelet refuses cgroup v1 hosts by default, and this Docker Desktop VM runs cgroup v1 (kind warned about it) |
| Cluster with `kindest/node:v1.34.11` (pinned by digest in `up.sh`) | ready |
| Dependencies (PostgreSQL, Kafka with topic job, Redis, Keycloak) | rolled out; Keycloak about 4 minutes |
| `helm upgrade --install --wait` | deployed; all six service pods Running and ready, 0 restarts |
| Demo through port-forwards | real Keycloak tokens, product and stock fixtures, catalog through the gateway, order 202, then RESERVING, AUTHORIZING, COMMITTING_STOCK, CAPTURING, CONFIRMED; stock 5 to 4; ledger AUTHORIZED, CAPTURED; notification ORDER_CONFIRMED:SENT |
| NetworkPolicy enforcement | **BLOCKED on this machine.** The seven policies were created, but inventory-service could still reach product-service, which the policy forbids. kindnet enforces policies with nftables, and its rule sync failed on the WSL2 kernel (`netlink receive: operation not supported`). The policies are schema-valid and applied, but enforcement is **untested**. It needs a host or CNI whose nftables work (a Linux host, or Calico or Cilium) |
| metrics-server | not installed, so `kubectl top` and the HPA (off by default) are not exercised |

## Handoff notes (for a platform team or AIPlatformOps)

- Provide PostgreSQL with one database and role per service (the script in
  `deployment/compose/postgres/init` shows the grants), Kafka with the topics from
  `deployment/compose/kafka/create-topics.sh`, Redis, and an OIDC issuer with the realm in
  `deployment/keycloak`.
- Set `global.*` endpoints, `global.oidc.issuerUri` to the public issuer URL, and
  `global.existingSecret` to a secret managed by your secret store.
- Images: set `global.image.registry` and `global.image.tag` to immutable tags (Git SHA). Pin
  by digest at deploy time.
- Not provided: TLS between services, Kafka authentication (see SECURITY.md), backups, and
  multi-replica Kafka or PostgreSQL.
