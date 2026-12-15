# Audiobookshelf sync with open-whispersync

Grimmory can keep a Kobo reading position and an Audiobookshelf listening position in step,
using [open-whispersync](https://github.com/jstriblet/open-whispersync). Whispersync aligns the
audiobook narration with the ebook text once per book, then translates a position either way.

This feature is off by default.

## How it behaves

- **Audio to Kobo.** When the Kobo syncs, Grimmory asks whispersync where Audiobookshelf is. If
  that is further along than the position Grimmory holds, it is written into the Kobo progress
  and delivered in the same sync. The reader is only ever moved forward.
- **Kobo to audio.** When the Kobo reports a position, Grimmory tells whispersync. Whispersync
  decides whether Audiobookshelf should move, and only writes when its own
  `WHISPERSYNC_ALLOW_ABS_WRITE=1` switch is on.
- **Failures are ignored.** If whispersync is down or slow (default limit 4 seconds), the Kobo
  sync carries on as normal.

## Running from GitHub Actions images

On a fork, `.github/workflows/fork-whispersync-image.yml` runs the tests and publishes the image
as `ghcr.io/<you>/grimmory:whispersync` when the feature branch is pushed. In the whispersync
fork, the existing image workflow publishes `ghcr.io/<you>/open-whispersync:grimmory-support`.
`deploy/compose/whispersync/` runs both, plus MariaDB, from those images: copy `.env.example`
to `.env`, fill it in, then `docker compose pull` and `docker compose up -d`. In that stack
Grimmory reaches whispersync at `http://whispersync:3005`, so the settings below are already
filled in. You still need to make a kepub and add each book on the whispersync page.

## Setup

1. Run whispersync and build an alignment map for each book. Use the Grimmory book id as the
   **Book id**. Give it the same kepub that Grimmory serves to the Kobo: Grimmory converts with
   `kepubify`, so convert the EPUB with the same version (the Docker image pins 4.0.4).
2. Set these environment variables on Grimmory:

   | Variable | Meaning |
   | --- | --- |
   | `WHISPERSYNC_ENABLED` | `true` to turn the feature on (default `false`) |
   | `WHISPERSYNC_URL` | Address of the whispersync service, e.g. `http://whispersync:3005` |
   | `WHISPERSYNC_USERNAME` | The one Grimmory user to sync (required) |
   | `WHISPERSYNC_TIMEOUT_MS` | Connect and read limit in milliseconds (default `4000`) |

3. Press Sync on the Kobo.

## Limits

- One user only. An Audiobookshelf listening position belongs to one person, so only the
  named user is synced and everyone else is ignored.
- The book must have an EPUB as its primary file and a built whispersync map.
- A position moved by audio updates the Kobo progress only. The web reader position is not
  changed.

## KOReader

Whispersync also works with KOReader's own progress sync, through Grimmory's KOReader sync
server. It needs the book in Grimmory to be the **same kepub file** that whispersync built its
map from (for example a `.kepub.epub` you converted before adding it to Grimmory) and KOReader
to read that same file, which it does when it downloads the book from Grimmory.

- **KOReader saves a position:** Grimmory tells whispersync, which turns KOReader's position
  path into a sentence and then an audio time. Moving Audiobookshelf is still off unless
  `WHISPERSYNC_ALLOW_ABS_WRITE=1`, and it never moves the audio backward.
- **KOReader asks for the position:** if the audiobook is clearly ahead of the saved position
  (more than 0.1% of the book), Grimmory answers with the audiobook's sentence, shown in KOReader
  as coming from the device "Audiobookshelf". Otherwise the saved position is returned as usual.
  Whether KOReader jumps there automatically or asks first is set in KOReader's progress sync menu.

Only the Grimmory user named in `WHISPERSYNC_USERNAME` is synced, and only EPUB books with a map.

### Setting up KOReader sync

1. In Grimmory open Settings, then Device, then **KOReader Sync Configuration**. Turn on
   **Enable KOReader Sync** and set a **KOReader Username** and **KOReader Password**
   (at least 8 characters). The page also shows the **KOReader API Path**.
2. In KOReader open the Tools menu, then **Progress sync**, choose **Custom sync server** and enter
   your Grimmory address followed by that API path. Then register or log in with the KOReader
   username and password from step 1.
3. Leave the document matching method on its default (the file's content, not its name), because
   Grimmory finds the book by that hash.

Menu names vary a little between KOReader versions.
