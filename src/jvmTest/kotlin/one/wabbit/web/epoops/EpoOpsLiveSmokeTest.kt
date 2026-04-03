package one.wabbit.web.epoops

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class EpoOpsLiveSmokeTest {
    @Test
    fun liveBibliographicAndFamilyEndpointsReturnUsefulData() {
        runBlocking {
            val live = loadLiveEpoOpsConfigOrNull() ?: return@runBlocking
            val traces = mutableListOf<EpoOpsApi.RequestTrace>()
            val client =
                HttpClient(CIO) {
                    install(HttpTimeout)
                }

            try {
                val api =
                    KtorEpoOpsApi(
                        client,
                        config =
                            EpoOpsApi.Config(
                                consumerKey = live.consumerKey,
                                consumerSecret = live.consumerSecret,
                                onRequestTrace = { traces += it },
                            ),
                    )

                val biblio =
                    api.getPublishedData(
                        OpsPublishedDataRequest(
                            referenceType = OpsReferenceType.PUBLICATION,
                            inputs = listOf(live.publication),
                            endpoint = OpsPublishedEndpoint.BIBLIO,
                        ),
                    )
                assertTrue(biblio.exchangeDocumentSummaries().isNotEmpty(), "expected bibliographic exchange-document data")

                val family =
                    api.getFamily(
                        OpsFamilyRequest(
                            referenceType = OpsReferenceType.PUBLICATION,
                            inputs = listOf(live.publication),
                            constituents = listOf(OpsFamilyConstituent.BIBLIO),
                        ),
                    )
                assertTrue(family.body.isNotBlank(), "expected family response body")
            } catch (t: Throwable) {
                saveFailureArtifacts(traces, "${t::class.simpleName}: ${t.message}")
                throw t
            } finally {
                client.close()
            }
        }
    }

    private fun saveFailureArtifacts(
        traces: List<EpoOpsApi.RequestTrace>,
        message: String,
    ) {
        val directory = Paths.get("build/epo-ops-live-failures")
        Files.createDirectories(directory)

        val stem = Instant.now().toString().replace(':', '-')
        val metaPath = directory.resolve("${stem}_meta.txt")
        Files.writeString(
            metaPath,
            buildString {
                appendLine("message=$message")
                traces.forEachIndexed { index, trace ->
                    appendLine("[trace ${index + 1}]")
                    appendLine("endpoint=${trace.endpoint}")
                    appendLine("url=${trace.url}")
                    appendLine("status=${trace.status?.toString().orEmpty()}")
                    appendLine("duration=${trace.duration?.toString().orEmpty()}")
                    appendLine("error=${trace.error?.toString().orEmpty()}")
                    val bodyPath = "${stem}_trace_${index + 1}.txt"
                    appendLine("body=$bodyPath")
                    Files.writeString(directory.resolve(bodyPath), trace.responseBody.orEmpty())
                }
            },
        )
    }
}
