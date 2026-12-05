package ir.smsbridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsFiltersTest {
    private val mellat = """حساب7730020107
واریز10,000,000
مانده11,299,302
05/09/11-15:31"""

    private val melli = """بانك ملي ايران
انتقالي:700,000,000+
حساب:80002
مانده:782,960,194
0911-15:25"""

    private val tejarat = """*بانک تجارت*  
حساب: 0279048554395  
واریز: 5,000,000 ریال  
از طريق: شتاب  
مانده: 6,273,561 ریال  
1405/09/06  
20:52"""

    @Test
    fun recognizesProvidedBankTemplates() {
        assertTrue(SmsFilters.isCandidate(Bank.MELLAT, mellat))
        assertTrue(SmsFilters.isCandidate(Bank.MELLI, melli))
        assertTrue(SmsFilters.isCandidate(Bank.TEJARAT, tejarat))
    }

    @Test
    fun extractsAmountsForExistingWebhookParserCompatibility() {
        assertTrue(SmsFilters.extractDepositAmount(Bank.MELLAT, mellat) == 10_000_000L)
        assertTrue(SmsFilters.extractDepositAmount(Bank.MELLI, melli) == 700_000_000L)
        assertTrue(SmsFilters.extractDepositAmount(Bank.TEJARAT, tejarat) == 5_000_000L)
    }

    @Test
    fun refusesToExtractAmountFromRejectedMessages() {
        assertTrue(SmsFilters.extractDepositAmount(Bank.MELLAT, "برداشت 10,000,000") == null)
        assertTrue(SmsFilters.extractDepositAmount(Bank.MELLI, "بانک ملی\nبرداشت:700,000,000-") == null)
    }

    @Test
    fun rejectsMessagesWithoutFullBankDepositStructure() {
        assertFalse(SmsFilters.isCandidate(Bank.MELLAT, "واریز 10,000,000"))
        assertFalse(SmsFilters.isCandidate(Bank.MELLI, "بانك ملي ايران\nبرداشت:700,000,000\nحساب:80002\nمانده:782,960,194"))
        assertFalse(SmsFilters.isCandidate(Bank.TEJARAT, "واریز: 500000 ریال"))
        assertFalse(SmsFilters.isCandidate(Bank.TEJARAT, "بانک تجارت\nحساب: 12345\nمانده: 200000\nرمز پویا 123456"))
    }

    @Test
    fun rejectsOutgoingMelliTransfer() {
        val outgoing = """بانک ملی ایران
انتقالی:700,000,000-
حساب:80002
مانده:782,960,194"""
        assertFalse(SmsFilters.isCandidate(Bank.MELLI, outgoing))
    }

    @Test
    fun normalizesArabicBankLettersAndPersianDigits() {
        val text = """بانك ملي ايران
انتقالي:۷۰۰,۰۰۰,۰۰۰+
حساب:۸۰۰۰۲
مانده:۷۸۲,۹۶۰,۱۹۴"""
        assertTrue(SmsFilters.isCandidate(Bank.MELLI, text))
    }
}
