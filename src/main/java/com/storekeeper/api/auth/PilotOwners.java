package com.storekeeper.api.auth;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Who may register a shop during the pilot (audit S-1, S-5): only owner phones listed in
 * {@code PILOT_OWNER_PHONES}, a comma-separated list read at startup and normalised with
 * {@link Phones#normalise} like every number the app sends. The app sends international numbers
 * ({@code +233...}), so the list should hold them in that form; spaces and dashes are fine.
 *
 * <p>An empty or missing list closes registration, unless
 * {@code storekeeper.registration.open-without-allowlist} is true, which only the dev and test
 * profile files set. Salespersons are not affected: owners add them as before.
 *
 * <p>Never logs a full number ({@link Phones#mask}).
 */
@ApplicationScoped
public class PilotOwners {

    private static final Logger LOG = Logger.getLogger(PilotOwners.class);

    /** {@code PILOT_OWNER_PHONES}. */
    @ConfigProperty(name = "pilot.owner-phones")
    Optional<String> listed;

    /** True only in the dev and test profiles: with no list, anyone may register. */
    @ConfigProperty(name = "storekeeper.registration.open-without-allowlist", defaultValue = "false")
    boolean openWithoutList;

    private Set<String> phones;

    @PostConstruct
    void load() {
        phones = parse(listed.orElse(""));
    }

    void onStart(@Observes StartupEvent ev) {
        if (!phones.isEmpty()) {
            LOG.infof("registration open to %d pilot owner numbers (%s)", phones.size(),
                    String.join(", ", phones.stream().map(Phones::mask).toList()));
        } else if (openWithoutList) {
            LOG.info("registration open to any number: no PILOT_OWNER_PHONES (dev and test only)");
        } else {
            LOG.warn("registration closed: PILOT_OWNER_PHONES is empty");
        }
    }

    /** True when {@code phone} (already normalised) may register a shop. */
    public boolean mayRegister(String phone) {
        return phones.isEmpty() ? openWithoutList : phones.contains(phone);
    }

    /** The normalised numbers of a comma-separated list; entries that are not phone numbers are left out. */
    static Set<String> parse(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String entry : raw.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            String phone = Phones.normalise(entry.strip());
            if (phone == null) {
                LOG.warnf("PILOT_OWNER_PHONES entry %s is not a phone number: left out", Phones.mask(entry.strip()));
                continue;
            }
            if (!phone.startsWith("+")) {
                LOG.warnf("PILOT_OWNER_PHONES entry %s is not in international form (+233...): the app sends that"
                        + " form, so this entry will not match", Phones.mask(phone));
            }
            out.add(phone);
        }
        return Set.copyOf(out);
    }
}
