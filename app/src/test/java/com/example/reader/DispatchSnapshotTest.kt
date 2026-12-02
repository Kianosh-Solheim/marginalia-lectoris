package com.example.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class DispatchSnapshotTest {

    /** A news page shaped like a SingleFile save: site header, ads, a player, a sign-up box, the article, related links. */
    private fun samplePage(): String {
        val jpeg = ByteArray(6000).also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }
        val img = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)
        return """<!DOCTYPE html> <html lang=nb><!--
 Page saved with SingleFile
 url: https://www.example.no/norge/i/abc/a-headline
 saved date: Thu Dec 03 2026 00:08:05 GMT+0100
--><meta charset=utf-8><title>A headline - Example Times</title>
<meta property=og:site_name content="Example Times">
<script type=application/ld+json>{"@type":"NewsArticle","headline":"A headline","datePublished":"2026-12-02T19:01:06Z","author":[{"name":"Kari Nordmann"},{"name":"Ola Nordmann"}]}</script>
<body><header><nav><a href=/>Front page</a><a href=/sport>Sport</a></nav><a href=/me>Signed-in reader</a></header>
<div id=main><div class=advertory-topboard>Advertisement</div>
<article><div class=running-head><a href=/norge>Norge</a><a href=/tag/budsjett>Budsjett</a></div>
<h1>A headline</h1><p data-test-tag=lead-text>The lead paragraph says what happened.
<div><div class=player><button>Listen to the article</button><span>4 min</span></div></div>
<figure><img srcset="$img 2048w" alt="A picture"><figcaption><span aria-hidden=true>What the picture shows.</span><span class=image-byline> Photo: Someone</span></figcaption></figure>
<div class=byline><ul><li><a href=/av/kari>Kari Nordmann</a><li><a href=/av/ola>Ola Nordmann</a></ul></div>
<div class=timestamp><time datetime=2026-12-02T19:01:06Z>Published: 02.12.2026</time></div>
<div class=x1><div><span>Newsletter:</span><span>Morning</span><p>Daily | Free</p>Get the news every morning.</div><label><input type=checkbox>Sign up</label></div>
<p>First paragraph of the article, with enough words in it to be a real paragraph of news text.
<p>Second paragraph, which links to <a href=https://other.example/story>another story</a> in the middle.
<h2>A subheading</h2>
<p>Third paragraph under the subheading.
<ul><li><span>One point.</span><li><span>Another point.</span></ul>
</article><div class=recirculation><h2>Read more</h2><a href=/x>Something else</a></div>
<footer>Copyright</footer></div></body></html>"""
    }

    @Test
    fun fromHtml_keepsTheArticleAndDropsTheSite() {
        val a = DispatchSnapshot.fromHtml(samplePage(), savedAt = 0L)
        assertEquals("A headline", a.title)
        assertEquals(listOf("Kari Nordmann", "Ola Nordmann"), a.authors)
        assertEquals("Example Times", a.site)
        assertEquals("https://www.example.no/norge/i/abc/a-headline", a.url)
        assertEquals("nb", a.lang)
        assertEquals(1, a.images.size)
        val body = a.bodyXhtml
        assertTrue(body.contains("The lead paragraph says what happened."))
        assertTrue(body.contains("<h2>A subheading</h2>"))
        assertTrue(body.contains("<li>Another point.</li>"))
        assertTrue(body.contains("""<a href="https://other.example/story">another story</a>"""))
        assertTrue(body.contains("What the picture shows. Photo: Someone"))
        for (junk in listOf("Front page", "Signed-in reader", "Advertisement", "Listen to the article", "Newsletter", "Daily | Free",
                "Sign up", "Read more", "Copyright", "Budsjett", "Published: 02.12.2026", "<h1>")) {
            assertFalse("should not contain: $junk", body.contains(junk))
        }
    }

    @Test
    fun writeEpub_isReadByTheAppsEpubParser() {
        val a = DispatchSnapshot.fromHtml(samplePage(), savedAt = 0L)
        val f = File.createTempFile("dispatch", ".epub")
        try {
            DispatchSnapshot.writeEpub(a, f)
            val book = f.inputStream().use { EpubParser.parseEpub(it) }
            assertEquals("A headline", book.title)
            val text = book.chapters.joinToString("\n") { it.paragraphs.joinToString("\n") }
            assertTrue(text.contains("Third paragraph under the subheading."))
        } finally {
            f.delete()
        }
    }

    @Test
    fun linkIn_findsTheAddressInSharedText() {
        assertEquals("https://example.no/a?b=1", Dispatches.linkIn("A headline https://example.no/a?b=1"))
        assertEquals(null, Dispatches.linkIn("no link here"))
    }
}
