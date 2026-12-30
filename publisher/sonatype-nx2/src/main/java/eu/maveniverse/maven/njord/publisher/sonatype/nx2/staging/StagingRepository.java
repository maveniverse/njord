/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging;

import static java.util.Objects.requireNonNull;

import java.util.Optional;

/**
 * State of a Nexus 2 staging repository, as reported by server.
 */
public final class StagingRepository {
    private final String type;
    private final boolean transitioning;
    private final String uri;

    public StagingRepository(String type, boolean transitioning, String uri) {
        this.type = requireNonNull(type);
        this.transitioning = transitioning;
        this.uri = uri;
    }

    /**
     * The state of repository: "open", "closed" or "released".
     */
    public String type() {
        return type;
    }

    /**
     * Is there an operation (ie. close) in progress on this repository?
     */
    public boolean transitioning() {
        return transitioning;
    }

    /**
     * The URI where repository content is accessible.
     */
    public Optional<String> uri() {
        return Optional.ofNullable(uri);
    }
}
