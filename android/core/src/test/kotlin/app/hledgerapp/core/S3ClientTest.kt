package app.hledgerapp.core

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.time.Instant

class S3ClientTest {
    // The examples in AWS's "Signature Version 4: header-based auth" page for S3.
    private val key = "AKIAIOSFODNN7EXAMPLE"
    private val secret = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"

    @Test fun signsAwsGetObjectExample() {
        val auth = SigV4.authorization(
            "GET", "/test.txt", emptyList(),
            mapOf("host" to "examplebucket.s3.amazonaws.com", "range" to "bytes=0-9", "x-amz-content-sha256" to SigV4.EMPTY_SHA256, "x-amz-date" to "20130524T000000Z"),
            SigV4.EMPTY_SHA256, key, secret, "us-east-1", "20130524T000000Z",
        )
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,SignedHeaders=host;range;x-amz-content-sha256;x-amz-date," +
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            auth,
        )
    }

    @Test fun signsAwsListObjectsExample() {
        val auth = SigV4.authorization(
            "GET", "/", listOf("max-keys" to "2", "prefix" to "J"),
            mapOf("host" to "examplebucket.s3.amazonaws.com", "x-amz-content-sha256" to SigV4.EMPTY_SHA256, "x-amz-date" to "20130524T000000Z"),
            SigV4.EMPTY_SHA256, key, secret, "us-east-1", "20130524T000000Z",
        )
        assertTrue(auth, auth.endsWith("Signature=34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7"))
    }

    @Test fun encodesKeysTheS3Way() {
        assertEquals("ledger/versions/000001.json", SigV4.encode("ledger/versions/000001.json", true))
        assertEquals("a%20b%2Bc%2Fd~", SigV4.encode("a b+c/d~", false))
    }

    @Test fun talksToAServerPathStyleWithCreateOnlyWrites() {
        val objects = mutableMapOf<String, ByteArray>()
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.rawPath
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            seen += ex.requestMethod + " " + path + " " + (ex.requestHeaders.getFirst("If-None-Match") ?: "-") + " " + auth.substringBefore(",")
            val k = path.removePrefix("/my-bucket/")
            when {
                !auth.startsWith("AWS4-HMAC-SHA256 Credential=AKID/") -> { ex.sendResponseHeaders(403, -1) }
                ex.requestMethod == "PUT" && ex.requestHeaders.getFirst("If-None-Match") == "*" && objects.containsKey(k) -> ex.sendResponseHeaders(412, -1)
                ex.requestMethod == "PUT" -> { objects[k] = ex.requestBody.readBytes(); ex.responseHeaders.add("ETag", "\"e1\""); ex.sendResponseHeaders(200, -1) }
                ex.requestMethod == "GET" && ex.requestURI.rawQuery?.contains("list-type=2") == true -> {
                    val body = ("<ListBucketResult><IsTruncated>false</IsTruncated>" + objects.keys.joinToString("") {
                        "<Contents><Key>$it</Key><LastModified>2026-12-28T07:00:00.000Z</LastModified><Size>${objects.getValue(it).size}</Size></Contents>"
                    } + "</ListBucketResult>").toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
                }
                ex.requestMethod == "GET" -> objects[k]?.let { b -> ex.responseHeaders.add("ETag", "\"e1\""); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
                    ?: run { val b = "<Error><Code>NoSuchKey</Code></Error>".toByteArray(); ex.sendResponseHeaders(404, b.size.toLong()); ex.responseBody.use { it.write(b) } }
                ex.requestMethod == "HEAD" -> { if (objects.containsKey(k)) ex.responseHeaders.add("ETag", "\"e1\""); ex.sendResponseHeaders(if (objects.containsKey(k)) 200 else 404, -1) }
                ex.requestMethod == "DELETE" -> { objects.remove(k); ex.sendResponseHeaders(204, -1) }
                else -> ex.sendResponseHeaders(400, -1)
            }
            ex.close()
        }
        server.start()
        try {
            val s = HttpObjectStore(S3Endpoint("http://127.0.0.1:${server.address.port}", "my-bucket", "AKID", "secret"), clock = { Instant.parse("2026-12-28T07:00:00Z") })
            assertEquals(GetResult.NotFound, s.get("ledger/head.json"))
            assertTrue(s.put("ledger/versions/000001.json", "{}".toByteArray(), "application/json", createOnly = true) is PutResult.Ok)
            assertEquals(PutResult.Exists, s.put("ledger/versions/000001.json", "{}".toByteArray(), "application/json", createOnly = true))
            assertEquals("\"e1\"", s.head("ledger/versions/000001.json"))
            assertEquals(null, s.head("ledger/versions/000002.json"))
            assertEquals(listOf("ledger/versions/000001.json"), s.list("ledger/").map { it.key })
            s.delete("ledger/versions/000001.json")
            assertTrue(seen.any { it.startsWith("PUT /my-bucket/ledger/versions/000001.json * AWS4-HMAC-SHA256 Credential=AKID/20261228/auto/s3/aws4_request") })

            val bad = HttpObjectStore(S3Endpoint("http://127.0.0.1:${server.address.port}", "my-bucket", "WRONG", "secret"))
            val e = runCatching { bad.get("x") }.exceptionOrNull()
            assertTrue(e is S3Exception && e.status == 403)
        } finally {
            server.stop(0)
        }
    }
}
