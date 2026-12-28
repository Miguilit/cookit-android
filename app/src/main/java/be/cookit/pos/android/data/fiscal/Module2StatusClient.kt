package be.cookit.pos.android.data.fiscal

import android.content.Context
import be.cookit.pos.android.R
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class Module2StatusResult(
    val endpoint: String = "",
    val connected: Boolean = false,
    val statusAvailable: Boolean = false,
    val httpStatus: Int? = null,
    val fdmId: String? = null,
    val fdmSwVersion: String? = null,
    val fdmDateTime: String? = null,
    val bufferCapacityUsed: Double? = null,
    val initialized: Boolean? = null,
    val informations: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val latencyMs: Long? = null,
    val schemaVariant: String? = null,
    val message: String? = null,
    val q110Messages: Map<String, Q110MessageGroup> = emptyMap()
) {
    fun normalized(): FiscalProviderStatus = FiscalProviderStatus(
        provider = FiscalFdmSettings.PROVIDER_MODULE2,
        transportConnected = connected,
        statusAvailable = statusAvailable,
        fdmId = fdmId,
        firmwareVersion = fdmSwVersion,
        fdmDateTime = fdmDateTime,
        bufferCapacityUsed = bufferCapacityUsed,
        initialized = initialized,
        informations = informations,
        warnings = warnings,
        errors = errors,
        httpStatus = httpStatus,
        latencyMs = latencyMs,
        schemaVariant = schemaVariant,
        message = message,
        q110Messages = q110Messages
    )
}



private data class Module2HttpResponse(
    val status: Int,
    val body: String,
    val latencyMs: Long
)

private data class Module2StatusQueryCandidate(
    val variant: String,
    val query: String
)

/**
 * A15.0B Module2 read-only status client.
 *
 * GKS 2.0 defines a standard status query. Historic public specification revisions contained a
 * fmdSwVersion typo while current revisions use fdmSwVersion. We probe both forms and normalize the
 * response so the rest of Cookit never depends on a manufacturer/schema spelling detail.
 */
class Module2StatusClient(private val context: Context) {
    /**
     * Cloud-prepared fiscal mutation transport.
     *
     * The canonical GraphQL body was built and hashed by Cookit Cloud.
     * It is written byte-for-byte to the Module2 HTTPS connection.
     * Android may validate the mutation name and response node, but MUST NOT
     * rebuild the body with JSONObject or add operationName.
     *
     * The historical method name is intentionally retained to avoid changing
     * the proven fiscal runner path during CERT-D1.1.
     */
    suspend fun executePreparedSignSale(
        settings: FiscalFdmSettings,
        bearerToken: String,
        requestCanonicalJson: String
    ): JSONObject = withContext(Dispatchers.IO) {
        require(settings.isModule2) { "Module2 provider is not selected" }
        require(settings.useTls) { "Module2 requires HTTPS/mTLS" }
        require(settings.configured) { "Module2 endpoint is not configured" }

        val token = bearerToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "Module2 Bearer token is not configured" }
        require(requestCanonicalJson.isNotBlank()) {
            "Prepared Module2 GraphQL request is empty"
        }

        /*
         * Parse only as a local sanity check. The parsed object is NEVER used
         * to rebuild the HTTP body.
         */
        val request = try {
            JSONObject(requestCanonicalJson)
        } catch (error: Throwable) {
            throw FiscalAgentIntegrityException(
                "Prepared Module2 GraphQL request is malformed"
            )
        }

        val query = request.optString("query")

        if (query.isBlank()) {
            throw FiscalAgentIntegrityException(
                "Prepared Module2 GraphQL query is missing"
            )
        }

        val supportedPreparedOperations = listOf(
            "signSale",
            "signOrder",
            "signCostCenterChange",
            "signPreBill",
            "signMoneyInOut",
            "signDrawerOpen",
            "signCopy",
            "signWorkIn",
            "signWorkOut",
            "signReportTurnoverX",
            "signReportTurnoverZ",
            "signReportUserX",
            "signReportUserZ"
        )

