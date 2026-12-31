package dev.pocketworker.agent.core.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import dev.pocketworker.agent.R
import dev.pocketworker.agent.tr
import org.json.JSONObject
import java.util.Locale

private val fieldCaption = Regex("""(?:글\s*)?(?:제목|본문|내용)(?:\s*(?:을|를)?\s*입력(?:해\s*주세요|해주세요|하세요|란|창)?[.!…]*)?|(?:(?:post|blog|article)\s+)?(?:title|body|content)(?:\s+field)?|(?:enter|add|write)\s+(?:a\s+|the\s+)?(?:title|body|content)""", RegexOption.IGNORE_CASE)
private val fieldResource = Regex("""(?:(?:post|blog|article|document|se|editor|edittext|edit|input|et|text))*(?:title|body|content)(?:(?:edittext|edit|editor|input|field|text|area|view))*""")
private val fieldRisk = Regex("""비밀번호|인증|계좌|금액|수취|받는\s*사람|수신인|카드|password|verification|recipient|amount|account|card|email|phone|주소|연락처""",RegexOption.IGNORE_CASE)
// beta.46: screen-wide guarded phrases were cut down to real confirmation prompts of a final payment,
// account/permanent delete. Ordinary words elsewhere (결제 수단, 계좌 번호, 권한 요청 ...) no longer
// block typing or taps.
private val guardedContext = Regex(listOf(
    """(?:결제|송금|이체|출금|구매|주문)\s*(?:을|를)?\s*(?:하시겠|할까요|하겠습니까|진행할까요)|총\s*결제\s*(?:금액)?\s*(?:결제|확인)|수취인""",
    """(?:탈퇴|영구\s*삭제|계정\s*삭제|회원\s*탈퇴)\s*(?:하시겠|할까요|하겠습니까|확인)|복구할\s*수\s*없|삭제하시겠|삭제할까요|지우시겠""",
    """(?:payment|transfer|checkout|place order|delete account|confirm payment|permanent delete)\b"""
).joinToString("|"), RegexOption.IGNORE_CASE)
// A dialog text that asks to confirm the final action itself (not a mere word on screen).
internal val finalConfirmPrompt = Regex(listOf(
    """(?:결제|송금|이체|출금|구매|주문|발행|등록|게시|탈퇴|삭제|초기화)\s*(?:을|를)?\s*(?:하시겠|할까요|하겠습니까|진행할까요|확정할까요)""",
    """(?:영구|계정|회원|전체)\s*(?:삭제|탈퇴)|복구할\s*수\s*없""",
    """(?:결제|발행|등록|삭제|탈퇴)\s*(?:를|을)?\s*(?:확인|완료)\s*(?:하시겠|할까요|하겠습니까)""",
    """\b(?:are you sure|confirm (?:payment|purchase|transfer|deletion|publish))\b"""
).joinToString("|"), RegexOption.IGNORE_CASE)
private val publishLabel = Regex("""(?:글\s*)?(?:등록|게시|발행)(?:하기)?|(?:글\s*)?올리기|publish(?: post)?|post(?: now)?""",RegexOption.IGNORE_CASE)
private val composerSettings = listOf(
    Regex("""^(?:(?:글|게시글|포스트)\s*(?:작성|발행|게시)\s*설정|발행\s*설정|(?:post|publish) settings)$""",RegexOption.IGNORE_CASE),
    Regex("""공개\s*(?:설정|범위)|전체\s*공개|이웃\s*공개|visibility|audience""",RegexOption.IGNORE_CASE),
    Regex("카테고리|category",RegexOption.IGNORE_CASE),
    Regex("""댓글\s*허용|공감\s*허용|allow comments""",RegexOption.IGNORE_CASE)
)

internal fun AccessibilityNodeInfo.supportsSetText() = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT in actionList
internal fun AccessibilityNodeInfo.isInputField() = !isPassword && (isEditable || supportsSetText())

