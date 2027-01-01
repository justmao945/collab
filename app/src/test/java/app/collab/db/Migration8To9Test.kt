package app.collab.db

import androidx.sqlite.db.SupportSQLiteDatabase
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class Migration8To9Test {
    @Test
    fun migrationOnlyAddsNullableReplyMetricsColumn() {
        val statements = mutableListOf<String>()
        val handler = InvocationHandler { _, method, args ->
            if (method.name == "execSQL" && args != null) {
                statements += args[0] as String
                Unit
            } else {
                throw AssertionError("Unexpected database call: ${method.name}")
            }
        }
        val database = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
            handler,
        ) as SupportSQLiteDatabase

        MIGRATION_8_9.migrate(database)

        assertEquals(8, MIGRATION_8_9.startVersion)
        assertEquals(9, MIGRATION_8_9.endVersion)
        assertEquals(
            listOf("ALTER TABLE timeline_messages ADD COLUMN replyMetrics TEXT"),
            statements,
        )
    }
}
