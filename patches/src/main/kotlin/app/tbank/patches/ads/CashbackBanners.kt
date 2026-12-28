package app.tbank.patches.ads

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.smali.ExternalLabel
import app.shared.fieldReferenceOrNull
import com.android.tools.smali.dexlib2.AccessFlags

private const val GAINS_ACTIVITY = "Lru/tinkoff/mb/feature/gains/ui/bind/presentation/flow/GainsFlowActivity;"
private const val WEB_VIEW = "Landroid/webkit/WebView;"

private object CorePageFinished : Fingerprint(
    name = "onPageFinished",
    returnType = "V",
    parameters = listOf(WEB_VIEW, "Ljava/lang/String;"),
    // The legacy client also clears history, but only the core client guards it atomically.
    filters = listOf(
        methodCall(definingClass = WEB_VIEW, name = "getProgress"),
        methodCall(definingClass = WEB_VIEW, name = "getTitle"),
        methodCall(definingClass = "Ljava/util/concurrent/atomic/AtomicBoolean;", name = "compareAndSet"),
        methodCall(definingClass = WEB_VIEW, name = "clearHistory"),
    ),
)

private object ViewTreeLifecycleOwner : Fingerprint(
    returnType = "Landroidx/lifecycle/LifecycleOwner;",
    parameters = listOf("Landroid/view/View;"),
    custom = { method, owner ->
        owner.type.startsWith("Landroidx/lifecycle/") &&
            AccessFlags.PUBLIC.isSet(method.accessFlags) && AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.instructionsOrNull?.any { it.fieldReferenceOrNull()?.name == "view_tree_lifecycle_owner" } == true
    },
)

internal fun BytecodePatchContext.hideCashbackBanners() {
    // The core WebView client is shared with card details. Only the decor view of
    // GainsFlowActivity has the cashback activity as its lifecycle owner.
    if (classDefByOrNull(GAINS_ACTIVITY) == null) throw PatchException("TBank: missing GainsFlowActivity")
    val owner = ViewTreeLifecycleOwner.matchAllOrNull()?.singleOrNull()?.originalMethod
        ?: throw PatchException("TBank: expected one AndroidX view tree lifecycle owner lookup")
    val callback = CorePageFinished.matchAllOrNull()?.singleOrNull()?.method
        ?: throw PatchException("TBank: expected one core WebView page callback")
    val registers = callback.implementation!!.registerCount
    if (registers !in 5..16) throw PatchException("TBank: unexpected WebView callback registers")
    callback.addInstructionsWithLabels(
        0,
        """
            if-eqz p1, :stock
            invoke-virtual {p1}, Landroid/view/View;->getRootView()Landroid/view/View;
            move-result-object v0
            invoke-static {v0}, $owner
            move-result-object v0
            instance-of v0, v0, $GAINS_ACTIVITY
            if-eqz v0, :stock
            const-string v0, "$cashbackScript"
            const/4 v1, 0x0
            invoke-virtual {p1, v0, v1}, Landroid/webkit/WebView;->evaluateJavascript(Ljava/lang/String;Landroid/webkit/ValueCallback;)V
        """,
        ExternalLabel("stock", callback.getInstruction(0)),
    )
    println("Remove TBank ads: enabled cashback banner filtering in GainsFlowActivity.")
}

// Both inline promos on 8.9.1 are full-width buttons with a separate top-right
// dismiss icon. Keep reward progress, category pickers and partner carousels.
private val cashbackScript = """
    (() => {
        if (window.morpheCashbackObserver) return;
        const hidden = new Map();
        const isPromo = button => {
            const label = button.textContent + ' ' + (button.getAttribute('aria-label') || '');
            return /розыгрыш|выгода от|скидка.+промокод/i.test(label.replaceAll(String.fromCharCode(160), ' '));
        };
        const filter = () => {
            const root = document.getElementById('root');
            const cashback = root && root.textContent.replaceAll(String.fromCharCode(160), ' ').includes('Кэшбэк и бонусы');
            for (const [card, saved] of hidden) {
                if (cashback && root.contains(card) && card.contains(saved.button) && isPromo(saved.button)) continue;
                card.style.setProperty('display', saved.display, saved.priority);
                hidden.delete(card);
            }
            if (!cashback) return;
            for (const button of root.querySelectorAll('button,[role=button]')) {
                if (!isPromo(button)) continue;
                const box = button.getBoundingClientRect();
                if (box.width < root.clientWidth * 0.75 || box.height < 60) continue;
                for (let card = button.parentElement; card && card !== root; card = card.parentElement) {
                    const bounds = card.getBoundingClientRect();
                    if (bounds.height > box.height + 8 || bounds.width > box.width + 8) break;
                    const dismiss = Array.from(card.querySelectorAll('svg,img,[role=img]')).some(icon => {
                        if (button.contains(icon)) return false;
                        const r = icon.getBoundingClientRect();
                        return r.width > 0 && r.width <= 32 && r.height > 0 && r.height <= 32 &&
                            Math.abs(r.right - box.right) <= 32 && Math.abs(r.top - box.top) <= 32;
                    });
                    if (dismiss) {
                        hidden.set(card, {button, display: card.style.display, priority: card.style.getPropertyPriority('display')});
                        card.style.setProperty('display', 'none', 'important');
                        break;
                    }
                }
            }
        };
        let pending = false;
        const schedule = () => {
            if (pending) return;
            pending = true;
            requestAnimationFrame(() => { pending = false; filter(); });
        };
        const observer = new MutationObserver(schedule);
        observer.observe(document, {subtree: true, childList: true, characterData: true, attributeFilter: ['aria-label']});
        window.addEventListener('resize', schedule);
        window.morpheCashbackObserver = observer;
        filter();
    })();
""".trimIndent().lines().joinToString(" ") { it.trim() }
