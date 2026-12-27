package app.collab

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class TaskProviderStringsTest {
    private fun stringsFile(directory: String): File {
        val candidates = listOf(
            File("src/main/res/$directory/task_provider_metrics_strings.xml"),
            File("app/src/main/res/$directory/task_provider_metrics_strings.xml"),
            File("../app/src/main/res/$directory/task_provider_metrics_strings.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $directory/task_provider_metrics_strings.xml")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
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

    @Test
    fun taskProviderMetricStringsMatchEnglishAndChineseKeysAndPlaceholders() {
        val english = parseStrings(stringsFile("values"))
        val chinese = parseStrings(stringsFile("values-zh-rCN"))
        assertTrue("Metric strings should not be empty", english.isNotEmpty())
        assertEquals(english.keys, chinese.keys)
        val placeholder = Regex("""%(?:\d+\$)?[a-zA-Z]""")
        for ((key, englishValue) in english) {
            val chineseValue = chinese.getValue(key)
            assertTrue("Blank English string: $key", englishValue.isNotBlank())
            assertTrue("Blank Chinese string: $key", chineseValue.isNotBlank())
            assertEquals(
                "Format arguments differ for $key",
                placeholder.findAll(englishValue).map { it.value }.toList(),
                placeholder.findAll(chineseValue).map { it.value }.toList(),
            )
        }
    }
}
