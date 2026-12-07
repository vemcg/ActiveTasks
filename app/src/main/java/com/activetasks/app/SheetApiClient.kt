// Copyright (c) 2026 Vern McGeorge. All rights reserved.
// Updated 2026-12-06, after version v0.2.0-32 feature-convergence 2026-09-26
package com.activetasks.app

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** What a scanned setup QR code carried: either value may be absent (see [parseSetupQr]). */
data class SetupQrPayload(val sheetUrl: String?, val webAppUrl: String?)

/**
 * Apps Script Web App URLs live on script.google.com (`/macros/s/<id>/exec`, or
 * `/a/macros/<domain>/s/<id>/exec` for Workspace accounts); a Google Sheet URL never does.
 * Same classification as MicroTasking's `looksLikeWebAppUrl`.
 */
fun looksLikeWebAppUrl(text: String): Boolean =
    text.startsWith("http", ignoreCase = true) && text.contains("script.google.com/", ignoreCase = true)

/**
 * Splits a scanned setup QR (one URL per line) into its Sheet URL and Web App URL by what each
 * line looks like rather than by position, so a code carrying only the Web App URL, only the Sheet
 * URL, or both (older combined codes) in either order all work. Mirrors MicroTasking's
 * `parseSetupQr`.
 */
fun parseSetupQr(scannedText: String): SetupQrPayload {
    val lines = scannedText.lines().map { it.trim() }.filter { it.isNotEmpty() }
    return SetupQrPayload(
        sheetUrl = lines.firstOrNull { !looksLikeWebAppUrl(it) },
        webAppUrl = lines.firstOrNull { looksLikeWebAppUrl(it) }
    )
}

/**
 * Client for the Apps Script Web App that both ActiveTasks and MicroTasking use to read/write the
 * hidden, protected Importance/Urgency columns (and to delete a fully-completed row). Those two
 * columns are never read via the plain CSV/gviz export used elsewhere in this file/SheetImport.kt
 * - CSV export includes hidden columns' raw data regardless of Sheets-UI hidden state, which
 * would defeat the "invisible to the user" requirement. See SPEC.md "Referral bridge".
 *
 * Contract (v2, 2026-12-06) of MicroTasking's script (scripts/populate_google_sheet.js there):
 *   GET  {webAppUrl}?action=getPriorities
 *        -> {"ok":true,"rows":[{"category","description","taskId","owner","repeatAtMicros"?,
 *           "importance","urgency"}, ...]} - every row with a priority, across every tab, one call.
 *   POST {webAppUrl} {"action":"repair"} -> {"ok":true,"tabs":N}: assigns missing Task IDs and
 *        owners on every tab. Sent once per process start, before the first read.
 *   POST {webAppUrl} {"action":"setPriority"|"setRepeat"|"clearPriority"|"deleteRow","taskId",
 *        "category"?, ["importance","urgency" for setPriority/setRepeat], ["repeatAtMicros" for
 *        setRepeat, "owner" for setRepeat: always sent, "ActiveTasks" or "MicroTasking"]} -> {"ok":true} or {"ok":false,"error","code"?}
 * A row is addressed by `taskId` ALONE - never tab, row number or description; `category` rides
 * along as an advisory hint only and the server ignores it. A request without a taskId is rejected,
 * and this client never sends one (a queued change that has none is dropped, see [sendPendingChange]).
 * `owner` is "MicroTasking" or "ActiveTasks"; `repeatAtMicros` is microseconds since the epoch.
 */
data class SheetPriority(val importance: Float, val urgency: Float, val repeatAtMicros: Long? = null)

/** One referred row as returned by `getPriorities`, before grouping by tab/category. */
data class ReferredRow(
    val category: String,
    val description: String,
    val taskId: String?,
    val priority: SheetPriority,
    /** "MicroTasking" / "ActiveTasks" as the Web App reports it; null from a script that predates ownership. */
    val owner: String? = null
)

/** The owner value of a task that belongs to this app. */
const val OWNER_ACTIVETASKS = "ActiveTasks"
const val OWNER_MICROTASKING = "MicroTasking"

private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 15_000

/**
 * Fetches every currently-referred row (across all tabs) in one call. A row absent from the
 * result has not been referred (no importance/urgency set) and must not be imported - see
 * [toDoItemsFromReferredRows], which callers feed by grouping this list per tab/category.
 *
 * Null means the read failed (network, HTTP error, `ok:false`, unparseable body) - never an empty
 * list, since under the Sheet-definitive sync an empty result removes every item (SPEC.md
 * "Synchronization" > "What a sync does").
 */
/**
 * Asks the Web App to repair every tab (assign missing Task IDs and owners) - the startup pass
 * either app may be the first to run. True when it reported success; a false (old script, network)
 * is not fatal, the read that follows still works on whatever the Sheet already has.
 */
