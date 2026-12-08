package org.booklore.service.kobo;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.BookLoreUserEntity;
import org.booklore.model.entity.UserBookFileProgressEntity;
import org.booklore.model.entity.UserBookProgressEntity;
import org.booklore.repository.BookRepository;
import org.booklore.repository.UserBookFileProgressRepository;
import org.booklore.repository.UserBookProgressRepository;
import org.booklore.repository.UserRepository;
import org.booklore.service.whispersync.WhispersyncClient;
import org.booklore.service.whispersync.WhispersyncClient.AudioPosition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps a Kobo reading position and an Audiobookshelf listening position in step, using an
 * open-whispersync service that knows how the audiobook lines up with the ebook text.
 *
 * <p>Audio to Kobo: just before a library sync collects the reading states to send, an audio
 * position that is further along than the position Grimmory holds is written into the Kobo
 * progress fields, so the same sync delivers it. This only ever moves the reader forward.
 *
 * <p>Kobo to audio: when the Kobo reports a position, whispersync is told. It decides whether
 * Audiobookshelf should move and only writes when its own write switch is on.
 *
 * <p>Only the single user named in the settings is synced, because the Audiobookshelf position
 * belongs to one person.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KoboWhispersyncService {

    /** An audio position must be at least this many percentage points ahead to be applied. */
    static final float FORWARD_EPSILON_PERCENT = 0.1f;

    private final WhispersyncClient whispersyncClient;
    private final UserRepository userRepository;
    private final UserBookProgressRepository progressRepository;
    private final UserBookFileProgressRepository fileProgressRepository;
    private final BookRepository bookRepository;

    /** Applies any newer audio positions for the user. Never throws for a single bad book. */
    @Transactional
    public void applyAudioPositions(Long userId) {
        if (!whispersyncClient.isEnabled()) {
            return;
        }
        BookLoreUserEntity user = userRepository.findById(userId).orElse(null);
        if (user == null || !whispersyncClient.isSyncedUser(user.getUsername())) {
            return;
        }

        Set<Long> mappedBookIds = whispersyncClient.fetchMappedBookIds();
        for (Long bookId : mappedBookIds) {
            try {
                applyAudioPosition(user, bookId);
            } catch (RuntimeException e) {
                log.warn("Whispersync: skipped book {}: {}", bookId, e.getMessage());
            }
        }
    }

    /** Tells whispersync about a position the Kobo has just reported. */
    public void onKoboPositionReceived(BookLoreUserEntity user,
                                       Long bookId,
                                       String locationSource,
                                       String locationValue,
                                       Float progressPercent) {
        if (user == null || bookId == null || !whispersyncClient.isSyncedUser(user.getUsername())) {
            return;
        }
        if (locationSource == null || locationValue == null) {
            return;
        }
        whispersyncClient.pushKoboPosition(bookId, locationSource, locationValue, progressPercent);
    }

    private void applyAudioPosition(BookLoreUserEntity user, Long bookId) {
        BookEntity book = bookRepository.findByIdWithBookFiles(bookId).orElse(null);
        BookFileEntity epubFile = book == null ? null : KoboEpubUtils.getSyncedEpubFile(book);
        if (epubFile == null) {
            return;
        }

        UserBookProgressEntity progress = progressRepository.findByUserIdAndBookId(user.getId(), bookId).orElse(null);
        Float deviceProgress = furthestProgress(progress);

        Optional<AudioPosition> audio = whispersyncClient.fetchAudioPosition(bookId, deviceProgress);
        if (audio.isEmpty()) {
            return;
        }
        AudioPosition position = audio.get();

        // Forward only: never move the reader backward or sideways.
        float current = deviceProgress == null ? -1f : deviceProgress;
        if (position.progressPercent() <= current + FORWARD_EPSILON_PERCENT) {
            return;
        }

        if (progress == null) {
            progress = UserBookProgressEntity.builder().user(user).book(book).build();
        }
        progress.setKoboProgressPercent(position.progressPercent());
        progress.setKoboLocation(position.locationValue());
        progress.setKoboLocationType(position.locationType());
        progress.setKoboLocationSource(position.locationSource());
        // A received time newer than the last sent time is what makes the library sync include
        // this book, and it keeps the Kobo position ahead of any older web reader position.
        progress.setKoboProgressReceivedTime(Instant.now());
        progressRepository.save(progress);

        UserBookFileProgressEntity fileProgress = fileProgressRepository
                .findByUserIdAndBookFileId(user.getId(), epubFile.getId())
                .orElseGet(() -> UserBookFileProgressEntity.builder().user(user).bookFile(epubFile).build());
        fileProgress.setContentSourceProgressPercent(position.contentSourceProgressPercent());
        if (fileProgress.getProgressPercent() == null || fileProgress.getProgressPercent() < position.progressPercent()) {
            fileProgress.setProgressPercent(position.progressPercent());
        }
        // The last read time is left alone on purpose: setting it would make the web reader
        // look newer than the Kobo's own next bookmark and block that bookmark.
        fileProgressRepository.save(fileProgress);

        log.info("Whispersync: moved book {} forward to {} ({}%), was {}%",
                bookId, position.locationValue(), position.progressPercent(), deviceProgress);
    }

    private static Float furthestProgress(UserBookProgressEntity progress) {
        if (progress == null) {
            return null;
        }
        Float kobo = progress.getKoboProgressPercent();
        Float epub = progress.getEpubProgressPercent();
        if (kobo == null) {
            return epub;
        }
        if (epub == null) {
            return kobo;
        }
        return Math.max(kobo, epub);
    }
}
