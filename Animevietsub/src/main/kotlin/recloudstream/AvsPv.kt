package recloudstream

import android.util.Base64
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Locale

object AvsPv {
    private val pvScriptRegex = Regex(
        """<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)</script>""",
        RegexOption.IGNORE_CASE
    )
    private val innerHtmlRegex = Regex("""(\w+)\.innerHTML\s*=\s*("(?:[^"\\]|\\.)*")\s*;""")
    private val varHeaderRegex = Regex(
        """var\s+(\w+)\s*=\s*document\s*,\s*(\w+)\s*=\s*\1\s*\.\s*createElement\s*\(\s*['"]div['"]\s*\)\s*,\s*(\w+)\s*=\s*(\d+)\s*,\s*(\w+)\s*=\s*(\d+)\s*;"""
    )
    private val tokenMutCallRegex = Regex("""avsToken\s*=\s*\w+\(\s*avsToken\s*,\s*(.+?)\)\s*;""")
    private val lcgStepRegex = Regex("""x\s*=\s*\(\s*x\s*\*\s*(\d+)\s*\)\s*%\s*(\d+)""")

    class PvParseException(message: String) : Exception(message)

    fun computeWithToken(html: String, rawToken: String): Pair<String, String>? {
        return try {
            val script = pvScriptRegex.findAll(html)
                .map { it.groupValues[1] }
                .firstOrNull { it.contains("_avsPv") }
                ?: return null
            interpret(script, rawToken)
        } catch (t: Throwable) {
            println("AVS-PV: không tính được pv native: ${t.javaClass.simpleName} ${t.message}")
            null
        }
    }

    fun compute(html: String): String? = computeWithToken(html, "")?.first

    private fun interpret(script: String, rawToken: String): Pair<String, String> {
        val header = varHeaderRegex.find(script)
            ?: throw PvParseException("không thấy khối 'var A=document,...'")
        val g = header.groupValues
        val docVar = g[1]
        val divVar = g[2]
        val aVar = g[3]
        val aVal = g[4].toLong()
        val bVar = g[5]
        val bVal = g[6].toLong()

        val innerMatch = innerHtmlRegex.find(script)
            ?: throw PvParseException("không thấy innerHTML")
        val inner = unquote(innerMatch.groupValues[2]).replace("\\/", "/")

        val env = HashMap<String, Val>()
        val cssRules = mutableListOf<CssRule>()
        env[docVar] = Val.Doc(cssRules)
        val divEl = parseFragment(inner)
        env[divVar] = Val.Node(divEl, cssRules)
        env[aVar] = Val.Num(aVal)
        env[bVar] = Val.Num(bVal)

        val tail = script.substring(innerMatch.range.last + 1)
        val assignAt = tail.indexOf("window").takeIf { it >= 0 && tail.indexOf("_avsPv", it) >= 0 }
            ?: tail.indexOf("_avsPv")
        if (assignAt < 0) throw PvParseException("không thấy window._avsPv")

        val body = tail.substring(0, assignAt)
        val finalPart = tail.substring(assignAt)
        execBlock(body, env, cssRules)

        val rhs = finalPart.substring(finalPart.indexOf('=') + 1).substringBefore(';')
        val pv = Parser(tokenize(rhs)).parseExpr().invoke(env).asString()

        val patchedToken = if (rawToken.isNotEmpty()) {
            val mutMatch = tokenMutCallRegex.find(finalPart)
            if (mutMatch != null) {
                val seed = num(Parser(tokenize(mutMatch.groupValues[1])).parseExpr().invoke(env))
                val stepMatch = lcgStepRegex.find(finalPart)
                val mult = stepMatch?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 48271L
                val mod = stepMatch?.groupValues?.getOrNull(2)?.toLongOrNull() ?: 2147483647L
                patchTokenJti(rawToken, seed, mult, mod)
            } else {
                rawToken
            }
        } else {
            rawToken
        }
        return pv to patchedToken
    }

