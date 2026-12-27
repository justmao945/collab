package app.collab

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LocalizationResourcesTest {
    @Test
    fun englishAndSimplifiedChineseDefineMatchingStringsAndFormatArgs() {
        val english = parseStrings(stringsFile("values"))
        val chinese = parseStrings(stringsFile("values-zh-rCN"))

        assertTrue("English resources should not be empty", english.isNotEmpty())
        assertEquals(english.keys, chinese.keys)

        val placeholder = Regex("""%(?:\d+\$)?[a-zA-Z]""")
        for ((key, englishValue) in english) {
            val chineseValue = chinese.getValue(key)
            assertTrue("Blank English string: $key", englishValue.isNotBlank())
            assertTrue("Blank Simplified Chinese string: $key", chineseValue.isNotBlank())
            assertEquals(
                "Format arguments differ for $key",
                placeholder.findAll(englishValue).map { it.value }.toList(),
                placeholder.findAll(chineseValue).map { it.value }.toList(),
            )
        }
    }

    @Test
    fun productCopyHasNoLegacyAgentNameDocumentEntryOrDirectorStopAction() {
        val strings = listOf(stringsFile("values"), stringsFile("values-zh-rCN"))
            .flatMap { parseStrings(it).entries }
        val removedKeys = setOf(
            "agent_reset_context_action",
            "agent_reset_confirm_title",
            "agent_reset_confirm_message",
            "agent_reset_confirm_action",
            "tasks_profiles_entry_title",
            "tasks_profiles_entry_summary",
        )
        for ((key, value) in strings) {
            assertFalse("Legacy English agent name in $key", value.contains("Super Agent"))
            assertFalse("Legacy Chinese agent name in $key", value.contains("超级智能体"))
            assertFalse("Generic working indicator remains in $key", key == "director_working")
            assertFalse("Document function entry remains in $key", key == "function_documents")
            assertFalse("Director stop action remains in $key", key == "composer_stop_description")
            assertFalse("Removed UI string remains in $key", key in removedKeys)
            assertFalse("Visible Director wording remains in $key", value.contains("Director"))
            assertFalse("Visible 总控 wording remains in $key", value.contains("总控"))
        }
    }

    private fun stringsFile(directory: String): File {
        val candidates = listOf(
            File("src/main/res/$directory/strings.xml"),
            File("app/src/main/res/$directory/strings.xml"),
            File("../app/src/main/res/$directory/strings.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $directory/strings.xml")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(file)
        val nodes = document.getElementsByTagName("string")
        val result = linkedMapOf<String, String>()
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as Element
            val name = element.getAttribute("name")
            assertTrue("String resource is missing a name in ${file.path}", name.isNotBlank())
            assertTrue("Duplicate string resource $name in ${file.path}", result.put(name, element.textContent) == null)
        }
        return result
    }
}