private val customEditor = Regex("""(?:richtext|document|smart|block|text|html|post|content)editor(?:view|surface|layout)?""",RegexOption.IGNORE_CASE)
internal fun AccessibilityNodeInfo.isEditorSurface(): Boolean {
    val type=className?.toString()?.substringAfterLast('.').orEmpty()
    return type.endsWith("WebView") || isFocusable && (customEditor.matches(type) || customEditor.matches(editorKey(viewIdResourceName)))
}

private val titleMark = Regex("""(?:document|post|blog|article|editor|se)?(?:title|제목)(?:field|input|text|을?입력(?:하세요|해주세요)?)?""",RegexOption.IGNORE_CASE)
private val bodyMark = Regex("""(?:document|post|blog|article|editor|se)?(?:body|content|본문|내용)(?:field|input|area|text|(?:을|를)?입력(?:하세요|해주세요)?)?""",RegexOption.IGNORE_CASE)
private fun editorKey(s: CharSequence?) = s?.toString().orEmpty().substringAfterLast('/').replace(Regex("""[\s_.…!·-]+"""),"")
private fun AccessibilityNodeInfo.marked(pattern: Regex): Boolean =
    listOf(hintText,labeledBy?.text,viewIdResourceName,contentDescription?.takeUnless { it == text },
        text?.takeIf { isShowingHintText || !isInputField() }).any { pattern.matches(editorKey(it)) }

internal fun writingLabel(node: AccessibilityNodeInfo) = when {
    node.marked(titleMark) -> tr(R.string.post_title)
    node.marked(bodyMark) -> tr(R.string.post_body)
    else -> null
}

internal fun isWritingField(node: AccessibilityNodeInfo): Boolean {
    if (!node.isInputField() || !node.isEnabled || !node.isVisibleToUser) return false
    val resource = node.viewIdResourceName.orEmpty().substringAfterLast('/')
    val hints = listOfNotNull(node.hintText?.toString(), node.labeledBy?.text?.toString(), node.contentDescription?.toString()?.takeUnless { it == node.text?.toString() },
        node.text?.toString()?.takeIf { node.isShowingHintText })
    if ((hints + resource).any(fieldRisk::containsMatchIn)) return false
    return hints.any { fieldCaption.matches(it.trim()) } ||
        fieldResource.matches(resource.lowercase(Locale.ROOT).replace(Regex("[_.-]"),""))
}

private fun Observation.editorChrome(): List<String> {
    val fields = nodes.filterValues { it.isInputField() }.keys
    val labels = nodes.filterKeys { key -> fields.none { key == it || key.startsWith("$it.") } }.values
        .flatMap { listOfNotNull(it.text?.toString(),it.contentDescription?.toString()) }
    return labels + fields.flatMap { id -> nodes.getValue(id).let { node -> listOfNotNull(node.hintText?.toString(),
        node.contentDescription?.toString()?.takeUnless { it == node.text?.toString() },node.viewIdResourceName?.substringAfterLast('/')) } }
}

internal fun isPublishLabel(value: String) = publishLabel.matches(value.buttonCaption())
// beta.46: on Chrome the top 발행 button opens the publish settings panel and on the blog app the
// top 등록 opens the publish options; the FINAL 발행/등록 sits inside that panel. The final control is
// recognised by the open publish panel cues (category/visibility/tags/time ...) or a 발행 confirm prompt.
private val publishPanelCue = Regex("""카테고리|공개\s*설정|전체\s*공개|이웃\s*공개|태그\s*편집|발행\s*시간|댓글\s*허용|공감\s*허용|예약\s*발행|발행\s*설정""", RegexOption.IGNORE_CASE)
private val publishConfirmPrompt = Regex("""(?:발행|등록|게시)\s*(?:을|를)?\s*(?:하시겠|할까요|하겠습니까|확정할까요)""", RegexOption.IGNORE_CASE)
internal fun publishPanelOpen(chrome: List<String>): Boolean {
    val joined = chrome.joinToString("\n")
    if (publishConfirmPrompt.containsMatchIn(joined)) return true
    return publishPanelCue.findAll(joined).map { it.value }.distinct().count() >= 2
}
internal fun Observation.publishPanelOpen(): Boolean = publishPanelOpen(editorChrome() + panes)
private fun Observation.hasComposerControls() = nodes.any { (id,n) ->
    n.isClickable && !n.isEditable && clickControl(id)?.label?.let { isDraftLabel(it) || publishLabel.matches(it.buttonCaption()) } == true
}

