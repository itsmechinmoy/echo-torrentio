# Echo Torrentio Extension

An extension for [Echo](https://github.com/brahmkshatriya/echo) to browse, search, and stream Anime, Movies, and TV Series via [Torrentio](https://torrentio.strem.fun) torrents and Debrid providers.

## Features

- **Unified Anime + Movies + TV Series**:
  - **Anime**: Catalog, search, and rich details via **AniList GraphQL**, episode metadata and TVDB artwork via **Ani.zip**, and episode mappings via **Kitsu**.
  - **Movies & TV Series**: Catalog, search, and full episode listings via **AIOMetadata**.
- **Built-in Torrent Streaming**:
  - A small Kotlin BitTorrent client (trackers, DHT, piece verification, seeking) that feeds Echo's player directly.
  - Download only: no seeding, encryption or uTP. Not available on Echo for web.
- **Debrid Provider Support**:
  - Stream direct high-speed HTTPS links from **RealDebrid**, **AllDebrid**, **Premiumize**, **DebridLink**, or **TorBox** when configured in extension settings.
- **Home Feed**:
  - Tabs for **Trending Anime**, **Popular Movies**, **Popular Series**, and **Latest Anime**.
- **Search & Quick Search**:
  - Multi-tab search (**All**, **Anime**, **Movies**, **TV Series**) with instant parallel query execution.
  - Direct ID lookup support for IMDb IDs (`tt...`) and AniList IDs (`anime:...` or pure numbers).
- **Settings**:
  - Debrid Provider selection (`None (P2P Torrent Streaming)`, `RealDebrid`, `AllDebrid`, `Premiumize`, `DebridLink`, `TorBox`).
  - Debrid API Key / Token input.
  - Preferred Anime Title Language (`Romaji`, `English`, `Native`).

## Development
Requires JDK 21.

```bash
./gradlew wasmWasiWasmtimeTest echoCheck echoPackage
```
The package is written to `build/echo/`.

## Author

- **itsmechinmoy** ([GitHub](https://github.com/itsmechinmoy))
