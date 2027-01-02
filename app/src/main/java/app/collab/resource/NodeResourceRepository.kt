package app.collab.resource

import app.collab.model.DEFAULT_RESOURCE_CACHE_MB
import app.collab.model.RESOURCE_CONTENT_CHUNK_BYTES
import app.collab.model.ResourceItem
import app.collab.model.ResourcePage
import app.collab.model.webSubresourcePathFor
import app.collab.net.NodeException
import app.collab.net.NodeGateway
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface ResourceTransport {
    suspend fun <T> onNode(nodeId: String, call: suspend (conn: app.collab.model.NodeConnection) -> T): T
}

data class SubresourceData(val bytes: ByteArray, val mime: String) {
    override fun equals(other: Any?): Boolean = other is SubresourceData && bytes.contentEquals(other.bytes) && mime == other.mime
    override fun hashCode(): Int = 31 * bytes.contentHashCode() + mime.hashCode()
}

/**
 * Downloads indexed Node deliverables in bounded chunks into the app's private cache dir.
 * Cache files are keyed by the opaque Node resource ID, never enter Room, and are trimmed by LRU.
 */
class NodeResourceRepository(
    private val rootDir: File,
    private val transport: ResourceTransport,
    private val gateway: NodeGateway,
    private val maxCacheBytes: suspend () -> Long = { DEFAULT_RESOURCE_CACHE_MB * 1024L * 1024L },
) {
    private val downloadLocks = HashMap<String, Mutex>()
    private val locksGuard = Any()
    private val subLock = Any()
    private val subCache = object : LinkedHashMap<String, SubresourceData>(16, 0.75f, true) {}
    private var subBytes = 0L

    fun cacheDirectory(): File = File(rootDir, CACHE_SUBDIR).apply { mkdirs() }

    suspend fun list(
        nodeId: String,
        projectId: String? = null,
        workerId: String? = null,
        pageSize: Int = 200,
    ): List<ResourceItem> {
        val out = ArrayList<ResourceItem>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val page: ResourcePage = transport.onNode(nodeId) { conn ->
                gateway.listResources(
                    conn,
                    app.collab.model.ResourceListRequest(
                        projectId = projectId?.takeIf { it.isNotBlank() },
                        workerId = workerId?.takeIf { it.isNotBlank() },
                        cursor = cursor?.takeIf { it.isNotBlank() },
                        limit = pageSize,
                    ),
                )
            }
            out.addAll(page.resources.filter { isValidCacheKey(it.id) })
            pages++
            if (page.nextCursor.isBlank() || page.resources.isEmpty() || pages >= MAX_PAGES) break
            cursor = page.nextCursor
        }
        return out.sortedByDescending { it.modifiedAt }
    }

    suspend fun localFile(item: ResourceItem): File {
        require(isValidCacheKey(item.id)) { "Invalid resource id" }
        val dir = cacheDirectory()
        val target = File(dir, item.id)
        val lock = synchronized(locksGuard) { downloadLocks.getOrPut(item.id) { Mutex() } }
        lock.withLock {
            if (target.isFile && target.length() == item.sizeBytes) {
                target.setLastModified(System.currentTimeMillis())
                return target
            }
            target.delete()
            val part = File(dir, "${item.id}.part")
            part.delete()
            try {
                var offset = 0L
                var expectedSha = item.sha256
                BufferedOutputStream(FileOutputStream(part), 256 * 1024).use { output ->
                    while (true) {
                        val chunk = transport.onNode(item.nodeId) { conn ->
                            gateway.readResource(
                                conn,
                                item.id,
                                null,
                                offset,
                                RESOURCE_CONTENT_CHUNK_BYTES,
                            )
                        }
                        if (chunk.offset != offset) {
                            throw NodeException(0, "invalid_chunk", "Resource chunk offset mismatch.")
                        }
                        if (chunk.totalSize >= 0 && item.sizeBytes >= 0 && chunk.totalSize != item.sizeBytes) {
                            throw NodeException(409, "resource_changed", "Resource changed during download; refresh and retry.")
                        }
                        val bytes = decodeChunk(chunk.dataBase64)
                        if (bytes.isEmpty() && !chunk.eof) {
                            throw NodeException(0, "invalid_chunk", "Empty non-final resource chunk.")
                        }
                        if (bytes.size > RESOURCE_CONTENT_CHUNK_BYTES) {
                            throw NodeException(0, "invalid_chunk", "Resource chunk exceeds maximum size.")
                        }
                        output.write(bytes)
                        offset += bytes.size
                        if (chunk.sha256.isNotBlank()) expectedSha = chunk.sha256
                        if (chunk.eof || offset >= item.sizeBytes) break
                    }
                }
                if (part.length() != item.sizeBytes) {
                    throw NodeException(0, "incomplete_resource", "Downloaded size does not match metadata.")
                }
                val actualSha = sha256OfFile(part)
                if (expectedSha.isNotBlank() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw NodeException(0, "resource_hash_mismatch", "Resource checksum mismatch.")
                }
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                runCatching { trimCache(maxCacheBytes()) }
                return target
            } catch (t: Throwable) {
                part.delete()
                throw t
            }
        }
    }

    suspend fun subresource(item: ResourceItem, urlPath: String): SubresourceData? {
        val subPath = webSubresourcePathFor(urlPath) ?: return null
        val cacheKey = "${item.id}/$subPath"
        synchronized(subLock) { subCache[cacheKey] }?.let { return it }
        val data = ArrayList<Byte>()
        var offset = 0L
        var mime = "application/octet-stream"
        var expectedSha = ""
        var total = -1L
        while (true) {
            val chunk = transport.onNode(item.nodeId) { conn ->
                gateway.readResource(conn, item.id, subPath, offset, RESOURCE_CONTENT_CHUNK_BYTES)
            }
            if (chunk.offset != offset || (total >= 0 && total != chunk.totalSize)) return null
            total = chunk.totalSize
            val bytes = runCatching { decodeChunk(chunk.dataBase64) }.getOrNull() ?: return null
            if (bytes.size > RESOURCE_CONTENT_CHUNK_BYTES || (bytes.isEmpty() && !chunk.eof)) return null
            if (data.size.toLong() + bytes.size > MAX_SUBRESOURCE_BYTES) return null
            data.addAll(bytes.asList())
            offset += bytes.size
            if (chunk.mime.isNotBlank()) mime = chunk.mime
            if (chunk.sha256.isNotBlank()) expectedSha = chunk.sha256
            if (chunk.eof || offset >= total) break
        }
        if (data.size.toLong() != total) return null
        val resultBytes = data.toByteArray()
        if (expectedSha.isNotBlank() && !sha256Hex(resultBytes).equals(expectedSha, ignoreCase = true)) return null
        val result = SubresourceData(resultBytes, mime)
        synchronized(subLock) {
            subCache[cacheKey] = result
            subBytes += result.bytes.size
            while (subBytes > MAX_SUBRESOURCE_MEMORY_BYTES && subCache.size > 1) {
                val eldest = subCache.entries.firstOrNull() ?: break
                subBytes -= eldest.value.bytes.size
                subCache.remove(eldest.key)
            }
        }
        return result
    }

    fun cacheSizeBytes(): Long {
        val dir = cacheDirectory()
        if (!dir.isDirectory) return 0L
        return dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }.sumOf { it.length() }
    }

    fun trimCache(limitBytes: Long) {
        val dir = cacheDirectory()
        val files = dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }
            .sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= limitBytes) break
            val len = file.length()
            if (file.delete()) total -= len
        }
    }

    fun clearCache(): Long {
        val dir = cacheDirectory()
        val before = cacheSizeBytes()
        dir.listFiles().orEmpty().forEach { it.delete() }
        synchronized(subLock) {
            subCache.clear()
            subBytes = 0L
        }
        return before
    }

    companion object {
        const val CACHE_SUBDIR = "resources"
        const val MAX_SUBRESOURCE_BYTES = 32L * 1024L * 1024L
        const val MAX_SUBRESOURCE_MEMORY_BYTES = 48L * 1024L * 1024L
        private const val MAX_PAGES = 50
        private val KEY_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")

        fun isValidCacheKey(id: String): Boolean = KEY_REGEX.matches(id)

        private fun decodeChunk(base64: String): ByteArray =
            if (base64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(base64)

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun sha256OfFile(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
