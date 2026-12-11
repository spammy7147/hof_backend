package app.spammy.hof.town

import app.spammy.hof.town.common.parser.HofFormParser
import app.spammy.hof.town.common.parser.HofResultParser
import app.spammy.hof.town.fishing.dto.FishingResponse
import app.spammy.hof.town.fishing.dto.TownActionResultResponse
import app.spammy.hof.town.fishing.model.FishingOutcome
import app.spammy.hof.town.fishing.parser.FishingPageParser
import app.spammy.hof.town.pvp.dto.ColosseumShopResponse
import app.spammy.hof.town.pvp.parser.ColosseumParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TownResultContractTest {
    private val formParser = HofFormParser()
    private val resultParser = HofResultParser()
    private val fishingParser = FishingPageParser(formParser)
    private val colosseumParser = ColosseumParser()

    @Test
    fun `결과 래퍼가 없는 낚시 시작과 잡기 응답은 UNKNOWN 대신 구조화된 성공 결과를 반환한다`() {
        val url = "https://hof.zerosic.com/index.php?menu=fishing"
        val waitingHtml = fixture("/fixtures/town/fishing/waiting.html")
        val started = FishingResponse.from(
            fishingParser.parse(waitingHtml, url, formParser.parse(waitingHtml, url), resultParser.parse(waitingHtml)),
        )
        assertEquals(FishingOutcome.STARTED, started.lastOutcome)
        assertEquals("SUCCESS", started.result?.status)
        assertEquals(false, started.result?.refreshRequired)
        assertTrue(started.result?.messages.orEmpty().isNotEmpty())

        val caughtHtml = fixture("/fixtures/town/fishing/caught.html")
        val caught = FishingResponse.from(
            fishingParser.parse(caughtHtml, url, formParser.parse(caughtHtml, url), resultParser.parse(caughtHtml)),
        )
        assertEquals(FishingOutcome.CAUGHT, caught.lastOutcome)
        assertEquals("SUCCESS", caught.result?.status)
        assertEquals(false, caught.result?.refreshRequired)
        assertTrue(caught.result?.items.orEmpty().any { it.name.contains("Rank Fish") })
    }

    @Test
    fun `낚시 도망 응답은 INFORMATIONAL을 반환하고 빈 비정상 HTML은 UNKNOWN을 유지한다`() {
        val url = "https://hof.zerosic.com/index.php?menu=fishing"
        val escapedHtml = """
            <main id="fishing">
              <a href="?menu=createF">낚시 교환소</a><br>
              <span>물고기가 도망쳐 버렸다!</span><br>
              <b>물의 상태</b>
              <p>(오늘의 남은 낚시 횟수 : 15회) 수면이 잔잔하다.</p>
              <form method="post"><input type="submit" name="FStart" value="낚시를 시작한다"></form>
            </main>
        """.trimIndent()
        val escaped = FishingResponse.from(
            fishingParser.parse(escapedHtml, url, formParser.parse(escapedHtml, url), resultParser.parse(escapedHtml)),
        )
        assertEquals(FishingOutcome.ESCAPED, escaped.lastOutcome)
        assertEquals("INFORMATIONAL", escaped.result?.status)
        assertEquals(false, escaped.result?.refreshRequired)

        val brokenHtml = "<html><body><div></div></body></html>"
        val broken = FishingResponse.from(
            fishingParser.parse(brokenHtml, url, formParser.parse(brokenHtml, url), resultParser.parse(brokenHtml)),
        )
        assertEquals("UNKNOWN", broken.result?.status)
        assertEquals(true, broken.result?.refreshRequired)
    }

    @Test
    fun `결과 래퍼가 없는 일반 HOF 본문 메시지는 bare fallback으로 추출하고 비어 있으면 UNKNOWN을 유지한다`() {
        val shopHtml = """
            <html><body>
              <div id="menu2">Funds : $ 950</div>
              <div id="contents">
                <font color="blue">회복 포션 x1을(를) 구입했습니다.</font><br>
                <form method="post"><input type="checkbox" name="item_1" value="1"> $ 50 회복 포션<input type="submit" name="Buy" value="구입"></form>
              </div>
            </body></html>
        """.trimIndent()
        val parsed = resultParser.parseWithBareFallback(
            html = shopHtml,
            base = resultParser.parse(shopHtml),
            signal = Regex("구입|구매|판매|조합|부족|실패|성공|완료"),
        )
        val response = TownActionResultResponse.from(parsed)
        assertEquals("SUCCESS", response.status)
        assertEquals(listOf("회복 포션 x1을(를) 구입했습니다."), response.messages)

        val silentHtml = """
            <html><body>
              <div id="contents">
                <form method="post"><input type="checkbox" name="item_1" value="1"> $ 50 회복 포션<input type="submit" name="Buy" value="구입"></form>
              </div>
            </body></html>
        """.trimIndent()
        val silentParsed = resultParser.parseWithBareFallback(
            html = silentHtml,
            base = resultParser.parse(silentHtml),
            signal = Regex("구입|구매|판매|조합|부족|실패|성공|완료"),
        )
        assertEquals("UNKNOWN", TownActionResultResponse.from(silentParsed).status)
    }

    @Test
    fun `콜로세움 교환소 응답은 품목별 수량 제한과 원본 아이콘을 보존한다`() {
        val url = "https://hof.zerosic.com/index.php?menu=rankshop"
        val html = """
            <html><body>
              <h3>콜로세움 교환소</h3>
              <p>Order of Gladiator x 120 보유중</p>
              <form method="post" action="?menu=rankshop">
                <select name="type">
                  <option value="item" selected>아이템</option>
                </select>
                <table>
                  <tr><td><input type="radio" name="item_no" value="10" onclick="document.getElementById('ItemT').value='item_10'"> $ 100 검투사 포션 x 3</td></tr>
                  <tr><td><img src="./image/icon/armor.png"></td><td>
                    <input type="radio" name="item_no" value="20" onclick="document.getElementById('ItemT').value='item_20'">
                    $ 300 검투사 갑옷
                    <input type="number" name="rowQuantity" min="3" max="7">
                  </td></tr>
                  <tr><td><img src="https://example.com/foreign.png"></td><td>
                    <input type="radio" name="item_no" value="30" onclick="document.getElementById('ItemT').value='item_30'">
                    $ 400 검투사 투구
                    <input type="number" name="otherRowQuantity" min="1" max="80">
                  </td></tr>
                </table>
                <input type="hidden" id="ItemT" name="ItemT" value="">
                <input type="hidden" name="list_type" value="item">
                <input type="number" name="amount" min="2" max="50" value="2">
                <input type="submit" name="Create" value="교환">
              </form>
            </body></html>
        """.trimIndent()
        val response = ColosseumShopResponse.from(colosseumParser.parseShop(html, url, formParser.parse(html, url)))
        assertEquals(listOf("10", "20", "30"), response.items.map { it.id })
        assertEquals(listOf(2 to 50, 3 to 7, 2 to 50), response.items.map { it.minQuantity to it.maxQuantity })
        assertEquals(listOf(null, "https://hof.zerosic.com/image/icon/armor.png", null), response.items.map { it.imageUrl })
        assertTrue(response.items.all { it.selectable })
    }

    private fun fixture(path: String): String =
        requireNotNull(javaClass.getResource(path)) { "Missing fixture: $path" }.readText()
}
