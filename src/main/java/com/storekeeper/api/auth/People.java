package com.storekeeper.api.auth;

import com.storekeeper.api.access.Caller;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * The names behind the ids on a shop's records ({@code actorId}, {@code soldBy}), for whoever sees
 * those records whole: the owner and a viewer. Names only: no phone number, date or PIN state.
 *
 * <p>Accounts are never deleted, so everyone a stored record names is found, also someone removed or
 * moved long ago. Not found, and not guessed: an id with no account here, which only a restore push
 * after a server wipe can bring.
 */
@ApplicationScoped
public class People {

    /**
     * The shop's people now, those removed from it, everyone ever on a seller list in it, and everyone
     * a stored record of it names. A restore push may carry any id, so a person of another owner's
     * shop is left out: their name is not this shop's to see. Nine parameters, each the shop.
     */
    private static final String NAMED = """
            WITH owned AS (
              SELECT s.shop_id FROM membership s WHERE s.role = 'owner' AND s.user_id IN (
                SELECT o.user_id FROM membership o WHERE o.shop_id = ? AND o.role = 'owner')
            ), named AS (
              SELECT user_id AS id FROM membership WHERE shop_id = ?
              UNION SELECT user_id FROM staff_removal WHERE shop_id = ?
              UNION SELECT seller_user_id FROM device_sellers WHERE shop_id = ?
              UNION SELECT actor_id FROM event WHERE shop_id = ?
              UNION SELECT sold_by FROM event WHERE shop_id = ? AND sold_by IS NOT NULL
            )
            SELECT u.id::text AS id, u.name, u.role,
                   NOT EXISTS (SELECT 1 FROM membership m WHERE m.user_id = u.id AND m.shop_id = ?) AS removed
            FROM app_user u JOIN named n ON n.id = u.id
            WHERE u.role IN ('owner', 'salesperson')
              AND NOT EXISTS (SELECT 1 FROM membership m WHERE m.user_id = u.id
                              AND m.shop_id <> ? AND m.shop_id NOT IN (SELECT shop_id FROM owned))
              AND NOT EXISTS (SELECT 1 FROM staff_removal r WHERE r.user_id = u.id
                              AND r.shop_id <> ? AND r.shop_id NOT IN (SELECT shop_id FROM owned))
            ORDER BY u.role, u.name, u.id""";

    @Inject
    AgroalDataSource dataSource;

    /** Everyone a record of the shop can name; the owner first. {@code caller} must be of the shop still. */
    @Transactional
    public List<AuthApi.Person> of(Caller caller, UUID shopId) {
        try (Connection c = dataSource.getConnection()) {
            SharedPhones.requireStillAllowed(c, caller, shopId);
            return Sql.list(c, NAMED, rs -> new AuthApi.Person(rs.getString("id"), rs.getString("name"),
                    rs.getString("role"), rs.getBoolean("removed")),
                    shopId, shopId, shopId, shopId, shopId, shopId, shopId, shopId, shopId);
        } catch (SQLException e) {
            throw new IllegalStateException("list people failed", e);
        }
    }
}
