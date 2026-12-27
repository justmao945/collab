package app.collab.data

import app.collab.db.TodoDao
import app.collab.db.TodoEntity
import java.util.UUID
import kotlinx.coroutines.flow.Flow

/** Single global persistent to-do list shared by Director tools and the Tasks screen. */
class TodoStore(
    private val dao: TodoDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun observeAll(): Flow<List<TodoEntity>> = dao.observeAll()

    suspend fun list(): List<TodoEntity> = dao.getAll()

    suspend fun get(id: String): TodoEntity? = dao.getById(id)

    suspend fun add(text: String): TodoEntity = add(text, UUID.randomUUID().toString())

    /** Adds with a stable caller-owned id; a replay returns the existing item unchanged. */
    suspend fun add(text: String, id: String): TodoEntity {
        require(id.isNotBlank()) { "To-do id is required" }
        dao.getById(id)?.let { return it }
        val clean = validateText(text)
        val now = clock()
        val todo = TodoEntity(
            id = id,
            text = clean,
            done = false,
            createdAt = now,
            updatedAt = now,
        )
        dao.upsert(todo)
        return todo
    }

    suspend fun update(id: String, text: String? = null, done: Boolean? = null): TodoEntity? {
        val existing = dao.getById(id) ?: return null
        val updated = existing.copy(
            text = if (text != null) validateText(text) else existing.text,
            done = done ?: existing.done,
            updatedAt = clock(),
        )
        dao.upsert(updated)
        return updated
    }

    suspend fun delete(id: String): Boolean = dao.deleteById(id) > 0

    private fun validateText(text: String): String {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "To-do text is required" }
        require(clean.length <= MAX_TEXT_LENGTH) { "To-do text is too long" }
        return clean
    }

    companion object {
        const val MAX_TEXT_LENGTH = 2000
    }
}
