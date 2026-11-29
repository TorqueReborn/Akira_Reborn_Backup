package com.ghostreborn.akira.features.manga.data

import android.content.Context
import android.util.Log
import com.ghostreborn.akira.core.config.MkissaClientConfig
import com.ghostreborn.akira.core.config.MkissaConfigProvider
import com.ghostreborn.akira.core.config.OperationRegistry
import com.ghostreborn.akira.core.network.MkissaGraphQlTransport
import com.ghostreborn.akira.features.auth.services.AuthRepository
import com.ghostreborn.akira.features.auth.services.TokenManager
import com.ghostreborn.akira.features.home.models.AnimeDetail
import com.ghostreborn.akira.features.home.models.AnimePageResult
import com.ghostreborn.akira.features.home.services.AnimeRepository
import com.ghostreborn.akira.features.manga.models.MangaPage
import com.ghostreborn.akira.features.player.services.CryptoBootstrap
import com.ghostreborn.akira.features.player.services.Decryptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

interface MangaRepository {
    suspend fun fetchMangaList(
        page: Int = 1,
        limit: Int = 26,
        searchQuery: String? = null,
        sortBy: String? = null,
        countryOrigin: String? = null,
        context: Context? = null
    ): AnimePageResult

    suspend fun fetchMangaDetail(
        mangaId: String,
        context: Context? = null
    ): AnimeDetail

    suspend fun fetchChapterPages(
        context: Context,
        mangaId: String,
        chapterString: String,
        translationType: String = "sub"
    ): List<MangaPage>
}

