#include <tunables/global>

# Baseline confinement for jllm sandbox containers, layered on top of Docker's
# own docker-default policy. This is a deny list only: anything not mentioned
# here keeps Docker's normal default behavior. Load with:
#   apparmor_parser -r -W jllm-sandbox.profile
# and reference it with `--security-opt apparmor=jllm-sandbox` (or
# `sandbox.docker.apparmorProfile=jllm-sandbox` once that setting exists).
profile jllm-sandbox flags=(attach_disconnected,mediate_deleted) {
  #include <abstractions/base>

  network,
  deny network raw,

  capability,
  file,
  umount,

  deny mount,

  deny @{PROC}/* w,
  deny @{PROC}/sys/** w,
  deny @{PROC}/sysrq-trigger rwklx,
  deny @{PROC}/mem rwklx,
  deny @{PROC}/kmem rwklx,
  deny @{PROC}/kcore rwklx,

  deny /sys/[^f]*/** wklx,
  deny /sys/f[^s]*/** wklx,
  deny /sys/fs/[^c]*/** wklx,
  deny /sys/fs/c[^g]*/** wklx,
  deny /sys/fs/cg[^r]*/** wklx,
  deny /sys/firmware/** rwklx,
  deny /sys/kernel/security/** rwklx,

  ptrace (trace,read,tracedby,readby) peer=jllm-sandbox,
  deny ptrace,
}
