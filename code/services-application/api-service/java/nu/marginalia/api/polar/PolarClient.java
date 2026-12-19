package nu.marginalia.api.polar;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import jakarta.inject.Named;
import nu.marginalia.api.model.ApiLicense;
import nu.marginalia.model.gson.GsonFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

@Singleton
public class PolarClient {

    // https://polar.sh/docs/api-reference/versioning
    private static final String API_VERSION = "2027-01";

    private final HttpClient client;
    private final String baseUri;

    private final String accessToken;
    private final String orgId;

    private final Gson gson = GsonFactory.get();
    private static final Logger logger = LoggerFactory.getLogger(PolarClient.class);

    private final boolean configured;
    private record MeterIds(String overuse, String siteInfoOveruse) {}
    private volatile MeterIds meterIds = new MeterIds(null, null);

    private ConcurrentHashMap<String, PolarLicenseKey> licenses = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, PolarSubscription> subcriptions = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, Long> apiOveruseForPeriod = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, Long> siteInfoOveruseForPeriod = new ConcurrentHashMap<>();

    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduledExecutor;

    @Inject
    public PolarClient(
            @Named("polar-base-uri") String baseUri,
            @Named("polar-access-token") String accessToken,
            @Named("polar-org-id") String orgId
    )
    {
        this(baseUri, accessToken, orgId, null, null);
    }

    PolarClient(String baseUri, String accessToken, String orgId,
                HttpClient client, ScheduledExecutorService scheduledExecutor) {
        this.baseUri = baseUri;
        this.accessToken = accessToken;
        this.orgId = orgId;
        this.configured = accessToken != null && baseUri != null && orgId != null;

        if (!configured) {
            logger.error("Missing credentials for polar.sh integration, disabling");

            this.client = null;
            this.scheduledExecutor = null;
        }
        else {
            logger.info("Polar integration configured, initializing");

            this.client = client != null ? client : HttpClient.newBuilder()
                    .executor(virtualExecutor)
                    .build();

            initializeMeters();

            // Key revalidation sleeps between keys, so meter discovery needs its own worker.
            this.scheduledExecutor = scheduledExecutor != null ? scheduledExecutor : Executors.newScheduledThreadPool(2);
            this.scheduledExecutor.scheduleWithFixedDelay(this::initializeMeters, 30, 30, TimeUnit.SECONDS);
            this.scheduledExecutor.scheduleWithFixedDelay(
                    this::revalidateKeys,
                    1,
                    1,
                    TimeUnit.HOURS
            );
        }

    }

    private void initializeMeters() {
        MeterIds current = meterIds;
        if (current.overuse() != null && current.siteInfoOveruse() != null) return;

        String overuse = current.overuse();
        String siteInfoOveruse = current.siteInfoOveruse();

        try {
            if (overuse == null) {
                overuse = fetchMeterId("API Daily Limit Excess").orElse(null);
            }
            if (siteInfoOveruse == null) {
                siteInfoOveruse = fetchMeterId("API Site Info Excess").orElse(null);
            }
        }
        catch (RuntimeException ex) {
            logger.error("Error initializing Polar meters, will retry", ex);
        }

        meterIds = new MeterIds(overuse, siteInfoOveruse);

        if (overuse == null) {
            logger.warn("Could not fetch daily API limit excess meter ID, retrying in 30 seconds");
        }
        else if (current.overuse() == null) {
            logger.info("Polar integration ready");
        }

        if (siteInfoOveruse == null) {
            logger.warn("Could not fetch site info excess meter ID, retrying in 30 seconds");
        }
        else if (current.siteInfoOveruse() == null) {
            logger.info("Polar site info billing ready");
        }
    }

    private HttpRequest.Builder requestBuilder(URI uri) {
        return HttpRequest.newBuilder(uri)
                .header("Authorization", "bearer " + accessToken)
                .header("Polar-Version", API_VERSION)
                .timeout(Duration.ofSeconds(5));
    }

