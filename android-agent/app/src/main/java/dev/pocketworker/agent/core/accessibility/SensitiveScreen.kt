package dev.pocketworker.agent.core.accessibility

// beta.49: the sensitive-screen guard, decided per node.
//
// BLOCK cancels the observation ("인증 정보가 표시된 화면입니다"): a password field, a credential /
// one-time-code / card input, an identity-verification or captcha control, a private agent secret.
// SKIP drops only that node (and its subtree) from the observation and keeps the screen. With the
// keyboard up, Chrome opens its own autofill / password-manager suggestion popup (a separate
// window of com.android.chrome) right after a text field is typed into; a row there that merely
// says 비밀번호 / password is browser UI, not the page's credential form, and it used to cancel a
// whole ordinary form screen a fifth of a second after TYPE_KEYS. A keyboard (IME) window is never
// the page and is never sensitive. ALLOW is every other node.
internal enum class SensitiveVerdict { ALLOW, SKIP, BLOCK }

// Words that name a credential entry surface: a field with one of these in its hint / label / id
// is a password, one-time-code or card field, and a control with one in a page or an app is a
// credential action (비밀번호 찾기, 인증번호 받기 ...).
internal val credentialWords = Regex(
    "비밀번호|일회용\\s*(번호|코드)|인증\\s*번호|\\bpassword\\b|passcode|one.time.(password|code)|verification code|security code|카드\\s*번호|card number",
    RegexOption.IGNORE_CASE
)

// Human-verification challenges: always a blocked screen when a control carries one of these.
internal val challengeWords = Regex("본인\\s*인증|보안\\s*키패드|보안문자|로봇이 아닙니다|captcha", RegexOption.IGNORE_CASE)

internal fun sensitiveVerdict(
    password: Boolean,
    inputField: Boolean,
    clickable: Boolean,
    checkable: Boolean,
    inAuxWindow: Boolean,
    inImeWindow: Boolean,
    web: Boolean,
    browser: Boolean,
    credentialWord: Boolean,
    challengeWord: Boolean,
    privateControl: Boolean
): SensitiveVerdict {
    if (inImeWindow) return SensitiveVerdict.ALLOW
    if (password) return SensitiveVerdict.BLOCK
    if (!(inputField || clickable || checkable)) return SensitiveVerdict.ALLOW
    if (challengeWord) return SensitiveVerdict.BLOCK
    if (!(credentialWord || privateControl)) return SensitiveVerdict.ALLOW
    if (inputField) return SensitiveVerdict.BLOCK
    // A browser's own popup window (autofill / password-manager list) or a browser toolbar entry is
    // browser UI, not the page: keep the screen and leave that one node out.
    if (inAuxWindow || (browser && !web)) return SensitiveVerdict.SKIP
    return SensitiveVerdict.BLOCK
}
