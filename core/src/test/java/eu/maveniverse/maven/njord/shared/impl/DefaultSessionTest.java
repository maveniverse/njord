/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.shared.impl;

import java.lang.reflect.Method;
import java.util.Optional;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class DefaultSessionTest {
    @Test
    void bareRepositoryIsPotentialDeploymentIntent() {
        RemoteRepository repository =
                new RemoteRepository.Builder("repo", "default", "https://example.org/repo").build();
        try {
            RemoteRepository.class.getMethod("getIntent");
            Assertions.assertEquals(Optional.of(true), DefaultSession.hasDeploymentIntent(repository));
        } catch (NoSuchMethodException e) {
            Assertions.assertEquals(Optional.empty(), DefaultSession.hasDeploymentIntent(repository));
        }
    }

    @Test
    void detectsDeploymentIntent() throws Exception {
        Method getIntent;
        try {
            getIntent = RemoteRepository.class.getMethod("getIntent");
        } catch (NoSuchMethodException e) {
            Assumptions.assumeTrue(false, "Repository intent requires Resolver 2");
            return;
        }
        Method setIntent = RemoteRepository.Builder.class.getMethod("setIntent", getIntent.getReturnType());
        RemoteRepository.Builder builder = new RemoteRepository.Builder("repo", "default", "https://example.org/repo");
        boolean foundDeployment = false;
        boolean foundBare = false;
        boolean foundResolution = false;
        for (Object intent : getIntent.getReturnType().getEnumConstants()) {
            String name = ((Enum<?>) intent).name();
            setIntent.invoke(builder, intent);
            Assertions.assertEquals(
                    Optional.of("DEPLOYMENT".equals(name) || "BARE".equals(name)),
                    DefaultSession.hasDeploymentIntent(builder.build()));
            foundDeployment |= "DEPLOYMENT".equals(name);
            foundBare |= "BARE".equals(name);
            foundResolution |= "RESOLUTION".equals(name);
        }
        Assertions.assertTrue(foundDeployment);
        Assertions.assertTrue(foundBare);
        Assertions.assertTrue(foundResolution);
    }
}
