package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import com.storekeeper.api.access.Capability;
import com.storekeeper.api.access.Plan;
import com.storekeeper.api.access.Role;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ForbiddenException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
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

    /** The most events one call returns, the newest ones. */
    static final int MAX_EVENTS = 200;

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
            boolean created = Sql.update(c, """
                    INSERT INTO app_user (id, phone, pin_hash, name, created_at, must_change_pin, role)
                    VALUES (?, ?, ?, ?, ?, true, 'viewer') ON CONFLICT (phone) DO NOTHING""",
                    viewerId, phone, tempPinHash, name, now) == 1;
            if (!created) {
                viewerId = reinstate(c, ownerId, phone, name, tempPinHash, now);
            }
            UUID link = UUID.randomUUID();
            Sql.update(c, """
                    INSERT INTO viewer_link (id, owner_id, viewer_id, sees_profit, added_at, added_by)
                    VALUES (?, ?, ?, ?, ?, ?)""", link, ownerId, viewerId, seesProfit, now, ownerId);
            keep(c, link, created ? Act.ADDED : Act.ADDED_AGAIN, now);
            if (!seesProfit) {
                keep(c, link, Act.PROFIT_OFF, now); // so it shows from the first day
            }
            int shops = Sql.update(c, """
                    INSERT INTO membership (user_id, shop_id, role, created_at)
                    SELECT ?, o.shop_id, 'viewer', ? FROM membership o WHERE o.user_id = ? AND o.role = 'owner'""",
                    viewerId, now, ownerId);
            LOG.infof("owner %s %s viewer %s (phone %s) to %d shops", ownerId, created ? "added" : "added back",
                    viewerId, Phones.mask(phone), shops);
            return viewerId;
        } catch (SQLException e) {
            throw new IllegalStateException("add viewer failed", e);
        }
    }

    /**
     * Readies the account behind a taken phone to be this owner's viewer again: only a viewer this owner
     * removed. Anything else is 409 {@code phone_in_use}. The account keeps its id and gets the new name
     * and temp PIN. The recovery code from before stops working: the next one comes with the change of
     * the temp PIN. A phone the owner blocked stays blocked.
     */
    private static UUID reinstate(Connection c, UUID ownerId, String phone, String name, String tempPinHash,
            Instant now) throws SQLException {
        AuthService.User user = AuthService.lockUser(c, phone); // so two adds at once cannot both bring them back
        if (user == null || Sql.one(c, """
                SELECT 1 FROM viewer_link l WHERE l.viewer_id = ? AND l.owner_id = ?
                  AND NOT EXISTS (SELECT 1 FROM viewer_link a WHERE a.viewer_id = l.viewer_id AND a.removed_at IS NULL)
                LIMIT 1""", rs -> 1, user.id(), ownerId) == null) {
            throw new AuthFailure(409, "phone_in_use");
        }
        Sql.update(c, "UPDATE app_user SET name = ? WHERE id = ?", name, user.id());
        AuthService.setPinHash(c, user.id(), tempPinHash, true);
        Sql.update(c, "UPDATE recovery_code SET used_at = ? WHERE user_id = ? AND used_at IS NULL", now, user.id());
        // The removal ended them all; one more a refresh made at that very moment must not come alive again.
        AuthService.revokeUserTokens(c, user.id(), now);
        return user.id();
    }

    /** The owner's active viewers, by name. */
    @Transactional
    public List<AuthApi.Viewer> list(UUID ownerId) {
        try (Connection c = dataSource.getConnection()) {
            requireOwner(c, ownerId);
            AuthService.requireInPlan(c, ownerId, Capability.MANAGE_VIEWERS);
            // Every sign-in and refresh makes a refresh token, so the latest one is when he was last here. The
            // phone's own last seen time would count everyone else on that phone too.
            return Sql.list(c, """
                    SELECT u.id::text AS id, u.name, u.phone, l.sees_profit, l.added_at,
                           (SELECT max(t.created_at) FROM refresh_token t
                            WHERE t.user_id = u.id AND t.created_at >= l.added_at) AS last_seen_at
                    FROM viewer_link l JOIN app_user u ON u.id = l.viewer_id
                    WHERE l.owner_id = ? AND l.removed_at IS NULL ORDER BY u.name, u.id""",
                    rs -> new AuthApi.Viewer(rs.getString("id"), rs.getString("name"), rs.getString("phone"),
                            rs.getBoolean("sees_profit"), Sql.instant(rs, "added_at").toEpochMilli(),
                            AuthService.ms(Sql.instant(rs, "last_seen_at"))),
                    ownerId);
        } catch (SQLException e) {
            throw new IllegalStateException("list viewers failed", e);
        }
    }

    /** Switches costs and profit on or off for a viewer. The value it has already changes nothing. */
    @Transactional
    public void setSeesProfit(UUID ownerId, UUID viewerId, AuthApi.SeesProfit r) {
        if (r.seesProfit() == null) {
            throw AuthFailure.invalid("seesProfit");
        }
        try (Connection c = dataSource.getConnection()) {
            requireOwner(c, ownerId);
            AuthService.lockOwnerPlan(c, ownerId, Capability.MANAGE_VIEWERS);
            UUID link = requireActive(c, ownerId, viewerId);
            if (Sql.update(c, "UPDATE viewer_link SET sees_profit = ? WHERE id = ? AND sees_profit <> ?",
                    r.seesProfit(), link, r.seesProfit()) == 1) {
                keep(c, link, r.seesProfit() ? Act.PROFIT_ON : Act.PROFIT_OFF, clock.now());
                LOG.infof("owner %s switched profit %s for viewer %s", ownerId, r.seesProfit() ? "on" : "off", viewerId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("set sees profit failed", e);
        }
    }

    /** Sets a new temp PIN for a viewer and ends their sign-ins. */
    @Transactional
    public void resetPin(UUID ownerId, UUID viewerId, AuthApi.ResetPin r) {
        String tempPinHash = auth.hashOutsideTheDatabase(AuthService.pin(r.tempPin(), "tempPin"));
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwner(c, ownerId);
            AuthService.lockOwnerPlan(c, ownerId, Capability.MANAGE_VIEWERS);
            UUID link = requireActive(c, ownerId, viewerId);
            AuthService.setPinHash(c, viewerId, tempPinHash, true);
            AuthService.revokeUserTokens(c, viewerId, now);
            keep(c, link, Act.PIN_RESET, now);
            AuthAudit.history(c, AuthAudit.STAFF_PIN_RESET, viewerId, null, now);
            LOG.infof("owner %s reset the PIN of viewer %s", ownerId, viewerId);
        } catch (SQLException e) {
            throw new IllegalStateException("reset viewer pin failed", e);
        }
    }

    /**
     * Ends a viewer's link, their rows for all shops and all their sign-ins at once. No plan check: taking
     * access away is never refused for plan reasons. Their phones are not blocked, only no longer theirs
     * on the owner's list, so the owner can still remove a phone the viewer once signed in on.
     */
    @Transactional
    public void remove(UUID ownerId, UUID viewerId) {
        Instant now = clock.now();
        try (Connection c = dataSource.getConnection()) {
            requireOwner(c, ownerId);
            AuthService.lockOwner(c, ownerId);
            UUID link = requireActive(c, ownerId, viewerId);
            // Same lock as sign-in, so a sign-in cannot slip in while we remove them.
            Sql.one(c, "SELECT 1 FROM app_user WHERE id = ? FOR UPDATE", rs -> 1, viewerId);
            Sql.update(c, "UPDATE viewer_link SET removed_at = ?, removed_by = ? WHERE id = ?", now, ownerId, link);
            int shops = Sql.update(c, "DELETE FROM membership WHERE user_id = ? AND role = 'viewer'", viewerId);
            AuthService.revokeUserTokens(c, viewerId, now);
            Sql.update(c, "DELETE FROM device_user WHERE user_id = ?", viewerId);
            keep(c, link, Act.REMOVED, now);
            LOG.infof("owner %s removed viewer %s from %d shops", ownerId, viewerId, shops);
        } catch (SQLException e) {
            throw new IllegalStateException("remove viewer failed", e);
        }
    }

    /** The active link of this owner's viewer; 404 for anybody else, another owner's viewer included. */
    private static UUID requireActive(Connection c, UUID ownerId, UUID viewerId) throws SQLException {
        UUID link = activeLink(c, ownerId, viewerId);
        if (link == null) {
            throw new AuthFailure(404, "not_found");
        }
        return link;
    }

    /** Null when the person is not a viewer of this owner now. */
    private static UUID activeLink(Connection c, UUID ownerId, UUID userId) throws SQLException {
        return Sql.one(c, "SELECT id FROM viewer_link WHERE owner_id = ? AND viewer_id = ? AND removed_at IS NULL",
                rs -> Sql.uuid(rs, "id"), ownerId, userId);
    }

    // ---------------------------------------------------------------- what was done, kept and readable

    /** What was done with a viewer ({@code viewer_event}); the wire name is the lower-case constant name. */
    enum Act {
        ADDED, ADDED_AGAIN, PROFIT_ON, PROFIT_OFF, PIN_RESET, PHONE_BLOCKED, PHONE_REMOVED, REMOVED
    }

    /**
     * Keeps what the owner does with a viewer, in the transaction that does it. Call it only when
     * something changes, and never leave it out of a call that changes something: a viewer must be able
     * to read all of it.
     */
    private static void keep(Connection c, UUID link, Act act, Instant now) throws SQLException {
        Sql.update(c, """
                INSERT INTO viewer_event (id, link_id, kind, viewer_name, by_id, by_name, at)
                SELECT ?, l.id, ?, v.name, o.id, o.name, ?
                FROM viewer_link l JOIN app_user v ON v.id = l.viewer_id JOIN app_user o ON o.id = l.owner_id
                WHERE l.id = ?""", UUID.randomUUID(), act.name().toLowerCase(Locale.ROOT), now, link);
    }

    /**
     * The owner blocked or removed a phone, and it changed something for this person: kept when they are
     * one of the owner's viewers, nothing for anybody else.
     */
    static void phoneTakenAway(Connection c, UUID ownerId, UUID userId, Act act, Instant now) throws SQLException {
        UUID link = activeLink(c, ownerId, userId);
        if (link != null) {
            keep(c, link, act, now);
        }
    }

    /**
     * A viewer reads what was done with them, an owner what was done with their viewers, also those
     * removed since; newest first. No plan check: it is a record, not a feature.
     */
    @Transactional
    public List<AuthApi.ViewerEvent> events(Caller caller) {
        String whose = switch (caller.role()) {
            case OWNER -> "l.owner_id";
            case VIEWER -> "l.viewer_id";
            case SALESPERSON -> throw new ForbiddenException("owner or viewer only");
        };
        try (Connection c = dataSource.getConnection()) {
            if (caller.role() == Role.OWNER) {
                requireOwner(c, caller.userId());
            } else {
                requireStillHere(c, caller);
            }
            return Sql.list(c, """
                    SELECT e.id::text AS id, l.viewer_id::text AS viewer_id, e.viewer_name, e.kind, e.by_name, e.at
                    FROM viewer_event e JOIN viewer_link l ON l.id = e.link_id
                    WHERE %s = ? ORDER BY e.seq DESC LIMIT ?""".formatted(whose),
                    rs -> new AuthApi.ViewerEvent(rs.getString("id"), rs.getString("viewer_id"),
                            rs.getString("viewer_name"), rs.getString("kind"), rs.getString("by_name"),
                            Sql.instant(rs, "at").toEpochMilli()),
                    caller.userId(), MAX_EVENTS);
        } catch (SQLException e) {
            throw new IllegalStateException("list viewer events failed", e);
        }
    }

    /** A token can be up to 15 minutes old: a viewer who is out, or whose phone is blocked, hears why. */
    private static void requireStillHere(Connection c, Caller viewer) throws SQLException {
        AuthFailure removed = AccessReasons.removal(c, viewer.userId());
        if (removed != null) {
            throw removed;
        }
        if (AccessReasons.deviceRevoked(c, viewer.deviceId())) {
            throw AccessReasons.phoneBlocked(c, viewer.userId(), viewer.deviceId());
        }
        if (!AuthService.hasRole(c, viewer.userId(), Role.VIEWER)) {
            throw new ForbiddenException("access ended");
        }
    }

    // ---------------------------------------------------------------- for the other services

    /** The owner's switch for this viewer, as it is now. False without an active link: no costs then. */
    public static boolean seesProfit(Connection c, UUID viewerId) throws SQLException {
        return Boolean.TRUE.equals(Sql.one(c,
                "SELECT sees_profit FROM viewer_link WHERE viewer_id = ? AND removed_at IS NULL",
                rs -> rs.getBoolean(1), viewerId));
    }

    /**
     * The switch and when it last changed (epoch ms): the last {@code profit_on} or {@code profit_off} since
     * they were added, else when they were added. Null without an active link.
     */
    record ProfitSwitch(boolean on, Long at) {
    }

    /** Both from one statement, so the session never shows the time of one change with the value of another. */
    static ProfitSwitch profitSwitch(Connection c, UUID viewerId) throws SQLException {
        ProfitSwitch found = Sql.one(c, """
                SELECT l.sees_profit, COALESCE(
                         (SELECT e.at FROM viewer_event e
                          WHERE e.link_id = l.id AND e.kind IN ('profit_on', 'profit_off') ORDER BY e.seq DESC LIMIT 1),
                         l.added_at) AS switched_at
                FROM viewer_link l WHERE l.viewer_id = ? AND l.removed_at IS NULL""",
                rs -> new ProfitSwitch(rs.getBoolean("sees_profit"), Sql.instant(rs, "switched_at").toEpochMilli()),
                viewerId);
        return found == null ? new ProfitSwitch(false, null) : found;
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
