package io.akka.platformapi;

import akka.actor.ActorSystem;
import akka.grpc.GrpcClientSettings;
import io.akka.platformapi.controlplane.ApiClient;
import io.akka.platformapi.controlplane.ApiException;
import io.akka.platformapi.controlplane.api.AkkaControlPlaneApi;
import io.akka.platformapi.controlplane.model.Service;
import io.grpc.CallCredentials;
import io.grpc.Metadata;
import io.grpc.Status;
import io.kalix.datamanagement.api.v1alpha.DataManagementClient;
import java.io.Closeable;
import java.net.http.HttpClient;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import kalix.api.auth.v1.AuthClient;
import kalix.api.organizations.v1.OrganizationsClient;
import kalix.api.projects.v1.ListProjectsRequest;
import kalix.api.projects.v1.ListRegionsRequest;
import kalix.api.projects.v1.ListRegionsResponse;
import kalix.api.projects.v1.ProjectsClient;
import kalix.api.projects.v1.Region;
import kalix.api.users.v1.UsersClient;

/**
 * Entry point for the Akka Platform SDK.
 *
 * <p>Provides authenticated access to:
 * <ul>
 *   <li>Federation plane gRPC services (Auth, Projects, Billing, etc.) via {@code CompletionStage<XxxClient>} methods</li>
 *   <li>Control plane REST API ({@link AkkaControlPlaneApi}) auto-routed to the correct regional endpoint</li>
 *   <li>Control plane gRPC services ({@link DataManagementClient}) connected to a project's region</li>
 * </ul>
 *
 * <p>Access tokens are obtained automatically from the configured refresh token and cached
 * until 60 seconds before expiry.
 *
 * <p>Usage:
 * <pre>{@code
 * AkkaPlatformSdk sdk = AkkaPlatformSdk.create();  // reads AKKA_TOKEN, AKKA_API_HOST
 * sdk.projects().thenCompose(c -> c.listProjects(ListProjectsRequest.newBuilder().build()))
 *    .thenAccept(System.out::println);
 * sdk.controlPlaneApi("my-project").thenCompose(api -> api.listServices("my-project", ...));
 * sdk.close();
 * }</pre>
 *
 * <p>The gRPC clients returned by methods like {@link #projects()} are ephemeral wrappers
 * over a shared channel. Do not call {@code close()} on them; use {@link #close()} on
 * the SDK instance instead.
 */
public final class AkkaPlatformSdk implements Closeable {

    private final ActorSystem system;
    private final boolean ownSystem;
    private final AccessTokenCache tokenCache;
    private final CallCredentials callCredentials;
    private final AuthClient authClient;
    private final ProjectsClient projectsClient;
    private final OrganizationsClient organizationsClient;
    private final UsersClient usersClient;
    private final ConcurrentHashMap<String, CompletableFuture<List<Region>>> regionCache =
            new ConcurrentHashMap<>();
    /** Data management clients, keyed by the API host of the region they connect to. */
    private final ConcurrentHashMap<String, DataManagementClient> dataManagementClients =
            new ConcurrentHashMap<>();
    private final HttpClient baseHttpClient;
    private final AkkaControlPlaneApi controlPlaneApiInstance;

    /** Creates an SDK instance reading configuration from environment variables. */
    public static AkkaPlatformSdk create() {
        return create(AkkaPlatformSdkConfig.loadDefault());
    }

    /** Creates an SDK instance with the given configuration, managing its own {@link ActorSystem}. */
    public static AkkaPlatformSdk create(AkkaPlatformSdkConfig config) {
        ActorSystem system = ActorSystem.create("akka-platform-sdk");
        return new AkkaPlatformSdk(config, system, true);
    }

    /**
     * Creates an SDK instance with the given configuration and a caller-supplied {@link ActorSystem}.
     * The system will not be terminated when {@link #close()} is called.
     */
    public static AkkaPlatformSdk create(AkkaPlatformSdkConfig config, ActorSystem system) {
        return new AkkaPlatformSdk(config, system, false);
    }

