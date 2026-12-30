/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2;

import static java.util.Objects.requireNonNull;

import eu.maveniverse.maven.mima.extensions.mhc4.impl.MavenHttpClient4FactoryImpl;
import eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging.Nx2StagingClient;
import eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging.Nx2StagingConfig;
import eu.maveniverse.maven.njord.shared.NjordUtils;
import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.SessionConfig;
import eu.maveniverse.maven.njord.shared.impl.J8Utils;
import eu.maveniverse.maven.njord.shared.impl.NjordRepositoryListener;
import eu.maveniverse.maven.njord.shared.impl.store.ArtifactStoreDeployer;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherSupport;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;
import eu.maveniverse.maven.njord.shared.store.RepositoryMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.http.HttpHeaders;
import org.eclipse.aether.ConfigurationProperties;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.ConfigUtils;

public class SonatypeNx2Publisher extends ArtifactStorePublisherSupport {
    private static final String STAGING_URL_FILE = "staging-url.txt";
    private static final Duration STAGING_URL_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Resolver 2.x (Maven 3.10+) name of {@link ConfigurationProperties#USER_AGENT}, not known to MIMA HTTP client.
     */
    private static final String RESOLVER2_USER_AGENT = "aether.transport.http.userAgent";

    /**
     * Resolver 2.x (Maven 3.10+) name of {@link ConfigurationProperties#HTTP_HEADERS}.
     */
    private static final String RESOLVER2_HTTP_HEADERS = "aether.transport.http.headers";

    private final NjordRepositoryListener.Mode listenerMode;
    private final Nx2StagingConfig stagingConfig;

    public SonatypeNx2Publisher(
            Session session,
            RepositorySystem repositorySystem,
            String serviceName,
            String serviceDescription,
            RemoteRepository targetReleaseRepository,
            RemoteRepository targetSnapshotRepository,
            RemoteRepository serviceReleaseRepository,
            RemoteRepository serviceSnapshotRepository,
            ArtifactStoreRequirements artifactStoreRequirements,
            NjordRepositoryListener.Mode listenerMode,
            Nx2StagingConfig stagingConfig) {
        super(
                session,
                repositorySystem,
                serviceName,
                serviceDescription,
                targetReleaseRepository,
                targetSnapshotRepository,
                serviceReleaseRepository,
                serviceSnapshotRepository,
                artifactStoreRequirements);
        this.listenerMode = listenerMode;
        this.stagingConfig = requireNonNull(stagingConfig);
    }

    @Override
    protected void doPublish(ArtifactStore artifactStore) throws IOException {
        RemoteRepository repository = selectServiceRemoteRepositoryFor(artifactStore);
        boolean explicitStaging = stagingConfig.mode() == Nx2StagingConfig.Mode.EXPLICIT
                && artifactStore.repositoryMode() == RepositoryMode.RELEASE;
        if (session.config().dryRun()) {
            if (explicitStaging) {
                logger.info(
                        "Dry run; explicit staging at {}: profile '{}', description '{}', close {}",
                        stagingConfig.baseUrl(repository),
                        stagingConfig.profileId().orElse("(evaluated by server)"),
                        stagingDescription(artifactStore),
                        stagingConfig.close());
            }
            logger.info(
                    "Dry run; not publishing '{}' to '{}' service at {}",
                    artifactStore.name(),
                    name,
                    repository.getUrl());
            return;
        }
        if (explicitStaging) {
            publishExplicit(artifactStore, repository);
            return;
        }
        // handle auth redirection, if needed and
        // deploy as m-deploy-p would
        RemoteRepository publishingRepository =
                session.artifactPublisherRedirector().getPublishingRepository(repository, true);
        deploy(artifactStore, publishingRepository);
    }

    private void deploy(ArtifactStore artifactStore, RemoteRepository publishingRepository) throws IOException {
        logger.debug("Publishing '{}' to '{}' service at {}", artifactStore.name(), name, publishingRepository);
        new ArtifactStoreDeployer(
                        repositorySystem,
                        new DefaultRepositorySystemSession(session.config().session())
                                .setConfigProperty(NjordUtils.RESOLVER_SESSION_CONNECTOR_SKIP, true),
                        listenerMode,
                        publishingRepository,
                        true)
                .deploy(artifactStore);
    }

    /**
     * Opens a new staging repository, uploads store content into it and closes it. The staging repository is never
     * dropped, not even on failure: that is left to the user.
     */
    private void publishExplicit(ArtifactStore artifactStore, RemoteRepository repository) throws IOException {
        String baseUrl = stagingConfig.baseUrl(repository);
        String description = stagingDescription(artifactStore);
        deleteStagingUrlFile();
        RemoteRepository publishingRepository =
                session.artifactPublisherRedirector().getPublishingRepository(repository, true);
        try (Nx2StagingClient client = createStagingClient(repository, publishingRepository, baseUrl)) {
            String profileId = stagingProfileId(client, artifactStore);
            String repositoryId = client.start(profileId, description);
            logger.info("Opened staging repository {} (profile {}): {}", repositoryId, profileId, description);
            String url = baseUrl + "/content/repositories/" + repositoryId + "/";
            try {
                url = stagingRepositoryUrl(client, repositoryId, url);
                writeStagingUrlFile(url);
                deploy(
                        artifactStore,
                        new RemoteRepository.Builder(publishingRepository)
                                .setUrl(client.deployUrl(repositoryId))
                                .build());
                if (!stagingConfig.close()) {
                    logger.info("Staging repository {} left open: {}", repositoryId, url);
                    return;
                }
                logger.info(
                        "Closing staging repository {} (poll {}; timeout {})",
                        repositoryId,
                        stagingConfig.sleep(),
                        stagingConfig.timeout());
                client.finish(profileId, repositoryId, description);
                client.awaitClosed(repositoryId, stagingConfig.timeout(), stagingConfig.sleep());
                logger.info("Staging repository {} closed: {}", repositoryId, url);
            } catch (IOException | RuntimeException e) {
                logger.error("Publishing failed; check and drop staging repository {} manually: {}", repositoryId, url);
                throw e;
            }
        }
    }

    /**
     * The URL is informational only, so failure to get it from server is not a reason to fail publishing.
     */
    private String stagingRepositoryUrl(Nx2StagingClient client, String repositoryId, String defaultUrl) {
        try {
            return client.repository(repositoryId, STAGING_URL_TIMEOUT).uri().orElse(defaultUrl);
        } catch (IOException e) {
            logger.warn("Could not get URL of staging repository {}, assuming {}", repositoryId, defaultUrl, e);
            return defaultUrl;
        }
    }

    private Nx2StagingClient createStagingClient(
            RemoteRepository repository, RemoteRepository publishingRepository, String baseUrl) {
        @SuppressWarnings("unchecked")
        Map<String, String> headers = new HashMap<>((Map<String, String>) ConfigUtils.getMap(
                session.config().session(),
                Collections.emptyMap(),
                RESOLVER2_HTTP_HEADERS + "." + repository.getId(),
                ConfigurationProperties.HTTP_HEADERS + "." + repository.getId(),
                RESOLVER2_HTTP_HEADERS,
                ConfigurationProperties.HTTP_HEADERS));
        headers.putIfAbsent(
                HttpHeaders.USER_AGENT,
                ConfigUtils.getString(
                        session.config().session(),
                        ConfigurationProperties.DEFAULT_USER_AGENT,
                        RESOLVER2_USER_AGENT,
                        ConfigurationProperties.USER_AGENT));
        try (AuthenticationContext authContext =
                AuthenticationContext.forRepository(session.config().session(), publishingRepository)) {
            String username = authContext != null ? authContext.get(AuthenticationContext.USERNAME) : null;
            String password = authContext != null ? authContext.get(AuthenticationContext.PASSWORD) : null;
            if (username != null && password != null) {
                headers.put(
                        HttpHeaders.AUTHORIZATION,
                        "Basic "
                                + Base64.getEncoder()
                                        .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8)));
            }
        }
        // headers (hence credentials as well) would be sent to the redirect target too, whatever host it is
        return new Nx2StagingClient(
                new MavenHttpClient4FactoryImpl(repositorySystem)
                        .createDeploymentClient(session.config().session(), publishingRepository)
                        .disableRedirectHandling()
                        // factory creates new manager on each call, let it be closed along with the client
                        .setConnectionManagerShared(false)
                        .build(),
                baseUrl,
                headers);
    }

    private String stagingProfileId(Nx2StagingClient client, ArtifactStore artifactStore) throws IOException {
        if (stagingConfig.profileId().isPresent()) {
            return stagingConfig.profileId().orElseThrow(J8Utils.OET);
        }
        String hint = "; set njord.publisher." + name + ".stagingProfileId";
        Artifact artifact = profileArtifact(artifactStore)
                .orElseThrow(() -> new IllegalStateException(
                        "Cannot evaluate staging profile: store " + artifactStore.name() + " is empty" + hint));
        Map<String, String> profiles = client.evaluateProfiles(artifact);
        if (profiles.isEmpty()) {
            throw new IllegalStateException("No staging profile matches " + artifact + hint);
        }
        if (profiles.size() > 1) {
            throw new IllegalStateException(
                    "Multiple staging profiles match " + artifact + " (ID=name): " + profiles + hint);
        }
        return profiles.keySet().iterator().next();
    }

    /**
     * Returns the artifact to evaluate staging profile for: the origin project, or if store has none (ie. was created
     * without project), the stored artifact with shortest groupId and artifactId, as that is most likely the root.
     */
    private Optional<Artifact> profileArtifact(ArtifactStore artifactStore) throws IOException {
        Optional<Artifact> origin = artifactStore.originProjectArtifact();
        if (origin.isPresent()) {
            return origin;
        }
        return artifactStore.artifacts().stream()
                .min(Comparator.comparingInt((Artifact a) -> a.getGroupId().length())
                        .thenComparing(Artifact::getGroupId)
                        .thenComparingInt(a -> a.getArtifactId().length())
                        .thenComparing(Artifact::getArtifactId));
    }

    /**
     * Version always comes from the store, as current project may already be at next development version.
     */
    private String stagingDescription(ArtifactStore artifactStore) {
        return stagingConfig.description().orElseGet(() -> {
            Optional<Artifact> origin = artifactStore.originProjectArtifact();
            if (!origin.isPresent()) {
                return "VOTE " + artifactStore.name();
            }
            Artifact artifact = origin.orElseThrow(J8Utils.OET);
            String projectName = session.config()
                    .currentProject()
                    .filter(p -> artifact.getGroupId().equals(p.artifact().getGroupId())
                            && artifact.getArtifactId().equals(p.artifact().getArtifactId()))
                    .map(SessionConfig.CurrentProject::name)
                    .orElse(artifact.getArtifactId());
            return "VOTE " + projectName + " " + artifact.getVersion();
        });
    }

    private Optional<Path> stagingUrlFile() {
        return session.config()
                .currentProject()
                .map(p -> p.buildDirectory().resolve(name).resolve(STAGING_URL_FILE));
    }

    private void writeStagingUrlFile(String url) {
        stagingUrlFile().ifPresent(file -> {
            try {
                Files.createDirectories(file.getParent());
                Files.write(file, (url + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                logger.warn("Could not write staging repository URL to {}", file, e);
            }
        });
    }

    private void deleteStagingUrlFile() {
        stagingUrlFile().ifPresent(file -> {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                logger.warn("Could not delete {}", file, e);
            }
        });
    }
}
