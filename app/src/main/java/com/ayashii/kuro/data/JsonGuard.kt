package com.ayashii.kuro.data

import org.json.JSONObject

/* Shared guard for handing untrusted text to org.json, whose parser
   recurses once per nesting level: a deeply nested body (well within the
   callers' byte caps) overflows the stack, and StackOverflowError is an
   Error, so the usual catch (Exception) does not stop the crash. Its
   byte caps likewise still admit ~1.3M empty objects in 4 MB, each
   becoming a JSONObject/HashMap, so DOM size needs its own budget.

   API for other call sites:
   - depthExceeds(text, maxDepth): pre-parse nesting scan, cap 128.
   - nodeCountExceeds(text, maxNodes): pre-parse node-budget scan; the
     caller picks the budget sized for its payload.
   - exceeds(text, maxDepth, maxNodes): both budgets in the one scan;
     exactly depthExceeds(text, maxDepth) || nodeCountExceeds(text,
     maxNodes), without walking the text twice.
   - parseObjectOrNull(text, maxDepth): depth check + JSONObject(text),
     returning null on over-nesting, parse failure, or StackOverflowError.

   Neither scan bounds input length; callers still need their own byte
   caps. Both scans share the one lexer below, so their view of what is
   string/comment content can never drift apart. */
object JsonGuard {

    const val MAX_JSON_DEPTH = 128

    fun depthExceeds(text: String, maxDepth: Int = MAX_JSON_DEPTH): Boolean =
        scanExceeds(text, maxDepth = maxDepth, maxNodes = null)

    /* Counts value starts (objects, arrays, strings, scalars) outside
       string literals and comments, bounding the DOM node count before
       JSONObject/JSONArray is constructed. */
    fun nodeCountExceeds(text: String, maxNodes: Int): Boolean =
        scanExceeds(text, maxDepth = null, maxNodes = maxNodes)

    /* Both budgets in a single scanExceeds pass. The lexer state and
       the two counters are independent of which limits are set, so
       this is exactly the OR of the two single-budget scans above. */
    fun exceeds(text: String, maxDepth: Int, maxNodes: Int): Boolean =
        scanExceeds(text, maxDepth = maxDepth, maxNodes = maxNodes)