fun repairSheet(appsScriptUrl: String): Boolean =
    postAction(appsScriptUrl, JSONObject().apply { put("action", "repair") }) == SheetWriteOutcome.Success

fun fetchAllPriorities(appsScriptUrl: String): List<ReferredRow>? = runCatching {
    val (responseCode, responseBody) = httpGet("${appsScriptUrl.trimEnd('/')}?action=getPriorities")
    if (responseCode !in 200..299) return@runCatching null
    val json = JSONObject(responseBody)
    if (!json.optBoolean("ok", false)) return@runCatching null
    val rows = json.optJSONArray("rows") ?: return@runCatching null
    (0 until rows.length()).mapNotNull { i ->
        val row = rows.getJSONObject(i)
        val category = row.optString("category")
        val description = row.optString("description")
        if (category.isBlank() || description.isBlank()) return@mapNotNull null
        ReferredRow(
            category = category,
            description = description,
            taskId = row.optString("taskId", "").ifBlank { null },
            priority = SheetPriority(
                importance = row.optDouble("importance", 0.0).toFloat(),
                urgency = row.optDouble("urgency", 0.0).toFloat(),
                repeatAtMicros = if (row.has("repeatAtMicros") && !row.isNull("repeatAtMicros")) row.getLong("repeatAtMicros") else null
            ),
            owner = row.optString("owner", "").ifBlank { null }
        )
    }
}.getOrNull()

/**
 * Result of a write-back POST (setPriority/clearPriority/deleteRow). [RowNotFound] means the Web
 * App itself reported the row doesn't exist anymore (its tab is gone, or its description/taskId no
 * longer matches any row) - not a network/connectivity problem, so retrying the identical request
 * will just keep failing the same way; callers use this to offer removing the item locally instead
 * of leaving it stuck forever. See SPEC.md/PUNCH_LIST.md "Harden against user edits to the shared
 * Sheet".
 */
sealed class SheetWriteOutcome {
    data object Success : SheetWriteOutcome()
    data object RowNotFound : SheetWriteOutcome()
    data class Failure(val message: String?) : SheetWriteOutcome()
}

/**
 * The exact wordings MicroTasking's `doPost` (scripts/populate_google_sheet.js) returns when it
 * can't resolve the target row - an unknown tab, a description that no longer matches any row in
 * that tab, or a taskId no row carries anymore. Matched by substring (case-insensitive) rather than
 * equality so a script that appends extra detail still classifies correctly; wording it doesn't
 * recognize falls back to a generic [SheetWriteOutcome.Failure] - safe, since that keeps the item
 * retryable instead of misclassifying a real network/server error as "confirmed gone".
 *
 * Tech debt: this is v1-contract string-sniffing, not a real error code. MicroTasking's SPEC.md
 * "Sheet connection & API" (PUNCH_LIST.md item 3 here / its item 9) specifies structured
 * `no_such_category`/`no_such_row`/`no_such_task_id`-style codes for the same cases - once that
 * ships and this app moves onto it, replace this list with a code check instead of English text.
 */
private val ROW_NOT_FOUND_MARKERS = listOf(
    "no tab named",
    "no row matching that description",
    "no row with that task id",
    "no_such_row"
)

/**
 * Pure parse of one write-back HTTP response, split out from [postAction] so it's unit-testable
 * (plain JUnit, no server) the same way the rest of this codebase's string/JSON parsing is.
 */
fun parseWriteOutcome(responseCode: Int, responseBody: String): SheetWriteOutcome {
    if (responseCode !in 200..299) {
        return SheetWriteOutcome.Failure("HTTP $responseCode: ${responseBody.take(200)}".trim())
    }
    return runCatching {
        val json = JSONObject(responseBody)
        if (json.optBoolean("ok", false)) return SheetWriteOutcome.Success
        val error = json.optString("error", "")
        val code = json.optString("code", "")
        if (ROW_NOT_FOUND_MARKERS.any { error.contains(it, ignoreCase = true) || code.equals(it, ignoreCase = true) }) SheetWriteOutcome.RowNotFound
        else SheetWriteOutcome.Failure(error.ifBlank { "Sheet reported failure with no error message" })
    }.getOrDefault(SheetWriteOutcome.Failure("Unexpected response body: ${responseBody.take(200)}"))
}

private const val MAX_REDIRECTS = 5
private val REDIRECT_CODES = setOf(
    HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, HttpURLConnection.HTTP_SEE_OTHER, 307, 308
)

/**
 * `{webAppUrl}` (script.google.com/macros/s/.../exec) 302-redirects to a one-time
 * script.googleusercontent.com URL. Confirmed on-device (2026-09-23, HTTP 405 from that URL) that
 * this redirect target only ever accepts GET: Apps Script executes `doPost` against the *initial*
 * POST request itself (its body already reached the script before the redirect happens) and the
 * redirect is purely to hand back the already-computed JSON result from a plain content host -
 * replaying it as a second POST (an earlier version of this function did exactly that, to work
 * around a since-disproven theory that the body was being lost) gets a 405, not `doPost`'s
 * response. So: send the POST once, and if redirected, fetch the result with a GET.
 */
