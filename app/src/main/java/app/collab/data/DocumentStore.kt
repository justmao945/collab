package app.collab.data

import app.collab.db.DocumentDao
import app.collab.db.DocumentEntity
import app.collab.db.DocumentSummary
import app.collab.db.DocumentVersionEntity
import app.collab.db.TransactionRunner
import java.util.UUID
import kotlinx.coroutines.flow.Flow

class DocumentConflictException(val currentVersion: Int) : Exception("Document version conflict")
class DocumentNotFoundException(id: String) : Exception("Document not found: $id")

/**
 * Encrypted app-owned document storage shared by the Director document tools and the native UI.
 * Every successful write stores a full version snapshot. Updates require the caller's expected
 * version and never silently overwrite a newer revision.
 */
class DocumentStore(
    private val dao: DocumentDao,
    private val transactions: TransactionRunner,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun observeSummaries(): Flow<List<DocumentSummary>> = dao.observeSummaries()

    fun observeAll(): Flow<List<DocumentEntity>> = dao.observeAll()

    suspend fun list(): List<DocumentSummary> = dao.getSummaries()

    suspend fun getAll(): List<DocumentEntity> = dao.getAll()

    suspend fun get(id: String): DocumentEntity? = dao.getById(id)

    suspend fun versions(id: String): List<DocumentVersionEntity> = dao.getVersions(id)

    suspend fun create(title: String, content: String): DocumentEntity {
        val cleanTitle = validateTitle(title)
        validateContent(content)
        val now = clock()
        val doc = DocumentEntity(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            content = content,
            version = 1,
            createdAt = now,
            updatedAt = now,
        )
        transactions.run {
            dao.insert(doc)
            dao.insertVersion(doc.toVersion(now))
        }
        return doc
    }

    suspend fun update(
        id: String,
        title: String,
        content: String,
        expectedVersion: Int,
    ): DocumentEntity {
        val cleanTitle = validateTitle(title)
        validateContent(content)
        val now = clock()
        return transactions.run {
            val existing = dao.getById(id) ?: throw DocumentNotFoundException(id)
            if (existing.version != expectedVersion) {
                throw DocumentConflictException(existing.version)
            }
            val nextVersion = existing.version + 1
            val updated = dao.updateIfVersion(
                id = id,
                title = cleanTitle,
                content = content,
                newVersion = nextVersion,
                expectedVersion = expectedVersion,
                updatedAt = now,
            )
            if (updated != 1) {
                val current = dao.getById(id)?.version ?: existing.version
                throw DocumentConflictException(current)
            }
            val saved = existing.copy(
                title = cleanTitle,
                content = content,
                version = nextVersion,
                updatedAt = now,
            )
            dao.insertVersion(saved.toVersion(now))
            saved
        }
    }

    suspend fun delete(id: String): Boolean {
        return transactions.run {
            val existing = dao.getById(id) ?: return@run false
            dao.deleteById(id)
            dao.deleteVersions(existing.id)
            true
        }
    }

    private fun DocumentEntity.toVersion(now: Long) = DocumentVersionEntity(
        documentId = id,
        version = version,
        title = title,
        content = content,
        createdAt = now,
    )

    private fun validateTitle(title: String): String {
        val clean = title.trim()
        require(clean.isNotEmpty()) { "Document title is required" }
        require(clean.length <= MAX_TITLE_LENGTH) { "Document title is too long" }
        return clean
    }

    private fun validateContent(content: String) {
        require(content.length <= MAX_CONTENT_LENGTH) { "Document content is too large" }
    }

    companion object {
        const val MAX_TITLE_LENGTH = 500
        const val MAX_CONTENT_LENGTH = 200_000
        const val READ_DEFAULT_LIMIT = 8_000
        const val READ_MAX_LIMIT = 16_000
    }
}
