package com.storekeeper.api.auth;

import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Plan;
import com.storekeeper.api.access.Role;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The viewers of an owner account ("Owner (view only)", {@link Role#VIEWER}). A viewer has a row in
 * {@code membership} for every shop of one owner, which gives the access, and one active row in
 * {@code viewer_link}, which says whose viewer they are.
 *
 * <p>Whatever changes a viewer, and adding a shop, locks the owner's row first, then the viewer's,
 * then a phone's: the order sign-in uses for the last two. So a shop and a viewer added at the same
 * moment are done one after the other, and the second sees the first.
 */
@ApplicationScoped
public class Viewers {

    private static final Logger LOG = Logger.getLogger(Viewers.class);

    /** Active viewers one owner may have. Not a plan limit, and never counted as salespersons. */
    static final int MAX_VIEWERS = 5;

    @Inject
    AgroalDataSource dataSource;

    @Inject
    AuthClock clock;

    @Inject
    AuthService auth;

    /**
     * Creates a viewer of every shop of the owner with a temp PIN that must be changed at first
     * sign-in. {@code seesProfit} left out is true.
     */
    @Transactional
    public UUID add(UUID ownerId, AuthApi.NewViewer r) {
        String name = AuthService.text(r.name(), "name");
        String phone = AuthService.phone(r.phone());
        String tempPinHash = auth.hashOutsideTheDatabase(AuthService.pin(r.tempPin(), "tempPin"));
        boolean seesProfit = !Boolean.FALSE.equals(r.seesProfit());
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwner(c, ownerId);
            AuthService.lockOwnerPlan(c, ownerId, Capability.MANAGE_VIEWERS);
            if (Sql.one(c, "SELECT count(*) FROM viewer_link WHERE owner_id = ? AND removed_at IS NULL",
                    rs -> rs.getInt(1), ownerId) >= MAX_VIEWERS) {
                LOG.infof("owner %s refused a viewer: %d reached", ownerId, MAX_VIEWERS);
                throw new AuthFailure(403, Plan.LIMIT_REACHED);
            }
            UUID viewerId = UUID.randomUUID();
            if (Sql.update(c, """
                    INSERT INTO app_user (id, phone, pin_hash, name, created_at, must_change_pin, role)
                    VALUES (?, ?, ?, ?, ?, true, 'viewer') ON CONFLICT (phone) DO NOTHING""",
                    viewerId, phone, tempPinHash, name, now) == 0) {
                throw new AuthFailure(409, "phone_in_use");
            }
            Sql.update(c, """
                    INSERT INTO viewer_link (id, owner_id, viewer_id, sees_profit, added_at, added_by)
                    VALUES (?, ?, ?, ?, ?, ?)""", UUID.randomUUID(), ownerId, viewerId, seesProfit, now, ownerId);
            int shops = Sql.update(c, """
                    INSERT INTO membership (user_id, shop_id, role, created_at)
                    SELECT ?, o.shop_id, 'viewer', ? FROM membership o WHERE o.user_id = ? AND o.role = 'owner'""",
                    viewerId, now, ownerId);
            LOG.infof("owner %s added viewer %s (phone %s) to %d shops", ownerId, viewerId, Phones.mask(phone), shops);
            return viewerId;
        } catch (SQLException e) {
            throw new IllegalStateException("add viewer failed", e);
        }
    }

    /**
     * Holds the accounts of the owner's viewers, so none of them is removed or signs in while a shop is
     * added. After the owner's row and before a phone's.
     */
    static void lockAllOf(Connection c, UUID ownerId) throws SQLException {
        Sql.list(c, """
                SELECT u.id FROM app_user u JOIN viewer_link l ON l.viewer_id = u.id
                WHERE l.owner_id = ? AND l.removed_at IS NULL ORDER BY u.id FOR KEY SHARE OF u""",
                rs -> Sql.uuid(rs, "id"), ownerId);
    }

    /** Gives every viewer of the owner a row for a shop that was just added. Call {@link #lockAllOf} first. */
    static void giveShop(Connection c, UUID ownerId, UUID shopId, Instant now) throws SQLException {
        Sql.update(c, """
                INSERT INTO membership (user_id, shop_id, role, created_at)
                SELECT l.viewer_id, ?, 'viewer', ? FROM viewer_link l WHERE l.owner_id = ? AND l.removed_at IS NULL""",
                shopId, now, ownerId);
    }

    private static void requireOwner(Connection c, UUID ownerId) throws SQLException {
        if (!AuthService.hasRole(c, ownerId, Role.OWNER)) {
            throw new AuthFailure(403, "owner_only");
        }
    }
}
