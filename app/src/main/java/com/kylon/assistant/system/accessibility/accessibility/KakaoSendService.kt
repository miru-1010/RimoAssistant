package com.kylon.assistant.system.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import kotlinx.coroutines.CompletableDeferred

/** 카카오톡 화면 구조에 의존하는 보조 기능. 확실하지 않으면 아무것도 누르지 않는다. */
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
