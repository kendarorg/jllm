# Supply chain: signed images and artifacts, provenance, license policy

Image scan, SBOM, license report and OWASP scan exist in CI. Overlaps the release workflow in #19; do both together.

- [ ] Sign images and release artifacts (cosign or equivalent).
- [ ] Build provenance (SLSA-style attestation).
- [ ] License report fails the build on a denied license list.
- [ ] Signed commits and tag verification documented (see `docs/sign_and_distribute.md`).
