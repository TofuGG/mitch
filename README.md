# Mitchy

**Mitchy** is an unofficial port/fork of [Mitch](https://github.com/gardenappl/mitch) by [gardenapple](https://gardenapple.itch.io/mitch), an Android client for [itch.io](https://itch.io), the indie game storefront.

I noticed that Mitch development had been stopped for a while, but people are still using the app every day — bug reports are still coming in at the [sr.ht issue tracker](https://lists.sr.ht/~gardenapple/mitch-bug-reports). So I thought, why not try to fix bugs and update it myself? That's how this fork started.

Mitchy is an open-source Android app for browsing and installing games from itch.io — a clean, tracker-free alternative to the Play Store for indie games.

  * Download games from itch.io and keep them updated
  * Support for APK downloads as well as HTML5 games
  * itch.io account is not required
  * Blocks trackers and analytics by default
  * Checks for its own updates via GitHub releases
  * Beautiful Material UI adapts to custom color schemes set by game developers
  * Full functionality of itch.io's mobile website
  * Pull to refresh pages in the Browse tab
  * Search itch.io, choose the Browse start page, exclude genres and tags, and use desktop mode
  * Bottom navigation bar with Browse, My Library, Updates and Settings
  * Tapping Browse on a profile page returns to the start page and resets the back stack
  * Choose the built-in downloader or an external app for downloads
  * Theme colors stay readable on game and profile pages, even when a page picks a button color close to its background
  * Bottom navigation bar auto-hides while scrolling and can be kept visible
  * App does not modify pages while a Cloudflare bot check is showing
  * Import an itch.io cookie from Settings
  * Optional Reload page button for the Browse 3-dot menu
  * Remove a game from the library from its page menu
  * Follow a game from its page menu
  * Export browser data (cookies and web-game saves) to a zip file in the Downloads folder
  * Import browser data (cookies and web-game saves) from an exported zip

The app is still in development, some features are planned but not yet implemented.

## Installing

Get the latest APK from the [GitHub Releases](https://github.com/TofuGG/mitch/releases) page.

Other ways to get this app:

* Compile from source (see below)

## Compiling from source

This is a standard Android Studio project, which relies on Gradle.

**Unix-y systems:**

```
git clone https://github.com/TofuGG/mitch.git
cd mitch
./gradlew assembleRelease
```

**Windows:**

```
git clone https://github.com/TofuGG/mitch.git
cd mitch
gradlew.bat assembleRelease
```

The release APK will be written to `app/build/outputs/apk/release/`.

## Updating

Mitchy lists itself in your library and checks the project's [GitHub releases](https://github.com/TofuGG/mitch/releases) for updates, so you'll be notified when a new version is available.

## Changelog

Every release's changes are collected in [Changes.txt](Changes.txt).

## Contributing

Upstream bug reports and translations for the original Mitch project:

* Upstream repository: <https://github.com/gardenappl/mitch>
* Issue tracker: <https://todo.sr.ht/~gardenapple/mitch>
* Translations: <https://hosted.weblate.org/projects/mitch>

For issues with this port, open an issue on <https://github.com/TofuGG/mitch>.
