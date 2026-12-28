package app.contained.core

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

open class UnreadableDocument(message: String) : Exception(message)

/** Reads text out of plain-text files and Word documents. PDFs are handled in the app module. */
object DocumentText {
    fun plain(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if ((a == 0xFF && b == 0xFE) || (a == 0xFE && b == 0xFF)) return String(bytes, Charsets.UTF_16)
        }
        if (bytes.any { it.toInt() == 0 }) throw UnreadableDocument("This file type isn't supported.")
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    fun docx(input: InputStream): String {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "word/document.xml") return wordXml(zip.readBytes())
            }
        }
        throw UnreadableDocument("This doesn't look like a Word document.")
    }

    private fun wordXml(xml: ByteArray): String {
        val out = StringBuilder()
        var inText = false
        val handler = object : DefaultHandler() {
            private fun name(local: String?, q: String?) = (q?.ifEmpty { null } ?: local.orEmpty()).substringAfter(':')

            override fun startElement(uri: String?, local: String?, q: String?, a: Attributes?) {
                when (name(local, q)) {
                    "t" -> inText = true
                    "tab" -> out.append(' ')
                    "br" -> out.append('\n')
                }
            }

            override fun endElement(uri: String?, local: String?, q: String?) {
                when (name(local, q)) {
                    "t" -> inText = false
                    "p" -> out.append('\n')
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inText) out.append(ch, start, length)
            }

            override fun resolveEntity(publicId: String?, systemId: String?) =
                InputSource(ByteArrayInputStream(ByteArray(0)))
        }
        SAXParserFactory.newInstance().newSAXParser().parse(ByteArrayInputStream(xml), handler)
        return out.toString()
    }
}
