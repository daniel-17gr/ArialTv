package com.example.arialtv.data.jellyfin

import com.example.arialtv.data.model.AppMetadata
import com.example.arialtv.data.model.AppSettings
import com.example.arialtv.data.model.CatalogFilterOption
import com.example.arialtv.data.model.CatalogRow
import com.example.arialtv.data.model.CategoryQuery
import com.example.arialtv.data.model.ConnectionTestResult
import com.example.arialtv.data.model.FilteredCatalogPage
import com.example.arialtv.data.model.HomeCatalog
import com.example.arialtv.data.model.MediaDetails
import com.example.arialtv.data.model.MediaItem
import com.example.arialtv.data.model.PreferredCodec
import com.example.arialtv.data.model.ResolvedPlayback
import com.example.arialtv.data.model.SeasonInfo
import com.example.arialtv.data.model.StaffMember
import com.example.arialtv.data.model.StreamResource
import com.example.arialtv.data.model.SubtitleTrack
import com.example.arialtv.data.model.TrendingSearchRank
import com.example.arialtv.data.moviebox.MovieBoxV3Client
import com.example.arialtv.data.moviebox.optIntSafe
import com.example.arialtv.data.moviebox.optLongSafe
import com.example.arialtv.data.moviebox.optStringClean
import com.example.arialtv.data.repository.MediaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class JellyfinAuthResult(
    val accessToken: String,
    val userId: String,
    val username: String,
    val serverName: String,
)

/**
 * Native Kotlin REST client for self-hosted Jellyfin servers (10.8+).
 * Supports API Key authentication as well as username/password sign-in,
 * delivering direct 4K/1080p playback, adaptive HLS transcoding fallback, and VTT subtitles.
 */