class DefaultMangaRepository(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val animeRepository: AnimeRepository = AnimeRepository
) : MangaRepository {

    private val chapterPagesCache = ConcurrentHashMap<String, List<MangaPage>>()

    private fun getHeaders(buildId: String = MkissaConfigProvider.currentBuildId): Map<String, String> {
        val endpoints = MkissaConfigProvider.currentEndpoints
        return mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36 Edg/154.0.0.0",
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to endpoints.appReferer,
            "Origin" to endpoints.appOrigin,
            "x-build-id" to buildId,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site"
        )
    }

    override suspend fun fetchMangaList(
        page: Int,
        limit: Int,
        searchQuery: String?,
        sortBy: String?,
        countryOrigin: String?,
        context: Context?
    ): AnimePageResult = withContext(Dispatchers.IO) {
        val config = if (context != null) MkissaConfigProvider.getConfig(context) else MkissaConfigProvider.currentConfig
        val buildId = config.buildId
        val queryHash = config.getOperationHash(OperationRegistry.OP_MANGA_BROWSE)

        if (context != null) {
            animeRepository.loadContentPreferences(context)
        }

        val searchObj = JSONObject().apply {
            put("allowAdult", animeRepository.allowAdult)
            put("allowUnknown", animeRepository.allowUnknown)
            put("denyEcchi", animeRepository.denyEcchi)
        }

        val q = searchQuery?.trim()
        if (!q.isNullOrEmpty()) {
            searchObj.put("query", q)
            searchObj.put("sortBy", sortBy ?: "Top")
        } else {
            if (!sortBy.isNullOrEmpty()) searchObj.put("sortBy", sortBy)
        }

        val variablesObj = JSONObject().apply {
            put("search", searchObj)
            put("limit", limit)
            put("page", page)
            put("translationType", "sub")
            if (!countryOrigin.isNullOrEmpty() && countryOrigin != "ALL") {
                put("countryOrigin", countryOrigin)
            }
        }

        val extensionsObj = JSONObject().apply {
            put("persistedQuery", JSONObject().apply {
                put("version", 1)
                put("sha256Hash", queryHash)
            })
        }

        val body = MkissaGraphQlTransport.executePersistedQuery(
            client = httpClient,
            apiBaseUrl = config.endpoints.apiBaseUrl,
            variables = variablesObj,
            extensions = extensionsObj,
            headers = getHeaders(buildId),
            authToken = AuthRepository.getValidAccessTokenOrNull(context)
        )

        parseMangaResponse(body, page)
    }

    private fun parseMangaResponse(rawResponse: String, page: Int): AnimePageResult {
        val json = JSONObject(rawResponse)
        if (json.has("errors")) {
            val errors = json.optJSONArray("errors")
            val first = errors?.optJSONObject(0)
            throw IllegalStateException(first?.optString("message") ?: "API query error")
        }

        val data = json.optJSONObject("data") ?: throw IllegalStateException("Response missing 'data' object.")
        val mangas = data.optJSONObject("mangas") ?: throw IllegalStateException("Response missing 'mangas' object.")

        val pageInfo = mangas.optJSONObject("pageInfo")
        val total = pageInfo?.optInt("total", 0) ?: 0

        val edges = mangas.optJSONArray("edges")
        val list = mutableListOf<com.ghostreborn.akira.features.home.models.AnimeShow>()
        if (edges != null) {
            for (i in 0 until edges.length()) {
                val item = edges.optJSONObject(i)
                if (item != null) {
                    val show = com.ghostreborn.akira.features.home.models.AnimeShow.fromJson(item)
                    list.add(show.copy(type = show.type ?: "manga"))
                }
            }
        }

        return AnimePageResult(shows = list, total = total, page = page)
    }

    override suspend fun fetchMangaDetail(
        mangaId: String,
        context: Context?
    ): AnimeDetail = withContext(Dispatchers.IO) {
        val config = if (context != null) MkissaConfigProvider.getConfig(context) else MkissaConfigProvider.currentConfig
        val buildId = config.buildId

        val query = """
            query(${'$'}_id: String!, ${'$'}search: SearchInput) {
              manga(_id: ${'$'}_id, search: ${'$'}search) {
                _id
                name
                englishName
                nativeName
                thumbnail
                description
                genres
                status
                type
                season
                score
                availableChaptersDetail
                availableChapters
                lastChapterInfo
              }
            }
        """.trimIndent()

        val variablesObj = JSONObject().apply {
            put("_id", mangaId)
            put("search", JSONObject().apply {
                put("allowAdult", animeRepository.allowAdult)
                put("allowUnknown", animeRepository.allowUnknown)
                put("denyEcchi", animeRepository.denyEcchi)
            })
        }

        val body = MkissaGraphQlTransport.executeRawQuery(
            client = httpClient,
            apiBaseUrl = config.endpoints.apiBaseUrl,
            query = query,
            variables = variablesObj,
            headers = getHeaders(buildId),
            authToken = AuthRepository.getValidAccessTokenOrNull(context)
        )

        val json = JSONObject(body)
        if (json.has("errors")) {
            val errors = json.optJSONArray("errors")
            val first = errors?.optJSONObject(0)
            throw IllegalStateException(first?.optString("message") ?: "Failed to load manga details")
        }

        val data = json.optJSONObject("data") ?: throw IllegalStateException("Response missing 'data' object.")
        val mangaObj = data.optJSONObject("manga") ?: throw IllegalStateException("Manga details not found.")

        val detail = AnimeDetail.fromJson(mangaObj)
        detail.copy(type = "manga")
    }

    override suspend fun fetchChapterPages(
        context: Context,
        mangaId: String,
        chapterString: String,
        translationType: String
    ): List<MangaPage> = withContext(Dispatchers.IO) {
        // MKissa's UI may expose manga entities with a synthetic "manga@" prefix.
        // Its own reader strips that prefix before sending chapterPages.mangaId.
        val requestMangaId = mangaId.trim().removePrefix("manga@")
        require(requestMangaId.isNotBlank()) { "Manga ID is empty after normalization." }
        val cacheKey = "$requestMangaId:$chapterString:$translationType"
        chapterPagesCache[cacheKey]?.let { return@withContext it }

        var config = MkissaConfigProvider.getConfig(context)
        val effectiveLane = OperationRegistry.LANE_CHAPTER_PAGES

        val requestAuthToken = try {
            AuthRepository.getValidAccessTokenOrNull(context)
        } catch (_: Exception) {
            null
        } ?: if (!TokenManager.isAccessTokenExpired(context)) TokenManager.getAccessToken(context) else null

        suspend fun executePagesQuery(
            bootstrap: CryptoBootstrap,
            cfg: MkissaClientConfig,
            explicitAaReq: String? = null
        ): String {
            val activeQueryHash = cfg.operationHashes[OperationRegistry.OP_CHAPTER_PAGES]
                ?: cfg.getOperationHash(OperationRegistry.OP_CHAPTER_PAGES)

            val effectiveAaReq = explicitAaReq ?: Decryptor.generateAaReq(
                queryHash = activeQueryHash,
                bootstrap = bootstrap,
                buildId = cfg.buildId,
                config = cfg
            )

            val variablesObj = JSONObject().apply {
                put("mangaId", requestMangaId)
                put("translationType", translationType.lowercase())
                put("chapterString", chapterString)
                put("page", JSONObject.NULL)
                put("limit", 10)
                put("offset", 0)
                // MKissa enables qat for its mobile frontend; Akira is a mobile client too.
                put("qat", true)
            }

            val extensionsObj = JSONObject().apply {
                put("persistedQuery", JSONObject().apply {
                    put("version", 1)
                    put("sha256Hash", activeQueryHash)
                })
                put("k", effectiveLane)
                put("aaReq", effectiveAaReq)
            }


            return MkissaGraphQlTransport.executePersistedQuery(
                client = httpClient,
                apiBaseUrl = cfg.endpoints.apiBaseUrl,
                variables = variablesObj,
                extensions = extensionsObj,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36 Edg/154.0.0.0",
                    "Accept" to "*/*",
                    "Accept-Language" to "en-US,en;q=0.9",
                    "Referer" to cfg.endpoints.appReferer,
                    "Origin" to cfg.endpoints.appOrigin,
                    "x-build-id" to cfg.buildId
                ),
                authToken = requestAuthToken
            )
        }

        Log.d("MangaDebug", "Loading manga chapter pages (lane=$effectiveLane)")

        fun isUnknownBuildId(value: String?): Boolean =
            value?.contains("unknown_build_id", ignoreCase = true) == true

        suspend fun refreshBuildConfiguration(): CryptoBootstrap {
            Log.w("MangaDebug", "MKissa rejected the active build ID; refreshing deployment configuration")
            MkissaConfigProvider.invalidate(context)
            Decryptor.invalidateBootstrapCache()
            config = MkissaConfigProvider.getConfig(context, forceRefresh = true)
            return Decryptor.getBootstrap(
                context,
                lane = effectiveLane,
                buildId = config.buildId,
                authToken = requestAuthToken,
                forceRefresh = true,
                config = config
            )
        }

        var bootstrap = try {
            Decryptor.getBootstrap(
                context,
                lane = effectiveLane,
                buildId = config.buildId,
                authToken = requestAuthToken,
                config = config
            )
        } catch (e: Exception) {
            if (!isUnknownBuildId(e.message)) throw e
            refreshBuildConfiguration()
        }

        var primaryError: Exception? = null
        var responseStr = try {
            executePagesQuery(bootstrap, config)
        } catch (e: Exception) {
            primaryError = e
            Log.e("MangaDebug", "PRIMARY FAILED: ${e.message}", e)
            ""
        }

        // The build can be rejected by either the bootstrap endpoint or the GraphQL endpoint.
        // Refresh the build ID and all build-dependent crypto state together, then retry once.
        if (isUnknownBuildId(primaryError?.message) || isUnknownBuildId(responseStr)) {
            bootstrap = refreshBuildConfiguration()
            primaryError = null
            responseStr = executePagesQuery(bootstrap, config)
        }

        // Retry with refreshed bootstrap or raw query fallback if primary failed
        if (responseStr.isBlank() || responseStr.contains("PERSISTED_QUERY_NOT_FOUND", ignoreCase = true) || responseStr.contains("AA_CRYPTO_MISSING", ignoreCase = true)) {
            val isNotFound = responseStr.contains("PERSISTED_QUERY_NOT_FOUND", ignoreCase = true)
            Log.w("MangaDebug", "Chapter query needs fallback (persistedQueryNotFound=$isNotFound)")
            if (isNotFound) {
                // Backend requires raw GraphQL query body when the hash is not in its Redis/persisted cache
                try {
                    // Keep this operation aligned with MKissa's current mobile frontend:
                    // page is optional and qat is enabled by its mobile-client flag.
                    val rawQuery = """query(
  ${'$'}mangaId: String!
  ${'$'}translationType: VaildTranslationTypeMangaEnumType!
  ${'$'}chapterString: String!
  ${'$'}page: Int
  ${'$'}limit: Int!
  ${'$'}offset: Int
  ${'$'}qat: Boolean
) {
  chapterPages(
    mangaId: ${'$'}mangaId
    translationType: ${'$'}translationType
    chapterString: ${'$'}chapterString
    page: ${'$'}page
    limit: ${'$'}limit
    offset: ${'$'}offset
    qat: ${'$'}qat
  ) {
    edges {
      streamerId
      sourceName
      chapterString
      pictureUrls
      pictureUrlsProcessed
      pictureUrlHead
      notes
      uploadDate
      sourceUrl
      priority
      versionFix
    }
    pageInfo {
      total
    }
    manga {
      countryOfOrigin
    }
  }
}"""

                    val variablesObj = JSONObject().apply {
                        put("mangaId", requestMangaId)
                        put("translationType", translationType.lowercase())
                        put("chapterString", chapterString)
                        put("page", JSONObject.NULL)
                        put("limit", 10)
                        put("offset", 0)
                        put("qat", true)
                    }
                    val rawQueryHash = OperationRegistry.computeQueryHash(rawQuery)
                    val effectiveAaReq = Decryptor.generateAaReq(
                        queryHash = rawQueryHash,
                        bootstrap = bootstrap,
                        buildId = config.buildId,
                        config = config
                    )
                    val extensionsObj = JSONObject().apply {
                        put("k", effectiveLane)
                        put("aaReq", effectiveAaReq)
                    }
                    Log.d("MangaDebug", "Executing MKissa raw chapter query fallback")
                    responseStr = MkissaGraphQlTransport.executeRawQuery(
                        client = httpClient,
                        apiBaseUrl = config.endpoints.apiBaseUrl,
                        query = rawQuery,
                        variables = variablesObj,
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36 Edg/154.0.0.0",
                            "Accept" to "*/*",
                            "Accept-Language" to "en-US,en;q=0.9",
                            "Referer" to config.endpoints.appReferer,
                            "Origin" to config.endpoints.appOrigin,
                            "x-build-id" to config.buildId
                        ),
                        authToken = requestAuthToken,
                        extensions = extensionsObj
                    )
                    Log.d("MangaDebug", "Raw chapter query fallback completed")
                } catch (e: Exception) {
                    Log.e("MangaDebug", "Raw chapter query fallback failed: ${e.message}", e)
                }
            } else {
                try {
                    bootstrap = Decryptor.getBootstrap(context, lane = effectiveLane, buildId = config.buildId, authToken = requestAuthToken, forceRefresh = true, config = config)
                    responseStr = executePagesQuery(bootstrap, config)
                    Log.d("MangaDebug", "Chapter query refresh retry completed")
                } catch (e: Exception) {
                    Log.e("MangaDebug", "Chapter query retry failed: ${e.message}", e)
                }
            }
        }

        val pages = parseChapterPages(responseStr, bootstrap, config)
        if (pages.isNotEmpty()) {
            chapterPagesCache[cacheKey] = pages
        }
        pages
    }

    private fun parseChapterPages(
        rawResponse: String,
        bootstrap: CryptoBootstrap? = null,
        config: MkissaClientConfig? = null
    ): List<MangaPage> {
        if (rawResponse.isBlank()) {
            throw IllegalStateException("MKissa returned an empty chapter response.")
        }

        val root = try {
            JSONObject(rawResponse)
        } catch (e: Exception) {
            throw IllegalStateException("MKissa returned an invalid chapter response.", e)
        }

        val errors = root.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            val messages = (0 until errors.length()).mapNotNull { index ->
                errors.optJSONObject(index)?.optString("message")?.takeIf { it.isNotBlank() }
            }
            throw IllegalStateException(messages.firstOrNull() ?: "MKissa chapter query failed.")
        }

        val data = root.optJSONObject("data")
            ?: throw IllegalStateException("MKissa chapter response did not contain data.")

        // MKissa may wrap the GraphQL data in an encrypted payload.
        val encryptedPayload = data.optString("tobeparsed", "")
        val effectiveData = if (encryptedPayload.isNotBlank()) {
            val activeBootstrap = bootstrap
                ?: throw IllegalStateException("MKissa returned encrypted chapter data without a crypto bootstrap.")
            val decryptedJson = try {
                Decryptor.decrypt(
                    payload = encryptedPayload,
                    partBBase64 = activeBootstrap.partB,
                    buildId = activeBootstrap.buildId,
                    config = config
                )
            } catch (e: Exception) {
                throw IllegalStateException("Unable to decrypt MKissa chapter data.", e)
            }
            val decryptedObject = try {
                JSONObject(decryptedJson)
            } catch (e: Exception) {
                throw IllegalStateException("MKissa decrypted chapter data was not valid JSON.", e)
            }
            decryptedObject.optJSONObject("data") ?: decryptedObject
        } else {
            data
        }

        val chapterPagesObj = effectiveData.optJSONObject("chapterPages")
            ?: effectiveData.optJSONObject("chapter")
            ?: throw IllegalStateException("MKissa response did not contain chapterPages.")

        val edges = chapterPagesObj.optJSONArray("edges")

        // Match MKissa's own reader: its page URL resolver reads pictureUrls and
        // resolves each entry against pictureUrlHead. pictureUrlsProcessed is
        // metadata used elsewhere in the frontend, not the reader's image list.
        val edgeCandidates = edges?.let { edgeArray ->
            (0 until edgeArray.length()).mapNotNull { edgeArray.optJSONObject(it) }
        }.orEmpty()
        val selectedEdge = edgeCandidates.firstOrNull { edge ->
            val sourceName = edge.optString("sourceName", "")
            sourceName.isNotBlank() &&
                sourceName != "unkonw" &&
                !sourceName.contains("Wp-") &&
                extractImageUrls(
                    edge.optJSONArray("pictureUrls"),
                    normalizePictureHead(edge.optString("pictureUrlHead", ""))
                ).isNotEmpty()
        } ?: edgeCandidates.firstOrNull { edge ->
            extractImageUrls(
                edge.optJSONArray("pictureUrls"),
                normalizePictureHead(edge.optString("pictureUrlHead", ""))
            ).isNotEmpty()
        }

        val pageUrls = if (selectedEdge != null) {
            extractImageUrls(
                selectedEdge.optJSONArray("pictureUrls"),
                normalizePictureHead(selectedEdge.optString("pictureUrlHead", ""))
            )
        } else {
            extractImageUrls(
                chapterPagesObj.optJSONArray("pictureUrls"),
                normalizePictureHead(chapterPagesObj.optString("pictureUrlHead", ""))
            )
        }

        if (pageUrls.isEmpty()) {
            throw IllegalStateException(
                "MKissa returned chapter metadata, but no usable page image URLs were found."
            )
        }

        val imageHeaders = mapOf(
            "Referer" to "https://mkissa.to/",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:158.0) Gecko/20100101 Firefox/158.0",
            "Accept" to "image/avif,image/jxl,image/webp,image/png,image/svg+xml,image/*;q=0.8,*/*;q=0.5"
        )

        return pageUrls.mapIndexed { index, url ->
            MangaPage(
                pageNumber = index + 1,
                imageUrl = url,
                headers = imageHeaders
            )
        }
    }

    private fun normalizePictureHead(rawHead: String): String {
        val head = rawHead.trim()
        if (head.isBlank()) return ""
        // Mirrors MKissa's L8(): preserve an existing scheme/protocol-relative
        // URL, otherwise prefix https://. The reader adds the slash per path.
        return if (head.contains("//")) head else "https://$head"
    }

    private fun extractImageUrls(images: JSONArray?, pictureHead: String): List<String> {
        if (images == null) return emptyList()
        val urls = ArrayList<String>(images.length())
        for (index in 0 until images.length()) {
            val item = images.opt(index)
            val rawUrl = when (item) {
                is JSONObject -> sequenceOf("url", "u", "src", "imageUrl", "pictureUrl")
                    .map { key -> item.optString(key, "") }
                    .firstOrNull { it.isNotBlank() }
                    .orEmpty()
                is String -> item
                else -> ""
            }.trim()

            if (rawUrl.isBlank()) continue
            val resolved = when {
                rawUrl.startsWith("http://", ignoreCase = true) ||
                    rawUrl.startsWith("https://", ignoreCase = true) ||
                    rawUrl.startsWith("blob:", ignoreCase = true) -> rawUrl
                rawUrl.startsWith("//") -> "https:$rawUrl"
                pictureHead.isNotBlank() -> {
                    val base = if (pictureHead.endsWith("/")) pictureHead else "$pictureHead/"
                    val path = if (rawUrl.startsWith("/")) rawUrl.substring(1) else rawUrl
                    base + path
                }
                else -> rawUrl
            }
            urls.add(resolved)
        }
        return urls.distinct()
    }


}
