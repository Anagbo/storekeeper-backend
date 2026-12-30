package com.storekeeper.api.access;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * A viewer's token on every endpoint that is not a read. The endpoints are found through their
 * JAX-RS annotations, so a new one is in this test by itself.
 */
@QuarkusTest
class ViewOnlyTest {

    /** What a viewer's token does not close, and what each answers itself to an empty object. */
    static final Map<String, String> OPEN = Map.of(
            "POST /v1/auth/login", "400 invalid_phone",
            "POST /v1/auth/change-pin", "400 invalid_phone",
            "POST /v1/auth/recover-owner-pin", "400 invalid_phone",
            "POST /v1/auth/refresh", "401 invalid_refresh",
            "POST /v1/auth/logout", "204 ",
            "POST /v1/auth/new-recovery-code", "400 invalid_pin");

    final UUID shop = UUID.randomUUID();

    @Inject
    BeanManager beans;

    /** Every method and path template that is not GET, HEAD or OPTIONS, such as {@code POST /v1/sync/push}. */
    private Set<String> changes() {
        Set<String> out = new TreeSet<>();
        for (Bean<?> bean : beans.getBeans(Object.class, Any.Literal.INSTANCE)) {
            Class<?> resource = bean.getBeanClass();
            if (!resource.getName().startsWith("com.storekeeper.") || !resource.isAnnotationPresent(Path.class)) {
                continue;
            }
            for (Method m : resource.getMethods()) {
                String http = null;
                for (Annotation a : m.getAnnotations()) {
                    HttpMethod named = a.annotationType().getAnnotation(HttpMethod.class);
                    http = named == null ? http : named.value();
                }
                Path own = m.getAnnotation(Path.class);
                if (http == null) {
                    assertNull(own, m + " hands over to a sub-resource: teach this test to walk it");
                } else if (!Set.of("GET", "HEAD", "OPTIONS").contains(http)) {
                    out.add(http + " " + joined(resource.getAnnotation(Path.class).value(), own == null ? "" : own.value()));
                }
            }
        }
        return out;
    }

    private static String joined(String base, String path) {
        return ("/" + base + "/" + path).replaceAll("/+", "/").replaceAll("(?<=.)/$", "");
    }

    /** Calls the endpoint with an empty object; the answer as "status code". */
    private String answer(String endpoint, String token) {
        String[] parts = endpoint.split(" ");
        String path = parts[1].replaceAll("\\{shopId[^}]*}", shop.toString())
                .replaceAll("\\{[^}]*}", UUID.randomUUID().toString());
        Response r = given().auth().oauth2(token).header("X-Forwarded-For", "10.77." + Math.floorMod(shop.hashCode(), 250) + ".9")
                .contentType(ContentType.JSON).body("{}").request(parts[0], path);
        String body = r.asString();
        return r.statusCode() + " " + (body.startsWith("{\"error\":") ? r.path("error") : "");
    }

    @Test
    void aViewerIsRefusedOnEveryEndpointThatIsNotARead() {
        Set<String> changes = changes();
        assertTrue(changes.containsAll(Set.of("POST /v1/sync/push", "POST /v1/auth/login", "POST /v1/shops",
                "POST /v1/device/sellers/{userId}/pin", "POST /v1/devices/{id}/remove",
                "DELETE /test/access/{shopId}/later", "PUT /test/access/{shopId}/later")), changes.toString());
        assertTrue(changes.size() >= 24, "the walk finds the endpoints: " + changes);

        String viewer = TestTokens.token(UUID.randomUUID(), Role.VIEWER, shop);
        Map<String, String> expected = new TreeMap<>();
        Map<String, String> got = new TreeMap<>();
        for (String endpoint : changes) {
            expected.put(endpoint, OPEN.getOrDefault(endpoint, "403 view_only"));
            got.put(endpoint, answer(endpoint, viewer));
        }
        assertEquals(expected, got);
        assertEquals(OPEN.keySet(), ViewOnly.ALLOWED.stream().map(path -> "POST " + path).collect(Collectors.toSet()),
                "the list is decided, not grown");
        assertEquals("403 view_only", got.get("POST /v1/auth/register-shop"));
    }

    @Test
    void anOwnerAndASalespersonNeverHearViewOnly() {
        String owner = TestTokens.token(UUID.randomUUID(), Role.OWNER, shop);
        String staff = TestTokens.token(UUID.randomUUID(), Role.SALESPERSON, shop);
        for (String endpoint : changes()) {
            assertTrue(!answer(endpoint, owner).endsWith(ViewOnly.CODE), "owner " + endpoint);
            assertTrue(!answer(endpoint, staff).endsWith(ViewOnly.CODE), "salesperson " + endpoint);
        }
        assertEquals("204 ", answer("DELETE /test/access/{shopId}/later", owner));
        assertEquals("204 ", answer("PUT /test/access/{shopId}/later", staff));
    }

    @Test
    void theAllowListIsThePathItselfAndNothingLikeIt() {
        String viewer = TestTokens.token(UUID.randomUUID(), Role.VIEWER, shop);
        for (String path : Set.of("/v1/auth/new-recovery-code/", "/v1/auth/new-recovery-code/x",
                "/v1/nothing/here")) {
            assertEquals("403 view_only", answer("POST " + path, viewer), path);
        }
    }

    @Test
    void aViewerReadsButNotTheSellerPins() {
        String viewer = TestTokens.token(UUID.randomUUID(), Role.VIEWER, shop);
        given().auth().oauth2(viewer).get("/test/access/" + shop).then().statusCode(200)
                .body("role", equalTo("viewer"));
        given().auth().oauth2(viewer).get("/v1/device/sellers?shopId=" + shop).then().statusCode(403)
                .body("error", equalTo("view_only"));
        for (String path : Set.of("/v1/shops/" + shop + "/staff", "/v1/devices",
                "/v1/shops/" + shop + "/devices/" + UUID.randomUUID() + "/sellers")) {
            given().auth().oauth2(viewer).get(path).then().statusCode(403).body("error", equalTo("forbidden"));
        }
    }
}
