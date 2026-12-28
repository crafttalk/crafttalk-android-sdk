package com.crafttalk.chat.presentation

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Typeface
import android.view.View
import android.text.style.ClickableSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import androidx.test.platform.app.InstrumentationRegistry
import com.crafttalk.chat.data.helper.converters.text.convertTextToNormalString
import com.crafttalk.chat.domain.entity.tags.*
import com.crafttalk.chat.presentation.helper.converters.convertToSpannableString
import com.crafttalk.chat.utils.ChatParams
import com.crafttalk.chat.utils.ClickableLinkMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class TextConversionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val previousMode = ChatParams.clickableLinkMode
    private val previousPatterns = ChatParams.phonePatterns
    private val tags = arrayListOf<Tag>()

    @Before fun configure() {
        context.initializeChatTheme()
        ChatParams.clickableLinkMode = ClickableLinkMode.ALL
        ChatParams.phonePatterns = emptyArray()
    }

    @After fun restore() {
        ChatParams.clickableLinkMode = previousMode
        ChatParams.phonePatterns = previousPatterns
    }

    @Test fun htmlEntitiesAndLineBreaksPreserveFormattingOffsets() {
        val text = "<strong>Да</strong> &amp; <i>нет</i><br>!".convertTextToNormalString(tags)
        assertEquals("Да & нет\n!", text)
        assertEquals(listOf(StrongTag(0, 1), ItalicTag(5, 7)), tags)
        val rendered = text.convertToSpannableString(false, tags, context)
        val styles = rendered.getSpans(0, rendered.length, StyleSpan::class.java)
        assertEquals(mapOf(Typeface.BOLD to "Да", Typeface.ITALIC to "нет"), styles.associate {
            it.style to text.substring(rendered.getSpanStart(it), rendered.getSpanEnd(it))
        })
    }

    @Test fun markdownAndAnchorKeepVisibleTextSeparateFromDestination() {
        val html = """<span class="ct-markdown__strikethrough">old</span> <a href="https://example.test/a">new</a>"""
        val text = html.convertTextToNormalString(tags)
        assertEquals("old new", text)
        assertEquals(listOf(StrikeTag(0, 2), UrlTag(4, 6, "https://example.test/a")), tags)
        val rendered = text.convertToSpannableString(true, tags, context)
        val strike = rendered.getSpans(0, rendered.length, StrikethroughSpan::class.java).single()
        assertEquals(3, rendered.getSpanEnd(strike))
        val click = rendered.getSpans(0, rendered.length, ClickableSpan::class.java).single()
        assertEquals(4, rendered.getSpanStart(click))
        assertEquals(7, rendered.getSpanEnd(click))
    }

    @Test fun nestedFormattingUsesVisibleOffsetsAfterEmojiAndEscapedCharacters() {
        val text = "📦 <strong>А &amp; <i>Б</i></strong>!".convertTextToNormalString(tags)
        assertEquals("📦 А & Б!", text)
        val bold = tags.filterIsInstance<StrongTag>().single()
        val italic = tags.filterIsInstance<ItalicTag>().single()
        assertEquals("А & Б", text.substring(bold.pointStart..bold.pointEnd))
        assertEquals("Б", text.substring(italic.pointStart..italic.pointEnd))
    }

    @Test fun encodedMarkupStaysVisibleWithoutCreatingAnAction() {
        val text = "&lt;strong&gt;Текст&lt;/strong&gt; &amp; &quot;кавычки&quot;".convertTextToNormalString(tags)
        assertEquals("<strong>Текст</strong> & \"кавычки\"", text)
        assertTrue(tags.isEmpty())
    }

    @Test fun anchorWithMissingDestinationDoesNotTurnTheNextLinkIntoItsTarget() {
        val html = """<a>Без ссылки</a> <a href="https://example.test/ok">Открыть</a>"""
        val text = html.convertTextToNormalString(tags)
        assertEquals("Без ссылки Открыть", text)
        val links = tags.filterIsInstance<UrlTag>().filter { it.url.isNotEmpty() }
        val link = links.single()
        assertEquals("https://example.test/ok", link.url)
        assertEquals("Открыть", text.substring(link.pointStart..link.pointEnd))
    }

    @Test fun adjacentLinksRemainSeparateAcrossLineBreaks() {
        val html = """<a href="https://one.test">Один</a><br><a href="https://two.test">Два</a>"""
        val text = html.convertTextToNormalString(tags)
        assertEquals("Один\nДва", text)
        assertEquals(listOf(UrlTag(0, 3, "https://one.test"), UrlTag(5, 7, "https://two.test")), tags)
    }

    @Test fun unterminatedLinkAttributeMustNotCrashRendering() {
        val text = """До <a href="https://example.test>Ссылка</a> после""".convertTextToNormalString(tags)
        assertTrue(text.contains("Ссылка"))
        assertTrue(text.endsWith("после"))
        assertTrue(tags.filterIsInstance<UrlTag>().isEmpty())
    }

    @Test fun secureModeFiltersInsecureLinksAndExcludesSentencePunctuation() {
        ChatParams.clickableLinkMode = ClickableLinkMode.SECURE
        val text = "http://a.test https://b.test.\nws://c.test wss://d.test"
        assertEquals(text, text.convertTextToNormalString(tags))
        val links = tags.filterIsInstance<UrlTag>()
        assertEquals(listOf("https://b.test", "wss://d.test"), links.map { it.url })
        links.forEach { assertEquals(it.url, text.substring(it.pointStart..it.pointEnd)) }
    }

    @Test fun phoneDetectionUsesVisibleTextAndNormalizesOnlyDialTarget() {
        ChatParams.phonePatterns = arrayOf("""\+7 \(123\) 45-67""")
        val text = "<strong>Тел.</strong> +7 (123) 45-67".convertTextToNormalString(tags)
        assertEquals("Тел. +7 (123) 45-67", text)
        assertEquals(PhoneTag(5, text.length, "+71234567"), tags.filterIsInstance<PhoneTag>().single())
    }

    @Test fun linksAndPhoneNumbersDispatchDifferentIntentsWithoutOpeningExternalApps() {
        val intents = mutableListOf<Intent>()
        val recordingContext = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) { intents.add(intent) }
        }
        val text = "сайт 123".convertToSpannableString(false,
            listOf(UrlTag(0, 3, "https://example.test"), PhoneTag(5, 8, "123")), recordingContext)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = View(recordingContext)
            text.getSpans(0, text.length, ClickableSpan::class.java)
                .sortedBy { text.getSpanStart(it) }
                .forEach { it.onClick(view) }
        }
        assertEquals(listOf(Intent.ACTION_VIEW, Intent.ACTION_DIAL), intents.map { it.action })
        assertEquals(listOf("https://example.test", "tel:123"), intents.map { it.dataString })
    }

    @Test fun orderedListPrefixesItemsAndShiftsFollowingFormatting() {
        val text = "<ol><li>A</li><li>B</li></ol><strong>C</strong>".convertTextToNormalString(tags)
        val rendered = text.convertToSpannableString(false, tags, context)
        assertEquals("1) A\n2) BC", rendered.toString().trim())
        val bold = rendered.getSpans(0, rendered.length, StyleSpan::class.java).single()
        assertEquals("C", rendered.toString().substring(rendered.getSpanStart(bold), rendered.getSpanEnd(bold)))
    }
}
