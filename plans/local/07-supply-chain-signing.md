# Supply chain: signed images and artifacts, provenance, license policy

Overlaps the release workflow in #19; do both together.

- [ ] Sign images (cosign or equivalent); Maven artifacts are GPG-signed by the `deploy` profile only.
- [ ] Build provenance (SLSA-style attestation) for jars and images.
- [ ] License report fails the build on a denied license list.
- [ ] Signed commits and tag verification documented (see `docs/sign_and_distribute.md`).
