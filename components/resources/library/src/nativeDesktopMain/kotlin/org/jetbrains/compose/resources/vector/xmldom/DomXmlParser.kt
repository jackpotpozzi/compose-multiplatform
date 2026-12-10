package org.jetbrains.compose.resources.vector.xmldom

/**
 * Pure-Kotlin namespace-aware XML DOM parser for non-Apple Kotlin/Native desktop targets
 * (Windows mingwX64 and Linux linuxX64) where Foundation's NSXMLParser is unavailable.
 */
internal fun parse(xml: String): Element {
    val parser = SimpleXmlDomParser(xml)
    return parser.parseDocument()
}

private class NativeDesktopElementImpl(
    override val localName: String,
    override val nodeName: String,
    override val namespaceURI: String,
    private val prefixByUri: Map<String, String>,
    private val rawAttributes: Map<String, String>,
    private val nsAttributes: Map<Pair<String, String>, String>
) : Element {
    override var textContent: String? = null
    val children = mutableListOf<Node>()

    override val childNodes: NodeList = object : NodeList {
        override fun item(i: Int): Node = children[i]
        override val length: Int get() = children.size
    }

    override fun getAttributeNS(nameSpaceURI: String, localName: String): String {
        nsAttributes[nameSpaceURI to localName]?.let { return it }
        val prefix = prefixByUri[nameSpaceURI]
        val attrKey = if (prefix.isNullOrEmpty()) localName else "$prefix:$localName"
        return rawAttributes[attrKey] ?: ""
    }

    override fun getAttribute(name: String): String = rawAttributes[name] ?: ""

    override fun lookupPrefix(namespaceURI: String): String = prefixByUri[namespaceURI] ?: ""
}

private class SimpleXmlDomParser(private val input: String) {
    private var pos: Int = 0
    private val length: Int = input.length

    private val namespaceStack = ArrayDeque<Map<String, String>>()
    private val defaultNsStack = ArrayDeque<String>()

    fun parseDocument(): Element {
        // Strip UTF-8 BOM if present
        if (pos < length && input[pos] == '\uFEFF') {
            pos++
        }

        val elementStack = ArrayDeque<NativeDesktopElementImpl>()
        var root: NativeDesktopElementImpl? = null

        while (pos < length) {
            val ch = input[pos]
            if (ch == '<') {
                when {
                    startsWith("<!--") -> skipComment()
                    startsWith("<![CDATA[") -> {
                        val cdata = readCData()
                        elementStack.lastOrNull()?.let { current ->
                            current.textContent = current.textContent.orEmpty() + cdata
                        }
                    }
                    startsWith("<?") -> skipProcessingInstruction()
                    startsWith("<!DOCTYPE") || startsWith("<!doctype") -> skipDoctype()
                    startsWith("</") -> {
                        val closingName = readEndTag()
                        val open = elementStack.removeLastOrNull()
                            ?: throw MalformedXMLException("Unexpected closing tag </$closingName>")
                        if (open.nodeName != closingName) {
                            throw MalformedXMLException(
                                "Mismatched closing tag </$closingName> for <${open.nodeName}>"
                            )
                        }
                        namespaceStack.removeLast()
                        defaultNsStack.removeLast()
                    }
                    else -> {
                        val (elem, selfClosing) = readStartTag()
                        if (root == null) {
                            root = elem
                        } else if (elementStack.isNotEmpty()) {
                            elementStack.last().children.add(elem)
                        } else {
                            throw MalformedXMLException("Multiple root elements found in XML")
                        }
                        if (selfClosing) {
                            namespaceStack.removeLast()
                            defaultNsStack.removeLast()
                        } else {
                            elementStack.addLast(elem)
                        }
                    }
                }
            } else {
                val text = readText()
                if (elementStack.isNotEmpty()) {
                    val current = elementStack.last()
                    current.textContent = current.textContent.orEmpty() + text
                } else if (text.isNotBlank()) {
                    throw MalformedXMLException("Unexpected text outside root element")
                }
            }
        }

        if (elementStack.isNotEmpty()) {
            throw MalformedXMLException("Unclosed XML tag <${elementStack.last().nodeName}>")
        }

        return root ?: throw MalformedXMLException("Empty XML document")
    }

