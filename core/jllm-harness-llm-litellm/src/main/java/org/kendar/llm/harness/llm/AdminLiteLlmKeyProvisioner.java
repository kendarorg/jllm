package org.kendar.llm.harness.llm;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@link LiteLlmKeyProvisioner} over the management API of the proxy. */
public final class AdminLiteLlmKeyProvisioner implements LiteLlmKeyProvisioner {

    private final LiteLlmAdminClient admin;

    public AdminLiteLlmKeyProvisioner(LiteLlmAdminClient admin) {
        this.admin = admin;
    }

    @Override
    public Provisioned create(String userId, String role, LiteLlmLimits limits) {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("managed_by", "jllm");
        meta.put("jllm_user", userId);
        if (role != null && !role.isBlank()) meta.put("jllm_role", role);
        return new Provisioned(admin.generateKey(userId, limits, meta), true);
    }

    @Override
    public void update(String userId, String key, LiteLlmLimits limits) {
        admin.updateKey(key, limits);
    }

    @Override
    public void delete(String userId) {
        admin.deleteByAlias(userId);
    }

    @Override
    public Provisioned sync(String userId, String role, String existingKey, LiteLlmLimits limits) {
        if (existingKey == null || existingKey.isBlank()) return create(userId, role, limits);
        try {
            admin.updateKey(existingKey, limits);
            return new Provisioned(existingKey, false);
        } catch (LiteLlmAdminClient.AdminException e) {
            int s = e.status();
            if (s == 400 || s == 401 || s == 404) return create(userId, role, limits); // the proxy lost the key
            throw e;
        }
    }
}