    private fun execBlock(src: String, env: HashMap<String, Val>, cssRules: MutableList<CssRule>) {
        for (stmt in splitStatements(src)) {
            val s = stmt.trim()
            if (s.isEmpty()) continue
            val parsed = if (s.startsWith("try{") || s.startsWith("try ") || s.startsWith("try")) {
                parseTryCatch(s)
            } else null

            if (parsed != null) {
                val (tryBody, catchVar, catchBody) = parsed
                try {
                    execBlock(tryBody, env, cssRules)
                } catch (_: Throwable) {
                    if (catchBody.isNotEmpty()) {
                        if (!catchVar.isNullOrEmpty()) {
                            env[catchVar] = Val.Undef
                        }
                        execBlock(catchBody, env, cssRules)
                    }
                }
            } else if (s.startsWith("var ")) {
                for (d in splitTopLevelCommas(s.removePrefix("var ").trim())) {
                    execSimpleStmt(d, env)
                }
            } else {
                execSimpleStmt(s, env)
            }
        }
    }

    private fun execSimpleStmt(stmt: String, env: HashMap<String, Val>) {
        val s = stmt.trim()
        if (s.isEmpty()) return
        val eqIdx = findTopLevelAssign(s)
        if (eqIdx > 0) {
            val lhs = s.substring(0, eqIdx).trim()
            val rhs = s.substring(eqIdx + 1).trim()
            val value = Parser(tokenize(rhs)).parseExpr().invoke(env)
            if (Regex("""^[A-Za-z_$][\w$]*$""").matches(lhs)) {
                env[lhs] = value
                return
            }
            val dot = lhs.lastIndexOf('.')
            if (dot > 0) {
                val targetExpr = lhs.substring(0, dot).trim()
                val prop = lhs.substring(dot + 1).trim()
                val target = Parser(tokenize(targetExpr)).parseExpr().invoke(env)
                if (target is Val.Node) {
                    when (prop) {
                        "className" -> target.el.attr("class", value.asString())
                        "innerHTML" -> {
                            val frag = parseFragment(value.asString().replace("\\/", "/"))
                            target.el.empty()
                            for (child in frag.childNodes().toList()) {
                                target.el.appendChild(child)
                            }
                        }
                    }
                }
            }
            return
        }
        Parser(tokenize(s)).parseExpr().invoke(env)
    }