    private fun readStartTag(): Pair<NativeDesktopElementImpl, Boolean> {
        expect('<')
        val qName = readName()
        if (qName.isEmpty()) {
            throw MalformedXMLException("Empty tag name at position $pos")
        }

        val rawAttrs = LinkedHashMap<String, String>()
        var selfClosing = false

        while (true) {
            skipWhitespace()
            if (pos >= length) {
                throw MalformedXMLException("Unexpected end of input while parsing tag <$qName>")
            }
            when {
                startsWith("/>") -> {
                    pos += 2
                    selfClosing = true
                    break
                }
                input[pos] == '>' -> {
                    pos++
                    break
                }
                else -> {
                    val attrName = readName()
                    if (attrName.isEmpty()) {
                        throw MalformedXMLException("Expected attribute name at position $pos in <$qName>")
                    }
                    skipWhitespace()
                    expect('=')
                    skipWhitespace()
                    val attrValue = readAttributeValue()
                    rawAttrs[attrName] = attrValue
                }
            }
        }

        val inheritedPrefixes = namespaceStack.lastOrNull() ?: emptyMap()
        val currentPrefixToUri = LinkedHashMap(inheritedPrefixes)
        var currentDefaultNs = defaultNsStack.lastOrNull() ?: ""

        for ((attrName, attrValue) in rawAttrs) {
            when {
                attrName == "xmlns" -> currentDefaultNs = attrValue
                attrName.startsWith("xmlns:") -> {
                    val prefix = attrName.substring(6)
                    currentPrefixToUri[prefix] = attrValue
                }
            }
        }

        namespaceStack.addLast(currentPrefixToUri)
        defaultNsStack.addLast(currentDefaultNs)

        val uriToPrefix = LinkedHashMap<String, String>()
        for ((prefix, uri) in currentPrefixToUri) {
            uriToPrefix[uri] = prefix
        }

        val colonIdx = qName.indexOf(':')
        val elemLocalName: String
        val elemNamespaceUri: String
        if (colonIdx >= 0) {
            val prefix = qName.substring(0, colonIdx)
            elemLocalName = qName.substring(colonIdx + 1)
            elemNamespaceUri = currentPrefixToUri[prefix] ?: ""
        } else {
            elemLocalName = qName
            elemNamespaceUri = currentDefaultNs
        }

        val nsAttrs = LinkedHashMap<Pair<String, String>, String>()
        for ((attrName, attrValue) in rawAttrs) {
            if (attrName == "xmlns" || attrName.startsWith("xmlns:")) continue
            val attrColon = attrName.indexOf(':')
            if (attrColon >= 0) {
                val prefix = attrName.substring(0, attrColon)
                val local = attrName.substring(attrColon + 1)
                val uri = currentPrefixToUri[prefix] ?: ""
                nsAttrs[uri to local] = attrValue
            } else {
                nsAttrs["" to attrName] = attrValue
            }
        }

        val element = NativeDesktopElementImpl(
            localName = elemLocalName,
            nodeName = qName,
            namespaceURI = elemNamespaceUri,
            prefixByUri = uriToPrefix,
            rawAttributes = rawAttrs,
            nsAttributes = nsAttrs
        )
        return element to selfClosing
    }

    private fun readEndTag(): String {
        expect('<')
        expect('/')
        val name = readName()
        skipWhitespace()
        expect('>')
        return name
    }

    private fun readAttributeValue(): String {
        if (pos >= length) {
            throw MalformedXMLException("Unexpected end of input while reading attribute value")
        }
        val quote = input[pos]
        if (quote != '"' && quote != '\'') {
            throw MalformedXMLException("Expected quote for attribute value at position $pos")
        }
        pos++
        val start = pos
        while (pos < length && input[pos] != quote) {
            pos++
        }
        if (pos >= length) {
            throw MalformedXMLException("Unterminated attribute value")
        }
        val raw = input.substring(start, pos)
        pos++ // consume closing quote
        return decodeXmlEntities(raw)
    }

    private fun readText(): String {
        val start = pos
        while (pos < length && input[pos] != '<') {
            pos++
        }
        return decodeXmlEntities(input.substring(start, pos))
    }

    private fun readCData(): String {
        pos += 9 // "<![CDATA["
        val endIdx = input.indexOf("]]>", pos)
        if (endIdx < 0) {
            throw MalformedXMLException("Unterminated CDATA section")
        }
        val content = input.substring(pos, endIdx)
        pos = endIdx + 3
        return content
    }

    private fun skipComment() {
        pos += 4 // "<!--"
        val endIdx = input.indexOf("-->", pos)
        if (endIdx < 0) {
            throw MalformedXMLException("Unterminated XML comment")
        }
        pos = endIdx + 3
    }

    private fun skipProcessingInstruction() {
        pos += 2 // "<?"
        val endIdx = input.indexOf("?>", pos)
        if (endIdx < 0) {
            throw MalformedXMLException("Unterminated processing instruction")
        }
        pos = endIdx + 2
    }

    private fun skipDoctype() {
        var depth = 0
        while (pos < length) {
            when (input[pos]) {
                '<' -> depth++
                '>' -> {
                    depth--
                    if (depth == 0) {
                        pos++
                        return
                    }
                }
            }
            pos++
        }
        throw MalformedXMLException("Unterminated DOCTYPE declaration")
    }

    private fun readName(): String {
        val start = pos
        while (pos < length && isNameChar(input[pos])) {
            pos++
        }
        return input.substring(start, pos)
    }

    private fun isNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == ':'

    private fun skipWhitespace() {
        while (pos < length && input[pos].isWhitespace()) {
            pos++
        }
    }

    private fun startsWith(prefix: String): Boolean = input.startsWith(prefix, pos)

    private fun expect(expected: Char) {
        if (pos >= length || input[pos] != expected) {
            throw MalformedXMLException("Expected '$expected' at position $pos")
        }
        pos++
    }
}

internal fun decodeXmlEntities(text: String): String {
    if ('&' !in text) return text
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '&') {
            val semi = text.indexOf(';', i + 1)
            if (semi > i + 1) {
                val entity = text.substring(i + 1, semi)
                val decoded = when {
                    entity == "amp" -> "&"
                    entity == "lt" -> "<"
                    entity == "gt" -> ">"
                    entity == "quot" -> "\""
                    entity == "apos" -> "'"
                    entity.startsWith("#x") || entity.startsWith("#X") -> {
                        entity.substring(2).toIntOrNull(16)?.let { codePointToString(it) }
                    }
                    entity.startsWith("#") -> {
                        entity.substring(1).toIntOrNull(10)?.let { codePointToString(it) }
                    }
                    else -> null
                }
                if (decoded != null) {
                    sb.append(decoded)
                    i = semi + 1
                    continue
                }
            }
        }
        sb.append(c)
        i++
    }
    return sb.toString()
}

private fun codePointToString(codePoint: Int): String? {
    if (codePoint < 0 || codePoint > 0x10FFFF) return null
    return if (codePoint <= 0xFFFF) {
        codePoint.toChar().toString()
    } else {
        val cp = codePoint - 0x10000
        val high = ((cp shr 10) + 0xD800).toChar()
        val low = ((cp and 0x3FF) + 0xDC00).toChar()
        charArrayOf(high, low).concatToString()
    }
}