private fun postJson(urlString: String, bodyBytes: ByteArray): Pair<Int, String> {
    val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        setRequestProperty("Content-Type", "application/json; charset=utf-8")
    }
    connection.outputStream.use { it.write(bodyBytes) }
    val responseCode = connection.responseCode
    if (responseCode in REDIRECT_CODES) {
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        if (location != null) return httpGet(location)
    }
    val responseBody = (if (responseCode in 200..299) connection.inputStream else connection.errorStream)
        ?.bufferedReader()?.readText().orEmpty()
    connection.disconnect()
    return responseCode to responseBody
}

/** Follows a GET redirect chain manually rather than trusting a given JDK/Android version's default auto-follow behavior for a cross-host https redirect. */
private fun httpGet(urlString: String, redirectsLeft: Int = MAX_REDIRECTS): Pair<Int, String> {
    val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = false
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
    }
    val responseCode = connection.responseCode
    if (responseCode in REDIRECT_CODES && redirectsLeft > 0) {
        val location = connection.getHeaderField("Location")
        connection.disconnect()
        if (location != null) return httpGet(location, redirectsLeft - 1)
    }
    val responseBody = (if (responseCode in 200..299) connection.inputStream else connection.errorStream)
        ?.bufferedReader()?.readText().orEmpty()
    connection.disconnect()
    return responseCode to responseBody
}

private fun postAction(appsScriptUrl: String, body: JSONObject): SheetWriteOutcome = runCatching {
    val (responseCode, responseBody) = postJson(appsScriptUrl.trimEnd('/'), body.toString().toByteArray(Charsets.UTF_8))
    parseWriteOutcome(responseCode, responseBody)
}.getOrElse { SheetWriteOutcome.Failure(it.message ?: it.javaClass.simpleName) }

/** Adds the fields every row write carries: the action, the task id (the only thing that finds the row) and the advisory tab. */
private fun rowWrite(action: String, taskId: String, category: String): JSONObject = JSONObject().apply {
    put("action", action)
    put("taskId", taskId)
    put("category", category)
}

/** Legacy "complete for now": clears importance/urgency and hands the row back to MicroTasking. Only used to drain an old queue. */
fun clearSheetPriority(appsScriptUrl: String, taskId: String, category: String): SheetWriteOutcome =
    postAction(appsScriptUrl, rowWrite("clearPriority", taskId, category))

/** "Fully complete": deletes the row outright (checkbox, description, link and hidden columns). */
fun deleteSheetRow(appsScriptUrl: String, taskId: String, category: String): SheetWriteOutcome =
    postAction(appsScriptUrl, rowWrite("deleteRow", taskId, category))

/** Activation / re-triage: writes importance/urgency to the row, which also makes it ActiveTasks's. */
fun setSheetPriority(
    appsScriptUrl: String,
    taskId: String,
    category: String,
    importance: Float,
    urgency: Float
): SheetWriteOutcome =
    postAction(
        appsScriptUrl,
        rowWrite("setPriority", taskId, category).apply {
            put("importance", importance.toDouble())
            put("urgency", urgency.toDouble())
        }
    )

/** "Complete for now": the row's new importance/urgency and the repeat date (microseconds since the epoch). */
fun setSheetRepeat(
    appsScriptUrl: String,
    taskId: String,
    category: String,
    importance: Float,
    urgency: Float,
    repeatAtMicros: Long?,
    owner: String?
): SheetWriteOutcome =
    postAction(
        appsScriptUrl,
        rowWrite("setRepeat", taskId, category).apply {
            put("importance", importance.toDouble())
            put("urgency", urgency.toDouble())
            put("repeatAtMicros", repeatAtMicros ?: JSONObject.NULL)
            if (owner != null) put("owner", owner)
        }
    )

/**
 * Sends one queued Sheet write - see [PendingChange]. A change with no task id can't be addressed
 * (rows are found by task id alone), so it counts as [SheetWriteOutcome.RowNotFound]: dropped, not
 * retried forever.
 */
fun sendPendingChange(appsScriptUrl: String, change: PendingChange): SheetWriteOutcome {
    val taskId = change.taskId ?: return SheetWriteOutcome.RowNotFound
    return when (change.op) {
        PendingOp.CLEAR_PRIORITY -> clearSheetPriority(appsScriptUrl, taskId, change.category)
        PendingOp.DELETE_ROW -> deleteSheetRow(appsScriptUrl, taskId, change.category)
        PendingOp.SET_PRIORITY -> setSheetPriority(appsScriptUrl, taskId, change.category, change.importance, change.urgency)
        PendingOp.SET_REPEAT ->
            setSheetRepeat(
                appsScriptUrl, taskId, change.category, change.importance, change.urgency, change.repeatAtMicros, change.owner
            )
    }
}
