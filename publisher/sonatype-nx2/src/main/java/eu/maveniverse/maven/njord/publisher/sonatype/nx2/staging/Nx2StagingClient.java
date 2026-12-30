/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.njord.publisher.sonatype.nx2.staging;

import static java.util.Objects.requireNonNull;

import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisher.PublishFailedException;
import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.http.HttpHeaders;
import org.apache.http.StatusLine;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.Configurable;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.eclipse.aether.artifact.Artifact;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin client for Nexus 2 staging REST API.
 *
 * @see <a href="https://repository.apache.org/nexus-staging-plugin/default/docs/index.html">Nexus Staging Plugin REST API</a>
 */
public final class Nx2StagingClient implements Closeable {
    /**
     * Gives the last check a chance, even if there is (almost) no time left.
     */
    private static final long MIN_REQUEST_TIMEOUT_MILLIS = 1000;

    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final CloseableHttpClient httpClient;
    private final String stagingUrl;
    private final Map<String, String> headers;

    /**
     * @param httpClient the client to use, is closed along with this instance
     * @param baseUrl the Nexus base URL without trailing slash
     * @param headers the headers to send with each request, including authorization
     */
    public Nx2StagingClient(CloseableHttpClient httpClient, String baseUrl, Map<String, String> headers) {
        this.httpClient = requireNonNull(httpClient);
        this.stagingUrl = requireNonNull(baseUrl) + "/service/local/staging";
        this.headers = requireNonNull(headers);
    }

    /**
     * Returns staging profiles matching given artifact, as map of profile IDs to profile names.
     */
    public Map<String, String> evaluateProfiles(Artifact artifact) throws IOException {
        URI uri;
        try {
            uri = new URIBuilder(stagingUrl + "/profile_evaluate")
                    .addParameter("t", "maven2")
                    .addParameter("g", artifact.getGroupId())
                    .addParameter("a", artifact.getArtifactId())
                    .addParameter("v", artifact.getVersion())
                    .build();
        } catch (URISyntaxException e) {
            throw new IOException("Invalid staging URL: " + stagingUrl, e);
        }
        String body = execute(new HttpGet(uri));
        return parse(uri, body, json -> {
            Map<String, String> result = new LinkedHashMap<>();
            for (JSONObject profile : objects(((JSONObject) json).getJSONArray("data"))) {
                String id = profile.getString("id");
                result.put(id, profile.optString("name", id));
            }
            return result;
        });
    }

    /**
     * Opens new staging repository and returns its ID.
     */
    public String start(String profileId, String description) throws IOException {
        URI uri = profileUri(profileId, "start");
        String body = post(uri, new JSONObject().put("description", description));
        return parse(
                uri, body, json -> ((JSONObject) json).getJSONObject("data").getString("stagedRepositoryId"));
    }

    /**
     * Returns the URL to which content of given (open) staging repository should be deployed.
     */
    public String deployUrl(String repositoryId) {
        return stagingUrl + "/deployByRepositoryId/" + repositoryId + "/";
    }

    public StagingRepository repository(String repositoryId, Duration timeout) throws IOException {
        URI uri = uri("repository", repositoryId);
        String body = execute(limited(new HttpGet(uri), timeout));
        return parse(uri, body, json -> {
            JSONObject data = (JSONObject) json;
            return new StagingRepository(
                    data.getString("type"), data.getBoolean("transitioning"), data.optString("repositoryURI", null));
        });
    }

    /**
     * Requests closing of the staging repository. Close is asynchronous, see {@link #awaitClosed(String, Duration, Duration)}.
     * Connection failures and server errors (5xx) are only logged: server may have accepted the request, waiting tells.
     */
    public void finish(String profileId, String repositoryId, String description) throws IOException {
        try {
            post(
                    profileUri(profileId, "finish"),
                    new JSONObject().put("stagedRepositoryId", repositoryId).put("description", description));
        } catch (TransientException e) {
            logger.warn(
                    "Close request may have failed, checking staging repository {}: {}", repositoryId, e.getMessage());
        }
    }

    /**
     * Waits for requested close to end. Connection failures and server errors (5xx) are tolerated until timeout, as they
     * say nothing about the outcome of close.
     *
     * @throws PublishFailedException if server reported that close failed (ie. due staging rules)
     * @throws IOException if outcome of close is not known: on timeout, interruption or unexpected response
     */
    public void awaitClosed(String repositoryId, Duration timeout, Duration sleep) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            TransientException lastFailure = null;
            try {
                StagingRepository repository = repository(repositoryId, remaining(deadline));
                if (!repository.transitioning()) {
                    if ("closed".equals(repository.type())) {
                        return;
                    }
                    // "open" alone is not a failure: close may have not begun yet
                    List<String> failures = closeFailures(repositoryId, remaining(deadline));
                    if (!failures.isEmpty()) {
                        throw new PublishFailedException("Closing of staging repository " + repositoryId + " failed:"
                                + System.lineSeparator() + "  * "
                                + String.join(System.lineSeparator() + "  * ", failures));
                    }
                }
            } catch (TransientException e) {
                logger.warn("Could not check staging repository {}: {}", repositoryId, e.getMessage());
                lastFailure = e;
            }
            Duration remaining = remaining(deadline);
            if (remaining.isZero() || remaining.isNegative()) {
                throw new IOException(
                        "Timeout on waiting for close of staging repository " + repositoryId
                                + (lastFailure != null ? "; last failure: " + lastFailure.getMessage() : ""),
                        lastFailure);
            }
            try {
                Thread.sleep(Math.min(sleep.toMillis(), remaining.toMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for close of staging repository " + repositoryId, e);
            }
        }
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(deadline - System.nanoTime());
    }

