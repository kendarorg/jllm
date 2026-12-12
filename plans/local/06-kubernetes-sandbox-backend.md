# Kubernetes backend for the sandbox

Add a sandbox backend that runs sandboxes as pods instead of Docker containers, for organisations that do not expose Docker hosts. Multi-node coordination is `plans/enterprise/03-multiple-instances.md`; this backend reuses its lease and registry ports.

- [ ] Split the executor from `ContainerRegistry` and `DockerEndpoint` so the backend is pluggable; define the contract against `SandboxFactory` and `SandboxLeaseStore` (relates to the layout/isolation split).
- [ ] `KubernetesSandboxBackend`: one pod per chat or user scope, a PVC as workspace; owner and scope labels like the Docker containers.
- [ ] Pod security context, hardened profile: `runAsNonRoot`, `readOnlyRootFilesystem`, drop `ALL` capabilities, `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`; resource requests and limits, pids limit.
- [ ] Optional `RuntimeClass` (gVisor, Kata) per role or profile.
- [ ] `NetworkPolicy`: egress denied for the hardened profile, ingress only from jllm.
- [ ] Reach the in-pod daemon through a Service or a port-forward, reusing the pinned TLS and token (`AgentCertificate`).
- [ ] `ServiceAccount` for jllm limited to its namespace (pods, pvc, exec; no cluster-wide rights), with the RBAC manifest.
- [ ] Lease, idle sweep, label-based orphan sweep and orphan cleanup equivalent to Docker.
- [ ] Backups: workspace archive only (no `docker commit` equivalent); backup records as for Docker.
- [ ] Tests with a fake API server; integration tests on kind or k3s (skipped cleanly without them).
- [ ] Docs in the sandbox guide with the RBAC and `NetworkPolicy` manifests.
