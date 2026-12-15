package org.booklore.service.whispersync;

import lombok.extern.slf4j.Slf4j;
import org.booklore.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Thin HTTP client for the open-whispersync service, which keeps an alignment map between an
 * ebook's kepub text spans and the matching Audiobookshelf audiobook.
 *
 * <p>Every call is best effort: a failure is logged and swallowed so that a whispersync outage
 * can never break a Kobo sync. The service address is set by the administrator, so this client
 * deliberately does not use the shared outbound client, whose address filter would block a
 * service on a private network. It uses short timeouts because the position lookup runs while
 * the Kobo is waiting for its sync response.
 */
@Slf4j
@Service
public class WhispersyncClient {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT =
            new ParameterizedTypeReference<>() {
            };

    private final AppProperties.Whispersync settings;
    private final RestClient restClient;

    @Autowired
    public WhispersyncClient(AppProperties appProperties) {
        this(appProperties.getWhispersync(), buildRestClient(appProperties.getWhispersync()));
    }

    WhispersyncClient(AppProperties.Whispersync settings, RestClient restClient) {
        this.settings = settings;
        this.restClient = restClient;
    }

    /**
     * An audio position expressed as a Kobo reading position.
     *
     * @param locationSource                chapter file the Kobo reports as the bookmark source
     * @param locationType                  bookmark location type, normally {@code KoboSpan}
     * @param locationValue                 the koboSpan id
     * @param progressPercent               whole-book progress, 0 to 100
     * @param contentSourceProgressPercent  progress within the chapter, 0 to 100, if known
     */
    public record AudioPosition(String locationSource,
                                String locationType,
                                String locationValue,
                                float progressPercent,
                                Float contentSourceProgressPercent) {
    }

    /**
     * Where the audiobook is, as a KOReader position.
     *
     * @param audioAhead  true when the audio is clearly further on than the position KOReader sent
     * @param xpointer    KOReader position path of the sentence the audio has reached
     * @param percentage  whole-book progress as KOReader reports it, 0 to 1
     */
    public record KoreaderPosition(boolean audioAhead, String xpointer, float percentage) {
    }

    public boolean isEnabled() {
        return settings != null
                && settings.isEnabled()
                && StringUtils.hasText(settings.getUrl())
                && StringUtils.hasText(settings.getUsername());
    }

    /**
     * Audiobookshelf holds one listening position per book for one person, so whispersync is
     * tied to a single Grimmory user. Other users are never synced.
     */
    public boolean isSyncedUser(String username) {
        return isEnabled() && settings.getUsername().equalsIgnoreCase(username);
    }

