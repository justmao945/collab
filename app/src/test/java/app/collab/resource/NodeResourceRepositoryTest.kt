package app.collab.resource

import app.collab.model.NodeConnection
import app.collab.model.NodeEndpoint
import app.collab.model.RESOURCE_CONTENT_CHUNK_BYTES
import app.collab.model.ResourceContent
import app.collab.model.ResourceItem
import app.collab.model.formatResourceBytes
import app.collab.model.webSubresourcePathFor
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NodeResourceRepositoryTest {
    private val conn = NodeConnection(
        nodeId = "node-1",
        nodeName = "n",
        deviceId = "d",
        token = "t",
        key = "k",
        endpoint = NodeEndpoint(NodeEndpoint.TYPE_LAN, "ws://127.0.0.1:7443"),
    )

    @Test
    fun multiChunkDownloadVerifiesHashAndServesSecondReadFromCache(): Unit = runBlocking {
        val payload = ByteArray(2 * RESOURCE_CONTENT_CHUNK_BYTES + 12345) { (it % 251).toByte() }
        val sha = shaHex(payload)
        val calls = AtomicInteger(0)
        val gateway = object : NodeGateway {
            override suspend fun pair(qr: app.collab.net.QrPayload, endpoint: NodeEndpoint, deviceName: String) = conn
            override suspend fun getNode(connection: NodeConnection) = throw UnsupportedOperationException()
            override suspend fun getProjects(connection: NodeConnection) = emptyList<app.collab.model.ProjectInfo>()
            override suspend fun getAgents(connection: NodeConnection) = emptyList<app.collab.model.NodeAgent>()
            override suspend fun getAgent(connection: NodeConnection, id: String) = throw UnsupportedOperationException()
            override suspend fun getProviders(connection: NodeConnection) = emptyList<app.collab.model.NodeProvider>()
            override suspend fun getWorkers(connection: NodeConnection, activeOnly: Boolean, after: String?, limit: Int) =
                app.collab.net.WorkerPage(emptyList(), "")
            override suspend fun getWorker(connection: NodeConnection, id: String) =
                app.collab.model.WorkerSummary(id = id)
            override suspend fun getWorkerResult(connection: NodeConnection, id: String) = throw UnsupportedOperationException()
            override suspend fun createWorker(connection: NodeConnection, request: app.collab.model.WorkerCreateRequest) =
                app.collab.model.WorkerSummary(id = "new")
            override suspend fun steerWorker(connection: NodeConnection, workerId: String, requestId: String, message: String) =
                app.collab.model.WorkerSummary(id = workerId)
            override suspend fun abortWorker(connection: NodeConnection, workerId: String, requestId: String) =
                app.collab.model.WorkerSummary(id = workerId)

            override suspend fun readResource(
                connection: NodeConnection,
                id: String,
                path: String?,
                offset: Long,
                length: Int,
            ): ResourceContent {
                calls.incrementAndGet()
                val end = minOf(payload.size.toLong(), offset + length).toInt()
                val slice = payload.copyOfRange(offset.toInt(), end)
                return ResourceContent(
                    id = id,
                    offset = offset,
                    nextOffset = end.toLong(),
                    eof = end >= payload.size,
                    totalSize = payload.size.toLong(),
                    sha256 = sha,
                    dataBase64 = Base64.getEncoder().encodeToString(slice),
                )
            }
        }
        val dir = Files.createTempDirectory("res-repo-test").toFile()
        dir.deleteOnExit()
        val repo = NodeResourceRepository(dir, directTransport(), gateway)
        val item = ResourceItem(id = "res_1", sizeBytes = payload.size.toLong(), sha256 = sha)

        val first = repo.localFile(item)
        assertTrue(first.isFile)
        assertEquals(payload.size.toLong(), first.length())
        assertTrue(payload.contentEquals(first.readBytes()))
        val callCountAfterFirst = calls.get()
        assertTrue(callCountAfterFirst >= 3)

        val second = repo.localFile(item)
        assertEquals(callCountAfterFirst, calls.get())
        assertEquals(first.absolutePath, second.absolutePath)
        assertEquals(payload.size.toLong(), repo.cacheSizeBytes())

        repo.clearCache()
        assertEquals(0L, repo.cacheSizeBytes())
        dir.deleteRecursively()
    }

    @Test
    fun hashMismatchAndTraversalIdsAreRejectedAndPartFilesCleanedUp(): Unit = runBlocking {
        val payload = "hello".toByteArray()
        val gateway = simpleGateway { _, offset, length ->
            val end = minOf(payload.size.toLong(), offset + length).toInt()
            ResourceContent(
                id = "bad1",
                offset = offset,
                nextOffset = end.toLong(),
                eof = end >= payload.size,
                totalSize = payload.size.toLong(),
                sha256 = "0".repeat(64),
                dataBase64 = Base64.getEncoder().encodeToString(payload.copyOfRange(offset.toInt(), end)),
            )
        }
        val dir = Files.createTempDirectory("res-repo-bad").toFile()
        val repo = NodeResourceRepository(dir, directTransport(), gateway)
        try {
            repo.localFile(ResourceItem(id = "bad1", sizeBytes = payload.size.toLong(), sha256 = "f".repeat(64)))
            fail("Expected checksum mismatch")
        } catch (expected: NodeException) {
            assertEquals("resource_hash_mismatch", expected.code)
        }
        assertEquals(0, repo.cacheDirectory().listFiles()?.size ?: 0)

        try {
            repo.localFile(ResourceItem(id = "../evil", sizeBytes = 1))
            fail("Expected invalid id rejection")
        } catch (expected: IllegalArgumentException) {
            assertFalse(File(dir, "evil").exists())
        }
        dir.deleteRecursively()
    }

    @Test
    fun lruTrimEvictsOldestBelowLimit() {
        val dir = Files.createTempDirectory("res-repo-lru").toFile()
        val repo = NodeResourceRepository(dir, directTransport(), simpleGateway { _, _, _ -> throw AssertionError() })
        val cache = repo.cacheDirectory()
        val oldest = File(cache, "oldest").apply { writeBytes(ByteArray(600)); setLastModified(1000L) }
        val middle = File(cache, "middle").apply { writeBytes(ByteArray(600)); setLastModified(2000L) }
        val newest = File(cache, "newest").apply { writeBytes(ByteArray(600)); setLastModified(3000L) }

        repo.trimCache(1300L)
        assertFalse(oldest.exists())
        assertTrue(middle.exists())
        assertTrue(newest.exists())
        assertEquals(1200L, repo.cacheSizeBytes())
        dir.deleteRecursively()
    }

    @Test
    fun subresourceUsesPathAndCachesBytesInMemory(): Unit = runBlocking {
        val css = "body { color: teal; }".toByteArray()
        val pathCalls = AtomicInteger(0)
        val gateway = object : NodeGateway by simpleGateway({ _, _, _ -> throw AssertionError() }) {
            override suspend fun readResource(
                connection: NodeConnection,
                id: String,
                path: String?,
                offset: Long,
                length: Int,
            ): ResourceContent {
                assertEquals("assets/style.css", path)
                pathCalls.incrementAndGet()
                return ResourceContent(
                    id = id,
                    mime = "text/css",
                    offset = 0,
                    nextOffset = css.size.toLong(),
                    eof = true,
                    totalSize = css.size.toLong(),
                    sha256 = shaHex(css),
                    dataBase64 = Base64.getEncoder().encodeToString(css),
                )
            }
        }
        val dir = Files.createTempDirectory("res-repo-sub").toFile()
        val repo = NodeResourceRepository(dir, directTransport(), gateway)
        val item = ResourceItem(id = "web_1", kind = "web", mime = "text/html")
        val first = repo.subresource(item, "/assets/style.css")
        val second = repo.subresource(item, "assets/style.css")
        assertEquals("text/css", first?.mime)
        assertTrue(css.contentEquals(first?.bytes))
        assertEquals(first, second)
        assertEquals(1, pathCalls.get())
        assertNull(repo.subresource(item, "/../config.json"))
        dir.deleteRecursively()
    }

    @Test
    fun pathAndByteFormattingHelpersHandleEdgeCases() {
        assertNull(webSubresourcePathFor("/../../config.json"))
        assertNull(webSubresourcePathFor(null))
        assertNull(webSubresourcePathFor("/a/../../b.css"))
        assertEquals("assets/a.js", webSubresourcePathFor("/assets/./a.js"))
        assertEquals("style.css", webSubresourcePathFor("/style.css?version=2#x"))
        assertEquals("512 B", formatResourceBytes(512))
        assertEquals("1.0 KB", formatResourceBytes(1024))
        assertEquals("1.5 MB", formatResourceBytes(1024 * 1024 + 512 * 1024))
    }

    private fun directTransport() = object : ResourceTransport {
        override suspend fun <T> onNode(
            nodeId: String,
            call: suspend (conn: app.collab.model.NodeConnection) -> T,
        ): T = call(conn)
    }

    private fun simpleGateway(block: (String?, Long, Int) -> ResourceContent): NodeGateway = object : NodeGateway {
        override suspend fun pair(qr: app.collab.net.QrPayload, endpoint: NodeEndpoint, deviceName: String) = conn
        override suspend fun getNode(connection: NodeConnection) = throw UnsupportedOperationException()
        override suspend fun getProjects(connection: NodeConnection) = emptyList<app.collab.model.ProjectInfo>()
        override suspend fun getAgents(connection: NodeConnection) = emptyList<app.collab.model.NodeAgent>()
        override suspend fun getAgent(connection: NodeConnection, id: String) = throw UnsupportedOperationException()
        override suspend fun getProviders(connection: NodeConnection) = emptyList<app.collab.model.NodeProvider>()
        override suspend fun getWorkers(connection: NodeConnection, activeOnly: Boolean, after: String?, limit: Int) =
            app.collab.net.WorkerPage(emptyList(), "")
        override suspend fun getWorker(connection: NodeConnection, id: String) = app.collab.model.WorkerSummary(id = id)
        override suspend fun getWorkerResult(connection: NodeConnection, id: String) = throw UnsupportedOperationException()
        override suspend fun createWorker(connection: NodeConnection, request: app.collab.model.WorkerCreateRequest) =
            app.collab.model.WorkerSummary(id = "new")
        override suspend fun steerWorker(connection: NodeConnection, workerId: String, requestId: String, message: String) =
            app.collab.model.WorkerSummary(id = workerId)
        override suspend fun abortWorker(connection: NodeConnection, workerId: String, requestId: String) =
            app.collab.model.WorkerSummary(id = workerId)

        override suspend fun readResource(
            connection: NodeConnection,
            id: String,
            path: String?,
            offset: Long,
            length: Int,
        ): ResourceContent = block(path, offset, length)
    }

    private fun shaHex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