    /* Brackets and value starts inside strings and comments don't
       count. org.json is lenient: it accepts single-quoted and
       unquoted strings, //, # and block comments, ';' separators and
       '=' / '=>' key-value separators, so a quote inside a
       single-quoted string or a comment must not flip the scanner's
       state and hide real nesting or nodes from the count (the old
       per-source scanners only knew double quotes, so e.g.
       {'a':'"'} followed by a node flood scanned as one string).
       Counting mirrors that leniency: ';' / '=' separate values like
       ',' / ':' ('>' only as the second half of an immediately
       adjacent '=>'), an empty array slot ([,,]) counts as the
       null node org.json materializes for it, and an empty object
       value ({"k":,} / {"k":}) counts as the empty-string node
       org.json materializes there (run-3 finding 28: without this,
       {"k1":,"k2":,...} built roughly twice the budgeted DOM).

       Unquoted literals are the sharp edge: org.json reads one until
       a delimiter ({}[]/\:,=;# or whitespace), so a quote in the
       middle of a literal is literal text, not a string opener --
       {"a":[x",{},{},...,"y"]} is a node flood, not one long string.
       A quote therefore only opens a string at a value start (start
       of input or right after a separator/opening bracket), exactly
       where org.json's nextValue would see it; anywhere else it
       starts/continues a literal, and brackets after it still count.
       Strict JSON has quotes only at value starts and no unquoted
       literals, so legitimate payloads count exactly as before. */
    private fun scanExceeds(text: String, maxDepth: Int?, maxNodes: Int?): Boolean {
        var depth = 0
        var nodes = 0
        var quote: Char? = null
        var escaped = false
        var inLineComment = false
        var inBlockComment = false
        var inLiteral = false
        var blockCommentPrev = '\u0000'
        var prevSignificant = '\u0000'
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inLiteral) {
                /* Literal text runs until an org.json delimiter; the
                   delimiter itself is reprocessed below (a ',' really
                   separates, a '#' really starts a comment, a '{'
                   really counts). Quotes and '>' inside are text. */
                if (c > ' ' && c != '{' && c != '}' && c != '[' && c != ']' &&
                    c != '/' && c != '\\' && c != ':' && c != ',' &&
                    c != '=' && c != ';' && c != '#'
                ) {
                    i++
                    continue
                }
                inLiteral = false
            }
            when {
                quote != null -> when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == quote -> {
                        quote = null
                        prevSignificant = '"'
                    }
                }
                inLineComment -> if (c == '\n' || c == '\r') inLineComment = false
                inBlockComment -> {
                    if (blockCommentPrev == '*' && c == '/') inBlockComment = false
                    blockCommentPrev = c
                }
                (c == '"' || c == '\'') &&
                    (prevSignificant == '\u0000' || prevSignificant == '{' ||
                        prevSignificant == '[' || prevSignificant == ',' ||
                        prevSignificant == ':' || prevSignificant == ';' ||
                        prevSignificant == '=' || prevSignificant == '>') -> {
                    quote = c
                    escaped = false
                    if (maxNodes != null && ++nodes > maxNodes) return true
                }
                c == '#' -> inLineComment = true
                c == '/' && i + 1 < text.length &&
                    (text[i + 1] == '/' || text[i + 1] == '*') -> {
                    // Consume the second character too: the star of a
                    // slash-star opener must not pair with a following
                    // slash to close the comment early (a slash-star-slash
                    // sequence is one comment to org.json, quote and all).
                    // Comments are whitespace-equivalent, so
                    // prevSignificant is left untouched.
                    if (text[i + 1] == '/') {
                        inLineComment = true
                    } else {
                        inBlockComment = true
                        blockCommentPrev = '\u0000'
                    }
                    i++
                }
                c == '{' || c == '[' -> {
                    if (maxDepth != null && ++depth > maxDepth) return true
                    if (maxNodes != null && ++nodes > maxNodes) return true
                    prevSignificant = c
                }
                c == '}' || c == ']' -> {
                    /* Empty object value ({"k":} / {"k"=} / {"k"=>}):
                       org.json materializes an empty-string node, so
                       count it. A normal value leaves prevSignificant
                       as '"' / 'x' / '}' / ']', never ':' / '=' / '>',
                       so legitimate payloads are not overcounted. */
                    if (c == '}' &&
                        (prevSignificant == ':' || prevSignificant == '=' ||
                            prevSignificant == '>') &&
                        maxNodes != null && ++nodes > maxNodes
                    ) return true
                    if (depth > 0) depth--
                    prevSignificant = c
                }
                c == ',' || c == ';' -> {
                    /* Empty array slot ([,,]) and empty object value
                       ({"k":,}) both materialize a node in org.json. */
                    if ((prevSignificant == '[' || prevSignificant == ',' ||
                            prevSignificant == ';' || prevSignificant == ':' ||
                            prevSignificant == '=' || prevSignificant == '>') &&
                        maxNodes != null && ++nodes > maxNodes
                    ) return true
                    prevSignificant = c
                }
                c == ':' || c == '=' -> prevSignificant = c
                /* '>' separates only as the second half of '=>', and
                   org.json only recognizes that when the '>' directly
                   abuts the '=': prevSignificant alone survives
                   whitespace and comments, so '= >"' (or
                   '= /*c*/ >"') would wrongly look like '=>' and the
                   quote would open a string hiding real nesting,
                   where org.json reads '>"' as unquoted-literal text.
                   A bare '>' is literal text there, so [a>"..."] must
                   not open a string either. (A quote after
                   '= /*c*/ "' is still a value start: prevSignificant
                   stays '=' across the comment.) */
                c == '>' && prevSignificant == '=' &&
                    i > 0 && text[i - 1] == '=' -> prevSignificant = c
                /* org.json's nextClean skips everything <= ' '; other
                   Unicode spaces are literal text there, not space. */
                c <= ' ' -> Unit
                else -> {
                    /* Unquoted literal (number/true/false/null/bare
                       token, or a quote that is not at a value start):
                       only its first character starts a new node, and
                       the rest is consumed by the inLiteral state
                       above until a delimiter. */
                    if ((prevSignificant == '\u0000' || prevSignificant == '{' ||
                            prevSignificant == '[' || prevSignificant == ',' ||
                            prevSignificant == ':' || prevSignificant == ';' ||
                            prevSignificant == '=' || prevSignificant == '>') &&
                        maxNodes != null && ++nodes > maxNodes
                    ) return true
                    inLiteral = true
                    prevSignificant = 'x'
                }
            }
            i++
        }
        return false
    }

    fun parseObjectOrNull(text: String, maxDepth: Int = MAX_JSON_DEPTH): JSONObject? {
        if (depthExceeds(text, maxDepth)) return null
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            /* Defense in depth: the scan above should already have
               rejected anything deep enough to overflow. */
            null
        }
    }
}
