package app.hledgerapp.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Where an S3-compatible bucket is and how to sign in to it. R2's region is "auto". */
data class S3Endpoint(
    /** https://<account>.r2.cloudflarestorage.com, https://s3.<region>.amazonaws.com, a MinIO server... */
    val endpoint: String,
    val bucket: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    val region: String = "auto",
)

data class ObjectInfo(val key: String, val lastModified: Instant, val size: Long)

sealed interface GetResult {
    data class Found(val body: ByteArray, val etag: String?) : GetResult
    data object NotModified : GetResult
    data object NotFound : GetResult
}

sealed interface PutResult {
    data class Ok(val etag: String?) : PutResult
    /** A create-only write found the key already there (412). */
    data object Exists : PutResult
}

/** An answer from the storage we don't expect: a wrong key (403), a missing bucket, a server error. */
class S3Exception(val status: Int, val code: String?, message: String) : IOException("$status ${code ?: ""} $message".trim())

/** The few object operations S3 sync needs. Keys are full keys inside the bucket. */
interface ObjectStore {
    fun get(key: String, ifNoneMatch: String? = null): GetResult
    /** The object's ETag, or null when it isn't there. */
    fun head(key: String): String?
    /** [createOnly] sends `If-None-Match: *`: the write only happens when nothing is at [key] yet. */
    fun put(key: String, body: ByteArray, contentType: String, createOnly: Boolean = false): PutResult
    fun delete(key: String)
    fun list(prefix: String): List<ObjectInfo>
}

/** AWS Signature Version 4 for S3, header style. */
object SigV4 {
    private val dateTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    fun amzDate(at: Instant): String = dateTime.format(at)

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** S3's URI encoding: everything but A-Z a-z 0-9 - _ . ~ is %XX; '/' too unless [keepSlash]. */
    fun encode(s: String, keepSlash: Boolean): String {
        val out = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~' || (keepSlash && ch == '/')) out.append(ch)
            else out.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
        return out.toString()
    }

    /**
     * The Authorization header. [path] is already encoded (as it goes on the wire); [headers] are every header to
     * sign, lower-case names, host and x-amz-date and x-amz-content-sha256 among them.
     */
    fun authorization(
        method: String, path: String, query: List<Pair<String, String>>, headers: Map<String, String>,
        payloadSha256: String, accessKeyId: String, secret: String, region: String, amzDate: String,
    ): String {
        val names = headers.keys.map { it.lowercase() }.sorted()
        val lower = headers.mapKeys { it.key.lowercase() }
        val canonicalHeaders = names.joinToString("") { "$it:${lower.getValue(it).trim().replace(Regex("\\s+"), " ")}\n" }
        val signed = names.joinToString(";")
        val canonicalQuery = query.map { encode(it.first, false) to encode(it.second, false) }.sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }
        val canonical = listOf(method, path, canonicalQuery, canonicalHeaders, signed, payloadSha256).joinToString("\n")
        val day = amzDate.substring(0, 8)
        val scope = "$day/$region/s3/aws4_request"
        val toSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" + sha256Hex(canonical.toByteArray(Charsets.UTF_8))
        var key = hmac(("AWS4$secret").toByteArray(Charsets.UTF_8), day)
        key = hmac(key, region)
        key = hmac(key, "s3")
        key = hmac(key, "aws4_request")
        val signature = hex(hmac(key, toSign))
        return "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope,SignedHeaders=$signed,Signature=$signature"
    }

    private fun hmac(key: ByteArray, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data.toByteArray(Charsets.UTF_8)) }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}

/**
 * [ObjectStore] over HTTPS with path-style addresses (`endpoint/bucket/key`), which R2, MinIO and AWS all accept.
 * Plain HttpURLConnection, so it works the same on the phone and in the JVM tests.
 */