    private static Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private AkkaPlatformSdk(AkkaPlatformSdkConfig config, ActorSystem system, boolean ownSystem) {
        this.system = system;
        this.ownSystem = ownSystem;

        GrpcClientSettings unauthedSettings = clientSettings(config.getApiHost(), system);
        var unauthedAuthClient = AuthClient.create(unauthedSettings, system);

        TokenConfig tokenConfig = config.getTokenConfig();
        TokenFetcher fetcher;
        if (tokenConfig instanceof TokenFetcher tf) {
            fetcher = tf;
        } else if (tokenConfig instanceof RefreshTokenConfig rc) {
            fetcher = new RefreshTokenFetcher(unauthedAuthClient, rc.getRefreshToken());
        } else if (tokenConfig instanceof OAuthTokenConfig oc) {
            fetcher = new OAuthTokenFetcher(unauthedAuthClient, oc);
        } else {
            throw new IllegalArgumentException(
                    "Unsupported token type: " + tokenConfig.getClass().getSimpleName() +
                    ". Implement TokenFetcher to provide a custom authentication mechanism.");
        }
        this.tokenCache = new AccessTokenCache(fetcher);

        this.callCredentials = createCallCredentials(tokenCache);

        GrpcClientSettings settings = unauthedSettings.withCallCredentials(callCredentials);

        this.authClient = AuthClient.create(settings, system);
        this.projectsClient = ProjectsClient.create(settings, system);
        this.organizationsClient = OrganizationsClient.create(settings, system);
        this.usersClient = UsersClient.create(settings, system);

        this.baseHttpClient = ApiClient.createDefaultHttpClientBuilder().build();
        this.controlPlaneApiInstance = new AkkaControlPlaneApi(
                new ControlPlaneApiClient(
                        new ControlPlaneHttpClient(baseHttpClient, tokenCache, this::fetchRegions)));
    }

    private static final class ControlPlaneApiClient extends ApiClient {
        private final HttpClient httpClient;

        ControlPlaneApiClient(HttpClient httpClient) {
            this.httpClient = httpClient;
        }

        @Override
        public HttpClient getHttpClient() {
            return httpClient;
        }
    }

    // -------------------------------------------------------------------------
    // Access token
    // -------------------------------------------------------------------------

    /**
     * Returns an access token for authenticating requests that are made outside of this SDK.
     * The token is served from the same cache that the SDK's own clients use, and a new one is
     * fetched if none is cached or the cached one expires within 60 seconds.
     *
     * <p>Access tokens are short-lived, so call this each time a token is needed rather than
     * holding on to the result.
     *
     * @return a {@link CompletionStage} that yields the bearer token, without the
     *     {@code Bearer } prefix
     */
    public CompletionStage<String> getAccessToken() {
        return tokenCache.getToken();
    }

    // -------------------------------------------------------------------------
    // Federation plane gRPC clients
    // -------------------------------------------------------------------------

    /**
     * Returns an {@link AuthClient} authenticated with the current access token.
     * Use this for operations like {@code getCurrentToken} and {@code createContainerRegistryToken}.
     * Token creation/refresh is handled internally by the SDK.
     */
    public AuthClient auth() {
        return authClient;
    }

    /** Returns a {@link ProjectsClient} authenticated with the current access token. */
    public ProjectsClient projects() {
        return projectsClient;
    }

    /** Returns an {@link OrganizationsClient} authenticated with the current access token. */
    public OrganizationsClient organizations() {
        return organizationsClient;
    }

    /** Returns a {@link UsersClient} authenticated with the current access token. */
    public UsersClient users() {
        return usersClient;
    }

    // -------------------------------------------------------------------------
    // Control plane gRPC clients
    // -------------------------------------------------------------------------

    /**
     * Returns a {@link DataManagementClient} connected to the primary region of the given project.
     *
     * <p>Clients are shared between callers and closed by {@link #close()}, so do not close them.
     * The region list is cached; call {@link #clearRegionCache()} after a region configuration
     * change to force a fresh lookup.
     *
     * @param projectId the project UUID, see {@link #resolveProjectId(String)}
     */
    public CompletionStage<DataManagementClient> dataManagement(String projectId) {
        return dataManagementClient(projectId, null);
    }

