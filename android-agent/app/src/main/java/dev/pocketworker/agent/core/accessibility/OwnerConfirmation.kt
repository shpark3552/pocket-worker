package dev.pocketworker.agent.core.accessibility

private val captionSuffix = Regex("""\s+(?:버튼|button)$""", RegexOption.IGNORE_CASE)
internal fun String.buttonCaption() = trim().replace(captionSuffix, "")

private val spacing = Regex("""[\s\p{Z}\u200B·]+""")
private const val brand = "(?:네이버페이|엔페이|n페이|npay|naverpay)"
private const val credit = """[+＋]?\d[\d,]*(?:원|p|포인트)"""
private val rewardAmount = Regex(credit)
private val rewardAction = Regex(
    """(?:$brand)?(?:무료|즉시|최대)?(?:포인트)?(?:$credit)?""" +
        """(?:혜택(?:보기|받기)|적립(?:하기|받기)?(?:혜택보기)?|포인트(?:모으기|받기)|${credit}받기)""" +
        """(?:$credit(?:적립)?)?"""
)
private val rewardHeading = Regex("""$brand(?:혜택|포인트|포인트혜택)?""")
private val payBrand = Regex("""\b(?:n|naver)\s+pay\b""", RegexOption.IGNORE_CASE)
private val clickReward = Regex("""(?:$brand)?(?:클릭하고|클릭시|클릭하면|누르고|누르면|방문하고)(?:포인트)?$credit(?:받기|적립|적립하기)""")
private val balance = Regex("""(?:(?:$brand)?(?:보유|내|잔여)?(?:포인트|머니)(?:잔액)?[:：]?$credit[,|/]?){1,2}""")
private val conditionalOffer = Regex("""(?:스토어)?(?:알림받고|알림받기|소식받고|찜하고)$credit(?:받기|적립)""")
private val conditions = Regex("""(?:동의|허용|승인|알림받|구독|가입|유료|신청|설치|등록|주문|연결|약관)""")
private fun String.compact() = buttonCaption().lowercase().replace(spacing, "")

internal const val MAX_OCR_CREDIT_WON = 100
private val wonAmount = Regex("""\d[\d,.]*원""")
private val clickBadge = Regex("""(?:[nⓃ])?클릭(?:하고|시|하면)?(?:클릭)?[+＋]?[1-9]\d{0,2}원(?:혜택보기|포인트받기|적립(?:하기)?|받기)?(?:클릭)?$""")
// "클릭 15원 아이허브 혜택보기": the shop name can sit between the credit and the action link.
private val clickRewardRow = Regex("""(?:[nⓃ]?클릭(?:하고|시|하면)?(?:클릭)?)[+＋]?[1-9]\d{0,2}원[^원]{0,40}?(?:혜택보기|보러가기|받기|적립(?:하기)?)$""")
// "쇼핑라이브 5초 보면 +5원": watching a short clip for a few seconds earns a small free credit.
private val watchReward = Regex("""(?:쇼핑라이브|라이브|영상|동영상|숏폼|클립|방송)?\d{1,3}초(?:보면|보고|시청(?:하면|하고)?|듣(?:으면|고)?)[+＋]?[1-9]\d{0,2}원(?:받기|적립(?:하기)?|지급|혜택보기)?$""")
private val rewardPill = Regex("""(?:클릭하고|클릭시|클릭하면)?[+＋]?[1-9]\d{0,2}원(?:받기|적립(?:하기)?)클릭""")
private val rewardCue = Regex("""혜택보기|포인트(?:받기|적립|모으기)|원적립""")
private val benefitCue = Regex("""쿠폰|코인|보러가기|동전|[Ⓝ🪙]""", RegexOption.IGNORE_CASE)
private val coinCue = Regex("""코인|동전|[Ⓝ🪙]""", RegexOption.IGNORE_CASE)
private val coinAmount = Regex("""(?:코인|동전|[Ⓝ🪙]|(?<![a-z])n)[+＋]?[1-9]\d{0,2}원""", RegexOption.IGNORE_CASE)
private val rowAction = Regex("""혜택보기|확인하기|클릭|보러가기""")
private val offerHeadline = Regex("""알림\s*받기\s*추가\s*혜택""")
private val advertisedMaximum = Regex("""(?:$brand)최대[1-9]\d?(?:\.\d{1,2})?만원""")
private val percentage = Regex("""(?<![\d.,])(?:100|[1-9]?\d)[%％]""")
internal fun isCoinBadge(label: String?): Boolean {
    val text = label?.compact() ?: return false
    return text.length <= 18 && (coinCue.containsMatchIn(text) || coinAmount.matches(text)) &&
        (smallWonAmounts(text).singleOrNull() ?: 0) in 1..MAX_OCR_CREDIT_WON && clearRewardContext(label)
}
private val purchaseCondition = Regex("""구매(?:하시면|하면|하고|할경우|고객|한분|한경우|시(?!작)|후|조건|혜택)""")
private val offerLink = Regex("""(?:혜택보기|자세히보기|보러가기)$""")
private val sensitiveAction = Regex("""바로구매|구매하기|구매확정|주문|결제|송금|이체|인증|본인확인|개인정보|로그인|탈퇴|삭제|비밀번호|포인트사용|동의|권한|승인|신청|가입|구독|유료|등록""")
internal fun offerWarning(label: String): Boolean {
    val text = label.compact()
    return text.length <= 180 && offerLink.containsMatchIn(text) && "구매" in text &&
        !sensitiveAction.containsMatchIn(text)
}
private val paidOffer = Regex("""보험|대출|구매|가격|상품가|할인|판매|결제|수강료|이용료|원부터|개인정보|insurance|premium|loan|price|discount""")
private val rewardConflict = Regex("""지불|지급하기|청약|보내기|충전|포인트쓰기|사용|전환|차감|교환|수수료|상품가격|판매가|장바구니|기부|정기|납부|찜하기|알림|구독|카드|결재|subscription|signup|register|consent|purchase|checkout|[-−₩$€£]\d""")
private val transactionTitle = Regex("""(?:$brand)?(?:주문결제|결제|송금|이체|포인트사용|포인트전환|충전)(?:확인|하기|진행|내역)?""")
internal fun isTransactionTitle(text: String) = text.length < 48 && transactionTitle.matches(text.compact())

