@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package one.wabbit.web.epoops

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.encodeURLPathPart
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import one.wabbit.lang.xml.XmlDocument
import one.wabbit.lang.xml.XmlElement
import one.wabbit.parsing.TextOnlySpan
import one.wabbit.web.common.Etiquette
import one.wabbit.web.common.RetryAction
import one.wabbit.web.common.RetryPolicy
import one.wabbit.web.common.Schedule
import one.wabbit.web.common.Timeouts
import one.wabbit.web.common.applyEtiquette
import one.wabbit.web.common.applyTimeouts
import one.wabbit.web.common.parseRetryAfterHeader
import one.wabbit.web.common.runWithRetry
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

object EpoOpsMediaTypes {
    const val XML = "application/xml"
    const val JSON = "application/json"
    const val JAVASCRIPT = "application/javascript"
    const val TIFF = "image/tiff"
    const val PNG = "image/png"
}

enum class OpsReferenceType(val wireName: String) {
    APPLICATION("application"),
    PRIORITY("priority"),
    PUBLICATION("publication"),
}

enum class OpsInputFormat(val wireName: String) {
    DOCDB("docdb"),
    EPODOC("epodoc"),
    ORIGINAL("original"),
}

sealed interface OpsInput {
    val format: OpsInputFormat

    fun asApiInput(): String
}

sealed interface OpsPublicationInput : OpsInput

