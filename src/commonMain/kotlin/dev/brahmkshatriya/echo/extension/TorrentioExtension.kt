@file:OptIn(kotlin.time.ExperimentalTime::class)

package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.extension.torrent.KtorNet
import dev.brahmkshatriya.echo.extension.torrent.PeerAddress
import dev.brahmkshatriya.echo.extension.torrent.TorrentSession
import dev.brahmkshatriya.echo.extension.torrent.TorrentStream
import dev.brahmkshatriya.echo.extension.torrent.hexToBytes
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.ChoiceOption
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.toStreamMedia
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Extension("torrentio")
val torrentio = extension {
    val debridProvider by settings.choice(
        key = "debrid_provider",
        title = "Debrid Provider",
        options = listOf(
            ChoiceOption("none", "None (P2P Torrent Streaming)"),
            ChoiceOption("realdebrid", "RealDebrid"),
            ChoiceOption("alldebrid", "AllDebrid"),
            ChoiceOption("premiumize", "Premiumize"),
            ChoiceOption("debridlink", "DebridLink"),
            ChoiceOption("torbox", "TorBox"),
        ),
        default = "none",
        summary = "Select Debrid provider for direct downloads (or None for P2P Torrents)",
    )
    val debridToken by settings.text(
        key = "debrid_token",
        title = "Debrid API Key / Token",
        secret = true,
        summary = "API token for your selected Debrid service",
    )
    val titleLanguage by settings.choice(
        key = "title_lang",
        title = "Preferred Anime Title Language",
        options = listOf(
            ChoiceOption("romaji", "Romaji"),
            ChoiceOption("english", "English"),
            ChoiceOption("native", "Native"),
        ),
        default = "romaji",
    )
    val showSpecials by settings.switch(
        key = "show_specials",
        title = "Show Specials (Season 0)",
        default = false,
    )
    val showUpcoming by settings.switch(
        key = "show_upcoming",
        title = "Show Upcoming Episodes",
        default = true,
    )

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
    val net = KtorNet(http)
    val sessions = mutableMapOf<String, TorrentSession>()
    val aniListLock = Mutex()
    var lastAniList = TimeSource.Monotonic.markNow() - 2.seconds

    suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e.message ?: "Request failed")
        null
    }

    suspend fun httpText(url: String): String? = attempt {
        val response = http.get(url) { header("User-Agent", USER_AGENT) }
        if (response.status.value in 200..299) response.bodyAsText() else null
    }

    suspend inline fun <reified T> getJson(url: String): T? =
        httpText(url)?.let { body -> runCatching { json.decodeFromString<T>(body) }.getOrNull() }

    // AniList is limited to one request every two seconds.
    suspend fun aniList(query: String, variables: kotlinx.serialization.json.JsonObject): String =
        aniListLock.withLock {
            delay(2.seconds - lastAniList.elapsedNow())
            lastAniList = TimeSource.Monotonic.markNow()
            val response = http.post("https://graphql.anilist.co") {
                header("User-Agent", USER_AGENT)
                header("Referer", "https://anilist.co")
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("query", query)
                        put("variables", variables)
                    }.toString()
                )
            }
            check(response.status.value in 200..299) { "AniList failed: ${response.status.value}" }
            response.bodyAsText()
        }

    fun clean(html: String?): String? = html
        ?.replace(Regex("<br\\s*/?>"), "\n")
        ?.replace(Regex("<[^>]*>"), "")
        ?.replace("&quot;", "\"")?.replace("&#039;", "'")?.replace("&amp;", "&")
        ?.trim()

    fun animeAlbum(media: AnilistMedia): Album? {
        val id = media.id ?: return null
        if (media.isAdult == true) return null
        val title = media.title?.preferredTitle(titleLanguage.value)?.takeIf { it.isNotBlank() }
            ?: media.title?.romaji ?: return null
        return Album(
            id = "anime:$id",
            title = title,
            description = clean(media.description),
            cover = (media.coverImage?.extraLarge ?: media.coverImage?.large)?.toImageSource(),
            artists = media.studios?.nodes?.mapNotNull { it.name }?.map { Artist(it, it) }.orEmpty(),
            actions = listOf(ItemAction.Share),
            extras = mapOf(
                "format" to media.format.orEmpty(),
                "episodes" to media.episodes?.toString().orEmpty(),
            ),
        )
    }

    suspend fun animeList(page: Int, sort: String, query: String? = null): Pair<List<Album>, Boolean> {
        val body = aniList(
            AniListQueries.anilistQuery(),
            buildJsonObject {
                put("page", page)
                put("perPage", 25)
                put("sort", sort)
                if (query != null) put("search", query)
            },
        )
        val result = json.decodeFromString<AnilistMeta>(body).data?.page
        return result?.media.orEmpty().mapNotNull { animeAlbum(it) } to
            (result?.pageInfo?.hasNextPage == true)
    }

    suspend fun latestAnime(page: Int): Pair<List<Album>, Boolean> {
        val body = aniList(
            AniListQueries.anilistLatestQuery(),
            buildJsonObject {
                put("page", page)
                put("perPage", 25)
                put("sort", "TIME_DESC")
            },
        )
        val result = json.decodeFromString<AnilistMetaLatest>(body).data?.page
        return result?.airingSchedules.orEmpty().mapNotNull { it.media }
            .mapNotNull { animeAlbum(it) }.distinctBy { it.id } to
            (result?.pageInfo?.hasNextPage == true)
    }

    suspend fun animeDetails(id: Int): Album? = attempt {
        val body = aniList(AniListQueries.getDetailsQuery(), buildJsonObject { put("id", id) })
        json.decodeFromString<DetailsById>(body).data?.media?.let { animeAlbum(it) }
    }

    fun catalogAlbum(type: String, meta: AioMeta): Album? {
        val id = meta.id ?: return null
        return Album(
            id = "$type:$id",
            title = meta.name ?: return null,
            description = meta.description,
            cover = meta.poster?.toImageSource(),
            actions = listOf(ItemAction.Share),
        )
    }

    suspend fun catalog(type: String, path: String): List<Album> =
        getJson<CatalogResponse>("$AIO_URL/catalog/$type/$path")?.metas.orEmpty()
            .mapNotNull { catalogAlbum(type, it) }.distinctBy { it.id }

    suspend fun searchCatalog(type: String, query: String): List<Album> =
        catalog(type, "search.$type/search=${query.encodeURLPathPart()}.json")

    suspend fun meta(type: String, id: String): AioMetaDetail? =
        getJson<AioMetaDetailResponse>("$AIO_URL/meta/$type/$id.json")?.meta

    suspend fun showAlbum(type: String, id: String, fallback: Album, season: Int? = null): Album {
        val detail = meta(type, id) ?: return fallback
        val poster = season?.let { detail.appExtras?.seasonPosters?.get(it.toString()) }
        val name = detail.name ?: fallback.title
        return fallback.copy(
            title = when (season) {
                null -> name
                0 -> "$name Specials"
                else -> "$name Season $season"
            },
            description = detail.description ?: fallback.description,
            cover = (poster?.ifBlank { null } ?: detail.poster)?.toImageSource() ?: fallback.cover,
            background = detail.background?.ifBlank { null }?.toImageSource(),
            actions = listOf(ItemAction.Share),
        )
    }

    fun releaseTime(video: AioVideo): Instant? =
        (video.firstAired ?: video.released)?.let { runCatching { Instant.parse(it) }.getOrNull() }

    fun seriesVideos(detail: AioMetaDetail): List<AioVideo> = detail.videos.orEmpty()
        .filter { showSpecials.value || (it.season ?: 1) > 0 }
        .filter { video ->
            showUpcoming.value || releaseTime(video)?.let { it <= Clock.System.now() } == true
        }
        .sortedWith(compareBy({ it.season ?: 1 }, { it.number ?: it.episode ?: 0 }))

    fun video(
        id: String,
        title: String,
        album: Album,
        extras: Map<String, String>,
        cover: String? = null,
        description: String? = null,
        durationMs: Long? = null,
    ) = Track(
        id = id,
        title = title,
        type = Track.Type.Video,
        cover = cover?.ifBlank { null }?.toImageSource() ?: album.cover,
        artists = album.artists,
        album = album,
        durationMs = durationMs,
        description = description ?: album.description,
        actions = listOf(ItemAction.Share),
        extras = extras + ("title" to album.title),
    )

    suspend fun kitsuFromAniList(anilistId: String): String? = getJson<KitsuMappingsResponse>(
        "https://kitsu.io/api/edge/mappings?filter%5BexternalSite%5D=anilist/anime" +
            "&filter%5BexternalId%5D=$anilistId&include=item"
    )?.data?.firstOrNull()?.relationships?.item?.data?.id

    suspend fun kitsuFromTitle(title: String): String? {
        val words = title.replace(Regex("[^a-zA-Z0-9\\s]"), " ").trim()
        if (words.isEmpty()) return null
        return getJson<KitsuMappingsResponse>(
            "https://kitsu.io/api/edge/anime?filter%5Btext%5D=${words.encodeURLPathPart()}&page%5Blimit%5D=1"
        )?.data?.firstOrNull()?.id
    }

    suspend fun animeTracks(album: Album): List<Track> {
        val anilistId = album.id.substringAfter(':')
        val aio = meta("anime", "anilist:$anilistId")
        val aniZip = getJson<AniZipResponse>("https://api.ani.zip/mappings?anilist_id=$anilistId")
        val kitsuId = aio?.kitsuId?.ifBlank { null }
            ?: aio?.kitsuIdSnake?.ifBlank { null }
            ?: aio?.videos.orEmpty().firstNotNullOfOrNull {
                it.id?.takeIf { id -> id.startsWith("kitsu:") }?.split(":")?.getOrNull(1)
            }
            ?: aniZip?.mappings?.kitsuId?.toString()
            ?: kitsuFromAniList(anilistId)
            ?: kitsuFromTitle(album.title)
            ?: ""
        val imdbId = aio?.imdbId ?: aniZip?.mappings?.imdbId ?: ""
        val format = aio?.type ?: aniZip?.mappings?.type ?: album.extras["format"].orEmpty()
        val ids = mapOf("kitsuId" to kitsuId, "anilistId" to anilistId, "imdbId" to imdbId)

        if (format.equals("movie", ignoreCase = true)) {
            return listOf(
                video("anime_${anilistId}_1", album.title, album, ids + ("mediaType" to "anime_movie"))
            )
        }

        fun episode(
            number: String,
            name: String?,
            cover: String? = null,
            description: String? = null,
            durationMs: Long? = null,
        ) = video(
            id = "anime_${anilistId}_$number",
            title = if (name.isNullOrBlank() || name == "Episode $number") "Episode $number"
            else "Episode $number: $name",
            album = album,
            extras = ids + mapOf("mediaType" to "anime_series", "epNum" to number),
            cover = cover,
            description = description,
            durationMs = durationMs,
        )

        val limit = Clock.System.now() + if (showUpcoming.value) 7.days else 0.days
        val fromAio = aio?.videos.orEmpty()
            .filter { video ->
                val time = releaseTime(video) ?: return@filter false
                time <= limit && (time > Clock.System.now() || video.available != false)
            }
            .sortedBy { it.episode }
            .mapNotNull {
                val number = it.episode ?: return@mapNotNull null
                episode(number.toString(), it.title ?: it.name, it.thumbnail, clean(it.overview))
            }
        if (fromAio.isNotEmpty()) return fromAio

        val fromAniZip = aniZip?.episodes.orEmpty().entries.mapNotNull { (key, ep) ->
            val number = ep?.episode?.toFloatOrNull() ?: ep?.episodeNumber?.toFloat()
                ?: key.toFloatOrNull() ?: return@mapNotNull null
            val label = if (number % 1f == 0f) number.toInt().toString() else number.toString()
            number to episode(
                label,
                ep?.getEpisodeTitle(),
                ep?.image,
                ep?.overview ?: ep?.summary,
                (ep?.runtime ?: ep?.length)?.let { it * 60_000L },
            )
        }.sortedBy { it.first }.map { it.second }
        if (fromAniZip.isNotEmpty()) return fromAniZip

        return (1..(album.extras["episodes"]?.toIntOrNull() ?: 1)).map { episode(it.toString(), null) }
    }

    suspend fun showTracks(album: Album): List<Track> {
        val parts = album.id.split(":")
        val (type, imdbId) = parts[0] to parts[1]
        if (type == "movie") {
            return listOf(
                video("movie_$imdbId", album.title, album, mapOf("mediaType" to "movie", "imdbId" to imdbId))
            )
        }
        val season = parts.getOrNull(3)?.toIntOrNull()
        val detail = meta("series", imdbId) ?: return emptyList()
        return seriesVideos(detail)
            .filter { season == null || (it.season ?: 1) == season }
            .map {
                val s = it.season ?: 1
                val e = it.number ?: it.episode ?: 1
                val name = (it.name ?: it.title)?.ifBlank { null }
                video(
                    id = "series_${imdbId}_${s}_$e",
                    title = "S$s:E$e" + name?.let { n -> " - $n" }.orEmpty(),
                    album = album,
                    extras = mapOf(
                        "mediaType" to "series",
                        "imdbId" to imdbId,
                        "videoId" to (it.id ?: "$imdbId:$s:$e"),
                    ),
                    cover = it.thumbnail,
                    description = it.overview ?: it.description,
                )
            }
    }

    suspend fun torrentioStreams(path: String): List<TorrentioStream> {
        val token = debridToken.value.trim()
        val config = if (debridProvider.value != "none" && token.isNotBlank()) {
            "${debridProvider.value}=$token/"
        } else ""
        return getJson<StreamDataTorrent>("$TORRENTIO_URL/${config}stream/$path.json")?.streams.orEmpty()
    }

    suspend fun findStreams(extras: Map<String, String>): List<TorrentioStream> {
        fun value(key: String) = extras[key]?.ifBlank { null }
        val type = value("mediaType") ?: "movie"
        val imdbId = value("imdbId")
        val episode = value("epNum") ?: "1"

        if (type == "movie") return imdbId?.let { torrentioStreams("movie/$it") }.orEmpty()
        if (type == "series") return value("videoId")?.let { torrentioStreams("series/$it") }.orEmpty()

        suspend fun byKitsu(id: String) = torrentioStreams(
            if (type == "anime_movie") "movie/kitsu:$id" else "series/kitsu:$id:$episode"
        )
        val kitsuId = value("kitsuId")
        var streams = kitsuId?.let { byKitsu(it) }.orEmpty()
        if (streams.isEmpty()) {
            val resolved = value("anilistId")?.let { kitsuFromAniList(it) }
                ?: value("title")?.let { kitsuFromTitle(it) }
            if (resolved != null && resolved != kitsuId) streams = byKitsu(resolved)
        }
        if (streams.isEmpty() && imdbId != null) {
            streams = torrentioStreams(
                if (type == "anime_movie") "movie/$imdbId" else "series/$imdbId:1:$episode"
            )
        }
        if (streams.isEmpty() && type == "anime_movie") {
            val title = value("title") ?: return streams
            val other = searchCatalog("movie", title).firstOrNull()?.id?.substringAfter(':')
            if (other != null) streams = torrentioStreams("movie/$other")
        }
        return streams
    }

    fun seeds(stream: TorrentioStream) =
        Regex("👤\\s*(\\d+)").find(stream.title.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun resolution(stream: TorrentioStream): Int {
        val text = "${stream.name} ${stream.title}".lowercase()
        return when {
            "2160p" in text || "4k" in text -> 2160
            "1080p" in text -> 1080
            "720p" in text -> 720
            "480p" in text -> 480
            else -> 0
        }
    }

    fun toStreamables(streams: List<TorrentioStream>): List<Streamable> {
        val sorted = streams.filter { !it.url.isNullOrBlank() || !it.infoHash.isNullOrBlank() }
            .sortedWith(
                compareByDescending<TorrentioStream> { if (it.url.isNullOrBlank()) seeds(it) else 100_000 }
                    .thenByDescending { resolution(it) }
            )
            .take(30)
        return sorted.mapIndexed { index, stream ->
            val quality = resolution(stream).takeIf { it > 0 }?.let { "${it}p" } ?: "SD"
            val size = Regex("💾\\s*([\\d.]+\\s*[GM]B)").find(stream.title.orEmpty())?.groupValues?.get(1)
            val kind = if (stream.url.isNullOrBlank()) "👤 ${seeds(stream)}" else "Debrid"
            Streamable(
                id = "stream_$index",
                kind = Streamable.Kind.Video,
                quality = sorted.size - index, // keeps the healthiest stream first
                label = listOfNotNull(quality, size, kind).joinToString(" • "),
                extras = mapOf(
                    "url" to stream.url.orEmpty(),
                    "infoHash" to stream.infoHash.orEmpty(),
                    "fileIdx" to stream.fileIdx?.toString().orEmpty(),
                    "filename" to (stream.behaviorHints?.filename ?: ""),
                    "sources" to stream.sources.orEmpty().joinToString("\n"),
                ),
            )
        }
    }

    suspend fun torrentMedia(extras: Map<String, String>): StreamMedia {
        val hash = extras.getValue("infoHash").lowercase()
        val fileIdx = extras["fileIdx"]?.toIntOrNull()
        val key = "${hash}_$fileIdx"
        // One torrent at a time: each one keeps its pieces in memory.
        sessions.keys.filter { it != key }.forEach { sessions.remove(it)?.stop() }

        val session = sessions[key] ?: run {
            val trackers = extras["sources"].orEmpty().lines()
                .filter { it.startsWith("tracker:") }
                .map { it.removePrefix("tracker:") }
            TorrentSession(
                infoHash = hexToBytes(hash),
                fileIndex = fileIdx,
                trackers = (trackers + DEFAULT_TRACKERS).distinct(),
                net = net,
                dhtBootstrap = DHT_NODES,
            ).also {
                sessions[key] = it
                it.start()
            }
        }
        val file = withTimeoutOrNull(60_000) { session.file() }
        if (file == null) {
            sessions.remove(key)?.stop()
            error("No peers answered for this torrent. Try a stream with more seeders.")
        }
        val name = file.name.lowercase()
        return StreamMedia.Raw(
            stream = TorrentStream(session, file.length),
            mimeType = when {
                name.endsWith(".mkv") -> "video/x-matroska"
                name.endsWith(".webm") -> "video/webm"
                name.endsWith(".avi") -> "video/x-msvideo"
                else -> "video/mp4"
            },
            isVideo = true,
        )
    }

    fun List<Album>.items(): List<StandardFeedItem> = map { StandardFeedItem.Media(it) }

    onStop {
        sessions.values.forEach { it.stop() }
        sessions.clear()
    }

    home {
        feed {
            tabs(
                "anime_trending" to "Trending Anime",
                "popular_movies" to "Popular Movies",
                "popular_series" to "Popular Series",
                "anime_latest" to "Latest Anime",
            )
            page { tab, cursor ->
                val page = cursor?.toIntOrNull() ?: 1
                val next = (page + 1).toString()
                when (tab?.id) {
                    "popular_movies", "popular_series" -> {
                        val type = if (tab.id == "popular_movies") "movie" else "series"
                        val skip = if (page > 1) "/skip=${(page - 1) * 50}" else ""
                        val albums = catalog(type, "tvdb.trending$skip.json")
                        albums.items().toFeedPage(nextCursor = next.takeIf { albums.size >= 50 })
                    }
                    else -> {
                        val (albums, more) = if (tab?.id == "anime_latest") latestAnime(page)
                        else animeList(page, "TRENDING_DESC")
                        albums.items().toFeedPage(nextCursor = next.takeIf { more })
                    }
                }
            }
        }
    }

    search {
        suggestions {
            load { query ->
                val trimmed = query.trim()
                if (trimmed.isEmpty()) return@load emptyList<QuickSearchItem>()
                coroutineScope {
                    val anime = async { attempt { animeList(1, "SEARCH_MATCH", trimmed).first }.orEmpty() }
                    val movies = async { searchCatalog("movie", trimmed) }
                    val series = async { searchCatalog("series", trimmed) }
                    (anime.await().take(4) + movies.await().take(3) + series.await().take(3))
                        .take(8)
                        .map { QuickSearchItem.Media(it) }
                }
            }
            delete { }
        }
        feed { query ->
            tabs("all" to "All", "anime" to "Anime", "movies" to "Movies", "series" to "TV Series")
            page { tab, cursor ->
                val trimmed = query.trim()
                val page = cursor?.toIntOrNull() ?: 1
                val next = (page + 1).toString()

                val imdbId = trimmed.takeIf { Regex("tt\\d{7,10}").matches(it) }
                val anilistId = trimmed.removePrefix("anime:").removePrefix("anilist:").toIntOrNull()
                val direct = if (imdbId != null) {
                    listOf("series", "movie").firstNotNullOfOrNull { type ->
                        meta(type, imdbId)?.name?.let {
                            showAlbum(type, imdbId, Album(id = "$type:$imdbId", title = it))
                        }
                    }
                } else anilistId?.let { animeDetails(it) }

                when {
                    direct != null -> listOf(direct).items().toFeedPage()
                    trimmed.isEmpty() || tab?.id == "anime" -> {
                        val (albums, more) = if (trimmed.isEmpty()) animeList(page, "TRENDING_DESC")
                        else animeList(page, "SEARCH_MATCH", trimmed)
                        albums.items().toFeedPage(nextCursor = next.takeIf { more })
                    }
                    tab?.id == "movies" -> searchCatalog("movie", trimmed).items().toFeedPage()
                    tab?.id == "series" -> searchCatalog("series", trimmed).items().toFeedPage()
                    else -> coroutineScope {
                        val anime = async { attempt { animeList(1, "SEARCH_MATCH", trimmed).first }.orEmpty() }
                        val movies = async { searchCatalog("movie", trimmed) }
                        val series = async { searchCatalog("series", trimmed) }
                        (anime.await() + movies.await() + series.await()).items().toFeedPage()
                    }
                }
            }
        }
    }

    albums {
        load { album ->
            val parts = album.id.split(":")
            when (parts[0]) {
                "anime" -> parts[1].toIntOrNull()?.let { animeDetails(it) } ?: album
                else -> showAlbum(parts[0], parts[1], album, parts.getOrNull(3)?.toIntOrNull())
            }
        }
        tracks { album, _ ->
            val tracks = if (album.id.startsWith("anime:")) animeTracks(album) else showTracks(album)
            tracks.distinctBy { it.id }.toFeedPage()
        }
        feed { album ->
            page { _, _ ->
                val parts = album.id.split(":")
                val detail = if (parts[0] == "series" && parts.size == 2) meta("series", parts[1]) else null
                val seasons = detail?.let { seriesVideos(it) }.orEmpty()
                    .map { it.season ?: 1 }.distinct()
                    .map { season ->
                        val poster = detail?.appExtras?.seasonPosters?.get(season.toString())
                        Album(
                            id = "${album.id}:season:$season",
                            title = if (season == 0) "Specials" else "Season $season",
                            cover = poster?.ifBlank { null }?.toImageSource() ?: album.cover,
                        )
                    }
                val shelves: List<StandardFeedItem> = if (seasons.isEmpty()) emptyList()
                else listOf(StandardFeedItem.Section(id = "seasons", title = "Seasons", items = seasons))
                shelves.toFeedPage()
            }
        }
    }

    tracks {
        load { track ->
            val streamables = toStreamables(findStreams(track.extras))
            check(streamables.isNotEmpty()) { "No streams found on Torrentio for '${track.title}'." }
            track.copy(streamables = streamables)
        }
        stream { _, streamable ->
            val url = streamable.extras["url"].orEmpty()
            if (url.isNotBlank()) {
                url.toStreamMedia(headers = mapOf("User-Agent" to USER_AGENT), isVideo = true)
            } else torrentMedia(streamable.extras)
        }
    }

    actions {
        share { item ->
            val id = item.id
            val number = id.split(':', '_').getOrNull(1)
            when {
                id.startsWith("anime") -> "https://anilist.co/anime/$number"
                id.startsWith("movie") || id.startsWith("series") -> "https://www.imdb.com/title/$number"
                else -> TORRENTIO_URL
            }
        }
    }
}

private const val TORRENTIO_URL = "https://torrentio.strem.fun"
private const val AIO_URL =
    "https://aiometadata.elfhosted.com/stremio/f616d98a-3d3a-4c97-a68e-d970ee0c92ab"
private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

private val DEFAULT_TRACKERS = listOf(
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://explodie.org:6969/announce",
    "http://nyaa.tracker.wf:7777/announce",
)
private val DHT_NODES = listOf(
    PeerAddress("router.bittorrent.com", 6881),
    PeerAddress("dht.transmissionbt.com", 6881),
    PeerAddress("router.utorrent.com", 6881),
)
