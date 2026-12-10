/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.shared.impl;

import static java.util.Objects.requireNonNull;

import eu.maveniverse.maven.mima.extensions.mmr.ModelRequest;
import eu.maveniverse.maven.mima.extensions.mmr.ModelResponse;
import eu.maveniverse.maven.mima.extensions.mmr.internal.MavenModelReaderImpl;
import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.SessionConfig;
import eu.maveniverse.maven.njord.shared.impl.publisher.DefaultArtifactPublisherRedirector;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactPublisherRedirector;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisher;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherFactory;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreComparator;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreComparatorFactory;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreManager;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreMerger;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreTemplate;
import eu.maveniverse.maven.njord.shared.store.ArtifactStoreWriter;
import eu.maveniverse.maven.shared.core.component.CloseableConfigSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.apache.maven.model.Model;
import org.apache.maven.rtinfo.RuntimeInformation;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.RemoteRepository;

public class DefaultSession extends CloseableConfigSupport<SessionConfig> implements Session {
    private static final Method GET_INTENT;

    static {
        Method method;
        try {
            method = RemoteRepository.class.getMethod("getIntent");
        } catch (NoSuchMethodException e) {
            // Resolver 1.x does not expose repository intent.
            method = null;
        }
        GET_INTENT = method;
    }

    private final RuntimeInformation mavenRuntimeInformation;
    private final String sessionBoundStoresKey;
    private final Set<String> preExistingStores = ConcurrentHashMap.newKeySet();
    private final Map<String, ArtifactStore> sessionStoreHandles = new HashMap<>();
    private final Map<String, Integer> sessionStoreHandleRefs = new HashMap<>();
    private final InternalArtifactStoreManager internalArtifactStoreManager;
    private final ArtifactStoreWriter artifactStoreWriter;
    private final ArtifactStoreMerger artifactStoreMerger;
    private final ArtifactPublisherRedirector artifactPublisherRedirector;
    private final Map<String, ArtifactStorePublisher> artifactStorePublishers;
    private final Map<String, ArtifactStoreComparator> artifactStoreComparators;
    private final MavenModelReaderImpl mavenModelReader;

    public DefaultSession(
            SessionConfig sessionConfig,
            RepositorySystem repositorySystem,
            RuntimeInformation mavenRuntimeInformation,
            InternalArtifactStoreManager internalArtifactStoreManager,
            ArtifactStoreWriter artifactStoreWriter,
            ArtifactStoreMerger artifactStoreMerger,
            Map<String, ArtifactStorePublisherFactory> artifactStorePublisherFactories,
            Map<String, ArtifactStoreComparatorFactory> artifactStoreComparatorFactories,
            MavenModelReaderImpl mavenModelReader) {
        super(sessionConfig);
        requireNonNull(repositorySystem);
        this.mavenRuntimeInformation = requireNonNull(mavenRuntimeInformation);
        this.sessionBoundStoresKey = Session.class.getName() + "." + ArtifactStore.class + "." + UUID.randomUUID();
        this.internalArtifactStoreManager = requireNonNull(internalArtifactStoreManager);
        this.artifactStoreWriter = requireNonNull(artifactStoreWriter);
        this.artifactStoreMerger = requireNonNull(artifactStoreMerger);
        this.artifactPublisherRedirector = new DefaultArtifactPublisherRedirector(this, repositorySystem);
        Map<String, ArtifactStorePublisher> ap = new HashMap<>();
        for (Map.Entry<String, ArtifactStorePublisherFactory> entry : artifactStorePublisherFactories.entrySet()) {
            ap.put(entry.getKey(), entry.getValue().create(this));
        }
        this.artifactStorePublishers = Collections.unmodifiableMap(ap);
        Map<String, ArtifactStoreComparator> ac = new HashMap<>();
        for (Map.Entry<String, ArtifactStoreComparatorFactory> entry : artifactStoreComparatorFactories.entrySet()) {
            ac.put(entry.getKey(), entry.getValue().create(this));
        }
        this.artifactStoreComparators = Collections.unmodifiableMap(ac);
        this.mavenModelReader = requireNonNull(mavenModelReader);

        logger.info("Njord {} session created", sessionConfig.version());
        if (logger.isDebugEnabled()) {
            logger.debug(
                    "Running on Java {} {}",
                    System.getProperty("java.version", "n/a"),
                    System.getProperty("java.vendor", "n/a"));
            logger.debug("Running in Maven {}", this.mavenRuntimeInformation.getMavenVersion());
            logger.debug("Loaded publishers");
            this.artifactStorePublishers.keySet().forEach(k -> logger.debug("* {}", k));
            logger.debug("Loaded comparators");
            this.artifactStoreComparators.keySet().forEach(k -> logger.debug("* {}", k));
        }
    }

