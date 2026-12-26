package com.boox.day.i18n

import com.boox.day.R
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Use the same English resources as the app in tests that run without BooxDayApp. */
internal class DefaultUiTextSource : UiTextSource {
    private val names = R.string::class.java.fields.filter { it.type == Int::class.javaPrimitiveType }
        .associate { it.getInt(null) to it.name }
    private val defaults = readCatalog("values")

    override fun template(id: Int): String = defaults.getValue(names.getValue(id))

    companion object {
        fun readCatalog(directory: String): Map<String, String> {
            val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            val values = File("src/main/res", directory)
            require(values.isDirectory) { "Missing resource directory: $values" }
            val labels = mutableMapOf<String, String>()
            values.listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val entries = builder.parse(file).getElementsByTagName("string")
                for (i in 0 until entries.length) {
                    val entry = entries.item(i) as Element
                    val name = entry.getAttribute("name")
                    if (entry.getAttribute("translatable") == "false") continue
                    val text = entry.textContent.removeSurrounding("\"")
                        .replace("\\n", "\n").replace("\\t", "\t")
                        .replace("\\'", "'").replace("\\\"", "\"")
                        .replace(Regex("""\\u([\dA-Fa-f]{4})""")) { it.groupValues[1].toInt(16).toChar().toString() }
                    require(labels.put(name, text) == null) { "Duplicate label: $name" }
                }
            }
            return labels
        }
    }
}
