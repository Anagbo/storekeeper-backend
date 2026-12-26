package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** POST /v1/auth/new-recovery-code writes one auth_audit row, never a secret, and none when refused. */
@QuarkusTest
class RecoveryCodeAuditTest {

    final AuthClient client = new AuthClient();

    @Inject
    AgroalDataSource dataSource;

    ValidatableResponse newCode(String access, String pin) {
        return client.req().auth().oauth2(access).body(Map.of("pin", pin))
                .post("/v1/auth/new-recovery-code").then();
    }

    /** Every column of the user's new-code rows, as text (the sign-in history is in SignInHistoryTest). */
    List<List<String>> rows(UUID userId) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("""
                SELECT id::text, shop_id::text, user_id::text, device_id::text, event_type, at::text
                FROM auth_audit WHERE user_id = ? AND event_type = 'OWNER_NEW_RECOVERY_CODE' ORDER BY at""")) {
            ps.setObject(1, userId);
            List<List<String>> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= 6; i++) {
                        row.add(rs.getString(i));
                    }
                    out.add(row);
                }
            }
            return out;
        }
    }

    @Test
    void aNewCodeWritesOneRowWithoutTheCode() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID userId = UUID.fromString((String) o.session.get("userId"));
        String code = newCode(o.access(), AuthClient.PIN).statusCode(200).extract().path("recoveryCode");

        List<List<String>> rows = rows(userId);
        assertEquals(1, rows.size());
        List<String> row = rows.get(0);
        assertEquals(o.shopId.toString(), row.get(1));
        assertEquals(userId.toString(), row.get(2));
        assertEquals(o.deviceId.toString(), row.get(3));
        assertEquals("OWNER_NEW_RECOVERY_CODE", row.get(4));

        String stored = String.join("|", row).toUpperCase();
        String bare = code.replace("-", "").toUpperCase();
        assertFalse(stored.contains(code.toUpperCase()), "audit row holds the code");
        assertFalse(stored.contains(bare), "audit row holds the code");
        assertFalse(stored.contains(AuthClient.PIN), "audit row holds the PIN");
        assertFalse(stored.contains(o.access().toUpperCase()), "audit row holds the token");
    }

    @Test
    void aRefusedCallWritesNoRow() throws SQLException {
        AuthClient.Owner o = client.newOwner();
        UUID userId = UUID.fromString((String) o.session.get("userId"));
        newCode(o.access(), "111111").statusCode(401);
        assertTrue(rows(userId).isEmpty());

        StaffFixture s = StaffFixture.create(client);
        newCode(s.access, StaffFixture.NEW_PIN).statusCode(403);
        assertTrue(rows(UUID.fromString(s.userId)).isEmpty());
    }
}
