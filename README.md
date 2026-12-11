# ValFlix

ValFlix is a TMDb front end for Android TV, with a phone layout. It doesn't come with any sources:
it uses the ones you add yourself (Stremio-compatible add-ons, your own Torznab indexer such as
Jackett or Prowlarr, Easynews or Usenet), checks them against your debrid services, and plays them in
the built-in player, another app, or on a cast device.
The app is in `ValFlix/`.

## Download

Install ValFlix from **[adamsbuilds/repo](https://github.com/adamsbuilds/repo/tree/master/valflix)**
(the `valflix/` folder holds official releases, `valflix/beta/` the betas). The app checks there for
updates and installs them over the old version.

## Builds

- **APK:** every push to `main` that touches `ValFlix/` builds a signed APK on GitHub's runners
  (`.github/workflows/valflix.yml`) and attaches it to the `valflix-latest` release here. Screenshot
  and navigation test results go to the `valflix-screens` branch.
- **Decoders:** `valflix-av1.yml` builds the dav1d AV1 decoder and `valflix-mpv.yml` the LGPL mpv
  backup player. Their AARs are kept in `ValFlix/app/libs`; these only need re-running to update them.
- **Playback test:** `valflix-device-test.yml` plays test files on an Android emulator; results go to
  the `valflix-devtest` branch.

### Building it yourself

Open the `ValFlix` folder in Android Studio, or run `gradle assembleRelease` with Gradle 8.11+ and
JDK 17. The build needs your own keys as environment variables or Gradle properties, with the names
listed below, and your own keystore at `ValFlix/app/valflix.keystore`. A build signed with a different
key can't install over the official app.

## Licence and credits

ValFlix is free software, licensed under the **GNU General Public License v3** (see `LICENSE`).
It comes with no warranty.

Parts of ValFlix's release-name parsing and debrid and Easynews handling are adapted from **[Red Light](https://github.com/The-Red-Wizard)** by **The Red Wizard** (GPL-3), which
builds on **Fen Light** by **Tikipeter** (GPL-3). Its release-name parsing traces back to work by
**123Venom**. That code was translated to Kotlin and changed for ValFlix in 2026. Thank you to all of them.

Film and TV information and images come from [TMDb](https://www.themoviedb.org). This product uses
the TMDB API but is not endorsed or certified by TMDB. Episode air times come from
[TVmaze](https://www.tvmaze.com) (CC BY-SA).

Keys and the signing key are never kept in this repository: builds take them from GitHub secrets
(`TMDB_API_KEY`, `TRAKT_CLIENT_ID`, `SIMKL_CLIENT_ID`, `PM_CLIENT_ID`, `OPENSUBTITLES_API_KEY`,
`PUNCHPLAY_CLIENT_ID`, `MDBLIST_CLIENT_ID`, `LOG_UPLOAD_KEY`, `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`).