class HttpObjectStore(
    private val ep: S3Endpoint,
    private val clock: () -> Instant = Instant::now,
    private val timeoutMs: Int = 20_000,
) : ObjectStore {
    private val base = URI(ep.endpoint.trim().trimEnd('/'))
    private val host = base.host + (if (base.port == -1) "" else ":${base.port}")
    private val basePath = base.rawPath.orEmpty().trimEnd('/')

    private class Response(val status: Int, val body: ByteArray, val headers: Map<String, String>)

    private fun call(
        method: String, key: String?, query: List<Pair<String, String>> = emptyList(),
        body: ByteArray? = null, extra: Map<String, String> = emptyMap(),
    ): Response {
        val path = basePath + "/" + SigV4.encode(ep.bucket, false) + (if (key != null) "/" + SigV4.encode(key, true) else "")
        val payloadHash = if (body == null) SigV4.EMPTY_SHA256 else SigV4.sha256Hex(body)
        val date = SigV4.amzDate(clock())
        val signedHeaders = linkedMapOf("host" to host, "x-amz-content-sha256" to payloadHash, "x-amz-date" to date)
        extra.forEach { (k, v) -> signedHeaders[k.lowercase()] = v }
        val auth = SigV4.authorization(method, path, query, signedHeaders, payloadHash, ep.accessKeyId, ep.secretAccessKey, ep.region, date)
        val qs = if (query.isEmpty()) "" else "?" + query.joinToString("&") { SigV4.encode(it.first, false) + "=" + SigV4.encode(it.second, false) }
        val url = URI(base.scheme + "://" + host + path + qs).toURL()
        val c = url.openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.useCaches = false
            signedHeaders.forEach { (k, v) -> if (k != "host") c.setRequestProperty(k, v) }
            c.setRequestProperty("Authorization", auth)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else runCatching { c.inputStream }.getOrNull()
            val bytes = if (method == "HEAD") ByteArray(0) else stream?.use { it.readBytes() } ?: ByteArray(0)
            val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() }
            return Response(status, bytes, headers)
        } finally {
            c.disconnect()
        }
    }

    private fun fail(r: Response): Nothing {
        val text = String(r.body, Charsets.UTF_8)
        val code = Regex("<Code>([^<]*)</Code>").find(text)?.groupValues?.get(1)
        val msg = Regex("<Message>([^<]*)</Message>").find(text)?.groupValues?.get(1) ?: text.take(200)
        throw S3Exception(r.status, code, msg)
    }

    override fun get(key: String, ifNoneMatch: String?): GetResult {
        val r = call("GET", key, extra = if (ifNoneMatch != null) mapOf("if-none-match" to ifNoneMatch) else emptyMap())
        return when (r.status) {
            200 -> GetResult.Found(r.body, r.headers["etag"])
            304 -> GetResult.NotModified
            404 -> GetResult.NotFound
            else -> fail(r)
        }
    }

    override fun head(key: String): String? {
        val r = call("HEAD", key)
        return when (r.status) {
            200 -> r.headers["etag"] ?: ""
            404 -> null
            else -> throw S3Exception(r.status, null, "HEAD $key")
        }
    }

    override fun put(key: String, body: ByteArray, contentType: String, createOnly: Boolean): PutResult {
        val extra = linkedMapOf("content-type" to contentType)
        if (createOnly) extra["if-none-match"] = "*"
        val r = call("PUT", key, body = body, extra = extra)
        return when (r.status) {
            200, 201, 204 -> PutResult.Ok(r.headers["etag"])
            412 -> PutResult.Exists
            else -> fail(r)
        }
    }

    override fun delete(key: String) {
        val r = call("DELETE", key)
        if (r.status !in setOf(200, 204, 404)) fail(r)
    }

    override fun list(prefix: String): List<ObjectInfo> {
        val out = mutableListOf<ObjectInfo>()
        var token: String? = null
        do {
            val q = mutableListOf("list-type" to "2", "prefix" to prefix)
            if (token != null) q += "continuation-token" to token
            val r = call("GET", null, q)
            if (r.status != 200) fail(r)
            val xml = String(r.body, Charsets.UTF_8)
            Regex("<Contents>(.*?)</Contents>", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { m ->
                val part = m.groupValues[1]
                fun tag(t: String) = Regex("<$t>([^<]*)</$t>").find(part)?.groupValues?.get(1)
                val k = tag("Key")?.let(::unescapeXml) ?: return@forEach
                out += ObjectInfo(k, tag("LastModified")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.EPOCH, tag("Size")?.toLongOrNull() ?: 0)
            }
            val truncated = Regex("<IsTruncated>true</IsTruncated>").containsMatchIn(xml)
            token = if (truncated) Regex("<NextContinuationToken>([^<]*)</NextContinuationToken>").find(xml)?.groupValues?.get(1)?.let(::unescapeXml) else null
        } while (token != null)
        return out
    }

    private fun unescapeXml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

}
