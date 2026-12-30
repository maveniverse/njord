/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.maveniverse.maven.mima.context.Context;
import eu.maveniverse.maven.mima.context.ContextOverrides;
import eu.maveniverse.maven.mima.context.Runtimes;
import eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging.Nx2StagingConfig;
import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.SessionConfig;
import eu.maveniverse.maven.njord.shared.impl.NjordRepositoryListener;
import eu.maveniverse.maven.njord.shared.impl.publisher.DefaultArtifactPublisherRedirector;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisher.PublishFailedException;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;
import eu.maveniverse.maven.njord.shared.store.RepositoryMode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.Authentication;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests against a fake Nexus 2, that has responses shaped as ones of repository.apache.org.
 */
class SonatypeNx2PublisherTest {
    private static final String NAME = "test-nx2";
    private static final String STAGING = "/service/local/staging";
    private static final String REPO_ID = "orgacme-1001";
    private static final String REPO_URI = "https://nexus.example.org/content/repositories/" + REPO_ID;
    private static final String START = "POST " + STAGING + "/profiles/p1/start";
    private static final String FINISH = "POST " + STAGING + "/profiles/p1/finish";

    // special values of pollFailures
    private static final int DROP_CONNECTION = -1;
    private static final int HANG = -2;

    @TempDir
    Path tmp;

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final Map<String, String> bodies = new HashMap<>();
    private final Map<String, String> properties = new HashMap<>();
    private final Map<String, Object> sessionProperties = new HashMap<>();
    private final Map<String, String> userAgents = new HashMap<>();
    private final Map<String, String> customHeaders = new HashMap<>();

    // server behavior
    private String profiles = "{\"data\":[{\"id\":\"p1\",\"name\":\"org.acme\"}]}";
    private String afterFinish = "closed";
    private String activity = "[{\"name\":\"open\",\"events\":[]}]";
    private int uploadStatus = 201;
    private int finishStatus = 201;
    private int urlStatus = 200;
    private String redirectTo;
    private int pendingPolls = 1;
    private final Queue<Integer> pollFailures = new ConcurrentLinkedQueue<>();
    private final CountDownLatch hang = new CountDownLatch(1);

    private volatile boolean finished;

    // client state
    private SessionConfig.CurrentProject project;
    private RepositoryMode mode = RepositoryMode.RELEASE;
    private Artifact origin = new DefaultArtifact("org.acme:app:pom:1.0");
    private List<String> stored = Collections.singletonList("org.acme:app");
    private boolean dryRun;
    private String password = "secret";