    private fun findTopLevelAssign(s: String): Int {
        var depth = 0
        var inStr: Char? = null
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (inStr != null) {
                if (c == '\\') {
                    i += 2
                } else {
                    if (c == inStr) inStr = null
                    i++
                }
            } else {
                when (c) {
                    '"', '\'' -> {
                        inStr = c
                        i++
                    }
                    '(', '[' -> {
                        depth++
                        i++
                    }
                    ')', ']' -> {
                        depth--
                        i++
                    }
                    '=' -> {
                        if (depth == 0) {
                            val prev = s.getOrNull(i - 1)
                            val next = s.getOrNull(i + 1)
                            if (prev != '!' && prev != '=' && prev != '<' && prev != '>' && next != '=') {
                                return i
                            }
                        }
                        i++
                    }
                    else -> i++
                }
            }
        }
        return -1
    }

    private fun parseTryCatch(s: String): Triple<String, String?, String>? {
        if (!s.startsWith("try")) return null
        val b1 = s.indexOf('{')
        if (b1 < 0) return null
        val e1 = findMatchingBrace(s, b1)
        if (e1 < 0) return null
        val tryBody = s.substring(b1 + 1, e1)
        val rest = s.substring(e1 + 1).trim()
        if (!rest.startsWith("catch")) return Triple(tryBody, null, "")

        val p1 = rest.indexOf('(')
        val p2 = if (p1 >= 0) rest.indexOf(')', p1) else -1
        val catchVar = if (p1 >= 0 && p2 > p1) rest.substring(p1 + 1, p2).trim() else null
        val b2 = rest.indexOf('{', maxOf(0, p2))
        val e2 = if (b2 >= 0) findMatchingBrace(rest, b2) else -1
        val catchBody = if (b2 >= 0 && e2 > b2) rest.substring(b2 + 1, e2) else ""
        return Triple(tryBody, catchVar, catchBody)
    }

    private fun findMatchingBrace(s: String, openIdx: Int): Int {
        var depth = 0
        var inStr: Char? = null
        var i = openIdx
        while (i < s.length) {
            val c = s[i]
            if (inStr != null) {
                if (c == '\\') {
                    i += 2
                } else {
                    if (c == inStr) inStr = null
                    i++
                }
            } else {
                when (c) {
                    '"', '\'' -> {
                        inStr = c
                        i++
                    }
                    '{' -> {
                        depth++
                        i++
                    }
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                        i++
                    }
                    else -> i++
                }
            }
        }
        return -1
    }

    private fun splitTopLevelCommas(src: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var inStr: Char? = null
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (inStr != null) {
                cur.append(c)
                if (c == '\\' && i + 1 < src.length) {
                    cur.append(src[i + 1])
                    i += 2
                } else {
                    if (c == inStr) inStr = null
                    i++
                }
            } else {
                when (c) {
                    '"', '\'' -> {
                        inStr = c
                        cur.append(c)
                    }
                    '(', '[', '{' -> {
                        depth++
                        cur.append(c)
                    }
                    ')', ']', '}' -> {
                        depth--
                        cur.append(c)
                    }
                    ',' -> if (depth == 0) {
                        out.add(cur.toString())
                        cur.setLength(0)
                    } else {
                        cur.append(c)
                    }
                    else -> cur.append(c)
                }
                i++
            }
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    private fun splitStatements(src: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var parenDepth = 0
        var braceDepth = 0
        var inStr: Char? = null
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (inStr != null) {
                cur.append(c)
                if (c == '\\' && i + 1 < src.length) {
                    cur.append(src[i + 1])
                    i += 2
                } else {
                    if (c == inStr) inStr = null
                    i++
                }
            } else {
                when (c) {
                    '"', '\'' -> {
                        inStr = c
                        cur.append(c)
                    }
                    '(', '[' -> {
                        parenDepth++
                        cur.append(c)
                    }
                    ')', ']' -> {
                        parenDepth--
                        cur.append(c)
                    }
                    ';' -> if (parenDepth == 0 && braceDepth == 0) {
                        out.add(cur.toString())
                        cur.setLength(0)
                    } else {
                        cur.append(c)
                    }
                    '{' -> {
                        braceDepth++
                        cur.append(c)
                    }
                    '}' -> {
                        braceDepth--
                        cur.append(c)
                        if (braceDepth == 0 && parenDepth == 0) {
                            val lookahead = src.substring(i + 1).trimStart()
                            if (!lookahead.startsWith("catch")) {
                                out.add(cur.toString())
                                cur.setLength(0)
                            }
                        }
                    }
                    else -> cur.append(c)
                }
                i++
            }
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    private fun patchTokenJti(token: String, seed: Long, mult: Long, mod: Long): String {
        val p = token.split(".")
        if (p.size != 3) return token
        var q = p[1].replace('-', '+').replace('_', '/')
        while (q.length % 4 != 0) q += '='
        val json = String(Base64.decode(q, Base64.DEFAULT), Charsets.ISO_8859_1)
        val k0 = json.indexOf("\"jti\":\"")
        if (k0 < 0) return token
        val k = k0 + "\"jti\":\"".length
        val e = json.indexOf('"', k)
        if (e < 0) return token

        val hex = "0123456789abcdef"
        val out = StringBuilder(e - k)
        var x = seed
        for (i in k until e) {
            var ch = json[i]
            if ((i - k) % 2 == 1) {
                x = (x * mult) % mod
                val n = hex.indexOf(ch)
                if (n < 0) return token
                ch = hex[((n - (x % 16).toInt()) + 16) % 16]
            }
            out.append(ch)
        }
        val newJson = json.substring(0, k) + out.toString() + json.substring(e)
        val b64 = Base64.encodeToString(
            newJson.toByteArray(Charsets.ISO_8859_1),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
        return "${p[0]}.$b64.${p[2]}"
    }

    private fun unquote(jsString: String): String {
        val body = jsString.substring(1, jsString.length - 1)
        val sb = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                when (val n = body[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < body.length) {
                            val cp = body.substring(i + 2, i + 6).toIntOrNull(16)
                            if (cp != null) {
                                sb.append(cp.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(n)
                        i += 2
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    data class CssRule(val selector: String, val props: Map<String, String>)

    data class BoxMetrics(
        val offsetWidth: Int,
        val offsetHeight: Int,
        val offsetLeft: Int,
        val offsetTop: Int
    )

    private fun parseCssRules(css: String): List<CssRule> {
        val out = mutableListOf<CssRule>()
        val re = Regex("""([^{}]+)\{([^}]+)\}""")
        for (m in re.findAll(css)) {
            val sel = m.groupValues[1].trim()
            val props = HashMap<String, String>()
            for (decl in m.groupValues[2].split(';')) {
                val idx = decl.indexOf(':')
                if (idx > 0) {
                    val k = decl.substring(0, idx).trim().lowercase(Locale.ROOT)
                    val v = decl.substring(idx + 1).trim()
                    props[k] = v
                }
            }
            out.add(CssRule(sel, props))
        }
        return out
    }

    private fun computeBox(el: Element, rules: List<CssRule>): BoxMetrics {
        data class Matched(val spec: Int, val order: Int, val props: Map<String, String>)

        val parentClasses = el.parent()?.className()?.split(Regex("""\s+"""))
            ?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        val elClasses = el.className().split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }.toSet()
        val elTag = el.tagName().lowercase(Locale.ROOT)

        val matched = mutableListOf<Matched>()
        rules.forEachIndexed { order, rule ->
            val parts = rule.selector.trim().split(Regex("""\s+"""))
            val last = parts.last()
            if (parts.size >= 2) {
                val p = parts[0]
                if (p.startsWith(".") && !parentClasses.contains(p.substring(1))) {
                    return@forEachIndexed
                }
            }
            var spec = 0
            val tagPart = Regex("""^([a-zA-Z0-9]+)""").find(last)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            if (tagPart != null && tagPart == elTag) {
                spec += 1
            }
            val clsMatches = Regex("""\.([a-zA-Z0-9_-]+)""").findAll(last).map { it.groupValues[1] }.toList()
            for (cm in clsMatches) {
                if (elClasses.contains(cm)) spec += 100
            }
            if (tagPart != null || clsMatches.isNotEmpty()) {
                matched.add(Matched(spec, order, rule.props))
            }
        }

        matched.sortWith(compareBy<Matched> { it.spec }.thenBy { it.order })
        val style = HashMap<String, String>()
        for (m in matched) style.putAll(m.props)

        fun px(k: String, defaultVal: Int = 0): Int {
            val v = style[k] ?: return defaultVal
            return Regex("""-?\d+(?:\.\d+)?""").find(v)?.value?.toDoubleOrNull()?.toInt() ?: defaultVal
        }

        val w = px("width")
        val h = px("height")
        val pad = px("padding")
        val padL = if (style.containsKey("padding-left")) px("padding-left") else pad
        val padR = if (style.containsKey("padding-right")) px("padding-right") else pad
        val padT = if (style.containsKey("padding-top")) px("padding-top") else pad
        val padB = if (style.containsKey("padding-bottom")) px("padding-bottom") else pad
        val bdr = px("border")
        val bdrL = if (style.containsKey("border-left")) px("border-left") else bdr
        val bdrR = if (style.containsKey("border-right")) px("border-right") else bdr
        val bdrT = if (style.containsKey("border-top")) px("border-top") else bdr
        val bdrB = if (style.containsKey("border-bottom")) px("border-bottom") else bdr
        val boxSizing = style["box-sizing"]?.lowercase(Locale.ROOT) ?: "content-box"

        val offW = if (boxSizing == "border-box") w else w + padL + padR + bdrL + bdrR
        val offH = if (boxSizing == "border-box") h else h + padT + padB + bdrT + bdrB
        return BoxMetrics(offW, offH, px("left"), px("top"))
    }

    private fun parseFragment(html: String): Element = Jsoup.parseBodyFragment(html).body()

    sealed class Val {
        abstract fun asString(): String

        data class Num(val v: Long) : Val() {
            override fun asString(): String = v.toString()
        }

        data class Str(val v: String) : Val() {
            override fun asString(): String = v
        }

        data class Node(val el: Element, val rules: MutableList<CssRule>) : Val() {
            override fun asString(): String = el.outerHtml()
        }

        data class Text(val v: String) : Val() {
            override fun asString(): String = v
        }

        data class CommentVal(val v: String) : Val() {
            override fun asString(): String = v
        }

        data class Nodes(val list: List<org.jsoup.nodes.Node>, val rules: MutableList<CssRule>) : Val() {
            override fun asString(): String = list.joinToString("") { if (it is TextNode) it.text() else "" }
        }

        data class Attrs(val count: Int) : Val() {
            override fun asString(): String = ""
        }

        data class TextNodes(val list: List<Element>) : Val() {
            override fun asString(): String = ""
        }

        class Doc(val rules: MutableList<CssRule>) : Val() {
            val rootEl: Element = Element("html")
            val headEl: Element = Element("head").also { rootEl.appendChild(it) }
            override fun asString(): String = "[object HTMLDocument]"
        }

        object Undef : Val() {
            override fun asString(): String = "undefined"
        }
    }

    private fun isTruthy(v: Val): Boolean = when (v) {
        is Val.Num -> v.v != 0L
        is Val.Str -> v.v.isNotEmpty()
        is Val.Text -> v.v.isNotEmpty()
        is Val.CommentVal -> v.v.isNotEmpty()
        is Val.Undef -> false
        else -> true
    }

    private fun num(v: Val): Long = when (v) {
        is Val.Num -> v.v
        is Val.Str -> v.v.trim().toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun isStringy(v: Val): Boolean = v is Val.Str || v is Val.Text

    private fun str(v: Val?): String? = when (v) {
        is Val.Str -> v.v
        is Val.Text -> v.v
        is Val.Num -> v.v.toString()
        else -> null
    }

    private fun toInt32(v: Long): Int = v.toInt()

    private fun base36(v: Long): String {
        if (v == 0L) return "0"
        val neg = v < 0
        var n = if (neg) -v else v
        val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
        val sb = StringBuilder()
        while (n > 0) {
            sb.append(chars[(n % 36).toInt()])
            n /= 36
        }
        return (if (neg) "-" else "") + sb.reverse()
    }

    private enum class Tk { NUM, STR, ID, OP }
    private data class Token(val kind: Tk, val text: String)

    private fun tokenize(s: String): List<Token> {
        val out = mutableListOf<Token>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() -> {
                    var j = i
                    while (j < s.length && (s[j].isLetterOrDigit() || s[j] == 'x' || s[j] == 'X')) j++
                    out.add(Token(Tk.NUM, s.substring(i, j)))
                    i = j
                }
                c == '"' || c == '\'' -> {
                    var j = i + 1
                    while (j < s.length) {
                        if (s[j] == '\\') j += 2
                        else if (s[j] == c) {
                            j++
                            break
                        } else j++
                    }
                    out.add(Token(Tk.STR, s.substring(i, j)))
                    i = j
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    var j = i
                    while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '_' || s[j] == '$')) j++
                    out.add(Token(Tk.ID, s.substring(i, j)))
                    i = j
                }
                (c == '|' && s.getOrNull(i + 1) == '|') || (c == '&' && s.getOrNull(i + 1) == '&') -> {
                    out.add(Token(Tk.OP, s.substring(i, i + 2)))
                    i += 2
                }
                else -> {
                    out.add(Token(Tk.OP, c.toString()))
                    i++
                }
            }
        }
        return out
    }

    private class Parser(private val t: List<Token>) {
        private var p = 0
        private val levels = listOf(
            listOf("||"),
            listOf("&&"),
            listOf("^"),
            listOf("+", "-"),
            listOf("*", "/", "%")
        )

        private fun peek(off: Int = 0): Token? = t.getOrNull(p + off)
        private fun next(): Token = t[p++]
        private fun isOp(v: String): Boolean = peek()?.let { it.kind == Tk.OP && it.text == v } == true
        private fun expect(v: String) {
            val k = next()
            if (k.text != v) throw PvParseException("cần '$v' nhưng thấy '${k.text}'")
        }

        fun parseExpr(): (HashMap<String, Val>) -> Val = parseBin(0)

        private fun parseBin(lvl: Int): (HashMap<String, Val>) -> Val {
            if (lvl >= levels.size) return parseUnary()
            var left = parseBin(lvl + 1)
            while (true) {
                val k = peek()
                if (k != null && k.kind == Tk.OP && levels[lvl].contains(k.text)) {
                    next()
                    val right = parseBin(lvl + 1)
                    val op = k.text
                    val l = left
                    left = when (op) {
                        "||" -> { env ->
                            val av = l(env)
                            if (isTruthy(av)) av else right(env)
                        }
                        "&&" -> { env ->
                            val av = l(env)
                            if (!isTruthy(av)) av else right(env)
                        }
                        else -> { env ->
                            val av = l(env)
                            val bv = right(env)
                            if (op == "+" && (isStringy(av) || isStringy(bv))) {
                                Val.Str(av.asString() + bv.asString())
                            } else {
                                val a = num(av)
                                val b = num(bv)
                                val r = when (op) {
                                    "+" -> a + b
                                    "-" -> a - b
                                    "*" -> a * b
                                    "/" -> if (b != 0L) a / b else 0L
                                    "%" -> if (b != 0L) a % b else 0L
                                    "^" -> (toInt32(a) xor toInt32(b)).toLong()
                                    else -> 0L
                                }
                                Val.Num(r)
                            }
                        }
                    }
                } else break
            }
            return left
        }

        private fun parseUnary(): (HashMap<String, Val>) -> Val {
            if (isOp("-")) {
                next()
                val inner = parseUnary()
                return { env -> Val.Num(-num(inner(env))) }
            }
            return parsePostfix()
        }

        private fun parsePostfix(): (HashMap<String, Val>) -> Val {
            var e = parsePrimary()
            while (true) {
                when {
                    isOp(".") -> {
                        next()
                        val name = next()
                        if (name.kind != Tk.ID) throw PvParseException("tên thuộc tính không hợp lệ")
                        if (isOp("(")) {
                            next()
                            val args = mutableListOf<(HashMap<String, Val>) -> Val>()
                            if (!isOp(")")) {
                                args.add(parseExpr())
                                while (isOp(",")) {
                                    next()
                                    args.add(parseExpr())
                                }
                            }
                            expect(")")
                            val base = e
                            val prop = name.text
                            e = { env -> call(base(env), prop, args.map { it(env) }, env) }
                        } else {
                            val base = e
                            val prop = name.text
                            e = { env -> member(base(env), prop) }
                        }
                    }
                    isOp("[") -> {
                        next()
                        val idx = parseExpr()
                        expect("]")
                        val base = e
                        e = { env -> index(base(env), idx(env)) }
                    }
                    else -> return e
                }
            }
        }

        private fun parsePrimary(): (HashMap<String, Val>) -> Val {
            val k = next()
            return when (k.kind) {
                Tk.NUM -> {
                    val v = if (k.text.startsWith("0x", true)) {
                        k.text.substring(2).toLong(16)
                    } else {
                        k.text.toLong()
                    }
                    val fn: (HashMap<String, Val>) -> Val = { Val.Num(v) }
                    fn
                }
                Tk.STR -> {
                    val v = unquote(k.text)
                    val fn: (HashMap<String, Val>) -> Val = { Val.Str(v) }
                    fn
                }
                Tk.ID -> {
                    if (isOp("(")) {
                        next()
                        val args = mutableListOf<(HashMap<String, Val>) -> Val>()
                        if (!isOp(")")) {
                            args.add(parseExpr())
                            while (isOp(",")) {
                                next()
                                args.add(parseExpr())
                            }
                        }
                        expect(")")
                        val fnName = k.text
                        { env -> call(Val.Undef, fnName, args.map { it(env) }, env, bare = true) }
                    } else {
                        val name = k.text
                        { env -> env[name] ?: builtin(name, env) }
                    }
                }
                else -> {
                    if (k.text == "(") {
                        val e = parseExpr()
                        expect(")")
                        e
                    } else {
                        throw PvParseException("token lạ '${k.text}'")
                    }
                }
            }
        }
    }

    private fun builtin(name: String, env: HashMap<String, Val>): Val = when (name) {
        "undefined" -> Val.Undef
        "document", "window" -> env.values.firstOrNull { it is Val.Doc } ?: Val.Doc(mutableListOf())
        else -> throw PvParseException("biến lạ '$name'")
    }

    private fun member(o: Val, name: String): Val = when (name) {
        "offsetTop" -> if (o is Val.Node) Val.Num(computeBox(o.el, o.rules).offsetTop.toLong()) else Val.Num(0)
        "offsetLeft" -> if (o is Val.Node) Val.Num(computeBox(o.el, o.rules).offsetLeft.toLong()) else Val.Num(0)
        "offsetHeight" -> if (o is Val.Node) Val.Num(computeBox(o.el, o.rules).offsetHeight.toLong()) else Val.Num(0)
        "offsetWidth" -> if (o is Val.Node) Val.Num(computeBox(o.el, o.rules).offsetWidth.toLong()) else Val.Num(0)
        "length" -> when (o) {
            is Val.Nodes -> Val.Num(o.list.size.toLong())
            is Val.TextNodes -> Val.Num(o.list.size.toLong())
            is Val.Attrs -> Val.Num(o.count.toLong())
            is Val.Str -> Val.Num(o.v.length.toLong())
            else -> Val.Num(0)
        }
        "innerHTML" -> if (o is Val.Node) Val.Str(o.el.html()) else Val.Str("")
        "className" -> if (o is Val.Node) Val.Str(o.el.className()) else Val.Str("")
        "textContent" -> when (o) {
            is Val.Node -> Val.Str(o.el.text())
            is Val.Text -> Val.Str(o.v)
            is Val.CommentVal -> Val.Str(o.v)
            else -> Val.Str("")
        }
        "childElementCount" -> if (o is Val.Node) Val.Num(o.el.childrenSize().toLong()) else Val.Num(0)
        "attributes" -> if (o is Val.Node) Val.Attrs(o.el.attributesSize()) else Val.Attrs(0)
        "nodeValue" -> when (o) {
            is Val.Text -> Val.Str(o.v)
            is Val.CommentVal -> Val.Str(o.v)
            is Val.Node -> Val.Str(o.el.ownText())
            else -> Val.Undef
        }
        "tagName", "nodeName" -> when (o) {
            is Val.Node -> Val.Str(o.el.tagName().uppercase(Locale.ROOT))
            is Val.Text -> if (name == "nodeName") Val.Str("#text") else Val.Undef
            is Val.CommentVal -> if (name == "nodeName") Val.Str("#comment") else Val.Undef
            else -> Val.Undef
        }
        "firstChild" -> {
            val rules = when (o) {
                is Val.Node -> o.rules
                is Val.Nodes -> o.rules
                else -> mutableListOf()
            }
            val n: Node? = when (o) {
                is Val.Node -> if (o.el.childNodeSize() > 0) o.el.childNode(0) else null
                is Val.Nodes -> o.list.firstOrNull()
                else -> null
            }
            when (n) {
                is TextNode -> Val.Text(n.wholeText)
                is Comment -> Val.CommentVal(n.data)
                is Element -> Val.Node(n, rules)
                else -> Val.Undef
            }
        }
        "childNodes" -> when (o) {
            is Val.Node -> Val.Nodes(o.el.childNodes(), o.rules)
            is Val.Doc -> Val.Nodes(emptyList(), o.rules)
            else -> Val.Nodes(emptyList(), mutableListOf())
        }
        "documentElement" -> if (o is Val.Doc) Val.Node(o.rootEl, o.rules) else Val.Undef
        "children" -> if (o is Val.Node) Val.Nodes(o.el.children().toList(), o.rules) else Val.Nodes(emptyList(), mutableListOf())
        else -> throw PvParseException("thuộc tính lạ '$name'")
    }

    private fun index(o: Val, i: Val): Val {
        val n = num(i).toInt()
        if (o !is Val.Nodes) throw PvParseException("không index được")
        return when (val node = o.list.getOrNull(n)) {
            is TextNode -> Val.Text(node.wholeText)
            is Comment -> Val.CommentVal(node.data)
            is Element -> Val.Node(node, o.rules)
            else -> Val.Undef
        }
    }

    private fun call(
        o: Val,
        name: String,
        args: List<Val>,
        env: HashMap<String, Val>,
        bare: Boolean = false
    ): Val {
        if (bare) {
            return when (name) {
                "String" -> Val.Str(args.firstOrNull()?.asString() ?: "")
                "parseInt" -> Val.Num(str(args.firstOrNull())?.trim()?.toLongOrNull() ?: 0L)
                else -> throw PvParseException("hàm lạ '$name'")
            }
        }

        if (o is Val.Doc) {
            return when (name) {
                "getElementsByTagName" -> {
                    val tag = (str(args.firstOrNull()) ?: "").lowercase(Locale.ROOT)
                    val list = when (tag) {
                        "head" -> listOf(o.headEl)
                        "*" -> o.rootEl.allElements.filter { it !== o.rootEl }
                        else -> o.rootEl.getElementsByTag(tag).filter { it !== o.rootEl }
                    }
                    Val.Nodes(list, o.rules)
                }
                "createTextNode" -> Val.Text(str(args.firstOrNull()) ?: "")
                "createElement" -> Val.Node(Element(str(args.firstOrNull()) ?: "div"), o.rules)
                else -> throw PvParseException("document.$name")
            }
        }

        if (o is Val.Node) {
            return when (name) {
                "appendChild" -> {
                    val child = args.firstOrNull() ?: return Val.Undef
                    if (child is Val.Text && o.el.tagName().equals("style", ignoreCase = true)) {
                        o.rules.addAll(parseCssRules(child.v))
                        child
                    } else if (child is Val.Node) {
                        o.el.appendChild(child.el)
                        child
                    } else child
                }
                "getElementsByTagName" -> {
                    val tag = str(args.firstOrNull()) ?: ""
                    val list = if (tag == "*") o.el.allElements else o.el.getElementsByTag(tag)
                    Val.Nodes(list.filter { it !== o.el }, o.rules)
                }
                "removeChild" -> args.firstOrNull() ?: Val.Undef
                "getAttribute" -> {
                    val key = str(args.firstOrNull()) ?: ""
                    Val.Str(if (o.el.hasAttr(key)) o.el.attr(key) else "")
                }
                "querySelectorAll" -> {
                    val sel = str(args.firstOrNull()) ?: ""
                    Val.Nodes(o.el.select(sel).filter { it !== o.el }, o.rules)
                }
                "getAttributeNode" -> Val.Undef
                else -> throw PvParseException("element.$name")
            }
        }

        if (o is Val.Num) {
            return when (name) {
                "toString" -> {
                    val radix = if (args.isEmpty()) 10 else num(args[0]).toInt()
                    Val.Str(if (radix == 36) base36(o.v) else o.v.toString())
                }
                "charCodeAt" -> throw PvParseException("charCodeAt trên số")
                else -> throw PvParseException("number.$name")
            }
        }

        if (o is Val.Str) {
            return when (name) {
                "charCodeAt" -> {
                    val idx = if (args.isEmpty()) 0 else num(args[0]).toInt()
                    if (idx in o.v.indices) Val.Num(o.v[idx].code.toLong()) else Val.Undef
                }
                "toString" -> Val.Str(o.v)
                else -> throw PvParseException("string.$name")
            }
        }

        throw PvParseException("không gọi được '$name'")
    }
}
