package com.xayah.dex

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.CollationKey
import java.text.Collator
import java.util.Locale

class AppInventorySortTest {
    @Test fun eachLabelIsKeyedOnceAndCollationTiesRemainStable() {
        val labels = listOf(null, "", "相簿", "相簿", "Galerie", "galerie", "é", "e\u0301", "音乐", null)
        val items = labels.map { AppInventoryUtil.Item().apply { label = it } }
        for (locale in listOf(Locale.TAIWAN, Locale.FRANCE)) {
            val reference = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
            val expected = items.sortedWith { a, b ->
                reference.getCollationKey(a.label.orEmpty()).compareTo(reference.getCollationKey(b.label.orEmpty()))
            }
            var keys = 0
            val counted = object : Collator() {
                override fun compare(first: String, second: String) = reference.compare(first, second)
                override fun getCollationKey(value: String): CollationKey {
                    keys++
                    return reference.getCollationKey(value)
                }
                override fun hashCode() = reference.hashCode()
            }
            val sorted = items.toMutableList()
            AppInventoryUtil.sortByLabel(sorted, counted)
            assertEquals(expected, sorted)
            assertEquals(labels.distinct().size, keys)
        }
    }
}