    @BeforeEach
    void start() throws IOException {
        project = project("org.acme:app:pom:1.1-SNAPSHOT", "Acme App");
        properties.put("njord.stagingMode", "explicit");
        properties.put("njord.waitForStatesSleep", "PT0.01S");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void explicitOpensUploadsAndCloses() throws IOException {
        Files.createDirectories(urlFile().getParent());
        Files.write(urlFile(), "stale".getBytes(StandardCharsets.UTF_8));

        publish();

        assertTrue(requests.contains("GET " + STAGING + "/profile_evaluate?t=maven2&g=org.acme&a=app&v=1.0"));
        assertTrue(requests.contains(
                "PUT " + STAGING + "/deployByRepositoryId/" + REPO_ID + "/org/acme/app/1.0/app-1.0.pom"));
        assertTrue(requests.indexOf(START) < requests.indexOf(FINISH));
        assertNotDropped();
        assertEquals("VOTE Acme App 1.0", sent(START).getString("description"));
        assertEquals(REPO_ID, sent(FINISH).getString("stagedRepositoryId"));
        assertEquals("VOTE Acme App 1.0", sent(FINISH).getString("description"));
        assertEquals(REPO_URI + "\n", urlFileContent());
    }

    @Test
    void userAgentOfMavenIsSent() throws IOException {
        // Maven 3.9 (Resolver 1.x) and Maven 3.10+ (Resolver 2.x)
        for (String key : new String[] {"aether.connector.userAgent", "aether.transport.http.userAgent"}) {
            sessionProperties.clear();
            sessionProperties.put(key, "Apache-Maven/" + key);
            publish();
            assertEquals("Apache-Maven/" + key, userAgents.get(START));
            assertEquals("Apache-Maven/" + key, userAgents.get(FINISH));
        }
    }

    @Test
    void customHeadersAreSent() throws IOException {
        // Maven 3.9 (Resolver 1.x) and Maven 3.10+ (Resolver 2.x)
        for (String key : new String[] {"aether.connector.http.headers", "aether.transport.http.headers"}) {
            for (String suffix : new String[] {"", ".nx2"}) {
                sessionProperties.clear();
                sessionProperties.put(key + suffix, Collections.singletonMap("X-Custom", key + suffix));
                publish();
                assertEquals(key + suffix, customHeaders.get(START));
                assertEquals(key + suffix, customHeaders.get(FINISH));
            }
        }
    }

    @Test
    void implicitUsesServiceUrlOnly() throws IOException {
        properties.remove("njord.stagingMode");
        publish();
        assertPlainDeploy("/deploy/maven2/org/acme/app/");
    }

    @Test
    void snapshotIsNotStaged() throws IOException {
        mode = RepositoryMode.SNAPSHOT;
        publish();
        assertPlainDeploy("/snapshots/org/acme/app/");
    }

    private void assertPlainDeploy(String prefix) {
        assertFalse(requests.isEmpty());
        assertTrue(requests.stream().allMatch(r -> r.contains(prefix)), requests::toString);
        assertFalse(Files.exists(urlFile()));
    }

    @Test
    void dryRunDoesNothing() throws IOException {
        Files.createDirectories(urlFile().getParent());
        Files.write(urlFile(), "previous".getBytes(StandardCharsets.UTF_8));
        dryRun = true;
        publish();
        assertTrue(requests.isEmpty(), requests::toString);
        assertEquals("previous", urlFileContent());
    }

    @Test
    void noOrMultipleProfilesFail() {
        profiles = "{\"data\":[]}";
        assertTrue(assertThrows(IllegalStateException.class, this::publish)
                .getMessage()
                .contains("stagingProfileId"));
        profiles = "{\"data\":[{\"id\":\"p1\",\"name\":\"one\"},{\"id\":\"p2\",\"name\":\"two\"}]}";
        String message =
                assertThrows(IllegalStateException.class, this::publish).getMessage();
        assertTrue(message.contains("p1=one") && message.contains("p2=two"), message);
        assertFalse(requests.contains(START));
    }

    @Test
    void configuredProfileIsNotEvaluated() throws IOException {
        properties.put("njord.publisher." + NAME + ".stagingProfileId", "p1");
        publish();
        assertTrue(requests.stream().noneMatch(r -> r.contains("profile_evaluate")));
        assertTrue(requests.contains(START));
    }

    @Test
    void wrongCredentialsFail() {
        password = "wrong";
        assertTrue(assertThrows(IOException.class, this::publish).getMessage().contains("401"));
        assertFalse(requests.contains(START));
    }

    @Test
    void redirectIsNotFollowed() {
        redirectTo = "/elsewhere";
        assertTrue(assertThrows(IOException.class, this::publish).getMessage().contains("302"));
        assertTrue(requests.stream().noneMatch(r -> r.contains(redirectTo)), requests::toString);
    }

    @Test
    void ruleFailureFailsAndKeepsRepository() throws IOException {
        failRules();
        String message =
                assertThrows(PublishFailedException.class, this::publish).getMessage();
        assertTrue(message.contains("Requires one-of SHA-1: /org/apache/maven/test/"), message);
        assertTrue(message.contains("Missing Signature"), message);
        assertNotDropped();
        assertEquals(REPO_URI + "\n", urlFileContent());
    }

    @Test
    void uploadFailureKeepsRepositoryOpen() throws IOException {
        uploadStatus = 400;
        assertThrows(IOException.class, this::publish);
        assertFalse(requests.contains(FINISH));
        assertNotDropped();
        assertEquals(REPO_URI + "\n", urlFileContent());
    }

    private void assertNotDropped() {
        assertTrue(requests.stream().noneMatch(r -> r.contains("drop")), requests::toString);
    }

    @Test
    void timeoutKeepsRepository() throws IOException {
        // neither closed nor failed: close did not begin yet
        afterFinish = "open";
        pendingPolls = 0;
        properties.put("njord.waitForStatesTimeout", "PT0.1S");
        // must not sleep past timeout
        properties.put("njord.waitForStatesSleep", "PT1M");
        assertTimeout(
                Duration.ofSeconds(30),
                () -> assertTrue(assertThrows(IOException.class, this::publish)
                        .getMessage()
                        .contains("Timeout")));
        assertNotDropped();
        assertEquals(REPO_URI + "\n", urlFileContent());
    }

    @Test
    void failuresAreToleratedWhileWaiting() throws IOException {
        pollFailures.addAll(Arrays.asList(502, DROP_CONNECTION, 500));
        publish();
        assertTrue(pollFailures.isEmpty());
    }

    @Test
    void serverErrorOnCloseRequestIsChecked() throws IOException {
        finishStatus = 502;
        publish();
        assertTrue(requests.indexOf(FINISH) < requests.lastIndexOf("GET " + STAGING + "/repository/" + REPO_ID));
    }

    @Test
    void clientErrorOnCloseRequestFails() {
        finishStatus = 400;
        assertTrue(assertThrows(IOException.class, this::publish).getMessage().contains("400"));
    }

    @Test
    void missingRepositoryUrlDoesNotFail() throws IOException {
        urlStatus = 502;
        publish();
        assertTrue(requests.contains(FINISH));
        assertEquals(
                "http://localhost:" + server.getAddress().getPort() + "/content/repositories/" + REPO_ID + "/\n",
                urlFileContent());
    }

    @Test
    void lastFailureIsReportedOnTimeout() {
        pollFailures.addAll(Collections.nCopies(10_000, 502));
        properties.put("njord.waitForStatesTimeout", "PT0.1S");
        String message = assertThrows(IOException.class, this::publish).getMessage();
        assertTrue(message.contains("Timeout") && message.contains("502"), message);
        assertNotDropped();
    }

    @Test
    void clientErrorIsNotToleratedWhileWaiting() {
        pollFailures.add(403);
        String message = assertThrows(IOException.class, this::publish).getMessage();
        assertTrue(message.contains("403"), message);
    }

    @Test
    void hangingServerDoesNotExceedTimeout() {
        pollFailures.add(HANG);
        properties.put("njord.waitForStatesTimeout", "PT0.1S");
        try {
            assertTimeout(
                    Duration.ofSeconds(30),
                    () -> assertTrue(assertThrows(IOException.class, this::publish)
                            .getMessage()
                            .contains("Timeout")));
        } finally {
            hang.countDown();
        }
    }

    @Test
    void closeCanBeDisabled() throws IOException {
        properties.put("njord.stagingClose", "false");
        publish();
        assertFalse(requests.contains(FINISH));
        assertNotDropped();
        assertEquals(REPO_URI + "\n", urlFileContent());
    }

    @Test
    void descriptionSources() throws IOException {
        project = project("org.acme:other:pom:1.0", "Other");
        publish();
        assertEquals("VOTE app 1.0", sent(START).getString("description"));

        project = null;
        publish();
        assertEquals("VOTE app 1.0", sent(START).getString("description"));
        assertFalse(Files.exists(tmp.resolve("target/other")));

        properties.put("njord.stagingDescription", "custom");
        publish();
        assertEquals("custom", sent(START).getString("description"));
    }

    @Test
    void storeWithoutOriginUsesShortestCoordinates() throws IOException {
        origin = null;
        stored = Arrays.asList("org.acme.sub:a", "org.acme:app-plugin", "org.acme:app", "org.acme:zap");
        publish();
        assertTrue(requests.contains("GET " + STAGING + "/profile_evaluate?t=maven2&g=org.acme&a=app&v=1.0"));
        assertEquals("VOTE test-store", sent(START).getString("description"));
    }

    @Test
    void emptyStoreWithoutOriginFails() {
        origin = null;
        stored = Collections.emptyList();
        assertTrue(assertThrows(IllegalStateException.class, this::publish)
                .getMessage()
                .contains("stagingProfileId"));
        assertTrue(requests.isEmpty(), requests::toString);
    }

    @Test
    void baseUrlMustBeDerivableOrConfigured() throws IOException {
        RemoteRepository other = new RemoteRepository.Builder("r", "default", "https://example.org/repo").build();
        try (Context context =
                Runtimes.INSTANCE.getRuntime().create(ContextOverrides.create().build())) {
            assertThrows(
                    IllegalStateException.class, () -> stagingConfig(context).baseUrl(other));
            properties.put("njord.stagingUrl", "https://example.org/nexus/");
            assertEquals("https://example.org/nexus", stagingConfig(context).baseUrl(other));
        }
    }

    private Nx2StagingConfig stagingConfig(Context context) {
        return new Nx2StagingConfig(
                NAME,
                config(new DefaultRepositorySystemSession(context.repositorySystemSession())),
                Nx2StagingConfig.Mode.IMPLICIT);
    }

    /**
     * Uses response recorded on repository.apache.org.
     */
    private void failRules() throws IOException {
        afterFinish = "open";
        try (InputStream input = getClass().getResourceAsStream("/nx2-staging/activity-close-failed.json")) {
            activity = read(input);
        }
    }

    private Path urlFile() {
        return tmp.resolve("target").resolve(NAME).resolve("staging-url.txt");
    }

    private String urlFileContent() throws IOException {
        return new String(Files.readAllBytes(urlFile()), StandardCharsets.UTF_8);
    }

    private JSONObject sent(String request) {
        return new JSONObject(bodies.get(request)).getJSONObject("data");
    }

    private SessionConfig config(DefaultRepositorySystemSession session) {
        return SessionConfig.defaults(session, Collections.emptyList())
                .basedir(tmp.resolve("njord"))
                .userProperties(properties)
                .currentProject(project)
                .dryRun(dryRun)
                .build();
    }

    private void publish() throws IOException {
        finished = false;
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        try (Context context = Runtimes.INSTANCE
                .getRuntime()
                .create(ContextOverrides.create()
                        .withLocalRepositoryOverride(tmp.resolve("local-repo"))
                        .build())) {
            Authentication authentication = new AuthenticationBuilder()
                    .addUsername("user")
                    .addPassword(password)
                    .build();
            DefaultRepositorySystemSession repositorySession =
                    new DefaultRepositorySystemSession(context.repositorySystemSession());
            repositorySession.setAuthenticationSelector(r -> authentication);
            repositorySession.setConfigProperty("aether.connector.userAgent", null);
            repositorySession.setConfigProperty("aether.transport.http.userAgent", null);
            sessionProperties.forEach(repositorySession::setConfigProperty);
            SessionConfig config = config(repositorySession);
            DefaultArtifactPublisherRedirector[] redirector = new DefaultArtifactPublisherRedirector[1];
            Session session = (Session) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {Session.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "config":
                                return config;
                            case "artifactPublisherRedirector":
                                return redirector[0];
                            default:
                                throw new UnsupportedOperationException(method.toString());
                        }
                    });
            redirector[0] = new DefaultArtifactPublisherRedirector(session, context.repositorySystem());
            RemoteRepository release =
                    new RemoteRepository.Builder("nx2", "default", baseUrl + STAGING + "/deploy/maven2/").build();
            RemoteRepository snapshot = new RemoteRepository.Builder("nx2", "default", baseUrl + "/snapshots/").build();
            new SonatypeNx2Publisher(
                            session,
                            context.repositorySystem(),
                            NAME,
                            "test",
                            null,
                            null,
                            release,
                            snapshot,
                            ArtifactStoreRequirements.NONE,
                            NjordRepositoryListener.Mode.AGGREGATED,
                            new Nx2StagingConfig(NAME, config, Nx2StagingConfig.Mode.IMPLICIT))
                    .publish(store());
        }
    }

    private ArtifactStore store() throws IOException {
        Path pom = tmp.resolve("app.pom");
        Files.write(pom, "<project/>".getBytes(StandardCharsets.UTF_8));
        String version = mode == RepositoryMode.RELEASE ? "1.0" : "1.0-SNAPSHOT";
        List<Artifact> artifacts = stored.stream()
                .map(ga -> new DefaultArtifact(ga + ":pom:" + version).setFile(pom.toFile()))
                .collect(Collectors.toList());
        return (ArtifactStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ArtifactStore.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "name":
                        case "toString":
                            return "test-store";
                        case "repositoryMode":
                            return mode;
                        case "originProjectArtifact":
                            return Optional.ofNullable(origin);
                        case "artifacts":
                            return artifacts;
                        case "close":
                            return null;
                        default:
                            throw new UnsupportedOperationException(method.toString());
                    }
                });
    }

    private SessionConfig.CurrentProject project(String coordinates, String projectName) {
        return new SessionConfig.CurrentProject() {
            @Override
            public Artifact artifact() {
                return new DefaultArtifact(coordinates);
            }

            @Override
            public String name() {
                return projectName;
            }

            @Override
            public Map<String, String> projectProperties() {
                return Collections.emptyMap();
            }

            @Override
            public List<RemoteRepository> remoteRepositories() {
                return Collections.emptyList();
            }

            @Override
            public Map<RepositoryMode, RemoteRepository> distributionManagementRepositories() {
                return Collections.emptyMap();
            }

            @Override
            public Path buildDirectory() {
                return tmp.resolve("target");
            }
        };
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().toString();
        String request = exchange.getRequestMethod() + " " + path;
        String body = read(exchange.getRequestBody());
        String expected = "Basic " + Base64.getEncoder().encodeToString("user:secret".getBytes(StandardCharsets.UTF_8));
        if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"test\"");
            respond(exchange, 401, "");
            return;
        }
        requests.add(request);
        bodies.put(request, body);
        userAgents.put(request, exchange.getRequestHeaders().getFirst("User-Agent"));
        customHeaders.put(request, exchange.getRequestHeaders().getFirst("X-Custom"));
        if (request.startsWith("PUT ")) {
            respond(exchange, uploadStatus, "");
        } else if (redirectTo != null) {
            exchange.getResponseHeaders().add("Location", redirectTo);
            respond(exchange, 302, "");
        } else if (path.startsWith(STAGING + "/profile_evaluate?")) {
            respond(exchange, 200, profiles);
        } else if (request.equals(START)) {
            respond(exchange, 201, "{\"data\":{\"stagedRepositoryId\":\"" + REPO_ID + "\",\"description\":\"x\"}}");
        } else if (request.equals(FINISH)) {
            finished = true;
            respond(exchange, finishStatus, "");
        } else if (!finished && urlStatus != 200 && path.startsWith(STAGING + "/repository/")) {
            respond(exchange, urlStatus, "");
        } else if (finished && path.startsWith(STAGING + "/repository/") && !pollFailures.isEmpty()) {
            fail(exchange, pollFailures.remove());
        } else if (request.equals("GET " + STAGING + "/repository/" + REPO_ID)) {
            boolean transitioning = finished && pendingPolls-- > 0;
            respond(
                    exchange,
                    200,
                    new JSONObject()
                            .put("profileId", "p1")
                            .put("repositoryId", REPO_ID)
                            .put("type", finished && !transitioning ? afterFinish : "open")
                            .put("transitioning", transitioning)
                            .put("repositoryURI", REPO_URI)
                            .toString());
        } else if (request.equals("GET " + STAGING + "/repository/" + REPO_ID + "/activity")) {
            respond(exchange, 200, activity);
        } else {
            respond(exchange, 404, "");
        }
    }

    private void fail(HttpExchange exchange, int failure) throws IOException {
        if (failure == HANG) {
            try {
                hang.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (failure < 0) {
            exchange.close();
        } else {
            respond(exchange, failure, "");
        }
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int length;
        while ((length = input.read(buffer)) > 0) {
            output.write(buffer, 0, length);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }
}
