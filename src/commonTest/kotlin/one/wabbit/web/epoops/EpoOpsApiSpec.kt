package one.wabbit.web.epoops

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EpoOpsApiSpec {
    @Test
    fun `single published-data request exchanges token and parses xml helpers`() = runTest {
        var authCalls = 0
        lateinit var publishedRequest: HttpRequestData
        val client =
            testClient { request ->
                when (request.url.encodedPath) {
                    "/3.2/auth/accesstoken" -> {
                        authCalls += 1
                        assertEquals(HttpMethod.Post, request.method)
                        assertEquals("Basic a2V5OnNlY3JldA==", request.headers[HttpHeaders.Authorization])
                        assertContains(request.bodyText(), "grant_type=client_credentials")
                        respondJson(
                            """
                            {
                              "access_token": "token-1",
                              "token_type": "Bearer",
                              "expires_in": 3600
                            }
                            """.trimIndent(),
                        )
                    }

                    "/3.2/rest-services/published-data/publication/docdb/(EP).(1000000).(A1)/biblio" -> {
                        publishedRequest = request
                        respondXml(
                            """
                            <ops:world-patent-data xmlns:ops="http://ops.epo.org">
                              <exchange-documents>
                                <exchange-document country="EP" doc-number="1000000" kind="A1">
                                  <bibliographic-data>
                                    <invention-title lang="en">Widget Press</invention-title>
                                  </bibliographic-data>
                                  <abstract lang="en">
                                    <p>Improved pressing system.</p>
                                  </abstract>
                                </exchange-document>
                              </exchange-documents>
                              <ops:document-instance link="https://ops.epo.org/3.2/rest-services/published-data/images/EP/1000000/A1/fullimage" />
                            </ops:world-patent-data>
                            """.trimIndent(),
                        )
                    }

                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorEpoOpsApi(
                client,
                config =
                    EpoOpsApi.Config(
                        consumerKey = "key",
                        consumerSecret = "secret",
                        retryPolicy = null,
                    ),
            )

        val response =
            api.getPublishedData(
                OpsPublishedDataRequest(
                    referenceType = OpsReferenceType.PUBLICATION,
                    inputs = listOf(OpsDocdbInput(number = "1000000", countryCode = "EP", kindCode = "A1")),
                ),
            )

        assertEquals(1, authCalls)
        assertEquals(HttpMethod.Get, publishedRequest.method)
        assertEquals("Bearer token-1", publishedRequest.headers[HttpHeaders.Authorization])
        assertEquals(EpoOpsMediaTypes.XML, publishedRequest.headers[HttpHeaders.Accept])
        assertEquals("Widget Press", response.exchangeDocumentSummaries().single().title)
        assertEquals("Improved pressing system.", response.exchangeDocumentSummaries().single().abstractText)
        assertEquals(
            "https://ops.epo.org/3.2/rest-services/published-data/images/EP/1000000/A1/fullimage",
            response.imageInquiryPaths().single(),
        )
        assertNotNull(response.xmlDocumentOrNull())
    }

    @Test
    fun `batch published-data request uses POST newline body`() = runTest {
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                when (request.url.encodedPath) {
                    "/3.2/rest-services/published-data/publication/epodoc/biblio" -> {
                        capturedRequest = request
                        respondXml("<ok />")
                    }

                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api = KtorEpoOpsApi(client, config = EpoOpsApi.Config(retryPolicy = null))
        val response =
            api.getPublishedData(
                OpsPublishedDataRequest(
                    referenceType = OpsReferenceType.PUBLICATION,
                    inputs = listOf(OpsEpodocInput("EP1000000"), OpsEpodocInput("EP1000001")),
                ),
            )

        assertEquals(HttpMethod.Post, capturedRequest.method)
        assertEquals("(EP1000000)\n(EP1000001)", capturedRequest.bodyText())
        assertEquals("<ok />", response.body)
    }

    @Test
    fun `search endpoints use the correct range header variants`() = runTest {
        val requests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                requests += request
                respondXml("<ok />")
            }

        val api = KtorEpoOpsApi(client, config = EpoOpsApi.Config(retryPolicy = null))
        api.searchPublishedData(
            OpsPublishedSearchRequest(
                query = "ti=solar",
                rangeBegin = 5,
                rangeEnd = 15,
                constituent = OpsPublishedSearchConstituent.BIBLIO,
                acceptMimeType = EpoOpsMediaTypes.JSON,
            ),
        )
        api.searchRegister(
            OpsRegisterSearchRequest(
                query = "pa=siemens",
                rangeBegin = 2,
                rangeEnd = 7,
                constituent = OpsRegisterConstituent.EVENTS,
            ),
        )

        val published = requests[0]
        assertEquals("/3.2/rest-services/published-data/search/biblio", published.url.encodedPath)
        assertEquals("5-15", published.headers["X-OPS-Range"])
        assertEquals(EpoOpsMediaTypes.JSON, published.headers[HttpHeaders.Accept])
        assertContains(published.bodyText(), "q=ti%3Dsolar")

        val register = requests[1]
        assertEquals("/3.2/rest-services/register/search/events", register.url.encodedPath)
        assertEquals("2-7", register.headers["Range"])
        assertContains(register.bodyText(), "q=pa%3Dsiemens")
    }

    @Test
    fun `retrieveImages strips inquiry prefixes and returns bytes`() = runTest {
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                respond(
                    content = byteArrayOf(1, 2, 3, 4),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, EpoOpsMediaTypes.TIFF),
                )
            }

        val api = KtorEpoOpsApi(client, config = EpoOpsApi.Config(retryPolicy = null))
        val response =
            api.retrieveImages(
                OpsImageRetrievalRequest(
                    documentPaths =
                        listOf(
                            "https://ops.epo.org/3.2/rest-services/published-data/images/EP/1000000/A1/fullimage",
                        ),
                    page = 3,
                ),
            )

        assertEquals("/3.2/rest-services/published-data/images", capturedRequest.url.encodedPath)
        assertEquals("3", capturedRequest.url.parameters["Range"])
        assertEquals("EP/1000000/A1/fullimage", capturedRequest.bodyText())
        assertEquals(4, response.body.size)
    }

    @Test
    fun `invalid access token triggers a single refresh and retry`() = runTest {
        var authCalls = 0
        val requestTokens = mutableListOf<String?>()
        val client =
            testClient { request ->
                when (request.url.encodedPath) {
                    "/3.2/auth/accesstoken" -> {
                        authCalls += 1
                        val token =
                            if (authCalls == 1) {
                                "expired-token"
                            } else {
                                "fresh-token"
                            }
                        respondJson("""{"access_token":"$token","token_type":"Bearer","expires_in":3600}""")
                    }

                    "/3.2/rest-services/published-data/publication/epodoc/(EP1000000)/biblio" -> {
                        requestTokens += request.headers[HttpHeaders.Authorization]
                        if (requestTokens.size == 1) {
                            respondXml("<error><message>invalid_access_token</message></error>", status = HttpStatusCode.BadRequest)
                        } else {
                            respondXml("<ops:world-patent-data xmlns:ops=\"http://ops.epo.org\"><ok /></ops:world-patent-data>")
                        }
                    }

                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            }

        val api =
            KtorEpoOpsApi(
                client,
                config =
                    EpoOpsApi.Config(
                        consumerKey = "key",
                        consumerSecret = "secret",
                        retryPolicy = null,
                    ),
            )

        val response =
            api.getPublishedData(
                OpsPublishedDataRequest(
                    referenceType = OpsReferenceType.PUBLICATION,
                    inputs = listOf(OpsEpodocInput("EP1000000")),
                ),
            )

        assertEquals(2, authCalls)
        assertEquals(listOf<String?>("Bearer expired-token", "Bearer fresh-token"), requestTokens)
        assertContains(response.body, "<ok")
    }

    @Test
    fun `trace captures quota failures`() = runTest {
        val traces = mutableListOf<EpoOpsApi.RequestTrace>()
        val client =
            testClient {
                respondXml(
                    "<error><message>quota</message></error>",
                    status = HttpStatusCode.Forbidden,
                    headers =
                        headersOf(
                            "X-Rejection-Reason" to listOf("IndividualQuotaPerHour"),
                            "X-Throttling-Control" to listOf("search=green"),
                            HttpHeaders.ContentType to listOf(EpoOpsMediaTypes.XML),
                        ),
                )
            }

        val api =
            KtorEpoOpsApi(
                client,
                config =
                    EpoOpsApi.Config(
                        retryPolicy = null,
                        onRequestTrace = { traces += it },
                    ),
            )

        val error =
            assertFailsWith<EpoOpsApiError.QuotaExceeded> {
                api.searchPublishedData(OpsPublishedSearchRequest(query = "pa=ibm"))
            }

        assertEquals("IndividualQuotaPerHour", error.rejectionReason)
        assertEquals(1, traces.size)
        assertTrue(traces.single().error is EpoOpsApiError.QuotaExceeded)
        assertEquals(403, traces.single().status)
    }

    @Test
    fun `invalid number conversion fails fast`() = runTest {
        val api = KtorEpoOpsApi(testClient { error("network should not be used") }, config = EpoOpsApi.Config(retryPolicy = null))

        val error =
            assertFailsWith<IllegalArgumentException> {
                api.convertNumber(
                    OpsNumberServiceRequest(
                        referenceType = OpsReferenceType.APPLICATION,
                        inputs = listOf(OpsDocdbInput(number = "1000000", countryCode = "EP", kindCode = "A1")),
                        outputFormat = OpsInputFormat.EPODOC,
                    ),
                )
            }

        assertContains(error.message.orEmpty(), "cannot convert from docdb to epodoc")
    }
}

private fun testClient(
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): HttpClient =
    HttpClient(MockEngine { request -> handler(request) }) {
        install(HttpTimeout)
    }

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData =
    respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

private fun MockRequestHandleScope.respondXml(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
    headers: io.ktor.http.Headers = headersOf(HttpHeaders.ContentType, EpoOpsMediaTypes.XML),
): HttpResponseData =
    respond(
        content = body,
        status = status,
        headers = headers,
    )

private suspend fun HttpRequestData.bodyText(): String =
    when (val body = body) {
        is OutgoingContent.ByteArrayContent -> body.bytes().decodeToString()
        is OutgoingContent.WriteChannelContent -> {
            val channel = ByteChannel()
            body.writeTo(channel)
            channel.close()
            readAll(channel).decodeToString()
        }
        is OutgoingContent.ReadChannelContent -> readAll(body.readFrom()).decodeToString()
        else -> body.toString()
    }

private suspend fun readAll(channel: ByteReadChannel): ByteArray {
    val chunks = mutableListOf<ByteArray>()
    val buffer = ByteArray(1024)
    var total = 0
    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) continue
        chunks += buffer.copyOf(read)
        total += read
    }
    val out = ByteArray(total)
    var offset = 0
    chunks.forEach { chunk ->
        chunk.copyInto(out, destinationOffset = offset)
        offset += chunk.size
    }
    return out
}