    /**
     * Returns a {@link DataManagementClient} connected to the given region of the given project,
     * for projects with multiple regions where the primary region is not the one wanted.
     *
     * <p>The returned stage fails with {@link IllegalArgumentException} if the region is not
     * associated with the project. Otherwise this behaves as {@link #dataManagement(String)}.
     *
     * @param projectId the project UUID, see {@link #resolveProjectId(String)}
     * @param regionName the region name, e.g. {@code gcp-us-east1}
     */
    public CompletionStage<DataManagementClient> dataManagement(String projectId, String regionName) {
        Objects.requireNonNull(regionName, "regionName");
        return dataManagementClient(projectId, regionName);
    }

    private CompletionStage<DataManagementClient> dataManagementClient(String projectId, String regionName) {
        return fetchRegions(projectId).thenApply(regions -> {
            Region region = ControlPlaneHttpClient.selectRegion(projectId, regions, regionName);
            if (region.getApiHost().isEmpty()) {
                throw new IllegalStateException("No API host for region " + region.getName());
            }
            return dataManagementClients.computeIfAbsent(region.getApiHost(), apiHost ->
                    DataManagementClient.create(
                            clientSettings(apiHost, system).withCallCredentials(callCredentials), system));
        });
    }

    // -------------------------------------------------------------------------
    // Control plane REST API
    // -------------------------------------------------------------------------

    /**
     * Returns the shared {@link AkkaControlPlaneApi} client. Each request is automatically
     * routed to the primary region of the project identified by the UUID in the URI path.
     * Region information is cached; call {@link #clearRegionCache()} after a region
     * configuration change to force a fresh lookup.
     */
    public AkkaControlPlaneApi controlPlaneApi() {
        return controlPlaneApiInstance;
    }

    /**
     * Returns an {@link AkkaControlPlaneApi} client that routes all requests to the
     * specified region. On each call the project is identified from the UUID in the URI path,
     * the project's region list is consulted, and an {@link IllegalArgumentException} is
     * thrown (as a failed {@link java.util.concurrent.CompletableFuture}) if the region is
     * not associated with that project.
     *
     * @param regionName the full region resource name, e.g. {@code projects/<id>/regions/gcp-us-east1}
     */
    public AkkaControlPlaneApi controlPlaneApiForRegion(String regionName) {
        return new AkkaControlPlaneApi(
                new ControlPlaneApiClient(
                        new ControlPlaneHttpClient(baseHttpClient, tokenCache, this::fetchRegions, regionName)));
    }

    /**
     * Resolves a project friendly name to its project ID (the UUID portion of the resource
     * name {@code projects/<id>}).
     *
     * <p>All pages of {@code ListProjects} are fetched until a match is found or the list is
     * exhausted. The returned future completes exceptionally with
     * {@link IllegalArgumentException} if no project with the given friendly name exists.
     *
     * @param friendlyName the human-readable project name as shown in the Akka console
     * @return a {@link CompletionStage} that yields the project UUID string
     */
    public CompletionStage<String> resolveProjectId(String friendlyName) {
        return listProjectsPage(friendlyName, "");
    }

