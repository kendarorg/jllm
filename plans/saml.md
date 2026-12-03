# SAML: use an IdP broker, no native SAML

## Decision

jllm does not implement SAML 2.0. A SAML-only IdP is reached through an identity broker (Keycloak or similar) in front
of it: the broker speaks SAML to the IdP and OIDC to jllm (`jllm.auth.mode` = `oidc | both`). No new code, no
SAML/XML-signature dependency. IdP group to role mapping exists; the role is evaluated at sign-in only; no SCIM.

## Open (docs only)

Done 2026-12-03: the gaps table of `securing-and-enterprise-setup.md` states the broker approach and the sign-in-only
role limit; the Keycloak-as-broker note is in `docs/enterprise/authn-and-authz.md` (SAML through a broker), with a
pointer from `identity-and-access.md` and `idp-role-mapping.md`. Keycloak menu names are not verified against a running
Keycloak; a Dex SAML connector is only mentioned.
