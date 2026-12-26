package com.storekeeper.api.auth;

import java.io.Console;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The support reset at a terminal ({@link SupportReset}; steps in {@code docs/auth.md}). A plain
 * main class in the server's jar, so it starts no server, runs no migration and needs no signing
 * key: only a database connection.
 *
 * <p>The address, user and password come only from the environment of the window it runs in. No
 * error prints them: a driver message can hold the address, so only the SQL state is shown.
 */
public final class SupportResetCommand {

    static final String URL = "QUARKUS_DATASOURCE_JDBC_URL";
    static final String USER = "QUARKUS_DATASOURCE_USERNAME";
    static final String PASSWORD = "QUARKUS_DATASOURCE_PASSWORD";
    static final String DRY_RUN = "--dry-run";

    private SupportResetCommand() {
    }

    public static void main(String[] args) {
        System.exit(start(args));
    }

    private static int start(String[] args) {
        boolean dryRun = args.length == 1 && args[0].equals(DRY_RUN);
        if (args.length > 0 && !dryRun) {
            // Not repeated back: someone may have typed a phone number or a password there.
            System.err.println("The only option is " + DRY_RUN + ". The phone number is asked for.");
            return 2;
        }
        Map<String, String> env = System.getenv();
        List<String> missing = missing(env);
        if (!missing.isEmpty()) {
            System.err.println("Set in this window first: " + String.join(", ", missing));
            return 2;
        }
        // Without a terminal the temporary PIN could end up in a file.
        Console console = System.console();
        if (console == null) {
            System.err.println("Run this in a terminal window (PowerShell), with no redirect or pipe.");
            return 2;
        }
        try (Connection c = DriverManager.getConnection(env.get(URL), env.get(USER), env.get(PASSWORD))) {
            SupportReset.run(c, dryRun, question -> console.readLine("%s", question),
                    line -> console.printf("%s%n", line));
            return 0;
        } catch (SQLException e) {
            System.err.println("Database error (SQL state " + e.getSQLState() + "). If no temporary PIN was shown, "
                    + "check the settings and run this again.");
            return 1;
        }
    }

    /** The names, never the values, of the settings that are not there. */
    static List<String> missing(Map<String, String> env) {
        List<String> out = new ArrayList<>();
        for (String name : List.of(URL, USER, PASSWORD)) {
            String value = env.get(name);
            if (value == null || value.isBlank()) {
                out.add(name);
            }
        }
        return out;
    }
}