private fun smallWonAmounts(text: String) = wonAmount.findAll(text).map {
    it.value.dropLast(1).toIntOrNull() ?: -1
}.toList()

internal fun clearRewardContext(label: String): Boolean {
    if (label.length > 400) return false
    val plain = payBrand.replace(label, "NPay")
    val compact = plain.compact()
    return !rewardUnsafeOperation.containsMatchIn(plain) && !rewardUnsafeOperation.containsMatchIn(compact) &&
        !conditions.containsMatchIn(compact) && !paidOffer.containsMatchIn(compact) &&
        !rewardConflict.containsMatchIn(compact.replace("쿠폰카드","쿠폰")) &&
        smallWonAmounts(compact).all { it in 1..MAX_OCR_CREDIT_WON }
}

internal fun verifiedRewardRow(visible: String, labels: List<String>, benefits: Boolean = false, prompt: Boolean = false): Boolean {
    val pixels = visible.compact()
    val joined = labels.joinToString(" ")
    val hints = joined.compact()
    val row = "$pixels $hints"
    val details = benefits && "확인하기" in row
    val info = details && offerHeadline.containsMatchIn(row)
    val maximum = details && advertisedMaximum.containsMatchIn(row)
    // A headline is context, never the badge amount. A separate opt-in still blocks the row.
    fun safe(text: String) = clearRewardContext(if (info) offerHeadline.replace(text,"") else text)
    if (!safe(visible) || !safe(joined) || !labels.all(::safe)) return false
    val badgeLink = benefits && rowAction.containsMatchIn(row) &&
        (coinCue.containsMatchIn(row) || coinAmount.containsMatchIn(row) || info || maximum)
    if (prompt && !(badgeLink || benefits && "쿠폰" in row)) return false
    val amounts = smallWonAmounts(pixels)
    val readable = smallWonAmounts(hints).distinct()
    if (amounts.size > 1 || readable.size > 1) return false
    val card = benefits && (badgeLink || benefitCue.containsMatchIn(row) || "혜택보기" in row ||
        clickRewardRow.containsMatchIn(pixels) || watchReward.containsMatchIn(pixels))
    if (card && (amounts + readable).distinct().size == 1) {
        if (amounts.isEmpty()) {
            val caption = percentage.replace(pixels,"")
            val rest = if (maximum) advertisedMaximum.replace(caption,"") else caption
            // OCR can read just the digits beside a coin, without the won suffix.
            if (rest.any(Char::isDigit)) {
                val digits = Regex("""\d[\d,.]*""").findAll(rest).singleOrNull()?.value
                if (!details || !coinAmount.containsMatchIn(hints) || digits != readable.single().toString()) return false
            }
        }
        return true
    }
    fun reward(text: String) = clickBadge.containsMatchIn(text) || rewardPill.matches(text) ||
        rewardCue.containsMatchIn(text) || clickReward.matches(text) ||
        clickRewardRow.containsMatchIn(text) || watchReward.containsMatchIn(text)
    if (amounts.isEmpty()) {
        if (readable.size != 1 || pixels.any(Char::isDigit)) return false
        fun creditWithAction(s: String) = clickBadge.containsMatchIn(s) || rewardPill.matches(s) || clickReward.matches(s)
        return (creditWithAction(hints) || labels.any { creditWithAction(it.compact()) }) &&
            (pixels.isEmpty() || pixels in setOf("클릭","클릭하고","클릭하고클릭","받기","클릭하고받기","혜택보기"))
    }
    if (readable.any { it != amounts.single() }) return false
    return reward(pixels) || rewardAmount.matches(pixels) && reward(hints)
}