    @Override
    public SessionConfig config() {
        return config;
    }

    @Override
    public ArtifactStoreManager artifactStoreManager() {
        checkClosed();
        return internalArtifactStoreManager;
    }

    @Override
    public ArtifactStoreWriter artifactStoreWriter() {
        checkClosed();
        return artifactStoreWriter;
    }

    @Override
    public ArtifactStoreMerger artifactStoreMerger() {
        checkClosed();
        return artifactStoreMerger;
    }

    @Override
    public ArtifactPublisherRedirector artifactPublisherRedirector() {
        checkClosed();
        return artifactPublisherRedirector;
    }

    @Override
    public Collection<ArtifactStorePublisher> availablePublishers() {
        checkClosed();
        return artifactStorePublishers.values();
    }

    @Override
    public Collection<ArtifactStoreComparator> availableComparators() {
        checkClosed();
        return artifactStoreComparators.values();
    }

    @Override
    public Optional<Model> readEffectiveModel(Artifact artifact, List<RemoteRepository> remoteRepositories) {
        requireNonNull(artifact);
        requireNonNull(remoteRepositories);
        checkClosed();

        try {
            ModelResponse response = mavenModelReader.readModel(
                    config.session(),
                    ModelRequest.builder()
                            .setArtifact(artifact)
                            .setRepositories(remoteRepositories)
                            .setRequestContext("njord")
                            .build());
            return Optional.ofNullable(response.getEffectiveModel());
        } catch (Exception e) {
            logger.warn("Could not read effective model: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public ArtifactStoreTemplate selectSessionArtifactStoreTemplate(String uri) {
        requireNonNull(uri);
        checkClosed();
        try {
            if (!uri.contains(":")) {
                if (uri.isEmpty()) {
                    // empty -> default IF project is available
                    if (config.currentProject().isPresent()) {
                        return internalArtifactStoreManager.defaultTemplate(
                                config.currentProject().orElseThrow(J8Utils.OET).repositoryMode());
                    } else {
                        throw new IllegalStateException(
                                "No project present, cannot deduce repository mode: specify template explicitly as `njord:template:<TEMPLATE>`");
                    }
                } else {
                    // non-empty -> template name
                    return selectTemplate(uri);
                }
            } else if (uri.startsWith("template:")) {
                // template:xxx
                return selectTemplate(uri.substring(9));
            } else if (uri.startsWith("store:")) {
                // store:xxx
                try (ArtifactStore artifactStore = internalArtifactStoreManager
                        .selectArtifactStore(uri.substring(6))
                        .orElseThrow(J8Utils.OET)) {
                    return artifactStore.template();
                }
            } else {
                throw new IllegalArgumentException("Invalid repository URI: " + uri);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean handleRemoteRepository(RemoteRepository repository) {
        requireNonNull(repository);
        checkClosed();
        Optional<Boolean> deploymentIntent = hasDeploymentIntent(repository);
        if (deploymentIntent.isPresent() && !deploymentIntent.get()) {
            logger.debug("Remote repository {} has no deployment intent, do not handle with Njord", repository.getId());
            return false;
        }
        if (mavenRuntimeInformation.isMavenVersion("[4.0.0-rc-5,4.0.0-rc-5]")) {
            // BEGIN: workaround for Maven 4.0.0-rc-5 (only)
            // IF: repoId is in form '[some string]-hex' (hex part is 40 char long; sha1)
            // THEN: chop it off, and check if "some string" ID repo is already present
            if (repository.getId().length() > 41
                    && repository
                            .getId()
                            .substring(repository.getId().length() - 41)
                            .matches("-[0-9a-f]+")) {
                String id = repository.getId().substring(0, repository.getId().length() - 41);
                return getSessionBoundStores().keySet().stream().noneMatch(r -> id.equals(r.getId()));
            }
            // END: workaround for Maven 4.0.0-rc-5 (only)
        }
        // resolution repositories (that are not deployment targets as well) are never handled; redirecting them
        // (ie. same ID used for resolution and distribution) would make resolution use an empty store
        if (!repository.getUrl().startsWith(SessionConfig.NAME + ":")
                && config.allRemoteRepositories().stream().anyMatch(r -> sameRepository(r, repository))) {
            return config.currentProject()
                    .map(p -> p.distributionManagementRepositories().values().stream()
                            .anyMatch(r -> sameRepository(r, repository)))
                    .orElse(false);
        }
        return true;
    }

    static Optional<Boolean> hasDeploymentIntent(RemoteRepository repository) {
        if (GET_INTENT == null) {
            return Optional.empty();
        }
        try {
            Object intent = GET_INTENT.invoke(repository);
            if (intent instanceof Enum<?>) {
                String name = ((Enum<?>) intent).name();
                return Optional.of("DEPLOYMENT".equals(name) || "BARE".equals(name));
            }
            return Optional.of(false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read remote repository intent", e);
        }
    }

    private static boolean sameRepository(RemoteRepository r1, RemoteRepository r2) {
        return Objects.equals(r1.getId(), r2.getId())
                && Objects.equals(stripSlash(r1.getUrl()), stripSlash(r2.getUrl()));
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    @Override
    public ArtifactStore getOrCreateSessionArtifactStore(RemoteRepository repository, String uri) {
        requireNonNull(repository);
        requireNonNull(uri);
        checkClosed();
        ConcurrentMap<RemoteRepository, String> sessionBoundStores = getSessionBoundStores();
        String storeName = sessionBoundStores.computeIfAbsent(repository, r -> {
            try {
                String artifactStoreName;
                boolean isNewArtifactStore = true;
                if (!uri.contains(":")) {
                    if (uri.isEmpty()) {
                        // empty -> default IF project is available
                        if (config.currentProject().isPresent()) {
                            artifactStoreName = createUsingTemplate(internalArtifactStoreManager
                                    .defaultTemplate(config.currentProject()
                                            .orElseThrow(J8Utils.OET)
                                            .repositoryMode())
                                    .name());
                        } else {
                            throw new IllegalStateException(
                                    "No project present, cannot deduce repository mode: specify template explicitly as `njord:template:<TEMPLATE>`");
                        }
                    } else {
                        // non-empty -> template name
                        artifactStoreName = createUsingTemplate(uri);
                    }
                } else if (uri.startsWith("template:")) {
                    // template:xxx
                    artifactStoreName = createUsingTemplate(uri.substring(9));
                } else if (uri.startsWith("store:")) {
                    isNewArtifactStore = false;
                    // store:xxx
                    artifactStoreName = uri.substring(6);
                    Optional<ArtifactStore> existingStore =
                            internalArtifactStoreManager.selectArtifactStore(artifactStoreName);
                    if (!existingStore.isPresent()) {
                        throw new IllegalArgumentException("Non existing store: " + artifactStoreName);
                    }
                    existingStore.orElseThrow(J8Utils.OET).close();
                } else {
                    throw new IllegalArgumentException("Invalid repository URI: " + uri);
                }
                if (!isNewArtifactStore) {
                    preExistingStores.add(artifactStoreName);
                } else {
                    logger.info("Created Njord artifact store {} for remote repository {}", artifactStoreName, r);
                }
                return artifactStoreName;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        // one handle per store: multiple open handles would prevent exclusive lock needed for writes
        // handle is closed when last user releases it, as open handle prevents ie. rename on Windows
        synchronized (sessionStoreHandles) {
            ArtifactStore handle = sessionStoreHandles.get(storeName);
            if (handle == null) {
                try {
                    handle = internalArtifactStoreManager
                            .selectArtifactStore(storeName)
                            .orElseThrow(J8Utils.OET);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                sessionStoreHandles.put(storeName, handle);
            }
            sessionStoreHandleRefs.merge(storeName, 1, Integer::sum);
            return handle;
        }
    }

    @Override
    public void releaseSessionArtifactStore(ArtifactStore artifactStore) {
        requireNonNull(artifactStore);
        synchronized (sessionStoreHandles) {
            String storeName = artifactStore.name();
            if (sessionStoreHandles.get(storeName) != artifactStore) {
                return; // already closed (ie. session stores dropped)
            }
            if (sessionStoreHandleRefs.merge(storeName, -1, Integer::sum) > 0) {
                return;
            }
            sessionStoreHandleRefs.remove(storeName);
            sessionStoreHandles.remove(storeName);
            closeSessionStoreHandle(artifactStore);
        }
    }

    private void closeSessionStoreHandles() {
        synchronized (sessionStoreHandles) {
            sessionStoreHandles.values().forEach(this::closeSessionStoreHandle);
            sessionStoreHandles.clear();
            sessionStoreHandleRefs.clear();
        }
    }

    private void closeSessionStoreHandle(ArtifactStore artifactStore) {
        try {
            artifactStore.close();
        } catch (IOException e) {
            logger.warn("Could not close session bound ArtifactStore {}", artifactStore.name(), e);
        }
    }

    private ArtifactStoreTemplate selectTemplate(String templateName) {
        List<ArtifactStoreTemplate> templates = internalArtifactStoreManager.listTemplates().stream()
                .filter(t -> t.name().equals(templateName))
                .collect(Collectors.toList());
        if (templates.size() != 1) {
            throw new IllegalArgumentException("Unknown template: " + templateName);
        } else {
            ArtifactStoreTemplate template = templates.get(0);
            if (config.prefix().isPresent()) {
                template = template.withPrefix(config.prefix().orElseThrow(J8Utils.OET));
            }
            return template;
        }
    }

    private String createUsingTemplate(String templateName) throws IOException {
        try (ArtifactStore artifactStore = internalArtifactStoreManager.createArtifactStore(
                selectTemplate(templateName),
                config.currentProject().isPresent()
                        ? config.currentProject().orElseThrow(J8Utils.OET).artifact()
                        : null)) {
            return artifactStore.name();
        }
    }

    @Override
    public Collection<String> sessionArtifactStoreNames() {
        checkClosed();
        return Collections.unmodifiableCollection(getSessionBoundStores().values());
    }

    @Override
    public int publishSessionArtifactStores() throws IOException {
        checkClosed();
        ConcurrentMap<RemoteRepository, String> sessionBoundStores = getSessionBoundStores();
        if (sessionBoundStores.isEmpty()) {
            return 0;
        }
        AtomicInteger result = new AtomicInteger(0);
        Optional<String> pno = artifactPublisherRedirector.getArtifactStorePublisherName();
        if (pno.isPresent()) {
            String publisherName = pno.orElseThrow(J8Utils.OET);
            Optional<ArtifactStorePublisher> po = selectArtifactStorePublisher(publisherName);
            if (po.isPresent()) {
                ArtifactStorePublisher p = po.orElseThrow(J8Utils.OET);
                for (String storeName : sessionBoundStores.values()) {
                    logger.info("Publishing {} with {}", storeName, publisherName);
                    try (ArtifactStore as = internalArtifactStoreManager
                            .selectArtifactStore(storeName)
                            .orElseThrow(J8Utils.OET)) {
                        if (!as.isEmpty()) {
                            p.publish(as);
                            result.addAndGet(1);
                        } else {
                            logger.warn("Skipping publishing of empty artifact store {}", storeName);
                        }
                    }
                }
            } else {
                throw new IllegalArgumentException("Publisher not found: " + publisherName);
            }
        } else {
            throw new IllegalStateException("Publisher name was not specified nor could be discovered");
        }
        return result.get();
    }

    @Override
    public int dropSessionArtifactStores() {
        checkClosed();
        closeSessionStoreHandles();
        ConcurrentMap<RemoteRepository, String> sessionBoundStores = getSessionBoundStores();
        if (sessionBoundStores.isEmpty()) {
            return 0;
        }
        AtomicInteger result = new AtomicInteger(0);
        for (String storeName : sessionBoundStores.values()) {
            if (preExistingStores.contains(storeName)) {
                // not created in this session: never drop it
                continue;
            }
            try {
                if (internalArtifactStoreManager.dropArtifactStore(storeName)) {
                    result.addAndGet(1);
                }
            } catch (IOException e) {
                logger.warn("Could not drop session bound ArtifactStore with name {}", storeName, e);
            }
        }
        return result.get();
    }

    @Override
    protected void doClose() throws IOException {
        closeSessionStoreHandles();
        internalArtifactStoreManager.close();
    }

    /**
     * Returns map of "Njord URI" to "storeName" that were created in current session.
     */
    @SuppressWarnings("unchecked")
    private ConcurrentMap<RemoteRepository, String> getSessionBoundStores() {
        return (ConcurrentHashMap<RemoteRepository, String>)
                config.session().getData().computeIfAbsent(sessionBoundStoresKey, ConcurrentHashMap::new);
    }
}
