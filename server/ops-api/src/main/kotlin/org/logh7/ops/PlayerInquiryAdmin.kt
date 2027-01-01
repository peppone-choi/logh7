package org.logh7.ops

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.time.Instant

/** Player inquiries sent from the portal, on the operator page (checklist §14). Times are epoch seconds. Author: Peppone Choi. */
interface PlayerInquiryAdmin {
    enum class Category(val label: String) { CONNECTION("접속"), PLAY("플레이"), REPORT("신고"), OTHER("기타") }
    data class Inquiry(val id: Long, val receivedAt: Long, val account: String, val category: Category, val body: String,
        /** What the player pasted from the launcher; empty when nothing was. */
        val launcherError: String,
        /** What the server knew on receipt. */
        val serverVersion: String, val connected: Boolean,
        /** When an operator marked it handled, or null while it is open. */
        val completedAt: Long? = null)
    /** Every stored inquiry, oldest first. */
    fun inquiries(): List<Inquiry>
    /** Marks an open inquiry handled; false when there is no such open inquiry. */
    fun complete(id: Long): Boolean
}

private const val SHOWN_OPEN = 50
private const val SHOWN_COMPLETED = 20

internal fun Route.playerInquiryRoutes(control: PlayerInquiryAdmin?, port: Int, audit: OpsAudit?) {
    post("/admin/inquiry/complete") {
        if (control == null) return@post call.respondText("문의 처리 기능을 사용할 수 없습니다.", status = HttpStatusCode.ServiceUnavailable)
        val form = call.adminForm(port) ?: return@post
        val id = form["inquiry"]?.toLongOrNull()?.takeIf { it > 0 }
        // The audit log names the inquiry by number only; its text stays in the inquiry file.
        call.audited(audit, OpsAction.PLAYER_INQUIRY, form["operator"], details = id?.let { "complete $it" } ?: "invalid",
            messages = mapOf(OpsOutcome.INVALID to "문의 번호를 확인하세요.",
                OpsOutcome.NOT_FOUND to "없는 번호이거나 이미 처리한 문의입니다.",
                OpsOutcome.CHANGED to "문의를 처리 완료로 표시했습니다.")) {
            when {
                id == null -> OpsOutcome.INVALID
                control.complete(id) -> OpsOutcome.CHANGED
                else -> OpsOutcome.NOT_FOUND
            }
        }
    }
}

internal fun StringBuilder.playerInquirySection(control: PlayerInquiryAdmin, esc: (Any?) -> String) {
    val (open, completed) = control.inquiries().partition { it.completedAt == null }
    fun item(inquiry: PlayerInquiryAdmin.Inquiry) {
        append("<h4>").append(inquiry.id).append("번 · ").append(inquiry.category.label).append(" · ").append(esc(inquiry.account)).append("</h4><p>접수 ")
            .append(esc(Instant.ofEpochSecond(inquiry.receivedAt))).append(" · 접수 때 ").append(if (inquiry.connected) "게임 접속 중" else "게임 접속 없음")
            .append(" · 서버 ").append(esc(inquiry.serverVersion))
        inquiry.completedAt?.let { append(" · 처리 ").append(esc(Instant.ofEpochSecond(it))) }
        append("</p><pre style=\"white-space:pre-wrap\">").append(esc(inquiry.body)).append("</pre>")
        if (inquiry.launcherError.isNotEmpty())
            append("<p>런처 오류</p><pre style=\"white-space:pre-wrap\">").append(esc(inquiry.launcherError)).append("</pre>")
    }
    append("<h2>플레이어 문의</h2><p>미처리 ").append(open.size).append("건. 시각은 UTC다.")
    if (open.size > SHOWN_OPEN) append(" 오래된 ").append(SHOWN_OPEN).append("건을 먼저 보여 주고 나머지는 접어 둔다.")
    append("</p>")
    if (open.isNotEmpty()) {
        append("<form method=\"post\" action=\"/admin/inquiry/complete\"><label>운영자 <input name=\"operator\" pattern=\"[A-Za-z0-9._-]{1,64}\" required></label> ")
        append("<label>문의 번호 <input name=\"inquiry\" type=\"number\" min=\"1\" required></label> <button>처리 완료</button></form>")
        open.take(SHOWN_OPEN).forEach(::item)
        if (open.size > SHOWN_OPEN) {
            append("<details><summary>나머지 미처리 문의</summary>")
            open.drop(SHOWN_OPEN).forEach(::item)
            append("</details>")
        }
    }
    if (completed.isNotEmpty()) {
        append("<details><summary>최근 처리한 문의</summary>")
        completed.sortedByDescending { it.completedAt }.take(SHOWN_COMPLETED).forEach(::item)
        append("</details>")
    }
}
