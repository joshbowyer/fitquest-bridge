package com.fitquest.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-JVM tests for the URL normalizer.
 *
 * The normalizer runs on focus-loss + on submit. It must NOT
 * corrupt partial input the way the earlier per-keystroke
 * TextWatcher did — `java.net.URI("fitquest")` parses as a
 * relative reference with null scheme and null host, and a
 * naive "${scheme}://${host}" template string renders that
 * as the literal "null://null", which silently clobbered
 * the field. These tests lock in the defensive behavior.
 */
class NormalizeServerUrlTest {

    private fun n(raw: String) = normalizeServerUrl(raw)

    @Test
    fun `pasted full URL with path strips to origin`() {
        assertEquals("https://fitquest.example.com", n("https://fitquest.example.com/auth/login"))
    }

    @Test
    fun `pasted URL with trailing slash is trimmed`() {
        assertEquals("https://fitquest.example.com", n("https://fitquest.example.com/"))
    }

    @Test
    fun `pasted URL with port and path keeps port, strips path`() {
        assertEquals("http://fitquest.local:3001", n("http://fitquest.local:3001/import/batch"))
    }

    @Test
    fun `bare hostname returns as-is (don't render null-null)`() {
        // The original bug. Must NOT produce "null://null".
        assertEquals("fitquest", n("fitquest"))
    }

    @Test
    fun `partial typing during hostname entry returns as-is`() {
        // User is in the middle of typing "fitquest.mydomain.com".
        // Any of these intermediates must pass through unchanged.
        for (partial in listOf(
            "f",
            "fi",
            "fit",
            "fitq",
            "fitqu",
            "fitque",
            "fitques",
            "fitquest",
            "fitquest.",
            "fitquest.m",
            "fitquest.my",
            "fitquest.myd",
            "fitquest.mydo",
            "fitquest.mydom",
            "fitquest.mydomain",
            "fitquest.mydomain.",
            "fitquest.mydomain.c",
            "fitquest.mydomain.co",
            "fitquest.mydomain.com",
        )) {
            assertEquals(
                "normalize must not corrupt partial input: $partial",
                partial,
                n(partial),
            )
        }
    }

    @Test
    fun `hostname with scheme is normalized (scheme + host + optional port)`() {
        assertEquals("https://fitquest.example.com", n("https://fitquest.example.com"))
    }

    @Test
    fun `empty input stays empty`() {
        assertEquals("", n(""))
    }

    @Test
    fun `whitespace-only input is trimmed to empty`() {
        assertEquals("", n("   "))
    }

    @Test
    fun `URL with whitespace around it is trimmed before parsing`() {
        assertEquals("https://fitquest.example.com", n("  https://fitquest.example.com  "))
    }

    @Test
    fun `URL with query string strips the query`() {
        assertEquals("https://fitquest.example.com", n("https://fitquest.example.com?foo=bar"))
    }

    @Test
    fun `ftp URL with path strips to origin`() {
        // Not a fitquest URL, but the normalizer shouldn't crash
        // and shouldn't produce "null://null" for any well-formed
        // input. (User would have to correct this themselves; we
        // just refuse to silently corrupt.)
        val out = n("ftp://files.example.com/path")
        assertEquals("ftp://files.example.com", out)
    }
}