class JellyfinClient(
    baseClient: OkHttpClient = MovieBoxV3Client.defaultOkHttpClient(),
) {
    @Volatile
    private var httpClient: OkHttpClient = baseClient

    @Volatile
    private var configuredTimeoutSec: Int = 25

    private val resolvedUserIdCache = ConcurrentHashMap<String, String>()

    fun setTimeoutSeconds(timeoutSec: Int) {
        val clamped = timeoutSec.coerceIn(10, 60)
        if (configuredTimeoutSec != clamped) {
            configuredTimeoutSec = clamped
            httpClient = httpClient.newBuilder()
                .connectTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .readTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .writeTimeout(clamped.toLong(), TimeUnit.SECONDS)
                .build()
        }
    }

    suspend fun authenticateByName(
        serverUrl: String,
        username: String,
        password: String,
    ): JellyfinAuthResult = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(serverUrl)
        if (base.isBlank()) throw IOException("Enter your Jellyfin server URL first.")
        val cleanUser = username.trim()
        if (cleanUser.isBlank()) throw IOException("Enter your Jellyfin username.")

        val payload = JSONObject().apply {
            put("Username", cleanUser)
            put("Pw", password)
        }
        val req = Request.Builder()
            .url("$base/Users/AuthenticateByName")
            .header("Authorization", buildAuthHeader(token = null))
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Jellyfin sign-in failed (HTTP ${resp.code})")
            }
            val json = JSONObject(body)
            val accessToken = json.optStringClean("AccessToken")
            val userObj = json.optJSONObject("User")
            val userId = userObj?.optStringClean("Id").orEmpty()
            val resolvedName = userObj?.optStringClean("Name").orEmpty().ifBlank { cleanUser }
            if (accessToken.isBlank() || userId.isBlank()) {
                throw IOException("Jellyfin returned an incomplete authentication response.")
            }
            val serverName = runCatching {
                getJsonObject("$base/System/Info", accessToken).optStringClean("ServerName")
            }.getOrDefault("Jellyfin")

            resolvedUserIdCache["$base|$accessToken"] = userId
            JellyfinAuthResult(
                accessToken = accessToken,
                userId = userId,
                username = resolvedName,
                serverName = serverName.ifBlank { "Jellyfin" },
            )
        }
    }

    suspend fun testConnection(settings: AppSettings): ConnectionTestResult = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(settings.jellyfinServerUrl)
        val token = settings.jellyfinApiKey.trim()
        val startMs = System.currentTimeMillis()
        if (base.isBlank()) {
            return@withContext ConnectionTestResult(
                success = false,
                host = "",
                latencyMs = 0L,
                hasSessionToken = false,
                sectionCount = 0,
                message = "Enter your Jellyfin server URL (e.g. http://192.168.1.50:8096).",
            )
        }
        if (token.isBlank()) {
            return@withContext ConnectionTestResult(
                success = false,
                host = base,
                latencyMs = 0L,
                hasSessionToken = false,
                sectionCount = 0,
                message = "Sign in with username/password or paste a Jellyfin API Key.",
            )
        }
        return@withContext try {
            val info = getJsonObject("$base/System/Info", token)
            val serverName = info.optStringClean("ServerName").ifBlank { "Jellyfin" }
            val version = info.optStringClean("Version")
            val uid = resolveUserId(base, token, settings.jellyfinUserId)
            val views = runCatching {
                getJsonObject("$base/Users/$uid/Views", token).optJSONArray("Items")?.length() ?: 0
            }.getOrDefault(0)
            val elapsed = System.currentTimeMillis() - startMs
            ConnectionTestResult(
                success = true,
                host = base,
                latencyMs = elapsed,
                hasSessionToken = true,
                sectionCount = views,
                message = "Connected to $serverName${if (version.isNotBlank()) " v$version" else ""} ($views libraries)",
            )
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            ConnectionTestResult(
                success = false,
                host = base,
                latencyMs = elapsed,
                hasSessionToken = false,
                sectionCount = 0,
                message = e.message ?: "Could not reach Jellyfin server",
            )
        }
    }

    suspend fun fetchHome(settings: AppSettings): HomeCatalog = coroutineScope {
        val (base, token, uid) = requireSession(settings)

        val latestMoviesDef = async {
            runCatching {
                queryItems(
                    base = base,
                    token = token,
                    userId = uid,
                    includeTypes = "Movie",
                    sortBy = "DateCreated",
                    sortOrder = "Descending",
                    limit = 20,
                ).items
            }.getOrDefault(emptyList())
        }
        val latestSeriesDef = async {
            runCatching {
                queryItems(
                    base = base,
                    token = token,
                    userId = uid,
                    includeTypes = "Series",
                    sortBy = "DateCreated",
                    sortOrder = "Descending",
                    limit = 20,
                ).items
            }.getOrDefault(emptyList())
        }
        val topMoviesDef = async {
            runCatching {
                queryItems(
                    base = base,
                    token = token,
                    userId = uid,
                    includeTypes = "Movie",
                    sortBy = "CommunityRating",
                    sortOrder = "Descending",
                    limit = 20,
                ).items
            }.getOrDefault(emptyList())
        }
        val topSeriesDef = async {
            runCatching {
                queryItems(
                    base = base,
                    token = token,
                    userId = uid,
                    includeTypes = "Series",
                    sortBy = "CommunityRating",
                    sortOrder = "Descending",
                    limit = 20,
                ).items
            }.getOrDefault(emptyList())
        }
        val genresDef = async {
            runCatching { fetchGenreFilters(base, token, uid, "Movie,Series") }.getOrDefault(emptyList())
        }

        val latestMovies = latestMoviesDef.await()
        val latestSeries = latestSeriesDef.await()
        val topMovies = topMoviesDef.await()
        val topSeries = topSeriesDef.await()
        val filters = genresDef.await()

        val rows = buildList {
            if (latestMovies.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Recently Added Films",
                        items = latestMovies,
                        expandQuery = CategoryQuery(
                            title = "Recently Added Films",
                            subtitle = "Newest movies on your Jellyfin server",
                            channelId = 1,
                            sort = "Latest",
                            seedItems = latestMovies.take(16),
                        ),
                    ),
                )
            }
            if (latestSeries.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Recently Added Series",
                        items = latestSeries,
                        expandQuery = CategoryQuery(
                            title = "Recently Added Series",
                            subtitle = "Newest TV shows on your Jellyfin server",
                            channelId = 2,
                            sort = "Latest",
                            seedItems = latestSeries.take(16),
                        ),
                    ),
                )
            }
            if (topMovies.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Top Rated Films",
                        items = topMovies,
                        expandQuery = CategoryQuery(
                            title = "Top Rated Films",
                            subtitle = "Highest-rated movies in your library",
                            channelId = 1,
                            sort = "TopRated",
                            seedItems = topMovies.take(16),
                        ),
                    ),
                )
            }
            if (topSeries.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Top Rated Series",
                        items = topSeries,
                        expandQuery = CategoryQuery(
                            title = "Top Rated Series",
                            subtitle = "Highest-rated TV shows in your library",
                            channelId = 2,
                            sort = "TopRated",
                            seedItems = topSeries.take(16),
                        ),
                    ),
                )
            }
        }

        val featured = (topMovies.take(4) + latestMovies.take(4) + topSeries.take(4))
            .distinctBy { it.id }
            .take(8)
            .ifEmpty { rows.firstOrNull()?.items?.take(5).orEmpty() }

        HomeCatalog(
            featured = featured,
            rows = rows,
            filters = filters,
            sourceHost = base,
        )
    }

    suspend fun fetchTypedCatalog(
        settings: AppSettings,
        isSeries: Boolean,
    ): HomeCatalog = coroutineScope {
        val (base, token, uid) = requireSession(settings)
        val itemType = if (isSeries) "Series" else "Movie"
        val channelId = if (isSeries) 2 else 1
        val label = if (isSeries) "Series" else "Films"

        val latestDef = async {
            runCatching {
                queryItems(base, token, uid, includeTypes = itemType, sortBy = "DateCreated", sortOrder = "Descending", limit = 20).items
            }.getOrDefault(emptyList())
        }
        val topDef = async {
            runCatching {
                queryItems(base, token, uid, includeTypes = itemType, sortBy = "CommunityRating", sortOrder = "Descending", limit = 20).items
            }.getOrDefault(emptyList())
        }
        val premieresDef = async {
            runCatching {
                queryItems(base, token, uid, includeTypes = itemType, sortBy = "PremiereDate", sortOrder = "Descending", limit = 20).items
            }.getOrDefault(emptyList())
        }
        val genresDef = async {
            runCatching { fetchGenreFilters(base, token, uid, itemType) }.getOrDefault(emptyList())
        }

        val latest = latestDef.await()
        val top = topDef.await()
        val premieres = premieresDef.await()
        val genres = genresDef.await()

        val genreRowsDeferred = genres.take(4).map { genreOpt ->
            async {
                val items = runCatching {
                    queryItems(
                        base = base,
                        token = token,
                        userId = uid,
                        includeTypes = itemType,
                        genre = genreOpt.genre,
                        sortBy = "CommunityRating",
                        sortOrder = "Descending",
                        limit = 16,
                    ).items
                }.getOrDefault(emptyList())
                genreOpt to items
            }
        }

        val rows = buildList {
            if (latest.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Recently Added $label",
                        items = latest,
                        expandQuery = CategoryQuery(
                            title = "Recently Added $label",
                            channelId = channelId,
                            sort = "Latest",
                            seedItems = latest.take(16),
                        ),
                    ),
                )
            }
            if (top.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Top Rated $label",
                        items = top,
                        expandQuery = CategoryQuery(
                            title = "Top Rated $label",
                            channelId = channelId,
                            sort = "TopRated",
                            seedItems = top.take(16),
                        ),
                    ),
                )
            }
            if (premieres.isNotEmpty()) {
                add(
                    CatalogRow(
                        category = "Newest Releases",
                        items = premieres,
                        expandQuery = CategoryQuery(
                            title = "Newest Releases",
                            channelId = channelId,
                            sort = "Newest",
                            seedItems = premieres.take(16),
                        ),
                    ),
                )
            }
            genreRowsDeferred.forEach { def ->
                val (opt, items) = def.await()
                if (items.size >= 2) {
                    add(
                        CatalogRow(
                            category = opt.label,
                            items = items,
                            expandQuery = CategoryQuery(
                                title = opt.label,
                                channelId = channelId,
                                genre = opt.genre,
                                sort = "TopRated",
                                seedItems = items.take(16),
                            ),
                        ),
                    )
                }
            }
        }

        val featured = (top.take(5) + latest.take(5)).distinctBy { it.id }.take(8)
        HomeCatalog(
            featured = featured,
            rows = rows,
            filters = genres,
            sourceHost = base,
        )
    }

    suspend fun fetchFilteredCatalog(
        settings: AppSettings,
        channelId: Int,
        genre: String? = null,
        year: String? = null,
        sort: String = "ForYou",
        page: Int = 1,
        perPage: Int = 20,
    ): FilteredCatalogPage {
        val (base, token, uid) = requireSession(settings)
        val itemType = if (channelId == 2) "Series" else "Movie"
        val (sortBy, sortOrder) = when {
            sort.equals("TopRated", ignoreCase = true) -> "CommunityRating" to "Descending"
            sort.equals("Newest", ignoreCase = true) -> "PremiereDate" to "Descending"
            sort.equals("Latest", ignoreCase = true) -> "DateCreated" to "Descending"
            sort.equals("Hottest", ignoreCase = true) -> "PlayCount,CommunityRating" to "Descending"
            else -> "DateCreated" to "Descending"
        }
        return queryItems(
            base = base,
            token = token,
            userId = uid,
            includeTypes = itemType,
            genre = genre,
            year = year,
            sortBy = sortBy,
            sortOrder = sortOrder,
            startIndex = (page - 1).coerceAtLeast(0) * perPage,
            limit = perPage,
            page = page,
        )
    }

    suspend fun search(
        settings: AppSettings,
        query: String,
        subjectType: Int = 0,
        perPage: Int = 20,
    ): List<MediaItem> {
        val (base, token, uid) = requireSession(settings)
        val types = when (subjectType) {
            1 -> "Movie"
            2 -> "Series"
            else -> "Movie,Series"
        }
        return queryItems(
            base = base,
            token = token,
            userId = uid,
            includeTypes = types,
            searchTerm = query.trim(),
            sortBy = "SortName",
            sortOrder = "Ascending",
            limit = perPage,
        ).items
    }

    suspend fun fetchTrendingSearch(settings: AppSettings): TrendingSearchRank = coroutineScope {
        val (base, token, uid) = requireSession(settings)
        val moviesDef = async {
            runCatching {
                queryItems(base, token, uid, includeTypes = "Movie", sortBy = "CommunityRating", sortOrder = "Descending", limit = 12).items
            }.getOrDefault(emptyList())
        }
        val seriesDef = async {
            runCatching {
                queryItems(base, token, uid, includeTypes = "Series", sortBy = "CommunityRating", sortOrder = "Descending", limit = 12).items
            }.getOrDefault(emptyList())
        }
        TrendingSearchRank(
            movies = moviesDef.await(),
            series = seriesDef.await(),
        )
    }

    suspend fun fetchSimilarItems(
        settings: AppSettings,
        anchor: MediaItem,
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val (base, token, uid) = requireSession(settings)
        val url = "$base/Items/${anchor.id}/Similar".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("UserId", uid)
            ?.addQueryParameter("Limit", "12")
            ?.addQueryParameter("Fields", ITEM_FIELDS)
            ?.build()
            ?.toString()
            ?: return@withContext emptyList()
        val json = getJsonObject(url, token)
        parseItemArray(json.optJSONArray("Items"), base, token)
    }

    suspend fun fetchDetails(
        settings: AppSettings,
        fallbackItem: MediaItem,
    ): MediaDetails = withContext(Dispatchers.IO) {
        val (base, token, uid) = requireSession(settings)
        val url = "$base/Users/$uid/Items/${fallbackItem.id}".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("Fields", DETAIL_FIELDS)
            ?.build()
            ?.toString()
            ?: throw IOException("Invalid Jellyfin server URL")
        val raw = getJsonObject(url, token)
        val parsed = parseMediaItem(raw, base, token) ?: fallbackItem

        val durationSec = (raw.optLongSafe("RunTimeTicks") / 10_000_000L).toInt().coerceAtLeast(0)
        val staff = parsePeople(raw.optJSONArray("People"), base, token)
        val directResolutions = extractResolutionsFromMediaSources(raw.optJSONArray("MediaSources"))

        val seasons = if (parsed.isSeries) {
            fetchSeasonsForSeries(base, token, uid, parsed.id)
        } else {
            emptyList()
        }

        val allRes = (directResolutions + seasons.flatMap { it.availableResolutions })
            .distinct()
            .sortedDescending()

        MediaDetails(
            item = parsed.copy(
                posterUrl = parsed.posterUrl.ifBlank { fallbackItem.posterUrl },
                backdropUrl = parsed.backdropUrl.ifBlank { fallbackItem.backdropUrl },
            ),
            durationSeconds = durationSec,
            totalSeasons = seasons.size,
            dubs = emptyList(),
            seasons = seasons,
            staff = staff,
            availableResolutions = allRes,
        )
    }

    suspend fun resolvePlayback(
        settings: AppSettings,
        item: MediaItem,
        season: Int = 0,
        episode: Int = 0,
        requestedResolution: Int? = null,
    ): ResolvedPlayback = withContext(Dispatchers.IO) {
        val (base, token, uid) = requireSession(settings)
        val targetSeason = if (item.isSeries && season <= 0) 1 else season
        val targetEpisode = if (item.isSeries && episode <= 0) 1 else episode

        val mediaObj = if (item.isSeries) {
            findEpisodeItem(base, token, uid, item.id, targetSeason, targetEpisode)
                ?: throw IOException("Could not find S${targetSeason}E${targetEpisode} on Jellyfin server.")
        } else {
            val url = "$base/Users/$uid/Items/${item.id}".toHttpUrlOrNull()?.newBuilder()
                ?.addQueryParameter("Fields", DETAIL_FIELDS)
                ?.build()
                ?.toString()
                ?: throw IOException("Invalid Jellyfin server URL")
            getJsonObject(url, token)
        }

        val targetId = mediaObj.optStringClean("Id").ifBlank { item.id }
        val title = mediaObj.optStringClean("Name").ifBlank { item.title }
        val mediaSources = mediaObj.optJSONArray("MediaSources")
        val primarySource = mediaSources?.optJSONObject(0)
        val mediaSourceId = primarySource?.optStringClean("Id").orEmpty().ifBlank { targetId }
        val durationSec = ((primarySource?.optLongSafe("RunTimeTicks") ?: mediaObj.optLongSafe("RunTimeTicks")) / 10_000_000L)
            .toInt()
            .coerceAtLeast(0)
        val sizeBytes = primarySource?.optLongSafe("Size") ?: 0L

        val streamsArray = primarySource?.optJSONArray("MediaStreams")
        val videoStream = findPrimaryVideoStream(streamsArray)
        val sourceHeight = normalizeResolution(videoStream?.optIntSafe("Height") ?: 1080)
        val sourceCodec = videoStream?.optStringClean("Codec").orEmpty().ifBlank { "h264" }

        val authHeaders = mapOf(
            "Authorization" to buildAuthHeader(token),
            "X-Emby-Token" to token,
        )

        val candidates = buildPlaybackStreams(
            base = base,
            token = token,
            itemId = targetId,
            mediaSourceId = mediaSourceId,
            title = title,
            sourceResolution = sourceHeight,
            sourceCodec = sourceCodec,
            season = targetSeason,
            episode = targetEpisode,
            durationSeconds = durationSec,
            sizeBytes = sizeBytes,
            headers = authHeaders,
        )

        val targetResolution = requestedResolution ?: settings.preferredQuality.resolution
        val selected = MediaRepository.pickBestStream(
            candidates = candidates,
            targetResolution = targetResolution,
            preferredCodec = settings.preferredCodec,
        )

        val subtitles = parseSubtitleStreams(
            base = base,
            token = token,
            itemId = targetId,
            mediaSourceId = mediaSourceId,
            mediaStreams = streamsArray,
        )

        ResolvedPlayback(
            subjectId = targetId,
            title = title,
            season = targetSeason,
            episode = targetEpisode,
            selectedStream = selected,
            availableStreams = candidates,
            subtitles = subtitles,
            sourceLabel = "JELLYFIN · ${selected.qualityLabel}",
            dubs = emptyList(),
            activeAudioLabel = "Original Audio",
        )
    }

    private fun fetchSeasonsForSeries(
        base: String,
        token: String,
        userId: String,
        seriesId: String,
    ): List<SeasonInfo> {
        val url = "$base/Shows/$seriesId/Episodes".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("UserId", userId)
            ?.addQueryParameter("Fields", "MediaSources")
            ?.build()
            ?.toString()
            ?: return emptyList()
        val json = getJsonObject(url, token)
        val items = json.optJSONArray("Items") ?: return emptyList()

        val countsBySeason = LinkedHashMap<Int, Int>()
        val resBySeason = LinkedHashMap<Int, MutableSet<Int>>()
        for (i in 0 until items.length()) {
            val ep = items.optJSONObject(i) ?: continue
            val seNum = ep.optIntSafe("ParentIndexNumber")
            if (seNum <= 0) continue
            val epNum = ep.optIntSafe("IndexNumber")
            val prevMax = countsBySeason[seNum] ?: 0
            countsBySeason[seNum] = maxOf(prevMax, epNum, prevMax + 1)
            val epRes = extractResolutionsFromMediaSources(ep.optJSONArray("MediaSources"))
            resBySeason.getOrPut(seNum) { mutableSetOf() }.addAll(epRes)
        }
        return countsBySeason.entries
            .sortedBy { it.key }
            .map { (se, count) ->
                SeasonInfo(
                    seasonNumber = se,
                    episodeCount = count,
                    availableResolutions = resBySeason[se].orEmpty().sortedDescending(),
                )
            }
    }

    private fun findEpisodeItem(
        base: String,
        token: String,
        userId: String,
        seriesId: String,
        season: Int,
        episode: Int,
    ): JSONObject? {
        val url = "$base/Shows/$seriesId/Episodes".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("UserId", userId)
            ?.addQueryParameter("Season", season.toString())
            ?.addQueryParameter("Fields", DETAIL_FIELDS)
            ?.build()
            ?.toString()
            ?: return null
        val json = getJsonObject(url, token)
        val items = json.optJSONArray("Items") ?: return null
        for (i in 0 until items.length()) {
            val ep = items.optJSONObject(i) ?: continue
            if (ep.optIntSafe("IndexNumber") == episode) {
                return ep
            }
        }
        return if (episode - 1 in 0 until items.length()) {
            items.optJSONObject(episode - 1)
        } else {
            items.optJSONObject(0)
        }
    }

    private fun fetchGenreFilters(
        base: String,
        token: String,
        userId: String,
        includeTypes: String,
    ): List<CatalogFilterOption> {
        val url = "$base/Genres".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("UserId", userId)
            ?.addQueryParameter("IncludeItemTypes", includeTypes)
            ?.addQueryParameter("Recursive", "true")
            ?.addQueryParameter("SortBy", "SortName")
            ?.build()
            ?.toString()
            ?: return emptyList()
        val items = getJsonObject(url, token).optJSONArray("Items") ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val name = items.optJSONObject(i)?.optStringClean("Name").orEmpty()
                if (name.isNotBlank()) {
                    add(CatalogFilterOption(label = name, genre = name))
                }
            }
        }.take(16)
    }

    private fun queryItems(
        base: String,
        token: String,
        userId: String,
        includeTypes: String,
        searchTerm: String? = null,
        genre: String? = null,
        year: String? = null,
        sortBy: String = "DateCreated",
        sortOrder: String = "Descending",
        startIndex: Int = 0,
        limit: Int = 20,
        page: Int = 1,
    ): FilteredCatalogPage {
        val builder = "$base/Users/$userId/Items".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("Invalid Jellyfin server URL: $base")
        builder
            .addQueryParameter("IncludeItemTypes", includeTypes)
            .addQueryParameter("Recursive", "true")
            .addQueryParameter("SortBy", sortBy)
            .addQueryParameter("SortOrder", sortOrder)
            .addQueryParameter("StartIndex", startIndex.coerceAtLeast(0).toString())
            .addQueryParameter("Limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("Fields", ITEM_FIELDS)
        if (!searchTerm.isNullOrBlank()) {
            builder.addQueryParameter("SearchTerm", searchTerm)
        }
        if (!genre.isNullOrBlank() && !genre.equals("All", ignoreCase = true)) {
            builder.addQueryParameter("Genres", genre)
        }
        if (!year.isNullOrBlank() && !year.equals("All", ignoreCase = true)) {
            builder.addQueryParameter("Years", year)
        }

        val json = getJsonObject(builder.build().toString(), token)
        val items = parseItemArray(json.optJSONArray("Items"), base, token)
        val total = json.optIntSafe("TotalRecordCount").takeIf { it > 0 } ?: items.size
        val hasMore = (startIndex + items.size) < total
        return FilteredCatalogPage(
            items = items,
            page = page,
            hasMore = hasMore,
            totalCount = total,
        )
    }

    private data class JellyfinSession(val base: String, val token: String, val userId: String)

    private fun requireSession(settings: AppSettings): JellyfinSession {
        val base = normalizeBaseUrl(settings.jellyfinServerUrl)
        val token = settings.jellyfinApiKey.trim()
        if (base.isBlank()) {
            throw IOException("Configure your Jellyfin server URL in Settings → Advanced.")
        }
        if (token.isBlank()) {
            throw IOException("Sign in or enter your Jellyfin API Key in Settings → Advanced.")
        }
        val uid = resolveUserId(base, token, settings.jellyfinUserId)
        return JellyfinSession(base = base, token = token, userId = uid)
    }

    private fun resolveUserId(base: String, token: String, configuredUserId: String): String {
        val cleanConfigured = configuredUserId.trim()
        if (cleanConfigured.isNotBlank()) return cleanConfigured
        val cacheKey = "$base|$token"
        resolvedUserIdCache[cacheKey]?.let { return it }

        val meUser = runCatching { getJsonObject("$base/Users/Me", token).optStringClean("Id") }.getOrDefault("")
        if (meUser.isNotBlank()) {
            resolvedUserIdCache[cacheKey] = meUser
            return meUser
        }

        val usersArr = getJsonArray("$base/Users", token)
        for (i in 0 until usersArr.length()) {
            val uid = usersArr.optJSONObject(i)?.optStringClean("Id").orEmpty()
            if (uid.isNotBlank()) {
                resolvedUserIdCache[cacheKey] = uid
                return uid
            }
        }
        throw IOException("Could not determine Jellyfin user ID. Sign in with username/password or specify a User ID.")
    }

    private fun getJsonObject(url: String, token: String): JSONObject {
        val body = executeGet(url, token)
        return JSONObject(body)
    }

    private fun getJsonArray(url: String, token: String): JSONArray {
        val body = executeGet(url, token)
        return JSONArray(body)
    }

    private fun executeGet(url: String, token: String): String {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", buildAuthHeader(token))
            .header("X-Emby-Token", token)
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Jellyfin HTTP ${resp.code}: ${body.take(120)}")
            }
            return body
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val ITEM_FIELDS = "Overview,Genres,ProductionYear,CommunityRating,RunTimeTicks,BackdropImageTags"
        private const val DETAIL_FIELDS = "Overview,Genres,ProductionYear,CommunityRating,RunTimeTicks,BackdropImageTags,People,MediaSources,MediaStreams"

        fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }

        fun buildAuthHeader(token: String?): String {
            val base = """MediaBrowser Client="${AppMetadata.APP_NAME}", Device="Android TV", DeviceId="arialtv-android-tv", Version="${AppMetadata.VERSION_NAME}""""
            return if (token.isNullOrBlank()) base else """$base, Token="$token""""
        }

        internal fun normalizeResolution(height: Int): Int = when {
            height >= 2000 -> 2160
            height >= 1400 -> 1440
            height >= 960 -> 1080
            height >= 680 -> 720
            height >= 440 -> 480
            height > 0 -> 360
            else -> 1080
        }

        internal fun parseItemArray(array: JSONArray?, base: String, token: String): List<MediaItem> {
            if (array == null) return emptyList()
            val out = mutableListOf<MediaItem>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                parseMediaItem(obj, base, token)?.let { out.add(it) }
            }
            return out
        }

        internal fun parseMediaItem(raw: JSONObject, base: String, token: String): MediaItem? {
            val id = raw.optStringClean("Id")
            if (id.isBlank()) return null
            val type = raw.optStringClean("Type")
            val subjectType = if (type.equals("Series", ignoreCase = true) || type.equals("Episode", ignoreCase = true)) 2 else 1

            val encToken = URLEncoder.encode(token, "UTF-8")
            val posterUrl = "$base/Items/$id/Images/Primary?maxWidth=480&quality=90&api_key=$encToken"
            val backdropTags = raw.optJSONArray("BackdropImageTags")
            val hasBackdrop = backdropTags != null && backdropTags.length() > 0
            val backdropUrl = if (hasBackdrop) {
                "$base/Items/$id/Images/Backdrop/0?maxWidth=1280&quality=88&api_key=$encToken"
            } else {
                posterUrl
            }

            val ratingVal = raw.optDouble("CommunityRating", 0.0)
            val rating = if (ratingVal > 0.0) String.format(java.util.Locale.US, "%.1f", ratingVal) else ""

            val yearInt = raw.optIntSafe("ProductionYear")
            val year = if (yearInt > 0) yearInt.toString() else ""

            val genresArr = raw.optJSONArray("Genres")
            val genres = buildList {
                if (genresArr != null) {
                    for (i in 0 until genresArr.length()) {
                        val g = genresArr.optString(i).trim()
                        if (g.isNotBlank()) add(g)
                    }
                }
            }.joinToString(", ")

            return MediaItem(
                id = id,
                title = raw.optStringClean("Name").ifBlank { "Untitled" },
                year = year,
                rating = rating,
                description = raw.optStringClean("Overview"),
                posterUrl = posterUrl,
                backdropUrl = backdropUrl,
                subjectType = subjectType,
                genre = genres,
                hasResource = true,
            )
        }

        internal fun parsePeople(peopleArr: JSONArray?, base: String, token: String): List<StaffMember> {
            if (peopleArr == null) return emptyList()
            val encToken = URLEncoder.encode(token, "UTF-8")
            val out = mutableListOf<StaffMember>()
            for (i in 0 until minOf(peopleArr.length(), 16)) {
                val p = peopleArr.optJSONObject(i) ?: continue
                val name = p.optStringClean("Name")
                if (name.isBlank()) continue
                val pid = p.optStringClean("Id")
                val hasTag = p.optStringClean("PrimaryImageTag").isNotBlank()
                out.add(
                    StaffMember(
                        id = pid.ifBlank { name },
                        name = name,
                        character = p.optStringClean("Role").ifBlank { p.optStringClean("Type") },
                        avatarUrl = if (pid.isNotBlank() && hasTag) {
                            "$base/Items/$pid/Images/Primary?maxWidth=240&quality=85&api_key=$encToken"
                        } else {
                            ""
                        },
                    ),
                )
            }
            return out
        }

        internal fun extractResolutionsFromMediaSources(mediaSources: JSONArray?): List<Int> {
            if (mediaSources == null) return emptyList()
            val out = mutableListOf<Int>()
            for (i in 0 until mediaSources.length()) {
                val ms = mediaSources.optJSONObject(i) ?: continue
                val video = findPrimaryVideoStream(ms.optJSONArray("MediaStreams")) ?: continue
                val h = video.optIntSafe("Height")
                if (h > 0) out.add(normalizeResolution(h))
            }
            return out.distinct().sortedDescending()
        }

        internal fun findPrimaryVideoStream(mediaStreams: JSONArray?): JSONObject? {
            if (mediaStreams == null) return null
            for (i in 0 until mediaStreams.length()) {
                val s = mediaStreams.optJSONObject(i) ?: continue
                if (s.optStringClean("Type").equals("Video", ignoreCase = true)) {
                    return s
                }
            }
            return null
        }

        internal fun buildPlaybackStreams(
            base: String,
            token: String,
            itemId: String,
            mediaSourceId: String,
            title: String,
            sourceResolution: Int,
            sourceCodec: String,
            season: Int,
            episode: Int,
            durationSeconds: Int,
            sizeBytes: Long,
            headers: Map<String, String>,
        ): List<StreamResource> {
            val encToken = URLEncoder.encode(token, "UTF-8")
            val encSourceId = URLEncoder.encode(mediaSourceId, "UTF-8")
            val sessionId = UUID.randomUUID().toString().replace("-", "")

            val directUrl = "$base/Videos/$itemId/stream?static=true&MediaSourceId=$encSourceId&api_key=$encToken"
            val result = mutableListOf(
                StreamResource(
                    resourceId = "${mediaSourceId}_direct",
                    url = directUrl,
                    title = title,
                    resolution = sourceResolution,
                    codec = sourceCodec,
                    season = season,
                    episode = episode,
                    durationSeconds = durationSeconds,
                    sizeBytes = sizeBytes,
                    headers = headers,
                ),
            )

            val hlsTiers = listOf(
                1080 to 12_000_000,
                720 to 6_000_000,
                480 to 2_500_000,
            ).filter { (res, _) -> res <= sourceResolution }

            for ((res, bitrate) in hlsTiers) {
                val hlsUrl = "$base/Videos/$itemId/master.m3u8?" +
                    "MediaSourceId=$encSourceId" +
                    "&VideoCodec=h264" +
                    "&AudioCodec=aac" +
                    "&MaxHeight=$res" +
                    "&VideoBitrate=$bitrate" +
                    "&AudioBitrate=320000" +
                    "&PlaySessionId=$sessionId" +
                    "&api_key=$encToken"
                result.add(
                    StreamResource(
                        resourceId = "${mediaSourceId}_hls_$res",
                        url = hlsUrl,
                        title = title,
                        resolution = res,
                        codec = "h264",
                        season = season,
                        episode = episode,
                        durationSeconds = durationSeconds,
                        sizeBytes = 0L,
                        headers = headers,
                    ),
                )
            }
            return result
        }

        internal fun parseSubtitleStreams(
            base: String,
            token: String,
            itemId: String,
            mediaSourceId: String,
            mediaStreams: JSONArray?,
        ): List<SubtitleTrack> {
            if (mediaStreams == null) return emptyList()
            val encToken = URLEncoder.encode(token, "UTF-8")
            val encSourceId = URLEncoder.encode(mediaSourceId, "UTF-8")
            val out = mutableListOf<SubtitleTrack>()
            for (i in 0 until mediaStreams.length()) {
                val s = mediaStreams.optJSONObject(i) ?: continue
                if (!s.optStringClean("Type").equals("Subtitle", ignoreCase = true)) continue
                val isText = s.optBoolean("IsTextSubtitleStream", true)
                if (!isText) continue
                val index = s.optIntSafe("Index")
                val langCode = s.optStringClean("Language").ifBlank { "und" }
                val langName = s.optStringClean("DisplayTitle")
                    .ifBlank { s.optStringClean("Language").uppercase() }
                    .ifBlank { "Subtitle #$index" }
                val subUrl = "$base/Videos/$itemId/$encSourceId/Subtitles/$index/Stream.vtt?api_key=$encToken"
                out.add(
                    SubtitleTrack(
                        id = "jf_sub_$index",
                        languageCode = langCode,
                        languageName = langName,
                        url = subUrl,
                        delayMs = 0L,
                    ),
                )
            }
            return out
        }
    }
}
