package com.rkeelan.rune.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SnippetTest {

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
    }

    @Test
    fun `snippet serialization round trip`() {
        val snippet = Snippet(
            abbreviation = ",,t",
            expansion = "\t",
            description = "Tab character"
        )

        val serialized = json.encodeToString(Snippet.serializer(), snippet)
        val deserialized = json.decodeFromString<Snippet>(serialized)

        assertEquals(snippet, deserialized)
    }

    @Test
    fun `snippet serialization with empty description`() {
        val snippet = Snippet(
            abbreviation = ",,nl",
            expansion = "\n"
        )

        val serialized = json.encodeToString(Snippet.serializer(), snippet)
        val deserialized = json.decodeFromString<Snippet>(serialized)

        assertEquals(snippet, deserialized)
        assertEquals("", deserialized.description)
    }

    @Test
    fun `snippet serialization with special characters`() {
        val snippet = Snippet(
            abbreviation = ",,multi",
            expansion = "Line1\nLine2\tTabbed\rReturn",
            description = "Multi-line with tab and carriage return"
        )

        val serialized = json.encodeToString(Snippet.serializer(), snippet)
        val deserialized = json.decodeFromString<Snippet>(serialized)

        assertEquals(snippet, deserialized)
        assertEquals("\n", deserialized.expansion.substring(5, 6))
        assertEquals("\t", deserialized.expansion.substring(11, 12))
        assertEquals("\r", deserialized.expansion.substring(18, 19))
    }

    @Test
    fun `snippet serialization with unicode`() {
        val snippet = Snippet(
            abbreviation = ",,emoji",
            expansion = "Hello \u2764\uFE0F World",
            description = "Emoji heart"
        )

        val serialized = json.encodeToString(Snippet.serializer(), snippet)
        val deserialized = json.decodeFromString<Snippet>(serialized)

        assertEquals(snippet, deserialized)
    }

    @Test
    fun `snippetConfig serialization with empty list`() {
        val config = SnippetConfig(snippets = emptyList())

        val serialized = json.encodeToString(SnippetConfig.serializer(), config)
        val deserialized = json.decodeFromString<SnippetConfig>(serialized)

        assertEquals(config, deserialized)
        assertEquals(0, deserialized.snippets.size)
    }

    @Test
    fun `snippetConfig serialization with multiple snippets`() {
        val snippets = listOf(
            Snippet(",,t", "\t", "Tab"),
            Snippet(",,n", "\n", "Newline"),
            Snippet(",,sig", "Best regards,\nRichard", "Email signature")
        )
        val config = SnippetConfig(snippets = snippets)

        val serialized = json.encodeToString(SnippetConfig.serializer(), config)
        val deserialized = json.decodeFromString<SnippetConfig>(serialized)

        assertEquals(config, deserialized)
        assertEquals(3, deserialized.snippets.size)
    }

    @Test
    fun `snippetConfig deserialize ignores unknown keys`() {
        val jsonWithExtraFields = """
            {
                "snippets": [
                    {
                        "abbreviation": ",,t",
                        "expansion": "\t",
                        "description": "Tab",
                        "unknownField": "should be ignored"
                    }
                ],
                "anotherUnknownField": 123
            }
        """.trimIndent()

        val deserialized = json.decodeFromString<SnippetConfig>(jsonWithExtraFields)

        assertEquals(1, deserialized.snippets.size)
        assertEquals(",,t", deserialized.snippets[0].abbreviation)
    }

    @Test
    fun `snippet equality with same values`() {
        val snippet1 = Snippet(",,t", "\t", "Tab")
        val snippet2 = Snippet(",,t", "\t", "Tab")

        assertEquals(snippet1, snippet2)
    }

    @Test
    fun `snippet equality with different values`() {
        val snippet1 = Snippet(",,t", "\t", "Tab")
        val snippet2 = Snippet(",,n", "\n", "Newline")

        assertNotEquals(snippet1, snippet2)
    }

    @Test
    fun `snippet equality with different description only`() {
        val snippet1 = Snippet(",,t", "\t", "Tab character")
        val snippet2 = Snippet(",,t", "\t", "Different description")

        assertNotEquals(snippet1, snippet2)
    }
}
