# ADR-0001 — Deployment Portability: Portable Containers, Kubernetes as Reference Only

**Status**: Accepted
**Date**: 2026-06-12

## Context

SolisCode WebUI is a framework adopted by organizations with very different operational
environments: Kubernetes clusters, plain VMs behind a hardware load balancer, single-node Docker
hosts, and air-gapped on-prem installations. Assumption A3 states the system must have no hard
dependency on Kubernetes or any cloud, and NFR O5 makes deployment portability normative.

Forces:

- Adopters in financial and operational/control domains frequently cannot mandate K8s; some run
  regulated, air-gapped infrastructure.
- The system's runtime needs are deliberately small: UI Servers need the Internal Bus and the
  database; Adapter Servers need the bus and their sources; clients need one load-balancer
  hostname ([11-deployment-and-operations](../system/11-deployment-and-operations.md)).
- Coupling to platform APIs (operators, CRDs, cloud SDKs) would make the smallest viable
  deployment heavier, compounding risk R6 (operational weight for small adopters).
- Rolling upgrades (O1) must be expressible as a platform-neutral contract, not a K8s feature.

## Decision

The system is delivered as **OCI container images plus deployment descriptors**; application code
uses **no platform-specific APIs**. Kubernetes is supported as a **reference deployment only**.

- Images per release: `webui-server`, `webui-adapter`, `webui-monolith`, `webui-web` (static
  client assets servable by any web server/CDN).
- Configuration is environment variables plus mounted config files (Spring config tree). No
  service-discovery dependency beyond DNS/LB hostnames.
- Reference deployments ship in `deploy/`: `compose/` (single node, dev/small), `k8s/` (Helm
  chart — reference, not requirement), `systemd/` (plain-VM units with LB notes).
- Operational contracts (readiness, draining via `BYE{DRAINING}`, health/metrics endpoints) are
  defined platform-neutrally in [11-deployment-and-operations](../system/11-deployment-and-operations.md);
  any orchestrator that can stop routing and stop a process can perform a rolling upgrade.

## Alternatives considered

- **Kubernetes-native delivery (operator, CRDs, K8s-only docs).** Rejected: excludes non-K8s
  adopters outright, violates A3/O5, and adds an operator codebase to maintain. The benefits
  (automated scaling/upgrades) are recoverable in the reference Helm chart without coupling.
- **Cloud-managed-service assumptions (managed Kafka/IdP/DB APIs baked in).** Rejected: breaks
  air-gapped and on-prem cases; all such dependencies stay behind SPIs (ADR-0003, ADR-0010,
  ADR-0011) and are reachable by hostname/credentials only.
- **Non-container distribution (fat jars + scripts only).** Rejected as the primary deliverable:
  images are the portable common denominator and what every target platform consumes; the
  monolith jar still exists implicitly for local dev, but the supported artifact is the image.

## Consequences

**Positive**: any container runtime is a valid target; the smallest deployment is one
`webui-monolith` container plus a database (ADR-0002); operations documentation is written once
against neutral contracts; CI tests the compose topology directly.

**Negative**: the project maintains three reference deployment flavors; platform-specific
conveniences (HPA autoscaling, PodDisruptionBudgets) live only in the K8s reference and must be
re-derived by operators on other platforms from the documented scale signals.

**Follow-up obligations**: keep `deploy/compose`, `deploy/k8s`, and `deploy/systemd` in sync each
release; CI must exercise the compose reference; document LB requirements (WebSocket upgrade,
session affinity, idle timeout, drain) as the portable contract they are.