    /**
     * Returns failure messages of last close, empty if there are none.
     */
    private List<String> closeFailures(String repositoryId, Duration timeout) throws IOException {
        URI uri = uri("repository", repositoryId, "activity");
        String body = execute(limited(new HttpGet(uri), timeout));
        return parse(uri, body, json -> {
            JSONObject close = null;
            for (JSONObject activity : objects((JSONArray) json)) {
                if ("close".equals(activity.optString("name"))) {
                    close = activity;
                }
            }
            if (close == null || !close.has("events")) {
                return Collections.emptyList();
            }
            List<String> messages = new ArrayList<>();
            boolean failed = false;
            for (JSONObject event : objects(close.getJSONArray("events"))) {
                String name = event.optString("name");
                if ("ruleFailed".equals(name)) {
                    failed = true;
                    JSONArray properties = event.optJSONArray("properties");
                    if (properties != null) {
                        for (JSONObject property : objects(properties)) {
                            if ("failureMessage".equals(property.optString("name"))) {
                                messages.add(property.optString("value"));
                            }
                        }
                    }
                } else if ("rulesFailed".equals(name) || "repositoryCloseFailed".equals(name)) {
                    failed = true;
                }
            }
            if (failed && messages.isEmpty()) {
                messages.add("no failure message was provided by server");
            }
            return messages;
        });
    }

    @Override
    public void close() throws IOException {
        httpClient.close();
    }

    private URI profileUri(String profileId, String action) throws IOException {
        return uri("profiles", profileId, action);
    }

    private URI uri(String... segments) throws IOException {
        try {
            URIBuilder builder = new URIBuilder(stagingUrl);
            List<String> path = new ArrayList<>(builder.getPathSegments());
            Collections.addAll(path, segments);
            return builder.setPathSegments(path).build();
        } catch (URISyntaxException e) {
            throw new IOException("Invalid staging URL: " + stagingUrl, e);
        }
    }

    private String post(URI uri, JSONObject data) throws IOException {
        HttpPost post = new HttpPost(uri);
        post.setEntity(new StringEntity(new JSONObject().put("data", data).toString(), ContentType.APPLICATION_JSON));
        return execute(post);
    }

    /**
     * Lowers configured timeouts (30 minutes by default for response) to given one.
     */
    private HttpGet limited(HttpGet request, Duration timeout) {
        RequestConfig config =
                httpClient instanceof Configurable ? ((Configurable) httpClient).getConfig() : RequestConfig.DEFAULT;
        int limit = (int) Math.min(Integer.MAX_VALUE, Math.max(MIN_REQUEST_TIMEOUT_MILLIS, timeout.toMillis()));
        request.setConfig(RequestConfig.copy(config)
                .setConnectionRequestTimeout(limited(config.getConnectionRequestTimeout(), limit))
                .setConnectTimeout(limited(config.getConnectTimeout(), limit))
                .setSocketTimeout(limited(config.getSocketTimeout(), limit))
                .build());
        return request;
    }

    private static int limited(int timeout, int limit) {
        // zero is infinite, negative is system default
        return timeout <= 0 ? limit : Math.min(timeout, limit);
    }

    private String execute(HttpUriRequest request) throws IOException {
        headers.forEach(request::setHeader);
        request.setHeader(HttpHeaders.ACCEPT, ContentType.APPLICATION_JSON.getMimeType());
        StatusLine statusLine;
        String body;
        try (CloseableHttpResponse response = httpClient.execute(request)) {
            statusLine = response.getStatusLine();
            body = response.getEntity() != null ? EntityUtils.toString(response.getEntity()) : "";
        } catch (IOException e) {
            throw new TransientException(request.getMethod() + " " + request.getURI() + " failed: " + e, e);
        }
        int status = statusLine.getStatusCode();
        if (status < 200 || status > 299) {
            String message = "Unexpected response to " + request.getMethod() + " " + request.getURI() + ": "
                    + statusLine + " " + body;
            throw status >= 500 ? new TransientException(message, null) : new IOException(message);
        }
        return body;
    }

    /**
     * Connection failure or server error: it is not known whether server did process the request.
     */
    private static final class TransientException extends IOException {
        private TransientException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private interface Parser<T> {
        T parse(Object json);
    }

    private static <T> T parse(URI uri, String body, Parser<T> parser) throws IOException {
        try {
            return parser.parse(new JSONTokener(body).nextValue());
        } catch (JSONException | ClassCastException e) {
            throw new IOException("Unexpected response body from " + uri + ": " + body, e);
        }
    }

    private static List<JSONObject> objects(JSONArray array) {
        List<JSONObject> result = new ArrayList<>();
        for (Object element : array) {
            result.add((JSONObject) element);
        }
        return result;
    }
}
