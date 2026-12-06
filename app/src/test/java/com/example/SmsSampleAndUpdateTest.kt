package com.example

import com.example.core.parser.SmsParserEngine
import com.example.core.parser.SmsSampleRule
import com.example.update.GitHubUpdateManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsSampleAndUpdateTest {

    private val categories = listOf(100, 250, 500, 1000)

    @Test
    fun truncatedJaibSms_matchesSampleWithDifferentAmountAndBalance() = runBlocking {
        val rules = listOf(
            SmsSampleRule(
                id = "1",
                sampleText = "اضيف 250ر.ي تحويل مشترك رص:7016ر.ي من نسيم علي عبدالله محسن المحدني-7",
                linkedPhone = "771112233"
            ),
            SmsSampleRule(
                id = "2",
                sampleText = "اضيف 100ر.ي تحويل مشترك رص:876ر.ي من ماجد مهدي مجاهد محمد الجعوري-772",
                linkedPhone = "772223344"
            )
        )

        val incoming1 = "اضيف 100ر.ي تحويل مشترك رص:8500ر.ي من نسيم علي عبدالله محسن المحدني-7"
        val res1 = SmsParserEngine.parse(incoming1, 1000L, categories, rules)
        assertTrue(res1.isValid)
        assertTrue(res1.matchedBySample)
        assertEquals("771112233", res1.phoneNumber)
        assertEquals(100, res1.amount)

        val incoming2 = "اضيف 250ر.ي تحويل مشترك رص:1126ر.ي من ماجد مهدي مجاهد محمد الجعوري-7"
        val res2 = SmsParserEngine.parse(incoming2, 2000L, categories, rules)
        assertTrue(res2.isValid)
        assertTrue(res2.matchedBySample)
        assertEquals("772223344", res2.phoneNumber)
        assertEquals(250, res2.amount)
    }

    @Test
    fun truncatedJaibSms_rejectsWhenAmountNotInCategories() = runBlocking {
        val rules = listOf(
            SmsSampleRule(
                id = "1",
                sampleText = "اضيف 250ر.ي تحويل مشترك رص:7016ر.ي من نسيم علي عبدالله محسن المحدني-7",
                linkedPhone = "771112233"
            )
        )

        val incoming = "اضيف 150ر.ي تحويل مشترك رص:8500ر.ي من نسيم علي عبدالله محسن المحدني-7"
        val res = SmsParserEngine.parse(incoming, 1000L, categories, rules)
        assertFalse(res.isValid)
        assertEquals("771112233", res.phoneNumber)
        assertNull(res.amount)
    }

    @Test
    fun normalSmsWithFullPhone_usesOwnPhoneAndIgnoresSampleRules() = runBlocking {
        val rules = listOf(
            SmsSampleRule(
                id = "1",
                sampleText = "اضيف 250ر.ي تحويل مشترك رص:7016ر.ي من نسيم علي عبدالله محسن المحدني-7",
                linkedPhone = "771112233"
            )
        )

        val normal = "اضيف 100ر.ي تحويل مشترك رص:6766ر.ي من ايمن الجعوري 772893389"
        val res = SmsParserEngine.parse(normal, 1000L, categories, rules)
        assertTrue(res.isValid)
        assertFalse(res.matchedBySample)
        assertEquals("772893389", res.phoneNumber)
        assertEquals(100, res.amount)
    }

    @Test
    fun githubVersionComparison_handlesSemanticVersions() {
        assertTrue(GitHubUpdateManager.isNewerVersion("3.4", "3.3"))
        assertTrue(GitHubUpdateManager.isNewerVersion("v3.10", "3.3"))
        assertTrue(GitHubUpdateManager.isNewerVersion("v3.3.1", "3.3"))
        assertFalse(GitHubUpdateManager.isNewerVersion("v3.3", "3.3"))
        assertFalse(GitHubUpdateManager.isNewerVersion("3.2.9", "3.3"))
    }
}