data class OpsDocdbInput(
    val number: String,
    val countryCode: String,
    val kindCode: String,
    val date: String? = null,
) : OpsPublicationInput {
    init {
        require(number.isNotBlank()) { "number must not be blank" }
        require(countryCode.isNotBlank()) { "countryCode must not be blank" }
        require(kindCode.isNotBlank()) { "kindCode must not be blank" }
        require(date == null || date.isNotBlank()) { "date must not be blank if provided" }
    }

    override val format: OpsInputFormat = OpsInputFormat.DOCDB

    override fun asApiInput(): String =
        listOfNotNull(
            countryCode.trim(),
            number.trim(),
            kindCode.trim(),
            date?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(".") { "(${it.percentEncodeOpsSegment()})" }
}

data class OpsEpodocInput(
    val number: String,
    val kindCode: String? = null,
    val date: String? = null,
) : OpsPublicationInput {
    init {
        require(number.isNotBlank()) { "number must not be blank" }
        require(kindCode == null || kindCode.isNotBlank()) { "kindCode must not be blank if provided" }
        require(date == null || date.isNotBlank()) { "date must not be blank if provided" }
    }

    override val format: OpsInputFormat = OpsInputFormat.EPODOC

    override fun asApiInput(): String =
        listOfNotNull(
            number.trim(),
            kindCode?.trim()?.takeIf { it.isNotEmpty() },
            date?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(".") { "(${it.percentEncodeOpsSegment()})" }
}

data class OpsOriginalInput(
    val number: String,
    val countryCode: String? = null,
    val kindCode: String? = null,
    val date: String? = null,
) : OpsInput {
    init {
        require(number.isNotBlank()) { "number must not be blank" }
        require(countryCode == null || countryCode.isNotBlank()) { "countryCode must not be blank if provided" }
        require(kindCode == null || kindCode.isNotBlank()) { "kindCode must not be blank if provided" }
        require(date == null || date.isNotBlank()) { "date must not be blank if provided" }
    }

    override val format: OpsInputFormat = OpsInputFormat.ORIGINAL

    override fun asApiInput(): String =
        listOfNotNull(
            countryCode?.trim()?.takeIf { it.isNotEmpty() },
            number.trim(),
            kindCode?.trim()?.takeIf { it.isNotEmpty() },
            date?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(".") { "(${it.percentEncodeOpsSegment()})" }
}

enum class OpsPublishedEndpoint(val wireName: String) {
    BIBLIO("biblio"),
    ABSTRACT("abstract"),
    FULL_CYCLE("full-cycle"),
    FULLTEXT("fulltext"),
    DESCRIPTION("description"),
    CLAIMS("claims"),
    EQUIVALENTS("equivalents"),
    IMAGES("images"),
}

enum class OpsPublishedSearchConstituent(val wireName: String) {
    BIBLIO("biblio"),
    ABSTRACT("abstract"),
    FULL_CYCLE("full-cycle"),
}

enum class OpsFamilyConstituent(val wireName: String) {
    BIBLIO("biblio"),
    LEGAL("legal"),
}

enum class OpsRegisterConstituent(val wireName: String) {
    BIBLIO("biblio"),
    EVENTS("events"),
    PROCEDURAL_STEPS("procedural-steps"),
    UPP("upp"),
}

data class OpsPublishedSearchRequest(
    val query: String,
    val rangeBegin: Int = 1,
    val rangeEnd: Int = 25,
    val constituent: OpsPublishedSearchConstituent? = null,
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(query.isNotBlank()) { "query must not be blank" }
        require(rangeBegin >= 1) { "rangeBegin must be at least 1" }
        require(rangeEnd >= rangeBegin) { "rangeEnd must be at least rangeBegin" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsRegisterSearchRequest(
    val query: String,
    val rangeBegin: Int = 1,
    val rangeEnd: Int = 25,
    val constituent: OpsRegisterConstituent? = null,
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(query.isNotBlank()) { "query must not be blank" }
        require(rangeBegin >= 1) { "rangeBegin must be at least 1" }
        require(rangeEnd >= rangeBegin) { "rangeEnd must be at least rangeBegin" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsPublishedDataRequest(
    val referenceType: OpsReferenceType,
    val inputs: List<OpsPublicationInput>,
    val endpoint: OpsPublishedEndpoint = OpsPublishedEndpoint.BIBLIO,
    val constituents: List<OpsPublishedSearchConstituent> = emptyList(),
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(inputs.isNotEmpty()) { "inputs must not be empty" }
        require(inputs.map { it.format }.distinct().size == 1) { "all inputs must use the same format" }
        require(constituents.distinct().size == constituents.size) { "constituents must not contain duplicates" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsFamilyRequest(
    val referenceType: OpsReferenceType,
    val inputs: List<OpsPublicationInput>,
    val constituents: List<OpsFamilyConstituent> = emptyList(),
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(inputs.isNotEmpty()) { "inputs must not be empty" }
        require(inputs.map { it.format }.distinct().size == 1) { "all inputs must use the same format" }
        require(constituents.distinct().size == constituents.size) { "constituents must not contain duplicates" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsLegalRequest(
    val referenceType: OpsReferenceType,
    val inputs: List<OpsInput>,
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(inputs.isNotEmpty()) { "inputs must not be empty" }
        require(inputs.map { it.format }.distinct().size == 1) { "all inputs must use the same format" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsRegisterRequest(
    val referenceType: OpsReferenceType,
    val inputs: List<OpsPublicationInput>,
    val constituents: List<OpsRegisterConstituent> = listOf(OpsRegisterConstituent.BIBLIO),
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(inputs.isNotEmpty()) { "inputs must not be empty" }
        require(inputs.map { it.format }.distinct().size == 1) { "all inputs must use the same format" }
        require(constituents.isNotEmpty()) { "constituents must not be empty" }
        require(constituents.distinct().size == constituents.size) { "constituents must not contain duplicates" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsNumberServiceRequest(
    val referenceType: OpsReferenceType,
    val inputs: List<OpsInput>,
    val outputFormat: OpsInputFormat,
    val acceptMimeType: String = EpoOpsMediaTypes.XML,
) {
    init {
        require(inputs.isNotEmpty()) { "inputs must not be empty" }
        require(inputs.map { it.format }.distinct().size == 1) { "all inputs must use the same format" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

data class OpsImageRetrievalRequest(
    val documentPaths: List<String>,
    val page: Int = 1,
    val acceptMimeType: String = EpoOpsMediaTypes.TIFF,
) {
    init {
        require(documentPaths.isNotEmpty()) { "documentPaths must not be empty" }
        require(documentPaths.all { it.isNotBlank() }) { "documentPaths must not contain blank values" }
        require(page >= 1) { "page must be at least 1" }
        require(acceptMimeType.isNotBlank()) { "acceptMimeType must not be blank" }
    }
}

@Serializable
data class EpoOpsAccessTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
)

data class EpoOpsXmlImageReference(
    val path: String,
    val link: String? = null,
)

data class EpoOpsExchangeDocumentSummary(
    val country: String? = null,
    val docNumber: String? = null,
    val kind: String? = null,
    val title: String? = null,
    val abstractText: String? = null,
)

data class EpoOpsTextResponse(
    val url: String,
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val body: String,
    val duration: Duration,
) {
    fun jsonElementOrNull(json: Json = EpoOpsJson): JsonElement? =
        runCatching { json.parseToJsonElement(body) }.getOrNull()

    fun xmlDocument(): XmlDocument<TextOnlySpan> = XmlDocument.parseWithTextOnlySpans(body)

    fun xmlDocumentOrNull(): XmlDocument<TextOnlySpan>? = runCatching { xmlDocument() }.getOrNull()

    fun imageInquiryReferences(): List<EpoOpsXmlImageReference> =
        xmlDocumentOrNull()
            ?.allTags()
            ?.filter { it.localName() == "document-instance" }
            ?.mapNotNull { tag ->
                val link = tag.attrByLocalName("link") ?: tag.attrByLocalName("href")
                link?.trim()?.takeIf { it.isNotEmpty() }?.let { EpoOpsXmlImageReference(path = it, link = it) }
            }
            ?.distinctBy { it.path }
            .orEmpty()

    fun imageInquiryPaths(): List<String> = imageInquiryReferences().map { it.path }

    fun exchangeDocumentSummaries(): List<EpoOpsExchangeDocumentSummary> =
        xmlDocumentOrNull()
            ?.allTags()
            ?.filter { it.localName() == "exchange-document" }
            ?.map { exchange ->
                val firstDocumentId = exchange.firstDescendantTag("document-id")
                val preferredTitle =
                    exchange
                        .descendantTags()
                        .filter { it.localName() == "invention-title" }
                        .sortedByDescending { if (it.attrByLocalName("lang")?.equals("en", ignoreCase = true) == true) 1 else 0 }
                        .firstOrNull()

                EpoOpsExchangeDocumentSummary(
                    country = exchange.attrByLocalName("country") ?: firstDocumentId?.firstDescendantTag("country")?.plainTextOrNull(),
                    docNumber = exchange.attrByLocalName("doc-number") ?: firstDocumentId?.firstDescendantTag("doc-number")?.plainTextOrNull(),
                    kind = exchange.attrByLocalName("kind") ?: firstDocumentId?.firstDescendantTag("kind")?.plainTextOrNull(),
                    title = preferredTitle?.plainTextOrNull(),
                    abstractText = exchange.firstDescendantTag("abstract")?.plainTextOrNull(),
                )
            }
            .orEmpty()
}

data class EpoOpsBinaryResponse(
    val url: String,
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val body: ByteArray,
    val duration: Duration,
)

sealed class EpoOpsApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidInput(message: String) : EpoOpsApiError(message)

    class Unauthorized(
        val url: String,
        val status: Int,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : EpoOpsApiError(
            buildString {
                append("Unauthorized response ")
                append(status)
                append(" from ")
                append(url)
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class OAuth(
        val url: String,
        val status: Int,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : EpoOpsApiError(
            buildString {
                append("OAuth token exchange failed with HTTP ")
                append(status)
                append(" from ")
                append(url)
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class QuotaExceeded(
        val url: String,
        val rejectionReason: String?,
        val throttlingControl: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : EpoOpsApiError(
            buildString {
                append("OPS quota exceeded for ")
                append(url)
                rejectionReason?.takeIf { it.isNotBlank() }?.let {
                    append(" [")
                    append(it)
                    append(']')
                }
                throttlingControl?.takeIf { it.isNotBlank() }?.let {
                    append(" throttling=")
                    append(it)
                }
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class RateLimit(
        val url: String,
        val retryAfter: String?,
        val throttlingControl: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : EpoOpsApiError(
            buildString {
                append("Rate limit exceeded for ")
                append(url)
                retryAfter?.takeIf { it.isNotBlank() }?.let {
                    append(" (Retry-After: ")
                    append(it)
                    append(')')
                }
                throttlingControl?.takeIf { it.isNotBlank() }?.let {
                    append(" throttling=")
                    append(it)
                }
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class Http(
        val url: String,
        val status: Int,
        val bodySample: String?,
        val rejectionReason: String? = null,
        val throttlingControl: String? = null,
        cause: Throwable? = null,
    ) : EpoOpsApiError(
            buildString {
                append("HTTP ")
                append(status)
                append(" from ")
                append(url)
                rejectionReason?.takeIf { it.isNotBlank() }?.let {
                    append(" [")
                    append(it)
                    append(']')
                }
                throttlingControl?.takeIf { it.isNotBlank() }?.let {
                    append(" throttling=")
                    append(it)
                }
                if (!bodySample.isNullOrBlank()) {
                    append(", body sample: ")
                    append(bodySample.take(256))
                }
            },
            cause,
        )

    class Network(
        val url: String,
        cause: Throwable,
    ) : EpoOpsApiError("Network failure talking to $url: ${cause::class.simpleName}: ${cause.message}", cause)

    class Parse(
        val url: String,
        val bodySample: String,
        cause: Throwable,
    ) : EpoOpsApiError(
            "Failed to parse response from $url: ${cause::class.simpleName}: ${cause.message}; body sample: ${bodySample.take(256)}",
            cause,
        )
}

typealias EpoOpsRetryPolicy = RetryPolicy<EpoOpsApiError>

interface EpoOpsApi {
    data class RequestTrace(
        val endpoint: String,
        val url: String,
        val status: Int?,
        val duration: Duration?,
        val responseBody: String?,
        val error: EpoOpsApiError?,
    )

    data class Config(
        val baseUrl: String = "https://ops.epo.org/3.2/rest-services",
        val authUrl: String = "https://ops.epo.org/3.2/auth/accesstoken",
        val consumerKey: String? = null,
        val consumerSecret: String? = null,
        val etiquette: Etiquette = Etiquette("one.wabbit.web.epoops/0.1"),
        val timeouts: Timeouts = Timeouts(
            request = 30.seconds,
            connect = 30.seconds,
            socket = 30.seconds,
        ),
        val retryPolicy: EpoOpsRetryPolicy? = defaultEpoOpsRetryPolicy(),
        val onRequestTrace: ((RequestTrace) -> Unit)? = null,
    ) {
        init {
            require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
            require(authUrl.isNotBlank()) { "authUrl must not be blank" }
            require((consumerKey == null) == (consumerSecret == null)) {
                "consumerKey and consumerSecret must either both be set or both be null"
            }
            require(consumerKey == null || consumerKey.isNotBlank()) { "consumerKey must not be blank if provided" }
            require(consumerSecret == null || consumerSecret.isNotBlank()) { "consumerSecret must not be blank if provided" }
        }
    }

    val config: Config

    suspend fun refreshAccessToken(): EpoOpsAccessTokenResponse

    suspend fun searchPublishedData(request: OpsPublishedSearchRequest): EpoOpsTextResponse

    suspend fun getPublishedData(request: OpsPublishedDataRequest): EpoOpsTextResponse

    suspend fun getFamily(request: OpsFamilyRequest): EpoOpsTextResponse

    suspend fun getLegal(request: OpsLegalRequest): EpoOpsTextResponse

    suspend fun searchRegister(request: OpsRegisterSearchRequest): EpoOpsTextResponse

    suspend fun getRegister(request: OpsRegisterRequest): EpoOpsTextResponse

    suspend fun convertNumber(request: OpsNumberServiceRequest): EpoOpsTextResponse

    suspend fun retrieveImages(request: OpsImageRetrievalRequest): EpoOpsBinaryResponse

    companion object {
        fun defaultEpoOpsRetryPolicy(): EpoOpsRetryPolicy {
            val schedule =
                Schedule.retries(
                    maxRetries = 4,
                    baseDelay = 200.milliseconds,
                    maxDelay = 5.seconds,
                    jitterFactor = 0.2,
                )

            return RetryPolicy(schedule) { error, _ ->
                when (error) {
                    is EpoOpsApiError.Network -> RetryAction.Retry()
                    is EpoOpsApiError.RateLimit ->
                        RetryAction.Retry(parseRetryAfterHeader(error.retryAfter) ?: 1.seconds)
                    is EpoOpsApiError.Http ->
                        if (error.status in setOf(500, 502, 503, 504)) RetryAction.Retry() else RetryAction.Stop
                    is EpoOpsApiError.OAuth ->
                        if (error.status in setOf(500, 502, 503, 504)) RetryAction.Retry() else RetryAction.Stop
                    else -> RetryAction.Stop
                }
            }
        }
    }
}

class KtorEpoOpsApi(
    private val httpClient: HttpClient,
    override val config: EpoOpsApi.Config = EpoOpsApi.Config(),
) : EpoOpsApi {
    private val tokenMutex = Mutex()
    private var cachedToken: CachedAccessToken? = null

    init {
        check(runCatching { httpClient.pluginOrNull(HttpTimeout) }.getOrNull() != null) {
            "HttpTimeout plugin must be installed on the provided HttpClient for per-request timeouts to work."
        }
    }

    override suspend fun refreshAccessToken(): EpoOpsAccessTokenResponse = acquireAccessToken(forceRefresh = true).response

    override suspend fun searchPublishedData(request: OpsPublishedSearchRequest): EpoOpsTextResponse {
        val url =
            buildServiceUrl(
                service = "published-data/search",
                endpoint = request.constituent?.wireName,
            )

        return executeTextRequest("published-data/search", url) { authHeader ->
            httpClient.post(url) {
                expectSuccess = false
                applyCommonRequest(
                    acceptMimeType = request.acceptMimeType,
                    authorizationHeader = authHeader,
                )
                contentType(ContentType.Application.FormUrlEncoded)
                header("X-OPS-Range", "${request.rangeBegin}-${request.rangeEnd}")
                setBody(FormDataContent(Parameters.build { append("q", request.query.trim()) }))
            }
        }
    }

    override suspend fun getPublishedData(request: OpsPublishedDataRequest): EpoOpsTextResponse =
        executeRetrievalTextRequest(
            endpointName = "published-data",
            service = "published-data",
            inputs = request.inputs,
            referenceType = request.referenceType,
            endpoint = request.endpoint.wireName,
            constituents = request.constituents.map { it.wireName },
            acceptMimeType = request.acceptMimeType,
        )

    override suspend fun getFamily(request: OpsFamilyRequest): EpoOpsTextResponse =
        executeRetrievalTextRequest(
            endpointName = "family",
            service = "family",
            inputs = request.inputs,
            referenceType = request.referenceType,
            endpoint = null,
            constituents = request.constituents.map { it.wireName },
            acceptMimeType = request.acceptMimeType,
        )

    override suspend fun getLegal(request: OpsLegalRequest): EpoOpsTextResponse =
        executeRetrievalTextRequest(
            endpointName = "legal",
            service = "legal",
            inputs = request.inputs,
            referenceType = request.referenceType,
            endpoint = null,
            constituents = emptyList(),
            acceptMimeType = request.acceptMimeType,
        )

    override suspend fun searchRegister(request: OpsRegisterSearchRequest): EpoOpsTextResponse {
        val url =
            buildServiceUrl(
                service = "register/search",
                endpoint = request.constituent?.wireName,
            )

        return executeTextRequest("register/search", url) { authHeader ->
            httpClient.post(url) {
                expectSuccess = false
                applyCommonRequest(
                    acceptMimeType = request.acceptMimeType,
                    authorizationHeader = authHeader,
                )
                contentType(ContentType.Application.FormUrlEncoded)
                header("Range", "${request.rangeBegin}-${request.rangeEnd}")
                setBody(FormDataContent(Parameters.build { append("q", request.query.trim()) }))
            }
        }
    }

    override suspend fun getRegister(request: OpsRegisterRequest): EpoOpsTextResponse =
        executeRetrievalTextRequest(
            endpointName = "register",
            service = "register",
            inputs = request.inputs,
            referenceType = request.referenceType,
            endpoint = null,
            constituents = request.constituents.map { it.wireName },
            acceptMimeType = request.acceptMimeType,
        )

    override suspend fun convertNumber(request: OpsNumberServiceRequest): EpoOpsTextResponse {
        val inputFormat = request.inputs.first().format
        requireValidNumberConversion(inputFormat, request.outputFormat)

        return executeRetrievalTextRequest(
            endpointName = "number-service",
            service = "number-service",
            inputs = request.inputs,
            referenceType = request.referenceType,
            endpoint = request.outputFormat.wireName,
            constituents = emptyList(),
            acceptMimeType = request.acceptMimeType,
        )
    }

    override suspend fun retrieveImages(request: OpsImageRetrievalRequest): EpoOpsBinaryResponse {
        val url = buildServiceUrl(service = "published-data/images")
        val normalizedBody =
            request.documentPaths
                .map { normalizeImageRetrievalPath(it, config.baseUrl) }
                .joinToString("\n")

        return executeBinaryRequest("published-data/images", url) { authHeader ->
            httpClient.post(url) {
                expectSuccess = false
                applyCommonRequest(
                    acceptMimeType = request.acceptMimeType,
                    authorizationHeader = authHeader,
                )
                contentType(ContentType.Text.Plain)
                parameter("Range", request.page)
                setBody(normalizedBody)
            }
        }
    }

    private suspend fun executeRetrievalTextRequest(
        endpointName: String,
        service: String,
        inputs: List<OpsInput>,
        referenceType: OpsReferenceType,
        endpoint: String?,
        constituents: List<String>,
        acceptMimeType: String,
    ): EpoOpsTextResponse {
        val useGet = inputs.size == 1
        val sampleInput = inputs.first()
        val url =
            buildServiceUrl(
                service = service,
                referenceType = referenceType,
                inputFormat = sampleInput.format,
                input = if (useGet) sampleInput else null,
                endpoint = endpoint,
                constituents = constituents,
            )

        return executeTextRequest(endpointName, url) { authHeader ->
            if (useGet) {
                httpClient.get(url) {
                    expectSuccess = false
                    applyCommonRequest(
                        acceptMimeType = acceptMimeType,
                        authorizationHeader = authHeader,
                    )
                }
            } else {
                httpClient.post(url) {
                    expectSuccess = false
                    applyCommonRequest(
                        acceptMimeType = acceptMimeType,
                        authorizationHeader = authHeader,
                    )
                    contentType(ContentType.Text.Plain)
                    setBody(inputs.joinToString("\n") { it.asApiInput() })
                }
            }
        }
    }

    private suspend fun executeTextRequest(
        endpoint: String,
        url: String,
        requestFactory: suspend (authorizationHeader: String?) -> HttpResponse,
    ): EpoOpsTextResponse {
        val execute = suspend { runTextRequest(endpoint, url, requestFactory, allowTokenRefresh = true) }
        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }

    private suspend fun runTextRequest(
        endpoint: String,
        url: String,
        requestFactory: suspend (authorizationHeader: String?) -> HttpResponse,
        allowTokenRefresh: Boolean,
    ): EpoOpsTextResponse {
        var remainingRefreshAttempts = if (allowTokenRefresh) 1 else 0

        while (true) {
            val authorizationHeader = authorizationHeaderOrNull()
            val start = TimeSource.Monotonic.markNow()
            val response =
                try {
                    requestFactory(authorizationHeader)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val error = EpoOpsApiError.Network(url, t)
                    emitTrace(endpoint, url, null, start.elapsedNow(), null, error)
                    throw error
                }

            val duration = start.elapsedNow()
            val bodyText = readBodyAsText(response, url)

            if (remainingRefreshAttempts > 0 && authorizationHeader != null && shouldRefreshExpiredToken(response.status.value, bodyText)) {
                remainingRefreshAttempts--
                clearCachedAccessToken()
                continue
            }

            val error = response.toServiceError(url, bodyText)
            if (error != null) {
                emitTrace(endpoint, url, response.status.value, duration, bodyText, error)
                throw error
            }

            val result =
                EpoOpsTextResponse(
                    url = url,
                    status = response.status.value,
                    contentType = response.headers[HttpHeaders.ContentType],
                    headers = response.headers.asSingleValueMap(),
                    body = bodyText,
                    duration = duration,
                )

            emitTrace(endpoint, url, response.status.value, duration, bodyText, null)
            return result
        }
    }

    private suspend fun executeBinaryRequest(
        endpoint: String,
        url: String,
        requestFactory: suspend (authorizationHeader: String?) -> HttpResponse,
    ): EpoOpsBinaryResponse {
        val execute = suspend { runBinaryRequest(endpoint, url, requestFactory, allowTokenRefresh = true) }
        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }

    private suspend fun runBinaryRequest(
        endpoint: String,
        url: String,
        requestFactory: suspend (authorizationHeader: String?) -> HttpResponse,
        allowTokenRefresh: Boolean,
    ): EpoOpsBinaryResponse {
        var remainingRefreshAttempts = if (allowTokenRefresh) 1 else 0

        while (true) {
            val authorizationHeader = authorizationHeaderOrNull()
            val start = TimeSource.Monotonic.markNow()
            val response =
                try {
                    requestFactory(authorizationHeader)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val error = EpoOpsApiError.Network(url, t)
                    emitTrace(endpoint, url, null, start.elapsedNow(), null, error)
                    throw error
                }

            val duration = start.elapsedNow()
            val bodyBytes = readBodyAsBytes(response, url)
            val bodyText = bodyBytes.decodeToStringSafely()

            if (remainingRefreshAttempts > 0 && authorizationHeader != null && shouldRefreshExpiredToken(response.status.value, bodyText)) {
                remainingRefreshAttempts--
                clearCachedAccessToken()
                continue
            }

            val error = response.toServiceError(url, bodyText)
            if (error != null) {
                emitTrace(endpoint, url, response.status.value, duration, bodyText, error)
                throw error
            }

            val result =
                EpoOpsBinaryResponse(
                    url = url,
                    status = response.status.value,
                    contentType = response.headers[HttpHeaders.ContentType],
                    headers = response.headers.asSingleValueMap(),
                    body = bodyBytes,
                    duration = duration,
                )

            emitTrace(endpoint, url, response.status.value, duration, null, null)
            return result
        }
    }

    private suspend fun authorizationHeaderOrNull(): String? {
        if (config.consumerKey.isNullOrBlank() || config.consumerSecret.isNullOrBlank()) return null
        return acquireAccessToken(forceRefresh = false).authorizationHeader()
    }

    private suspend fun acquireAccessToken(forceRefresh: Boolean): CachedAccessToken =
        tokenMutex.withLock {
            val existing = cachedToken
            if (!forceRefresh && existing != null && existing.isUsable()) return existing

            val refreshed = fetchAccessToken()
            cachedToken = refreshed
            refreshed
        }

    private suspend fun fetchAccessToken(): CachedAccessToken {
        val consumerKey = config.consumerKey?.trim().orEmpty()
        val consumerSecret = config.consumerSecret?.trim().orEmpty()
        if (consumerKey.isEmpty() || consumerSecret.isEmpty()) {
            throw EpoOpsApiError.InvalidInput("consumerKey and consumerSecret are required to acquire an OPS access token")
        }

        val url = config.authUrl.normalizedBaseUrl()
        val start = TimeSource.Monotonic.markNow()
        val response =
            try {
                httpClient.post(url) {
                    expectSuccess = false
                    applyEtiquette(config.etiquette)
                    applyTimeouts(config.timeouts)
                    contentType(ContentType.Application.FormUrlEncoded)
                    accept(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, basicAuthorizationHeader(consumerKey, consumerSecret))
                    setBody(FormDataContent(Parameters.build { append("grant_type", "client_credentials") }))
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val error = EpoOpsApiError.Network(url, t)
                emitTrace("auth/accesstoken", url, null, start.elapsedNow(), null, error)
                throw error
            }

        val duration = start.elapsedNow()
        val bodyText = readBodyAsText(response, url)
        if (!response.status.isSuccess()) {
            val error =
                if (response.status.value == 401) {
                    EpoOpsApiError.Unauthorized(url, response.status.value, bodyText.safeBodySample())
                } else {
                    EpoOpsApiError.OAuth(url, response.status.value, bodyText.safeBodySample())
                }
            emitTrace("auth/accesstoken", url, response.status.value, duration, bodyText, error)
            throw error
        }

        val decoded =
            try {
                EpoOpsJson.decodeFromString(EpoOpsAccessTokenResponse.serializer(), bodyText)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val error = EpoOpsApiError.Parse(url, bodyText.safeBodySample(), t)
                emitTrace("auth/accesstoken", url, response.status.value, duration, bodyText, error)
                throw error
            }

        val cached =
            CachedAccessToken(
                response = decoded,
                expiresAt =
                    decoded.expiresIn
                        ?.takeIf { it > 0 }
                        ?.let { Clock.System.now() + it.seconds },
            )

        emitTrace("auth/accesstoken", url, response.status.value, duration, bodyText, null)
        return cached
    }

    private suspend fun clearCachedAccessToken() {
        tokenMutex.withLock {
            cachedToken = null
        }
    }

    private fun buildServiceUrl(
        service: String,
        referenceType: OpsReferenceType? = null,
        inputFormat: OpsInputFormat? = null,
        input: OpsInput? = null,
        endpoint: String? = null,
        constituents: List<String> = emptyList(),
    ): String =
        listOfNotNull(
            config.baseUrl.normalizedBaseUrl(),
            service.trim().trim('/'),
            referenceType?.wireName,
            inputFormat?.wireName,
            input?.asApiInput(),
            endpoint?.trim()?.takeIf { it.isNotEmpty() },
            constituents.takeIf { it.isNotEmpty() }?.joinToString(","),
        ).joinToString("/")

    private fun HttpRequestBuilder.applyCommonRequest(
        acceptMimeType: String,
        authorizationHeader: String?,
    ) {
        val parsedAccept =
            runCatching { ContentType.parse(acceptMimeType) }.getOrElse { error ->
                throw EpoOpsApiError.InvalidInput("invalid acceptMimeType '$acceptMimeType': ${error.message}")
            }

        applyEtiquette(config.etiquette)
        applyTimeouts(config.timeouts)
        accept(parsedAccept)
        authorizationHeader?.let { header(HttpHeaders.Authorization, it) }
    }

    private fun emitTrace(
        endpoint: String,
        url: String,
        status: Int?,
        duration: Duration?,
        responseBody: String?,
        error: EpoOpsApiError?,
    ) {
        runCatching {
            config.onRequestTrace?.invoke(
                EpoOpsApi.RequestTrace(
                    endpoint = endpoint,
                    url = url,
                    status = status,
                    duration = duration,
                    responseBody = responseBody,
                    error = error,
                ),
            )
        }
    }
}

private data class CachedAccessToken(
    val response: EpoOpsAccessTokenResponse,
    val expiresAt: Instant?,
) {
    fun isUsable(now: Instant = Clock.System.now()): Boolean =
        expiresAt == null || now + 30.seconds < expiresAt

    fun authorizationHeader(): String {
        val tokenType = response.tokenType?.trim().orEmpty().ifEmpty { "Bearer" }
        return "$tokenType ${response.accessToken.trim()}"
    }
}

private val EpoOpsJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

private fun requireValidNumberConversion(
    inputFormat: OpsInputFormat,
    outputFormat: OpsInputFormat,
) {
    val allowed =
        when (inputFormat) {
            OpsInputFormat.DOCDB -> setOf(OpsInputFormat.ORIGINAL)
            OpsInputFormat.EPODOC -> setOf(OpsInputFormat.DOCDB, OpsInputFormat.ORIGINAL)
            OpsInputFormat.ORIGINAL -> setOf(OpsInputFormat.DOCDB, OpsInputFormat.EPODOC)
        }

    require(outputFormat in allowed) {
        "cannot convert from ${inputFormat.wireName} to ${outputFormat.wireName}"
    }
}

private suspend fun readBodyAsText(
    response: HttpResponse,
    url: String,
): String =
    try {
        response.body<String>()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        throw EpoOpsApiError.Network(url, t)
    }

private suspend fun readBodyAsBytes(
    response: HttpResponse,
    url: String,
): ByteArray =
    try {
        response.body()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        throw EpoOpsApiError.Network(url, t)
    }

private fun HttpResponse.toServiceError(
    url: String,
    bodyText: String,
): EpoOpsApiError? {
    val status = status.value
    val rejectionReason = headers["X-Rejection-Reason"]
    val throttlingControl = headers["X-Throttling-Control"]
    return when {
        status == 429 ->
            EpoOpsApiError.RateLimit(
                url = url,
                retryAfter = headers[HttpHeaders.RetryAfter],
                throttlingControl = throttlingControl,
                bodySample = bodyText.safeBodySample(),
            )
        status == 401 ->
            EpoOpsApiError.Unauthorized(
                url = url,
                status = status,
                bodySample = bodyText.safeBodySample(),
            )
        status == 403 && !rejectionReason.isNullOrBlank() ->
            EpoOpsApiError.QuotaExceeded(
                url = url,
                rejectionReason = rejectionReason,
                throttlingControl = throttlingControl,
                bodySample = bodyText.safeBodySample(),
            )
        status !in 200..299 ->
            EpoOpsApiError.Http(
                url = url,
                status = status,
                bodySample = bodyText.safeBodySample(),
                rejectionReason = rejectionReason,
                throttlingControl = throttlingControl,
            )
        else -> null
    }
}

private fun normalizeImageRetrievalPath(
    rawPath: String,
    baseUrl: String,
): String {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) {
        throw EpoOpsApiError.InvalidInput("image retrieval path must not be blank")
    }

    val publishedDataImagesMarker = "published-data/images/"
    return when {
        publishedDataImagesMarker in trimmed -> trimmed.substringAfter(publishedDataImagesMarker)
        trimmed.startsWith(baseUrl.normalizedBaseUrl()) ->
            trimmed.removePrefix(baseUrl.normalizedBaseUrl()).trimStart('/')
        trimmed.startsWith('/') -> trimmed.trimStart('/')
        else -> trimmed
    }
}

private fun basicAuthorizationHeader(
    consumerKey: String,
    consumerSecret: String,
): String {
    val raw = "$consumerKey:$consumerSecret".encodeToByteArray()
    return "Basic ${Base64.Default.encode(raw)}"
}

private fun String.percentEncodeOpsSegment(): String =
    encodeURLPathPart().replace("%2F", "/").replace("%5C", "\\")

private fun String.normalizedBaseUrl(): String = trim().trimEnd('/')

private fun String.safeBodySample(maxLen: Int = 512): String = take(maxLen)

private fun ByteArray.decodeToStringSafely(): String = runCatching { decodeToString() }.getOrDefault("")

private fun shouldRefreshExpiredToken(
    status: Int,
    bodyText: String,
): Boolean {
    if (status !in setOf(400, 401)) return false
    return extractOpsMessage(bodyText)?.equals("invalid_access_token", ignoreCase = true) == true
}

private fun extractOpsMessage(bodyText: String): String? {
    val xml = runCatching { XmlDocument.parseWithTextOnlySpans(bodyText) }.getOrNull() ?: return null
    return xml.allTags().firstOrNull { it.localName() == "message" }?.plainTextOrNull()
}

private fun HttpResponse.headersAsMap(): Map<String, String> = headers.asSingleValueMap()

private fun io.ktor.http.Headers.asSingleValueMap(): Map<String, String> =
    names().associateWith { name -> getAll(name)?.joinToString(", ").orEmpty() }

private fun XmlDocument<TextOnlySpan>.allTags(): List<XmlElement.Tag<TextOnlySpan>> {
    val roots = children.filterIsInstance<XmlElement.Tag<TextOnlySpan>>()
    return buildList {
        roots.forEach { root ->
            add(root)
            addAll(root.descendantTags())
        }
    }
}

private fun XmlElement.Tag<TextOnlySpan>.descendantTags(): List<XmlElement.Tag<TextOnlySpan>> =
    buildList {
        val iterator = descendentIterator()
        while (iterator.hasNext()) {
            val element = iterator.next()
            if (element is XmlElement.Tag<TextOnlySpan>) add(element)
        }
    }

private fun XmlElement.Tag<TextOnlySpan>.firstDescendantTag(localName: String): XmlElement.Tag<TextOnlySpan>? =
    descendantTags().firstOrNull { it.localName() == localName }

private fun XmlElement.Tag<TextOnlySpan>.localName(): String = name.substringAfter(':').substringAfterLast('}')

private fun XmlElement.Tag<TextOnlySpan>.attrByLocalName(localName: String): String? =
    attrs
        .firstOrNull { attr -> attr.name.value.substringAfter(':').substringAfterLast('}') == localName }
        ?.value
        ?.value
        ?.asString()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private fun XmlElement.Tag<TextOnlySpan>.plainTextOrNull(): String? {
    val builder = StringBuilder()

    fun appendPlainText(element: XmlElement<TextOnlySpan>) {
        when (element) {
            is XmlElement.Text -> builder.append(element.text)
            is XmlElement.CDATA -> builder.append(element.text)
            is XmlElement.EntityRef -> builder.append(element.text)
            is XmlElement.Comment -> Unit
            is XmlElement.PI -> Unit
            is XmlElement.UnopenedTag -> Unit
            is XmlElement.UnclosedTag -> Unit
            is XmlElement.Tag -> element.children.forEach(::appendPlainText)
        }
    }

    children.forEach(::appendPlainText)
    return builder.toString().normalizeWhitespace().takeIf { it.isNotEmpty() }
}

private fun String.normalizeWhitespace(): String = trim().replace(Regex("\\s+"), " ")