private val navigationLabel = Regex("""(?:검색(?:창|하기)?|메뉴|전체\s*메뉴|홈|프로필|내\s*(?:블로그|글)|블로그(?:씨\s*질문)?|글\s*(?:쓰기|작성)|새\s*(?:글|메모)|작성|뒤로|닫기|건너뛰기|search|menu|home|profile|my (?:blog|posts)|write|compose|new (?:post|note)|back|close|skip)""",RegexOption.IGNORE_CASE)

internal fun Observation.isDraftInput(node: AccessibilityNodeInfo): Boolean =
    isWritingField(node) && hasComposerControls() && editorChrome().none(guardedContext::containsMatchIn)

internal data class BodyAnchor(val id: String, val area: Rect, val marked: Boolean)
internal fun hasProtectedEditorContext(text: String) = finalConfirmPrompt.containsMatchIn(text)

internal fun Observation.safeEditorChrome() = panes.none { finalConfirmPrompt.containsMatchIn(it) }

internal fun Observation.allowsPublishConfirmation(chrome: List<String> = editorChrome() + panes) = nodes.values.any(::isWritingField) ||
    composerSettings.count { marker -> chrome.any(marker::containsMatchIn) } >= 2

// beta.46: the owner confirmation switch no longer turns every 확인 into a prompt. A screen-wide
// prompt is only raised when a pane title itself carries a final confirmation prompt; a dialog's
// own prompt text is checked per tapped 확인 node (finalConfirmContext).
internal fun Observation.confirmPrompts(chrome: List<String> = editorChrome() + panes): Boolean =
    panes.any { finalConfirmPrompt.containsMatchIn(it) }

internal fun AccessibilityNodeInfo.controlRisk(composer: Boolean, confirm: Boolean, rewardGroup: Boolean, draftDelete: Boolean = false, allowEditConfirm: Boolean = false, finalPublish: Boolean = false, promptContext: Boolean? = null, editContext: List<String>? = null): ControlRisk? {
    val field = isInputField()
    val captions = listOfNotNull(contentDescription, hintText, if (field) null else text)
        .map { it.toString().buttonCaption() }
    val resource = viewIdResourceName?.substringAfterLast('/').orEmpty()
    if (isPassword || protectedResource(resource) ||
        field && (fieldRisk.containsMatchIn(resource) || captions.any(fieldRisk::containsMatchIn))) return ControlRisk.PROTECTED
    val container = !isClickable && !isCheckable && !field && childCount > 0
    // beta.46: a 확인 inside the blog app's category/tag editing dialog only confirms the edit.
    // beta.47: the dialog context comes from the walked observation tree when the caller has one,
    // so no synchronous getChild()/parent IPC runs inside the validation path.
    val editOk = allowEditConfirm && captions.any(::isEditConfirmLabel) &&
        editDialogConfirmAllowed(packageName?.toString().orEmpty(), editContext ?: editDialogContextTexts(), captions.first(::isEditConfirmLabel))
    // A 확인/제출/신청 button is prompted only when the dialog around this node asks to confirm a
    // final payment, account delete or publish.
    val promptCue = captions.any(::isOrdinaryPromptLabel) && (promptContext ?: finalConfirmContextTexts())
    val publishCtx = finalPublish
    val risk = captions.mapNotNull {
        if (container && isRewardHeading(it)) return@mapNotNull null
        buttonRisk(it, confirm || promptCue, rewardGroup, composer && publishLabel.matches(it),
            draftDelete && isDraftDeleteLabel(it), editOk, publishCtx && isPublishLabel(it))
    }.maxOrNull()
    return if (!isEnabled && (isClickable || field)) maxOf(ControlRisk.INCOMPLETE, risk ?: ControlRisk.INCOMPLETE) else risk
}

