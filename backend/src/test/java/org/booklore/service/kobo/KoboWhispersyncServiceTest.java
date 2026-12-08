package org.booklore.service.kobo;

import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.BookLoreUserEntity;
import org.booklore.model.entity.UserBookFileProgressEntity;
import org.booklore.model.entity.UserBookProgressEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.repository.BookRepository;
import org.booklore.repository.UserBookFileProgressRepository;
import org.booklore.repository.UserBookProgressRepository;
import org.booklore.repository.UserRepository;
import org.booklore.service.whispersync.WhispersyncClient;
import org.booklore.service.whispersync.WhispersyncClient.AudioPosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KoboWhispersyncServiceTest {

    private static final long USER_ID = 5L;
    private static final long BOOK_ID = 42L;
    private static final long FILE_ID = 420L;

    @Mock private WhispersyncClient client;
    @Mock private UserRepository userRepository;
    @Mock private UserBookProgressRepository progressRepository;
    @Mock private UserBookFileProgressRepository fileProgressRepository;
    @Mock private BookRepository bookRepository;
    @InjectMocks private KoboWhispersyncService service;

    private BookLoreUserEntity user;

    @BeforeEach
    void setUp() {
        user = new BookLoreUserEntity();
        user.setId(USER_ID);
        user.setUsername("kacie");

        BookFileEntity epub = mock(BookFileEntity.class);
        when(epub.getId()).thenReturn(FILE_ID);
        when(epub.getBookType()).thenReturn(BookFileType.EPUB);
        BookEntity book = mock(BookEntity.class);
        when(book.getId()).thenReturn(BOOK_ID);
        when(book.getPrimaryBookFile()).thenReturn(epub);

        when(client.isEnabled()).thenReturn(true);
        when(client.isSyncedUser("kacie")).thenReturn(true);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(client.fetchMappedBookIds()).thenReturn(Set.of(BOOK_ID));
        when(bookRepository.findByIdWithBookFiles(BOOK_ID)).thenReturn(Optional.of(book));
        when(fileProgressRepository.findByUserIdAndBookFileId(USER_ID, FILE_ID)).thenReturn(Optional.empty());
    }

    private static AudioPosition audioAt(float percent) {
        return new AudioPosition("OEBPS/c2.xhtml", "KoboSpan", "kobo.2.2", percent, 80f);
    }

    private UserBookProgressEntity progressAt(Float kobo, Float epub) {
        UserBookProgressEntity progress = UserBookProgressEntity.builder().user(user).build();
        progress.setKoboProgressPercent(kobo);
        progress.setEpubProgressPercent(epub);
        when(progressRepository.findByUserIdAndBookId(USER_ID, BOOK_ID)).thenReturn(Optional.of(progress));
        return progress;
    }

    @Test
    @DisplayName("does nothing when whispersync is not enabled")
    void disabled() {
        when(client.isEnabled()).thenReturn(false);

        service.applyAudioPositions(USER_ID);

        verify(client, never()).fetchMappedBookIds();
    }

    @Test
    @DisplayName("does nothing for a user other than the configured one")
    void otherUser() {
        when(client.isSyncedUser("kacie")).thenReturn(false);

        service.applyAudioPositions(USER_ID);

        verify(client, never()).fetchMappedBookIds();
        verify(progressRepository, never()).save(any());
    }

    @Test
    @DisplayName("moves the Kobo position forward when the audio is further along")
    void audioAhead() {
        UserBookProgressEntity progress = progressAt(10f, null);
        when(client.fetchAudioPosition(BOOK_ID, 10f)).thenReturn(Optional.of(audioAt(42.5f)));
        Instant before = Instant.now();

        service.applyAudioPositions(USER_ID);

        assertEquals(42.5f, progress.getKoboProgressPercent());
        assertEquals("kobo.2.2", progress.getKoboLocation());
        assertEquals("KoboSpan", progress.getKoboLocationType());
        assertEquals("OEBPS/c2.xhtml", progress.getKoboLocationSource());
        assertFalse(progress.getKoboProgressReceivedTime().isBefore(before));
        verify(progressRepository).save(progress);

        ArgumentCaptor<UserBookFileProgressEntity> file = ArgumentCaptor.forClass(UserBookFileProgressEntity.class);
        verify(fileProgressRepository).save(file.capture());
        assertEquals(80f, file.getValue().getContentSourceProgressPercent());
        assertEquals(42.5f, file.getValue().getProgressPercent());
        assertNull(file.getValue().getLastReadTime());
    }

    @Test
    @DisplayName("creates the progress row when the book has not been read yet")
    void noProgressYet() {
        when(progressRepository.findByUserIdAndBookId(USER_ID, BOOK_ID)).thenReturn(Optional.empty());
        when(client.fetchAudioPosition(BOOK_ID, null)).thenReturn(Optional.of(audioAt(5f)));

        service.applyAudioPositions(USER_ID);

        ArgumentCaptor<UserBookProgressEntity> saved = ArgumentCaptor.forClass(UserBookProgressEntity.class);
        verify(progressRepository).save(saved.capture());
        assertEquals(5f, saved.getValue().getKoboProgressPercent());
    }

    @Test
    @DisplayName("never moves the reader backward")
    void audioBehind() {
        UserBookProgressEntity progress = progressAt(60f, null);
        when(client.fetchAudioPosition(BOOK_ID, 60f)).thenReturn(Optional.of(audioAt(42.5f)));

        service.applyAudioPositions(USER_ID);

        assertEquals(60f, progress.getKoboProgressPercent());
        verify(progressRepository, never()).save(any());
    }

    @Test
    @DisplayName("treats a further-along web reader position as the device position")
    void webReaderIsFurther() {
        UserBookProgressEntity progress = progressAt(10f, 70f);
        when(client.fetchAudioPosition(BOOK_ID, 70f)).thenReturn(Optional.of(audioAt(42.5f)));

        service.applyAudioPositions(USER_ID);

        assertEquals(10f, progress.getKoboProgressPercent());
        verify(progressRepository, never()).save(any());
    }

    @Test
    @DisplayName("ignores a gain smaller than the forward margin")
    void withinMargin() {
        progressAt(42.45f, null);
        when(client.fetchAudioPosition(BOOK_ID, 42.45f)).thenReturn(Optional.of(audioAt(42.5f)));

        service.applyAudioPositions(USER_ID);

        verify(progressRepository, never()).save(any());
    }

    @Test
    @DisplayName("skips a book that has no audio position")
    void noAudioPosition() {
        progressAt(10f, null);
        when(client.fetchAudioPosition(BOOK_ID, 10f)).thenReturn(Optional.empty());

        service.applyAudioPositions(USER_ID);

        verify(progressRepository, never()).save(any());
    }

    @Test
    @DisplayName("skips a book without an EPUB as its primary file")
    void notAnEpub() {
        BookEntity audioOnly = mock(BookEntity.class);
        BookFileEntity audio = mock(BookFileEntity.class);
        when(audio.getBookType()).thenReturn(BookFileType.AUDIOBOOK);
        when(audioOnly.getPrimaryBookFile()).thenReturn(audio);
        when(bookRepository.findByIdWithBookFiles(BOOK_ID)).thenReturn(Optional.of(audioOnly));

        service.applyAudioPositions(USER_ID);

        verify(client, never()).fetchAudioPosition(anyLong(), any());
    }

    @Test
    @DisplayName("one failing book does not stop the others")
    void oneBadBookDoesNotStopTheRest() {
        when(client.fetchMappedBookIds()).thenReturn(new java.util.LinkedHashSet<>(java.util.List.of(99L, BOOK_ID)));
        when(bookRepository.findByIdWithBookFiles(99L)).thenThrow(new IllegalStateException("boom"));
        progressAt(10f, null);
        when(client.fetchAudioPosition(BOOK_ID, 10f)).thenReturn(Optional.of(audioAt(42.5f)));

        assertDoesNotThrow(() -> service.applyAudioPositions(USER_ID));

        verify(progressRepository).save(any(UserBookProgressEntity.class));
    }

    @Test
    @DisplayName("passes a Kobo position to whispersync for the configured user only")
    void koboPositionReceived() {
        service.onKoboPositionReceived(user, BOOK_ID, "OEBPS/c2.xhtml", "kobo.2.2", 42.5f);
        verify(client).pushKoboPosition(BOOK_ID, "OEBPS/c2.xhtml", "kobo.2.2", 42.5f);

        when(client.isSyncedUser("kacie")).thenReturn(false);
        service.onKoboPositionReceived(user, BOOK_ID, "OEBPS/c3.xhtml", "kobo.3.1", 60f);
        verify(client, never()).pushKoboPosition(eq(BOOK_ID), eq("OEBPS/c3.xhtml"), any(), anyFloat());
    }

    @Test
    @DisplayName("does not push a Kobo position that has no location")
    void koboPositionWithoutLocation() {
        service.onKoboPositionReceived(user, BOOK_ID, null, null, 42.5f);

        verify(client, never()).pushKoboPosition(anyLong(), any(), any(), any());
    }
}
