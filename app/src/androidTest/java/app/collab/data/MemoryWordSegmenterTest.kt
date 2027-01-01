package app.collab.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MemoryWordSegmenterTest {
    @Test
    fun productionSegmenterUsesAndroidIcuWordsForChineseAndEnglish() {
        val segmenter = WordSegmenters.default()
        val zh = segmenter.tokenize("账单页面金额格式化")
        assertTrue("ICU should segment Chinese words, got $zh", zh.contains("金额") && zh.contains("格式化"))
        val en = segmenter.tokenize("Billing amount")
        assertTrue("ICU should lowercase English words, got $en", en.containsAll(listOf("billing", "amount")))
    }
}
