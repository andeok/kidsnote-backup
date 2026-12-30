package com.personal.bebesync.domain.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun `parse removes v prefix`() {
        assertEquals(listOf(1, 0, 2), VersionComparator.parse("v1.0.2"))
        assertEquals(listOf(1, 0, 2), VersionComparator.parse("V1.0.2"))
    }

    @Test
    fun `parse removes suffix`() {
        assertEquals(listOf(1, 0, 2), VersionComparator.parse("1.0.2-beta1"))
        assertEquals(listOf(1, 0, 2), VersionComparator.parse("v1.0.2-beta"))
    }

    @Test
    fun `parse returns empty for invalid strings`() {
        assertEquals(emptyList<Int>(), VersionComparator.parse(""))
        assertEquals(emptyList<Int>(), VersionComparator.parse("   "))
        assertEquals(emptyList<Int>(), VersionComparator.parse("abc"))
        assertEquals(emptyList<Int>(), VersionComparator.parse("1.0.a"))
        assertEquals(emptyList<Int>(), VersionComparator.parse("1..2"))
    }

    @Test
    fun `isNewer v1_0_2 greater than 1_0_1`() {
        assertTrue(VersionComparator.isNewer("v1.0.2", "1.0.1"))
    }

    @Test
    fun `isNewer v1_10_0 greater than 1_2_0`() {
        assertTrue(VersionComparator.isNewer("v1.10.0", "1.2.0"))
    }

    @Test
    fun `isNewer 1_0_1 equals v1_0_1`() {
        assertFalse(VersionComparator.isNewer("1.0.1", "v1.0.1"))
    }

    @Test
    fun `isNewer 1_0_0 less than 1_0_1`() {
        assertFalse(VersionComparator.isNewer("1.0.0", "1.0.1"))
    }

    @Test
    fun `isNewer handles beta suffix`() {
        assertTrue(VersionComparator.isNewer("1.0.2-beta", "1.0.1"))
        assertFalse(VersionComparator.isNewer("1.0.1-beta", "1.0.1"))
    }

    @Test
    fun `isNewer returns false for empty or invalid strings`() {
        assertFalse(VersionComparator.isNewer("", "1.0.0"))
        assertFalse(VersionComparator.isNewer("1.0.0", ""))
        assertFalse(VersionComparator.isNewer("abc", "1.0.0"))
        assertFalse(VersionComparator.isNewer("1.0.0", "abc"))
    }

    @Test
    fun `isNewer pads shorter version with zeros`() {
        assertTrue(VersionComparator.isNewer("1.0.1", "1.0"))
        assertFalse(VersionComparator.isNewer("1.0", "1.0.1"))
        assertTrue(VersionComparator.isNewer("2.0", "1.9.9"))
    }
}