        val preparedOperation =
            supportedPreparedOperations.singleOrNull { operation ->
                Regex(
                    "(?m)^\\s*${Regex.escape(operation)}\\s*\\("
                ).containsMatchIn(query)
            }
                ?: throw FiscalAgentIntegrityException(
                    "Unsupported or ambiguous prepared Module2 fiscal operation"
                )

        val endpoint = settings.endpoint
            ?: error("Module2 endpoint unavailable")

        val response = postCanonical(
            endpoint = endpoint,
            bearerToken = token,
            sslContext = createModule2SslContext(),
            canonicalBody = requestCanonicalJson
        )

        if (response.status !in 200..299) {
            throw FdmGraphqlException(
                message = "Module2 GraphQL HTTP ${response.status}",
                responseBody = response.body,
                httpStatus = response.status
            )
        }

        val envelope = try {
            if (response.body.isBlank()) JSONObject()
            else JSONObject(response.body)
        } catch (error: Throwable) {
            throw FdmGraphqlException(
                message = "Module2 returned malformed JSON",
                responseBody = response.body,
                httpStatus = response.status
            )
        }

        val graphqlErrors = envelope.graphqlErrors()
        if (graphqlErrors.isNotEmpty()) {
            throw FdmGraphqlException(
                message = graphqlErrors.first(),
                responseBody = response.body,
                httpStatus = response.status
            )
        }

        if (
            envelope
                .optJSONObject("data")
                ?.optJSONObject(preparedOperation) == null
        ) {
            throw FdmGraphqlException(
                message =
                    "Module2 response does not contain data.$preparedOperation",
                responseBody = response.body,
                httpStatus = response.status
            )
        }

