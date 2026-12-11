package pi.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrontmatterAndTemplatesTest {
    @Test
    fun parsesFrontmatterScalarsBlocksCollectionsAndPreservesMissingOrUnterminated() {
        val basic = "---\nname: \"skill-name\"\ndescription: 'A desc'\nfoo-bar: value\n---\n\nBody text\n"
        val doc = parseFrontmatter(basic)
        assertTrue(doc.hasFrontmatter)
        assertEquals("skill-name", doc.string("name"))
        assertEquals("A desc", doc.string("description"))
        assertEquals("value", doc.string("foo-bar"))
        assertEquals("Body text", doc.body)

        val crlf = "---\r\nname: test\r\n---\r\nLine one\r\nLine two"
        assertEquals("Line one\nLine two", parseFrontmatter(crlf).body)

        val literalBlock = "\uFEFF---\ndescription: |\n  Line one\n  Line two\n---\n\nBody"
        val literalDoc = parseFrontmatter(literalBlock)
        assertEquals("Line one\nLine two\n", literalDoc.string("description"))
        assertEquals("Body", literalDoc.body)

        val foldedBlock = "---\ndescription: >\n  Line one\n  Line two\n\n  Para two\n---\nBody"
        assertEquals("Line one Line two\nPara two\n", parseFrontmatter(foldedBlock).string("description"))

        val nested = """
            ---
            name: pdf-tools
            description: See https://agentskills.io for details
            disable-model-invocation: true
            version: 1.0
            allowed-tools:
              - read
              - grep
            metadata:
              author: team
              tags: [pdf, extract]
            ---
            Instructions
        """.trimIndent()
        val nestedDoc = parseFrontmatter(nested)
        assertEquals("pdf-tools", nestedDoc.string("name"))
        assertEquals("See https://agentskills.io for details", nestedDoc.string("description"))
        assertEquals(true, nestedDoc.boolean("disable-model-invocation"))
        assertTrue(nestedDoc.attributes["version"] is FrontmatterValue.Num)
        assertEquals(
            listOf(FrontmatterValue.Text("read"), FrontmatterValue.Text("grep")),
            nestedDoc.sequence("allowed-tools"),
        )
        assertEquals(
            FrontmatterValue.Text("team"),
            nestedDoc.mapping("metadata")?.get("author"),
        )

        val commentOnly = "---\n# just a comment\n---\nBody"
        assertTrue(parseFrontmatter(commentOnly).attributes.isEmpty())

        val noFrontmatter = "\n  No frontmatter body  \n"
        val noFmDoc = parseFrontmatter(noFrontmatter)
        assertFalse(noFmDoc.hasFrontmatter)
        assertEquals(noFrontmatter, stripFrontmatter(noFrontmatter))

        val unterminated = "---\r\nname: test\r\nBody without terminator"
        val untermDoc = parseFrontmatter(unterminated)
        assertFalse(untermDoc.hasFrontmatter)
        assertEquals("---\nname: test\nBody without terminator", untermDoc.body)
    }

    @Test
    fun reportsLineAndColumnForInvalidYamlFrontmatter() {
        val unclosedFlow = assertFailsWith<FrontmatterParseException> {
            parseFrontmatter("---\nfoo: [bar\n---\nBody")
        }
        assertEquals(1, unclosedFlow.line)
        assertEquals(6, unclosedFlow.column)

        val unquotedColon = assertFailsWith<FrontmatterParseException> {
            parseFrontmatter("---\ndescription: Broken: unquoted colon\n---\nDo something.\n")
        }
        assertEquals(1, unquotedColon.line)
        assertTrue(unquotedColon.message!!.contains("line 1, column"))

        val tabIndent = assertFailsWith<FrontmatterParseException> {
            parseFrontmatter("---\nmetadata:\n\tauthor: bad\n---\nBody")
        }
        assertEquals(2, tabIndent.line)
        assertEquals(1, tabIndent.column)
    }

    @Test
    fun parsesCommandArgsWithBashStyleQuotingAndSubstitutesSafely() {
        assertEquals(listOf("a", "b", "c"), parseCommandArgs("a  b\t\nc"))
        assertEquals(listOf("first arg", "second"), parseCommandArgs("\"first arg\" second"))
        assertEquals(listOf("first arg", "second"), parseCommandArgs("'first arg' second"))
        assertEquals(listOf("", " "), parseCommandArgs("\"\" \" \""))
        assertEquals(listOf("a", "", "c"), parseCommandArgs("a '' c"))
        assertEquals(listOf("quoted \"text\""), parseCommandArgs("\"quoted \\\"text\\\"\""))
        assertEquals(listOf("it's here", "next"), parseCommandArgs("'it\\'s here' next"))
        assertEquals(listOf("C:\\dir\\file", "\\\\server\\share"), parseCommandArgs("\"C:\\dir\\file\" '\\\\server\\share'"))
        assertEquals(listOf("why", "doesn't", "this", "work"), parseCommandArgs("why doesn't this work"))
        assertEquals(listOf("'tis", "the", "season"), parseCommandArgs("'tis the season"))
        assertEquals(listOf("say", "\"hello", "world"), parseCommandArgs("say \"hello world"))
        assertEquals(listOf("\"abc\\\""), parseCommandArgs("\"abc\\\""))
        assertEquals(listOf("it's", "'x"), parseCommandArgs("\"it's\" 'x"))

        assertEquals("Test: a b c", substituteArgs("Test: \$ARGUMENTS", listOf("a", "b", "c")))
        assertEquals("Test: a b c", substituteArgs("Test: \$@", listOf("a", "b", "c")))
        assertEquals("\$1 \$ARGUMENTS", substituteArgs("\$ARGUMENTS", listOf("\$1", "\$ARGUMENTS")))
        assertEquals("", substituteArgs("\$0", listOf("a", "b")))
        assertEquals("a.5", substituteArgs("\$1.5", listOf("a")))
        assertEquals("List exactly 7 next steps", substituteArgs("List exactly \${1:-7} next steps", emptyList()))
        assertEquals("Mode: brief", substituteArgs("Mode: \${1:-brief}", listOf("")))
        assertEquals("\$ARGUMENTS", substituteArgs("\${3:-\$ARGUMENTS}", listOf("a", "b")))
        assertEquals("default\ndefault", substituteArgs("\${@:-default}\n\${ARGUMENTS:-default}", emptyList()))
        assertEquals("b c", substituteArgs("\${@:2}", listOf("a", "b", "c")))
        assertEquals("b c", substituteArgs("\${@:2:2}", listOf("a", "b", "c", "d")))
        assertEquals("", substituteArgs("\${@:2:0}", listOf("a", "b", "c")))
        assertEquals("a b c", substituteArgs("\${@:0}", listOf("a", "b", "c")))

        val template = PromptTemplate(
            name = "review",
            description = "test",
            content = "Review \$2. Focus: \${1:-correctness}. Rest: \${@:3}",
            filePath = "/tmp/review.md",
            sourceInfo = ResourceSourceInfo("/tmp/review.md", "local", ResourceScope.TEMPORARY),
        )
        assertEquals(
            "Review src/index.ts. Focus: correctness. Rest: deep dive",
            expandPromptTemplate("/review \"\" src/index.ts deep dive", listOf(template)),
        )
        assertEquals(
            "Review label-2. Focus: label-1. Rest: more detail",
            expandPromptTemplate("/review\nlabel-1\n\nlabel-2 more detail", listOf(template)),
        )
        assertEquals("/unknown arg", expandPromptTemplate("/unknown arg", listOf(template)))
        assertNull(parseSkillCommand("/review only-template"))
    }
}