// ---- beta.47: dialog context from the already-walked observation (no live node IPC) -------------
// Walking node.parent/node.getChild synchronously inside the action check could block for minutes
// on a busy WebView. The observation already holds every walked node under its path, so the
// ancestor subtrees are read from that snapshot instead.
internal fun nodeAncestorPaths(id: String): List<String> {
    val out = ArrayList<String>()
    var cut = id
    while (cut.isNotEmpty()) {
        out.add(cut)
        cut = cut.substringBeforeLast('.', "")
    }
    return out
}
internal fun Observation.ancestorPaths(id: String): List<String> = nodeAncestorPaths(id)

internal fun Observation.subtreeTexts(id: String, limit: Int = 140): List<String> {
    val out = ArrayList<String>()
    for ((path, node) in nodes) {
        if (out.size >= limit) break
        if (path != id && !path.startsWith("$id.")) continue
        node.paneTitle?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
    }
    return out
}

internal fun Observation.confirmPromptAround(id: String): Boolean {
    for (ancestor in ancestorPaths(id).take(12)) {
        if (subtreeTexts(ancestor).any { finalConfirmPrompt.containsMatchIn(it) }) return true
    }
    return false
}

internal fun Observation.editDialogContextAround(id: String): List<String> {
    for (ancestor in ancestorPaths(id).take(14)) {
        val texts = subtreeTexts(ancestor)
        if (texts.any { editDialogCue.containsMatchIn(it) }) return texts
    }
    return emptyList()
}

// Texts of this node's subtree (capped, for dialog context checks only).
private fun AccessibilityNodeInfo.editDialogTexts(): List<String> {
    val out = ArrayList<String>()
    var visited = 0
    fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (visited >= 140 || depth > 20) return
        visited++
        node.paneTitle?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
    }
    walk(this, 0)
    return out
}

// True when an ancestor dialog subtree around this node contains a final confirmation prompt.
private fun AccessibilityNodeInfo.finalConfirmContextTexts(): Boolean {
    var node: AccessibilityNodeInfo? = this
    var depth = 0
    while (node != null && depth < 12) {
        val texts = node.editDialogTexts()
        if (texts.any { finalConfirmPrompt.containsMatchIn(it) }) return true
        node = try { node.parent } catch (_: Throwable) { null }
        depth++
    }
    return false
}

internal fun AccessibilityNodeInfo.editDialogConfirmAllowed(pkg: String): Boolean =
    editDialogConfirmAllowed(pkg, editDialogContextTexts(), "확인")

// The texts of the lowest ancestor subtree that carries a category/tag editing cue.
private fun AccessibilityNodeInfo.editDialogContextTexts(): List<String> {
    var node: AccessibilityNodeInfo? = this
    var depth = 0
    while (node != null && depth < 14) {
        val texts = node.editDialogTexts()
        if (texts.any { editDialogCue.containsMatchIn(it) }) return texts
        node = try { node.parent } catch (_: Throwable) { null }
        depth++
    }
    return emptyList()
}

private val cancelWriting = Regex("""(?:글\s*)?작성\s*취소|cancel (?:writing|post|editing)|discard (?:draft|post)""", RegexOption.IGNORE_CASE)
private val qualifiedTitle = Regex("""(?:document|blog|post|article|se)title(?:input|field|text)?""")
// When the title field is scrolled out of the tree the focused post body itself is the anchor.
// titleVisible=false marks that case, so cursor edits no longer expect a title node.
internal data class CursorBody(val title: AccessibilityNodeInfo, val chrome: AccessibilityNodeInfo, val point: Point?, val titleVisible: Boolean = true)

