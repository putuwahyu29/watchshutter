package id.wahyu.huaweishutter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountIdHelperTest {

    @Test
    fun extractUserIdFromCookies() {
        assertEquals(
            "12345678901234567",
            AccountIdHelper.extractFromCookies(
                "session=abc; userId=12345678901234567; other=1"
            )
        )
    }

    @Test
    fun extractCandidateCookieNames() {
        val id = "12345678901234567"
        for (name in listOf(
            "userId", "userid", "user_id", "huid", "uid",
            "accountId", "account_id", "hwAccountId", "huaweiAccountId"
        )) {
            assertEquals(id, AccountIdHelper.extractFromCookies("$name=$id"))
        }
    }

    @Test
    fun extractPrefersUserIdAnd17Digits() {
        // Nama userId menang atas uid walau uid tepat 17 digit.
        assertEquals(
            "1234567890123456",
            AccountIdHelper.extractFromCookies(
                "uid=99999999999999999; userId=1234567890123456"
            )
        )
        // Di antara nama yang sama, 17 digit diutamakan.
        assertEquals(
            "12345678901234567",
            AccountIdHelper.extractFromCookies(
                "userId=1234567890123456; userid=12345678901234567"
            )
        )
        // Prioritas nama berlaku lintas host, bukan urutan host.
        assertEquals(
            "12345678901234567",
            AccountIdHelper.extractFromCookieHeaders(
                listOf(
                    "uid=99999999999999999",
                    null,
                    "huid=12345678901234567"
                )
            )
        )
    }

    @Test
    fun extractUrlDecodesAndAccepts15To20Digits() {
        assertEquals(
            "123456789012345",
            AccountIdHelper.extractFromCookies(
                "userId=%31%32%33%34%35%36%37%38%39%30%31%32%33%34%35"
            )
        )
        assertEquals(
            "1234567890123456789",
            AccountIdHelper.extractFromCookies("userId=1234567890123456789")
        )
        assertEquals(
            "12345678901234567890",
            AccountIdHelper.extractFromCookies("accountId=\"12345678901234567890\"")
        )
    }

    @Test
    fun extractReturnsNullWhenAbsentOrInvalid() {
        assertNull(AccountIdHelper.extractFromCookies(null))
        assertNull(AccountIdHelper.extractFromCookies(""))
        assertNull(AccountIdHelper.extractFromCookies("session=abc; user=12345678901234567"))
        assertNull(AccountIdHelper.extractFromCookies("userId=123456"))
        assertNull(AccountIdHelper.extractFromCookies("userId=12345678901234"))
        assertNull(AccountIdHelper.extractFromCookies("userId=123456789012345678901"))
        assertNull(AccountIdHelper.extractFromCookies("userId=1234567890123456a"))
        assertNull(AccountIdHelper.extractFromCookieHeaders(listOf(null, "")))
    }

    @Test
    fun cookieNamesContainNoValues() {
        assertEquals(
            listOf("session", "userId", "other"),
            AccountIdHelper.cookieNames(
                listOf(
                    "session=rahasia; userId=12345678901234567",
                    null,
                    "other=1; session=lagi"
                )
            )
        )
        assertEquals(emptyList<String>(), AccountIdHelper.cookieNames(listOf(null, "")))
    }

    @Test
    fun maskAccountId() {
        assertEquals("", AccountIdHelper.mask(""))
        assertEquals("•••", AccountIdHelper.mask("1234567"))
        assertEquals("12345•••67", AccountIdHelper.mask("12345678901234567"))
    }
}
