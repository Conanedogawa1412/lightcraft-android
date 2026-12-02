package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * The app's English words for JVM tests, which have no Android resources: read from
 * `src/main/res/values/strings.xml` and matched to the `R` ids by name, so the tests check the text
 * the app shows in English.
 */
object EnglishStrings : Strings.Source {
    private val strings = HashMap<Int, String>()
    private val plurals = HashMap<Int, Map<String, String>>()

    init {
        val file = listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml").map(::File).first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val stringIds = R.string::class.java.fields.associate { it.name to it.getInt(null) }
        val pluralIds = R.plurals::class.java.fields.associate { it.name to it.getInt(null) }
        val nodes = doc.documentElement.childNodes
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? Element ?: continue
            val name = e.getAttribute("name")
            when (e.tagName) {
                "string" -> stringIds[name]?.let { strings[it] = unescape(e.textContent) }
                "plurals" -> pluralIds[name]?.let { id ->
                    val items = e.getElementsByTagName("item")
                    plurals[id] = (0 until items.length).map { items.item(it) as Element }.associate { it.getAttribute("quantity") to unescape(it.textContent) }
                }
            }
        }
    }

    private fun unescape(t: String) = t.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n").replace("\\@", "@").replace("\\?", "?").replace("\\\\", "\\")

    override fun string(id: Int): String = checkNotNull(strings[id]) { "no string $id" }

    override fun plural(id: Int, count: Int): String {
        val forms = checkNotNull(plurals[id]) { "no plurals $id" }
        return (if (count == 1) forms["one"] else null) ?: forms.getValue("other")
    }

    /** Use these words in the tests of this process. */
    fun install() {
        Strings.testSource = this
    }
}
