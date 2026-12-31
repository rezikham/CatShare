package moe.reimu.catshare.utils

import java.util.Random

object DeviceUtils {
    private val alphabet =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray()

    fun deviceNameById(id: Byte): String? {
        return when (id) {
            in 10..19 -> {
                if (id.toInt() == 11) {
                    "realme"
                } else {
                    "OPPO"
                }
            }

            in 20..29 -> {
                "vivo"
            }

            in 30..39 -> {
                "Xiaomi"
            }

            in 41..45 -> {
                "OnePlus"
            }

            in 50..59 -> {
                "Meizu"
            }

            in 70..75 -> {
                "Samsung"
            }

            in 100..109 -> {
                "Lenovo"
            }

            else -> null
        }
    }

    /** Selectable manufacturer identities advertised to other 互传联盟 devices. */
    val manufacturerOptions: List<Pair<Int, String>> = listOf(
        0 to "CatShare (default)",
        30 to "Xiaomi",
        10 to "OPPO",
        11 to "realme",
        20 to "vivo",
        41 to "OnePlus",
        50 to "Meizu",
        70 to "Samsung",
        100 to "Lenovo",
    )

    fun manufacturerName(id: Int): String =
        manufacturerOptions.firstOrNull { it.first == id }?.second ?: manufacturerOptions.first().second

    fun getRandomChars(len: Int): String {
        val sb = StringBuilder()
        val rand = Random()
        repeat(len) {
            sb.append(alphabet[rand.nextInt(alphabet.size)])
        }
        return sb.toString()
    }
}