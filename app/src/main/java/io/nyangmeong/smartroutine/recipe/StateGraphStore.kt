package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 레시피별 상태 머신 파일 (files/graphs/<id>.json). 구조 정보(ScreenHint)와 단계 JSON만 넣는다.
 * 간선 200개·60일로 잘라서 레시피 하나에 수십 KB를 넘지 않는다.
 */
object StateGraphStore {
    private const val TAG = "StateGraph"

    private fun file(context: Context, id: String): File? =
        context.getExternalFilesDir(null)?.let { File(File(it, "graphs"), "$id.json") }

    fun load(context: Context, id: String): StateGraph<JSONObject> {
        val f = file(context, id)?.takeIf { it.exists() } ?: return StateGraph()
        return runCatching {
            val o = JSONObject(f.readText())
            val nodes = o.getJSONArray("nodes").let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.map { StateGraph.Node(it.getString("id"), ScreenHint.fromJson(it.getJSONObject("screen"))) }
            }
            val edges = o.getJSONArray("edges").let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.map {
                    StateGraph.Edge(it.getString("from"), it.getString("to"), it.getString("sig"), it.getJSONObject("step"), it.getInt("count"), it.getLong("last"))
                }
            }
            StateGraph(nodes.toMutableList(), edges.toMutableList())
        }.onFailure { SrLog.e(TAG, "읽기 실패 (새로 시작): $f", it) }.getOrElse { StateGraph() }
    }

    fun save(context: Context, id: String, g: StateGraph<JSONObject>) {
        val f = file(context, id) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(JSONObject().apply {
                put("nodes", JSONArray().apply { g.nodes.forEach { put(JSONObject().put("id", it.id).put("screen", it.hint.toJson())) } })
                put("edges", JSONArray().apply {
                    g.edges.forEach { put(JSONObject().put("from", it.from).put("to", it.to).put("sig", it.sig).put("step", it.step).put("count", it.count).put("last", it.last)) }
                })
            }.toString(1))
        }.onFailure { SrLog.e(TAG, "저장 실패: $f", it) }
    }

    fun delete(context: Context, id: String) {
        file(context, id)?.delete()
    }
}