    private void revalidateKeys() {

        logger.info("Revalidating Polar keys");

        List<String> keys = new ArrayList<>(licenses.keySet());

        for (var key : keys) {
            try {
                fetchLicenseKey(key);
            }
            catch (PolarUnavailableException ex) {
                logger.warn("Skipping Polar key revalidation while unavailable");
            }

            try {
                TimeUnit.SECONDS.sleep(5);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** For testing */
    public static PolarClient asDisabled() {
        return new PolarClient(null, null, null);
    }

    public boolean isConfigured() {
        return configured;
    }

    public boolean isReady() {
        return meterIds.overuse() != null;
    }


    public Optional<PolarLicenseKey> validateLicenseKey(String apiKey) throws PolarUnavailableException {
        if (!configured)
            return Optional.empty();

        if (!isReady())
            throw new PolarUnavailableException("Polar integration is initializing");

        PolarLicenseKey cached = licenses.get(apiKey);
        if (cached != null) return Optional.of(cached);

        return fetchLicenseKey(apiKey);
    }

    private Optional<PolarLicenseKey> fetchLicenseKey(String apiKey) throws PolarUnavailableException {

        String apiPath = "/v1/license-keys/validate";

        Map<String, Object> request = Map.of(
                "organization_id", orgId,
                "key", apiKey
        );

        String body = gson.toJson(request);

        URI uri = URI.create(baseUri + apiPath);

        HttpRequest req = requestBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        try {
            var rsp = client.send(req, HttpResponse.BodyHandlers.ofString());

            if (rsp.statusCode() == 200) {
                Map<String, Object> rspDecoded = gson.fromJson(rsp.body(), Map.class);
                if (rspDecoded == null) {
                    throw new IOException("Empty Polar license response");
                }

                String customerId = (String) rspDecoded.get("customer_id");
                String benefitId = (String) rspDecoded.get("benefit_id");
                String status = (String) rspDecoded.get("status");

                if (customerId == null || benefitId == null || status == null) {
                    throw new IOException("Incomplete Polar license response");
                }

                var licenseKey = new PolarLicenseKey(apiKey, customerId, benefitId, status, Instant.now());

                var sub = fetchSubscription(licenseKey);

                if (sub.isPresent()) {
                    subcriptions.put(apiKey, sub.get());

                    var apiOveruse = fetchMeterReading(meterIds.overuse(), sub.get());
                    if (apiOveruse.isPresent()) {
                        apiOveruseForPeriod.putIfAbsent(apiKey, apiOveruse.getAsLong());
                    }

                } else {
                    logger.info("No subscription fund for {}", apiKey);
                }

                licenses.put(apiKey, licenseKey);
                return Optional.of(licenseKey);
            }
            else if (rsp.statusCode() == 404) {
                return Optional.empty();
            }
            else {
                throw new IOException("Unexpected status from Polar license validation: " + rsp.statusCode());
            }

        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new PolarUnavailableException("Polar license validation interrupted", ex);
        } catch (IOException | JsonParseException ex) {
            logger.error("Error communicating with polar API", ex);
            throw new PolarUnavailableException("Polar license validation unavailable", ex);
        }
    }

    public Optional<PolarSubscription> fetchSubscription(PolarLicenseKey key) {

        String apiPath = "/v1/subscriptions/?organization_id=%s&customer_id=%s&active=true"
                .formatted(orgId, key.customerId());

        URI uri = URI.create(baseUri + apiPath);

        HttpRequest req = requestBuilder(uri)
                .GET()
                .build();

        try {
            var rsp = client.send(req, HttpResponse.BodyHandlers.ofString());

            if (rsp.statusCode() == 200) {
                String rspRaw = rsp.body();
                PolarSubscriptionApiRspModel rspDecoded = gson.fromJson(rspRaw, PolarSubscriptionApiRspModel.class);

                for (var item : rspDecoded.items()) {
                    Instant currentPeriodStart = Instant.parse(item.current_period_start());
                    Instant currentPeriodEnd = Instant.parse(item.current_period_end());
                    String status = item.status();

                    if (!item.hasBenefitId(key.benefitId()))
                        continue;

                    return Optional.of(
                            new PolarSubscription(
                                    key.apiKey(),
                                    key.customerId(),
                                    status,
                                    Instant.now(),
                                    currentPeriodStart,
                                    currentPeriodEnd
                            )
                    );
                }
            }
            else {
                logger.error("Bad status code form polar API: {} {}", rsp.statusCode(), rsp.body());
            }
        } catch (InterruptedException | IOException ex) {
            logger.error("Error communicating with polar API", ex);
        }

        return Optional.empty();
    }

    public Optional<String> fetchMeterId(String name) {

        String apiPath = "/v1/meters/?organization_id=%s&query=%s&is_archived=false"
                .formatted(orgId, URLEncoder.encode(name));

        URI uri = URI.create(baseUri + apiPath);

        HttpRequest req = requestBuilder(uri)
                .GET()
                .build();

        List<PolarSubscription> ret = new ArrayList<>();

        try {
            var rsp = client.send(req, HttpResponse.BodyHandlers.ofString());

            if (rsp.statusCode() == 200) {
                String rspRaw = rsp.body();
                PolarMetersApiListRspModel model = gson.fromJson(rspRaw, PolarMetersApiListRspModel.class);

                if (model.items().isEmpty())
                    return Optional.empty();
                return Optional.of(model.items().getFirst().id());
            }
            else {
                logger.error("Bad status code form polar API: {} {}", rsp.statusCode(), rsp.body());
            }
        } catch (InterruptedException | IOException ex) {
            logger.error("Error communicating with polar API", ex);
        }

        return Optional.empty();
    }

    /** Read the provided meter usage for the current billing period, from subscription. */
    public OptionalLong fetchMeterReading(String meterId, PolarSubscription subscription) {

        String apiPath = "/v1/meters/%s/quantities?customer_id=%s&start_timestamp=%s&end_timestamp=%s&interval=day"
                .formatted(meterId,
                        subscription.customerId(),
                        subscription.currentPeriodStart(),
                        subscription.currentPeriodEnd());

        URI uri = URI.create(baseUri + apiPath);

        HttpRequest req = requestBuilder(uri)
                .GET()
                .build();

        List<PolarSubscription> ret = new ArrayList<>();

        try {
            var rsp = client.send(req, HttpResponse.BodyHandlers.ofString());

            if (rsp.statusCode() == 200) {
                return OptionalLong.of(gson.fromJson(rsp.body(), PolarMeterQuantityApiRspModel.class).total());
            }
            else {
                logger.error("Bad status code form polar API: {} {}", rsp.statusCode(), rsp.body());
            }
        } catch (InterruptedException | IOException ex) {
            logger.error("Error communicating with polar API", ex);
        }

        return OptionalLong.empty();
    }

    /** Report API key usage to the Polar.SH API via events, then fetch the updated meter values
     * and insert into apiOveruseForPeriod so that we have a client side view of billable requests
     * */
    public void reportKeyUse(String apiKey, Instant snapshotTime,
                             int usage, int overusage,
                             int siteInfoUsage, int siteInfoOverusage) {
        MeterIds meters = meterIds;
        if (meters.overuse() == null) return;
        if (usage == 0 && overusage == 0 && siteInfoUsage == 0 && siteInfoOverusage == 0) return;

        PolarLicenseKey license = licenses.get(apiKey);
        if (license == null) {
            logger.error("Could not report usage, unknown API key: " + apiKey);
            return;
        }

        PolarSubscription subscription = subcriptions.get(apiKey);
        if (subscription == null) {
            logger.error("Could not report usage, no subscription for API key: " + apiKey);
            return;
        }

        String apiPath = "/v1/events/ingest";
        String ts = snapshotTime
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        List<Map<String, Object>> events = new ArrayList<>();

        if (usage > 0 || overusage > 0) {
            events.add(Map.of(
                    "name", "api_query",
                    "timestamp", ts,
                    "customer_id", license.customerId(),
                    "metadata",
                        Map.of("api_query_use", usage,
                                "api_query_excess", overusage)
            ));
        }

        if (siteInfoUsage > 0 || siteInfoOverusage > 0) {
            events.add(Map.of(
                    "name", "api_site_info",
                    "timestamp", ts,
                    "customer_id", license.customerId(),
                    "metadata",
                        Map.of("api_site_info_use", siteInfoUsage,
                                "api_site_info_excess", siteInfoOverusage)
            ));
        }

        if (events.isEmpty()) return;

        Map<String, Object> request = Map.of(
                "key", apiKey,
                "events", events
        );

        URI uri = URI.create(baseUri + apiPath);

        HttpRequest req = requestBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(request)))
                .build();

        try {
            var rsp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (rsp.statusCode() != 200) {
                logger.error("Bad status code form polar API: {} {}", rsp.statusCode(), rsp.body());
            }
        } catch (InterruptedException | IOException ex) {
            logger.error("Error in talking to polar API", ex);
        }

        var meterUse = fetchMeterReading(meters.overuse(), subscription);
        if (meterUse.isPresent()) {
            apiOveruseForPeriod.put(apiKey, meterUse.getAsLong());
        }
        else {
            logger.error("Failed to get API use meter reading, falling back to estimate");
            apiOveruseForPeriod.merge(apiKey, (long) overusage, Long::sum);
        }

        if (meters.siteInfoOveruse() != null) {
            var siteInfoMeterUse = fetchMeterReading(meters.siteInfoOveruse(), subscription);
            if (siteInfoMeterUse.isPresent()) {
                siteInfoOveruseForPeriod.put(apiKey, siteInfoMeterUse.getAsLong());
            }
            else {
                logger.error("Failed to get site info meter reading, falling back to estimate");
                siteInfoOveruseForPeriod.merge(apiKey, (long) siteInfoOverusage, Long::sum);
            }
        }
    }

    public OptionalLong getApiOveruseEstimate(ApiLicense license) {
        Long val = apiOveruseForPeriod.get(license.key());
        if (val == null) {
            return OptionalLong.empty();
        } else {
            return OptionalLong.of(val);
        }
    }

    public OptionalLong getSiteInfoOveruseEstimate(ApiLicense license) {
        Long val = siteInfoOveruseForPeriod.get(license.key());
        if (val == null) {
            return OptionalLong.empty();
        } else {
            return OptionalLong.of(val);
        }
    }

    public void stop() {
        if (scheduledExecutor != null) {
            scheduledExecutor.shutdownNow();
        }
        if (client != null) {
            client.shutdownNow();
        }
        virtualExecutor.shutdownNow();
    }
}

// https://polar.sh/docs/api-reference/subscriptions/list

record PolarSubscriptionApiRspModel(List<PolarSubscriptionApiItemModel> items) {}
record PolarSubscriptionApiItemModel(String status,
                                     String current_period_start,
                                     String current_period_end,
                                     PolarSubscriptionApiProductModel product
                                     ) {

    public boolean hasBenefitId(String benefitId) {
        if (product == null || product.benefits() == null)
            return false;

        return product.benefits().stream().anyMatch(ben -> benefitId.equals(ben.id()));
    }
}
record PolarSubscriptionApiProductModel(List<PolarSubscriptionApiBenefitModel> benefits) {}
record PolarSubscriptionApiBenefitModel(String id) {}

// https://polar.sh/docs/api-reference/meters/list
record PolarMetersApiListRspModel(List<PolarMetersApiMeterModel> items) {}
record PolarMetersApiMeterModel(String name, String id) {}

// https://polar.sh/docs/api-reference/meters/get-quantities
record PolarMeterQuantityApiRspModel(long total) {}
