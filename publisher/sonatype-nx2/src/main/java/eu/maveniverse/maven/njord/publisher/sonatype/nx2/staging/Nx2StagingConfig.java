/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging;

import static java.util.Objects.requireNonNull;

import eu.maveniverse.maven.njord.shared.SessionConfig;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.ConfigUtils;

/**
 * Nexus 2 staging config, shared by all publishers that publish to Nexus 2.
 * <p>
 * Properties supported (<code>name</code> is the name of the publisher):
 * <ul>
 *     <li><code>njord.publisher.name.stagingMode</code> (alias <code>njord.stagingMode</code>) - "implicit" (plain deploy, Nexus selects staging repository) or "explicit" (publisher opens, uploads to and closes the staging repository) (def: depends on publisher)</li>
 *     <li><code>njord.publisher.name.stagingUrl</code> (alias <code>njord.stagingUrl</code>) - the base URL of Nexus (def: derived from release service URL)</li>
 *     <li><code>njord.publisher.name.stagingProfileId</code> (alias <code>njord.stagingProfileId</code>) - the staging profile ID (def: evaluated by Nexus)</li>
 *     <li><code>njord.publisher.name.stagingDescription</code> (alias <code>njord.stagingDescription</code>) - the staging repository description (def: "VOTE projectName version")</li>
 *     <li><code>njord.publisher.name.stagingClose</code> (alias <code>njord.stagingClose</code>) - should staging repository be closed after upload? (def: true)</li>
 *     <li><code>njord.publisher.name.waitForStatesTimeout</code> (alias <code>njord.waitForStatesTimeout</code>) - how long to wait for close in total (def: PT15M)</li>
 *     <li><code>njord.publisher.name.waitForStatesSleep</code> (alias <code>njord.waitForStatesSleep</code>) - how long to sleep between state checks (def: PT10S)</li>
 * </ul>
 */
public final class Nx2StagingConfig {
    public enum Mode {
        IMPLICIT,
        EXPLICIT
    }

    private static final String SERVICE_PATH = "/service/local/";

    private final String publisherName;
    private final Mode mode;
    private final String url;
    private final String profileId;
    private final String description;
    private final boolean close;
    private final Duration timeout;
    private final Duration sleep;

    public Nx2StagingConfig(String publisherName, SessionConfig sessionConfig, Mode defaultMode) {
        this.publisherName = requireNonNull(publisherName);
        requireNonNull(sessionConfig);
        this.mode = Mode.valueOf(
                string(sessionConfig, "stagingMode", defaultMode.name()).toUpperCase(Locale.ROOT));
        this.url = string(sessionConfig, "stagingUrl", null);
        this.profileId = string(sessionConfig, "stagingProfileId", null);
        this.description = string(sessionConfig, "stagingDescription", null);
        this.close = ConfigUtils.getBoolean(sessionConfig.effectiveProperties(), true, keyNames("stagingClose"));
        this.timeout = duration(sessionConfig, "waitForStatesTimeout", "PT15M");
        this.sleep = duration(sessionConfig, "waitForStatesSleep", "PT10S");
    }

    private String[] keyNames(String property) {
        return new String[] {"njord.publisher." + publisherName + "." + property, SessionConfig.KEY_PREFIX + property};
    }

    private String string(SessionConfig sessionConfig, String property, String defaultValue) {
        return ConfigUtils.getString(sessionConfig.effectiveProperties(), defaultValue, keyNames(property));
    }

    private Duration duration(SessionConfig sessionConfig, String property, String defaultValue) {
        Duration result = Duration.parse(string(sessionConfig, property, defaultValue));
        if (result.isNegative()) {
            throw new IllegalArgumentException(property + " cannot be negative");
        }
        return result;
    }

    public Mode mode() {
        return mode;
    }

    /**
     * Returns the Nexus base URL without trailing slash: the configured one, or one derived from release service
     * repository.
     */
    public String baseUrl(RemoteRepository releaseRepository) {
        String result = url;
        if (result == null) {
            int idx = releaseRepository.getUrl().indexOf(SERVICE_PATH);
            if (idx < 0) {
                throw new IllegalStateException("Cannot derive Nexus base URL from " + releaseRepository.getUrl()
                        + "; set njord.publisher." + publisherName + ".stagingUrl");
            }
            result = releaseRepository.getUrl().substring(0, idx);
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    public Optional<String> profileId() {
        return Optional.ofNullable(profileId);
    }

    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    public boolean close() {
        return close;
    }

    public Duration timeout() {
        return timeout;
    }

    public Duration sleep() {
        return sleep;
    }
}
