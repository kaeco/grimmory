package org.booklore.service.whispersync;

import org.booklore.config.AppProperties;
import org.booklore.service.whispersync.WhispersyncClient.AudioPosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class WhispersyncClientTest {

    private AppProperties.Whispersync settings;
    private MockRestServiceServer server;
    private WhispersyncClient client;

    @BeforeEach
    void setUp() {
        settings = new AppProperties.Whispersync();
        settings.setEnabled(true);
        settings.setUrl("http://whispersync.test:3005/");
        settings.setUsername("Kacie");
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new WhispersyncClient(settings, builder.build());
    }

    @Test
    @DisplayName("is disabled unless enabled, with a url and a username")
    void isEnabledNeedsEverything() {
        assertTrue(client.isEnabled());
        settings.setUsername("");
        assertFalse(client.isEnabled());
        settings.setUsername("Kacie");
        settings.setEnabled(false);
        assertFalse(client.isEnabled());
    }

    @Test
    @DisplayName("only the configured user is synced, ignoring case")
    void onlyConfiguredUserIsSynced() {
        assertTrue(client.isSyncedUser("kacie"));
        assertFalse(client.isSyncedUser("someone-else"));
        assertFalse(client.isSyncedUser(null));
    }

    @Test
    @DisplayName("mapped ids accept numbers and numeric strings and drop anything else")
    void fetchMappedBookIds() {
        server.expect(requestTo("http://whispersync.test:3005/api/mapped-ids"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"ids\":[7,\"12\",\"../x\",null]}", MediaType.APPLICATION_JSON));

        assertEquals(Set.of(7L, 12L), client.fetchMappedBookIds());
        server.verify();
    }

    @Test
    @DisplayName("mapped ids are empty when whispersync is down")
    void fetchMappedBookIdsOnError() {
        server.expect(requestTo("http://whispersync.test:3005/api/mapped-ids"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY));

        assertTrue(client.fetchMappedBookIds().isEmpty());
    }

    @Test
    @DisplayName("reads an audio position and passes the device progress")
    void fetchAudioPosition() {
        server.expect(requestTo("http://whispersync.test:3005/position/42?kobo_progress_percent=10.5"))
                .andRespond(withSuccess("""
                        {"locator":{"location_source":"OEBPS/c2.xhtml","location_type":"KoboSpan",
                        "location_value":"kobo.2.2","progress_percent":42.5,
                        "content_source_progress_percent":80.0}}
                        """, MediaType.APPLICATION_JSON));

        Optional<AudioPosition> position = client.fetchAudioPosition(42, 10.5f);

        assertTrue(position.isPresent());
        assertEquals("OEBPS/c2.xhtml", position.get().locationSource());
        assertEquals("kobo.2.2", position.get().locationValue());
        assertEquals(42.5f, position.get().progressPercent());
        assertEquals(80.0f, position.get().contentSourceProgressPercent());
        server.verify();
    }

    @Test
    @DisplayName("a book without a map gives no audio position")
    void fetchAudioPositionNotFound() {
        server.expect(requestTo("http://whispersync.test:3005/position/42"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertTrue(client.fetchAudioPosition(42, null).isEmpty());
    }

    @Test
    @DisplayName("a locator missing its source, value or percentage is ignored")
    void parseAudioPositionRejectsIncompleteLocators() {
        assertTrue(WhispersyncClient.parseAudioPosition(null).isEmpty());
        assertTrue(WhispersyncClient.parseAudioPosition(Map.of()).isEmpty());
        assertTrue(WhispersyncClient.parseAudioPosition(
                Map.of("locator", Map.of("location_value", "kobo.1.1", "progress_percent", 1.0))).isEmpty());
        assertTrue(WhispersyncClient.parseAudioPosition(
                Map.of("locator", Map.of("location_source", "a.xhtml", "location_value", "kobo.1.1"))).isEmpty());
    }

    @Test
    @DisplayName("the location type defaults to KoboSpan")
    void parseAudioPositionDefaultsType() {
        Optional<AudioPosition> position = WhispersyncClient.parseAudioPosition(Map.of("locator",
                Map.of("location_source", "a.xhtml", "location_value", "kobo.1.1", "progress_percent", 3)));

        assertEquals("KoboSpan", position.orElseThrow().locationType());
        assertNull(position.get().contentSourceProgressPercent());
    }

    @Test
    @DisplayName("pushing a Kobo position posts the locator to whispersync")
    void pushKoboPosition() {
        server.expect(requestTo("http://whispersync.test:3005/push-to-abs/42"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"location_source":"OEBPS/c2.xhtml","location_value":"kobo.2.2","progress_percent":42.5}
                        """))
                .andRespond(withSuccess("{\"action\":\"noop\"}", MediaType.APPLICATION_JSON));

        client.pushKoboPosition(42, "OEBPS/c2.xhtml", "kobo.2.2", 42.5f);

        server.verify();
    }

    @Test
    @DisplayName("a failed push never throws")
    void pushKoboPositionSwallowsErrors() {
        server.expect(requestTo("http://whispersync.test:3005/push-to-abs/42"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertDoesNotThrow(() -> client.pushKoboPosition(42, "a.xhtml", "kobo.1.1", 1f));
    }
}
