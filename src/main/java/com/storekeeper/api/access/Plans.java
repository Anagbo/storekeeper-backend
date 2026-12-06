package com.storekeeper.api.access;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Reads plans from the database. The plan is always read again, so a plan change counts at the
 * next push, staff add or shop add on the server, and reaches the phone at its next sign-in or
 * refresh. Only an owner's {@code app_user.plan_id} is read: a salesperson's plan is the plan of
 * the owner of the shop they belong to. A shop with no owner (only in tests) has {@link Plan#PILOT}.
 */
public final class Plans {

    private static final Logger LOG = Logger.getLogger(Plans.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The owner of a shop (the first, should there ever be more than one). One parameter: the shop. */
    private static final String SHOP_OWNER_PLAN = """
            SELECT %s FROM membership om JOIN app_user o ON o.id = om.user_id
            WHERE om.shop_id = ? AND om.role = 'owner' ORDER BY om.created_at, om.user_id LIMIT 1"""
            .formatted(effectiveId("o"));

    /** The plan id of an owner row, or {@code free} once its {@code plan_ends_at} has passed. */
    private static String effectiveId(String owner) {
        return "CASE WHEN %1$s.plan_ends_at IS NOT NULL AND %1$s.plan_ends_at <= now() THEN '%2$s' ELSE %1$s.plan_id END"
                .formatted(owner, Plan.FREE);
    }

    private Plans() {
    }

    /** The plan that covers a shop: its owner's. */
    public static Plan forShop(Connection c, UUID shopId) throws SQLException {
        return read(c, "SELECT COALESCE((" + SHOP_OWNER_PLAN + "), ?)", shopId, Plan.PILOT);
    }

    /** The plan that covers a user: their own if they are an owner, else that of their shop's owner. */
    public static Plan forUser(Connection c, UUID userId) throws SQLException {
        return read(c, """
                SELECT COALESCE(
                  (SELECT %s FROM app_user u WHERE u.id = ? AND u.role = 'owner'),
                  (SELECT %s FROM membership m
                   JOIN membership om ON om.shop_id = m.shop_id AND om.role = 'owner'
                   JOIN app_user o ON o.id = om.user_id
                   WHERE m.user_id = ? ORDER BY m.shop_id, om.created_at, om.user_id LIMIT 1),
                  ?)""".formatted(effectiveId("u"), effectiveId("o")), userId, userId, Plan.PILOT);
    }

    private static Plan read(Connection c, String planIdQuery, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT p.plan_id, p.capabilities::text, p.limits::text FROM plans p
                WHERE p.plan_id = (""" + planIdQuery + ")")) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("plan not found");
                }
                return parse(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    /** Unknown capability or limit names are skipped (the table's checks keep them out). */
    static Plan parse(String planId, String capabilities, String limits) {
        try {
            JsonNode caps = JSON.readTree(capabilities);
            Set<Capability> allowed = EnumSet.noneOf(Capability.class);
            if (caps.isTextual() && caps.asText().equals("all")) {
                allowed = EnumSet.allOf(Capability.class);
            } else {
                for (JsonNode n : caps) {
                    Capability.fromWireName(n.asText()).ifPresentOrElse(allowed::add,
                            () -> LOG.warnf("plan %s names an unknown capability", planId));
                }
            }
            Map<String, Long> out = new HashMap<>();
            JsonNode l = JSON.readTree(limits);
            for (Iterator<Map.Entry<String, JsonNode>> it = l.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> e = it.next();
                if (Plan.LIMIT_NAMES.contains(e.getKey()) && e.getValue().canConvertToLong()) {
                    out.put(e.getKey(), e.getValue().asLong());
                }
            }
            return new Plan(planId, allowed, out);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("plan " + planId + " is not readable", e);
        }
    }
}
