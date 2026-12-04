package com.kylon.assistant.system.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import kotlinx.coroutines.CompletableDeferred

/** 카카오톡 자동 전송 및 현재 화면 텍스트 추출 보조 서비스. */
class KakaoSendService : AccessibilityService() {

    private enum class Step { SEARCH, TYPE_NAME, PICK, TYPE_BODY, SEND }
    private class Job(val name: String, val body: String) {
        var step = Step.SEARCH
        val result = CompletableDeferred<Boolean>()
        val deadline = System.currentTimeMillis() + 14_000L
    }
    private var job: Job? = null

    override fun onServiceConnected() { instance = this }
    override fun onInterrupt() = disarm()
    override fun onDestroy() {
        disarm()
        instance = null
        super.onDestroy()
    }

    fun arm(name: String, body: String): CompletableDeferred<Boolean> {
        disarm()
        return Job(name, body).also { job = it }.result
    }

    fun disarm() {
        job?.result?.complete(false)
        job = null
    }

    /** 사용자가 요청할 때만 호출되어 현재 활성 창의 화면 텍스트를 추출한다. */
    fun captureScreenText(maxChars: Int = 3500): String {
        val root = rootInActiveWindow ?: return ""
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg == packageName) return ""

        val lines = ArrayList<String>(64)
        var totalLen = 0

        fun walk(node: Node, depth: Int) {
            if (depth > 40 || totalLen >= maxChars) return
            if (!node.isVisibleToUser) return

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val candidate = when {
                text.isNotEmpty() -> text
                desc.isNotEmpty() && !node.isClickable -> desc
                else -> ""
            }
            if (candidate.isNotEmpty() && lines.lastOrNull() != candidate) {
                lines += candidate
                totalLen += candidate.length + 1
            }

            for (i in 0 until node.childCount) {
                if (totalLen >= maxChars) break
                node.getChild(i)?.let { walk(it, depth + 1) }
            }
        }

        walk(root, 0)
        if (lines.isEmpty()) return ""

        val header = if (pkg.isNotEmpty()) "[현재 앱: $pkg]\n" else ""
        return (header + lines.joinToString("\n")).take(maxChars)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val j = job ?: return
        if (System.currentTimeMillis() > j.deadline) return disarm()
        val root = rootInActiveWindow ?: return
        if (root.packageName != "com.kakao.talk") return
        val nodes = mutableListOf<Node>()
        fun walk(n: Node) {
            nodes += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(::walk)
        }
        walk(root)
        val edit = nodes.firstOrNull { it.isEditable }

        when (j.step) {
            Step.SEARCH -> nodes.firstOrNull { it.contentDescription?.toString()?.contains("검색") == true }
                ?.let { if (click(it)) j.step = Step.TYPE_NAME }
            Step.TYPE_NAME -> if (edit != null && setText(edit, j.name)) j.step = Step.PICK
            Step.PICK -> {
                val hits = nodes.filter { !it.isEditable && it.text?.toString() == j.name }
                // 같은 이름이 둘 이상이면 고르지 않는다
                if (hits.size == 1 && click(hits[0])) j.step = Step.TYPE_BODY
            }
            Step.TYPE_BODY -> {
                val titleOk = nodes.any { !it.isEditable && it.text?.toString() == j.name }
                if (titleOk && edit != null && edit.text?.toString() != j.name && setText(edit, j.body)) {
                    j.step = Step.SEND
                }
            }
            Step.SEND -> {
                val ready = edit?.text?.toString() == j.body &&
                    nodes.any { !it.isEditable && it.text?.toString() == j.name }
                val button = nodes.firstOrNull { it.contentDescription?.toString() in listOf("전송", "보내기") }
                if (ready && button != null && click(button)) {
                    j.result.complete(true)
                    job = null
                }
            }
        }
    }

    private fun click(node: Node): Boolean {
        var n: Node? = node
        while (n != null && !n.isClickable) n = n.parent
        return n?.performAction(Node.ACTION_CLICK) == true
    }

    private fun setText(node: Node, value: String) = node.performAction(
        Node.ACTION_SET_TEXT,
        Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
    )

    companion object {
        var instance: KakaoSendService? = null
            private set
    }
}