private fun Observation.writingChrome(): AccessibilityNodeInfo? = nodes.values.firstOrNull { node ->
    node.isEnabled && !node.isInputField() &&
        listOf(node.text, node.contentDescription).any { value ->
            val label = value?.toString()?.buttonCaption().orEmpty()
            cancelWriting.matches(label) || isPublishLabel(label) || isDraftLabel(label)
        }
}

private fun Observation.titledCursorBody(inputs: Map<String, AccessibilityNodeInfo>): CursorBody? {
    val (titleId, title) = inputs.entries.singleOrNull { it.value.titleField() } ?: return null
    if (pkg != "com.nhn.android.blog" && !qualifiedTitle.matches(editorKey(title.viewIdResourceName).lowercase(Locale.ROOT))) return null
    val chrome = writingChrome()
        ?: title.takeIf { pkg == "com.nhn.android.blog" && editorKey(it.viewIdResourceName).equals("documenttitle", ignoreCase = true) }
        ?: return null
    val screen = body.optJSONArray("screenBounds") ?: return null
    val bounds = title.screenBounds()
    val frame = Rect(screen.getInt(0), screen.getInt(1), screen.getInt(2), screen.getInt(3))
    if (bounds.isEmpty || !frame.contains(bounds.centerX(), bounds.centerY())) return null
    val x = bounds.left + bounds.width() / 3
    val stride = (bounds.height() / 2).coerceIn(8, maxOf(8, frame.height() / 16))
    val y = (1..6).map { bounds.bottom + stride * it }.firstOrNull { y ->
        y < frame.bottom && nodes.none { (id, node) ->
            id != titleId && !titleId.startsWith(id + ".") && node.screenBounds().contains(x, y) &&
                (node.isClickable || node.isInputField() || node.isCheckable || !node.contentDescription.isNullOrBlank() || !node.text.isNullOrBlank())
        }
    }
    return CursorBody(title, chrome, y?.let { Point(x, it) })
}

// After tapping the post text the title field can leave the accessibility tree. The body is then
// the only editable field; the writing chrome (cancel / publish) must still be on screen.
private fun Observation.bodyCursorBody(inputs: Map<String, AccessibilityNodeInfo>): CursorBody? {
    val body = inputs.entries.filter { (_, node) -> !node.titleField() && node.ordinaryBodyField() && !node.isPassword }
        .singleOrNull()?.takeIf { (_, node) -> node.isEnabled }?.value ?: return null
    val chrome = writingChrome()
        ?: previousCursorBody?.chrome?.takeIf { old -> nodes.values.any { it.sameWritingControl(old) } }
        ?: return null
    return CursorBody(body, chrome, point = null, titleVisible = false)
}

internal fun Observation.findCursorBody(): CursorBody? {
    if (!bodyImeAllowed || Build.VERSION.SDK_INT < 33 || !safeEditorChrome()) return null
    val inputs = nodes.filterValues { it.isEnabled && it.isInputField() }
    if (inputs.isEmpty()) {
        val previous = previousCursorBody ?: return null
        if (previous.chrome == previous.title || nodes.values.none { node -> node.sameWritingControl(previous.chrome) }) return null
        val titleOnScreen = previous.titleVisible && nodes.values.any { it == previous.title }
        return previous.copy(point = null, titleVisible = titleOnScreen)
    }
    if (inputs.entries.singleOrNull { it.value.titleField() } != null) titledCursorBody(inputs)?.let { return it }
    return bodyCursorBody(inputs)
}

private fun AccessibilityNodeInfo.sameWritingControl(other: AccessibilityNodeInfo) = this == other &&
    text?.toString() == other.text?.toString() && contentDescription?.toString() == other.contentDescription?.toString()

