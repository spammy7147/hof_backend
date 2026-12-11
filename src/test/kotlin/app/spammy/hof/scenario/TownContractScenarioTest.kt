package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import jakarta.persistence.EntityManager
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate

class TownContractScenarioTest(
    @Autowired private val entities: EntityManager,
    @Autowired private val transaction: TransactionTemplate,
    @Autowired private val tokens: JwtTokenService,
) : ScenarioTestSupport() {
    private var accountId: Long = 0

    @BeforeEach
    fun setupAccount() {
        accountId = requireNotNull(transaction.execute {
            val now = Instant.parse("2026-12-11T00:00:00Z")
            val loginId = "town-contract"
            val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
                .also(entities::persist)
            entities.persist(
                HofCookieEntity(
                    account = account,
                    name = "PHPSESSID",
                    value = "town-scenario",
                    updatedAt = now,
                ),
            )
            entities.persist(
                HofCookieEntity(
                    account = account,
                    name = "NO",
                    value = "77",
                    updatedAt = now,
                ),
            )
            entities.flush()
            requireNotNull(account.id)
        })
    }

    @Test
    fun `낚시 START CATCH STATUS FILTER는 결과 래퍼가 없어도 UNKNOWN 잠금을 일으키지 않는다`() {
        val waitingHtml = fixture("/fixtures/town/fishing/waiting.html")
        val caughtHtml = fixture("/fixtures/town/fishing/caught.html")
        val resetHtml = fixture("/fixtures/town/fishing/reset.html")
        val statusHtml = """
            <!doctype html><html><body>
            <p>(오늘의 남은 낚시 횟수 : 17회)</p>
            <form method="post"><input type="submit" name="FCatch" value="낚는다"></form>
            <form method="post"><input type="submit" name="do" value="상태를 본다"></form>
            <form method="post"><input type="submit" name="do" value="거른다"></form>
            </body></html>
        """.trimIndent()

        var fishingState = resetHtml
        hofGateway.routeTo { _, req, _ ->
            when {
                req.url.endsWith("?hunt") ->
                    HofHttpResponse(
                        200,
                        req.url,
                        """<div id="contents"><div id="mapgroup1"><a href="index.php?common=0001">일반 맵</a></div></div>
                           <div id="foot"><h5>Copy Right fixture</h5><h6>H.O.F Korean Ver fixture</h6><img src="image/zerohof.gif"></div>""",
                        emptyMap(),
                    )
                req.method == HofHttpMethod.GET && req.url.contains("menu=fishing") ->
                    HofHttpResponse(200, req.url, fishingState, emptyMap())
                req.method == HofHttpMethod.POST && req.url.contains("menu=fishing") && "FStart" in req.formFields -> {
                    fishingState = waitingHtml
                    HofHttpResponse(200, req.url, waitingHtml, emptyMap())
                }
                req.method == HofHttpMethod.POST && req.url.contains("menu=fishing") && req.formFields["do"] == "상태를 본다" -> {
                    fishingState = statusHtml
                    HofHttpResponse(200, req.url, statusHtml, emptyMap())
                }
                req.method == HofHttpMethod.POST && req.url.contains("menu=fishing") && req.formFields["do"] == "거른다" -> {
                    fishingState = statusHtml
                    HofHttpResponse(200, req.url, statusHtml, emptyMap())
                }
                req.method == HofHttpMethod.POST && req.url.contains("menu=fishing") && "FCatch" in req.formFields -> {
                    fishingState = caughtHtml
                    HofHttpResponse(200, req.url, caughtHtml, emptyMap())
                }
                else -> HofHttpResponse(200, req.url, "<html><body></body></html>", emptyMap())
            }
        }

        postAuthed("/api/town/fishing/actions/START")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))

        postAuthed("/api/town/fishing/actions/STATUS")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("INFORMATIONAL"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))

        postAuthed("/api/town/fishing/actions/FILTER")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("INFORMATIONAL"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))

        postAuthed("/api/town/fishing/actions/CATCH")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))
    }

    @Test
    fun `옥션 출품 준비는 정상 폼 로드 시 UNKNOWN을 반환하지 않고 입찰 bare 텍스트 결과를 확인한다`() {
        val browseHtml = """
            <html><body><div id="contents">
              <table>
                <tr><td>101</td><td>seller</td><td>$ 500</td><td>철검 (weapon) x 1</td><td>1h</td><td>-</td></tr>
              </table>
              <form method="post" action="?menu=auction">
                <input type="text" name="ArticleNo" value="">
                <input type="text" name="BidPrice" value="">
                <input type="submit" value="입찰">
              </form>
              <form method="post" action="?menu=auction">
                <input type="submit" name="ExhibitItemForm" value="출품하기">
              </form>
            </div></body></html>
        """.trimIndent()
        val exhibitHtml = """
            <html><body><div id="contents">
              <form method="post" action="?menu=auction">
                <input type="radio" name="item_no" value="55"> 강철 방패 x 2
                <select name="ExhibitTime"><option value="24">24시간</option></select>
                <input type="text" name="Amount" value="1">
                <input type="text" name="StartPrice" value="100">
                <input type="text" name="Comment" value="">
                <input type="submit" name="PutAuction" value="출품">
              </form>
            </div></body></html>
        """.trimIndent()
        val bidResultHtml = """
            <html><body><div id="contents">
              <font color="blue">No.101 매물에 $ 600으로 입찰했습니다.</font><br>
              $browseHtml
            </div></body></html>
        """.trimIndent()

        hofGateway.routeTo { _, req, _ ->
            when {
                req.method == HofHttpMethod.GET && req.url.contains("menu=auction") ->
                    HofHttpResponse(200, req.url, browseHtml, emptyMap())
                req.method == HofHttpMethod.POST && "ExhibitItemForm" in req.formFields ->
                    HofHttpResponse(200, req.url, exhibitHtml, emptyMap())
                req.method == HofHttpMethod.POST && "BidPrice" in req.formFields ->
                    HofHttpResponse(200, req.url, bidResultHtml, emptyMap())
                else -> error("unexpected auction request: ${req.method} ${req.url} ${req.formFields}")
            }
        }

        val browse = mapper.readTree(
            getAuthed("/api/town/auction").andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        val exhibitEntryActionId = browse["capabilities"]["exhibitEntryActionId"].asString()
        val bidActionId = browse["capabilities"]["bidActionId"].asString()

        val openExhibit = mapper.readTree(
            postAuthed("/api/town/auction/exhibit/open", """{"actionId":"$exhibitEntryActionId"}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andReturn().response.contentAsByteArray,
        )
        assertNotEquals("UNKNOWN", openExhibit["result"]?.get("status")?.asString())

        postAuthed(
            "/api/town/auction/bid",
            """{"actionId":"$bidActionId","listingId":"101","bidPrice":600}""",
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
    }

    @Test
    fun `콜로세움 팀 저장과 도전은 결과 래퍼 없이도 SUCCESS를 반환하고 battleResult를 보존한다`() {
        fun teamHtml(checked: Boolean) = """
            <html><body><div id="contents">
              <form method="post" action="?menu=rank">
                <table>
                  ${(1..5).joinToString("") { i ->
                    """<tr><td><input type="checkbox" name="char_$i" value="1"${if (checked) " checked" else ""}> 기사$i</td></tr>"""
                  }}
                </table>
                <input type="submit" name="SetRankTeam" value="팀 저장">
              </form>
              <form method="post" action="?menu=rank">
                <input type="submit" name="ChallengeRank" value="challenge!">
              </form>
            </div></body></html>
        """.trimIndent()
        val battleResultHtml = """
            <html><body><div id="contents">
              <span>아군 팀은 승리했다!</span>
              <p>3 turns</p>
              <p>Order of Gladiator 5개를 획득했다!</p>
            </div></body></html>
        """.trimIndent()

        var teamSaved = false
        hofGateway.routeTo { _, req, _ ->
            when {
                req.method == HofHttpMethod.GET && req.url.contains("menu=rank") ->
                    HofHttpResponse(200, req.url, teamHtml(teamSaved), emptyMap())
                req.method == HofHttpMethod.POST && "SetRankTeam" in req.formFields -> {
                    teamSaved = true
                    HofHttpResponse(200, req.url, teamHtml(true), emptyMap())
                }
                req.method == HofHttpMethod.POST && "ChallengeRank" in req.formFields ->
                    HofHttpResponse(200, req.url, battleResultHtml, emptyMap())
                else -> error("unexpected colosseum request: ${req.method} ${req.url}")
            }
        }

        val ids = (1..5).joinToString(",") { "\"fighter-$it\"" }
        postAuthed("/api/town/pvp/colosseum/team", """{"fighterCandidateIds":[$ids]}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))

        postAuthed("/api/town/pvp/colosseum/challenge", "{}")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))
            .andExpect(jsonPath("$.battleResult.summary").value("아군 팀은 승리했다!"))
    }

    @Test
    fun `상점 구매는 bare 텍스트와 Funds 감소로 성공을 확인하고 진정한 무응답만 UNKNOWN을 유지한다`() {
        fun shopPage(funds: Int, banner: String = "") = """
            <html><body>
              <div id="menu2"><table><tr><td>테스터</td><td>Funds : $ $funds</td></tr></table></div>
              <div id="contents">
                $banner
                <form method="post" action="?menu=buy">
                  <table>
                    <tr><td><input type="checkbox" name="item_1" value="1"> $ 50 회복 포션 (useitem)</td></tr>
                  </table>
                  <input type="submit" name="Buy" value="구입">
                </form>
              </div>
            </body></html>
        """.trimIndent()

        var mode = "bare"
        hofGateway.routeTo { _, req, _ ->
            when {
                req.method == HofHttpMethod.GET && req.url.contains("menu=buy") ->
                    HofHttpResponse(200, req.url, shopPage(1000), emptyMap())
                req.method == HofHttpMethod.POST && req.url.contains("menu=buy") -> when (mode) {
                    "bare" -> HofHttpResponse(200, req.url, shopPage(950, "<font color=\"blue\">회복 포션 x1을(를) 구입했습니다.</font><br>"), emptyMap())
                    "funds" -> HofHttpResponse(200, req.url, shopPage(950), emptyMap())
                    else -> HofHttpResponse(200, req.url, shopPage(1000), emptyMap())
                }
                else -> error("unexpected shop request: ${req.method} ${req.url}")
            }
        }

        val catalog = mapper.readTree(
            getAuthed("/api/town/shops/general").andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        val itemId = catalog["items"][0]["id"].asString()
        val body = """{"items":[{"itemId":"$itemId","quantity":1}]}"""

        mode = "bare"
        postAuthed("/api/town/shops/general/purchase", body)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))

        mode = "funds"
        postAuthed("/api/town/shops/general/purchase", body)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))

        mode = "silent-unchanged"
        postAuthed("/api/town/shops/general/purchase", body)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("UNKNOWN"))
            .andExpect(jsonPath("$.result.refreshRequired").value(true))
    }

    @Test
    fun `소울 에코 조회는 기본 분류와 선택 가능한 원본 분류별 레시피를 반환한다`() {
        val categories = mapOf("weapon" to "무기", "armor" to "방어구", "special:card" to "특수 카드")
        fun soulEchoHtml(selected: String) = """
            <html><body><div id="contents">
              <select name="type"><option value="unrelated" selected>별도 검색</option></select>
              <form method="post" action="?menu=soulecho">
                <select name="type">
                  ${categories.entries.joinToString("") { (value, label) ->
                      """<option value="$value"${if (selected == value) " selected" else ""}>$label</option>"""
                  }}
                  <optgroup label="미개방" disabled><option value="locked">잠긴 분류</option></optgroup>
                </select>
                <table>
                  ${if (selected == "special:card") "" else """
                    <tr><td><input type="radio" name="ItemNo" value="10"> ${categories.getValue(selected)} 에코 / $ 500</td></tr>
                    <tr><td><input type="radio" name="ItemNo" value="11"> ${categories.getValue(selected)} 에코 / $ 500</td></tr>
                  """}
                </table>
                <input type="submit" name="Create" value="융합">
              </form>
            </div></body></html>
        """.trimIndent()

        val transitions = mutableListOf<String>()
        hofGateway.routeTo { _, req, _ ->
            when {
                req.method == HofHttpMethod.GET && req.url.contains("menu=soulecho") ->
                    HofHttpResponse(200, req.url, soulEchoHtml("weapon"), emptyMap())
                req.method == HofHttpMethod.POST && req.url.contains("menu=soulecho") -> {
                    assertEquals(setOf("type"), req.formFields.keys)
                    val category = req.formFields.getValue("type")
                    transitions += category
                    HofHttpResponse(200, req.url, soulEchoHtml(category), emptyMap())
                }
                else -> error("unexpected soul echo request: ${req.method} ${req.url} ${req.formFields}")
            }
        }

        getAuthed("/api/town/cards/soul-echo")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.currentCategoryId").value("type:weapon"))
            .andExpect(jsonPath("$.categories.length()").value(3))
            .andExpect(jsonPath("$.categories[0].id").value("type:weapon"))
            .andExpect(jsonPath("$.categories[1].id").value("type:armor"))
            .andExpect(jsonPath("$.categories[2].id").value("type:special:card"))

        getAuthed("/api/town/cards/soul-echo?categoryCandidateId=type:armor")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.currentCategoryId").value("type:armor"))
            .andExpect(jsonPath("$.recipes.length()").value(2))
            .andExpect(jsonPath("$.recipes[0].id").value("10"))
            .andExpect(jsonPath("$.recipes[1].id").value("11"))
            .andExpect(jsonPath("$.recipes[0].category").value("type:armor"))
            .andExpect(jsonPath("$.recipes[0].label").value("방어구 에코 / $ 500"))

        getAuthed("/api/town/cards/soul-echo?categoryCandidateId=type:special:card")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.currentCategoryId").value("type:special:card"))
            .andExpect(jsonPath("$.recipes").isEmpty())

        getAuthed("/api/town/cards/soul-echo?categoryCandidateId=type:locked")
            .andExpect(status().isBadRequest)
        assertEquals(listOf("armor", "special:card"), transitions)
    }

    @Test
    fun `기본 화면에 없는 소울 에코 레시피를 선택 분류의 직접 응답에서 검증하고 한 번 융합한다`() {
        fun soulEchoHtml(category: String, recipeId: String, nonce: String, result: String = "") = """
            <html><body><div id="contents">
              $result
              <form method="post" action="?menu=soulecho">
                <input type="hidden" name="nonce" value="$nonce">
                <select name="type">
                  <option value="weapon"${if (category == "weapon") " selected" else ""}>무기</option>
                  <option value="armor"${if (category == "armor") " selected" else ""}>방어구</option>
                </select>
                <table><tr><td><input type="radio" name="ItemNo" value="$recipeId">$category 에코</td></tr></table>
                <input type="submit" name="Create" value="융합">
              </form>
            </div></body></html>
        """.trimIndent()

        val requests = mutableListOf<String>()
        hofGateway.routeTo { _, request, cookies ->
            when {
                request.method == HofHttpMethod.GET -> {
                    requests += "default"
                    HofHttpResponse(200, request.url, soulEchoHtml("weapon", "10", "default-view"), emptyMap())
                }
                "Create" !in request.formFields -> {
                    requests += "select"
                    assertEquals(mapOf("type" to "armor", "nonce" to "default-view"), request.formFields)
                    HofHttpResponse(
                        200, request.url, soulEchoHtml("armor", "20", "armor-view"), mapOf("PHPSESSID" to "armor-session"),
                    )
                }
                else -> {
                    requests += "fuse"
                    assertEquals(
                        mapOf("type" to "armor", "ItemNo" to "20", "Create" to "융합", "nonce" to "armor-view"),
                        request.formFields,
                    )
                    assertEquals("armor-session", cookies["PHPSESSID"])
                    HofHttpResponse(
                        200, request.url, soulEchoHtml("armor", "20", "fused-view", """<div id="result">소울 에코 융합에 성공했습니다.</div>"""),
                        emptyMap(),
                    )
                }
            }
        }

        postAuthed("/api/town/cards/soul-echo", """{"categoryCandidateId":"type:armor","recipeCandidateId":"20"}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.currentCategoryId").value("type:armor"))
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))

        assertEquals(listOf("default", "select", "fuse"), requests)
    }

    @Test
    fun `콜로세움 교환소는 수량 하한이 있는 분류를 조회하고 허용 수량만 제출한다`() {
        fun shopHtml(category: String, result: String = "") = """
            <html><body><div id="contents">
              <h3>콜로세움 교환소</h3>
              $result
              <form method="post" action="?menu=rankshop">
                <select name="type">
                  <option value="item"${if (category == "item") " selected" else ""}>아이템</option>
                  <option value="armor"${if (category == "armor") " selected" else ""}>방어구</option>
                </select>
                <table><tr><td><img src="/image/icon/potion.png"></td><td>
                  <input type="radio" name="item_no" value="10" onclick="document.getElementById('ItemT').value='item_10'">
                  $ 100 검투사 교환품
                  <input type="number" name="amount" min="2" max="4" value="2">
                </td></tr></table>
                <input type="hidden" id="ItemT" name="ItemT" value="">
                <input type="hidden" name="list_type" value="$category">
                <input type="submit" name="Create" value="교환">
              </form>
            </div></body></html>
        """.trimIndent()
        var category = "item"
        val submittedAmounts = mutableListOf<String>()
        hofGateway.routeTo { _, request, _ ->
            val html = when {
                request.method == HofHttpMethod.GET -> shopHtml(category)
                "Create" !in request.formFields -> {
                    assertEquals(mapOf("type" to "armor"), request.formFields)
                    category = "armor"
                    shopHtml(category)
                }
                else -> {
                    assertEquals("item_10", request.formFields["ItemT"])
                    assertEquals("armor", request.formFields["list_type"])
                    submittedAmounts += request.formFields.getValue("amount")
                    shopHtml(category, "<p>교환에 성공했습니다.</p>")
                }
            }
            HofHttpResponse(200, request.url, html, emptyMap())
        }

        getAuthed("/api/town/pvp/colosseum-shop?categoryCandidateId=type:armor")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.currentCategoryId").value("type:armor"))
            .andExpect(jsonPath("$.items[0].imageUrl").value("https://hof.zerosic.com/image/icon/potion.png"))
            .andExpect(jsonPath("$.items[0].minQuantity").value(2))
            .andExpect(jsonPath("$.items[0].maxQuantity").value(4))

        val path = "/api/town/pvp/colosseum-shop/trade"
        fun trade(quantity: Int) =
            postAuthed(path, """{"candidateId":"10","categoryCandidateId":"type:armor","quantity":$quantity}""")
        trade(1).andExpect(status().isBadRequest)
        trade(5).andExpect(status().isBadRequest)
        trade(4).andExpect(status().isOk)
        assertEquals(listOf("4"), submittedAmounts)
    }

    @Test
    fun `작업장 결과 수령 뒤 작업 양식이 빠진 응답은 미확인 상태로 남긴다`() {
        val idle = fixture("/fixtures/town/crafting/workbase.html")
        val ready = idle.replace("Work : Nothing", "Work : 0:00")
        val partial = """<html><body><div id="menu2">Work : Nothing Auction : Nothing</div></body></html>"""
        var claims = 0
        hofGateway.routeTo { _, request, _ ->
            val html = if (request.method == HofHttpMethod.GET) ready else {
                assertEquals(mapOf("WSend" to "제작 완료"), request.formFields)
                claims++
                partial
            }
            HofHttpResponse(200, request.url, html, emptyMap())
        }

        postAuthed("/api/town/crafting/workbase/complete")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("UNKNOWN"))
            .andExpect(jsonPath("$.result.refreshRequired").value(true))
        assertEquals(1, claims)
    }

    @Test
    fun `수령 가능한 작업이 작업장 양식을 유지한 채 종료되면 결과 수령을 확정한다`() {
        val idle = fixture("/fixtures/town/crafting/workbase.html")
        val ready = idle.replace("Work : Nothing", "Work : 0:00")
        hofGateway.routeTo { _, request, _ ->
            val html = if (request.method == HofHttpMethod.GET) ready else {
                assertEquals(mapOf("WSend" to "제작 완료"), request.formFields)
                idle
            }
            HofHttpResponse(200, request.url, html, emptyMap())
        }

        postAuthed("/api/town/crafting/workbase/complete")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))
            .andExpect(jsonPath("$.result.refreshRequired").value(false))
    }

    @Test
    fun `자택 휴식 신전 모집은 결과 래퍼 없이도 상태 변화나 본문으로 결과를 확정한다`() {
        val restBefore = """
            <html><body><div id="contents">
              <p>Time : 40 / 100</p>
              <form method="post" action="?menu=restroom">
                <input type="submit" name="Rest" value="휴식하기">
              </form>
            </div></body></html>
        """.trimIndent()
        val restAfter = """
            <html><body><div id="contents">
              <p>Time : 90 / 100</p>
              <p>오늘은 이미 휴식했습니다.</p>
            </div></body></html>
        """.trimIndent()
        val streetHtml = """
            <html><body><div id="contents">
              <ul><li><a href="?menu=marduktemple">마르둑 신전</a></li></ul>
            </div></body></html>
        """.trimIndent()
        val shrineHtml = """
            <html><body><div id="contents">
              <h3>마르둑 신전</h3>
              <p>힘과 질서의 가르침을 전합니다.</p>
              <form method="post" action="?menu=marduktemple">
                <input type="submit" name="Doctrine" value="교리를 확인한다">
              </form>
            </div></body></html>
        """.trimIndent()

        var rested = false
        hofGateway.routeTo { _, req, _ ->
            when {
                req.method == HofHttpMethod.GET && req.url.contains("menu=restroom") ->
                    HofHttpResponse(200, req.url, if (rested) restAfter else restBefore, emptyMap())
                req.method == HofHttpMethod.POST && req.url.contains("menu=restroom") -> {
                    rested = true
                    HofHttpResponse(200, req.url, restAfter, emptyMap())
                }
                req.url.contains("menu=pantheon") ->
                    HofHttpResponse(200, req.url, streetHtml, emptyMap())
                req.url.contains("menu=marduktemple") ->
                    HofHttpResponse(200, req.url, shrineHtml, emptyMap())
                else -> error("unexpected request: ${req.method} ${req.url}")
            }
        }

        val restPage = mapper.readTree(
            getAuthed("/api/town/rest").andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        val restActionId = restPage["actions"][0]["id"].asString()
        postAuthed("/api/town/rest/restore", """{"actionId":"$restActionId"}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("SUCCESS"))

        val street = mapper.readTree(
            getAuthed("/api/town/pantheon?view=catalog").andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        val shrineId = street["shrines"][0]["id"].asString()
        val detail = mapper.readTree(
            getAuthed("/api/town/pantheon/$shrineId").andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        val doctrineActionId = detail["actions"][0]["id"].asString()
        postAuthed("/api/town/pantheon/$shrineId/actions", """{"actionId":"$doctrineActionId"}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.result.status").value("INFORMATIONAL"))
    }

    private fun getAuthed(path: String) = mvc.perform(
        get(path).header(HttpHeaders.AUTHORIZATION, "Bearer ${tokens.issue(accountId).value}"),
    )

    private fun postAuthed(path: String, body: String? = null) = mvc.perform(
        post(path)
            .header(HttpHeaders.AUTHORIZATION, "Bearer ${tokens.issue(accountId).value}")
            .apply {
                if (body != null) {
                    contentType(MediaType.APPLICATION_JSON)
                    content(body)
                }
            },
    )

    private fun fixture(path: String): String =
        requireNotNull(javaClass.getResource(path)) { "Missing fixture: $path" }.readText()
}