private val dismissCaption = Regex("""(?:팝업|광고|안내|창|이창)?닫기|취소|[x×✕✖]|close(?:popup|dialog|ad)?|dismiss|cancel""")
private val hideCaption = Regex("""(?:(?:오늘(?:은|하루(?:동안)?)?|[1-9]\d?일(?:간|동안)?)?(?:다시)?(?:보지않기|안보기|그만보기|표시하지않기|열지않기)|don['’]?tshow(?:this)?again|donotshow(?:this)?again)""")
private val dismissId = Regex("""(?:(?:btn|button|ic|icon|popup|dialog|ad)_?)*(?:close|dismiss|cancel)(?:_?(?:button|btn|icon))?""")
internal fun hidePopup(label: String) = hideCaption.matches(label.compact().removeSuffix("체크박스"))
internal fun dismissPopup(label: String) = dismissCaption.matches(label.compact().removeSuffix("아이콘")) || hidePopup(label)
private val tabCaption = Regex("""(?:홈|메인|혜택|포인트|쇼핑|내역|자산|전체|더보기|메뉴|마이|home|benefits|points|shop|history|more|menu|my)(?:탭|tab)?""")
private val tabId = Regex("""(?:bottom_?nav(?:igation)?|nav|tab)_?(?:home|benefits|points|shop|history|more|menu|my)""")

internal fun ordinaryNavigation(label: String?, resource: String?, bottom: Boolean): Boolean {
    val caption = label?.compact().orEmpty()
    val id = resource?.lowercase().orEmpty()
    if (protectedResource(id)) return false
    if (caption.isNotEmpty()) return dismissPopup(caption) || bottom && tabCaption.matches(caption)
    return dismissId.matches(id) || bottom && tabId.matches(id)
}

// A click-reward button can repeat the click cue on both sides ("클릭하고 15원 받기 N 클릭").
private val clickRewardButton = Regex("""(?:$brand)?(?:[nⓃ]?클릭하고|[nⓃ]?클릭시|[nⓃ]?클릭하면|누르고|누르면|방문하고)[^0-9]{0,8}[+＋]?\d[\d,]*(?:원|p|포인트)(?:받기|적립(?:하기)?)(?:[nⓃ]?클릭)?""", RegexOption.IGNORE_CASE)