internal fun Observation.sameCursorComposer(source: Observation, requireTitle: Boolean): Boolean {
    val original = source.cursorBody ?: return false
    if (pkg != source.pkg || window != source.window || !bodyImeAllowed || !safeEditorChrome()) return false
    if (!original.titleVisible) {
        val current = cursorBody ?: return false
        return !current.titleVisible && current.title == original.title
    }
    if (nodes.values.none { it.sameWritingControl(original.chrome) }) return false
    val titles = nodes.values.filter { it.isInputField() && it.titleField() }
    if (titles.isEmpty()) {
        if (original.chrome == original.title) return false
        if (!requireTitle) return true
        val current = cursorBody ?: return false
        return current.title == original.title || (!current.titleVisible && current.chrome == original.chrome)
    }
    return titles.size == 1 && titles.first() == original.title && titles.first().text?.toString() == original.title.text?.toString()
}

internal fun Observation.findBodyAnchor(): BodyAnchor? {
    if (!bodyImeAllowed || Build.VERSION.SDK_INT < 33 || pkg.isEmpty() || !hasComposerControls()) return null
    val title = nodes.filterValues { it.isInputField() && it.marked(titleMark) }.values.singleOrNull() ?: return null
    if (!safeEditorChrome()) return null
    val named = nodes.filterValues { it != title && it.isEnabled && !it.isPassword && it.marked(bodyMark) &&
        listOf(it.hintText,it.contentDescription,it.viewIdResourceName?.substringAfterLast('/')).none { v -> v != null && fieldRisk.containsMatchIn(v) } }
    val surfaces = nodes.filterValues { it.isEnabled && !it.isPassword && it.isEditorSurface() }
    fun innermost(items: Map<String,AccessibilityNodeInfo>) = items.entries.filter { (id,_) -> items.keys.none { it.startsWith("$id.") } }.singleOrNull()
    val marker=innermost(named)
    if (named.isNotEmpty() && marker==null) return null
    val target=when {
        marker==null -> innermost(surfaces)
        marker.value.isInputField() || marker.value.isFocusable || marker.key in surfaces -> marker
        else -> surfaces.entries.filter { marker.key.startsWith(it.key+".") }.maxByOrNull { it.key.length }
    } ?: return null
    val (id,node)=target
    val area=node.screenBounds()
    if (marker!=null && !area.intersect(marker.value.screenBounds())) return null
    val screen = body.optJSONArray("screenBounds") ?: return null
    if (!area.intersect(Rect(screen.getInt(0),screen.getInt(1),screen.getInt(2),screen.getInt(3)))) return null
    if (named.isEmpty()) {
        val titleBounds=title.screenBounds()
        area.top=maxOf(area.top,titleBounds.bottom)
        if (area.height()<titleBounds.height() || area.width()<titleBounds.width()/2) return null
    }
    if (area.isEmpty || !clearPoint(id,area.centerX(),area.centerY())) return null
    if (nodes.any { (other,n) -> other != marker?.key && other.startsWith(id+".") && (n.isClickable || n.isInputField()) && n.screenBounds().contains(area.centerX(),area.centerY()) }) return null
    return BodyAnchor(id,area,marker?.key==id)
}

internal fun Observation.hydratedBody(source: Observation, hostId: String): String? {
    val area=source.bodyAnchor?.takeIf { it.id==hostId }?.area ?: return null
    val host=source.nodes[hostId] ?: return null
    if (pkg!=source.pkg || window!=source.window || nodes[hostId]!=host || !host.isEditorSurface() ||
        !safeEditorChrome() || !hasComposerControls()) return null
    return nodes.entries.singleOrNull { (id,node) ->
        val bounds=node.screenBounds()
        id.startsWith("$hostId.") && node.isEnabled && node.isInputField() && node.supportsSetText() &&
            node.marked(bodyMark) && !node.titleField() && !node.isPassword && area.contains(bounds.centerX(),bounds.centerY()) && clearCenter(id)
    }?.key
}

