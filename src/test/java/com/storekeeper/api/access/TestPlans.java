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

    /** Puts the owner on an existing plan ({@code pilot}, {@code free}), the SQL an operator would run. */
    public static void put(UUID ownerId, String planId) {
        update("UPDATE app_user SET plan_id = ? WHERE id = ? AND role = 'owner'", planId, ownerId);
    }

    /** Sets the owner's {@code plan_ends_at} to now plus {@code interval} (such as {@code '-1 day'}); null clears it. */
    public static void endsIn(UUID ownerId, String interval) {
        if (interval == null) {
            update("UPDATE app_user SET plan_ends_at = NULL WHERE id = ? AND role = 'owner'", ownerId);
        } else {
            update("UPDATE app_user SET plan_ends_at = now() + ?::interval WHERE id = ? AND role = 'owner'",
                    interval, ownerId);
        }
    }

    private static void update(String sql, Object... params) {
        AgroalDataSource ds = Arc.container().instance(AgroalDataSource.class).get();
        try (Connection c = ds.getConnection()) {
            if (run(c, sql, params) != 1) {
                throw new IllegalStateException("no owner in " + java.util.Arrays.toString(params));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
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
