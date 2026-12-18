package com.vdfk.unihook.data

import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/**
 * Sorts apps across the entire UI using two hidden groups:
 * 1) User apps first, system apps second (no visible group headers).
 * 2) Within each hidden group, alphabetical order with Chinese (Pinyin) and English interleaved.
 */
internal object AppSorter {
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

    // Standard GB2312 Level-1 Pinyin initial boundaries (monotonic in JDK Collator(Locale.CHINA);
    // used only as JVM fallback when Android ICU Transliterator is absent).
    private val PINYIN_INITIAL_ANCHORS: List<Pair<String, Char>> = listOf(
        "啊" to 'a',
        "芭" to 'b',
        "擦" to 'c',
        "搭" to 'd',
        "蛾" to 'e',
        "发" to 'f',
        "噶" to 'g',
        "哈" to 'h',
        "击" to 'j',
        "喀" to 'k',
        "垃" to 'l',
        "妈" to 'm',
        "拿" to 'n',
        "哦" to 'o',
        "啪" to 'p',
        "期" to 'q',
        "然" to 'r',
        "撒" to 's',
        "塌" to 't',
        "挖" to 'w',
        "昔" to 'x',
        "压" to 'y',
        "匝" to 'z',
    )

    private val defaultTransliterator: (String) -> String by lazy {
        val icu = runCatching {
            android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
        }.recoverCatching {
            android.icu.text.Transliterator.getInstance("Han-Latin; NFD; [:Nonspacing Mark:] Remove; NFC")
        }.getOrNull()
        if (icu != null) {
            { text -> icu.transliterate(text) }
        } else {
            ::fallbackTransliterate
        }
    }

    fun sortInstalled(
        apps: List<InstalledApp>,
        transliterate: (String) -> String = defaultTransliterator,
    ): List<InstalledApp> = sortByHiddenGroupAndName(
        items = apps,
        isSystem = { it.isSystemApp },
        displayName = { it.label },
        tieBreakerId = { it.packageName },
        transliterate = transliterate,
    )

    fun sortGroups(
        groups: List<AppGroup>,
        transliterate: (String) -> String = defaultTransliterator,
    ): List<AppGroup> = sortByHiddenGroupAndName(
        items = groups,
        isSystem = { it.isSystemApp },
        displayName = { it.title },
        tieBreakerId = { it.app.name },
        transliterate = transliterate,
    )

    internal fun <T> sortByHiddenGroupAndName(
        items: List<T>,
        isSystem: (T) -> Boolean,
        displayName: (T) -> String,
        tieBreakerId: (T) -> String,
        transliterate: (String) -> String = defaultTransliterator,
    ): List<T> {
        if (items.size <= 1) return items
        val collator = Collator.getInstance(Locale.CHINA)
        val keyed = items.map { item ->
            val name = displayName(item)
            SortableEntry(
                item = item,
                isSystem = isSystem(item),
                sortKey = buildSortKey(name, transliterate),
                displayName = name,
                tieBreakerId = tieBreakerId(item),
            )
        }
        return keyed.sortedWith { a, b ->
            val groupCompare = a.isSystem.compareTo(b.isSystem)
            if (groupCompare != 0) return@sortedWith groupCompare
            val keyCompare = a.sortKey.compareTo(b.sortKey)
            if (keyCompare != 0) return@sortedWith keyCompare
            val collatorCompare = collator.compare(a.displayName, b.displayName)
            if (collatorCompare != 0) return@sortedWith collatorCompare
            val rawCompare = a.displayName.compareTo(b.displayName)
            if (rawCompare != 0) return@sortedWith rawCompare
            a.tieBreakerId.compareTo(b.tieBreakerId)
        }.map { it.item }
    }

    internal fun buildSortKey(
        displayName: String,
        transliterate: (String) -> String = defaultTransliterator,
    ): String {
        val raw = transliterate(displayName)
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
        return normalized
            .trim()
            .lowercase(Locale.ROOT)
            .replace(MULTI_SPACE_REGEX, " ")
    }

    private fun fallbackTransliterate(input: String): String {
        val collator = Collator.getInstance(Locale.CHINA)
        val out = StringBuilder(input.length * 2)
        var i = 0
        while (i < input.length) {
            val codePoint = input.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                val han = String(Character.toChars(codePoint))
                val initial = resolveFallbackInitial(han, collator)
                if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                out.append(initial)
                if (i + charCount < input.length) out.append(' ')
            } else {
                out.appendCodePoint(codePoint)
            }
            i += charCount
        }
        return out.toString()
    }

    private fun resolveFallbackInitial(han: String, collator: Collator): Char {
        var low = 0
        var high = PINYIN_INITIAL_ANCHORS.lastIndex
        var match = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cmp = collator.compare(han, PINYIN_INITIAL_ANCHORS[mid].first)
            if (cmp >= 0) {
                match = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return PINYIN_INITIAL_ANCHORS[match].second
    }

    private data class SortableEntry<T>(
        val item: T,
        val isSystem: Boolean,
        val sortKey: String,
        val displayName: String,
        val tieBreakerId: String,
    )
}
