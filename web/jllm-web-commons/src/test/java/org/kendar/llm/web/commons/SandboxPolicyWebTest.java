package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.sandbox.DockerHostSpec;

import static org.junit.jupiter.api.Assertions.*;

/** The role sandbox settings and the user's docker host reach the container policy. */
class SandboxPolicyWebTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void limitsCleanupAndHostArePassedThrough() throws Exception {
        var spec = new DockerHostSpec("far", "tcp://far:2376", null, null, false);
        HarnessIdentity id = new HarnessIdentity() {
            @Override
            public org.kendar.llm.harness.auth.CredentialResolver credentials() {
                return HarnessIdentity.NONE.credentials();
            }

            @Override
            public org.kendar.llm.harness.auth.UserPolicyResolver policies() {
                return HarnessIdentity.NONE.policies();
            }

            @Override
            public java.util.function.Function<String, org.kendar.llm.harness.auth.HarnessPrincipal> principals() {
                return HarnessIdentity.NONE.principals();
            }

            @Override
            public java.util.function.Function<String, DockerHostSpec> dockerHosts() {
                return u -> u.equals("amy") ? spec : null;
            }
        };
        RoleSandbox rs = RoleSandbox.parse(JSON.readTree("{\"kind\":\"docker-isolated\",\"scope\":\"user\","
                + "\"limits\":{\"memory\":\"128m\",\"pidsLimit\":32},\"cleanup\":{\"idleMinutes\":10,\"action\":\"remove\","
                + "\"maxImageBytes\":5}}"));
        HarnessConfig config = HarnessConfig.defaults();
        var pol = HarnessFactory.policyOf(config, rs, "amy", id);
        assertEquals("hardened", pol.profile());
        assertEquals("user", pol.scope());
        assertEquals("128m", pol.memory());
        assertNull(pol.cpus(), "an unset limit keeps the default");
        assertEquals(32, pol.pidsLimit());
        assertEquals(new HarnessConfig.Cleanup(10, "remove", 0, HarnessConfig.Cleanup.DEFAULT_MAX_WORKSPACE_BYTES, 5, 0), pol.cleanup());
        assertSame(spec, pol.dockerHost());
        var d = pol.over(config.sandbox().docker());
        assertEquals("128m", d.memory());
        assertEquals(config.sandbox().docker().cpus(), d.cpus());
        assertNull(HarnessFactory.policyOf(config, rs, "bob", id).dockerHost());
        assertNull(HarnessFactory.policyOf(config, RoleSandbox.NONE, null, id).cleanup(), "no role clean-up: the configured one");
    }

    @Test
    void theRoleDefaultImageIsPinnedByDigestAndAnUnlistedImageIsRefused() throws Exception {
        var sink = new org.kendar.llm.harness.settings.FileSettingsSink(java.nio.file.Files.createTempDirectory("imgs").resolve("s.json"));
        var images = new org.kendar.llm.web.commons.admin.ImageSettings(sink);
        String digest = "sha256:" + "b".repeat(64);
        images.put(JSON.readTree("{\"images\":[{\"name\":\"safe\",\"image\":\"python:3.12-slim\",\"digest\":\"" + digest
                + "\",\"mode\":\"isolated\"},{\"name\":\"open\",\"image\":\"maven:3\",\"mode\":\"exposed\"}]}"), java.util.Map.of());
        HarnessIdentity id = new HarnessIdentity() {
            @Override
            public org.kendar.llm.harness.auth.CredentialResolver credentials() {
                return HarnessIdentity.NONE.credentials();
            }

            @Override
            public org.kendar.llm.harness.auth.UserPolicyResolver policies() {
                return HarnessIdentity.NONE.policies();
            }

            @Override
            public java.util.function.Function<String, org.kendar.llm.harness.auth.HarnessPrincipal> principals() {
                return HarnessIdentity.NONE.principals();
            }

            @Override
            public java.util.function.Function<RoleSandbox, String> sandboxImages() {
                return images::resolve;
            }
        };
        HarnessConfig config = HarnessConfig.defaults();
        RoleSandbox rs = RoleSandbox.parse(JSON.readTree("{\"kind\":\"docker-isolated\",\"images\":[\"safe\"]}"));
        var pol = HarnessFactory.policyOf(config, rs, "amy", id);
        assertEquals("python:3.12-slim@" + digest, pol.image());
        assertEquals("python:3.12-slim@" + digest, pol.over(config.sandbox().docker()).image(), "the container is made from the digest");
        // no image on the role: the configured default, which is itself pinned by digest
        var none = HarnessFactory.policyOf(config, RoleSandbox.parse(JSON.readTree("{\"kind\":\"docker-open\"}")), "amy", id);
        assertNull(none.image());
        assertTrue(none.over(config.sandbox().docker()).image().contains("@sha256:"), none.over(config.sandbox().docker()).image());
        assertTrue(HarnessConfig.Docker.DEFAULT_IMAGE.matches(".+@sha256:[0-9a-f]{64}"));
        // unlisted, wrong mode, or removed after the role was saved: no container image is made up
        for (String bad : new String[]{"{\"kind\":\"docker-isolated\",\"images\":[\"ghost\"]}",
                "{\"kind\":\"docker-isolated\",\"images\":[\"open\"]}"}) {
            assertThrows(IllegalStateException.class, () -> HarnessFactory.policyOf(config, RoleSandbox.parse(JSON.readTree(bad)), "amy", id));
            assertThrows(IllegalArgumentException.class, () -> images.check(RoleSandbox.parse(JSON.readTree(bad))));
        }
    }
}
