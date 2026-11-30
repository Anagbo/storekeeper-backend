package com.storekeeper.api;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Properties;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/v1/version")
public class VersionResource {

    public record VersionInfo(String app, String quarkus) {
    }

    /** Read once from the quarkus-core jar's Maven metadata. */
    static final String QUARKUS_VERSION = readQuarkusVersion();

    @ConfigProperty(name = "quarkus.application.version")
    String appVersion;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public VersionInfo version() {
        return new VersionInfo(appVersion, QUARKUS_VERSION);
    }

    private static String readQuarkusVersion() {
        String resource = "/META-INF/maven/io.quarkus/quarkus-core/pom.properties";
        try (InputStream in = io.quarkus.runtime.Quarkus.class.getResourceAsStream(resource)) {
            if (in == null) {
                return "unknown";
            }
            Properties p = new Properties();
            p.load(in);
            return p.getProperty("version", "unknown");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
