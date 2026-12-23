package app.hledgerapp.plugins.jago

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/** A transaction as the Worker's queue sends it. Amounts are whole Rupiah. */
@Serializable
data class JagoTxn(
    val id: String,
    val method: String,
    val direction: String,
    @SerialName("amount_idr") val amount: Long,
    @SerialName("occurred_at") val occurredAt: String,
    val name: String,
    @SerialName("counterparty_bank") val counterpartyBank: String? = null,
    val pocket: String? = null,
    /** The owner's own Jago pocket number, digits only, as the mail's From (or To, for money in) row showed it. */
    @SerialName("source_account") val sourceAccount: String? = null,
    @SerialName("is_internal") val isInternal: Boolean = false,
    @SerialName("fixed_account") val fixedAccount: String? = null,
    @SerialName("category_id") val categoryId: String? = null,
    @SerialName("categorized_by") val categorizedBy: String? = null,
    val note: String? = null,
    val status: String = "parsed",
    val version: Int = 1,
    @SerialName("written_at") val writtenAt: String? = null,
)

@Serializable
data class JagoCategory(
    val id: String,
    val name: String,
    @SerialName("hledger_account") val account: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    val archived: Boolean = false,
)

@Serializable
data class JagoQueue(val now: String, val items: List<JagoTxn>, val categories: List<JagoCategory>)

@Serializable
data class JagoPaired(val token: String, @SerialName("user_id") val userId: String, val role: String? = null)

@Serializable
data class JagoInvite(val code: String, @SerialName("expires_at") val expiresAt: String)

class JagoHttpError(val status: Int, message: String) : IOException(message)

/** The Worker's routes the plugin uses. An interface so tests can stand in for the network. */
interface JagoApi {
    suspend fun pair(code: String, deviceName: String): JagoPaired
    suspend fun unpair()
    suspend fun setPush(endpoint: String?)
    suspend fun queue(since: String?): JagoQueue
    suspend fun categorize(id: String, categoryId: String, version: Int)
    suspend fun written(id: String, skipped: Boolean)
    suspend fun invite(role: String): JagoInvite
}

/** Plain HttpURLConnection, so nothing beyond Android itself is needed. HTTPS only. */
class HttpJagoApi(baseUrl: String, private val token: String?) : JagoApi {
    private val base = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    init {
        require(base.startsWith("https://")) { "The Worker's address has to start with https://" }
    }

    private suspend fun call(method: String, path: String, body: String? = null, auth: Boolean = true): String = withContext(Dispatchers.IO) {
        val conn = URI(base + path).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("accept", "application/json")
            if (auth) token?.let { conn.setRequestProperty("authorization", "Bearer $it") }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("content-type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            if (code !in 200..299) {
                val detail = runCatching { json.parseToJsonElement(text).let { (it as? kotlinx.serialization.json.JsonObject)?.get("detail")?.toString()?.trim('"') } }.getOrNull()
                throw JagoHttpError(code, detail ?: "The Worker answered $code")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun str(s: String?) = if (s == null) "null" else kotlinx.serialization.json.JsonPrimitive(s).toString()

    override suspend fun pair(code: String, deviceName: String): JagoPaired =
        json.decodeFromString(JagoPaired.serializer(), call("POST", "/pair", """{"code":${str(code.trim())},"device_name":${str(deviceName.take(60))}}""", auth = false))

    override suspend fun unpair() { call("DELETE", "/devices/me") }

    override suspend fun setPush(endpoint: String?) { call("PUT", "/devices/me/push", """{"endpoint":${str(endpoint)}}""") }

    override suspend fun queue(since: String?): JagoQueue =
        json.decodeFromString(JagoQueue.serializer(), call("GET", "/queue" + (since?.let { "?since=" + URLEncoder.encode(it, "UTF-8") } ?: "")))

    override suspend fun categorize(id: String, categoryId: String, version: Int) {
        call("POST", "/transactions/${enc(id)}/categorize", """{"category_id":${str(categoryId)},"version":$version}""")
    }

    override suspend fun written(id: String, skipped: Boolean) {
        call("POST", "/transactions/${enc(id)}/written", """{"skipped":$skipped}""")
    }

    override suspend fun invite(role: String): JagoInvite =
        json.decodeFromString(JagoInvite.serializer(), call("POST", "/invites", """{"role":${str(role)}}"""))

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
