package org.logh7.ops

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.time.Instant

/** Timed account sanctions of the operator page (checklist §14). Times are epoch seconds. Author: Peppone Choi. */
interface AccountSanctionAdmin {
    enum class Kind { SUSPEND, MUTE }
    data class Active(val account: String, val kind: Kind, val until: Long)
    fun active(): List<Active>
    /** Starts or re-times the sanction; false when the login account does not exist. */
    fun start(account: String, kind: Kind, minutes: Long): Boolean
    /** False when no such sanction is running. */
    fun lift(account: String, kind: Kind): Boolean
}

internal const val MAX_SANCTION_MINUTES = 366L * 24 * 60
private val sanctionAccount = Regex("[A-Za-z0-9._-]{1,30}")

internal fun Route.accountSanctionRoutes(control: AccountSanctionAdmin?, port: Int, audit: OpsAudit?) {
    post("/admin/account/sanction") {
        if (control == null) return@post call.respondText("계정 제재 기능을 사용할 수 없습니다.", status = HttpStatusCode.ServiceUnavailable)
        val form = call.adminForm(port) ?: return@post
        val account = form["account"].orEmpty().takeIf(sanctionAccount::matches)
        val kind = AccountSanctionAdmin.Kind.entries.firstOrNull { it.name.lowercase() == form["kind"] }
        val mode = form["mode"]?.takeIf { it == "start" || it == "lift" }
        val minutes = form["minutes"]?.toLongOrNull()?.takeIf { it in 1..MAX_SANCTION_MINUTES }
        val reason = form["reason"].orEmpty().trim().takeIf(::validNotice)
        val valid = account != null && kind != null && mode != null && reason != null && (mode == "lift" || minutes != null)
        val label = if (kind == AccountSanctionAdmin.Kind.SUSPEND) "접속 정지" else "채팅 금지"
        call.audited(audit, OpsAction.ACCOUNT_SANCTION, form["operator"],
            details = if (!valid) "invalid" else "$account $mode ${kind!!.name.lowercase()}" +
                (if (mode == "start") " ${minutes}m" else "") + " $reason",
            messages = mapOf(OpsOutcome.INVALID to "계정, 제재, 기간, 사유를 확인하세요.",
                OpsOutcome.NOT_FOUND to if (mode == "lift") "진행 중인 제재가 없습니다." else "없는 계정입니다.",
                OpsOutcome.CHANGED to if (mode == "lift") "${label}를 해제했습니다." else "${label}를 적용했습니다.")) {
            when {
                !valid -> OpsOutcome.INVALID
                if (mode == "start") control.start(account!!, kind!!, minutes!!) else control.lift(account!!, kind!!) -> OpsOutcome.CHANGED
                else -> OpsOutcome.NOT_FOUND
            }
        }
    }
}

internal fun StringBuilder.accountSanctionSection(control: AccountSanctionAdmin, esc: (Any?) -> String) {
    val active = control.active()
    append("<h2>계정 제재</h2><p>접속 정지는 접속 중인 연결도 끊는다. 채팅 금지는 채팅·메신저 대화·개인 편지를 막고 플레이는 막지 않는다. 기간이 지나면 저절로 풀린다.</p>")
    if (active.isEmpty()) append("<p>진행 중인 제재가 없습니다.</p>")
    else {
        append("<table><thead><tr><th>계정</th><th>제재</th><th>끝나는 시각(UTC)</th></tr></thead><tbody>")
        for (entry in active) append("<tr><td>").append(esc(entry.account)).append("</td><td>")
            .append(if (entry.kind == AccountSanctionAdmin.Kind.SUSPEND) "접속 정지" else "채팅 금지").append("</td><td>")
            .append(esc(Instant.ofEpochSecond(entry.until))).append("</td></tr>")
        append("</tbody></table>")
    }
    append("<form method=\"post\" action=\"/admin/account/sanction\"><label>운영자 <input name=\"operator\" pattern=\"[A-Za-z0-9._-]{1,64}\" required></label> ")
    append("<label>계정 <input name=\"account\" pattern=\"[A-Za-z0-9._-]{1,30}\" required></label> ")
    append("<label>조작 <select name=\"mode\"><option value=\"start\">적용</option><option value=\"lift\">해제</option></select></label> ")
    append("<label>제재 <select name=\"kind\"><option value=\"mute\">채팅 금지</option><option value=\"suspend\">접속 정지</option></select></label> ")
    append("<label>기간 <select name=\"minutes\"><option value=\"60\">1시간</option><option value=\"1440\">1일</option>")
    append("<option value=\"4320\">3일</option><option value=\"10080\">7일</option><option value=\"43200\">30일</option></select></label> ")
    append("<label>사유 <input name=\"reason\" maxlength=\"60\" required></label> <button>실행</button></form>")
}