    private CompletionStage<String> listProjectsPage(String friendlyName, String pageToken) {
        var request = ListProjectsRequest.newBuilder();
        if (!pageToken.isEmpty()) {
            request.setPageToken(pageToken);
        }
        return projectsClient.listProjects(request.build()).thenCompose(response -> {
            var match = response.getProjectsList().stream()
                    .filter(p -> friendlyName.equals(p.getFriendlyName()))
                    .findFirst();
            if (match.isPresent()) {
                String resourceName = match.get().getName(); // "projects/<uuid>"
                String projectId = resourceName.startsWith("projects/")
                        ? resourceName.substring("projects/".length())
                        : resourceName;
                return CompletableFuture.completedFuture(projectId);
            }
            String nextToken = response.getNextPageToken();
            if (!nextToken.isEmpty()) {
                return listProjectsPage(friendlyName, nextToken);
            }
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "No project found with friendly name: " + friendlyName));
        });
    }

    /**
     * Clears the cached region list for all projects. Call this after a region configuration
     * change (e.g., after adding or changing the primary region) to ensure subsequent
     * {@link #controlPlaneApi} calls use fresh region data.
     */
    public void clearRegionCache() {
        regionCache.clear();
    }

    // -------------------------------------------------------------------------
    // Service operations
    // -------------------------------------------------------------------------

    /**
     * Pauses a service: all of its instances are stopped until it is resumed.
     * Equivalent to {@code akka service pause}.
     *
     * @param projectId the project UUID
     * @param serviceName the service name
     * @return the updated service
     */
    public CompletableFuture<Service> pauseService(String projectId, String serviceName)
            throws ApiException {
        return setServicePaused(projectId, serviceName, true);
    }

    /**
     * Resumes a paused service. Equivalent to {@code akka service resume}.
     *
     * @param projectId the project UUID
     * @param serviceName the service name
     * @return the updated service
     */
    public CompletableFuture<Service> resumeService(String projectId, String serviceName)
            throws ApiException {
        return setServicePaused(projectId, serviceName, false);
    }

    /**
     * Requests a rolling restart of a running service, without pausing it.
     * Equivalent to {@code akka service restart}.
     *
     * @param projectId the project UUID
     * @param serviceName the service name
     * @return the updated service
     */
    public CompletableFuture<Service> restartService(String projectId, String serviceName)
            throws ApiException {
        var restartRequested = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        return controlPlaneApiInstance.patchService(serviceName, projectId,
                Map.of("spec", Map.of("restartRequested", restartRequested)));
    }

    private CompletableFuture<Service> setServicePaused(String projectId, String serviceName, boolean paused)
            throws ApiException {
        return controlPlaneApiInstance.patchService(serviceName, projectId,
                Map.of("spec", Map.of("paused", paused)));
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void close() {
        authClient.close();
        projectsClient.close();
        organizationsClient.close();
        usersClient.close();
        dataManagementClients.values().forEach(DataManagementClient::close);
        if (ownSystem) {
            system.terminate();
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /** Settings for a TLS connection to {@code apiHost}, given as {@code host} or {@code host:port}. */
    private static GrpcClientSettings clientSettings(String apiHost, ActorSystem system) {
        String host;
        int port;
        int colonIdx = apiHost.lastIndexOf(':');
        if (colonIdx > 0) {
            host = apiHost.substring(0, colonIdx);
            port = Integer.parseInt(apiHost.substring(colonIdx + 1));
        } else {
            host = apiHost;
            port = 443;
        }
        return GrpcClientSettings
                .connectToServiceAt(host, port, system)
                .withTls(true);
    }

    /** Call credentials that authenticate each gRPC call with a token from {@code tokenCache}. */
    private static CallCredentials createCallCredentials(AccessTokenCache tokenCache) {
        return new CallCredentials() {
            @Override
            public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
                tokenCache.getToken().whenComplete((token, error) -> {
                    if (error == null) {
                        var metadata = new Metadata();
                        metadata.put(AUTHORIZATION, "Bearer " + token);
                        applier.apply(metadata);
                    } else {
                        // Keep the status of a failed token exchange, eg UNAVAILABLE, so that it can be told apart
                        // from rejected credentials.
                        var status = Status.fromThrowable(error);
                        if (status.getCode() == Status.Code.UNKNOWN) {
                            status = Status.UNAUTHENTICATED.withDescription(error.getMessage()).withCause(error);
                        }
                        applier.fail(status.augmentDescription("Failed to obtain an access token"));
                    }
                });
            }
        };
    }

    private CompletableFuture<List<Region>> fetchRegions(String projectId) {
        return regionCache.computeIfAbsent(projectId, pid ->
                projectsClient.listRegions(
                                ListRegionsRequest.newBuilder()
                                        .setParent("projects/" + pid)
                                        .build())
                        .thenApply(ListRegionsResponse::getRegionsList)
                        .toCompletableFuture()
                        // Don't cache failures. This must be async: an already failed fetch would otherwise remove
                        // the entry from within computeIfAbsent, which ConcurrentHashMap doesn't allow.
                        .whenCompleteAsync((regions, error) -> {
                            if (error != null) {
                                regionCache.remove(pid);
                            }
                        }));
    }
}