internal fun isRewardAction(label: String): Boolean {
    if (label.length > 120) return false
    val compact = label.compact()
    if (rewardAction.matches(compact) || clickReward.matches(compact)) return true
    if (clickRewardButton.matches(compact)) return clearRewardContext(label) && smallWonAmounts(compact).size == 1
    if (clickBadge.containsMatchIn(compact)) return clearRewardContext(label) && smallWonAmounts(compact).size == 1
    if (clickRewardRow.containsMatchIn(compact) || watchReward.containsMatchIn(compact))
        return clearRewardContext(label) && smallWonAmounts(compact).size == 1
    return compact.endsWith("혜택보기") && !conditions.containsMatchIn(compact) &&
        smallWonAmounts(compact).all { it in 1..MAX_OCR_CREDIT_WON } &&
        !rewardUnsafeOperation.containsMatchIn(label) && !rewardUnsafeOperation.containsMatchIn(compact)
}

// beta.46 (owner request: "가드 때문에 막히는 것들 대부분을 풀어버려"): the guard now keeps only
// the minimum safety line -- a final money-out control (결제/송금/이체/출금/구매하기/주문확정), an
// account or permanent delete (탈퇴/계정 삭제/영구 삭제/전체 삭제), and (in the blog editor) final
// 발행/등록. Ordinary words such as 확인/예약/적용/완료/저장/선택/변경/수정/동의/허용 no longer block.
// Reward-row classification keeps its own, wider list (a reward row must not mention a login,
// consent, permission or payment condition). This does not block taps; it only decides whether
// OCR text proves a free reward.
private val rewardUnsafeOperation = Regex(listOf(
    """결제|송금|이체|출금|입금""",
    """결제수단|카드\s*(?:번호|등록)|계좌|금액|구매|주문\s*(?:하기|확정|내역)|예약\s*결제|정기\s*(?:결제|구독)|구독\s*(?:신청|하기)|청구""",
    """(?:포인트|머니|적립금|캐시)\s*(?:를\s*)?(?:사용|쓰기|쓸게요|차감|전환|교환|보내|선물|인출|충전|환전|환급|기부|결제)|(?:사용|차감)\s*포인트""",
    """탈퇴|삭제|초기화|연결\s*(?:허용|승인)|권한|접근\s*허용|본인\s*확인|인증|로그인|비밀\s*번호|복구\s*(?:코드|키)|보안\s*(?:설정|키)|개인\s*정보|보험""",
    """\b(?:pay|paying|payment|checkout|buy|purchase|transfer|withdraw|subscribe|subscription|recipient|delete|erase|reset|permission|authorize|authorise|authentication|consent|approve|password|passkey|sign[ -]?in|log[ -]?in|otp|mfa|2fa)\b""",
    """bank account|credit card|billing|account recovery|verification|security key|place order|factory reset|pair device|access token|api key""",
    """(?:spend|use|redeem|donate|send|convert|exchange)\s+(?:your\s+)?points?"""
).joinToString("|"), RegexOption.IGNORE_CASE)

private val protectedOperation = Regex(listOf(
    """결제|송금|이체|출금|바로\s*구매|구매\s*하기|구매\s*확정|주문\s*(?:하기|확정|완료)""",
    """탈퇴|회원\s*탈퇴|계정\s*(?:삭제|지우기|닫기)|영구\s*삭제|전체\s*삭제|복구할\s*수\s*없""",
    """\b(?:pay|payment|checkout|place order|buy now|transfer|withdraw|delete account|permanent delete)\b"""
).joinToString("|"), RegexOption.IGNORE_CASE)
private val finalDeleteAction = Regex("""탈퇴|회원\s*탈퇴|계정\s*(?:삭제|지우기|닫기)|영구\s*삭제|전체\s*삭제|복구할\s*수\s*없""", RegexOption.IGNORE_CASE)
private val moneyExempt = Regex("""결제\s*(?:수단|정보|내역|방법|예정|혜택|쿠폰|포인트|일|기한)|주문\s*내역|구매\s*(?:평|후기|내역|조건|혜택|목록)|송금\s*(?:내역|수단|정보)|이체\s*(?:내역|정보)""", RegexOption.IGNORE_CASE)
private val moneyActionCue = Regex("""결제|송금|이체|출금|바로\s*구매|구매\s*하기|구매\s*확정|주문\s*(?:하기|확정|완료)""", RegexOption.IGNORE_CASE)
private val englishMoneyAction = Regex("""\b(?:pay|payment|checkout|place order|buy now|purchase|transfer|withdraw)\b""", RegexOption.IGNORE_CASE)
// beta.47: a URL, a domain or an address-bar suggestion row ("pay.naver.com/pc/history …") is not a
// payment button. Only the caption of a real control is checked, never a web address in its text.
private val urlLike = Regex(
    """(?:[a-z][a-z0-9+.-]*://|\bwww\.|(?:^|[\s(])[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:com|net|org|kr|me|io|app|dev|shop|store|site|us|uk|jp|cn|info|biz|tv|ai|co\.kr|or\.kr|go\.kr|ac\.kr)(?:[/:?#\s]|$)|(?:^|[\s(])[\w-]+\.[a-z]{2,}(?:[/:?#]|$)|^/[\w#?=&%./-]*$)""",
    RegexOption.IGNORE_CASE)
