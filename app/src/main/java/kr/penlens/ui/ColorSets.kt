package kr.penlens.ui

import android.content.Context
import kr.penlens.R

internal object ColorSets {
    class Set(val id: Int, val colors: IntArray, val namesRes: Int)

    val all: List<Set> = listOf(
        Set(1, longArrayOf(0xFFFF3636, 0xFFFFCB30, 0xFFF7EB00, 0xFF2FEBD2, 0xFF3396FF, 0xFF1447FF, 0xFF9933FF, 0xFF252525).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_1),
        Set(2, longArrayOf(0xFFE91E63, 0xFFFF7043, 0xFFFFC107, 0xFFCDDC39, 0xFF00BCD4, 0xFF2B61FB, 0xFF795548, 0xFF9D9D9D).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_2),
        Set(21, longArrayOf(0xFFFBE156, 0xFFF05268, 0xFF6CDD8F, 0xFF7289FF, 0xFFDADADA, 0xFF676767, 0xFFFFC000, 0xFF37D366).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_21),
        Set(4, longArrayOf(0xFFEF806C, 0xFFD94D3C, 0xFF123644, 0xFF3F8881, 0xFF6088B1, 0xFF50479A, 0xFFA56133, 0xFFCEB8A1).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_4),
        Set(3, longArrayOf(0xFFFF5E32, 0xFFFF9002, 0xFFFECA93, 0xFFB3B242, 0xFF545691, 0xFF5A7C7D, 0xFF73BAC0, 0xFF68B231).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_3),
        Set(5, longArrayOf(0xFF6CA9E8, 0xFF92B0E2, 0xFFB0D29F, 0xFFBA9500, 0xFFEB7461, 0xFF743AA2, 0xFFC767A6, 0xFFC27F65).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_5),
        Set(6, longArrayOf(0xFFE9E9E9, 0xFFD9D9D9, 0xFFBFBFBF, 0xFFA6A6A6, 0xFF919191, 0xFF6A6A6A, 0xFF4E4E4E, 0xFF040400).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_6),
        Set(7, longArrayOf(0xFFF9DAAE, 0xFFFFBFA6, 0xFFFE9A9C, 0xFFFF85AC, 0xFF687AB3, 0xFF8781AD, 0xFFAE8EBD, 0xFFD488B7).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_7),
        Set(8, longArrayOf(0xFF91E2C2, 0xFF04878F, 0xFFBCB5E9, 0xFF6F55B8, 0xFF5CDEE6, 0xFF699BD8, 0xFF00377A, 0xFF071F3C).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_8),
        Set(9, longArrayOf(0xFFB3C871, 0xFF9AD2C9, 0xFFF1C27D, 0xFFEF8862, 0xFF5C69AE, 0xFF8B7BC9, 0xFFC27DC3, 0xFFD2634E).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_9),
        Set(10, longArrayOf(0xFF439AF6, 0xFFA3F178, 0xFF7A5DE9, 0xFFD7559B, 0xFF2E1EEF, 0xFF7DFAA7, 0xFFEFFD6D, 0xFFE86536).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_10),
        Set(11, longArrayOf(0xFFE54D62, 0xFFFF8F00, 0xFF24BCEB, 0xFF786AE4, 0xFFFFDA28, 0xFF8FD82F, 0xFF01BC8E, 0xFFEB5CD9).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_11),
        Set(12, longArrayOf(0xFFFF0C84, 0xFFFF2400, 0xFF0DFB05, 0xFF0D0DFF, 0xFFFF00FF, 0xFFFFFF00, 0xFF21FFFA, 0xFFA82AFF).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_12),
        Set(13, longArrayOf(0xFFFFD8E2, 0xFFFFF1CD, 0xFFC0EDFF, 0xFFDDDFFE, 0xFFFFFAC3, 0xFFEBF4C6, 0xFFBDEFE3, 0xFFF9DBFC).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_13),
        Set(14, longArrayOf(0xFFFF7B8B, 0xFFFF95AE, 0xFFD6EA74, 0xFFAFEAB9, 0xFFFFB3A3, 0xFFFFEB62, 0xFFBAE4E3, 0xFFC1D2EF).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_14),
        Set(15, longArrayOf(0xFFFB95D3, 0xFFFFBBE2, 0xFF9D97EF, 0xFFA68FC4, 0xFFDB9BF1, 0xFFDBD5F9, 0xFF78ACE8, 0xFFEEEEB0).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_15),
        Set(100, longArrayOf(0xFF202431, 0xFF364D9B, 0xFFC43B3B, 0xFF2E7D5B, 0xFFB8821E, 0xFF6B529E, 0xFF4A748A, 0xFF8A5A44).map { it.toInt() }.toIntArray(),
            R.array.pen_colors_100),
    )

    val DEFAULT = listOf(1, 2, 21, 4)

    fun byId(id: Int) = all.firstOrNull { it.id == id }

    fun nameOf(context: Context, color: Int): String? {
        all.forEach { s -> s.colors.forEachIndexed { i, c -> if (c == color) return context.resources.getStringArray(s.namesRes)[i] } }
        return null
    }
}
