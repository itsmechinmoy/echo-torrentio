plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.torrentio"
    version = "1.0.0"
    versionCode = 1
    minEchoVersion = "0.1.0"

    author("itsmechinmoy", "https://github.com/itsmechinmoy")
    repoUrl = "https://github.com/itsmechinmoy/echo-torrentio"
    license = "GPL-3.0"

    extension("torrentio") {
        name = "Torrentio"
        description = "Stream Anime, Movies, and TV Series via Torrentio torrents and Debrid providers."
        icon = "icon.png"
        tags("video", "torrent")

        permissions {
            // Trackers, peers and Debrid hosts are not known in advance.
            http("*")
            tcp("*:*")
            udp("*:*")
        }
    }
}