internal fun looksLikeUrl(text: String): Boolean {
    val value = text.trim()
    return value.isNotEmpty() && urlLike.containsMatchIn(value)
}
// beta.47: OGQ 크레딧 같은 C 금액("빠른 심사 등록 40C")은 실제 돈이 나가는 유료 동작이다.
private val creditAmount = Regex("""(?<![\w.,])\d[\d,]*\s?C(?![A-Za-z0-9])""")
private val creditActionCue = Regex("""등록|심사|구매|결제|주문|신청|충전|사용|해금|열기|승인|구독""")
internal fun isFinalMoneyAction(label: String): Boolean {
    val text = label.buttonCaption()
    if (looksLikeUrl(text)) return false
    // "N Pay" is a brand name; only a standalone Pay/payment wording on a short control caption is a money action.
    val english = payBrand.replace(text, "NPay")
    if (english.length <= 40 && englishMoneyAction.containsMatchIn(english)) return true
    val compact = text.compact()
    if (compact.isEmpty() || compact.length > 40) return false
    if (moneyExempt.containsMatchIn(compact)) return false
    if (creditAmount.containsMatchIn(text) && creditActionCue.containsMatchIn(compact)) return true
    return moneyActionCue.containsMatchIn(compact) || compact in setOf("구매", "주문")
}
// beta.47: a bare number ("5", "01") is a count or a slot label, not a price. An AMOUNT control must
// carry an explicit money unit (원, ₩/$, USD, OGQ C credit).
private val amountOnlyLabel = Regex("""^(?:[₩$€£]\s?\d[\d,.]*(?:원|usd|c|크레딧)?|usd\s?\d[\d,.]*|\d[\d,.]*(?:원|usd|c|크레딧))$""", RegexOption.IGNORE_CASE)
internal fun isAmountOnlyLabel(label: String) = label.buttonCaption().compact().let { it.isNotEmpty() && it.length <= 16 && amountOnlyLabel.matches(it) }
private val price = Regex("""\d[\d,.]*\s*원|[₩$€£]\s*\d""")
private val ordinaryPrompt = Regex("""(?:확인|제출|등록|신청)(?:하기)?|(?:ok|yes|confirm|submit|register)(?: now)?""", RegexOption.IGNORE_CASE)
internal fun isOrdinaryPromptLabel(label: String) = ordinaryPrompt.matches(label.buttonCaption())
internal fun canCheckRewardPrompt(label: String?) = label?.compact() in setOf("확인","확인하기","ok","confirm")

// An offer description can open its details. It is never proof of free credit.
private fun promotionRisk(text: String, short: String): ControlRisk? {
    if ("구매" !in short) return null
    val condition = purchaseCondition.find(short)
    val details = offerLink.containsMatchIn(short)
    if (condition == null && !details || sensitiveAction.containsMatchIn(short)) return null
    val rest = short.replaceFirst(condition?.value ?: "구매", "")
    if (rewardUnsafeOperation.containsMatchIn(payBrand.replace(text, "NPay").replaceFirst("구매","")) ||
        rewardUnsafeOperation.containsMatchIn(rest) || conditions.containsMatchIn(rest)) return null
    if (condition == null || !details || price.containsMatchIn(short) || !clearRewardContext(rest)) return ControlRisk.READOUT
    return ControlRisk.OFFER
}

