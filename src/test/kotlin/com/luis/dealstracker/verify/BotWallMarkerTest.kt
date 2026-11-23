package com.luis.dealstracker.verify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression cover for a false positive that recorded shippable deals as blocked.
 *
 * The marker list contained a bare "Continue shopping". That phrase appears in the markup of
 * ordinary product pages, and — worse — in the help banner this tool injects when it thinks a
 * wall is up. So the check matched its own banner: once tripped, the clear-loop could never
 * succeed, and the deal was recorded as blocked and put into exponential backoff. A page
 * stating "FREE Shipping to Colombia" was reported as needing a human.
 */
class BotWallMarkerTest {

    /**
     * Amazon's 503 refusal reaches us in two forms, and only one carried a marker we matched.
     *
     * Over HTTP the page includes `api-services-support@amazon.com` inside an HTML **comment**.
     * Rendered in a browser, `page.content()` returns the parsed DOM and that comment is gone — so
     * a 2,316-byte refusal matched nothing, was accepted as a valid results page with zero
     * results, and made the Amazon adapter blame its own selector while Amazon was saying no.
     * Both captured from the live site on 2026-09-21.
     */
    @Test
    fun `the 503 refusal is detected whether or not its html comment survived parsing`() {
        val overHttp = """
            <!-- To discuss automated access to Amazon data please contact
                 api-services-support@amazon.com. -->
            <html><head><title>Sorry! Something went wrong!</title></head>
            <body><a href="/dogsofamazon/ref=cs_503_link">dogs</a></body></html>
        """.trimIndent()

        // The same page as a browser hands it back: no comment, so the old markers all miss.
        val viaBrowser = """
            <html><head><title>Sorry! Something went wrong!</title></head>
            <body><img src="/dogsofamazon.jpg"><a href="/dogsofamazon/ref=cs_503_link">dogs</a></body></html>
        """.trimIndent()

        assertTrue(botWallMarkers(overHttp).isNotEmpty(), "the HTTP form must be detected")
        assertTrue(
            botWallMarkers(viaBrowser).isNotEmpty(),
            "the browser-rendered form must be detected too — this is the case that was missed",
        )
    }

    /** The new markers must not fire on an ordinary page, or every fetch reads as blocked. */
    @Test
    fun `a real search results page is not mistaken for a refusal`() {
        val real = """
            <html><head><title>Amazon.com : nike men shoes</title></head>
            <body><div data-component-type="s-search-result" data-asin="B0CZNT94BG">
            <span class="a-offscreen">COP 261,422.72</span></div></body></html>
        """.trimIndent()
        assertEquals(emptyList(), botWallMarkers(real))
    }

    @Test
    fun `a real interstitial is still detected`() {
        val wall = """
            <html><head><title>Amazon.com</title></head><body>
            <h4>Click the button below to continue shopping</h4>
            <button>Continue shopping</button>
            </body></html>
        """.trimIndent()
        assertTrue(botWallMarkers(wall).isNotEmpty(), "the actual wall wording must still match")
    }

    @Test
    fun `captcha wording is still detected`() {
        listOf(
            "<p>Enter the characters you see below</p>",
            "<p>Sorry, we just need to make sure you're not a robot</p>",
            """<form action="/errors/validateCaptcha">""",
            "<title>Robot Check</title>",
        ).forEach { assertTrue(botWallMarkers(it).isNotEmpty(), "should match: $it") }
    }

    @Test
    fun `the phrase alone does not constitute a wall`() {
        // Lifted from the shape of a real product page: the phrase turns up in ordinary
        // chrome and hidden markup, nowhere near an actual challenge.
        val product = """
            <html><body>
            <span id="productTitle">COSLUS Facial Cleansing Brush Face Scrubber</span>
            <div id="availability"><span>In Stock</span></div>
            <div id="deliveryBlockMessage">FREE delivery Friday, September 11 to Colombia</div>
            <div id="amazonGlobal_feature_div">No Import Charges &amp; FREE Shipping to Colombia</div>
            <a href="/cart">Continue shopping</a>
            </body></html>
        """.trimIndent()
        assertEquals(
            emptyList(), botWallMarkers(product),
            "a product page that merely contains the phrase is not a wall",
        )
    }

    @Test
    fun `our own help banner does not read as a wall`() {
        // This is the self-sustaining case. The banner names the button it is asking for, so
        // scanning it made the wall permanent: the condition announcing the problem also
        // satisfied it.
        val bannerHtml = """
            <div id="dt-help-banner">Deals Tracker needs you: click Amazon's "Continue shopping"
            button below to carry on verifying (B0FYNLTW3Y). Waiting…</div>
        """.trimIndent()
        assertEquals(
            emptyList(), botWallMarkers(bannerHtml),
            "the tool's own banner must never satisfy its own wall check",
        )
    }

    @Test
    fun `a removed listing is not a wall, though it shares the dog with the refusal page`() {
        // The shape of amazon.com/dp/B0H3PGCDSG on 2026-11-19, as rendered in the browser.
        val notFound = """
            <html><head><title>Page Not Found</title></head><body>
            <a href="/ref=cs_404_logo"><img alt="Sorry! We couldn't find that page. Try searching or go to Amazon's home page."
                 src="https://images-na.ssl-images-amazon.com/images/G/01/error/title._TTD_.png"></a>
            <a href="/dogsofamazon/b?ref=cs_404_link"><img src="https://images-na.ssl-images-amazon.com/images/G/01/error/41._TTD_.jpg"></a>
            Meet the dogs of Amazon
            </body></html>
        """.trimIndent()
        assertTrue(looksNotFound(notFound))
        assertEquals(emptyList(), botWallMarkers(notFound), "nobody can click past a removed listing")

        val refusal = "<html><head><title>Sorry! Something went wrong!</title></head><body>" +
            "<a href=\"/ref=cs_503_logo\">SORRY something went wrong on our end</a>" +
            "<a href=\"/dogsofamazon/b?ref=cs_503_link\">Meet the dogs of Amazon</a></body></html>"
        assertFalse(looksNotFound(refusal))
        assertTrue(botWallMarkers(refusal).isNotEmpty(), "the 503 refusal is still a wall")
        assertTrue(looksNotFound("<img alt=\"Sorry! We couldn\u2019t find that page\">"), "curly apostrophe too")
    }
}

