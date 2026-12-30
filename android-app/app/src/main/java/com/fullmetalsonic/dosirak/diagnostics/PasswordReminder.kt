package com.fullmetalsonic.dosirak.diagnostics

enum class ReminderSurface { RESPONSE, WEB_ALERT, WEB_CONFIRM, WEB_DOCUMENT }

/** Nearby syntax is evidence only. No handler, raw label, field value or URL is retained. */
data class PasswordReminder(
    val surface: ReminderSurface, val exactDelayText: Boolean, val mentions90Days: Boolean,
    val button: Boolean, val link: Boolean, val formPost: Boolean, val inlineHandler: Boolean,
    val confirmCall: Boolean, val ajaxCall: Boolean, val navigation: Boolean, val truncated: Boolean
) {
    companion object {
        private const val LIMIT = 131072
        private val days = Regex("""90\s{0,8}일""")
        private val change = Regex("""(?:비밀\s{0,4}번호|패스워드).{0,32}(?:변경|교체)""")
        private val post = Regex("""<form\b[^>]{0,512}\bmethod\s*=\s*["']?post\b""", RegexOption.IGNORE_CASE)
        private val tags = Regex("""<[^>]{1,128}>""")
        private val spaces = Regex("""[\s\u00a0]+""")

        internal fun detect(raw: String, surface: ReminderSurface): PasswordReminder? {
            val text = if (raw.length <= LIMIT) raw else {
                val marker = raw.indexOf("90일").takeIf { it >= 0 } ?: raw.indexOf("비밀번호")
                val start = (marker - LIMIT / 2).coerceIn(0, raw.length - LIMIT)
                raw.substring(start, start + LIMIT)
            }
            if ("90일" !in text && "비밀" !in text && "패스워드" !in text) return null
            if ("변경" !in text && "교체" !in text) return null
            val plain = spaces.replace(tags.replace(text, " ").replace("&nbsp;", " "), " ")
            val delay = "90일 뒤에 변경하기" in plain || "90일 뒤에 변경하기" in text
            val ninety = days.containsMatchIn(plain)
            if (!delay) {
                val match = change.find(plain) ?: return null
                val context = plain.substring((match.range.first - 96).coerceAtLeast(0),
                    (match.range.last + 128).coerceAtMost(plain.length))
                if (!days.containsMatchIn(context) &&
                    listOf("나중에", "다음에", "연기", "주기적", "기한", "경과", "만료").none(context::contains)) return null
            }
            val at = days.find(text)?.range?.first ?: text.indexOf("비밀").coerceAtLeast(0)
            val near = text.substring((at - 2048).coerceAtLeast(0), (at + 2048).coerceAtMost(text.length)).lowercase()
            return PasswordReminder(surface, delay, ninety || delay,
                button = "<button" in near || "type=\"button\"" in near || "type='button'" in near,
                link = "<a " in near, formPost = post.containsMatchIn(near), inlineHandler = "onclick" in near,
                confirmCall = "confirm(" in near, ajaxCall = listOf(".ajax(", "fetch(", ".post(", "xmlhttprequest").any(near::contains),
                navigation = "location" in near, truncated = raw.length > LIMIT)
        }
    }
}