internal fun protectedLabel(label: CharSequence) = protectedOperation.containsMatchIn(label)
internal fun isRewardHeading(title: String) = title.length <= 40 && rewardHeading.matches(title.compact())
private val benefitSurface = Regex("""(?:$brand)?(?:혜택|포인트혜택|혜택보기|포인트적립|포인트받기|포인트모으기)""")
internal fun isBenefitSurface(title: String) = title.length <= 80 &&
    (benefitSurface.matches(title.compact()) || isRewardAction(title))
internal fun protectedPane(title: String) = protectedLabel(title) && !isRewardHeading(title) && !isRewardAction(title)
internal fun protectedResource(name: String) = protectedLabel(name.replace('_', ' ').replace(payBrand, "NPay"))

// The Naver Blog app lists post titles that can mention prices or words like 구매/삭제. Those cards
// are article content, not a checkout. An execution button on the same screen keeps the guard on.
internal const val BLOG_APP_PACKAGE = "com.nhn.android.blog"
private val blogActionWord = """(?:(?:$brand|네이버)\s*)?(?:바로\s*)?(?:결제|구매|주문|송금|이체|충전|출금|입금|탈퇴|삭제|로그인|로그아웃|회원\s*가입|가입|본인\s*(?:확인|인증)|인증|권한\s*허용|승인|동의|신청|등록|구독|예약|포인트\s*사용|개인\s*정보|장바구니|구매\s*확정)"""
private val executionButton = Regex("""$blogActionWord(?:하기|확인|완료|진행|취소|요청|담기)?$""", RegexOption.IGNORE_CASE)
private val actionEnding = Regex("""$blogActionWord(?:하기|확인|완료|진행|취소|담기)?$""", RegexOption.IGNORE_CASE)
internal fun isExecutionButton(label: String): Boolean {
    val compact = label.buttonCaption().compact()
    return compact.length <= 24 && executionButton.matches(compact)
}
internal fun isBlogContentLabel(label: String): Boolean {
    val text = label.buttonCaption().trim()
    if (text.isEmpty() || text.length > 140) return false
    val compact = text.compact()
    if (isExecutionButton(text)) return false
    return !(compact.length <= 20 && actionEnding.containsMatchIn(compact))
}
internal fun isBlogContentScreen(pkg: String, labels: List<String>, guarded: Boolean,
                                content: Boolean = labels.any { it.length >= 12 && isBlogContentLabel(it) }): Boolean =
    pkg == BLOG_APP_PACKAGE && !guarded && labels.none(::isExecutionButton) && content

// The Naver Blog temporary-draft list has a 선택 삭제 button that removes the ticked drafts (and can
// then ask a short 삭제하시겠습니까? confirmation). The owner asked for this one cleanup action to be
// allowed. The exception covers only those labels, only inside the Naver Blog app, only on a screen
// that lists temporary drafts (작성중 · 임시 저장) and without any payment word. Every other
// 삭제/결제/등록/발행/주문/송금/이체/구매 label stays protected exactly as before.
private val draftDeleteLabels = Regex("""^(?:선택삭제(?:영역|버튼)?|삭제|삭제하기|확인|확인하기)$""")
internal fun isDraftDeleteLabel(label: String) = draftDeleteLabels.matches(label.compact())
internal fun isDraftDeletePrimary(label: String) = Regex("""^선택삭제(?:영역|버튼)?$""").matches(label.compact())
internal val draftListCue = Regex("""임시\s*저장|임시\s*글|임시\s*초안|작성\s*중|작성중|draft""", RegexOption.IGNORE_CASE)
internal val draftDeletePrompt = Regex("""(?:삭제|지우)[^.\n]{0,24}(?:하시겠|할까요|하겠습니까|됩니다|복구할\s*수\s*없|복구가\s*안|진행할까요)|(?:정말|계속)\s*(?:삭제|지울)""")
private val draftDeletePayment = Regex("""결제|송금|이체|출금|입금|충전|구매|주문|계좌|카드\s*번호""", RegexOption.IGNORE_CASE)
internal fun isDraftDeleteScreen(pkg: String, texts: List<String>): Boolean = draftDeleteEvidence(pkg, texts).allowed

/** What the draft-delete check saw, so the reason can go to the diagnostic log without any text. */
internal data class DraftDeleteEvidence(val allowed: Boolean, val reason: String, val deleteLabel: Boolean, val primary: Boolean,
                                        val prompt: Boolean, val cue: Boolean, val payment: Boolean, val transaction: Boolean,
                                        val texts: Int)

