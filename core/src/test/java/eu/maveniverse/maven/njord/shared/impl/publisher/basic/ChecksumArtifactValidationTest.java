/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.shared.impl.publisher.basic;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.maveniverse.maven.njord.shared.impl.publisher.signature.ArtifactSignatureValidator;
import eu.maveniverse.maven.njord.shared.impl.publisher.signature.GpgSignatureType;
import eu.maveniverse.maven.njord.shared.publisher.spi.Validator;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;
import java.io.IOException;
import java.util.Collections;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.internal.impl.checksum.Sha1ChecksumAlgorithmFactory;
import org.junit.jupiter.api.Test;

/**
 * Checksums deployed as artifacts, like {@code source-release.zip.sha512} of ASF releases.
 */
public class ChecksumArtifactValidationTest extends ValidatorTestSupport {
    @Test
    void checksumIsNotRequiredForChecksum() throws IOException {
        for (String extension : new String[] {"zip.md5", "zip.sha1", "zip.sha256", "zip.sha512", "tar.gz.sha512"}) {
            assertEquals(0, errors(checksumValidator(), extension), extension);
        }
        assertEquals(1, errors(checksumValidator(), "zip"));
    }

    @Test
    void signatureIsNotRequiredForChecksum() throws IOException {
        for (String extension : new String[] {"zip.md5", "zip.sha1", "zip.sha256", "zip.sha512", "tar.gz.sha512"}) {
            assertEquals(0, errors(signatureValidator(), extension), extension);
        }
        assertEquals(1, errors(signatureValidator(), "zip"));
    }

    private Validator checksumValidator() {
        return new ArtifactChecksumValidator(
                "test",
                checksumAlgorithmFactorySelector,
                Collections.singletonList(new Sha1ChecksumAlgorithmFactory()),
                Collections.emptyList());
    }

    private Validator signatureValidator() {
        return new ArtifactSignatureValidator(
                "test",
                checksumAlgorithmFactorySelector,
                Collections.singletonList(new GpgSignatureType()),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList());
    }

    private int errors(Validator validator, String extension) throws IOException {
        // content is irrelevant
        Artifact artifact =
                new DefaultArtifact("org.foo", "bar", "source-release", extension, "1.0").setFile(withClasses.toFile());
        ArtifactStore store = artifactStore(njordRemoteRepository(), artifact);
        TestValidationContext context = new TestValidationContext("test");
        try (Validator subject = validator) {
            subject.validate(store, artifact, context);
        }
        return context.error().size();
    }
}
