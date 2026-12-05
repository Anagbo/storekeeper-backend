package com.storekeeper.api.access;

import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.Arc;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Test plans: each call makes a new plan row and gives it to one owner. */
public final class TestPlans {

    private TestPlans() {
    }

    /** Gives the owner a new plan; {@code capabilities} is JSON ({@code "all"} or a list), {@code limits} a JSON object. */
    public static String give(UUID ownerId, String capabilities, String limits) {
        String planId = "test-" + UUID.randomUUID();
        AgroalDataSource ds = Arc.container().instance(AgroalDataSource.class).get();
        try (Connection c = ds.getConnection()) {
            run(c, "INSERT INTO plans (plan_id, capabilities, limits) VALUES (?, ?::jsonb, ?::jsonb)",
                    planId, capabilities, limits);
            if (run(c, "UPDATE app_user SET plan_id = ? WHERE id = ? AND role = 'owner'", planId, ownerId) != 1) {
                throw new IllegalStateException("no owner " + ownerId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return planId;
    }

    /** Every capability but {@code removed}, as a JSON list. */
    public static String allBut(Capability... removed) {
        Set<Capability> keep = EnumSet.allOf(Capability.class);
        keep.removeAll(Arrays.asList(removed));
        return list(keep);
    }

    public static String list(Set<Capability> caps) {
        return caps.stream().map(c -> "\"" + c.wireName() + "\"").collect(Collectors.joining(", ", "[", "]"));
    }

    private static int run(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }
}
