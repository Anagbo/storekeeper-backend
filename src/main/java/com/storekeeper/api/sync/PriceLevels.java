package com.storekeeper.api.sync;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/**
 * A shop's price levels (contract/README.md "Price levels"). A level is a {@code priceLevel} thing
 * and an item's price at a level an {@code itemPrice} thing. Every shop has exactly one base level,
 * whose price is the item's own price and whose name is null.
 */
public final class PriceLevels {

    private PriceLevels() {
    }

    /**
     * Makes the base level of a shop just created, in the caller's transaction. Its id is made from
     * the shop's id (V25), so a shop registered again after a wipe gets the same base level.
     */
    public static void createBase(Connection c, UUID shopId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT create_base_price_level(?)")) {
            ps.setObject(1, shopId);
            ps.execute();
        }
    }
}