internal fun AccessibilityNodeInfo.titleField() = marked(titleMark)
private val bodyPrompt = Regex("""(?:글\s*)?(?:본문|내용)(?:을|를)?\s*(?:입력|작성)(?:해\s*주세요|하세요|하기)?[.!…\s]*|(?:start writing|write (?:your|the) (?:post|content)|(?:enter|add) (?:post )?body)(?: here)?[.!…\s]*|(?:add\s+)?body(?:\s+text)?(?:\s*\(optional\))?|본문(?:\s*텍스트)?\s*\(선택(?:\s*사항)?\)""", RegexOption.IGNORE_CASE)
internal fun AccessibilityNodeInfo.hasBodyLabel(): Boolean = marked(bodyMark) ||
    listOf(hintText, contentDescription?.takeUnless { it == text }, text?.takeIf { !isInputField() || isShowingHintText })
        .any { it != null && bodyPrompt.matches(it.toString().trim()) }

internal fun namedBodyEditor(hint: CharSequence?, name: String?) =
    listOf(hint, name).any { it != null && (bodyMark.matches(editorKey(it)) || bodyPrompt.matches(it.toString().trim())) }

internal fun bodyEditorInfo(hint: CharSequence?, name: String?): Boolean =
    listOf(hint,name).none { value -> value != null && (fieldRisk.containsMatchIn(value) || titleMark.matches(editorKey(value))) }

private fun Observation.buttonGuard(selected: ClickControl, chrome: List<String>, draftDelete: Boolean = false, allowEditConfirm: Boolean = false): ControlRisk? {
    val caption = selected.label.buttonCaption()
    val reward = isRewardAction(caption)
    val confirm = confirmPrompts(chrome)
    val composer = publishLabel.matches(caption) && allowsPublishConfirmation(chrome)
    val branch = nodes.filterKeys { it == selected.id || it.startsWith(selected.id + ".") }.values
    val editContext = if (allowEditConfirm && isEditConfirmLabel(caption)) editDialogContextAround(selected.id) else null
    val editOk = allowEditConfirm && isEditConfirmLabel(caption) &&
        editDialogConfirmAllowed(pkg, editContext.orEmpty(), caption)
    val promptContext = confirmPromptAround(selected.id)
    val finalPublish = publishPanelOpen(chrome)
    return (branch.mapNotNull { it.controlRisk(composer, confirm, reward, draftDelete, editOk, finalPublish, promptContext, editContext) } +
        listOfNotNull(buttonRisk(caption, confirm, reward, composer, draftDelete && isDraftDeleteLabel(caption), editOk, finalPublish && isPublishLabel(caption)))).maxOrNull()
}

// The text a screen shows: walked node labels plus the editor chrome and pane titles. Used for the
// one draft-cleanup exception (Naver Blog 임시저장 목록의 선택 삭제) when no raw walk is available.
private fun Observation.screenTexts(): List<String> =
    nodes.values.flatMap { node -> listOfNotNull(node.text?.toString(), node.contentDescription?.toString()) } + editorChrome() + panes

// The raw tree labels collected by the walk (all windows of the app, not cut by the summary node
// budget) are what the draft-cleanup check uses: the 임시저장 list's bottom bar (선택 삭제) sits
// below the summary node cut (maxNodes), so an observation summary alone said false on the phone.
internal fun Observation.draftDeleteTexts(): List<String> =
    if (rawTexts.isNotEmpty()) rawTexts + panes + editorChrome() else screenTexts()
internal fun Observation.draftDeleteEvidence(): DraftDeleteEvidence = draftDeleteEvidence(pkg, draftDeleteTexts())
internal fun Observation.draftDeleteScreen(): Boolean = draftDeleteEvidence().allowed

