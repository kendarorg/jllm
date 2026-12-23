package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * The cost budget of a user: the {@code cost-budget} of their role, with the user's own limit
 * ({@code UserLimits.budgetUsd}) in place of the role's when set. A user whose role has no budget has none (a personal
 * limit needs the role's period and action).
 */
public final class UserBudgets {

    /**
     * @param role       the user's role name
     * @param budget     the budget in force, the personal limit applied
     * @param personal   whether the limit is the user's own
     * @param roleLimit  the limit of the role
     */
    public record Resolved(String role, CostBudget budget, boolean personal, double roleLimit) {
    }

    private final UserRepository users;
    private final Permissions permissions;

    public UserBudgets(UserRepository users, Permissions permissions) {
        this.users = users;
        this.permissions = permissions;
    }

    public Optional<Resolved> of(String userId) {
        if (userId == null) return Optional.empty();
        return users.find(userId).flatMap(this::of);
    }

    public Optional<Resolved> of(User u) {
        CostBudget roleBudget = permissions.role(u.role()).map(Role::costBudget).orElse(null);
        if (roleBudget == null) return Optional.empty();
        Double own = u.limits().budgetUsd();
        return Optional.of(new Resolved(u.role(), own == null ? roleBudget : roleBudget.withLimit(own), own != null,
                roleBudget.limitUsd()));
    }

    /** {@code 50}, {@code 12.5}, {@code 0.03}: the amount without trailing zeros, at most 6 decimals. */
    public static String money(double usd) {
        BigDecimal b = BigDecimal.valueOf(usd).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        return b.scale() < 0 ? b.setScale(0).toPlainString() : b.toPlainString();
    }

    /** The period as it reads in "Budget of $50 for this month used". */
    public static String periodPhrase(CostBudget.Period p) {
        return p == CostBudget.Period.TOTAL ? "in total" : "for this " + p.json();
    }
}
