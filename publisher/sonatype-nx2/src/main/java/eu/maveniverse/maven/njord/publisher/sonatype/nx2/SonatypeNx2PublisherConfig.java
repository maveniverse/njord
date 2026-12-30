/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2;

import eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging.Nx2StagingConfig;
import eu.maveniverse.maven.njord.shared.SessionConfig;
import eu.maveniverse.maven.njord.shared.impl.NjordRepositoryListener;
import eu.maveniverse.maven.njord.shared.publisher.PublisherConfigSupport;
import java.util.Locale;
import org.eclipse.aether.util.ConfigUtils;

/**
 * Sonatype NX2 config.
 */
public final class SonatypeNx2PublisherConfig extends PublisherConfigSupport {
    private final NjordRepositoryListener.Mode listenerMode;
    private final Nx2StagingConfig stagingConfig;

    public SonatypeNx2PublisherConfig(SessionConfig sessionConfig) {
        super(SonatypeNx2PublisherFactory.NAME, sessionConfig);

        this.listenerMode = NjordRepositoryListener.Mode.valueOf(ConfigUtils.getString(
                        sessionConfig.effectiveProperties(),
                        NjordRepositoryListener.Mode.AGGREGATED.name(),
                        keyNames("listenerMode"))
                .toUpperCase(Locale.ROOT));
        this.stagingConfig =
                new Nx2StagingConfig(SonatypeNx2PublisherFactory.NAME, sessionConfig, Nx2StagingConfig.Mode.IMPLICIT);
    }

    public NjordRepositoryListener.Mode listenerMode() {
        return listenerMode;
    }

    public Nx2StagingConfig stagingConfig() {
        return stagingConfig;
    }
}