internal fun draftDeleteEvidence(pkg: String, texts: List<String>): DraftDeleteEvidence {
    val labels = texts.map { it.buttonCaption() }
    val deleteLabel = labels.any(::isDraftDeleteLabel)
    val cue = texts.any { draftListCue.containsMatchIn(it) }
    val transaction = texts.any(::isTransactionTitle)
    val payment = texts.any { draftDeletePayment.containsMatchIn(it) }
    // 선택 삭제 itself is enough on the draft list; a bare 삭제/확인 needs the delete confirmation prompt.
    val primary = labels.any(::isDraftDeletePrimary)
    val prompt = texts.any { draftDeletePrompt.containsMatchIn(it) }
    val reason = when {
        pkg != BLOG_APP_PACKAGE -> "other_app"
        !deleteLabel -> "no_delete_label"
        !cue -> "no_draft_cue"
        transaction -> "transaction_title"
        payment -> "payment_word"
        !(primary || prompt) -> "no_primary_or_prompt"
        else -> "ok"
    }
    return DraftDeleteEvidence(reason == "ok", reason, deleteLabel, primary, prompt, cue, payment, transaction, texts.size)
}

// A non-interactive container that has no clickable ancestor only lays out its children. A protected
// word inside its own aggregated description (for example a WebView page description that lists the
// whole NAVER Npay menu, including 포인트 사용 or 송금) must not turn that whole area into a blocked
// zone; every real button inside already carries its own guard from its own label.
internal fun layoutOnlyContainer(interactive: Boolean, childCount: Int, hasClickableAncestor: Boolean) =
    !interactive && childCount > 0 && !hasClickableAncestor

// ---- beta.46: web page content blocks (Chrome desktop sites and in-app WebViews) ----------------
// A browser page exposes the article as a few huge text nodes whose text is the aggregated page
// content (it can contain 예약, 확인, 구매, 3,280원 ...). Tapping that text only places the cursor or
// selects text; it is not a button. The real controls inside the page still carry their own labels
// and guards. The role must be a plain text/container role: buttons, check boxes, inputs and
// switches keep their guard even when they are large.
private val webControlRoles = setOf("Button", "ImageButton", "CheckBox", "RadioButton", "Switch", "ToggleButton",
    "EditText", "AutoCompleteTextView", "Spinner", "SeekBar", "TabWidget", "Chip")
private val webTextRoles = setOf("TextView", "View", "StaticText", "WebView")
private val webBrowserPackages = setOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
    "org.chromium.chrome", "com.sec.android.app.sbrowser")
internal fun isWebBrowserPackage(pkg: String) = pkg in webBrowserPackages
private fun webSimpleRole(role: String) = role.substringAfterLast('.').substringBeforeLast('$')
internal fun isWebContentBlock(
    web: Boolean, role: String, input: Boolean, password: Boolean, childCount: Int, labelLength: Int,
    boundsWidth: Int, boundsHeight: Int, windowWidth: Int, windowHeight: Int
): Boolean {
    if (!web || input || password) return false
    val name = webSimpleRole(role)
    if (name in webControlRoles) return false
    if (windowWidth <= 0 || windowHeight <= 0) return false
    val large = boundsWidth >= windowWidth * 3 / 4 && boundsHeight >= windowHeight / 3
    if (!large) return false
    return labelLength >= 80 || childCount > 0 || name == "WebView"
}

// Plain text without a click action and without a clickable ancestor is never an action itself,
// in a browser page or in a native app. Text inside a clickable row/button still keeps its guard.
internal fun isInertText(
    role: String, interactive: Boolean, hasClickAction: Boolean, hasClickableAncestor: Boolean,
    input: Boolean, password: Boolean
): Boolean {
    if (input || password || interactive || hasClickAction || hasClickableAncestor) return false
    return webSimpleRole(role) in webTextRoles
}
internal fun isInertWebText(
    web: Boolean, role: String, interactive: Boolean, hasClickAction: Boolean, hasClickableAncestor: Boolean,
    input: Boolean, password: Boolean
): Boolean {
    if (!web) return false
    return isInertText(role, interactive, hasClickAction, hasClickableAncestor, input, password)
}

