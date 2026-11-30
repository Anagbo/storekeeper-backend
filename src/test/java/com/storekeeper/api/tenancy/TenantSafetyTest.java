package com.storekeeper.api.tenancy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Tenant-safety rule: every query that touches {@code event} or {@code thing} must
 * be limited to one shop with a {@code shop_id} condition. {@code shop_id} comes from
 * the JWT, never from the request body.
 *
 * <p>What this checks today (plain JUnit, no database, no Docker):
 * <ol>
 *   <li>V1 creates {@code event} and {@code thing}, each with a {@code shop_id NOT NULL}
 *       column that references {@code shop}.</li>
 *   <li>A source scan: every Java string literal or text block in {@code src/main/java}
 *       that reads or writes {@code event} or {@code thing} (FROM, JOIN, UPDATE, INTO,
 *       DELETE FROM) also mentions {@code shop_id}. There are no such queries yet, so
 *       this passes trivially; it starts biting with the first repository.</li>
 *   <li>The scanner is proven against known good and bad samples, so a silent
 *       no-op scanner cannot pass.</li>
 * </ol>
 *
 * <p>Known gap: Panache or JPQL queries written against entity names and fields
 * (for example {@code Event.find("type", t)}) do not name the table, so the scan cannot
 * see them. When the entities arrive, add the Hibernate filter on {@code shop_id}
 * (design section 4) and extend this test to fail if an entity mapped to
 * {@code event} or {@code thing} lacks that filter.
 */
class TenantSafetyTest {

    private static final Path MAIN_JAVA = Path.of("src", "main", "java");
    private static final Path V1 = Path.of("src", "main", "resources", "db", "migration", "V1__core.sql");

    /** A string literal or a text block. */
    private static final Pattern JAVA_STRING =
            Pattern.compile("\"\"\"(.*?)\"\"\"|\"((?:[^\"\\\\\\n]|\\\\.)*)\"", Pattern.DOTALL);

    /** SQL that touches a tenant table. */
    private static final Pattern TOUCHES_TENANT_TABLE =
            Pattern.compile("\\b(from|join|update|into)\\s+(event|thing)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern HAS_SHOP_ID = Pattern.compile("\\bshop_id\\b", Pattern.CASE_INSENSITIVE);

    @Test
    void tenantTablesExistWithShopId() throws IOException {
        String sql = Files.readString(V1);
        for (String table : List.of("event", "thing")) {
            Matcher m = Pattern.compile("CREATE TABLE " + table + " \\((.*?)\\n\\);", Pattern.DOTALL).matcher(sql);
            assertTrue(m.find(), "V1 does not create table " + table);
            assertTrue(m.group(1).matches("(?s).*\\bshop_id\\s+uuid\\s+NOT NULL REFERENCES shop \\(id\\).*"),
                    table + ".shop_id must be NOT NULL and reference shop(id)");
        }
    }

    @Test
    void everyQueryOnEventOrThingFiltersByShopId() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN_JAVA)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                for (String query : unscopedQueries(Files.readString(file))) {
                    violations.add(file + ": " + query.strip());
                }
            }
        }
        assertEquals(List.of(), violations, "queries on event/thing without a shop_id condition");
    }

    @Test
    void scannerCatchesUnscopedQueriesAndAcceptsScopedOnes() {
        String source = """
                class Repo {
                    String bad1 = "SELECT * FROM event WHERE id = ?";
                    String bad2 = "update thing set data = ? where id = ?";
                    String good1 = "SELECT * FROM event WHERE shop_id = ? AND seq > ?";
                    String good2 = "DELETE FROM thing WHERE shop_id = :shopId AND id = :id";
                    String other = "SELECT * FROM device WHERE id = ?";
                    String prose = "an event happened";
                    String bad3 = \"""
                        SELECT e.* FROM shop s
                        JOIN event e ON e.id = s.id
                        \""";
                }
                """;
        List<String> found = unscopedQueries(source);
        assertEquals(3, found.size(), "found: " + found);
        assertTrue(found.get(0).contains("FROM event WHERE id"));
        assertTrue(found.get(1).contains("update thing"));
        assertTrue(found.get(2).contains("JOIN event"));
    }

    static List<String> unscopedQueries(String javaSource) {
        List<String> out = new ArrayList<>();
        Matcher m = JAVA_STRING.matcher(javaSource);
        while (m.find()) {
            String text = m.group(1) != null ? m.group(1) : m.group(2);
            if (TOUCHES_TENANT_TABLE.matcher(text).find() && !HAS_SHOP_ID.matcher(text).find()) {
                out.add(text);
            }
        }
        return out;
    }
}
