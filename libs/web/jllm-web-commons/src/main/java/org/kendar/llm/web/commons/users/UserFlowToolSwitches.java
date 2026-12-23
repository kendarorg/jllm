package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.auth.FlowToolSwitches;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.workflows.FlowToolSwitchService;

import java.util.List;

/**
 * The tools users switched off per flow, kept in the user profile of whichever {@link UserRepository} the web host uses
 * (files or SQL).
 */
public final class UserFlowToolSwitches implements FlowToolSwitchService {
    private final UserRepository users;

    public UserFlowToolSwitches(UserRepository users) {
        this.users = users;
    }

    @Override
    public List<String> disabled(String user, String flowKey) {
        return users.find(user).map(u -> u.flowTools().of(flowKey)).orElse(List.of());
    }

    @Override
    public void setDisabled(String user, String flowKey, List<String> patterns) {
        FlowToolSwitches.checkKey(flowKey);
        List<String> checked = FlowToolSwitches.check(patterns);
        synchronized (this) {
            User u = users.find(user).orElseThrow(() -> new IllegalArgumentException("Unknown user " + user));
            users.setFlowTools(user, u.flowTools().with(flowKey, checked));
        }
    }

    @Override
    public void forget(String user, String flowKey) {
        synchronized (this) {
            for (User u : user == null ? users.all() : users.find(user).stream().toList()) {
                if (!u.flowTools().of(flowKey).isEmpty()) users.setFlowTools(u.id(), u.flowTools().without(flowKey));
            }
        }
    }
}