// ---- beta.46: harmless 확인 inside Naver Blog category/tag editing dialogs ----------------------
// The blog app's category chooser and tag editor end with 확인. That button confirms only the edit
// inside the post composer (category/tag list) and final 발행/등록 is a different control that stays
// guarded. The allowance needs the blog app, an explicit category/tag editing cue in the same
// dialog subtree, the exact 확인/확인하기 label, and no final, payment, account or delete-confirm word.
private val editConfirmLabel = Regex("""^(?:확인|확인하기)$""")
internal fun isEditConfirmLabel(label: String) = editConfirmLabel.matches(label.compact())
internal val editDialogCue = Regex("""태그\s*편집|카테고리|태그\s*입력|category|tag\s*edit""", RegexOption.IGNORE_CASE)
private val editDialogUnsafe = Regex("""결제|송금|이체|출금|입금|구매|주문|탈퇴|발행|게시|등록|예약\s*결제|포인트\s*사용|인증|본인\s*확인|비밀번호|권한\s*(?:허용|요청)|접근\s*권한|동의|승인|허용|로그인|신청|구독|삭제하시겠|삭제할까요|지우시겠|복구할\s*수\s*없""", RegexOption.IGNORE_CASE)
internal data class EditDialogEvidence(val allowed: Boolean, val reason: String, val cue: Boolean, val unsafe: Boolean,
                                       val confirm: Boolean, val texts: Int)
internal fun editDialogEvidence(pkg: String, texts: List<String>): EditDialogEvidence {
    val cue = texts.any { editDialogCue.containsMatchIn(it) }
    val unsafe = texts.any { editDialogUnsafe.containsMatchIn(it) }
    val confirm = texts.any(::isEditConfirmLabel)
    val reason = when {
        pkg != BLOG_APP_PACKAGE -> "other_app"
        !cue -> "no_edit_cue"
        unsafe -> "unsafe_word"
        !confirm -> "no_confirm"
        else -> "ok"
    }
    return EditDialogEvidence(reason == "ok", reason, cue, unsafe, confirm, texts.size)
}
internal fun editDialogConfirmAllowed(pkg: String, texts: List<String>, label: String) =
    isEditConfirmLabel(label) && editDialogEvidence(pkg, texts).allowed

internal fun guardedTapRisk(risk: ControlRisk?, interactive: Boolean, childCount: Int, hasClickableAncestor: Boolean): ControlRisk? =
    if (risk == null || layoutOnlyContainer(interactive, childCount, hasClickableAncestor)) null else risk

internal enum class ControlRisk { OFFER, READOUT, AMOUNT, INCOMPLETE, PROMPT, PROTECTED }

internal fun buttonRisk(
    label: String, confirm: Boolean, rewardGroup: Boolean = false, publishing: Boolean = false, allowDraftDelete: Boolean = false,
    allowEditConfirm: Boolean = false, finalPublish: Boolean = false
): ControlRisk? {
    val text = label.buttonCaption()
    if (allowDraftDelete && isDraftDeleteLabel(text)) return null
    if (allowEditConfirm && isEditConfirmLabel(text)) return null
    if (isRewardAction(text) || rewardGroup && rewardAmount.matches(text.compact())) return null
    val compact = text.compact()
    // Naver Blog final publish (발행/등록/게시) stays guarded so a post is never published by accident.
    if ((finalPublish || publishing) && isPublishLabel(text)) return ControlRisk.PROTECTED
    // Minimum safety line: final money-out and account/permanent delete controls.
    if (isFinalMoneyAction(text) || finalDeleteAction.containsMatchIn(compact)) return ControlRisk.PROTECTED
    // A price-only button (for example just "15,000원") can be a payment button; long text with a price is not.
    if (isAmountOnlyLabel(text)) return ControlRisk.AMOUNT
    // A 확인/제출/신청 button is a prompt only when its dialog carries a final-payment/delete/publish prompt.
    if (confirm && ordinaryPrompt.matches(text) && !publishing) return ControlRisk.PROMPT
    return null
}

internal fun needsOwnerForButton(label: String, confirm: Boolean, rewardGroup: Boolean = false, publishing: Boolean = false) =
    buttonRisk(label, confirm, rewardGroup, publishing) != null
