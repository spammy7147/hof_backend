package app.spammy.hof.town.common.parser

import app.spammy.hof.external.parser.HofHtmlParser

import app.spammy.hof.town.common.model.ParsedTownResult
import app.spammy.hof.town.common.model.ParsedTownResultItem
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.springframework.stereotype.Component

private val WHITESPACE_REGEX = Regex("\\s+")

@Component
class HofResultParser {
    fun parse(html: String): ParsedTownResult {
        val document = HofHtmlParser.parse(html)
        document.select("script, style, noscript, header, nav, footer, form").remove()
        document.select("body *")
            .filter { element -> EXCLUDED_TEXT.containsMatchIn(element.ownText()) }
            .forEach(Element::remove)

        val roots = preferredRoots(document.select(RESULT_SELECTORS))
            .ifEmpty { headingScopedRoots(document.select("body *")) }
        val items = roots.flatMap { root ->
            root.select(ITEM_SELECTORS).mapNotNull { item -> cleanText(item.text()).takeIf(String::isNotBlank) }
        }.distinct().take(MAX_ITEMS).map(::ParsedTownResultItem)
        val messages = (roots.mapNotNull { root ->
            val copy = root.clone()
            copy.select(ITEM_SELECTORS).remove()
            cleanText(copy.text()).takeIf(String::isNotBlank)
        }).distinct().take(MAX_MESSAGES)

        return ParsedTownResult(messages = messages, items = items)
    }

    /**
     * 별도 result wrapper 없이 본문 텍스트로만 결과를 출력하는 HOF 응답에서
     * form/메뉴 영역 밖의 짧은 결과 문구를 안전하게 추출한다.
     */
    fun parseWithBareFallback(
        html: String,
        base: ParsedTownResult,
        signal: Regex,
        noise: Regex? = null,
    ): ParsedTownResult {
        if (base.messages.isNotEmpty() || base.items.isNotEmpty()) return base
        val document = HofHtmlParser.parse(html)
        document.select("script, style, noscript, header, nav, footer, form, #menu, #menu2, .menu, .nav").remove()
        document.select("body *")
            .filter { element -> EXCLUDED_TEXT.containsMatchIn(element.ownText()) }
            .forEach(Element::remove)
        val root = document.selectFirst("#contents, main, #content, .content") ?: document.body()
        val messages = extractLines(root)
            .map(::cleanText)
            .filter { line ->
                line.length in 2..MAX_BARE_MESSAGE_LENGTH &&
                    signal.containsMatchIn(line) &&
                    !EXCLUDED_TEXT.containsMatchIn(line) &&
                    (noise == null || !noise.containsMatchIn(line))
            }
            .distinct()
            .take(MAX_MESSAGES)
        return if (messages.isEmpty()) base else base.copy(messages = messages)
    }

    private fun extractLines(root: Element): List<String> {
        val lines = mutableListOf<String>()
        val buffer = StringBuilder()
        fun flush() {
            val normalized = buffer.toString().replace(WHITESPACE_REGEX, " ").trim()
            buffer.clear()
            if (normalized.isNotEmpty()) lines += normalized
        }
        fun visit(node: Node) {
            when (node) {
                is TextNode -> buffer.append(node.text())
                is Element -> when (node.tagName()) {
                    "br", "hr" -> flush()
                    in BLOCK_TAGS -> {
                        flush()
                        node.childNodes().forEach(::visit)
                        flush()
                    }
                    else -> node.childNodes().forEach(::visit)
                }
            }
        }
        root.childNodes().forEach(::visit)
        flush()
        return lines
    }

    private fun preferredRoots(elements: List<Element>): List<Element> {
        val matched = elements.toSet()
        return elements.filter { candidate -> candidate.parents().none(matched::contains) }
    }

    private fun headingScopedRoots(elements: List<Element>): List<Element> {
        val heading = elements.firstOrNull { element ->
            element.tagName() in HEADING_TAGS && RESULT_HEADING.matches(cleanText(element.text()))
        } ?: return emptyList()
        return heading.siblingElements().takeWhile { sibling ->
            sibling.tagName() !in HEADING_TAGS && !EXCLUDED_TEXT.containsMatchIn(sibling.text())
        }
    }

    private fun cleanText(value: String): String {
        val normalized = value
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        val safe = when {
            SENSITIVE_TRANSPORT_MARKER.containsMatchIn(normalized) -> "민감 정보 비공개"
            AUCTION_PARTICIPANT_MARKER.containsMatchIn(normalized) -> "옥션 결과(참여자 정보 비공개)"
            else -> normalized
        }
        return safe.take(MAX_MESSAGE_LENGTH)
    }

    private companion object {
        const val RESULT_SELECTORS = "#result, [data-town-result], .result, .message, .msg, .notice, .success, .error, .warning"
        const val ITEM_SELECTORS = "[data-result-item], .result-item, .item"
        val BLOCK_TAGS = setOf("p", "div", "li", "tr", "td", "th", "section", "article", "h1", "h2", "h3", "h4", "h5", "h6", "legend")
        val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "legend")
        val RESULT_HEADING = Regex("^(결과|Result|처리 결과)$", RegexOption.IGNORE_CASE)
        val EXCLUDED_TEXT = Regex("Copy\\s*Right|UpDate\\s+Manual|GameData\\s+Top", RegexOption.IGNORE_CASE)
        val SENSITIVE_TRANSPORT_MARKER = Regex(
            "PHPSESSID|Set-Cookie|Authorization|\\bBearer\\s+|password|passwd|비밀번호",
            RegexOption.IGNORE_CASE,
        )
        val AUCTION_PARTICIPANT_MARKER = Regex("판매자|입찰자|\\bseller\\b|\\bbidder\\b", RegexOption.IGNORE_CASE)
        const val MAX_MESSAGE_LENGTH = 1_000
        const val MAX_BARE_MESSAGE_LENGTH = 500
        const val MAX_MESSAGES = 20
        const val MAX_ITEMS = 100
    }
}