        envelope
    }

    suspend fun status(
        settings: FiscalFdmSettings,
        bearerToken: String
    ): Module2StatusResult = withContext(Dispatchers.IO) {
        require(settings.isModule2) { "Module2 provider is not selected" }
        require(settings.useTls) { "Module2 requires HTTPS/mTLS" }
        require(settings.configured) { "Module2 endpoint is not configured" }
        val token = bearerToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "Module2 Bearer token is not configured" }

        val endpoint = settings.endpoint ?: error("Module2 endpoint unavailable")
        var totalLatency = 0L
        val failures = mutableListOf<String>()

        try {
            val sslContext = createModule2SslContext()
            for (candidate in statusCandidates()) {
                val response = post(
                    endpoint = endpoint,
                    bearerToken = token,
                    sslContext = sslContext,
                    operationName = if (candidate.variant == "Q110_MULTI_LANGUAGE") Module2Q110Contract.operationName else "CookitModule2Status",
                    query = candidate.query
                )
                totalLatency += response.latencyMs

                if (response.status !in 200..299) {
                    return@withContext Module2StatusResult(
                        endpoint = endpoint,
                        connected = false,
                        statusAvailable = false,
                        httpStatus = response.status,
                        latencyMs = totalLatency,
                        message = "Module2 HTTP ${response.status}"
                    )
                }

                val envelope = runCatching { JSONObject(response.body) }.getOrNull()
                val payload = envelope?.optJSONObject("data")?.optJSONObject("status")
                if (payload != null) {
                    val multilingual = if (candidate.variant == "Q110_MULTI_LANGUAGE") {
                        val messages = envelope?.let(Module2Q110Contract::parse)
                        if (messages == null) {
                            failures += "Q110_MULTI_LANGUAGE: incomplete multilingual response"
                            continue
                        }
                        messages
                    } else emptyMap()
                    val device = payload.optJSONObject("device")
                    return@withContext Module2StatusResult(
                        endpoint = endpoint,
                        connected = true,
                        statusAvailable = true,
                        httpStatus = response.status,
                        fdmId = device?.optNonBlank("fdmId"),
                        fdmSwVersion = device?.optNonBlank("fdmSwVersion"),
                        fdmDateTime = device?.optNonBlank("fdmDateTime"),
                        bufferCapacityUsed = device?.optNullableDouble("bufferCapacityUsed"),
                        initialized = payload.optNullableBoolean("initialized"),
                        informations = payload.messageList("informations"),
                        warnings = payload.messageList("warnings"),
                        errors = payload.messageList("errors"),
                        latencyMs = totalLatency,
                        schemaVariant = candidate.variant,
                        message = "Module2 status OK (${candidate.variant})",
                        q110Messages = multilingual
                    )
                }

                failures += "${candidate.variant}: ${envelope?.firstGraphqlError() ?: "data.status missing"}"
            }

            // Transport-only fallback. This deliberately performs no fiscal mutation.
            val handshake = post(
                endpoint = endpoint,
                bearerToken = token,
                sslContext = sslContext,
                operationName = "CookitModule2Handshake",
                query = "query CookitModule2Handshake { __typename }"
            )
            totalLatency += handshake.latencyMs
            val handshakeEnvelope = runCatching { JSONObject(handshake.body) }.getOrNull()
            val handshakeOkay = handshake.status in 200..299 &&
                handshakeEnvelope?.optJSONObject("data")?.optString("__typename")?.isNotBlank() == true

            Module2StatusResult(
                endpoint = endpoint,
                connected = handshakeOkay,
                statusAvailable = false,
                httpStatus = handshake.status,
                latencyMs = totalLatency,
                schemaVariant = "TRANSPORT_ONLY",
                message = if (handshakeOkay) {
                    "Module2 transport OK; status schema unresolved (${failures.joinToString(" | ")})"
                } else {
                    handshakeEnvelope?.firstGraphqlError()
                        ?: "Module2 GraphQL handshake failed (${failures.joinToString(" | ")})"
                }
            )
        } catch (error: Throwable) {
            Module2StatusResult(
                endpoint = endpoint,
                connected = false,
                statusAvailable = false,
                latencyMs = totalLatency.takeIf { it > 0 },
                message = error.message ?: error::class.java.simpleName
            )
        }
    }

    /** Qualification only: two fixed read-only requests, no mutation and no credential export. */
    suspend fun exportStatusEvidence(
        settings: FiscalFdmSettings,
        bearerToken: String
    ): java.io.File = withContext(Dispatchers.IO) {
        require(settings.isModule2 && settings.useTls && settings.configured) { "Module2 not configured" }
        val token = bearerToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "Module2 token not configured" }
        val endpoint = settings.endpoint ?: error("Module2 endpoint unavailable")
        val sslContext = createModule2SslContext()
        val captures = Module2StatusEvidenceContract.queries.map { query ->
            val requestBody = query.body()
            val response = postCanonical(endpoint, token, sslContext, requestBody)
            require(!response.body.contains(token)) { "Status export blocked: credential echoed in response" }
            Module2StatusEvidenceContract.Evidence(
                query.caseId, requestBody, response.body, response.status,
                response.latencyMs, System.currentTimeMillis()
            ).also { Module2StatusEvidenceContract.validate(it) }
        }
        val dir = java.io.File(context.cacheDir, "fiscal-diagnostics").apply { mkdirs() }
        val target = java.io.File(dir, "cookit-Q100-Q110-${System.currentTimeMillis()}.zip")
        try {
            Module2StatusEvidenceContract.writeZip(target, captures, be.cookit.pos.android.BuildConfig.VERSION_NAME)
            target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    private fun statusCandidates(): List<Module2StatusQueryCandidate> = listOf(
        // First perform official BasicSet 1.8 Q110; compatibility fallbacks below remain ordinary status only.
        Module2StatusQueryCandidate(
            variant = "Q110_MULTI_LANGUAGE",
            query = Module2Q110Contract.query
        ),
        // Older Module2 firmware: status without arguments.
        Module2StatusQueryCandidate(
            variant = "MODULE2_MANUAL",
            query = """
                query CookitModule2Status {
                  status {
                    device {
                      fdmId
                      fdmSwVersion
                      fdmDateTime
                      bufferCapacityUsed
                    }
                    initialized
                    informations { message }
                    warnings { message }
                    errors { message }
                  }
                }
            """.trimIndent()
        ),
        // Keep a language-qualified form for GKS schema revisions that expose the argument.
        Module2StatusQueryCandidate(
            variant = "GKS_2_LANGUAGE_EN",
            query = """
                query CookitModule2Status {
                  status(language: EN) {
                    device {
                      fdmId
                      fdmSwVersion
                      fdmDateTime
                      bufferCapacityUsed
                    }
                    initialized
                    informations { message }
                    warnings { message }
                    errors { message }
                  }
                }
            """.trimIndent()
        ),
        // Historic public revisions contained fmdSwVersion; alias it to our normalized name.
        Module2StatusQueryCandidate(
            variant = "GKS_2_LEGACY_FMD_SW",
            query = """
                query CookitModule2Status {
                  status {
                    device {
                      fdmId
                      fdmSwVersion: fmdSwVersion
                      fdmDateTime
                      bufferCapacityUsed
                    }
                    initialized
                    informations { message }
                    warnings { message }
                    errors { message }
                  }
                }
            """.trimIndent()
        ),
        Module2StatusQueryCandidate(
            variant = "GKS_2_MINIMAL",
            query = """
                query CookitModule2Status {
                  status {
                    device {
                      fdmId
                      fdmDateTime
                      bufferCapacityUsed
                    }
                    initialized
                    informations { message }
                    warnings { message }
                    errors { message }
                  }
                }
            """.trimIndent()
        )
    )

    /**
     * Writes the frozen Cookit Cloud GraphQL request exactly as received.
     * This is intentionally separate from post(), which reconstructs a JSON
     * envelope for legacy/manual Module2 operations.
     */
    private fun postCanonical(
        endpoint: String,
        bearerToken: String,
        sslContext: SSLContext,
        canonicalBody: String
    ): Module2HttpResponse {
        val started = System.nanoTime()
        var connection: HttpsURLConnection? = null

        try {
            val conn = (
                URI.create(endpoint).toURL().openConnection()
                    as HttpsURLConnection
            ).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                sslSocketFactory = sslContext.socketFactory
                hostnameVerifier = module2HostnameVerifier(endpoint)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty(
                    "User-Agent",
                    "CookitPOS-Android-Module2-A15.0F8.2"
                )
            }

            connection = conn

            conn.outputStream
                .bufferedWriter(StandardCharsets.UTF_8)
                .use { writer ->
                    writer.write(canonicalBody)
                }

            val status = conn.responseCode
            val stream =
                if (status in 200..299) conn.inputStream
                else conn.errorStream

            val text = stream?.let {
                BufferedReader(
                    InputStreamReader(it, StandardCharsets.UTF_8)
                ).use { reader ->
                    reader.readText()
                }
            }.orEmpty()

            return Module2HttpResponse(
                status = status,
                body = text,
                latencyMs = (
                    System.nanoTime() - started
                ) / 1_000_000L
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun post(
        endpoint: String,
        bearerToken: String,
        sslContext: SSLContext,
        operationName: String,
        query: String,
        variables: JSONObject = JSONObject()
    ): Module2HttpResponse {
        val started = System.nanoTime()
        var connection: HttpsURLConnection? = null
        try {
            val conn = (URI.create(endpoint).toURL().openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                sslSocketFactory = sslContext.socketFactory
                hostnameVerifier = module2HostnameVerifier(endpoint)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty("User-Agent", "CookitPOS-Android-Module2-A15.0C")
            }
            connection = conn

            val body = JSONObject()
                .put("operationName", operationName)
                .put("query", query)
                .put("variables", variables)

            conn.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer -> writer.write(body.toString()) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { reader -> reader.readText() }
            }.orEmpty()

            return Module2HttpResponse(
                status = status,
                body = text,
                latencyMs = (System.nanoTime() - started) / 1_000_000L
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Module2's distributed server identity certificate currently uses a generic CN ("Server")
     * without a DNS/IP Subject Alternative Name. Android's default HTTPS verifier therefore
     * rejects fdm.module2.be (and would also reject a physical FDM reached by LAN IP) even after
     * the certificate chain has been successfully validated against the Module2 CA.
     *
     * Keep certificate-chain validation strict via createModule2SslContext(), but scope the
     * hostname exception to the exact host configured in the selected Module2 endpoint. This is
     * deliberately NOT a global trust-all verifier. If Module2 later serves a hostname-valid
     * certificate, the platform verifier wins first and this compatibility path is not used.
     */
    private fun module2HostnameVerifier(endpoint: String): HostnameVerifier {
        val configuredHost = runCatching { URI.create(endpoint).host }.getOrNull()
        val platformVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        return HostnameVerifier { hostname, session ->
            platformVerifier.verify(hostname, session) ||
                (configuredHost != null && hostname.equals(configuredHost, ignoreCase = true))
        }
    }

    private fun JSONObject.firstGraphqlError(): String? {
        val errors = optJSONArray("errors") ?: return null
        if (errors.length() == 0) return null
        return errors.optJSONObject(0)?.optString("message")?.takeIf { it.isNotBlank() }
            ?: errors.optString(0).takeIf { it.isNotBlank() }
    }

    private fun JSONObject.graphqlErrors(): List<String> {
        val array = optJSONArray("errors") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index)
                val message = item?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: array.optString(index).takeIf { it.isNotBlank() }
                if (message != null) add(message)
            }
        }
    }

    private fun JSONObject.vatCalcList(): List<String> {
        val array = optJSONArray("vatCalc") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val label = item.optString("label").ifBlank { "?" }
                val rate = item.optDouble("rate", Double.NaN)
                val total = item.optDouble("totalAmount", Double.NaN)
                val vat = item.optDouble("vatAmount", Double.NaN)
                add(
                    buildString {
                        append(label)
                        if (rate.isFinite()) append(" ${rate}%")
                        if (total.isFinite()) append(" total=${total}")
                        if (vat.isFinite()) append(" vat=${vat}")
                    }
                )
            }
        }
    }

    private fun JSONObject.stringList(name: String): List<String> {
        val array = optJSONArray(name) ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    private fun JSONObject.optNonBlank(name: String): String? =
        optString(name).takeIf { has(name) && !isNull(name) && it.isNotBlank() }

    private fun JSONObject.optNullableInt(name: String): Int? {
        if (!has(name) || isNull(name)) return null
        return runCatching { getInt(name) }.getOrNull()
    }

    private fun JSONObject.optNullableDouble(name: String): Double? {
        if (!has(name) || isNull(name)) return null
        return runCatching { getDouble(name) }.getOrNull()?.takeIf { it.isFinite() }
    }

    private fun JSONObject.optNullableBoolean(name: String): Boolean? {
        if (!has(name) || isNull(name)) return null
        return runCatching { getBoolean(name) }.getOrNull()
    }

    private fun JSONObject.messageList(name: String): List<String> {
        val array: JSONArray = optJSONArray(name) ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                item.optString("message").takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    private fun createModule2SslContext(): SSLContext {
        // Module2 distributes the client identity with an empty-password PKCS#12 bundle.
        // Android providers are inconsistent when decrypting empty-password PKCS#12 files
        // (some devices throw IllegalArgumentException: password empty).  Load the same
        // published client certificate + unencrypted PKCS#8 key directly instead.
        val certificateFactory = CertificateFactory.getInstance("X.509")
        val clientCertificate = context.resources.openRawResource(R.raw.module2_client_cert).use { stream ->
            certificateFactory.generateCertificate(stream)
        }
        val caCertificate = context.resources.openRawResource(R.raw.module2_ca).use { stream ->
            certificateFactory.generateCertificate(stream)
        }
        val privateKey = context.resources.openRawResource(R.raw.module2_client_key).use { stream ->
            val pem = stream.bufferedReader(StandardCharsets.US_ASCII).use { it.readText() }
            val base64 = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s"), "")
            val encoded = Base64.decode(base64, Base64.DEFAULT)
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(encoded))
        }

        // The password below protects only this in-memory KeyStore entry. It is not a
        // Module2 credential and is never transmitted or persisted.
        val inMemoryKeyPassword = "cookit-module2-mtls".toCharArray()
        val clientStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry(
                "module2-client",
                privateKey,
                inMemoryKeyPassword,
                arrayOf(clientCertificate, caCertificate)
            )
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(clientStore, inMemoryKeyPassword)
        }.keyManagers

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("module2-root-ca", caCertificate)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }.trustManagers

        return SSLContext.getInstance("TLS").apply { init(keyManagers, trustManagers, SecureRandom()) }
    }
}
