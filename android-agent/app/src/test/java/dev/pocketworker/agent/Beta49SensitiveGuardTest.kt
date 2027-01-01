package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.SensitiveVerdict
import dev.pocketworker.agent.core.accessibility.challengeWords
import dev.pocketworker.agent.core.accessibility.credentialWords
import dev.pocketworker.agent.core.accessibility.sensitiveVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta49SensitiveGuardTest {
    private fun verdict(
        password: Boolean = false, input: Boolean = false, clickable: Boolean = false, checkable: Boolean = false,
        aux: Boolean = false, ime: Boolean = false, web: Boolean = false, browser: Boolean = false,
        credential: Boolean = false, challenge: Boolean = false, privateControl: Boolean = false
    ) = sensitiveVerdict(password, input, clickable, checkable, aux, ime, web, browser, credential, challenge, privateControl)

    @Test fun keyboardAndBrowserPopupNoLongerCancelTheWholeScreen() {
        // The 2027-01-01 tablet case: right after TYPE_KEYS on the OGQ tag field, with the keyboard
        // up, Chrome's autofill / password-manager suggestion list (its own popup window of
        // com.android.chrome) carries a "비밀번호" row. That row is skipped; the screen stays.
        assertEquals(SensitiveVerdict.SKIP, verdict(clickable = true, aux = true, browser = true, credential = true))
        // Any app's popup window row mentioning a credential word is skipped too.
        assertEquals(SensitiveVerdict.SKIP, verdict(clickable = true, aux = true, credential = true))
        assertEquals(SensitiveVerdict.SKIP, verdict(clickable = true, aux = true, privateControl = true))
        // A browser toolbar / autofill entry that is not page content (web == false) is skipped.
        assertEquals(SensitiveVerdict.SKIP, verdict(clickable = true, browser = true, web = false, credential = true))
        // The keyboard (IME) window is never the page and never blocks.
        assertEquals(SensitiveVerdict.ALLOW, verdict(password = true, ime = true))
        assertEquals(SensitiveVerdict.ALLOW, verdict(ime = true, clickable = true, challenge = true, credential = true))
        // Ordinary nodes and plain text mentioning a credential word stay allowed.
        assertEquals(SensitiveVerdict.ALLOW, verdict(clickable = true))
        assertEquals(SensitiveVerdict.ALLOW, verdict(credential = true, challenge = true))
        assertEquals(SensitiveVerdict.ALLOW, verdict(input = true))
        assertEquals(SensitiveVerdict.ALLOW, verdict(checkable = true, web = true, browser = true))
    }

    @Test fun realCredentialScreensStillBlock() {
        // A real password field blocks wherever it is (also in a popup window).
        assertEquals(SensitiveVerdict.BLOCK, verdict(password = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(password = true, aux = true, browser = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(password = true, clickable = true, web = true, browser = true))
        // A credential / one-time-code / card input field (hint or id) blocks.
        assertEquals(SensitiveVerdict.BLOCK, verdict(input = true, credential = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(input = true, credential = true, web = true, browser = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(input = true, credential = true, aux = true))
        // 본인인증 / captcha controls block in a page, in an app and in a popup window.
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, web = true, browser = true, challenge = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, challenge = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, aux = true, challenge = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(checkable = true, web = true, browser = true, challenge = true))
        // A 비밀번호 control inside the page itself or in a native app stays blocked.
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, web = true, browser = true, credential = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, credential = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(checkable = true, web = true, browser = true, credential = true))
        // Agent / pairing secrets (private controls) stay blocked outside a popup.
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, web = true, browser = true, privateControl = true))
        assertEquals(SensitiveVerdict.BLOCK, verdict(clickable = true, privateControl = true))
    }

    @Test fun theCredentialAndChallengeWordListsCoverTheMinimumSafetyLine() {
        for (word in listOf("비밀번호", "비밀번호 입력", "Password", "password", "passcode", "인증번호", "인증 번호 6자리",
            "일회용 번호", "일회용 코드", "verification code", "one-time password", "security code", "카드 번호", "Card number")) {
            assertTrue(word, credentialWords.containsMatchIn(word))
        }
        for (word in listOf("본인인증", "본인 인증", "보안 키패드", "보안문자", "로봇이 아닙니다", "CAPTCHA", "I'm not a robot captcha")) {
            assertTrue(word, challengeWords.containsMatchIn(word))
        }
        // Ordinary form words are not credential words.
        for (word in listOf("태그", "제목", "내용", "심플 깔끔 공정위 문구 24종", "스티커 이미지", "가이드 확인", "미리보기",
            "저장", "임시저장", "발행", "결제", "송금", "40C 빠른 심사 등록")) {
            assertFalse(word, credentialWords.containsMatchIn(word))
            assertFalse(word, challengeWords.containsMatchIn(word))
        }
    }
}