internal fun Observation.recoverableClickBlock(action: JSONObject): PointerBlocked? {
    val chrome = editorChrome() + panes
    if (chrome.any(guardedContext::containsMatchIn) || panes.any(::protectedPane)) return null
    val selected = intendedNodeId(action, this)?.let(::clickControl) ?: return null
    val node = nodes[selected.id] ?: return null
    val editConfirm = pkg == BLOG_APP_PACKAGE && isEditConfirmLabel(selected.label)
    val risk = buttonGuard(selected, chrome, draftDeleteScreen(), editConfirm) ?: return null
    // A named bottom tab and a picture tap must both be rejected before sending any input.
    // Its own label can also match isTransactionTitle, so check the tab's location first.
    val bounds = node.screenBounds()
    val screen = body.optJSONArray("screenBounds")
    if (risk == ControlRisk.PROTECTED && screen?.length()==4 && !node.isPassword && !node.isInputField() &&
        selected.label.buttonCaption().trim().lowercase() in setOf("결제","결제 탭","payment","payment tab","pay")) {
        val window = android.graphics.Rect(screen.getInt(0),screen.getInt(1),screen.getInt(2),screen.getInt(3))
        if (window.contains(bounds) && bounds.centerY() >= window.top + window.height()*4/5 &&
            bounds.height() <= window.height()/6 && bounds.width() <= window.width()*2/5)
            return PointerBlocked(risk,node.className?.toString().orEmpty(),bounds,live=false)
    }
    if (chrome.any(::isTransactionTitle)) return null
    if (risk == ControlRisk.PROTECTED && (!chrome.any(::isBenefitSurface) || !offerWarning(selected.label) ||
        node.isPassword || node.isInputField() || protectedResource(node.viewIdResourceName.orEmpty().substringAfterLast('/')))) return null
    return PointerBlocked(risk, node.className?.toString().orEmpty(), bounds, live = true, stopOnLive = false)
}

private fun Observation.blogContentScreen(): Boolean {
    if (pkg != BLOG_APP_PACKAGE) return false
    val guarded = (editorChrome() + panes).any(guardedContext::containsMatchIn)
    val controls = nodes.values.filter { it.isClickable && !it.isInputField() }.flatMap { node ->
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
    }
    val texts = nodes.values.flatMap { node ->
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
    }
    val content = texts.any { it.length >= 12 && isBlogContentLabel(it) }
    return isBlogContentScreen(pkg, controls, guarded, content)
}

internal fun Observation.operatorNeedsOwner(action: JSONObject, label: String?): Boolean {
    if (pkg.isEmpty()) return true
    val chrome = editorChrome() + panes
    // The Naver Blog app lists post titles that can mention prices or words like 구매/삭제. Those
    // cards are article content, not a checkout, so a click on such a title stays allowed.
    val blogContent = blogContentScreen()
    val id = intendedNodeId(action, this)
    return when (action.getString("type")) {
        "POINTER_TAP" -> !bodyImeAllowed || body.optBoolean("truncated") && !body.optBoolean("previewChecked")
        "TYPE_AT_POINT" -> !bodyImeAllowed
        "ENTER" -> !bodyImeAllowed
        "TYPE_BODY", "DELETE_CHARS", "REPLACE_TEXT", "KEY", "MOVE_CURSOR", "SELECT_TEXT", "SELECT_RANGE" -> cursorBody == null
        "TYPE", "TYPE_KEYS" -> {
            val field = nodes[id] ?: return true
            if (id == bodyAnchor?.id) return false
            val hints = listOfNotNull(field.hintText, field.contentDescription?.takeUnless { it == field.text }, field.viewIdResourceName?.substringAfterLast('/'))
            !field.isInputField() || !field.isEnabled || field.isPassword ||
                (action.getString("type") == "TYPE" && !field.supportsSetText()) ||
                hints.any { fieldRisk.containsMatchIn(it) || protectedLabel(it) }
        }
        "CLICK" -> {
            val caption = label?.buttonCaption().orEmpty()
            val selected = id?.let(::clickControl)
            if (caption.isBlank() || selected == null || selected.label != label) return true
            val draftDelete = isDraftDeleteLabel(caption) && draftDeleteScreen()
            if (blogContent && isBlogContentLabel(caption)) return false
            if (draftDelete) return false
            val editConfirm = pkg == BLOG_APP_PACKAGE && isEditConfirmLabel(caption)
            buttonGuard(selected, chrome, draftDelete, editConfirm) != null
        }
        "BACK", "SCROLL" -> false
        else -> true
    }
}