    /** Ids of the Grimmory books that have a built alignment map. Empty on any error. */
    public Set<Long> fetchMappedBookIds() {
        Set<Long> ids = new LinkedHashSet<>();
        try {
            Map<String, Object> body = restClient.get()
                    .uri(baseUri().path("/api/mapped-ids").build().toUri())
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JSON_OBJECT);
            if (body != null && body.get("ids") instanceof List<?> list) {
                for (Object id : list) {
                    Long parsed = toLong(id);
                    if (parsed != null) {
                        ids.add(parsed);
                    }
                }
            }
        } catch (RestClientException | IllegalArgumentException e) {
            log.warn("Whispersync: could not fetch mapped book ids: {}", e.getMessage());
        }
        return ids;
    }

    /**
     * The current Audiobookshelf listening position for a book, translated to a Kobo position.
     * Empty when the book has no map, Audiobookshelf has no position, or the call fails.
     *
     * @param deviceProgressPercent the whole-book progress Grimmory already holds, if any
     */
    public Optional<AudioPosition> fetchAudioPosition(long bookId, Float deviceProgressPercent) {
        try {
            UriComponentsBuilder uri = baseUri().pathSegment("position", String.valueOf(bookId));
            if (deviceProgressPercent != null) {
                uri.queryParam("kobo_progress_percent", deviceProgressPercent);
            }
            Map<String, Object> body = restClient.get()
                    .uri(uri.build().toUri())
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JSON_OBJECT);
            return parseAudioPosition(body);
        } catch (RestClientException | IllegalArgumentException e) {
            log.debug("Whispersync: no audio position for book {}: {}", bookId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Tells whispersync where the Kobo is. Whispersync decides whether Audiobookshelf should
     * move, and only ever writes when its own write switch is on.
     */
    @Async
    public void pushKoboPosition(long bookId, String locationSource, String locationValue, Float progressPercent) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("location_source", locationSource);
            payload.put("location_value", locationValue);
            payload.put("progress_percent", progressPercent);
            Map<String, Object> result = restClient.post()
                    .uri(baseUri().pathSegment("push-to-abs", String.valueOf(bookId)).build().toUri())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(JSON_OBJECT);
            log.debug("Whispersync: push for book {} -> {}", bookId, result);
        } catch (RestClientException | IllegalArgumentException e) {
            log.debug("Whispersync: push skipped for book {}: {}", bookId, e.getMessage());
        }
    }

    /**
     * The audiobook position as a KOReader position, with whispersync's verdict on whether it is
     * ahead of what KOReader last saved. Empty when the book has no map, Audiobookshelf has no
     * position, or the call fails.
     *
     * @param xpointer   the position path KOReader last saved, if any
     * @param percentage the progress KOReader last saved as 0 to 1, if any
     */
    public Optional<KoreaderPosition> fetchKoreaderPosition(long bookId, String xpointer, Float percentage) {
        try {
            UriComponentsBuilder uri = baseUri().pathSegment("koreader", "position", String.valueOf(bookId));
            Map<String, Object> variables = new HashMap<>();
            if (StringUtils.hasText(xpointer)) {
                uri.queryParam("xpointer", "{xpointer}");
                variables.put("xpointer", xpointer);
            }
            if (percentage != null) {
                uri.queryParam("percentage", "{percentage}");
                variables.put("percentage", percentage);
            }
            URI target = uri.encode().buildAndExpand(variables).toUri();
            Map<String, Object> body = restClient.get()
                    .uri(target)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JSON_OBJECT);
            return parseKoreaderPosition(body);
        } catch (RestClientException | IllegalArgumentException e) {
            log.debug("Whispersync: no KOReader position for book {}: {}", bookId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Tells whispersync where KOReader is. Whispersync decides whether Audiobookshelf should
     * move, and only ever writes when its own write switch is on.
     */
    @Async
    public void pushKoreaderPosition(long bookId, String xpointer) {
        if (!StringUtils.hasText(xpointer)) {
            return;
        }
        try {
            Map<String, Object> result = restClient.post()
                    .uri(baseUri().pathSegment("koreader", "push-to-abs", String.valueOf(bookId)).build().toUri())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("xpointer", xpointer))
                    .retrieve()
                    .body(JSON_OBJECT);
            log.debug("Whispersync: KOReader push for book {} -> {}", bookId, result);
        } catch (RestClientException | IllegalArgumentException e) {
            log.debug("Whispersync: KOReader push skipped for book {}: {}", bookId, e.getMessage());
        }
    }

    static Optional<KoreaderPosition> parseKoreaderPosition(Map<String, Object> body) {
        if (body == null) {
            return Optional.empty();
        }
        String xpointer = toText(body.get("xpointer"));
        Float percentage = toFloat(body.get("percentage"));
        if (xpointer == null || percentage == null) {
            return Optional.empty();
        }
        return Optional.of(new KoreaderPosition(Boolean.TRUE.equals(body.get("audio_ahead")), xpointer, percentage));
    }

    static Optional<AudioPosition> parseAudioPosition(Map<String, Object> body) {
        if (body == null || !(body.get("locator") instanceof Map<?, ?> locator)) {
            return Optional.empty();
        }
        String source = toText(locator.get("location_source"));
        String value = toText(locator.get("location_value"));
        Float percent = toFloat(locator.get("progress_percent"));
        if (source == null || value == null || percent == null) {
            return Optional.empty();
        }
        String type = toText(locator.get("location_type"));
        return Optional.of(new AudioPosition(
                source,
                type != null ? type : "KoboSpan",
                value,
                percent,
                toFloat(locator.get("content_source_progress_percent"))));
    }

    private UriComponentsBuilder baseUri() {
        return UriComponentsBuilder.fromUriString(settings.getUrl().strip().replaceAll("/+$", ""));
    }

    private static RestClient buildRestClient(AppProperties.Whispersync settings) {
        Duration timeout = Duration.ofMillis(settings != null ? settings.getTimeoutMs() : 4000);
        // Plain HTTP/1.1 only: the default asks for an HTTP/2 upgrade, which whispersync's server
        // does not support and which breaks request bodies on POST.
        HttpClient httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(factory).build();
    }

    private static String toText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Float toFloat(Object value) {
        return value instanceof Number number ? number.floatValue() : null;
    }

    private static Long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && text.matches("\\d{1,18}")) {
            return Long.parseLong(text);
        }
        return null;
    }
}
