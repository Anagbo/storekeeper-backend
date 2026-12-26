package com.storekeeper.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The two command lines of {@code docs/auth.md}, each started as its own Java process on the packaged
 * application, so a library missing from the documented class path fails here. Skipped when
 * {@code target/quarkus-app} was never built ({@code mvnw package -DskipTests} builds it).
 * Assertion messages never hold the output: it has the temp PIN.
 */
@QuarkusTest
class SupportResetCommandLineTest {

    static final Pattern COMMAND = Pattern.compile(
            "(?m)^java -cp \"([^\"]+)\" (com\\.storekeeper\\.api\\.auth\\.SupportResetCommand)( --dry-run)?\\r?$");
    static final Pattern SHOWN_PIN = Pattern.compile("Temporary PIN \\(shown once\\): ([0-9]{6})(?![0-9])");
    static final Pattern ERROR_CLASS = Pattern.compile("[A-Za-z.]+(?:Error|Exception)\\b");

    /** A documented command: its class path as written, and whether it is the dry run. */
    record Documented(String classPath, String mainClass, boolean dryRun) {
    }

    record Result(int exit, String out, String err) {
    }

    final AuthClient client = new AuthClient();

    @TempDir
    Path temp;

    @Inject
    AgroalDataSource dataSource;

    @ConfigProperty(name = "quarkus.datasource.password")
    String databasePassword;

    @Test
    void theDocumentHasADryRunAndARealRunOnTheSameClassPath() throws IOException {
        assertEquals(documented(true).classPath(), documented(false).classPath());
    }

    @Test
    void theDocumentedDryRunWorksAndChangesNothing() throws Exception {
        AuthClient.Owner o = client.newOwner();
        String before = account(o);
        Result r = start(documented(true), o.phone);
        assertExitedWell(r);
        assertTrue(r.out().contains("DRY RUN: nothing was changed."), "no dry run message");
        assertFalse(SHOWN_PIN.matcher(r.out() + r.err()).find(), "a dry run shows a PIN");
        assertTrue(before.equals(account(o)), "a dry run changed the account");
    }

    @Test
    void theDocumentedRealRunResetsThePinAndShowsItOnceAndNeverLogsIt() throws Exception {
        AuthClient.Owner o = client.newOwner();
        Result r = start(documented(false), o.phone, "yes");
        assertExitedWell(r);
        Matcher shown = SHOWN_PIN.matcher(r.out());
        assertTrue(shown.find(), "no temporary PIN shown");
        String pin = shown.group(1);
        assertEquals(2, r.out().split(pin, -1).length, "the temporary PIN is shown exactly once");
        assertFalse(r.err().contains(pin), "the temporary PIN is in the error output, where logs go");
        client.login(o.phone, pin, o.deviceId).statusCode(403);
        client.login(o.phone, AuthClient.PIN, o.deviceId).statusCode(401);
    }

    // ---- helpers

    static Documented documented(boolean dryRun) throws IOException {
        List<Documented> found = new ArrayList<>();
        Matcher m = COMMAND.matcher(Files.readString(Path.of("docs/auth.md")));
        while (m.find()) {
            found.add(new Documented(m.group(1), m.group(2), m.group(3) != null));
        }
        assertEquals(2, found.size(), "commands in docs/auth.md");
        return found.stream().filter(d -> d.dryRun() == dryRun).findFirst().orElseThrow();
    }

    /** Runs the command as documented with these typed lines, against the test database. */
    Result start(Documented command, String... typed) throws Exception {
        assumeTrue(Files.isDirectory(Path.of("target/quarkus-app/app")),
                "target/quarkus-app is not built: run mvnw package -DskipTests first");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                // The command refuses to run without a terminal, and a test has none: these two give
                // it a console that reads a pipe. The class path stays as documented.
                "-Djdk.console=jdk.internal.le", "--patch-module", "jdk.internal.le=" + pipeConsole(),
                // The document is for Windows, where ; separates the folders.
                "-cp", command.classPath().replace(";", File.pathSeparator), command.mainClass());
        if (command.dryRun()) {
            builder.command().add(SupportResetCommand.DRY_RUN);
        }
        Map<String, String> env = builder.environment();
        try (Connection c = dataSource.getConnection()) {
            String url = c.getMetaData().getURL();
            assertTrue(url.startsWith("jdbc:postgresql://localhost:"), "not a local test database");
            env.put(SupportResetCommand.URL, url);
            env.put(SupportResetCommand.USER, c.getMetaData().getUserName());
            env.put(SupportResetCommand.PASSWORD, databasePassword);
        }
        Process process = builder.start();
        try {
            CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> read(process.getInputStream()));
            CompletableFuture<String> err = CompletableFuture.supplyAsync(() -> read(process.getErrorStream()));
            try (OutputStream in = process.getOutputStream()) {
                in.write((String.join("\n", typed) + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // It ended before reading: the exit code says why.
            }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the command did not end");
            return new Result(process.exitValue(), out.get(10, TimeUnit.SECONDS), err.get(10, TimeUnit.SECONDS));
        } finally {
            process.destroyForcibly();
        }
    }

    /** Compiles {@link #PIPE_CONSOLE} for this JDK; the folder of its class. */
    Path pipeConsole() throws IOException {
        Path source = Files.writeString(temp.resolve("JdkConsoleProviderImpl.java"), PIPE_CONSOLE);
        Path classes = Files.createDirectories(temp.resolve("console"));
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "--patch-module", "jdk.internal.le=" + temp, "-d", classes.toString(), source.toString());
        assertEquals(0, result, "the test's console does not compile on this JDK");
        return classes;
    }

    /** JDK 21's provider of consoles, on standard input and output instead of a terminal. */
    static final String PIPE_CONSOLE = """
            package jdk.internal.org.jline;

            import java.io.*;
            import java.nio.charset.Charset;
            import jdk.internal.io.*;

            public class JdkConsoleProviderImpl implements JdkConsoleProvider {
                public JdkConsole console(boolean isTTY, Charset charset) {
                    return new PipeConsole();
                }

                static class PipeConsole implements JdkConsole {
                    final BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
                    final PrintWriter out = new PrintWriter(System.out, true);

                    public PrintWriter writer() { return out; }
                    public Reader reader() { return in; }
                    public JdkConsole format(String f, Object... a) { out.format(f, a).flush(); return this; }
                    public JdkConsole printf(String f, Object... a) { return format(f, a); }
                    public String readLine(String f, Object... a) { format(f, a); return readLine(); }
                    public String readLine() {
                        try {
                            return in.readLine();
                        } catch (IOException e) {
                            throw new IOError(e);
                        }
                    }
                    public char[] readPassword(String f, Object... a) { return readLine(f, a).toCharArray(); }
                    public char[] readPassword() { return readLine().toCharArray(); }
                    public void flush() { out.flush(); }
                    public Charset charset() { return Charset.defaultCharset(); }
                }
            }
            """;

    static String read(InputStream in) {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void assertExitedWell(Result r) {
        Matcher error = ERROR_CLASS.matcher(r.err());
        assertEquals(0, r.exit(), "exit code; " + (error.find() ? error.group() : "no exception") + " in the error output");
    }

    String account(AuthClient.Owner o) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return Sql.one(c, "SELECT to_jsonb(u)::text AS row FROM app_user u WHERE u.id = ?",
                    rs -> rs.getString(1), SupportResetTest.userId(o));
        }
    }
}
