package id.wahyu.huaweishutter

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/** Helper murni Account ID (bisa diuji JVM). */
object AccountIdHelper {

    /**
     * Kandidat nama cookie sesi Huawei, dari yang paling dipercaya.
     * Kunci disimpan huruf kecil; `userId` dan `userid` sama-sama
     * terbaca sebagai `userid`.
     */
    private val COOKIE_NAME_SCORES = mapOf(
        "userid" to 100,
        "user_id" to 90,
        "huid" to 85,
        "uid" to 80,
        "accountid" to 70,
        "account_id" to 70,
        "hwaccountid" to 60,
        "huaweiaccountid" to 60
    )

    private data class Candidate(val nameScore: Int, val value: String)

    private fun candidatesFrom(cookies: String?): List<Candidate> {
        if (cookies.isNullOrBlank()) return emptyList()
        val candidates = mutableListOf<Candidate>()
        for (part in cookies.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim().lowercase()
            val score = COOKIE_NAME_SCORES[name] ?: continue
            val rawValue = part.substring(eq + 1).trim().trim('"')
            val value = runCatching {
                URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
            }.getOrDefault(rawValue).trim()
            // Account ID Huawei murni digit; 17 digit yang umum,
            // terima 15-20 digit agar variasi akun tetap tertangkap.
            if (value.length in 15..20 && value.all { it.isDigit() }) {
                candidates.add(Candidate(score, value))
            }
        }
        return candidates
    }

    private fun best(candidates: List<Candidate>): String? = candidates
        .sortedWith(
            compareByDescending<Candidate> { it.nameScore }
                .thenByDescending { if (it.value.length == 17) 1 else 0 }
                .thenBy { abs(it.value.length - 17) }
        )
        .firstOrNull()?.value

    /** Ambil Account ID terbaik dari satu string cookie; null bila tidak ada. */
    fun extractFromCookies(cookies: String?): String? =
        best(candidatesFrom(cookies))

    /**
     * Ambil Account ID terbaik dari cookie beberapa host sekaligus,
     * supaya kandidat dari host lain tidak mengalahkan `userId`
     * hanya karena urutan host yang dibaca.
     */
    fun extractFromCookieHeaders(headers: Iterable<String?>): String? =
        best(headers.flatMap { candidatesFrom(it) })

    /**
     * Nama cookie saja (tanpa nilai) untuk diagnostik aman yang
     * boleh ditampilkan/dilaporkan pengguna.
     */
    fun cookieNames(headers: Iterable<String?>): List<String> {
        val names = LinkedHashSet<String>()
        for (header in headers) {
            if (header.isNullOrBlank()) continue
            for (part in header.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                if (name.isNotEmpty() &&
                    name.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
                ) {
                    names.add(name)
                }
            }
        }
        return names.toList()
    }

    /** Mask untuk tampilan: 5 awal + ••• + 2 akhir. */
    fun mask(accountId: String): String = when {
        accountId.isEmpty() -> ""
        accountId.length <= 7 -> "•••"
        else -> accountId.take(5) + "•••" + accountId.takeLast(2)
    }
}
